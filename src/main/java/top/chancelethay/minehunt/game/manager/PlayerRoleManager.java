package top.chancelethay.minehunt.game.manager;

import org.bukkit.*;
import org.bukkit.advancement.Advancement;
import org.bukkit.advancement.AdvancementProgress;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import top.chancelethay.minehunt.utils.SettingsProvider;
import java.util.logging.Level;
import top.chancelethay.minehunt.game.GameState;
import top.chancelethay.minehunt.game.PlayerRole;
import top.chancelethay.minehunt.game.WinReason;
import top.chancelethay.minehunt.game.listener.BoardListener;
import top.chancelethay.minehunt.game.listener.TrackingListener;
import top.chancelethay.minehunt.utils.MessageService;
import top.chancelethay.minehunt.utils.Tasks;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 玩家角色管理器
 * 负责维护游戏中所有玩家的身份状态、位置记忆以及掉线宽限期。
 * 包含处理角色切换、属性重置、位置传送以及胜负条件检查的核心逻辑。
 */
public final class PlayerRoleManager {

    private final GameManager gameManager;
    private final BoardListener boardListener;
    private final TrackingListener trackingListener;
    private SpawnScatterManager spawnScatterManager;
    private final SettingsProvider settingsProvider;
    private final MessageService msg;
    private final Tasks tasks;

    private final Map<UUID, PlayerRole> roleOf = new ConcurrentHashMap<>();
    private final Map<UUID, PlayerRole> roundParticipants = new ConcurrentHashMap<>();

    // 角色分类索引集合
    private final Set<UUID> runnerCache = ConcurrentHashMap.newKeySet();
    private final Set<UUID> hunterCache = ConcurrentHashMap.newKeySet();
    private final Set<UUID> spectatorCache = ConcurrentHashMap.newKeySet();

    // 掉线保护数据
    private final Map<UUID, Long> graceBudgets = new ConcurrentHashMap<>();
    private final Map<UUID, Long> activeDeadlines = new ConcurrentHashMap<>();
    private final Map<UUID, String> offlineNameCache = new ConcurrentHashMap<>();

    // 位置记忆数据
    private final Map<UUID, Location> lastGameLocation = new ConcurrentHashMap<>();
    private Location globalEndSpectateLocation = null;

    public PlayerRoleManager(
            GameManager gameManager,
            BoardListener boardListener,
            TrackingListener trackingListener,
            SettingsProvider settingsProvider,
            MessageService msg,
            Tasks tasks
    ) {
        this.gameManager = gameManager;
        this.boardListener = boardListener;
        this.trackingListener = trackingListener;
        this.settingsProvider = settingsProvider;
        this.msg = msg;
        this.tasks = tasks;
    }

    public Set<UUID> getRunnerIds() { return Set.copyOf(runnerCache); }
    public Map<UUID, PlayerRole> getRolesSnapshot() { return Map.copyOf(roleOf); }
    public Map<UUID, PlayerRole> getRoundParticipantsSnapshot() { return Map.copyOf(roundParticipants); }

    public void snapshotRoundParticipants() {
        roundParticipants.clear();
        roleOf.forEach(this::recordParticipant);
    }

    public void recordParticipant(UUID id, PlayerRole role) {
        if (role == PlayerRole.RUNNER || role == PlayerRole.HUNTER) roundParticipants.put(id, role);
    }

    public boolean isActiveCompetitor(UUID id) {
        PlayerRole role = getRole(id);
        return role == PlayerRole.RUNNER || role == PlayerRole.HUNTER;
    }

    public boolean hasParticipatedThisRound(UUID id) {
        return id != null && roundParticipants.containsKey(id);
    }

    public boolean isGameWorld(World w) {
        return w != null && settingsProvider.get().isManagedGameWorld(w.getName());
    }

    public enum ResumeStatus { RESUMED, EXPIRED, NOT_SUSPENDED }

