package top.chancelethay.minehunt.menu;

import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.Sound;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import top.chancelethay.minehunt.menu.MenuDefinition.*;

import java.io.File;
import java.util.*;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/** 只在加载阶段访问 YAML 和 Paper 注册表。 */
public final class MenuConfig {
    private static final Pattern RANGE = Pattern.compile("([0-9]+)(?:\\s*-\\s*([0-9]+))?");
    private final Plugin plugin;
    private volatile MenuDefinition current;

    public MenuConfig(Plugin plugin) {
        this.plugin = plugin;
        current = loadCandidate();
    }

    public MenuDefinition get() { return current; }

    void install(MenuDefinition definition) {
        current = Objects.requireNonNull(definition);
    }

    MenuDefinition loadCandidate() {
        try {
            File file = new File(plugin.getDataFolder(), "menu.yml");
            if (!file.exists()) plugin.saveResource("menu.yml", false);
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.load(file);
            return parse(yaml, plugin.getLogger(),
                    mat -> mat.isItem() && !mat.isAir() ? mat.getMaxStackSize() : 0,
                    Registry.SOUNDS::get);
        } catch (Exception ex) {
            String error = "Invalid menu.yml: " + ex.getMessage();
            plugin.getLogger().log(Level.WARNING, error + ". No menu changes applied.", ex);
            throw new IllegalArgumentException(error, ex);
        }
    }

    /** 注册表查询单独注入，纯解析测试不需要启动服务端。非物品的堆叠上限为 0。 */
    public static MenuDefinition parse(ConfigurationSection yaml, Logger log, ToIntFunction<Material> stackLimit,
                                       Function<NamespacedKey, Sound> sounds) {
        if (!yaml.isConfigurationSection("menus.main")) {
            throw new IllegalArgumentException("Empty menu.yml or missing menus.main");
        }
        Map<String, String> permissions = new HashMap<>();
        var perms = yaml.getConfigurationSection("menu.permissions");
        if (perms != null) for (String key : perms.getKeys(false)) permissions.put(key, perms.getString(key, ""));
        var rooms = yaml.getConfigurationSection("menus.join.rooms");
        Map<MenuType, Page> pages = new EnumMap<>(MenuType.class);
        for (MenuType type : MenuType.values()) {
            var page = yaml.getConfigurationSection("menus." + type.name().toLowerCase(Locale.ROOT));
            if (page == null) continue;
            if (page.getKeys(false).isEmpty()) throw new IllegalArgumentException("Empty menus." + page.getName());
            long raw = page.getLong("size", 27);
            int size = (Math.clamp(raw, 9, 54) + 8) / 9 * 9;
            if (raw != size || (page.contains("size") && !page.isInt("size"))) {
                log.warning(page.getCurrentPath() + ".size adjusted to " + size);
            }
            Map<Integer, Icon> decorations = new HashMap<>();
            Map<Integer, Button> actions = new HashMap<>();
            for (String section : List.of("decorations", "actions", "rooms")) {
                if (section.equals("rooms") && type != MenuType.JOIN) continue;
                var group = page.getConfigurationSection(section);
                if (group == null) continue;
                for (String key : group.getKeys(false)) {
                    var item = group.getConfigurationSection(key);
                    if (item == null) throw new IllegalArgumentException("Invalid menu entry " + key);
                    Icon icon = icon(item, log, stackLimit);
                    Set<Integer> slots = slots(item, size, log);
                    if (section.equals("decorations")) {
                        slots.forEach(slot -> decorations.put(slot, icon));
                    } else {
                        String action = section.equals("rooms") ? "room:" + key : item.getString("action", key);
                        Button button = resolve(icon, action, rooms, permissions);
                        for (int slot : slots) {
                            if (actions.put(slot, button) != null) log.warning(type + " action conflict at slot " + slot);
                        }
                    }
                }
            }
            pages.put(type, new Page(page.getString("title", ""), size, decorations, actions));
        }
        var lobby = yaml.getConfigurationSection("menu.lobbyItem");
        int slot = yaml.getInt("menu.lobbyItem.slot", 4);
        if (slot < 0 || slot > 8) {
            log.warning("Invalid lobby hotbar slot " + slot + ", using 4");
            slot = 4;
        }
        return new MenuDefinition(yaml.getBoolean("menu.openInLobbyOnly", true),
                Math.max(0, yaml.getLong("menu.cooldownMillis", 1000)),
                Math.max(5, yaml.getInt("menu.updateTicks", 20)),
                sound(yaml.getString("menu.sounds.open", "minecraft:ui.button.click"), sounds, log),
                sound(yaml.getString("menu.sounds.click", "minecraft:ui.button.click"), sounds, log),
                sound(yaml.getString("menu.sounds.deny", "minecraft:block.note_block.bass"), sounds, log),
                lobby != null && lobby.getBoolean("enabled", true), slot,
                lobby == null ? null : icon(lobby, log, stackLimit), permissions, pages);
    }

