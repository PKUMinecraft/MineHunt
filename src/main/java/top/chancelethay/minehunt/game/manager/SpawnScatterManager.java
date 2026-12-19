package top.chancelethay.minehunt.game.manager;

import org.bukkit.*;

import org.bukkit.block.Biome;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import top.chancelethay.minehunt.utils.Settings;
import top.chancelethay.minehunt.utils.Tasks;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.bukkit.block.data.Waterlogged;
import top.chancelethay.minehunt.utils.SettingsProvider;

/**
 * 出生点散布服务。
 *
 * <p>开局时为玩家计算并分配出生点：逃亡者沿以世界出生点为中心的圆环散开（半径/抖动由配置决定，
 * 彼此间保持最小间距），猎人则集中散布在另一处“猎人中心”附近，从而拉开追逐距离。
 *
 * <p>选点过程全部基于异步加载区块（{@code getChunkAtAsync}）完成，避免在主线程同步加载地形造成卡顿；
 * 选点时会过滤水域、危险方块与不安全高度。
 */
public final class SpawnScatterManager {

    private final SettingsProvider settingsProvider;
    private final Tasks tasks;
    private PlayerRoleManager playerRoleManager;

    private static final int MIN_RING_RADIUS = 8;

    private static final Set<Biome> WATER_BIOMES = Set.of(
            Biome.OCEAN, Biome.DEEP_OCEAN, Biome.WARM_OCEAN, Biome.LUKEWARM_OCEAN,
            Biome.DEEP_LUKEWARM_OCEAN, Biome.COLD_OCEAN, Biome.DEEP_COLD_OCEAN,
            Biome.FROZEN_OCEAN, Biome.DEEP_FROZEN_OCEAN,
            Biome.RIVER, Biome.FROZEN_RIVER
    );

    public SpawnScatterManager(SettingsProvider settingsProvider, Tasks tasks) {
        this.settingsProvider = settingsProvider;
        this.tasks = tasks;
    }

    public void setPlayerRoleManager(PlayerRoleManager roles) { playerRoleManager = roles; }

    public void performSpawnsAsync(World world, Runnable onComplete) {
        performSpawnsAsync(world, () -> false, onComplete, reason -> tasks.getPlugin().getLogger().warning(reason));
    }

    public void performSpawnsAsync(World world, BooleanSupplier isCancelled, Runnable onComplete, Consumer<String> onFailure) {
        if (isCancelled.getAsBoolean()) return;
        if (world == null) {
            onFailure.accept("Game world is missing");
            return;
        }
        try {
            Scatter scatter = new Scatter(world, isCancelled, onComplete, onFailure);
            scatter.step(scatter::candidate);
        } catch (RuntimeException | LinkageError ex) {
            onFailure.accept(ex.toString());
        }
    }

    /** 一次开局只保留一个待加载区块。全部玩家选点完成后才开始传送。 */
    private final class Scatter {
        final World world;
        final Settings s = settingsProvider.get();
        final BooleanSupplier cancelled;
        final Runnable done;
        final Consumer<String> failure;
        final List<Player> runners = playerRoleManager.getOnlineRunners();
        final List<Player> hunters = playerRoleManager.getOnlineHunters();
        final List<Location> runnerSpots = new ArrayList<>();
        final List<Location> hunterSpots = new ArrayList<>();
        final Location spawn;
        final int ring;
        Location hunterCenter;
        int attempts;
        boolean finished;

        Scatter(World world, BooleanSupplier cancelled, Runnable done, Consumer<String> failure) {
            this.world = world;
            this.cancelled = cancelled;
            this.done = done;
            this.failure = failure;
            WorldBorder border = world.getWorldBorder();
            Location center = border.getCenter();
            double radius = border.getSize() / 2.0;
            ring = Math.min(s.runnerRingRadius, Math.max(MIN_RING_RADIUS, (int) radius - 3));
            // 小边界或离原点很远的世界出生点也要给整圈散点留出空间。
            double margin = Math.max(0.0, radius - ring - 2);
            spawn = world.getSpawnLocation().clone();
            spawn.setX(Math.clamp(spawn.getX(), center.getX() - margin, center.getX() + margin));
            spawn.setZ(Math.clamp(spawn.getZ(), center.getZ() - margin, center.getZ() + margin));
        }

        void step(Runnable action) {
            try {
                if (finished || cancelled.getAsBoolean()) return;
                if (Bukkit.getWorld(s.gameWorld) != world) throw new IllegalStateException("Game world unloaded");
                action.run();
            } catch (RuntimeException | LinkageError ex) {
                finished = true;
                failure.accept(ex.toString());
            }
        }

        void candidate() {
            if (runners.isEmpty() || hunters.isEmpty()) throw new IllegalStateException("Missing team");
            if (hunterSpots.size() == hunters.size()) {
                finish();
                return;
            }
            boolean runner = runnerSpots.size() < runners.size();
            int attempt = attempts++;
            if (attempt >= s.scatterMaxTries + 16) throw new IllegalStateException("No safe scatter location");
            ThreadLocalRandom rng = ThreadLocalRandom.current();
            int x = spawn.getBlockX(), z = spawn.getBlockZ();
            if (attempt >= s.scatterMaxTries) {
                Location fallback = fallbackWorldSpawn(attempt - s.scatterMaxTries);
                x = fallback.getBlockX();
                z = fallback.getBlockZ();
            } else if (runner) {
                double angle = rng.nextDouble(2 * Math.PI);
                int jitter = Math.min(s.runnerRingJitter, ring / 2);
                int radius = Math.clamp(ring + rng.nextInt(-jitter, jitter + 1), MIN_RING_RADIUS,
                        Math.max(MIN_RING_RADIUS, (int) (world.getWorldBorder().getSize() / 2.0) - 2));
                x += (int) Math.round(Math.cos(angle) * radius);
                z += (int) Math.round(Math.sin(angle) * radius);
            } else if (hunterCenter == null) {
                int limit = Math.min(48, ring / 3);
                x += rng.nextInt(-limit, limit + 1);
                z += rng.nextInt(-limit, limit + 1);
            } else {
                int r = s.hunterCenterScatterRadius;
                x = hunterCenter.getBlockX() + rng.nextInt(-r, r + 1);
                z = hunterCenter.getBlockZ() + rng.nextInt(-r, r + 1);
            }
            load(x, z, runner);
        }

