package top.chancelethay.minehunt;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import top.chancelethay.minehunt.utils.SettingsLoader;

import java.io.File;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class SettingsLoaderTest {
    private final Logger log = Logger.getAnonymousLogger();

    private YamlConfiguration defaults() throws Exception {
        var config = new YamlConfiguration();
        config.load(new File("src/main/resources/config.yml"));
        return config;
    }

    @Test void bundledDefaultsAreAcceptedWithoutAdjustment() throws Exception {
        var c = defaults();
        var s = SettingsLoader.loadFromConfig(c, log);
        assertEquals(c.getString("game.world"), s.gameWorld);
        assertEquals(c.getString("lobby.world"), s.lobbyWorld);
        assertEquals(c.getString("locale"), s.localeTag);
        assertEquals(c.getInt("game.disconnectGraceSeconds"), s.disconnectGraceSeconds);
        assertEquals(c.getInt("auto.countdownSeconds"), s.autoStartCountdownSec);
        assertEquals(c.getInt("world.worldBorderSize"), s.worldBorderSize);
        assertEquals(c.getInt("compass.cooldownMillis"), s.compassCooldownMillis);
        assertEquals(c.getDouble("game.lavaDamageMultiplier"), s.lavaDamageMultiplier);
        assertEquals(c.getDouble("lobby.spawn.x"), s.lobbySpawnX);
        assertEquals(c.getBoolean("auto.assignOnJoin"), s.autoAssignOnJoin);
        assertEquals(c.getString("world.difficulty"), s.gameDifficulty.name().toLowerCase(java.util.Locale.ROOT));
    }

    @Test void rejectsReservedUnsafeAndOverlappingWorlds() throws Exception {
        var c = defaults();
        c.set("lobby.world", "hub");
        for (var name : List.of("world", "overworld", "../escape", "hub", "HUB")) {
            c.set("game.world", name);
            assertThrows(IllegalArgumentException.class, () -> SettingsLoader.loadFromConfig(c, log), name);
        }
        c.set("game.world", "hunt");
        c.set("lobby.world", "hunt_next_nether");
        assertThrows(IllegalArgumentException.class, () -> SettingsLoader.loadFromConfig(c, log));
    }

    @Test void clampsAndReplacesNonFiniteValues() throws Exception {
        var c = defaults();
        c.set("world.worldBorderSize", 0);
        c.set("game.disconnectGraceSeconds", -5);
        c.set("auto.countdownSeconds", 1);
        c.set("lobby.spawn.x", Double.NaN);
        c.set("game.lavaDamageMultiplier", Double.NaN);
        c.set("compass.cooldownMillis", Long.MAX_VALUE);
        var s = SettingsLoader.loadFromConfig(c, log);
        assertEquals(64, s.worldBorderSize);
        assertEquals(0, s.disconnectGraceSeconds);
        assertEquals(5, s.autoStartCountdownSec);
        assertEquals(0.5, s.lobbySpawnX);
        assertEquals(0.7, s.lavaDamageMultiplier);
        assertEquals(10000, s.compassCooldownMillis);
    }
}
