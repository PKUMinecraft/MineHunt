package top.chancelethay.minehunt.game.manager;

import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;
import top.chancelethay.minehunt.utils.SettingsProvider;
import top.chancelethay.minehunt.utils.Settings;
import top.chancelethay.minehunt.game.GameState;
import top.chancelethay.minehunt.game.PlayerRole;
import top.chancelethay.minehunt.game.WinReason;
import top.chancelethay.minehunt.game.listener.LobbyListener;
import top.chancelethay.minehunt.game.listener.TrackingListener;
import top.chancelethay.minehunt.menu.LobbyMenuService;
import top.chancelethay.minehunt.stats.StatsService;
import top.chancelethay.minehunt.utils.MessageService;
import top.chancelethay.minehunt.utils.Tasks;

import java.util.UUID;
import java.util.LinkedList;
import java.util.Queue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;

/**
 * 游戏主控制器
 * 负责管理游戏的整体生命周期状态机（大厅 -> 倒计时 -> 进行中 -> 结束 -> 重置）。
 * 协调各个子模块进行状态转换，并处理游戏循环的核心逻辑。
 */
public final class GameManager {

    private final SettingsProvider settingsProvider;
    private final MessageService msg;
    private final GameWorldManager gameWorldManager;
    private final Tasks tasks;
    private LobbyListener lobbyListener;
    private StatsService statsService;
    private LobbyMenuService lobbyMenuService;
    private final SpawnScatterManager spawnScatterManager;
    private final TrackingListener trackingListener;
    private PlayerRoleManager playerRoleManager;

    private volatile GameState state = GameState.LOBBY;
    private boolean rolesLocked = false;
    private boolean ending = false;

    private BukkitTask countdownTask;
    private int countdownLeft = 0;
    private long roundStartMillis = 0L;
    private BukkitTask disconnectWatchdog;
    // 指南针 PDC 可跨重启保留，不能每次启用都从第 1 局开始编号。
    private final AtomicLong roundId = new AtomicLong(System.currentTimeMillis());
    private BukkitTask postgameDelay;
    private BukkitTask batchTask;
    private BukkitTask rulesTask;
    private volatile boolean stopped;
    private long queuedTeamCheck = -1;

    public GameManager(SettingsProvider settingsProvider,
                       MessageService msg,
                       GameWorldManager gameWorldManager,
                       Tasks tasks,
                       SpawnScatterManager spawnScatterManager,
                       TrackingListener trackingListener,
                       PlayerRoleManager playerRoleManager) {
        this.settingsProvider = settingsProvider;
        this.msg = msg;
        this.gameWorldManager = gameWorldManager;
        this.tasks = tasks;
        this.spawnScatterManager = spawnScatterManager;
        this.trackingListener = trackingListener;
        this.playerRoleManager = playerRoleManager;
    }

    public void setPlayerRoleManager(PlayerRoleManager playerRoleManager) {
        this.playerRoleManager = playerRoleManager;
    }

    public void setLobbyCoordinator(LobbyListener lobbyListener) {
        this.lobbyListener = lobbyListener;
    }

    public void setStatsService(StatsService statsService) {
        this.statsService = statsService;
    }

    public void setLobbyMenuService(LobbyMenuService lobbyMenuService) {
        this.lobbyMenuService = lobbyMenuService;
    }

    void restoreLobbyItem(Player p) {
        if (lobbyMenuService != null && p.isOnline() && p.getWorld().getName().equals(settingsProvider.get().lobbyWorld)) {
            lobbyMenuService.giveLobbyItem(p);
        }
    }

    public GameState getState() {
        return state;
    }

    public boolean isRolesLocked() {
        return rolesLocked;
    }

    public void lockRoles(boolean on) {
        if (state != GameState.STARTING) rolesLocked = on;
    }

    public int getCountdownLeft() {
        return countdownLeft;
    }

    public long getRoundStartMillis() {
        return roundStartMillis;
    }

    public long getRoundId() { return roundId.get(); }

    private void transitionTo(GameState next) {
        state = next;
        playerRoleManager.refreshBoard();
    }

    private boolean current(long expectedRound, GameState expectedState) {
        return !stopped && roundId.get() == expectedRound && state == expectedState;
    }

    private boolean ready(boolean forced) {
        Settings s = settingsProvider.get();
        if (stopped || gameWorldManager.isResetting() || Bukkit.getWorld(s.gameWorld) == null
                || Bukkit.getWorld(s.gameWorld + "_nether") == null
                || Bukkit.getWorld(s.gameWorld + "_the_end") == null) return false;
        int runners = playerRoleManager.getOnlineRunners().size();
        int hunters = playerRoleManager.getOnlineHunters().size();
        return runners > 0 && hunters > 0 && (forced || runners + hunters >= s.autoStartMinPlayers);
    }

