package top.chancelethay.minehunt.utils;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.entity.Player;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.logging.Logger;

/**
 * 消息与语言服务
 *
 * 负责加载、缓存和分发多语言消息。
 * 支持预编译颜色代码，支持 Placeholder 替换，并提供自动回退机制。
 */
public final class MessageService {

    private final Plugin plugin;
    private final Logger log;

    private String prefix = "";
    private String locale = "zh_CN";

    private Map<String, Object> curr = new HashMap<>();
    private Map<String, Object> fallback = new HashMap<>();

    public MessageService(Plugin plugin, String prefix, String locale) {
        this.plugin = plugin;
        this.log = plugin.getLogger();
        ensureBundledLangFiles();
        reload(prefix, locale);
    }

    /**
     * 重新加载消息表。
     *
     * <p>加载目标语言后，会额外加载一份回退语言（目标为 {@code zh_CN} 时回退 {@code en_US}，
     * 否则回退 {@code zh_CN}），缺失的键将自动从回退表中查找。
     */
    public void reload(String newPrefix, String newLocale) {
        prepareReload(newPrefix, newLocale).run();
    }

    /** 先读完两份语言包。调用方可等主配置和菜单也校验通过后再发布。 */
    public Runnable prepareReload(String newPrefix, String newLocale) {
        String nextLocale = newLocale == null ? locale : newLocale;
        String nextPrefix = newPrefix == null ? prefix : color(newPrefix);
        var next = loadLangYaml(nextLocale);
        var backup = loadLangYaml("zh_CN".equalsIgnoreCase(nextLocale) ? "en_US" : "zh_CN");
        return () -> {
            prefix = nextPrefix;
            locale = nextLocale;
            curr = next;
            fallback = backup;
        };
    }

    // ---------------- 发送接口 ----------------

    public void broadcast(String key, Object... args) {
        String txt = tr(key, args);
        if (txt == null || txt.isEmpty()) return;
        Bukkit.broadcastMessage(prefix + txt);
    }

    public void broadcastTo(Collection<? extends Player> players, String key, Object... args) {
        String txt = tr(key, args);
        if (txt == null || txt.isEmpty()) return;
        String message = prefix + txt;
        for (Player player : players) {
            if (player != null) player.sendMessage(message);
        }
    }

    public void broadcastList(String key, Object... args) {
        Object raw = getRaw(key);
        if (raw == null) return;

        if (raw instanceof List<?> lines) {
            args = messageArgs(key, args);
            for (Object lineObj : lines) {
                String line = String.valueOf(lineObj);
                String formatted = format(line, args);
                Bukkit.broadcastMessage(prefix + formatted);
            }
        } else {
            broadcast(key, args);
        }
    }

    public void send(CommandSender to, String key, Object... args) {
        if (to == null) return;
        String txt = tr(key, args);
        if (txt == null || txt.isEmpty()) return;
        to.sendMessage(prefix + txt);
    }

    public void sendActionBar(Player to, String key, Object... args) {
        if (to == null) return;
        String txt = tr(key, args);
        if (txt == null || txt.isEmpty()) return;
        String legacyMsg = prefix + txt;
        to.sendActionBar(LegacyComponentSerializer.legacySection().deserialize(legacyMsg));
    }

    /**
     * 按点路径键翻译并格式化文案（如 {@code "game.begun"}），使用 {@code {0}}、{@code {1}} 占位符。
     *
     * @return 翻译后的文本；若键缺失则原样返回该键名以便排查。
     */
    public String tr(String key, Object... args) {
        String raw = getString(key);
        if (raw == null) return key;
        return format(raw, messageArgs(key, args));
    }

    private Object[] messageArgs(String key, Object[] args) {
        // 兼容旧版无参规则广播，显式传入的半径优先。
        if ("rules.announce".equals(key) && (args == null || args.length == 0)) {
            return new Object[]{SettingsLoader.worldBorderRadius(plugin.getConfig(), log)};
        }
        return args;
    }

    // ---------------- 内部工具 ----------------

    public static String color(String s) {
        if (s == null) return null;
        return ChatColor.translateAlternateColorCodes('&', s);
    }

