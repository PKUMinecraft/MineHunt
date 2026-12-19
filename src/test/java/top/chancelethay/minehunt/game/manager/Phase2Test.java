package top.chancelethay.minehunt.game.manager;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.chancelethay.minehunt.game.PlayerRole;
import top.chancelethay.minehunt.utils.MessageService;
import top.chancelethay.minehunt.utils.Settings;
import top.chancelethay.minehunt.utils.SettingsLoader;
import top.chancelethay.minehunt.utils.SettingsProvider;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

public class Phase2Test {
    @TempDir Path temp;

    private Settings settings(int grace) {
        var config = new YamlConfiguration();
        config.set("game.world", "hunt");
        config.set("lobby.world", "lobby");
        config.set("game.disconnectGraceSeconds", grace);
        return SettingsLoader.loadFromConfig(config, Logger.getAnonymousLogger());
    }

    private WorldSwap worlds() {
        return new WorldSwap(temp.toFile(), settings(10));
    }

    private Path dimension(String name) throws IOException {
        Path dir = temp.resolve(name);
        Path data = Files.createDirectories(dir.resolve("data/minecraft"));
        Files.writeString(data.resolve("world_gen_settings.dat"), name);
        WorldSwap.mark(dir);
        return dir;
    }

    @Test public void rejectsUnsafeAndUnownedDirectories() throws Exception {
        var files = worlds();
        for (String name : List.of("..", "../escape", "a/b", "world", "LOBBY", "overworld", "the_nether", "the_end")) {
            assertThrows(SecurityException.class, () -> files.resolve(name));
        }
        Path unknown = Files.createDirectory(files.resolve("hunt_next"));
        assertThrows(IOException.class, files::clearNext);
        assertTrue(Files.isDirectory(unknown));
    }

    @Test public void rejectsIncompleteNextBeforeMovingActive() throws Exception {
        var files = worlds();
        Path main = dimension("hunt");
        dimension("hunt_next");
        dimension("hunt_next_nether");
        WorldSwap.mark(Files.createDirectory(files.resolve("hunt_next_the_end")));
        assertThrows(IOException.class, files::promote);
        assertTrue(Files.isDirectory(main));
        assertTrue(Files.isDirectory(files.resolve("hunt_next")));
    }

    @Test public void failedRenameUndoesBothBackupAndPromotion() throws Exception {
        var files = worlds();
        Path main = dimension("hunt"), next = dimension("hunt_next");
        Path backup = files.resolve("hunt_backup_1");
        Path occupied = dimension("occupied");
        Path other = dimension("hunt_next_nether");
        assertThrows(IOException.class, () -> WorldSwap.execute(
                List.of(main, next, other), List.of(backup, main, occupied)));
        assertEquals("hunt", Files.readString(main.resolve("data/minecraft/world_gen_settings.dat")));
        assertTrue(Files.exists(next));
        assertTrue(Files.exists(other));
        assertFalse(Files.exists(backup));
    }

    @Test public void recoversInterruptedGroupThenPromotesAndCleans() throws Exception {
        var files = worlds();
        for (String suffix : WorldSwap.SUFFIXES) {
            Path dir = dimension("hunt" + suffix);
            Files.move(dir, files.resolve("hunt" + suffix + "_backup_tx"));
            dimension("hunt_next" + suffix);
        }
        Files.move(files.resolve("hunt_next"), files.resolve("hunt"));
        assertTrue(files.recoverInterruptedSwapIfAny().isEmpty());
        for (String suffix : WorldSwap.SUFFIXES) {
            assertEquals("hunt" + suffix, Files.readString(files.resolve("hunt" + suffix).resolve("data/minecraft/world_gen_settings.dat")));
        }
        var backups = files.promote();
        assertEquals(3, backups.size());
        assertTrue(files.recoverInterruptedSwapIfAny().containsAll(backups));
        for (Path backup : backups) {
            WorldSwap.deleteWorldFolder(backup);
            assertFalse(Files.exists(backup));
        }
        for (String suffix : WorldSwap.SUFFIXES) {
            assertEquals("hunt_next" + suffix, Files.readString(files.resolve("hunt" + suffix).resolve("data/minecraft/world_gen_settings.dat")));
        }
    }

    @Test public void graceNeverRefreshesAndExpiresAtDeadline() throws Exception {
        var provider = new SettingsProvider(settings(60));
        var roles = new PlayerRoleManager(null, null, null, provider, null, null);
        UUID id = UUID.randomUUID();
        assertEquals(60000L, roles.suspendPlayer(id, "a"));
        assertTrue(roles.isWithinDisconnectGrace(id));
        Thread.sleep(20);
        long remaining = roles.suspendPlayer(id, "a");
        assertTrue(remaining < 60000L);
        assertEquals(PlayerRoleManager.ResumeStatus.RESUMED, roles.tryResumePlayerStatus(id));
        assertFalse(roles.isWithinDisconnectGrace(id));
        assertTrue(roles.getRemainingGrace(id) <= remaining);
        assertEquals(PlayerRoleManager.ResumeStatus.NOT_SUSPENDED, roles.tryResumePlayerStatus(id));
        provider.update(settings(0));
        UUID another = UUID.randomUUID();
        assertEquals(0L, roles.suspendPlayer(another, "b"));
        assertFalse(roles.isWithinDisconnectGrace(another));
        assertEquals(PlayerRoleManager.ResumeStatus.EXPIRED, roles.tryResumePlayerStatus(another));
        assertEquals(0L, roles.getRemainingGrace(another));
    }

    @Test public void participantSnapshotSurvivesQuitAndClearsOnReset() {
        var roles = new PlayerRoleManager(null, null, null, new SettingsProvider(settings(60)), null, null);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        roles.recordParticipant(a, PlayerRole.RUNNER);
        roles.recordParticipant(b, PlayerRole.SPECTATOR);
        roles.clearPlayer(a);
        assertTrue(roles.isParticipant(a));
        assertFalse(roles.isParticipant(b));
        var snap = roles.getRoundParticipantsSnapshot();
        assertThrows(UnsupportedOperationException.class, snap::clear);
        roles.resetRoundState();
        assertFalse(roles.isParticipant(a));
        assertEquals(Map.of(a, PlayerRole.RUNNER), snap);
    }

    @Test public void bothLanguagesContainPhaseTwoMessages() throws Exception {
        for (String locale : List.of("en_US", "zh_CN")) {
            try (var reader = Files.newBufferedReader(Path.of("src/main/resources/lang/" + locale + ".yml"))) {
                var messages = MessageService.parseYaml(reader);
                for (String key : List.of("game.reset.failed", "game.start.failed", "cmd.join.failed",
                        "cmd.join.starting_blocked", "cmd.join.forfeit_broadcast", "cmd.join.already_eliminated",
                        "spec.hunter.death", "spec.quit.runner", "spec.quit.hunter", "compass.inventory_full",
                        "menu.state.starting", "menu.state.reset_failed", "cmd.reset.retrying", "cmd.reset.not_needed")) {
                    assertTrue(messages.containsKey(key), locale + " missing " + key);
                }
                assertTrue(messages.get("game.reset.failed").toString().contains("{0}"));
            }
        }
    }
}