    public boolean canStartNow() { return ready(false); }

    public void start() {
        if (state != GameState.LOBBY) {
            msg.broadcast("game.already");
            return;
        }
        if (!canStartNow()) {
            msg.broadcast("game.start.invalid");
            return;
        }
        countdownLeft = settingsProvider.get().autoStartCountdownSec;
        transitionTo(GameState.COUNTDOWN);
        msg.broadcast("game.starting", countdownLeft);
        countdownTask = tasks.repeat(() -> {
            if (state != GameState.COUNTDOWN) return;
            if (!canStartNow()) {
                cancelStartOrCountdown();
            } else if (--countdownLeft <= 0) {
                tasks.cancel(countdownTask);
                countdownTask = null;
                doBeginRunning(false);
            } else if (countdownLeft == 60 || countdownLeft == 30 || countdownLeft == 10 || countdownLeft <= 5) {
                msg.broadcast("game.countdown.countdown", countdownLeft);
            }
        }, 20L, 20L);
    }

    public void extendCountdown(int seconds) {
        if (state != GameState.COUNTDOWN) return;
        countdownLeft += seconds;
        msg.broadcast("game.countdown.extended", seconds, countdownLeft);
    }

    public void forceBeginRound() {
        if (state != GameState.LOBBY && state != GameState.COUNTDOWN) {
            msg.broadcast("game.already");
            return;
        }
        if (!ready(true)) {
            msg.broadcast("game.start.invalid");
            return;
        }
        tasks.cancel(countdownTask);
        countdownTask = null;
        countdownLeft = 0;
        doBeginRunning(true);
    }