    // 所有宽限期变更都在主线程执行。在线时保存预算，离线时以截止时间为准。
    public long suspendPlayer(UUID id, String name) {
        long now = System.currentTimeMillis();
        Long deadline = activeDeadlines.get(id);
        if (deadline != null) return Math.max(0L, deadline - now);
        long budget = getRemainingGrace(id);
        activeDeadlines.put(id, now + budget);
        graceBudgets.put(id, budget);
        if (name != null) offlineNameCache.put(id, name);
        return budget;
    }

    public ResumeStatus tryResumePlayerStatus(UUID id) {
        Long deadline = activeDeadlines.remove(id);
        if (deadline == null) return ResumeStatus.NOT_SUSPENDED;
        offlineNameCache.remove(id);
        long now = System.currentTimeMillis();
        graceBudgets.put(id, Math.clamp(deadline - now, 0L, getRemainingGrace(id)));
        return now >= deadline ? ResumeStatus.EXPIRED : ResumeStatus.RESUMED;
    }

    public boolean tryResumePlayer(UUID id) {
        return tryResumePlayerStatus(id) == ResumeStatus.RESUMED;
    }

    public long getRemainingGrace(UUID id) {
        return graceBudgets.getOrDefault(id, settingsProvider.get().disconnectGraceSeconds * 1000L);
    }

    public boolean isWithinDisconnectGrace(UUID id) {
        Long deadline = activeDeadlines.get(id);
        return deadline != null && System.currentTimeMillis() < deadline;
    }

