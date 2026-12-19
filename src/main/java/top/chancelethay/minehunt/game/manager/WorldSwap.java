package top.chancelethay.minehunt.game.manager;

import top.chancelethay.minehunt.utils.Settings;

import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 仅操作传入的维度目录，不在 I/O 线程调用 Bukkit。 */
final class WorldSwap {
    private static final String MARKER = ".minehunt_managed";
    private static final Set<String> RESERVED = Set.of(
            "overworld", "the_nether", "the_end", "world", "world_nether", "world_the_end");
    static final List<String> SUFFIXES = List.of("", "_nether", "_the_end");
    private final File dimensions;
    private final Settings settings;
    private final List<Path> active = new ArrayList<>();
    private final List<Path> next = new ArrayList<>();

    WorldSwap(File dimensions, Settings settings) {
        this.dimensions = dimensions;
        this.settings = settings;
        for (String suffix : SUFFIXES) {
            active.add(resolve(settings.gameWorld + suffix));
            next.add(resolve(settings.gameWorld + "_next" + suffix));
        }
    }

    static Path resolveSafeWorldDir(File dimsDir, String worldName, Settings snap) {
        Path root = dimsDir.toPath().toAbsolutePath().normalize();
        String name = worldName.toLowerCase(Locale.ROOT);
        Path dir = root.resolve(name).normalize();
        if (!name.matches("[a-z0-9_-]+") || !root.equals(dir.getParent()) || RESERVED.contains(name)
                || name.equalsIgnoreCase(snap.lobbyWorld.replace(' ', '_')) || Files.isSymbolicLink(dir)
                || (Files.exists(dir, NOFOLLOW_LINKS) && !Files.isDirectory(dir, NOFOLLOW_LINKS))) {
            throw new SecurityException("Unsafe MineHunt world path: " + dir);
        }
        return dir;
    }

    Path resolve(String name) { return resolveSafeWorldDir(dimensions, name, settings); }

    static void mark(Path dir) throws IOException {
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) throw new IOException("Missing dimension: " + dir);
        Path marker = dir.resolve(MARKER);
        if (!Files.exists(marker, NOFOLLOW_LINKS)) Files.createFile(marker);
        requireManaged(dir);
    }

    private static void requireManaged(Path dir) throws IOException {
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS) || !Files.isRegularFile(dir.resolve(MARKER), NOFOLLOW_LINKS)) {
            throw new IOException("Unmanaged dimension: " + dir);
        }
    }

    private static boolean complete(Path dir) throws IOException {
        Path data = dir.resolve("data/minecraft/world_gen_settings.dat");
        return Files.isDirectory(dir, NOFOLLOW_LINKS) && Files.isRegularFile(data, NOFOLLOW_LINKS) && Files.size(data) > 0;
    }

    void adoptExisting() throws IOException {
        for (Path dir : active) if (Files.exists(dir, NOFOLLOW_LINKS)) mark(dir);
        // 只接管旧版本已生成的预备维度，陌生或空目录不自动取得删除权限。
        for (Path dir : next) if (complete(dir)) mark(dir);
    }

    void clearNext() throws IOException {
        for (Path dir : next) if (Files.exists(dir, NOFOLLOW_LINKS)) requireManaged(dir);
        for (Path dir : next) deleteWorldFolder(dir);
    }

    static void deleteWorldFolder(Path root) throws IOException {
        if (Files.notExists(root, NOFOLLOW_LINKS)) return;
        requireManaged(root);
        Path marker = root.resolve(MARKER);
        // 首次失败即抛出，保留标记以便管理员排障后重试。
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!file.equals(marker)) Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                if (error != null) throw error;
                if (dir.equals(root)) Files.delete(marker);
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
        if (!Files.notExists(root, NOFOLLOW_LINKS)) throw new IOException("Directory still exists: " + root);
    }

    private record Move(Path src, Path dst) {}

    private static void move(Path src, Path dst) throws IOException {
        if (!Files.notExists(dst, NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(dst.toString());
        Files.move(src, dst);
    }

    /** 同一父目录内重命名，每一步成功后才记入回滚栈。 */
    static void execute(List<Path> sources, List<Path> destinations) throws IOException {
        Deque<Move> undo = new ArrayDeque<>();
        try {
            for (int i = 0; i < sources.size(); i++) {
                Path from = sources.get(i), to = destinations.get(i);
                move(from, to);
                undo.push(new Move(to, from));
            }
        } catch (IOException | RuntimeException failure) {
            while (!undo.isEmpty()) {
                Move step = undo.pop();
                try { move(step.src(), step.dst()); }
                catch (IOException | RuntimeException rollback) { failure.addSuppressed(rollback); }
            }
            throw failure;
        }
    }

    List<Path> promote() throws IOException {
        for (Path dir : next) {
            requireManaged(dir);
            if (!complete(dir)) throw new IOException("Incomplete next dimension: " + dir);
        }
        String tx = "_backup_" + UUID.randomUUID();
        List<Path> sources = new ArrayList<>(), backups = new ArrayList<>();
        for (Path dir : active) {
            if (Files.notExists(dir, NOFOLLOW_LINKS)) continue;
            requireManaged(dir);
            sources.add(dir);
            backups.add(resolve(dir.getFileName() + tx));
        }
        List<Path> destinations = new ArrayList<>(backups);
        sources.addAll(next);
        destinations.addAll(active);
        execute(sources, destinations);
        return List.copyOf(backups);
    }

    /** 中断于部分提升时，整组恢复旧维度，避免混用两个种子。已完整提升的备份等加载验证后再删。 */
    List<Path> recoverInterruptedSwapIfAny() throws IOException {
        Map<String, List<Path>> transactions = new HashMap<>();
        for (Path dir : active) {
            String prefix = dir.getFileName() + "_backup_";
            try (var stream = Files.newDirectoryStream(dir.getParent(), prefix + "*")) {
                for (Path backup : stream) {
                    String name = backup.getFileName().toString();
                    if (!Files.isRegularFile(backup.resolve(MARKER), NOFOLLOW_LINKS)) continue;
                    requireManaged(resolve(name));
                    transactions.computeIfAbsent(name.substring(prefix.length()), k -> new ArrayList<>()).add(backup);
                }
            }
        }
        if (transactions.isEmpty()) return List.of();
        boolean intact = true;
        for (Path dir : active) intact &= complete(dir);
        if (intact) return transactions.values().stream().flatMap(List::stream).toList();
        if (transactions.size() != 1) throw new IOException("Ambiguous interrupted world swaps: " + transactions.keySet());
        String tx = transactions.keySet().iterator().next();
        List<Path> sources = new ArrayList<>(), destinations = new ArrayList<>();
        for (int i = 0; i < active.size(); i++) {
            Path dir = active.get(i);
            Path backup = resolve(dir.getFileName() + "_backup_" + tx);
            if (!Files.exists(backup, NOFOLLOW_LINKS)) continue;
            if (Files.exists(dir, NOFOLLOW_LINKS)) {
                requireManaged(dir);
                sources.add(dir);
                destinations.add(next.get(i));
            }
            sources.add(backup);
            destinations.add(dir);
        }
        execute(sources, destinations);
        return List.of();
    }
}
