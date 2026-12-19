package top.chancelethay.minehunt.game.listener;

import org.bukkit.*;
import top.chancelethay.minehunt.utils.SettingsProvider;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.CompassMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import top.chancelethay.minehunt.game.GameState;
import top.chancelethay.minehunt.game.PlayerRole;
import top.chancelethay.minehunt.game.manager.GameManager;
import top.chancelethay.minehunt.game.manager.PlayerRoleManager;
import top.chancelethay.minehunt.utils.MessageService;
import top.chancelethay.minehunt.utils.Tasks;

import java.util.*;

/**
 * 追踪服务
 * 负责管理猎人指南针的核心功能。
 * 包含跨维度位置记忆、目标搜索算法以及右键交互的冷却控制。
 */
public final class TrackingListener implements Listener {

    private final MessageService msg;
    private final Tasks tasks;
    private final NamespacedKey hunterCompassKey, ownerKey, roundKey;

    private PlayerRoleManager playerRoleManager;
    private GameManager gameManager;

    private final Map<UUID, Map<UUID, Location>> lastKnownByRunnerAndWorld = new HashMap<>();
    private record Departure(Location from, UUID destination) {}
    private final Map<UUID, Departure> pendingDepartures = new HashMap<>();
    private final Map<UUID, Long> clickCooldown = new HashMap<>();
    private final SettingsProvider settingsProvider;

    public void onPlayerQuit(UUID playerId) {
        clickCooldown.remove(playerId);
        pendingDepartures.remove(playerId);
    }

    public TrackingListener(MessageService msg,
                            Tasks tasks,
                            Plugin plugin,
                            GameManager gameManager, SettingsProvider settingsProvider) {
        this.settingsProvider = settingsProvider;
        this.msg = msg;
        this.tasks = tasks;
        this.gameManager = gameManager;
        ownerKey = new NamespacedKey(plugin, "owner_uuid");
        roundKey = new NamespacedKey(plugin, "round_id");
        this.hunterCompassKey = new NamespacedKey(plugin, "hunter_compass");
    }

    public void setGameManager(GameManager gameManager) { this.gameManager = gameManager; }

    public void setPlayerRoleManager(PlayerRoleManager playerRoleManager) { this.playerRoleManager = playerRoleManager; }

    public synchronized void start() {
        Bukkit.getPluginManager().registerEvents(this, tasks.getPlugin());
    }

    public synchronized void stop() {
        HandlerList.unregisterAll(this);
        onRoundEnd();
    }

    public void onRoundEnd() {
        pendingDepartures.clear();
        lastKnownByRunnerAndWorld.clear();
        clickCooldown.clear();
    }

    /* ------------------------------------------------------------------------
     * 指南针物品管理
     * ------------------------------------------------------------------------ */

    /** 兼容旧调用。未绑定的指南针只能在补发时换成当局物品。 */
    public ItemStack newTaggedHunterCompass() {
        return newTaggedHunterCompass(new UUID(0, 0), -1);
    }

    public ItemStack newTaggedHunterCompass(UUID ownerId, long roundId) {
        ItemStack item = new ItemStack(Material.COMPASS);
        CompassMeta meta = (CompassMeta) item.getItemMeta();
        var tags = meta.getPersistentDataContainer();
        tags.set(hunterCompassKey, PersistentDataType.BYTE, (byte) 1);
        tags.set(ownerKey, PersistentDataType.STRING, ownerId.toString());
        tags.set(roundKey, PersistentDataType.LONG, roundId);
        meta.setLodestoneTracked(false);
        meta.setMaxStackSize(1);
        item.setItemMeta(meta);
        return item;
    }

    public boolean isTaggedHunterCompass(ItemStack item) {
        return item != null && item.getType() == Material.COMPASS
                && Byte.valueOf((byte) 1).equals(item.getPersistentDataContainer().get(hunterCompassKey, PersistentDataType.BYTE));
    }

    public boolean isValidHunterCompassFor(ItemStack item, UUID hunterId, long roundId) {
        if (!isTaggedHunterCompass(item) || item.getAmount() != 1) return false;
        var tags = item.getPersistentDataContainer();
        return hunterId.toString().equals(tags.get(ownerKey, PersistentDataType.STRING))
                && Long.valueOf(roundId).equals(tags.get(roundKey, PersistentDataType.LONG));
    }