    public void checkTimeouts() {
        if (activeDeadlines.isEmpty() || gameManager.getState() != GameState.RUNNING) return;
        long now = System.currentTimeMillis();
        var expired = activeDeadlines.entrySet().stream()
                .filter(e -> now >= e.getValue())
                .sorted(Map.Entry.<UUID, Long>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
                .toList();
        if (expired.isEmpty()) return;
        for (var entry : expired) {
            UUID id = entry.getKey();
            if (!activeDeadlines.remove(id, entry.getValue())) continue;
            graceBudgets.put(id, 0L);
            String name = offlineNameCache.remove(id);
            if (isActiveCompetitor(id)) eliminate(id, null, name == null ? msg.tr("player.unknown_name") : name);
        }
        refreshBoard();
        gameManager.checkVictoryConditions();
    }

    /**
     * 清除指定玩家的所有数据记录。
     */
    public void clearPlayer(UUID id) {
        if (id == null) return;
        PlayerRole role = roleOf.remove(id);
        if (role != null) {
            switch (role) {
                case RUNNER -> runnerCache.remove(id);
                case HUNTER -> hunterCache.remove(id);
                case SPECTATOR -> spectatorCache.remove(id);
            }
        }
        graceBudgets.remove(id);
        activeDeadlines.remove(id);
        offlineNameCache.remove(id);
        lastGameLocation.remove(id);
    }

    /** 清空一整局的所有玩家状态（角色映射、缓存、掉线预算、位置记忆等），供回到大厅时调用。 */
    public void resetRoundState() {
        graceBudgets.clear();
        activeDeadlines.clear();
        offlineNameCache.clear();
        lastGameLocation.clear();
        globalEndSpectateLocation = null;
        roundParticipants.clear();
        roleOf.clear();
        runnerCache.clear();
        hunterCache.clear();
        spectatorCache.clear();
        if (boardListener != null) boardListener.markDirty();
    }

    // ---------- 状态查询 ----------

    public PlayerRole getRole(UUID id) {
        if (id == null) return PlayerRole.LOBBY;
        return roleOf.getOrDefault(id, PlayerRole.LOBBY);
    }

    public boolean isParticipant(UUID id) {
        return hasParticipatedThisRound(id) || isActiveCompetitor(id);
    }

    public List<Player> getOnlineRunners() { return getOnlinePlayersFromSet(runnerCache); }
    public List<Player> getOnlineHunters() { return getOnlinePlayersFromSet(hunterCache); }

    private List<Player> getOnlinePlayersFromSet(Set<UUID> ids) {
        List<Player> list = new ArrayList<>(ids.size());
        for (UUID id : ids) {
            Player p = Bukkit.getPlayer(id);
            if (p != null && p.isOnline()) list.add(p);
        }
        return list;
    }

    public int countAliveRunners() { return runnerCache.size(); }
    public boolean hasAnyRunnerAlive() { return !runnerCache.isEmpty(); }
    public boolean hasAnyHunterAlive() { return !hunterCache.isEmpty(); }
    public int countAliveHunters() { return hunterCache.size(); }
    public int countSpectators() { return spectatorCache.size(); }

    public void setGlobalEndSpectateLocation(Location loc) {
        this.globalEndSpectateLocation = loc;
    }

    /**
     * 记录玩家在游戏世界中的位置。
     */
    public void rememberGameLocationIfRelevant(Player p) {
        if (p == null) return;
        if (!isParticipant(p.getUniqueId())) return;
        GameState st = gameManager.getState();
        if (st == GameState.RUNNING || st == GameState.ENDED) {
            Location loc = p.getLocation();
            if (isGameWorld(loc.getWorld())) {
                lastGameLocation.put(p.getUniqueId(), loc.clone());
            }
        }
    }

    // ---------- 角色设置与应用 ----------

    public void setRole(Player p, PlayerRole newRole) {
        setRole(p, newRole, false, true, false);
    }

    public void setRole(Player p, PlayerRole newRole, boolean updateSidebar) {
        setRole(p, newRole, false, updateSidebar, false);
    }

    /** 先确认落点和传送成功，再改变角色索引。重生事件已经设置了目的地。 */
    public boolean setRole(Player p, PlayerRole newRole, boolean isIngameRespawn, boolean updateSidebar, boolean isRejoining) {
        if (p == null) return false;
        UUID id = p.getUniqueId();
        PlayerRole oldRole = getRole(id);
        GameState state = gameManager.getState();
        if (oldRole == newRole && roleOf.containsKey(id)
                && (state == GameState.LOBBY || state == GameState.COUNTDOWN)) return true;
        if (!applyLogicalStateForRole(p, newRole, isIngameRespawn, isRejoining)) return false;
        if (gameManager.getState() != state) return false;
        commitRole(p, newRole, updateSidebar);
        // 同世界切换阵营也会重置背包，不一定触发 PlayerChangedWorldEvent。
        if (state == GameState.LOBBY || state == GameState.COUNTDOWN) gameManager.restoreLobbyItem(p);
        return true;
    }

    private void commitRole(Player p, PlayerRole newRole, boolean updateSidebar) {
        UUID id = p.getUniqueId();
        PlayerRole oldRole = getRole(id);
        if (newRole == PlayerRole.SPECTATOR || newRole == PlayerRole.LOBBY) {
            activeDeadlines.remove(id);
            offlineNameCache.remove(id);
        }
        roleOf.put(id, newRole);
        updateCaches(id, oldRole, newRole);
        boardListener.movePlayerBetweenTeams(p, oldRole, newRole, updateSidebar);
        tasks.run(() -> {
            if (p.isOnline()) boardListener.applySinglePlayerColor(p);
        });
        if (updateSidebar) refreshBoard();
    }

    public boolean sendToLobby(Player p) {
        return setRole(p, PlayerRole.LOBBY, false, false, false);
    }

    private boolean applyLogicalStateForRole(Player p, PlayerRole role, boolean respawn, boolean rejoining) {
        GameState state = gameManager.getState();
        UUID id = p.getUniqueId();
        if (role == PlayerRole.SPECTATOR && (state == GameState.RUNNING || state == GameState.ENDED)) {
            p.setInvulnerable(false);
            safeSetGameMode(p, GameMode.SPECTATOR);
            if (globalEndSpectateLocation != null) safeTeleport(p, globalEndSpectateLocation);
            else if (!isGameWorld(p.getWorld())) safeTeleport(p, calcResumeLocation(p));
            trackingListener.onBecameSpectator(id);
            return true;
        }
        if (state != GameState.RUNNING || role == PlayerRole.LOBBY || role == PlayerRole.SPECTATOR) {
            p.setInvulnerable(false);
            if (!safeTeleport(p, calcLobbySpawn())) return false;
            safeSetGameMode(p, GameMode.ADVENTURE);
            resetPlayerVitals(p);
            return true;
        }

        boolean fresh = !respawn && !rejoining && !hasParticipatedThisRound(id);
        boolean runner = role == PlayerRole.RUNNER;
        if (!respawn) {
            Location target = fresh && runner ? calcLateJoinRunnerLocation(p) : calcResumeLocation(p);
            if (!safeTeleport(p, target) || gameManager.getState() != GameState.RUNNING) return false;
        }
        safeSetGameMode(p, GameMode.SURVIVAL);
        if (!rejoining) resetPlayerVitals(p, respawn);
        if (!runner) ensureHunterCompass(p, false);
        if (fresh) {
            msg.broadcast(runner ? "game.broadcast.late_join_runner" : "game.broadcast.late_join_hunter", p.getName());
            if (runner) {
                long expectedRound = gameManager.getRoundId();
                p.setInvulnerable(true);
                msg.send(p, "game.late_join.runner_airdrop");
                tasks.later(() -> {
                    if (p.isOnline() && gameManager.getRoundId() == expectedRound
                            && gameManager.getState() == GameState.RUNNING && getRole(id) == PlayerRole.RUNNER) {
                        p.setInvulnerable(false);
                        msg.send(p, "game.late_join.invulnerable_expired");
                    }
                }, 200L);
            }
        }
        return true;
    }

    private void updateCaches(UUID id, PlayerRole oldRole, PlayerRole newRole) {
        switch (oldRole) {
            case RUNNER -> runnerCache.remove(id);
            case HUNTER -> hunterCache.remove(id);
            case SPECTATOR -> spectatorCache.remove(id);
        }
        switch (newRole) {
            case RUNNER -> runnerCache.add(id);
            case HUNTER -> hunterCache.add(id);
            case SPECTATOR -> spectatorCache.add(id);
        }
    }

    /**
     * 处理玩家退出后的清理工作。
     */
    public void handleQuit(Player p, PlayerRole cachedRole) {
        if (p == null) return;
        UUID id = p.getUniqueId();
        PlayerRole roleToRemove = (cachedRole != null) ? cachedRole : getRole(id);
        if (roleToRemove != null) {
            try { boardListener.removeFromTeam(p.getName(), roleToRemove); } catch (Throwable ignored) {}
        }
        try { boardListener.clearPlayerDisplayOverrides(p); } catch (Throwable ignored) {}
        if (boardListener != null) boardListener.markDirty();
    }

    public void forceAllOnlineToLobbyRole() {
        for (Player p : Bukkit.getOnlinePlayers()) setRole(p, PlayerRole.LOBBY);
    }
    public void refreshBoard() {
        if (boardListener != null) boardListener.markDirty();
    }

    /**
     * 游戏正式开始时，对所有在线玩家应用最终属性。
     * 此方法不执行传送（位置已由散点服务处理），仅设置模式和物品。
     */
    public void applyGameStartAttributes(Player p) {
        if (p == null) return;
        PlayerRole role = getRole(p.getUniqueId());

        switch (role) {
            case HUNTER -> {
                safeSetGameMode(p, GameMode.SURVIVAL);
                resetPlayerVitals(p);
                ensureHunterCompass(p);
            }
            case RUNNER -> {
                safeSetGameMode(p, GameMode.SURVIVAL);
                resetPlayerVitals(p);
            }
            case SPECTATOR -> {
                safeSetGameMode(p, GameMode.SPECTATOR);
                safeTeleport(p, calcGameSpawn());
                p.getInventory().clear();
            }
        }
    }

    /** 按当前两队人数挑选使阵营更均衡的角色：人多的一方不再增员；相等时随机。 */
    public PlayerRole pickBalancedRole() {
        int hunters = countAliveHunters();
        int runners = countAliveRunners();
        if (hunters == runners) {
            return ThreadLocalRandom.current().nextBoolean() ? PlayerRole.HUNTER : PlayerRole.RUNNER;
        }
        return (hunters > runners) ? PlayerRole.RUNNER : PlayerRole.HUNTER;
    }

    // ---------- 坐标计算与传送辅助方法 ----------

    public boolean safeTeleport(Player p, Location loc) {
        try {
            if (p != null && loc != null && loc.getWorld() != null && p.teleport(loc) && p.getWorld() == loc.getWorld()) {
                p.setFallDistance(0f);
                return true;
            }
            tasks.getPlugin().getLogger().warning("Teleport rejected: " + (p == null ? "null" : p.getName()) + " -> " + loc);
        } catch (RuntimeException ex) {
            tasks.getPlugin().getLogger().log(Level.WARNING, "Teleport failed", ex);
        }
        return false;
    }

    private Location calcLateJoinRunnerLocation(Player me) {
        List<Player> mates = getOnlineRunners();
        mates.removeIf(p -> p == me || !isGameWorld(p.getWorld()));

        Location center = mates.isEmpty() ? calcGameSpawn()
                : mates.get(ThreadLocalRandom.current().nextInt(mates.size())).getLocation();
        return spawnScatterManager.findSafeSpotNearSync(center, 10);
    }

    private Location calcLobbySpawn() {
        World w = Bukkit.getWorld(settingsProvider.get().lobbyWorld);
        return settingsProvider.get().getLobbySpawn(w);
    }

    private Location calcGameSpawn() {
        World w = Bukkit.getWorld(settingsProvider.get().gameWorld);
        return (w != null) ? w.getSpawnLocation().clone() : null;
    }

    private Location calcResumeLocation(Player p) {
        Location last = lastGameLocation.get(p.getUniqueId());
        if (last != null && last.getWorld() != null) return last.clone();

        World gw = Bukkit.getWorld(settingsProvider.get().gameWorld);
        if (gw != null) return gw.getSpawnLocation().clone();
        return null;
    }

    public Location calcRespawnLocation(Player p) {
        try {
            Location bed = p.getRespawnLocation();
            if (bed != null && isGameWorld(bed.getWorld())) {
                return bed.clone();
            }
        } catch (Throwable ignored) {}

        World gw = Bukkit.getWorld(settingsProvider.get().gameWorld);
        if (gw != null) return gw.getSpawnLocation().clone();
        return null;
    }

    // ---------- 杂项逻辑 ----------
    public void ensureHunterCompass(Player p) {
        ensureHunterCompass(p, true);
    }

    private void ensureHunterCompass(Player p, boolean checkRole) {
        if (p == null || trackingListener == null) return;
        if (gameManager.getState() != GameState.RUNNING) return;
        if (checkRole && getRole(p.getUniqueId()) != PlayerRole.HUNTER) return;
        UUID id = p.getUniqueId();
        long round = gameManager.getRoundId();
        var inventory = p.getInventory();
        boolean found = false;
        int replace = -1;
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            ItemStack item = inventory.getItem(slot);
            if (!trackingListener.isTaggedHunterCompass(item)) continue;
            if (!found && trackingListener.isValidHunterCompassFor(item, id, round)) found = true;
            else {
                if (replace < 0) replace = slot;
                inventory.setItem(slot, null);
            }
        }
        if (found) return;
        ItemStack compass = trackingListener.newTaggedHunterCompass(id, round);
        if (replace >= 0) inventory.setItem(replace, compass);
        else if (!inventory.addItem(compass).isEmpty()) {
            msg.send(p, "compass.inventory_full");
            tasks.getPlugin().getLogger().warning("No inventory space for hunter compass: " + p.getName());
        }
    }