        Location fallbackWorldSpawn(int attempt) {
            Location center = hunterCenter == null ? spawn : hunterCenter;
            if (attempt == 0) return center;
            var rng = ThreadLocalRandom.current();
            return center.clone().add(rng.nextInt(-24, 25), 0, rng.nextInt(-24, 25));
        }

        void load(int x, int z, boolean runner) {
            world.getChunkAtAsync(x >> 4, z >> 4).copy().orTimeout(30, TimeUnit.SECONDS).whenComplete((chunk, error) -> {
                if (cancelled.getAsBoolean()) return;
                tasks.run(() -> step(() -> {
                    if (error != null) throw new IllegalStateException("Chunk load failed: " + error, error);
                    if (chunk == null || chunk.getWorld() != world) throw new IllegalStateException("Missing scatter chunk");
                    Location spot = toTopSafe(world, x, z);
                    int gap = runner ? 24 : Math.min(48, ring);
                    if (spot != null && runnerSpots.stream().allMatch(other -> horizontalDistanceSquared(spot, other) >= gap * gap)) {
                        if (runner) runnerSpots.add(spot);
                        else {
                            if (hunterCenter == null) hunterCenter = spot;
                            hunterSpots.add(spot);
                        }
                        attempts = 0;
                    }
                    candidate();
                }));
            });
        }

        void finish() {
            if (cancelled.getAsBoolean()) return;
            teleport(runners, runnerSpots);
            teleport(hunters, hunterSpots);
            if (cancelled.getAsBoolean()) return;
            if (!world.setSpawnLocation(hunterCenter)) throw new IllegalStateException("Cannot set hunter spawn");
            world.setGameRule(GameRules.RESPAWN_RADIUS, 0);
            if (!cancelled.getAsBoolean() && done != null) done.run();
            finished = true;
        }

        void teleport(List<Player> players, List<Location> spots) {
            for (int i = 0; i < players.size(); i++) {
                if (cancelled.getAsBoolean()) return;
                Player p = players.get(i);
                if (!p.isOnline() || !playerRoleManager.isActiveCompetitor(p.getUniqueId())) continue;
                if (!playerRoleManager.safeTeleport(p, spots.get(i))) {
                    throw new IllegalStateException("Scatter teleport failed: " + p.getName());
                }
            }
        }
    }

    private static double horizontalDistanceSquared(Location a, Location b) {
        double dx = a.getX() - b.getX(), dz = a.getZ() - b.getZ();
        return dx * dx + dz * dz;
    }

    /** 找不到安全位置时返回 null，由入队服务拒绝本次加入。 */
    public Location findSafeSpotNearSync(Location center, int radius) {
        if (center == null || center.getWorld() == null) return null;
        World world = center.getWorld();
        var rng = ThreadLocalRandom.current();
        for (int i = 0; i <= 10; i++) {
            int x = center.getBlockX() + (i == 10 ? 0 : rng.nextInt(-radius, radius + 1));
            int z = center.getBlockZ() + (i == 10 ? 0 : rng.nextInt(-radius, radius + 1));
            if (world.getEnvironment() == World.Environment.NETHER) {
                int y = Math.clamp(center.getBlockY(), 8, 122);
                for (int dy = 0; dy <= Math.max(y - 8, 122 - y); dy++) {
                    Location spot = y + dy <= 122 ? safeAt(world, x, y + dy, z) : null;
                    if (spot == null && dy != 0 && y - dy >= 8) spot = safeAt(world, x, y - dy, z);
                    if (spot != null) return spot;
                }
            } else {
                Location spot = toTopSafe(world, x, z);
                if (spot != null) return spot;
            }
        }
        return null;
    }

    private Location toTopSafe(World world, int x, int z) {
        int y = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING) + 1;
        if (y <= world.getMinHeight() || y + 1 >= world.getMaxHeight()) return null;
        if (WATER_BIOMES.contains(world.getBiome(x, y - 1, z))) return null;
        return safeAt(world, x, y, z);
    }

    private Location safeAt(World w, int x, int y, int z) {
        Block ground = w.getBlockAt(x, y - 1, z);
        if (!ground.getType().isSolid() || unsafe(ground)) return null;
        for (int dy = 0; dy < 2; dy++) {
            Block space = w.getBlockAt(x, y + dy, z);
            if (!space.isPassable() || unsafe(space)) return null;
        }
        Location spot = new Location(w, x + 0.5, y, z + 0.5);
        return w.getWorldBorder().isInside(spot) ? spot : null;
    }

    private static boolean unsafe(Block block) {
        Material material = block.getType();
        if (block.isLiquid() || Tag.LEAVES.isTagged(material)
                || block.getBlockData() instanceof Waterlogged water && water.isWaterlogged()) return true;
        return switch (material) {
            case WATER, LAVA, FIRE, SOUL_FIRE, CACTUS, SWEET_BERRY_BUSH, CAMPFIRE, SOUL_CAMPFIRE,
                 POWDER_SNOW, MAGMA_BLOCK, WITHER_ROSE, POINTED_DRIPSTONE, BUBBLE_COLUMN -> true;
            default -> false;
        };
    }
}