    public void onBecameSpectator(UUID runnerId) {
        pendingDepartures.remove(runnerId);
        lastKnownByRunnerAndWorld.remove(runnerId);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onRunnerPortalTeleport(PlayerTeleportEvent e) {
        UUID runner = e.getPlayer().getUniqueId();
        Location from = e.getFrom(), to = e.getTo();
        if (!isActiveRunner(runner) || to == null || from.getWorld() == null || to.getWorld() == null) return;
        UUID source = from.getWorld().getUID(), destination = to.getWorld().getUID();
        if (source.equals(destination)) return;
        // MONITOR 仍在传送之前。只有实际换维度后才提交，失败的请求下一 tick 失效。
        Departure pending = new Departure(from.clone(), destination);
        pendingDepartures.put(runner, pending);
        tasks.run(() -> pendingDepartures.remove(runner, pending));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onRunnerPortal(PlayerPortalEvent e) {
        // PlayerPortalEvent 有单独的 HandlerList。
        onRunnerPortalTeleport(e);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRunnerChangedWorld(PlayerChangedWorldEvent e) {
        UUID runner = e.getPlayer().getUniqueId();
        Departure pending = pendingDepartures.remove(runner);
        if (!isActiveRunner(runner)) return;
        UUID source = e.getFrom().getUID(), destination = e.getPlayer().getWorld().getUID();
        var history = lastKnownByRunnerAndWorld.computeIfAbsent(runner, ignored -> new HashMap<>());
        if (pending != null && destination.equals(pending.destination())
                && source.equals(pending.from().getWorld().getUID())) {
            history.put(source, pending.from());
        }
        history.remove(destination);
    }

    @EventHandler(ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p) || !isActiveHunter(p)) return;
        boolean insertIntoBundle = switch (e.getAction()) {
            case PICKUP_ALL_INTO_BUNDLE, PICKUP_SOME_INTO_BUNDLE, PLACE_ALL_INTO_BUNDLE, PLACE_SOME_INTO_BUNDLE -> true;
            default -> false;
        };
        if (insertIntoBundle && (isTaggedHunterCompass(e.getCurrentItem()) || isTaggedHunterCompass(e.getCursor()))) {
            e.setCancelled(true);
            return;
        }
        boolean top = e.getRawSlot() >= 0 && e.getRawSlot() < e.getView().getTopInventory().getSize();
        boolean shiftToContainer = e.isShiftClick() && e.getView().getTopInventory().getType() != InventoryType.CRAFTING;
        if (isTaggedHunterCompass(e.getCurrentItem()) && (top || shiftToContainer || e.getClick() == ClickType.MIDDLE)) {
            e.setCancelled(true);
            return;
        }
        if (!top) return;
        ItemStack swapped = switch (e.getClick()) {
            case NUMBER_KEY -> e.getHotbarButton() < 0 ? null : p.getInventory().getItem(e.getHotbarButton());
            case SWAP_OFFHAND -> p.getInventory().getItemInOffHand();
            default -> null;
        };
        if (isTaggedHunterCompass(e.getCursor()) || isTaggedHunterCompass(swapped)) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent e) {
        if (!(e.getWhoClicked() instanceof Player p) || !isActiveHunter(p) || !isTaggedHunterCompass(e.getOldCursor())) return;
        int size = e.getView().getTopInventory().getSize();
        if (e.getRawSlots().stream().anyMatch(slot -> slot >= 0 && slot < size)) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onInteractEntity(PlayerInteractEntityEvent e) {
        if (isTaggedHunterCompass(e.getPlayer().getInventory().getItem(e.getHand()))) e.setCancelled(true);
    }

    @EventHandler
    public void onHunterRightClick(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player hunter = e.getPlayer();
        EquipmentSlot hand = e.getHand();
        if (hand == null) return;
        ItemStack used = hunter.getInventory().getItem(hand);
        if (!isTaggedHunterCompass(used)) return;
        e.setCancelled(true);
        if (!isActiveHunter(hunter)) {
            hunter.getInventory().setItem(hand, null);
            return;
        }
        UUID id = hunter.getUniqueId();
        if (!isValidHunterCompassFor(used, id, gameManager.getRoundId())) {
            playerRoleManager.ensureHunterCompass(hunter);
            return;
        }
        if (!consumeClick(id)) return;
        if (!updateCompassToNearestCandidate(hunter, used)) {
            clearCompassTarget(used);
            msg.sendActionBar(hunter, "compass.no_last");
        }
    }

    private record Target(UUID runner, Location location, double distanceSquared, boolean live) {}

    private Target nearest(Location origin, boolean live) {
        Target best = null;
        UUID world = origin.getWorld().getUID();
        for (UUID id : playerRoleManager.getRunnerIds()) {
            if (!isActiveRunner(id)) continue;
            Player runner = Bukkit.getPlayer(id);
            boolean online = runner != null && runner.isOnline();
            if (online && runner.isDead()) continue;
            Location location;
            if (live) {
                if (!online || !world.equals(runner.getWorld().getUID())) continue;
                location = runner.getLocation();
            } else {
                if (!online && !playerRoleManager.isWithinDisconnectGrace(id)) continue;
                location = lastKnownByRunnerAndWorld.getOrDefault(id, Map.of()).get(world);
                if (location == null) continue;
            }
            double dx = origin.getX() - location.getX(), dz = origin.getZ() - location.getZ();
            double d2 = dx * dx + dz * dz;
            if (best == null || d2 < best.distanceSquared()) best = new Target(id, location, d2, live);
        }
        return best;
    }

    private boolean updateCompassToNearestCandidate(Player hunter, ItemStack compassInHand) {
        Location hLoc = hunter.getLocation();
        Target best = nearest(hLoc, true);
        if (best == null) best = nearest(hLoc, false);
        if (best == null) return false;
        boolean isCurrent = best.live();
        Location bestLoc = best.location();
        org.bukkit.util.Vector direction = bestLoc.toVector().subtract(hLoc.toVector());
        double deltaY = direction.getY();
        direction.setY(0);

        double realDist = Math.sqrt(best.distanceSquared());
        Location fakeTarget;

        if (realDist < 100.0) {
            // 很近：直接使用真实坐标，仅固定 Y 轴
            fakeTarget = bestLoc.clone();
            fakeTarget.setY(hLoc.getY());
        } else {
            // 按距离档位构建固定距离的方向向量
            double fakeDist;
            if (realDist < 400.0) {
                fakeDist = 200.0;   // 较近
            } else if (realDist < 1000.0) {
                fakeDist = 500.0;   // 较远
            } else if (realDist < 2000.0) {
                fakeDist = 800.0;   // 很远
            } else {
                fakeDist = 1500.0;  // 超远
            }
            direction.normalize().multiply(fakeDist);
            fakeTarget = hLoc.clone().add(direction);
            fakeTarget.setY(hLoc.getY());
        }

        if (!writeCompass(compassInHand, fakeTarget)) return false;

        Player runner = Bukkit.getPlayer(best.runner());
        String bestName = runner == null ? msg.tr("compass.unknown_runner") : runner.getName();

        String vHint = "";
        if (isCurrent) {
            if (deltaY > 30) {
                vHint = msg.tr("compass.vertical.up");
            } else if (deltaY < -30) {
                vHint = msg.tr("compass.vertical.down");
            } else {
                vHint = msg.tr("compass.vertical.same");
            }
        }

        String distKey;
        String distRange;
        if (realDist < 100) {
            distKey = "compass.dist.very_close";
            distRange = " (<100" + msg.tr("compass.dist.blocks") + ")";
        } else if (realDist < 400) {
            distKey = "compass.dist.close";
            distRange = " (100-400" + msg.tr("compass.dist.blocks") + ")";
        } else if (realDist < 1000) {
            distKey = "compass.dist.far";
            distRange = " (400-1000" + msg.tr("compass.dist.blocks") + ")";
        } else if (realDist < 2000) {
            distKey = "compass.dist.very_far";
            distRange = " (1000-2000" + msg.tr("compass.dist.blocks") + ")";
        } else {
            distKey = "compass.dist.extreme";
            distRange = " (≥2000" + msg.tr("compass.dist.blocks") + ")";
        }

        String distDesc = msg.tr(distKey) + distRange;

        if (isCurrent) {
            msg.sendActionBar(hunter, "compass.locked_nearest", bestName, distDesc + vHint);
        } else {
            msg.sendActionBar(hunter, "compass.cross_world_last", bestName);
        }

        float pitch = 1.0f;
        if (realDist < 200) {
            pitch = 2.0f - (float)(realDist / 200.0);
        }
        hunter.playSound(hunter.getLocation(), Sound.UI_BUTTON_CLICK, 0.5f, pitch);

        return true;
    }

    private boolean writeCompass(ItemStack compass, Location target) {
        if (compass == null || compass.getType() != Material.COMPASS) return false;
        if (target == null || target.getWorld() == null) return false;

        if (!(compass.getItemMeta() instanceof CompassMeta cm)) return false;
        Location current = cm.getLodestone();
        if (current != null && current.getWorld() != null
                && current.getWorld().getUID().equals(target.getWorld().getUID())
                && current.getBlockX() == target.getBlockX() && current.getBlockY() == target.getBlockY()
                && current.getBlockZ() == target.getBlockZ() && !cm.isLodestoneTracked()) return true;
        cm.setLodestone(target);
        cm.setLodestoneTracked(false);
        return compass.setItemMeta(cm);
    }

    private void clearCompassTarget(ItemStack compassInHand) {
        if (compassInHand.getItemMeta() instanceof CompassMeta cm && cm.hasLodestone()) {
            cm.setLodestone(null);
            compassInHand.setItemMeta(cm);
        }
    }

    private boolean isActiveHunter(Player p) {
        if (p == null) return false;
        if (gameManager == null || gameManager.getState() != GameState.RUNNING) return false;
        return playerRoleManager.getRole(p.getUniqueId()) == PlayerRole.HUNTER;
    }

    private boolean isActiveRunner(UUID id) {
        if (gameManager == null || gameManager.getState() != GameState.RUNNING) return false;
        return playerRoleManager.getRole(id) == PlayerRole.RUNNER;
    }

    private boolean consumeClick(UUID hunterId) {
        long now = System.currentTimeMillis();
        Long last = clickCooldown.get(hunterId);
        if (last != null && now - last < settingsProvider.get().compassCooldownMillis) return false;
        clickCooldown.put(hunterId, now);
        return true;
    }
}