    public void resetPlayerVitals(Player p) {
        resetPlayerVitals(p, false);
    }

    /**
     * 重置玩家的生命体征：灭火、解冻、回满血/饱食、清空药水效果与经验。
     * 当 {@code isIngameRespawn} 为 {@code false} 时还会清空背包、末影箱并撤销全部成就进度。
     */
    public void resetPlayerVitals(Player p, boolean isIngameRespawn) {
        reset(p, "invulnerability", () -> p.setInvulnerable(false));
        reset(p, "fire", () -> p.setFireTicks(0));
        reset(p, "freeze", () -> p.setFreezeTicks(0));
        reset(p, "fall", () -> p.setFallDistance(0f));
        reset(p, "effects", () -> p.getActivePotionEffects().forEach(e -> p.removePotionEffect(e.getType())));
        reset(p, "health", () -> {
            AttributeInstance maxHealthAttr = p.getAttribute(Attribute.MAX_HEALTH);
            double maxHp = maxHealthAttr != null ? maxHealthAttr.getValue() : 20.0;
            p.setHealth(Math.max(1.0, maxHp));
        });
        reset(p, "absorption", () -> p.setAbsorptionAmount(0.0));
        reset(p, "air", () -> p.setRemainingAir(p.getMaximumAir()));
        reset(p, "food", () -> {
            p.setFoodLevel(20);
            p.setSaturation(6.0f);
            p.setExhaustion(0.0f);
        });
        reset(p, "rest", () -> p.setStatistic(Statistic.TIME_SINCE_REST, 0));
        reset(p, "experience", () -> {
            p.setTotalExperience(0);
            p.setExp(0f);
            p.setLevel(0);
        });
        if (!isIngameRespawn) {
            reset(p, "inventory", () -> p.getInventory().clear());
            reset(p, "ender chest", () -> p.getEnderChest().clear());
            reset(p, "advancements", () -> {
                Iterator<Advancement> it = Bukkit.advancementIterator();
                while (it.hasNext()) {
                    AdvancementProgress progress = p.getAdvancementProgress(it.next());
                    for (String criterion : List.copyOf(progress.getAwardedCriteria())) progress.revokeCriteria(criterion);
                }
            });
        }
    }