    private String format(String raw, Object... args) {
        if (args == null || args.length == 0) return raw;
        String out = raw;
        for (int i = 0; i < args.length; i++) {
            out = out.replace("{" + i + "}", String.valueOf(args[i]));
        }
        return out;
    }

    /** 使用与运行时相同的点路径和颜色处理，空文件或纯注释返回空表。 */
    public static Map<String, Object> parseYaml(Reader reader) {
        Object root = new Yaml(new SafeConstructor(new LoaderOptions())).load(reader);
        if (root == null) return Collections.emptyMap();
        if (!(root instanceof Map<?, ?> map)) throw new IllegalArgumentException("Expected a language mapping");
        Map<String, Object> flat = new HashMap<>();
        flattenMap("", map, flat);
        colorizeMap(flat);
        return flat;
    }

    private static void flattenMap(String prefix, Map<?, ?> source, Map<String, Object> dest) {
        for (var entry : source.entrySet()) {
            String part = String.valueOf(entry.getKey());
            // 兼容磁盘上旧语言包被 YAML 1.1 解析为布尔值的键。
            if (entry.getKey() instanceof Boolean flag) {
                if ("cmd.lockroles".equals(prefix)) part = flag ? "on" : "off";
                if ("guard".equals(prefix) && !flag) part = "no";
            }
            if ("menu.locked".equals(prefix) || "menu.latejoin".equals(prefix)) {
                if ("true".equals(part)) part = "enabled";
                if ("false".equals(part)) part = "disabled";
            }
            String key = prefix.isEmpty() ? part : prefix + "." + part;
            if (entry.getValue() instanceof Map<?, ?> child) {
                flattenMap(key, child, dest);
            } else {
                dest.put(key, entry.getValue());
            }
        }
    }

    private static void colorizeMap(Map<String, Object> map) {
        map.replaceAll((key, value) -> switch (value) {
            case String s -> color(s);
            case List<?> lines -> lines.stream().map(String::valueOf).map(MessageService::color).toList();
            case null, default -> value;
        });
    }

    private Object getRaw(String path) {
        Object v = getByPath(curr, path);
        if (v == null && fallback != null) {
            v = getByPath(fallback, path);
        }
        return v;
    }

    private String getString(String path) {
        Object v = getRaw(path);
        if (v == null) {
            log.warning("[Lang] Missing key: " + path + " in locale " + locale);
            return null;
        }
        if (v instanceof String) return (String) v;
        return String.valueOf(v);
    }

    private Object getByPath(Map<String, Object> root, String path) {
        if (root == null) return null;
        return root.get(path);
    }

    private Map<String, Object> loadLangYaml(String locale) {
        // 升级时保留用户文案，新增键由随包语言文件补齐。
        Map<String, Object> merged = new HashMap<>();
        try (InputStream bundled = plugin.getResource("lang/" + locale + ".yml")) {
            if (bundled != null) merged.putAll(parseYaml(new InputStreamReader(bundled, StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            log.warning("[Lang] Failed to load bundled " + locale + ": " + ex.getMessage());
        }
        File f = new File(plugin.getDataFolder(), "lang" + File.separator + locale + ".yml");
        if (!f.exists()) return merged;
        try (InputStream in = new FileInputStream(f);
             InputStreamReader r = new InputStreamReader(in, StandardCharsets.UTF_8)) {
            merged.putAll(parseYaml(r));
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid " + f.getName() + ": " + e.getMessage(), e);
        }
        return merged;
    }

    private void ensureBundledLangFiles() {
        File dir = new File(plugin.getDataFolder(), "lang");
        if (!dir.exists()) dir.mkdirs();
        copyIfAbsent("lang/en_US.yml", new File(dir, "en_US.yml"));
        copyIfAbsent("lang/zh_CN.yml", new File(dir, "zh_CN.yml"));
    }

    private void copyIfAbsent(String resourcePath, File dest) {
        if (dest.exists()) return;
        try (InputStream in = plugin.getResource(resourcePath)) {
            if (in == null) return;
            try (OutputStream out = new FileOutputStream(dest)) {
                in.transferTo(out);
            }
        } catch (IOException e) {
            log.severe("[Lang] Failed to install " + dest.getName() + ": " + e.getMessage());
        }
    }
}