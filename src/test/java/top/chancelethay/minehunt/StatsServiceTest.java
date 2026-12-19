package top.chancelethay.minehunt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.chancelethay.minehunt.game.PlayerRole;
import top.chancelethay.minehunt.game.WinReason;
import top.chancelethay.minehunt.stats.StatsService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static top.chancelethay.minehunt.game.PlayerRole.*;

class StatsServiceTest {
    @TempDir Path directory;
    private final UUID hunter = UUID.randomUUID(), runner = UUID.randomUUID();
    private final Map<UUID, PlayerRole> roles = Map.of(hunter, HUNTER, runner, RUNNER);

    private Path file() { return directory.resolve("stats.yml"); }
    private StatsService service() { return new StatsService(file().toFile(), Logger.getAnonymousLogger()); }

    private void record(StatsService stats) {
        stats.recordKill(hunter, HUNTER, RUNNER);
        stats.recordKill(runner, RUNNER, HUNTER);
        stats.recordRoundEnd(roles, WinReason.HUNTERS_WIN);
        stats.recordRoundEnd(roles, WinReason.RUNNERS_Kill_Dragon);
    }

    private void assertRestored(StatsService original) {
        var loaded = service();
        try {
            for (UUID id : roles.keySet()) {
                var stats = loaded.getStatsReadOnly(id);
                assertEquals(2, stats.getGames());
                assertEquals(1, stats.getWins());
                assertEquals(id.equals(hunter) ? 1 : 0, stats.getHunterWins());
                assertEquals(id.equals(runner) ? 1 : 0, stats.getRunnerWins());
                assertEquals(id.equals(hunter) ? 1 : 0, stats.getHunterKills());
                assertEquals(id.equals(runner) ? 1 : 0, stats.getRunnerKills());
                var recent = loaded.getRecent(id, 5);
                assertEquals(2, recent.size());
                assertEquals(id.equals(hunter) ? StatsService.MatchResult.LOSS : StatsService.MatchResult.WIN, recent.getFirst().result);
                for (int i = 0; i < 2; i++) {
                    var expected = original.getRecent(id, 5).get(i);
                    var actual = recent.get(i);
                    assertEquals(expected.timeMillis, actual.timeMillis);
                    assertEquals(expected.role, actual.role);
                    assertEquals(expected.result, actual.result);
                    assertEquals(expected.reason, actual.reason);
                }
            }
        } finally { loaded.shutdown(); }
    }

    @Test void atomicallyReplacesAndRestoresAllFields() {
        var stats = service();
        try {
            stats.save();
            record(stats);
            stats.save();
            assertTrue(Files.isRegularFile(file()));
            assertFalse(Files.exists(directory.resolve("stats.yml.tmp")));
        } finally { stats.shutdown(); }
        assertRestored(stats);
    }

    @Test void corruptFileIsBackedUpAndProtectedEvenAfterNewWrites() throws Exception {
        String damaged = "data: [unterminated";
        Files.writeString(file(), damaged);
        var stats = service();
        try {
            record(stats);
            stats.save();
            assertEquals(damaged, Files.readString(file()));
        } finally { stats.shutdown(); }
        assertEquals(damaged, Files.readString(file()));
        try (var paths = Files.list(directory)) {
            var backups = paths.filter(p -> p.getFileName().toString().startsWith("stats.yml.corrupt.")).toList();
            assertEquals(1, backups.size());
            assertEquals(damaged, Files.readString(backups.getFirst()));
        }
    }

    @Test void readOnlyLookupDoesNotCreatePlayer() {
        var stats = service();
        try {
            var absent = stats.getStatsReadOnly(runner);
            assertTrue(stats.getRecent(runner, 5).isEmpty());
            assertNotSame(absent, stats.getStats(runner));
            stats.recordKill(runner, RUNNER, HUNTER);
            assertEquals(0, absent.getRunnerKills());
            assertEquals(1, stats.getStatsReadOnly(runner).getRunnerKills());
        } finally { stats.shutdown(); }
    }

    @Test void concurrentSavesAndShutdownPreserveFinalSnapshot() throws Exception {
        var stats = service();
        record(stats);
        try (var pool = Executors.newFixedThreadPool(6)) {
            var gate = new CyclicBarrier(6);
            List<Future<?>> jobs = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                boolean closing = i == 0;
                jobs.add(pool.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    if (closing) stats.shutdown();
                    else for (int n = 0; n < 30; n++) stats.saveAsync();
                    return null;
                }));
            }
            for (var job : jobs) job.get(15, TimeUnit.SECONDS);
        } finally { stats.shutdown(); }
        assertRestored(stats);
    }
}