    private void reset(Player p, String part, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ex) {
            tasks.getPlugin().getLogger().log(Level.WARNING, "Cannot reset " + part + " for " + p.getName(), ex);
        }
    }

    private void safeSetGameMode(Player p, GameMode gm) {
        reset(p, "game mode", () -> p.setGameMode(gm));
    }

    private void eliminate(UUID id, Player player, String name) {
        PlayerRole before = getRole(id);
        activeDeadlines.remove(id);
        offlineNameCache.remove(id);
        if (player != null && !player.isDead()) {
            setRole(player, PlayerRole.SPECTATOR);
        } else {
            if (player != null) player.setInvulnerable(false);
            roleOf.put(id, PlayerRole.SPECTATOR);
            updateCaches(id, before, PlayerRole.SPECTATOR);
            trackingListener.onBecameSpectator(id);
            refreshBoard();
        }
        if (name != null) msg.broadcast(before == PlayerRole.RUNNER ? "spec.runner.death" : "spec.hunter.death", name);
    }

    public void eliminateAndCheckEnd(UUID id, PlayerRole roleBefore, Player onlinePlayer, String name) {
        if (gameManager.getState() != GameState.RUNNING || !isActiveCompetitor(id) || getRole(id) != roleBefore) return;
        Location location = onlinePlayer == null ? lastGameLocation.get(id) : onlinePlayer.getLocation();
        eliminate(id, onlinePlayer, name);
        if (!hasAnyRunnerAlive()) gameManager.tryEnd(WinReason.HUNTERS_WIN, location);
        else gameManager.checkVictoryConditions();
    }

    public void setSpawnScatterManager(SpawnScatterManager spawnScatterManager) {
        this.spawnScatterManager = spawnScatterManager;
    }
}
