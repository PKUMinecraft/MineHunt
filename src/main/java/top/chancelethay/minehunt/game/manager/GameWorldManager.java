package top.chancelethay.minehunt.game.manager;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.scheduler.BukkitTask;
import org.popcraft.chunky.api.ChunkyAPI;
import top.chancelethay.minehunt.utils.Settings;
import top.chancelethay.minehunt.utils.SettingsProvider;
import top.chancelethay.minehunt.utils.Tasks;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Bukkit 操作与流程状态在主线程，目录事务独立在 I/O 线程执行。 */
public final class GameWorldManager {
    private static final int PROMOTE_TIMEOUT_TICKS = 20 * 60 * 10;
    private final Tasks tasks;
    private final Logger log;
    private final SettingsProvider settingsProvider;
    private final AtomicInteger progress = new AtomicInteger();
    private final AtomicReference<ActivePregen> activePregen = new AtomicReference<>();
    private volatile boolean resetting, nextPreparing, nextReady, stopped;
    private String preparationError;
    private long generation;
    private long nextSeed;
    private BukkitTask promoteTask;
    private ChunkyBridge chunky;
    // 非 null 表示磁盘已提交，但尚未验证加载。重试时直接加载这组维度。
    private List<Path> pendingBackups;

    public GameWorldManager(Tasks tasks, SettingsProvider settingsProvider) {
        this.tasks = tasks;
        this.settingsProvider = settingsProvider;
        log = tasks.getPlugin().getLogger();
    }

    public boolean isResetting() { return resetting; }
    public boolean isNextPreparing() { return nextPreparing; }
    public boolean isNextReady() { return nextReady; }
    public int getNextProgressPercent() { return progress.get(); }

    private File dimensionsDir() {
        return Bukkit.getWorlds().getFirst().getWorldFolder().getParentFile();
    }

    private static long seed(boolean random) {
        return random ? ThreadLocalRandom.current().nextLong() : 0L;
    }

    public void ensureWorlds(Settings s) {
        try {
            WorldSwap files = new WorldSwap(dimensionsDir(), s);
            List<Path> stale = files.recoverInterruptedSwapIfAny();
            files.adoptExisting();
            if (Bukkit.getWorld(s.lobbyWorld) == null) {
                Objects.requireNonNull(Bukkit.createWorld(new WorldCreator(s.lobbyWorld)), "Lobby creation failed");
            }
            World main = createWorld(s, s.gameWorld, World.Environment.NORMAL, seed(s.resetRandomSeedEachRound));
            createWorld(s, s.gameWorld + "_nether", World.Environment.NETHER, main.getSeed());
            createWorld(s, s.gameWorld + "_the_end", World.Environment.THE_END, main.getSeed());
            cleanup(stale);
        } catch (IOException ex) {
            throw new UncheckedIOException("World recovery failed", ex);
        }
    }

