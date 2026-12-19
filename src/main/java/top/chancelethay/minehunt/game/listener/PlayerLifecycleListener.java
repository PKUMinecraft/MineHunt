package top.chancelethay.minehunt.game.listener;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.ItemStack;
import top.chancelethay.minehunt.menu.LobbyMenuService;
import top.chancelethay.minehunt.utils.SettingsProvider;
import top.chancelethay.minehunt.game.manager.PlayerRoleManager.ResumeStatus;
import top.chancelethay.minehunt.game.GameState;
import top.chancelethay.minehunt.game.PlayerRole;
import top.chancelethay.minehunt.game.manager.GameManager;
import top.chancelethay.minehunt.game.manager.PlayerRoleManager;
import top.chancelethay.minehunt.stats.StatsService;
import top.chancelethay.minehunt.utils.MessageService;
import top.chancelethay.minehunt.utils.Tasks;

import java.util.*;

/**
 * 玩家生命周期监听器
 * 负责处理玩家的加入、退出、死亡、重生以及物品交互事件。
 * 协调角色状态的恢复和清理。
 */
public final class PlayerLifecycleListener implements Listener {

    private final GameManager gameManager;
    private final MessageService msg;
    private final LobbyListener lobbyListener;
    private final TrackingListener trackingListener;
    private final SettingsProvider settingsProvider;
    private final PlayerRoleManager playerRoleManager;
    private final Tasks tasks;
    private final LobbyMenuService lobbyMenuService;
    private final StatsService statsService;


    public PlayerLifecycleListener(GameManager gameManager,
                                   MessageService msg,
                                   LobbyListener lobbyListener,
                                   TrackingListener trackingListener,
                                   SettingsProvider settingsProvider,
                                   PlayerRoleManager playerRoleManager,
                                   Tasks tasks,
                                   LobbyMenuService lobbyMenuService,
                                   StatsService statsService) {
        this.gameManager = gameManager;
        this.msg = msg;
        this.lobbyListener = lobbyListener;
        this.trackingListener = trackingListener;
        this.settingsProvider = settingsProvider;
        this.playerRoleManager = playerRoleManager;
        this.tasks = tasks;
        this.lobbyMenuService = lobbyMenuService;
        this.statsService = statsService;
    }

    /**
     * 玩家加入时按「当前游戏阶段 × 既有角色」恢复其身份：
     * 进行中的参赛者尝试用剩余宽限时间断线重连，超时则转旁观；结算阶段进旁观；
     * 大厅/倒计时阶段恢复原队或按需自动分配。最后据所在世界发放/收回大厅菜单物品。
     */
    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void onJoin(PlayerJoinEvent e) {
        final Player p = e.getPlayer();
        final UUID id = p.getUniqueId();

        ResumeStatus status = playerRoleManager.tryResumePlayerStatus(id);
        if (status == ResumeStatus.EXPIRED && gameManager.getState() == GameState.RUNNING) {
            playerRoleManager.eliminateAndCheckEnd(id, playerRoleManager.getRole(id), null, p.getName());
        }
        long expectedRound = gameManager.getRoundId();
        tasks.run(() -> {
            if (!p.isOnline() || Bukkit.getPlayer(id) != p) return;
            GameState state = gameManager.getState();
            PlayerRole role = playerRoleManager.getRole(id);
            switch (state) {
                case RUNNING -> {
                    if (playerRoleManager.isActiveCompetitor(id)) {
                        if (status == ResumeStatus.RESUMED && expectedRound == gameManager.getRoundId()) {
                            playerRoleManager.setRole(p, role, false, true, true);
                            msg.send(p, "game.rejoin.grace", playerRoleManager.getRemainingGrace(id) / 1000);
                        }
                    } else if (role == PlayerRole.SPECTATOR || playerRoleManager.hasParticipatedThisRound(id)) {
                        playerRoleManager.setRole(p, PlayerRole.SPECTATOR);
                        msg.send(p, "spec.rejoin.spectator");
                    } else playerRoleManager.setRole(p, PlayerRole.LOBBY);
                }
                case ENDED -> playerRoleManager.setRole(p, playerRoleManager.isParticipant(id)
                        || role == PlayerRole.SPECTATOR ? PlayerRole.SPECTATOR : PlayerRole.LOBBY);
                case LOBBY, COUNTDOWN -> {
                    playerRoleManager.setRole(p, role);
                    if (role == PlayerRole.LOBBY) {
                        lobbyListener.assignOnJoin(id);
                        if (playerRoleManager.isActiveCompetitor(id)) {
                            msg.send(p, "autoassign.assigned", playerRoleManager.getRole(id).name());
                        }
                    }
                }
                case STARTING -> {
                    if (role == PlayerRole.LOBBY) playerRoleManager.setRole(p, role);
                }
                case RESETTING, RESET_FAILED -> playerRoleManager.setRole(p, PlayerRole.LOBBY);
            }
            if (isLobbyWorld(p.getWorld())) lobbyMenuService.giveLobbyItem(p);
            else lobbyMenuService.removeLobbyItem(p);
        });
    }

