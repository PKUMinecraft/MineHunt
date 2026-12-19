package top.chancelethay.minehunt.menu;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import top.chancelethay.minehunt.game.manager.JoinService;
import org.bukkit.Difficulty;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import top.chancelethay.minehunt.menu.MenuDefinition.*;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import top.chancelethay.minehunt.game.GameState;
import top.chancelethay.minehunt.game.PlayerRole;
import top.chancelethay.minehunt.game.manager.GameManager;
import top.chancelethay.minehunt.game.manager.GameWorldManager;
import top.chancelethay.minehunt.game.manager.PlayerRoleManager;
import top.chancelethay.minehunt.stats.StatsService;
import top.chancelethay.minehunt.utils.MessageService;
import top.chancelethay.minehunt.utils.SettingsProvider;
import top.chancelethay.minehunt.utils.Tasks;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.logging.Level;

/**
 * 大厅图形菜单服务。
 *
 * <p>基于 {@code menu.yml}（由 {@link MenuConfig} 加载）以数据驱动的方式构建可配置的 GUI：
 * 主菜单 / 加入菜单 / 队伍菜单（见 {@link MenuType}），按钮的材质、名称、lore、槽位与点击动作均来自配置，
 * 文本支持 {@code lang:} 前缀引用语言文件与 {@code {占位符}} 替换（见 {@link #placeholderMap}）。
 *
 * <p>同时负责发放/回收大厅手持的“菜单物品”，并通过一组保护性事件处理器防止该物品被丢弃、移动或死亡掉落。
 * 打开中的菜单由一个周期任务定时刷新以显示实时状态。
 */
public final class LobbyMenuService implements Listener {
    private final SettingsProvider settingsProvider;
    private final MessageService msg;
    private final JoinService joinService;
    private final GameManager gameManager;
    private final GameWorldManager worldManager;
    private final PlayerRoleManager roleManager;
    private final StatsService statsService;
    private final Tasks tasks;
    private final MenuConfig menuConfig;
    private final NamespacedKey menuItemKey;

    private final Map<UUID, MenuSession> sessions = new HashMap<>();
    private final Map<UUID, Long> openCooldown = new HashMap<>();
    private final NamespacedKey buttonKey;
    private long configVersion;
    private boolean shuttingDown;
    private BukkitTask globalUpdateTask;

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final LegacyComponentSerializer legacySerializer = LegacyComponentSerializer.legacySection();

    public LobbyMenuService(Plugin plugin,
                            SettingsProvider settingsProvider,
                            MessageService msg,
                            GameManager gameManager,
                            GameWorldManager worldManager,
                            PlayerRoleManager roleManager,
                            StatsService statsService,
                            Tasks tasks, JoinService joinService) {
        this.settingsProvider = settingsProvider;
        this.msg = msg;
        this.joinService = joinService;
        this.gameManager = gameManager;
        this.worldManager = worldManager;
        this.roleManager = roleManager;
        this.statsService = statsService;
        this.tasks = tasks;
        this.menuConfig = new MenuConfig(plugin);
        this.menuItemKey = new NamespacedKey(plugin, "lobby_menu_item");
        this.buttonKey = new NamespacedKey(plugin, "gui_button_item");
    }

    public void enable() {
        restartGlobalUpdateTask();
        for (Player p : Bukkit.getOnlinePlayers()) if (isLobby(p.getWorld())) giveLobbyItem(p);
    }

    public void shutdown() {
        shuttingDown = true;
        closeSessions();
        if (globalUpdateTask != null) tasks.cancel(globalUpdateTask);
        globalUpdateTask = null;
        openCooldown.clear();
    }

    private void closeSessions() {
        for (UUID id : List.copyOf(sessions.keySet())) {
            Player p = Bukkit.getPlayer(id);
            try {
                if (p != null && p.getOpenInventory().getTopInventory().getHolder() instanceof MenuHolder) {
                    p.closeInventory();
                }
            } catch (RuntimeException ex) {
                tasks.getPlugin().getLogger().log(Level.WARNING, "Failed to close menu for " + id, ex);
            }
        }
        sessions.clear();
    }