    private void doBeginRunning(boolean forced) {
        final long expectedRound = roundId.incrementAndGet();
        transitionTo(GameState.STARTING);
        Settings s = settingsProvider.get();
        boolean lockAfterStart = rolesLocked || s.autoLockRolesOnStart;
        rolesLocked = true;
        ending = false;
        try {
            World gameWorld = Bukkit.getWorld(s.gameWorld);
            gameWorld.setTime(0L);
            gameWorld.setStorm(false);
            gameWorld.setThundering(false);
            gameWorld.setClearWeatherDuration(ThreadLocalRandom.current().nextInt(12000, 180000));
            gameWorld.setThunderDuration(ThreadLocalRandom.current().nextInt(120000, 276000));
            for (String suffix : new String[]{"", "_nether", "_the_end"}) {
                World dim = Bukkit.getWorld(s.gameWorld + suffix);
                dim.setGameRule(GameRules.LOCATOR_BAR, false);
                dim.setGameRule(GameRules.SPECTATORS_GENERATE_CHUNKS, false);
                WorldBorder border = dim.getWorldBorder();
                border.setCenter(0.0, 0.0);
                border.setSize(Math.min(2.0 * s.worldBorderSize, border.getMaxSize()));
            }
            int radius = (int) (gameWorld.getWorldBorder().getSize() / 2.0);
            spawnScatterManager.performSpawnsAsync(gameWorld,
                    () -> !current(expectedRound, GameState.STARTING), () -> {
                if (!current(expectedRound, GameState.STARTING)) return;
                if (!ready(true)) {
                    failStart(expectedRound, "A team or dimension disappeared during scatter");
                    return;
                }
                playerRoleManager.snapshotRoundParticipants();
                roundStartMillis = System.currentTimeMillis();
                rolesLocked = lockAfterStart;
                transitionTo(GameState.RUNNING);
                disconnectWatchdog = tasks.repeat(() -> {
                    if (current(expectedRound, GameState.RUNNING)) playerRoleManager.checkTimeouts();
                }, 20L, 20L);
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (!current(expectedRound, GameState.RUNNING)) return;
                    try {
                        playerRoleManager.applyGameStartAttributes(p);
                    } catch (RuntimeException ex) {
                        tasks.getPlugin().getLogger().log(Level.WARNING, "Start attributes: " + p.getName(), ex);
                    }
                }
                msg.broadcast(forced ? "forcestart.begun" : "game.begun");
                rulesTask = tasks.later(() -> {
                    if (current(expectedRound, GameState.RUNNING)) msg.broadcastList("rules.announce", radius);
                }, 200L);
            }, reason -> failStart(expectedRound, reason));
        } catch (RuntimeException ex) {
            failStart(expectedRound, ex.toString());
        }
    }

    private void failStart(long expectedRound, String reason) {
        if (!current(expectedRound, GameState.STARTING)) return;
        roundId.incrementAndGet();
        tasks.getPlugin().getLogger().warning("Start failed: " + reason);
        returnToLobby();
        msg.broadcast("game.start.failed", reason);
    }

    public void cancelStartOrCountdown() {
        if (state != GameState.COUNTDOWN && state != GameState.STARTING) return;
        tasks.cancel(countdownTask);
        countdownTask = null;
        countdownLeft = 0;
        roundId.incrementAndGet();
        returnToLobby();
        msg.broadcast("game.countdown.cancelled");
    }

    private void returnToLobby() {
        boolean scattered = state == GameState.STARTING;
        rolesLocked = false;
        transitionTo(GameState.LOBBY);
        if (!scattered) return;
        Settings s = settingsProvider.get();
        Location lobby = s.getLobbySpawn(Bukkit.getWorld(s.lobbyWorld));
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (playerRoleManager.isGameWorld(p.getWorld()) && playerRoleManager.isActiveCompetitor(p.getUniqueId())) {
                playerRoleManager.safeTeleport(p, lobby);
            }
        }
    }

    public void tryEnd(WinReason reason) { tryEnd(reason, null); }

    public void tryEnd(WinReason reason, Location contextLoc) {
        long expectedRound = getRoundId();
        GameState observed = state;
        if (observed != GameState.RUNNING && !(reason == WinReason.UNKNOWN
                && (observed == GameState.COUNTDOWN || observed == GameState.STARTING))) return;
        if (!Bukkit.isPrimaryThread()) {
            tasks.run(() -> {
                if (current(expectedRound, observed)) tryEnd(reason, contextLoc);
            });
            return;
        }
        if (observed != GameState.RUNNING) cancelStartOrCountdown();
        else if (!ending && !stopped) endInternal(reason, contextLoc);
    }

    public void checkVictoryConditions() {
        if (state != GameState.RUNNING || ending) return;
        if (!playerRoleManager.hasAnyRunnerAlive()) tryEnd(WinReason.HUNTERS_WIN);
        else if (!playerRoleManager.hasAnyHunterAlive()) tryEnd(WinReason.Runners_Hunters_All_Gone);
    }

    private void endInternal(WinReason reason, Location contextLoc) {
        ending = true;
        transitionTo(GameState.ENDED);
        long expectedRound = getRoundId();
        roundStartMillis = 0L;
        tasks.cancel(disconnectWatchdog);
        tasks.cancel(rulesTask);
        if (trackingListener != null) trackingListener.onRoundEnd();
        try {
            if (statsService != null) statsService.recordRoundEnd(playerRoleManager.getRoundParticipantsSnapshot(), reason);
            Settings s = settingsProvider.get();
            for (World w : Bukkit.getWorlds()) {
                if (s.isManagedGameWorld(w.getName())) w.setGameRule(GameRules.SPECTATORS_GENERATE_CHUNKS, true);
            }
            World main = Bukkit.getWorld(s.gameWorld);
            Location view = main == null ? null : main.getSpawnLocation();
            switch (reason) {
                case HUNTERS_WIN -> {
                    if (contextLoc != null) view = contextLoc;
                    msg.broadcast("runner.all.dead");
                }
                case Runners_Hunters_All_Gone -> msg.broadcast("hunter.all.dead");
                case RUNNERS_Kill_Dragon -> {
                    World end = Bukkit.getWorld(s.gameWorld + "_the_end");
                    if (end != null) view = new Location(end, 0.5, 70, 0.5);
                    msg.broadcast("enderdragon.dead");
                }
                case UNKNOWN -> { }
            }
            playerRoleManager.setGlobalEndSpectateLocation(view);
            msg.broadcast("game.ended");
            Queue<UUID> queue = new LinkedList<>();
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (playerRoleManager.isParticipant(p.getUniqueId())) {
                    p.setInvulnerable(false);
                    queue.add(p.getUniqueId());
                }
            }
            batchTask = tasks.repeat(() -> {
                if (!current(expectedRound, GameState.ENDED)) return;
                for (int i = 0; i < 5 && !queue.isEmpty(); i++) {
                    Player p = Bukkit.getPlayer(queue.remove());
                    if (p != null && !p.isDead()) playerRoleManager.setRole(p, PlayerRole.SPECTATOR, false);
                }
                if (queue.isEmpty()) {
                    tasks.cancel(batchTask);
                    playerRoleManager.refreshBoard();
                }
            }, 1L);
        } finally {
            startPostgameAndReset(expectedRound);
        }
    }

    private void startPostgameAndReset(long expectedRound) {
        Settings snap = settingsProvider.get();
        int delay = snap.postgameSendBackDelaySec;
        msg.broadcast("game.post.reset.schedule", delay);
        postgameDelay = tasks.later(() -> {
            if (current(expectedRound, GameState.ENDED)) evacuateAndPromote(expectedRound);
        }, delay * 20L);
        prepareIfNeeded(snap);
    }

    private void prepareIfNeeded(Settings snap) {
        if (!gameWorldManager.isNextReady() && !gameWorldManager.isNextPreparing()) {
            gameWorldManager.prepareNextWorlds(snap, snap.resetRandomSeedEachRound);
        }
    }

    private void evacuateAndPromote(long expectedRound) {
        tasks.cancel(batchTask);
        transitionTo(GameState.RESETTING);
        Settings snap = settingsProvider.get();
        Queue<UUID> queue = new LinkedList<>();
        for (Player p : Bukkit.getOnlinePlayers()) queue.add(p.getUniqueId());
        batchTask = tasks.repeat(() -> {
            if (!current(expectedRound, GameState.RESETTING)) return;
            try {
                World lobby = Bukkit.getWorld(snap.lobbyWorld);
                if (lobby == null) throw new IllegalStateException("Missing lobby: " + snap.lobbyWorld);
                for (int i = 0; i < 5 && !queue.isEmpty(); i++) {
                    Player p = Bukkit.getPlayer(queue.remove());
                    if (p == null) continue;
                    if (!playerRoleManager.sendToLobby(p) || p.getWorld() != lobby) {
                        throw new IllegalStateException("Lobby teleport failed: " + p.getName());
                    }
                }
                if (queue.isEmpty()) {
                    tasks.cancel(batchTask);
                    playerRoleManager.refreshBoard();
                    gameWorldManager.promoteWhenReady(snap, this::onWorldResetDone, this::onWorldResetFailed);
                }
            } catch (RuntimeException ex) {
                onWorldResetFailed(ex.toString());
            }
        }, 1L);
    }

    private void onWorldResetFailed(String reason) {
        if (stopped || state != GameState.RESETTING) return;
        tasks.cancel(batchTask);
        transitionTo(GameState.RESET_FAILED);
        tasks.getPlugin().getLogger().severe("World reset failed: " + reason);
        msg.broadcast("game.reset.failed", reason);
    }

    public boolean retryReset() {
        if (stopped || state != GameState.RESET_FAILED) return false;
        evacuateAndPromote(getRoundId());
        prepareIfNeeded(settingsProvider.get());
        return true;
    }

    private void onWorldResetDone() {
        if (stopped || state != GameState.RESETTING) return;
        playerRoleManager.resetRoundState();
        rolesLocked = false;
        ending = false;
        transitionTo(GameState.LOBBY);
        msg.broadcast("game.reset.done");
        if (lobbyListener != null) lobbyListener.autoAssignAllLobbyPlayers();
        Bukkit.getOnlinePlayers().forEach(this::restoreLobbyItem);
        onTeamsChanged();
    }

    public void handleLobbyQuit(int onlineAfterQuit) {
        if (state == GameState.COUNTDOWN && (onlineAfterQuit < settingsProvider.get().autoStartMinPlayers || !canStartNow())) cancelStartOrCountdown();
        else if (state == GameState.STARTING && !ready(true)) cancelStartOrCountdown();
    }

    public void onTeamsChanged() {
        long expectedRound = getRoundId();
        if (queuedTeamCheck == expectedRound) return;
        queuedTeamCheck = expectedRound;
        tasks.run(() -> {
            if (queuedTeamCheck == expectedRound) queuedTeamCheck = -1;
            if (stopped || getRoundId() != expectedRound) return;
            if (state == GameState.COUNTDOWN && !canStartNow()) cancelStartOrCountdown();
            else if (state == GameState.LOBBY && canStartNow()) {
                msg.broadcast("auto.threshold", settingsProvider.get().autoStartCountdownSec);
                start();
            }
        });
    }

    public boolean isLateJoinAllowed() {
        return state == GameState.RUNNING && System.currentTimeMillis() - roundStartMillis < 1_800_000L;
    }

    public void shutdown() {
        stopped = true;
        roundId.incrementAndGet();
        tasks.cancel(countdownTask);
        tasks.cancel(disconnectWatchdog);
        tasks.cancel(postgameDelay);
        tasks.cancel(batchTask);
        tasks.cancel(rulesTask);
        if (playerRoleManager != null) {
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (playerRoleManager.isActiveCompetitor(p.getUniqueId())) p.setInvulnerable(false);
            }
        }
    }
}
