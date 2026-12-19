package top.chancelethay.minehunt.stats;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import top.chancelethay.minehunt.game.PlayerRole;
import top.chancelethay.minehunt.game.WinReason;
import top.chancelethay.minehunt.utils.Tasks;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 玩家统计数据服务。
 *
 * <p>在内存中缓存每位玩家的对局数、胜场（含分阵营胜场）、击杀数与最近若干场比赛记录，
 * 并以异步快照方式持久化到 {@code plugins/MineHunt/stats.yml}。
 * 在每局结束（{@link #recordRoundEnd}）后与插件停用时落盘。
 */
public final class StatsService {
    // PlayerStats 的写方法均为私有。空对象永不加入 cache，也不交给写路径。
    private static final PlayerStats EMPTY_STATS = new PlayerStats();
    private final File file;
    private final Logger logger;
    private final ExecutorService writer = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("MineHunt-stats").factory());
    private final Object fileLock = new Object();
    private volatile Map<UUID, PlayerStats> cache = new ConcurrentHashMap<>();
    private volatile boolean writeProtected = false;
    private volatile int maxRecent = 10;
    private volatile long sequence;
    private long loadedThrough;
    private Plugin plugin;

    public StatsService(Plugin plugin, Tasks tasks) {
        this(new File(plugin.getDataFolder(), "stats.yml"), plugin.getLogger());
        this.plugin = plugin;
    }

    public StatsService(File statsFile, Logger logger) {
        file = Objects.requireNonNull(statsFile, "statsFile").getAbsoluteFile();
        this.logger = Objects.requireNonNull(logger, "logger");
        load();
    }

    public void setMaxRecent(int maxRecent) {
        this.maxRecent = Math.max(1, maxRecent);
        cache.values().forEach(stats -> stats.trimRecent(this.maxRecent));
    }

    public PlayerStats getStatsReadOnly(UUID id) {
        return cache.getOrDefault(id, EMPTY_STATS);
    }

    public List<MatchRecord> getRecent(UUID id, int limit) {
        if (limit <= 0) return List.of();
        return getStatsReadOnly(id).getRecent().stream().limit(limit).toList();
    }

    public PlayerStats getStats(UUID id) {
        return cache.computeIfAbsent(id, k -> new PlayerStats());
    }

    /** 一局结束时为每位参赛者（逃亡者/猎人）追加一条对局记录并据胜负原因累加胜场，随后异步落盘。 */
    public void recordRoundEnd(Map<UUID, PlayerRole> roles, WinReason reason) {
        if (roles == null || roles.isEmpty()) return;
        PlayerRole winner = switch (reason) {
            case HUNTERS_WIN -> PlayerRole.HUNTER;
            case Runners_Hunters_All_Gone, RUNNERS_Kill_Dragon -> PlayerRole.RUNNER;
            case null -> null;
            case UNKNOWN -> null;
        };
        if (winner == null) return;
        long time = System.currentTimeMillis();

        for (Map.Entry<UUID, PlayerRole> entry : roles.entrySet()) {
            PlayerRole role = entry.getValue();
            if (role != PlayerRole.RUNNER && role != PlayerRole.HUNTER) continue;

            PlayerStats stats = getStats(entry.getKey());
            MatchResult result = winner == role ? MatchResult.WIN : MatchResult.LOSS;
            stats.addMatch(new MatchRecord(time, role, result, reason.name()), maxRecent);
        }
        saveAsync();
    }

    /** 记录一次有效击杀：仅统计跨阵营击杀（逃亡者杀猎人 / 猎人杀逃亡者）。 */
    public void recordKill(UUID killerId, PlayerRole killerRole, PlayerRole victimRole) {
        if (killerId == null) return;
        if (killerRole == null || victimRole == null) return;
        if (killerRole == PlayerRole.RUNNER && victimRole == PlayerRole.HUNTER) {
            PlayerStats stats = getStats(killerId);
            stats.addRunnerKill();
        } else if (killerRole == PlayerRole.HUNTER && victimRole == PlayerRole.RUNNER) {
            PlayerStats stats = getStats(killerId);
            stats.addHunterKill();
        }
    }

    /** 只在整份文件解析成功后发布新缓存。重新加载前排队的快照不得覆盖它。 */
    public synchronized void load() {
        synchronized (fileLock) {
            if (Files.notExists(file.toPath())) return;
            loadedThrough = sequence;
            YamlConfiguration cfg = new YamlConfiguration();
            try {
                cfg.load(file);
            } catch (IOException | InvalidConfigurationException ex) {
                writeProtected = true;
                Path backup = file.toPath().resolveSibling(file.getName() + ".corrupt." + System.currentTimeMillis());
                logger.log(Level.SEVERE, "Cannot load " + file + ". Writes disabled to protect the original.", ex);
                try {
                    Files.copy(file.toPath(), backup);
                    logger.severe("Damaged statistics backed up to " + backup);
                } catch (IOException backupError) {
                    logger.log(Level.SEVERE, "Failed to back up " + file, backupError);
                }
                return;
            }

            Map<UUID, PlayerStats> loaded = new ConcurrentHashMap<>();
            for (String key : cfg.getKeys(false)) {
                try {
                    UUID id = UUID.fromString(key);
                    ConfigurationSection section = cfg.getConfigurationSection(key);
                    if (section == null) throw new IllegalArgumentException("Expected a player section");
                    PlayerStats stats = new PlayerStats();
                    stats.wins = count(section, "wins");
                    stats.games = count(section, "games");
                    stats.runnerWins = count(section, "runnerWins");
                    stats.hunterWins = count(section, "hunterWins");
                    stats.runnerKills = count(section, "runnerKills");
                    stats.hunterKills = count(section, "hunterKills");
                    readRecent(section, stats);
                    loaded.put(id, stats);
                } catch (IllegalArgumentException ex) {
                    logger.warning("Skipping invalid stats for " + key + ": " + ex.getMessage());
                }
            }
            cache = loaded;
            writeProtected = false;
        }
    }

    private int count(ConfigurationSection section, String field) {
        Object raw = section.get(field, 0);
        if (raw instanceof Number n) {
            double value = n.doubleValue();
            if (value >= 0 && value <= Integer.MAX_VALUE && value == Math.rint(value)) return n.intValue();
        }
        logger.warning("Invalid " + section.getName() + "." + field + " = " + raw + ", using 0");
        return 0;
    }

    private void readRecent(ConfigurationSection section, PlayerStats stats) {
        Object raw = section.get("recent", List.of());
        if (!(raw instanceof List<?> records)) {
            logger.warning("Invalid recent list for " + section.getName());
            return;
        }
        for (Object row : records) {
            if (stats.recent.size() >= maxRecent) break;
            try {
                if (!(row instanceof Map<?, ?> map)) throw new IllegalArgumentException("Expected a match record");
                long time = Long.parseLong(String.valueOf(map.get("time")));
                PlayerRole role = PlayerRole.valueOf(String.valueOf(map.get("role")).toUpperCase(Locale.ROOT));
                MatchResult result = MatchResult.valueOf(String.valueOf(map.get("result")).toUpperCase(Locale.ROOT));
                String reason = Objects.toString(map.get("reason"), "UNKNOWN");
                stats.recent.add(new MatchRecord(time, role, result, reason));
            } catch (IllegalArgumentException ex) {
                logger.warning("Skipping invalid match for " + section.getName() + ": " + ex.getMessage());
            }
        }
    }

    /** 快照和入队在同一临界区完成，写线程只读取快照。 */
    public synchronized void saveAsync() {
        submitSnapshot();
    }

    public synchronized void save() {
        // 兼容旧版 onDisable() 调用 save() 的生命周期。
        if (plugin != null && !plugin.isEnabled()) {
            shutdown();
            return;
        }
        await(submitSnapshot());
    }

    public synchronized void shutdown() {
        if (writer.isShutdown()) return;
        try {
            await(submitSnapshot());
        } finally {
            writer.shutdown();
        }
    }

    private Future<?> submitSnapshot() {
        if (writeProtected || writer.isShutdown()) return null;
        Map<UUID, PlayerStatsSnapshot> snapshot = buildSnapshot();
        long serial = ++sequence;
        return writer.submit(() -> {
            // 新快照包含全部玩家数据，尚未开始写入的旧快照可以跳过。
            if (serial < sequence || writeProtected) return;
            try {
                writeSnapshot(serial, snapshot);
            } catch (IOException | RuntimeException ex) {
                logger.log(Level.SEVERE, "Cannot save " + file + " (snapshot " + serial + ")", ex);
            }
        });
    }

    private void await(Future<?> pending) {
        if (pending == null) return;
        try {
            pending.get(10, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            logger.warning("Interrupted while saving " + file);
        } catch (ExecutionException | TimeoutException ex) {
            logger.log(Level.SEVERE, "Failed waiting for statistics write to " + file, ex);
        }
    }

    private Map<UUID, PlayerStatsSnapshot> buildSnapshot() {
        Map<UUID, PlayerStatsSnapshot> snapshot = new HashMap<>(cache.size());
        cache.forEach((id, stats) -> {
            PlayerStatsSnapshot data = stats.snapshot();
            // 旧菜单仍会调用 getStats()，不持久化仅浏览菜单产生的空记录。
            if (!data.isEmpty()) snapshot.put(id, data);
        });
        return snapshot;
    }

    private void writeSnapshot(long serial, Map<UUID, PlayerStatsSnapshot> snapshot) throws IOException {
        YamlConfiguration cfg = new YamlConfiguration();
        for (Map.Entry<UUID, PlayerStatsSnapshot> entry : snapshot.entrySet()) {
            String key = entry.getKey().toString();
            PlayerStatsSnapshot stats = entry.getValue();
            cfg.set(key + ".wins", stats.wins);
            cfg.set(key + ".games", stats.games);
            cfg.set(key + ".runnerWins", stats.runnerWins);
            cfg.set(key + ".hunterWins", stats.hunterWins);
            cfg.set(key + ".runnerKills", stats.runnerKills);
            cfg.set(key + ".hunterKills", stats.hunterKills);
            List<Map<String, Object>> list = new ArrayList<>();
            for (MatchRecord r : stats.recent) {
                Map<String, Object> row = new HashMap<>();
                row.put("time", r.timeMillis);
                row.put("role", r.role.name());
                row.put("result", r.result.name());
                row.put("reason", r.reason);
                list.add(row);
            }
            cfg.set(key + ".recent", list);
        }
        Path target = file.toPath();
        Path tmp = target.resolveSibling(file.getName() + ".tmp");
        Files.createDirectories(target.getParent());
        try {
            cfg.save(tmp.toFile());
            synchronized (fileLock) {
                if (writeProtected || serial <= loadedThrough) return;
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ex) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** 单个玩家的可变统计数据（线程安全，方法均同步）。 */
    public static final class PlayerStats {
        private int wins;
        private int games;
        private int runnerWins;
        private int hunterWins;
        private int runnerKills;
        private int hunterKills;
        private final Deque<MatchRecord> recent = new ArrayDeque<>();

        public synchronized int getWins() { return wins; }
        public synchronized int getGames() { return games; }
        public synchronized int getRunnerWins() { return runnerWins; }
        public synchronized int getHunterWins() { return hunterWins; }
        public synchronized int getRunnerKills() { return runnerKills; }
        public synchronized int getHunterKills() { return hunterKills; }
        public synchronized Deque<MatchRecord> getRecent() { return new ArrayDeque<>(recent); }

        private synchronized void addMatch(MatchRecord record, int limit) {
            games++;
            if (record.result == MatchResult.WIN) {
                wins++;
                if (record.role == PlayerRole.RUNNER) {
                    runnerWins++;
                } else if (record.role == PlayerRole.HUNTER) {
                    hunterWins++;
                }
            }
            recent.addFirst(record);
            trimRecent(limit);
        }

        private synchronized void trimRecent(int limit) {
            while (recent.size() > limit) {
                recent.removeLast();
            }
        }

        private synchronized void addRunnerKill() {
            runnerKills++;
        }

        private synchronized void addHunterKill() {
            hunterKills++;
        }

        private synchronized PlayerStatsSnapshot snapshot() {
            return new PlayerStatsSnapshot(
                    wins,
                    games,
                    runnerWins,
                    hunterWins,
                    runnerKills,
                    hunterKills,
                    List.copyOf(recent)
            );
        }
    }

    /** 一条不可变的对局历史记录：时间、所属阵营、胜负结果与结束原因。 */
    public static final class MatchRecord {
        public final long timeMillis;
        public final PlayerRole role;
        public final MatchResult result;
        public final String reason;

        public MatchRecord(long timeMillis, PlayerRole role, MatchResult result, String reason) {
            this.timeMillis = timeMillis;
            this.role = role == null ? PlayerRole.LOBBY : role;
            this.result = result == null ? MatchResult.UNKNOWN : result;
            this.reason = reason == null ? "UNKNOWN" : reason;
        }
    }

    public enum MatchResult {
        WIN,
        LOSS,
        UNKNOWN
    }

    /** {@link PlayerStats} 的不可变快照，用于在异步线程安全地写盘。 */
    private record PlayerStatsSnapshot(int wins, int games, int runnerWins, int hunterWins,
                                       int runnerKills, int hunterKills, List<MatchRecord> recent) {
        boolean isEmpty() {
            return wins == 0 && games == 0 && runnerWins == 0 && hunterWins == 0
                    && runnerKills == 0 && hunterKills == 0 && recent.isEmpty();
        }
    }
}