    public boolean reload() {
        if (shuttingDown) return false;
        try {
            prepareReload().run();
            return true;
        } catch (IllegalArgumentException ex) {
            return false; // MenuConfig 已记录错误及原因。
        }
    }

    public Runnable prepareReload() {
        MenuDefinition candidate = menuConfig.loadCandidate();
        return () -> install(candidate);
    }

    private void install(MenuDefinition candidate) {
        if (shuttingDown) return;
        menuConfig.install(candidate);
        configVersion++;
        closeSessions();
        openCooldown.clear();
        restartGlobalUpdateTask();
        for (Player p : Bukkit.getOnlinePlayers()) {
            try {
                removeLobbyItem(p);
                if (isLobby(p.getWorld())) giveLobbyItem(p);
            } catch (RuntimeException ex) {
                tasks.getPlugin().getLogger().log(Level.WARNING, "Failed to refresh menu item for " + p.getName(), ex);
            }
        }
    }

    private boolean current(Player p, MenuSession session) {
        return !shuttingDown && p != null && p.isOnline() && session != null
                && session.configVersion() == configVersion && sessions.get(p.getUniqueId()) == session
                && p.getOpenInventory().getTopInventory() == session.inventory();
    }

    private void restartGlobalUpdateTask() {
        if (globalUpdateTask != null) tasks.cancel(globalUpdateTask);
        globalUpdateTask = tasks.repeat(() -> {
            for (var entry : Map.copyOf(sessions).entrySet()) {
                Player p = Bukkit.getPlayer(entry.getKey());
                MenuSession session = entry.getValue();
                if (current(p, session)) populateMenu(session.inventory(), session.type(), p);
                else sessions.remove(entry.getKey(), session);
            }
        }, menuConfig.get().updateTicks());
    }

    public void openMain(Player p) {
        openMenu(p, MenuType.MAIN);
    }

    public void giveLobbyItem(Player p) {
        if (shuttingDown) return;
        MenuDefinition config = menuConfig.get();
        var inventory = p.getInventory();
        boolean found = false;
        for (int i = 0; i < inventory.getSize(); i++) {
            ItemStack item = inventory.getItem(i);
            if (!isLobbyMenuItem(item)) continue;
            if (!config.lobbyItemEnabled() || found) inventory.setItem(i, null);
            else {
                if (item.getAmount() != 1) item.setAmount(1);
                found = true;
            }
        }
        if (!config.lobbyItemEnabled() || found) return;
        int slot = config.lobbySlot();
        ItemStack existing = inventory.getItem(slot);
        if (existing != null && !existing.getType().isAir()) slot = inventory.firstEmpty();
        if (slot < 0) return;
        ItemStack item = buildItem(config.lobbyItem(), p, placeholderMap(p), menuItemKey);
        item.setAmount(1);
        inventory.setItem(slot, item);
    }

    public void removeLobbyItem(Player p) {
        if (p == null) return;
        for (int i = 0; i < p.getInventory().getSize(); i++) {
            ItemStack it = p.getInventory().getItem(i);
            if (isLobbyMenuItem(it)) {
                p.getInventory().setItem(i, null);
            }
        }
    }

