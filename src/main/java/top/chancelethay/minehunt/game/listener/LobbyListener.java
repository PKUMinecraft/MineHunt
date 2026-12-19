package top.chancelethay.minehunt.game.listener;

import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.weather.WeatherChangeEvent;

import org.bukkit.event.world.WorldLoadEvent;
import top.chancelethay.minehunt.utils.SettingsProvider;
import top.chancelethay.minehunt.game.manager.JoinService;
import top.chancelethay.minehunt.game.GameState;
import top.chancelethay.minehunt.game.PlayerRole;
import top.chancelethay.minehunt.game.manager.GameManager;
import top.chancelethay.minehunt.game.manager.PlayerRoleManager;
import top.chancelethay.minehunt.utils.Tasks;

import java.util.UUID;

/**
 * 大厅监听器与协调器。
 *
 * <p>两类职责：
 * <ul>
 *   <li>大厅世界保护——锁定时间/天气、禁止刷怪、取消全部玩家伤害、掉入虚空自动拉回出生点；</li>
 *   <li>玩家入场分配——按需把大厅玩家自动均衡分配到两队，并在人数/队伍变化时通知 {@link GameManager} 触发自动开局判定。</li>
 * </ul>
 */
public final class LobbyListener implements Listener {

    private final SettingsProvider settingsProvider;
    private final GameManager gameManager;
    private final PlayerRoleManager playerRoleManager;
    private final Tasks tasks;

    private final JoinService joins;

    public LobbyListener(SettingsProvider settingsProvider, GameManager gameManager,
                         PlayerRoleManager playerRoleManager, Tasks tasks, JoinService joins) {
        this.settingsProvider = settingsProvider;
        this.gameManager = gameManager;
        this.playerRoleManager = playerRoleManager;
        this.tasks = tasks;
        this.joins = joins;
    }

    public void enable() {
        Bukkit.getPluginManager().registerEvents(this, tasks.getPlugin());
        World lobby = Bukkit.getWorld(settingsProvider.get().lobbyWorld);
        if (lobby != null) applyLobbyRules(lobby);
    }

    public void disable() {
        HandlerList.unregisterAll(this);
    }

    private boolean isLobby(World w) {
        return w != null && w.getName().equals(settingsProvider.get().lobbyWorld);
    }

    @EventHandler
    public void onWorldLoad(WorldLoadEvent e) {
        if (isLobby(e.getWorld())) applyLobbyRules(e.getWorld());
    }

    /** 给大厅世界套用一组“静态展厅”式游戏规则：固定为白天、无天气、不刷怪、无火焰蔓延与生物破坏。 */
    private void applyLobbyRules(World w) {
        try {
            w.setGameRule(GameRules.ADVANCE_TIME, false);
            w.setTime(6000L);

            w.setGameRule(GameRules.ADVANCE_WEATHER, false);
            w.setStorm(false);
            w.setThundering(false);

            w.setGameRule(GameRules.SPAWN_MOBS, false);
            w.setGameRule(GameRules.SPAWN_WANDERING_TRADERS, false);
            w.setGameRule(GameRules.SPAWN_PATROLS, false);

            w.setGameRule(GameRules.FIRE_SPREAD_RADIUS_AROUND_PLAYER, 0);
            w.setGameRule(GameRules.MOB_GRIEFING, false);
        } catch (RuntimeException ex) {
            tasks.getPlugin().getLogger().log(java.util.logging.Level.WARNING, "Lobby rule setup failed", ex);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onLobbyDamage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        if (!isLobby(p.getWorld())) return;

        e.setCancelled(true);
        if (e.getCause() == EntityDamageEvent.DamageCause.VOID) teleportToLobbySpawn(p);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onLobbyMobSpawn(CreatureSpawnEvent e) {
        if (!isLobby(e.getLocation().getWorld())) return;
        if (e.getSpawnReason() != CreatureSpawnEvent.SpawnReason.CUSTOM) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onLobbyWeather(WeatherChangeEvent e) {
        if (!isLobby(e.getWorld())) return;
        if (e.toWeatherState()) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onLobbyVoidFall(PlayerMoveEvent e) {
        if (e.getTo() == null) return;
        if (e.getTo().getBlockY() >= settingsProvider.get().lobbyVoidRescueY) return;
        Player p = e.getPlayer();

        if (!isLobby(p.getWorld())) return;

        teleportToLobbySpawn(p);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onLobbyHunger(FoodLevelChangeEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        if (!isLobby(p.getWorld())) return;

        e.setCancelled(true);
        p.setFoodLevel(20);
    }

    private void teleportToLobbySpawn(Player p) {
        playerRoleManager.safeTeleport(p, settingsProvider.get().getLobbySpawn(p.getWorld()));
    }

    public void assignOnJoin(UUID id) {
        Player p = Bukkit.getPlayer(id);
        GameState state = gameManager.getState();
        if (p == null || (state != GameState.LOBBY && state != GameState.COUNTDOWN)
                || playerRoleManager.getRole(id) != PlayerRole.LOBBY
                || !settingsProvider.get().autoAssignOnJoin || !p.hasPermission("minehunt.play")) return;
        joins.join(p, null);
    }

    public void autoAssignAllLobbyPlayers() {
        if (gameManager.getState() != GameState.LOBBY) return;
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (isLobby(p.getWorld()) && p.hasPermission("minehunt.play")) assignOnJoin(p.getUniqueId());
        }
        playerRoleManager.refreshBoard();
    }
}
