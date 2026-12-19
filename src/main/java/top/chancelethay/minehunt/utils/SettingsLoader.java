package top.chancelethay.minehunt.utils;

import org.bukkit.Difficulty;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.logging.Logger;

/** 在发布配置快照前校验世界名，并将数值限制在可用范围内。 */
public final class SettingsLoader {
    private static final Set<String> RESERVED = Set.of(
            "world", "world_nether", "world_the_end", "overworld", "the_nether", "the_end");
    private static final List<String> SUFFIXES = List.of(
            "", "_nether", "_the_end", "_next", "_next_nether", "_next_the_end");

    private SettingsLoader() {}

    public static Settings load(JavaPlugin plugin) {
        plugin.saveDefaultConfig();
        return loadFromConfig(plugin.getConfig(), plugin.getLogger());
    }

    public static Settings loadFromConfig(FileConfiguration c, Logger log) {
        String lobby = c.getString("lobby.world", "world");
        String game = c.getString("game.world", "minehunt_game");
        validate(lobby, game);

        String locale = c.getString("locale", "zh_CN");
        if (!locale.matches("[A-Za-z0-9_-]+")) {
            log.warning("Invalid locale '" + locale + "', using zh_CN");
            locale = "zh_CN";
        }
        String rawDifficulty = c.getString("world.difficulty", "normal");
        Difficulty difficulty;
        try {
            difficulty = Difficulty.valueOf(rawDifficulty.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            log.warning("Invalid world.difficulty '" + rawDifficulty + "', using NORMAL");
            difficulty = Difficulty.NORMAL;
        }

        return new Settings(
                lobby, game,
                bounded(c, log, "game.disconnectGraceSeconds", 120, 0, 86400),
                c.getBoolean("auto.lockRolesOnStart", true),
                bounded(c, log, "reset.postgameSendBackDelaySec", 90, 1, 3600),
                c.getBoolean("reset.blockStartWhileResetting", true),
                c.getBoolean("reset.randomSeedEachRound", true),
                bounded(c, log, "auto.minPlayers", 2, 2, 500),
                bounded(c, log, "auto.countdownSeconds", 90, 5, 3600),
                c.getBoolean("auto.assignOnJoin", true),
                c.getBoolean("lobby.spawn.enabled", false),
                finite(c, log, "lobby.spawn.x", 0.5),
                finite(c, log, "lobby.spawn.y", 64.0),
                finite(c, log, "lobby.spawn.z", 0.5),
                angle(c, log, "lobby.spawn.fixedYaw"),
                angle(c, log, "lobby.spawn.fixedPitch"),
                c.getString("messages.prefix", "&7[&aMineHunt&7]&r "),
                locale,
                bounded(c, log, "scatter.runnerRingRadius", 180, 16, 10000),
                bounded(c, log, "scatter.runnerRingJitter", 24, 0, 5000),
                bounded(c, log, "scatter.hunterCenterScatterRadius", 8, 0, 256),
                bounded(c, log, "scatter.maxTries", 30, 1, 100),
                bounded(c, log, "world.preloadRadiusBlocks", 640, 0, 10000),
                worldBorderRadius(c, log),
                difficulty,
                c.getBoolean("compatibility.useExternalChat", true),
                c.getBoolean("compatibility.useExternalTab", true),
                c.getBoolean("game.disablePrivateChat", true),
                bounded(c, log, "lobby.voidRescueY", -10, -256, 320),
                ratio(c, log, "game.blockExplosionDamageMultiplier", 0.3),
                ratio(c, log, "game.lavaDamageMultiplier", 0.7),
                c.getBoolean("game.piglinPearlBoostEnabled", true),
                ratio(c, log, "game.piglinPearlChance", 0.15),
                bounded(c, log, "compass.cooldownMillis", 350, 100, 10000)
        );
    }

    static int worldBorderRadius(FileConfiguration c, Logger log) {
        return bounded(c, log, "world.worldBorderSize", 5760, 64, 29999900);
    }

    private static void validate(String lobby, String game) {
        if (lobby.isBlank() || lobby.contains("/") || lobby.contains("\\") || lobby.contains("..")) {
            throw new IllegalArgumentException("lobby.world must be non-blank and cannot contain /, \\ or ..");
        }
        if (!game.matches("[A-Za-z0-9_-]{1,48}")) {
            throw new IllegalArgumentException("Invalid game.world '" + game + "', expected [A-Za-z0-9_-]{1,48}");
        }
        for (String suffix : SUFFIXES) {
            String name = game + suffix;
            if (name.equalsIgnoreCase(lobby)) {
                throw new IllegalArgumentException("game.world '" + game + "' conflicts with lobby.world '" + lobby + "'");
            }
            if (RESERVED.contains(name.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("game.world '" + game + "' uses reserved world name '" + name + "'");
            }
        }
    }

    private static double finite(FileConfiguration c, Logger log, String key, double fallback) {
        Object raw = c.get(key, fallback);
        if (raw instanceof Number n && Double.isFinite(n.doubleValue())) return n.doubleValue();
        log.warning("Invalid " + key + " '" + raw + "', using " + fallback);
        return fallback;
    }

    private static float angle(FileConfiguration c, Logger log, String key) {
        float value = (float) finite(c, log, key, 0);
        if (Float.isFinite(value)) return value;
        log.warning(key + " exceeds float range, using 0");
        return 0;
    }

    private static int bounded(FileConfiguration c, Logger log, String key, int fallback, int min, int max) {
        double value = finite(c, log, key, fallback);
        int result = (int) Math.clamp(value, min, max);
        if (result != value) log.warning(key + " adjusted from " + value + " to " + result);
        return result;
    }

    private static double ratio(FileConfiguration c, Logger log, String key, double fallback) {
        double value = finite(c, log, key, fallback);
        double result = Math.clamp(value, 0.0, 1.0);
        if (result != value) log.warning(key + " adjusted from " + value + " to " + result);
        return result;
    }
}