    private void openMenu(Player p, MenuType type) {
        if (shuttingDown || !p.isOnline()) return;
        MenuDefinition config = menuConfig.get();
        Page page = config.pages().get(type);
        String permission = config.permissions().get("open_" + type.name().toLowerCase(Locale.ROOT));
        if (!p.hasPermission("minehunt.menu") || (permission != null && !permission.isBlank() && !p.hasPermission(permission))) {
            deny(p, "guard.no.perm");
            return;
        }
        if (page == null || (config.lobbyOnly() && !isLobby(p.getWorld()))) {
            deny(p, "menu.disabled");
            return;
        }
        UUID id = p.getUniqueId();
        boolean navigating = current(p, sessions.get(id));
        long now = System.currentTimeMillis();
        Long last = openCooldown.get(id);
        if (!navigating && last != null && now - last < config.cooldownMillis()) {
            deny(p, "menu.cooldown", Math.ceilDiv(config.cooldownMillis() - (now - last), 1000L));
            return;
        }

        long version = configVersion;
        MenuHolder holder = new MenuHolder();
        Inventory inv = Bukkit.createInventory(holder, page.size(), legacySerializer.deserialize(resolveText(page.title())));
        holder.inventory = inv;
        populateMenu(inv, type, p);
        var view = p.openInventory(inv);
        if (view == null || view.getTopInventory().getHolder() != holder
                || p.getOpenInventory().getTopInventory() != view.getTopInventory()) return;
        if (shuttingDown || version != configVersion) {
            p.closeInventory();
            return;
        }
        sessions.put(id, new MenuSession(type, view.getTopInventory(), version));
        if (!navigating) openCooldown.put(id, now);
        playSound(p, config.openSound());
    }

    private void populateMenu(Inventory inv, MenuType type, Player p) {
        var placeholders = placeholderMap(p);
        Page page = menuConfig.get().pages().get(type);
        Map<Icon, ItemStack> decorations = new HashMap<>();
        for (int slot = 0; slot < page.size(); slot++) {
            Icon icon = page.itemAt(slot);
            if (icon == null) continue;
            ItemStack item = page.actions().containsKey(slot)
                    ? buildItem(icon, p, placeholders, buttonKey)
                    : decorations.computeIfAbsent(icon, key -> buildItem(key, p, placeholders, null));
            if (!item.equals(inv.getItem(slot))) inv.setItem(slot, item);
        }
    }