    private World createWorld(Settings s, String name, World.Environment env, long seed) {
        Path dir = WorldSwap.resolveSafeWorldDir(dimensionsDir(), name, s);
        World world = Bukkit.getWorld(name);
        if (world == null) world = Bukkit.createWorld(new WorldCreator(name).environment(env).seed(seed));
        if (world == null || world.getEnvironment() != env || !world.getWorldFolder().toPath().toAbsolutePath().normalize().equals(dir)) {
            throw new IllegalStateException("Unexpected dimension or directory: " + name);
        }
        try {
            WorldSwap.mark(dir);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        world.setDifficulty(s.gameDifficulty);
        world.setAutoSave(true);
        return world;
    }

    private boolean unloadIfLoaded(String worldName, boolean save) {
        try {
            World w = Bukkit.getWorld(worldName);
            if (w == null) return true;
            Settings s = settingsProvider.get();
            World lobby = Bukkit.getWorld(s.lobbyWorld);
            for (var p : List.copyOf(w.getPlayers())) {
                if (lobby == null || !p.teleport(s.getLobbySpawn(lobby)) || p.getWorld() != lobby) {
                    log.severe("Emergency evacuation failed: " + p.getName() + " in " + worldName);
                    return false;
                }
            }
            if (w.getPlayers().isEmpty()) {
                boolean ok = Bukkit.unloadWorld(w, save);
                if (ok && Bukkit.getWorld(worldName) == null) return true;
            }
            log.severe("World still occupied or unload rejected: " + worldName);
        } catch (RuntimeException ex) {
            log.log(Level.SEVERE, "Unload failed: " + worldName, ex);
        }
        return false;
    }

    private void unload(String name, boolean save) {
        if (!unloadIfLoaded(name, save)) throw new IllegalStateException("Cannot unload " + name);
    }

    private void requireUnloaded(String base) {
        for (String suffix : WorldSwap.SUFFIXES) {
            if (Bukkit.getWorld(base + suffix) != null) throw new IllegalStateException("Still loaded: " + base + suffix);
        }
    }

    public void prepareNextWorlds(Settings s, boolean randomSeed) {
        if (stopped || nextPreparing || nextReady || resetting) return;
        nextPreparing = true;
        preparationError = null;
        progress.set(0);
        long id = ++generation;
        nextSeed = seed(randomSeed);
        String base = s.gameWorld + "_next";
        tasks.runStepsFailFast(2L, ex -> preparationFailed(id, ex),
                () -> unload(base, false),
                () -> unload(base + "_nether", false),
                () -> unload(base + "_the_end", false),
                () -> {
                    requireUnloaded(base);
                    WorldSwap files = new WorldSwap(dimensionsDir(), s);
                    tasks.async(() -> {
                        try {
                            if (stopped) return;
                            files.clearNext();
                            tasks.run(() -> createNext(s, base, id));
                        } catch (Throwable ex) {
                            tasks.run(() -> preparationFailed(id, ex));
                        }
                    });
                });
    }

    private void createNext(Settings s, String base, long id) {
        if (!preparing(id)) return;
        tasks.runStepsFailFast(5L, ex -> preparationFailed(id, ex),
                () -> createWorld(s, base, World.Environment.NORMAL, nextSeed),
                () -> createWorld(s, base + "_nether", World.Environment.NETHER, nextSeed),
                () -> createWorld(s, base + "_the_end", World.Environment.THE_END, nextSeed),
                () -> startPregen(base, s.worldPreloadRadiusBlocks, id));
    }

    private boolean preparing(long id) { return !stopped && nextPreparing && generation == id; }

    private void preparationFailed(long id, Throwable ex) {
        if (!preparing(id)) return;
        cancelPregen();
        preparationError = ex.toString();
        nextReady = false;
        nextPreparing = false;
        log.log(Level.SEVERE, "Next world preparation failed", ex);
    }

    private record ActivePregen(String world, long generation) {}

    private void startPregen(String world, int radius, long id) {
        if (!preparing(id)) return;
        if (radius > 0 && chunky == null && Bukkit.getPluginManager().isPluginEnabled("Chunky")) {
            try {
                chunky = ChunkyBridge.connect(this);
            } catch (LinkageError unavailable) {
                log.info("Chunky API unavailable: " + unavailable);
            }
        }
        if (radius <= 0 || chunky == null) {
            log.info("Skipping Chunky pre-generation (disabled or service unavailable)");
            onNextPreloadDone(world, id);
            return;
        }
        ActivePregen job = new ActivePregen(world, id);
        activePregen.set(job);
        if (!chunky.start(world, radius)) {
            activePregen.compareAndSet(job, null);
            throw new IllegalStateException("Chunky refused task for " + world);
        }
    }

    /** 隔离可选依赖。监听器只引用管理器，按当前任务和世界名路由。 */
    private static final class ChunkyBridge {
        private final ChunkyAPI api;

        static ChunkyBridge connect(GameWorldManager manager) {
            ChunkyAPI api = Bukkit.getServicesManager().load(ChunkyAPI.class);
            return api == null ? null : new ChunkyBridge(api, manager);
        }

        private ChunkyBridge(ChunkyAPI api, GameWorldManager manager) {
            this.api = api;
            api.onGenerationProgress(event -> {
                ActivePregen job = manager.activePregen.get();
                if (job == null || !job.world().equalsIgnoreCase(event.world())) return;
                int percent = Math.clamp(Math.round(event.progress()), 0, 100);
                manager.progress.updateAndGet(old -> manager.activePregen.get() == job ? Math.max(old, percent) : old);
            });
            api.onGenerationComplete(event -> {
                ActivePregen job = manager.activePregen.get();
                if (job == null || !job.world().equalsIgnoreCase(event.world())) return;
                manager.tasks.run(() -> {
                    if (manager.activePregen.compareAndSet(job, null)) {
                        manager.onNextPreloadDone(job.world(), job.generation());
                    }
                });
            });
        }

        boolean start(String name, int radius) {
            return api.startTask(name, "circle", 0, 0, radius, radius, "concentric");
        }

        void cancel(String name) {
            if (api.isRunning(name)) api.cancelTask(name);
        }
    }

    private void cancelPregen() {
        ActivePregen job = activePregen.getAndSet(null);
        if (job == null || chunky == null) return;
        try { chunky.cancel(job.world()); }
        catch (RuntimeException | LinkageError ex) { log.log(Level.WARNING, "Chunky cancellation failed", ex); }
    }

    private void onNextPreloadDone(String base, long id) {
        tasks.later(() -> {
            if (!preparing(id)) return;
            tasks.runStepsFailFast(2L, ex -> preparationFailed(id, ex),
                    () -> unload(base, true),
                    () -> unload(base + "_nether", true),
                    () -> unload(base + "_the_end", true),
                    () -> {
                        if (!preparing(id)) return;
                        requireUnloaded(base);
                        progress.set(100);
                        nextReady = true;
                        nextPreparing = false;
                    });
        }, 40L);
    }

    public void promoteWhenReady(Settings s, Runnable onDone) {
        promoteWhenReady(s, onDone, reason -> log.severe("Promote failed: " + reason));
    }

    public void promoteWhenReady(Settings s, Runnable onDone, Consumer<String> onFailure) {
        if (stopped || resetting) {
            onFailure.accept("World manager stopped or already resetting");
            return;
        }
        resetting = true;
        if (nextReady) {
            promote(s, onDone, onFailure);
            return;
        }
        int[] elapsed = {0};
        promoteTask = tasks.repeat(() -> {
            if (nextReady) {
                tasks.cancel(promoteTask);
                promoteTask = null;
                promote(s, onDone, onFailure);
            } else if (preparationError != null) {
                fail(onFailure, new IllegalStateException(preparationError));
            } else if ((elapsed[0] += 20) >= PROMOTE_TIMEOUT_TICKS) {
                var timeout = new IllegalStateException("World preparation timed out after 10 minutes");
                preparationFailed(generation, timeout);
                fail(onFailure, timeout);
            }
        }, 20L, 20L);
    }

    private void fail(Consumer<String> onFailure, Throwable ex) {
        if (stopped || !resetting) return;
        tasks.cancel(promoteTask);
        promoteTask = null;
        resetting = false;
        log.log(Level.SEVERE, "World promotion failed", ex);
        onFailure.accept(ex.toString());
    }

    private void promote(Settings s, Runnable onDone, Consumer<String> onFailure) {
        String active = s.gameWorld, next = active + "_next";
        tasks.runStepsFailFast(3L, ex -> fail(onFailure, ex),
                () -> unload(active, true),
                () -> unload(active + "_nether", true),
                () -> unload(active + "_the_end", true),
                () -> unload(next, true),
                () -> unload(next + "_nether", true),
                () -> unload(next + "_the_end", true),
                () -> {
                    requireUnloaded(active);
                    requireUnloaded(next);
                    if (pendingBackups != null) {
                        loadPromoted(s, onDone, onFailure);
                        return;
                    }
                    WorldSwap files = new WorldSwap(dimensionsDir(), s);
                    tasks.async(() -> {
                        try {
                            if (stopped) return;
                            List<Path> backups = files.promote();
                            tasks.run(() -> {
                                pendingBackups = backups;
                                loadPromoted(s, onDone, onFailure);
                            });
                        } catch (Throwable ex) {
                            tasks.run(() -> {
                                nextReady = false;
                                fail(onFailure, ex);
                            });
                        }
                    });
                });
    }

    private void loadPromoted(Settings s, Runnable onDone, Consumer<String> onFailure) {
        String base = s.gameWorld;
        tasks.runStepsFailFast(3L, ex -> fail(onFailure, ex),
                () -> createWorld(s, base, World.Environment.NORMAL, nextSeed),
                () -> createWorld(s, base + "_nether", World.Environment.NETHER, nextSeed),
                () -> createWorld(s, base + "_the_end", World.Environment.THE_END, nextSeed),
                () -> {
                    for (String suffix : WorldSwap.SUFFIXES) {
                        World world = Bukkit.getWorld(base + suffix);
                        if (world == null || world.getSeed() != nextSeed) {
                            throw new IllegalStateException("Invalid promoted world: " + base + suffix);
                        }
                    }
                    List<Path> backups = pendingBackups;
                    pendingBackups = null;
                    resetting = false;
                    nextReady = false;
                    progress.set(100);
                    try { onDone.run(); }
                    finally { cleanup(backups); }
                });
    }

    private void cleanup(List<Path> backups) {
        if (backups.isEmpty()) return;
        tasks.async(() -> {
            for (Path dir : backups) {
                try { WorldSwap.deleteWorldFolder(dir); }
                catch (IOException | RuntimeException ex) { log.log(Level.WARNING, "Backup retained: " + dir, ex); }
            }
        });
    }

    public void shutdown() {
        stopped = true;
        tasks.cancel(promoteTask);
        cancelPregen();
        nextPreparing = false;
        resetting = false;
    }
}