    private static Icon icon(ConfigurationSection item, Logger log, ToIntFunction<Material> stackLimit) {
        String name = item.getString("material", "STONE");
        Material mat = Material.matchMaterial(name);
        int limit = mat == null ? 0 : stackLimit.applyAsInt(mat);
        if (limit < 1) {
            log.warning(item.getCurrentPath() + ": invalid item " + name + ", using STONE");
            mat = Material.STONE;
            limit = stackLimit.applyAsInt(mat);
        }
        int amount = Math.clamp(item.getLong("amount", 1), 1, limit);
        return new Icon(mat, amount, Math.max(0, item.getInt("data")), item.getString("name"),
                item.getStringList("lore"), item.getString("skullOwner"));
    }

    private static Set<Integer> slots(ConfigurationSection item, int size, Logger log) {
        List<Object> raw = new ArrayList<>();
        if (item.contains("slot")) raw.add(item.get("slot"));
        if (item.isList("slots")) raw.addAll(item.getList("slots"));
        else if (item.contains("slots")) raw.add(item.get("slots"));
        Set<Integer> result = new LinkedHashSet<>();
        for (Object value : raw) {
            var range = RANGE.matcher(String.valueOf(value).trim());
            if (range.matches()) {
                try {
                    int start = Integer.parseInt(range.group(1));
                    int end = range.group(2) == null ? start : Integer.parseInt(range.group(2));
                    // 限制循环上界，超大区间也最多遍历 54 格。
                    for (int i = start; i <= end && i < size; i++) result.add(i);
                    if (start <= end && end < size) continue;
                } catch (NumberFormatException ignored) {
                    // 超过整数范围，统一告警。
                }
            }
            log.warning(item.getCurrentPath() + ": invalid or out-of-range slots in " + value);
        }
        return result;
    }

    private static Button resolve(Icon icon, String action, ConfigurationSection rooms, Map<String, String> perms) {
        Set<String> visited = new HashSet<>();
        List<String> required = new ArrayList<>();
        while (action.startsWith("room:")) {
            String id = action.substring(5);
            if (!visited.add(id)) throw new IllegalArgumentException("Cyclic room reference: " + id);
            if (id.isBlank() || rooms == null || !rooms.isConfigurationSection(id)) {
                throw new IllegalArgumentException("Unknown room: " + id);
            }
            String permission = rooms.getString(id + ".permission", "");
            if (!permission.isBlank()) required.add(permission);
            action = rooms.getString(id + ".action", "join_auto");
        }
        String permission = perms.get(action);
        if (permission != null && !permission.isBlank()) required.add(permission);
        return new Button(icon, action, required);
    }

    private static Sound sound(String raw, Function<NamespacedKey, Sound> lookup, Logger log) {
        if (raw.isBlank()) return null;
        NamespacedKey key = NamespacedKey.fromString(raw);
        Sound sound = key == null ? null : lookup.apply(key);
        if (sound == null && raw.matches("[A-Z0-9_]+")) {
            String legacy = switch (raw) {
                case "BLOCK_NOTE_BLOCK_BASS" -> "block.note_block.bass";
                case "UI_BUTTON_CLICK" -> "ui.button.click";
                default -> raw.toLowerCase(Locale.ROOT).replace('_', '.');
            };
            sound = lookup.apply(NamespacedKey.minecraft(legacy));
        }
        if (sound == null) log.warning("Unknown menu sound: " + raw);
        return sound;
    }
}