    private ItemStack buildItem(Icon icon, Player p, Map<String, String> placeholders, NamespacedKey tag) {
        ItemStack item = new ItemStack(icon.material(), icon.amount());
        int data = icon.damage();
        ItemMeta meta = item.getItemMeta();

        if (meta != null) {
            if (data > 0 && meta instanceof Damageable damageable) {
                damageable.setDamage(data);
            }

            String name = resolveText(icon.name());
            if (name != null) {
                String appliedName = applyPlaceholders(name, placeholders);
                Component nameComp = legacySerializer.deserialize(appliedName).decoration(TextDecoration.ITALIC, false);
                meta.displayName(nameComp);
            }

            List<String> loreRaw = icon.lore();
            if (!loreRaw.isEmpty()) {
                var lore = loreRaw.stream()
                        .map(this::resolveText)
                        .map(text -> applyPlaceholders(text, placeholders))
                        .filter(text -> text != null && !text.isEmpty())
                        .map(legacySerializer::deserialize)
                        .map(comp -> comp.decoration(TextDecoration.ITALIC, false))
                        .toList();
                meta.lore(lore);
            }

            String skullOwner = icon.skullOwner();
            if (skullOwner != null && meta instanceof SkullMeta skullMeta) {
                String owner = applyPlaceholders(skullOwner, placeholders);
                if (owner != null && !owner.isEmpty()) {
                    if (owner.equalsIgnoreCase(p.getName())) {
                        skullMeta.setOwningPlayer(p);
                    } else {
                        Player target = Bukkit.getPlayerExact(owner);
                        if (target != null) {
                            skullMeta.setOwningPlayer(target);
                        } else {
                            var cached = Bukkit.getOfflinePlayerIfCached(owner);
                            if (cached != null) skullMeta.setOwningPlayer(cached);
                        }
                    }
                }
                meta = skullMeta;
            }

            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES, ItemFlag.HIDE_ENCHANTS);

            if (tag != null) meta.getPersistentDataContainer().set(tag, PersistentDataType.STRING, "menu");
            item.setItemMeta(meta);
        }
        return item;
    }

    /** 汇集菜单文本可用的全部占位符：游戏状态、人数、倒计时、本局时长、世界预生成进度，以及该玩家的统计数据与近战记录。 */
    private Map<String, String> placeholderMap(Player p) {
        Map<String, String> map = new HashMap<>();
        GameState state = gameManager.getState();
        int online = Bukkit.getOnlinePlayers().size();
        int runners = roleManager.countAliveRunners();
        int hunters = roleManager.countAliveHunters();
        int spectators = roleManager.countSpectators();
        int participants = runners + hunters;

        boolean resetting = worldManager.isResetting() || state == GameState.RESETTING;
        boolean ending = state == GameState.ENDED && !resetting;
        boolean running = state == GameState.RUNNING;
        String stateText;
        if (state == GameState.RESET_FAILED) {
            stateText = msg.tr("menu.state.reset_failed");
        } else if (state == GameState.STARTING) {
            stateText = msg.tr("menu.state.starting");
        } else if (resetting) {
            stateText = msg.tr("menu.state.resetting");
        } else if (ending) {
            stateText = msg.tr("menu.state.ending");
        } else if (running) {
            stateText = msg.tr("menu.state.running");
        } else {
            stateText = msg.tr("menu.state.waiting");
        }
        map.put("state", stateText);
        map.put("state_raw", state.name());
        map.put("online", String.valueOf(online));
        map.put("participants", String.valueOf(participants));
        map.put("runners", String.valueOf(runners));
        map.put("hunters", String.valueOf(hunters));
        map.put("spectators", String.valueOf(spectators));
        map.put("locked", msg.tr(gameManager.isRolesLocked() ? "menu.locked.enabled" : "menu.locked.disabled"));

        int countdown = gameManager.getCountdownLeft();
        map.put("countdown", countdown > 0 ? String.valueOf(countdown) : "-");

        long startMillis = gameManager.getRoundStartMillis();
        map.put("round_time", formatDuration(startMillis));

        World gw = Bukkit.getWorld(settingsProvider.get().gameWorld);
        Difficulty diff = gw != null ? gw.getDifficulty() : null;
        map.put("mode", diff == null ? msg.tr("menu.mode.unknown") : msg.tr("menu.mode." + diff.name().toLowerCase(Locale.ROOT)));

        map.put("next_preparing", String.valueOf(worldManager.isNextPreparing()));
        map.put("next_ready", String.valueOf(worldManager.isNextReady()));
        map.put("next_progress", String.valueOf(worldManager.getNextProgressPercent()));
        map.put("player", p.getName());

        if (running) {
            map.put("latejoin_line", msg.tr("menu.status.line.latejoin", msg.tr(gameManager.isLateJoinAllowed() ? "menu.latejoin.enabled" : "menu.latejoin.disabled")));
        } else {
            map.put("latejoin_line", "");
        }
        if (!ending && !resetting) {
            map.put("participants_line", msg.tr("menu.status.line.participants", participants));
        } else {
            map.put("participants_line", "");
        }

        StatsService.PlayerStats stats = statsService.getStatsReadOnly(p.getUniqueId());
        map.put("games", String.valueOf(stats.getGames()));
        map.put("runner_kills", String.valueOf(stats.getRunnerKills()));
        map.put("hunter_kills", String.valueOf(stats.getHunterKills()));
        map.put("runner_wins", String.valueOf(stats.getRunnerWins()));
        map.put("hunter_wins", String.valueOf(stats.getHunterWins()));

        List<String> recentLines = formatRecent(statsService.getRecent(p.getUniqueId(), 5));
        for (int i = 0; i < recentLines.size(); i++) {
            map.put("recent_" + (i + 1), recentLines.get(i));
        }
        for (int i = recentLines.size(); i < 5; i++) {
            map.put("recent_" + (i + 1), msg.tr("menu.stats.recent.empty"));
        }
        return map;
    }

    private List<String> formatRecent(List<StatsService.MatchRecord> recent) {
        List<String> list = new ArrayList<>();
        for (StatsService.MatchRecord r : recent) {
            String time = Instant.ofEpochMilli(r.timeMillis).atZone(ZoneId.systemDefault()).format(TIME_FMT);
            String role = msg.tr("menu.stats.role." + r.role.name().toLowerCase(Locale.ROOT));
            String result = msg.tr("menu.stats.result." + r.result.name().toLowerCase(Locale.ROOT));
            list.add(msg.tr("menu.stats.recent.line", result, role, time));
        }
        return list;
    }

    private String formatDuration(long startMillis) {
        if (startMillis <= 0) return "-";
        long sec = (System.currentTimeMillis() - startMillis) / 1000L;
        if (sec < 0) sec = 0;
        long m = sec / 60;
        long s = sec % 60;
        return String.format(Locale.US, "%02d:%02d", m, s);
    }

    /** 解析配置文本：{@code lang:<键>} 走语言文件翻译，其余按传统颜色码上色。 */
    private String resolveText(String raw) {
        if (raw == null) return null;
        if (raw.startsWith("lang:")) {
            String key = raw.substring("lang:".length());
            return msg.tr(key);
        }
        return MessageService.color(raw);
    }

    private String applyPlaceholders(String text, Map<String, String> placeholders) {
        if (text == null) return null;
        String out = text;
        for (Map.Entry<String, String> e : placeholders.entrySet()) {
            out = out.replace("{" + e.getKey() + "}", String.valueOf(e.getValue()));
        }
        return out;
    }

    private boolean isLobby(World w) {
        if (w == null) return false;
        return w.getName().equalsIgnoreCase(settingsProvider.get().lobbyWorld);
    }

    private boolean isLobbyMenuItem(ItemStack item) {
        return item != null && item.getPersistentDataContainer().has(menuItemKey, PersistentDataType.STRING);
    }

    @EventHandler
    public void onMenuItemUse(PlayerInteractEvent e) {
        Action action = e.getAction();
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) return;
        if (e.getHand() == null) return;
        if (e.getItem() == null) return;
        if (!isLobbyMenuItem(e.getItem())) return;
        Player p = e.getPlayer();
        e.setCancelled(true);
        var hand = e.getHand();
        long version = configVersion;
        tasks.run(() -> {
            if (!shuttingDown && p.isOnline() && configVersion == version && !sessions.containsKey(p.getUniqueId())
                    && isLobbyMenuItem(p.getInventory().getItem(hand))) openMain(p);
        });
    }

    @EventHandler
    public void onMenuClick(InventoryClickEvent e) {
        Inventory top = e.getView().getTopInventory();
        if (!(top.getHolder() instanceof MenuHolder)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p)
                || (e.getClick() != ClickType.LEFT && e.getClick() != ClickType.RIGHT)) return;
        MenuSession session = sessions.get(p.getUniqueId());
        if (!current(p, session) || session.inventory() != top || e.getRawSlot() < 0 || e.getRawSlot() >= top.getSize()) return;
        Button button = menuConfig.get().pages().get(session.type()).actions().get(e.getRawSlot());
        if (button == null || e.getCurrentItem() == null
                || !e.getCurrentItem().getPersistentDataContainer().has(buttonKey, PersistentDataType.STRING)) return;
        tasks.run(() -> {
            if (!current(p, session)) return;
            if (menuConfig.get().lobbyOnly() && !isLobby(p.getWorld())) {
                p.closeInventory();
                return;
            }
            if (!p.hasPermission("minehunt.menu") || !button.permissions().stream().allMatch(p::hasPermission)) {
                deny(p, "guard.no.perm");
                return;
            }
            handleAction(p, button.action());
        });
    }

    @EventHandler
    public void onMenuClose(InventoryCloseEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        MenuSession session = sessions.get(id);
        if (session != null && session.inventory() == e.getInventory()) sessions.remove(id);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        sessions.remove(e.getPlayer().getUniqueId());
        openCooldown.remove(e.getPlayer().getUniqueId());
    }

    // 以下 onProtect* 系列：防止大厅菜单物品被玩家移动 / 拖拽 / 丢弃 / 通过数字键交换 / 死亡掉落。
    /** 阻止在普通背包中点击或用数字键移动大厅菜单物品（菜单 GUI 内的点击由 {@link #onMenuClick} 处理）。 */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onProtectInventoryClick(InventoryClickEvent e) {
        Inventory top = e.getView().getTopInventory();
        if (top != null && top.getHolder() instanceof MenuHolder) return;

        if (isLobbyMenuItem(e.getCurrentItem()) || isLobbyMenuItem(e.getCursor())) {
            e.setCancelled(true);
            return;
        }
        if (!(e.getWhoClicked() instanceof Player p)) return;
        if (e.getClick() == ClickType.SWAP_OFFHAND && (isLobbyMenuItem(p.getInventory().getItemInMainHand())
                || isLobbyMenuItem(p.getInventory().getItemInOffHand()))) e.setCancelled(true);
        if (e.getClick() == ClickType.NUMBER_KEY) {
            int btn = e.getHotbarButton();
            if (btn >= 0) {
                ItemStack hotbar = p.getInventory().getItem(btn);
                if (isLobbyMenuItem(hotbar)) {
                    e.setCancelled(true);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onProtectInventoryDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof MenuHolder || isLobbyMenuItem(e.getOldCursor())) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onProtectDrop(PlayerDropItemEvent e) {
        if (isLobbyMenuItem(e.getItemDrop().getItemStack())) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onProtectSwap(PlayerSwapHandItemsEvent e) {
        if (isLobbyMenuItem(e.getMainHandItem()) || isLobbyMenuItem(e.getOffHandItem())) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onProtectDeath(PlayerDeathEvent e) {
        e.getDrops().removeIf(this::isLobbyMenuItem);
    }

    @EventHandler(ignoreCancelled = true)
    public void onProtectEntity(PlayerInteractEntityEvent e) {
        if (isLobbyMenuItem(e.getPlayer().getInventory().getItem(e.getHand()))) e.setCancelled(true);
    }

    private void handleAction(Player p, String action) {
        playSound(p, menuConfig.get().clickSound());
        switch (action) {
            case "open_main", "back" -> openMenu(p, MenuType.MAIN);
            case "open_team" -> openMenu(p, MenuType.TEAM);
            case "open_join" -> openMenu(p, MenuType.JOIN);
            case "close" -> p.closeInventory();
            case "join_auto" -> handleJoin(p, null);
            case "join_runner" -> handleJoin(p, PlayerRole.RUNNER);
            case "join_hunter" -> handleJoin(p, PlayerRole.HUNTER);
            case "join_spectator" -> handleJoin(p, PlayerRole.SPECTATOR);
        }
    }

    private void handleJoin(Player p, PlayerRole requestedRole) {
        var result = joinService.join(p, requestedRole);
        msg.send(p, result.messageKey(), result.args());
        if (result.success() && p.isOnline() && p.getOpenInventory().getTopInventory().getHolder() instanceof MenuHolder) {
            p.closeInventory();
        }
    }

    private void deny(Player p, String key, Object... args) {
        msg.send(p, key, args);
        playSound(p, menuConfig.get().denySound());
    }

    private void playSound(Player p, Sound sound) {
        if (sound != null) p.playSound(p.getLocation(), sound, 1f, 1f);
    }

    private record MenuSession(MenuType type, Inventory inventory, long configVersion) {}

    private static final class MenuHolder implements InventoryHolder {
        private Inventory inventory;

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }
}