    @EventHandler(priority = EventPriority.NORMAL)
    public void onWorldChange(PlayerChangedWorldEvent e) {
        Player p = e.getPlayer();
        if (lobbyMenuService == null) return;
        if (isLobbyWorld(p.getWorld())) {
            p.setInvulnerable(false);
            lobbyMenuService.giveLobbyItem(p);
        } else {
            lobbyMenuService.removeLobbyItem(p);
        }
    }

    private boolean isLobbyWorld(org.bukkit.World world) {
        return world != null && world.getName().equalsIgnoreCase(settingsProvider.get().lobbyWorld);
    }

    /**
     * 玩家退出时的处理：进行中的参赛者进入断线宽限期（{@code suspendPlayer}）并广播倒计时，
     * 大厅/倒计时阶段则直接清除其数据，并触发开局/人数判定。
     */
    @EventHandler(priority = EventPriority.NORMAL)
    public void onQuit(PlayerQuitEvent e) {
        final Player p = e.getPlayer();
        final UUID id = p.getUniqueId();
        final String quitName = p.getName();
        final GameState st = gameManager.getState();

        p.setInvulnerable(false);
        trackingListener.onPlayerQuit(id);
        PlayerRole role = playerRoleManager.getRole(id);
        if (st == GameState.RUNNING && playerRoleManager.isActiveCompetitor(id)) {
            playerRoleManager.rememberGameLocationIfRelevant(p);
            long remaining = playerRoleManager.suspendPlayer(id, quitName);
            msg.broadcast(role == PlayerRole.RUNNER ? "spec.quit.runner" : "spec.quit.hunter", quitName, remaining / 1000);
        } else {
            playerRoleManager.clearPlayer(id);
        }
        long expectedRound = gameManager.getRoundId();
        tasks.run(() -> {
            if (expectedRound != gameManager.getRoundId()) return;
            if (Bukkit.getPlayer(id) == null) playerRoleManager.handleQuit(p, role);
            if (st == GameState.LOBBY || st == GameState.COUNTDOWN || st == GameState.STARTING) {
                gameManager.handleLobbyQuit(Bukkit.getOnlinePlayers().size());
                if (expectedRound == gameManager.getRoundId()) gameManager.onTeamsChanged();
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent e) {
        Player p = e.getEntity();
        UUID id = p.getUniqueId();
        boolean inGame = playerRoleManager.isGameWorld(p.getWorld());
        if (!inGame && !isLobbyWorld(p.getWorld())) return;
        if (inGame && gameManager.getState() == GameState.RUNNING && playerRoleManager.isActiveCompetitor(id)) {
            PlayerRole role = playerRoleManager.getRole(id);
            playerRoleManager.rememberGameLocationIfRelevant(p);
            Player killer = p.getKiller();
            if (killer != null && killer != p && playerRoleManager.isActiveCompetitor(killer.getUniqueId())) {
                statsService.recordKill(killer.getUniqueId(), playerRoleManager.getRole(killer.getUniqueId()), role);
            }
            if (role == PlayerRole.RUNNER) playerRoleManager.eliminateAndCheckEnd(id, role, p, p.getName());
        }
        tasks.later(() -> {
            if (p.isOnline() && p.isDead() && (isLobbyWorld(p.getWorld()) || playerRoleManager.isGameWorld(p.getWorld()))) {
                p.spigot().respawn();
            }
        }, 3L);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onRespawn(PlayerRespawnEvent e) {
        Player p = e.getPlayer();
        UUID id = p.getUniqueId();
        boolean inGame = playerRoleManager.isGameWorld(p.getWorld());
        if (!inGame && !isLobbyWorld(p.getWorld())) return;
        var s = settingsProvider.get();
        GameState state = gameManager.getState();
        PlayerRole role = playerRoleManager.getRole(id);
        var main = Bukkit.getWorld(s.gameWorld);
        if (e.getRespawnReason() == PlayerRespawnEvent.RespawnReason.END_PORTAL && inGame
                && (state == GameState.RUNNING || state == GameState.ENDED)) {
            if (main != null) e.setRespawnLocation(main.getSpawnLocation());
            else if (Bukkit.getWorld(s.lobbyWorld) != null) e.setRespawnLocation(s.getLobbySpawn(Bukkit.getWorld(s.lobbyWorld)));
            return;
        }
        boolean hunter = state == GameState.RUNNING && role == PlayerRole.HUNTER;
        boolean spectator = (state == GameState.RUNNING && role == PlayerRole.SPECTATOR)
                || (state == GameState.ENDED && (role == PlayerRole.SPECTATOR || playerRoleManager.isParticipant(id)));
        Location destination;
        if (hunter) {
            // 事件已计算并消耗有效重生锚的充能，优先保留事件提供的本局落点。
            destination = playerRoleManager.isGameWorld(e.getRespawnLocation().getWorld())
                    ? e.getRespawnLocation() : playerRoleManager.calcRespawnLocation(p);
        } else if (spectator && main != null) {
            destination = main.getSpawnLocation();
        } else {
            destination = s.getLobbySpawn(Bukkit.getWorld(s.lobbyWorld));
        }
        if (destination != null) e.setRespawnLocation(destination);
        long expectedRound = gameManager.getRoundId();
        tasks.run(() -> {
            if (!p.isOnline() || expectedRound != gameManager.getRoundId()) return;
            if (gameManager.getState() == GameState.ENDED && playerRoleManager.isParticipant(id)) {
                playerRoleManager.setRole(p, PlayerRole.SPECTATOR);
                return;
            }
            if (gameManager.getState() != state || playerRoleManager.getRole(id) != role) return;
            if (hunter) {
                playerRoleManager.setRole(p, role, true, true, false);
                msg.send(p, "respawn.hunter.ok");
            } else if (spectator) {
                playerRoleManager.setRole(p, PlayerRole.SPECTATOR);
                if (playerRoleManager.hasParticipatedThisRound(id)) msg.send(p, "respawn.runner.spectator");
            } else if (isLobbyWorld(p.getWorld())) {
                p.setGameMode(GameMode.ADVENTURE);
                lobbyMenuService.giveLobbyItem(p);
            }
        });
    }

    /** 禁止猎人丢弃追踪指南针（避免被逃亡者捡到或弄丢）。 */
    @EventHandler(ignoreCancelled = true, priority = EventPriority.NORMAL)
    public void onDropHunterCompass(PlayerDropItemEvent e) {
        if (gameManager.getState() != GameState.RUNNING) return;
        Player p = e.getPlayer();
        if (playerRoleManager.getRole(p.getUniqueId()) != PlayerRole.HUNTER) return;

        ItemStack drop = e.getItemDrop().getItemStack();
        if (trackingListener.isTaggedHunterCompass(drop)) {
            e.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.NORMAL)
    public void onPickupHunterCompass(EntityPickupItemEvent e) {
        if (gameManager.getState() != GameState.RUNNING) return;
        if (!(e.getEntity() instanceof Player player)) return;

        PlayerRole role = playerRoleManager.getRole(player.getUniqueId());
        ItemStack item = e.getItem().getItemStack();

        if (trackingListener.isTaggedHunterCompass(item) && (role != PlayerRole.HUNTER
                || !trackingListener.isValidHunterCompassFor(item, player.getUniqueId(), gameManager.getRoundId()))) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onHunterDeathNoCompassDrop(PlayerDeathEvent e) {
        Player p = e.getEntity();
        if (gameManager.getState() != GameState.RUNNING || !playerRoleManager.isGameWorld(p.getWorld())
                || playerRoleManager.getRole(p.getUniqueId()) != PlayerRole.HUNTER) return;
        e.getDrops().removeIf(item -> {
            if (!trackingListener.isTaggedHunterCompass(item)) return false;
            if (!e.getKeepInventory()) e.getItemsToKeep().add(item);
            return true;
        });
    }
}
