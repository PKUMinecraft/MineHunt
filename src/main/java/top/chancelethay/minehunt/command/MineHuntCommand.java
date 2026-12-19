package top.chancelethay.minehunt.command;

import org.bukkit.Bukkit;
import top.chancelethay.minehunt.game.manager.JoinService;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.*;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import top.chancelethay.minehunt.MineHuntPlugin;
import org.bukkit.util.StringUtil;
import top.chancelethay.minehunt.utils.SettingsProvider;
import top.chancelethay.minehunt.game.GameState;
import top.chancelethay.minehunt.game.PlayerRole;
import top.chancelethay.minehunt.game.WinReason;
import top.chancelethay.minehunt.game.manager.GameManager;
import top.chancelethay.minehunt.game.manager.GameWorldManager;
import top.chancelethay.minehunt.game.manager.PlayerRoleManager;
import top.chancelethay.minehunt.utils.MessageService;

import java.util.*;
import org.jetbrains.annotations.NotNull;

/**
 * 命令处理器
 * 负责解析和执行玩家或控制台输入的 /minehunt 指令。
 * 提供权限检查、参数补全和指令分发功能。
 */
public final class MineHuntCommand implements CommandExecutor, TabCompleter {

    private final MineHuntPlugin plugin;
    private final MessageService msg;
    private final JoinService joinService;
    private final SettingsProvider settingsProvider;
    private final GameManager game;
    private final GameWorldManager worlds;
    private final PlayerRoleManager playerRoleManager;
    private final CommandGuard guard;

    private static final List<String> SUB_COMMANDS_PLAYER = List.of("help", "join");
    private static final List<String> SUB_COMMANDS_ADMIN = List.of(
            "help", "join", "start", "forcestart", "end",
            "status", "lockroles", "setlobby", "goto", "wait", "reload", "reset"
    );
    private static final List<String> ROLES = List.of("runner", "hunter", "spectator");
    private static final List<String> ONOFF = List.of("on", "off");
    private static final List<String> TARGETS_BASE = List.of("lobby", "game", "nether", "end");

    public MineHuntCommand(MineHuntPlugin plugin,
                           MessageService msg,
                           SettingsProvider settingsProvider,
                           GameManager game,
                           GameWorldManager worlds,
                           PlayerRoleManager playerRoleManager,
                           CommandGuard guard, JoinService joinService) {
        this.plugin = plugin;
        this.msg = msg;
        this.joinService = joinService;
        this.settingsProvider = settingsProvider;
        this.game = game;
        this.worlds = worlds;
        this.playerRoleManager = playerRoleManager;
        this.guard = guard;
    }


    /**
     * 分发 {@code /minehunt <子指令>}。玩家子指令：{@code help}、{@code join}；
     * 管理员子指令（需 {@code minehunt.admin}）：{@code start}、{@code forcestart}、{@code end}、
     * {@code status}、{@code lockroles}、{@code setlobby}、{@code goto}、{@code wait}、{@code reload}、{@code reset}。
     * 各分支统一通过 {@link CommandGuard} 做权限 / 发送者 / 状态前置校验。
     */
    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, String[] args) {
        var settings = settingsProvider.get();
        final String sub = (args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT));

        switch (sub) {
            case "help": {
                sendHelp(sender, label);
                return true;
            }

            case "start": {
                if (!guard.requireAdmin(sender)) return true;
                if (guard.blockIfResetting(sender)) return true;
                if (!guard.requireState(sender, GameState.LOBBY)) return true;
                game.start();
                return true;
            }

            case "forcestart": {
                if (!guard.requireAdmin(sender)) return true;
                if (guard.blockIfResetting(sender)) return true;
                game.forceBeginRound();
                return true;
            }

            case "end": {
                if (!guard.requireAdmin(sender)) return true;
                if (!guard.requireState(sender, GameState.RUNNING, GameState.COUNTDOWN, GameState.STARTING)) return true;
                if (game.getState() == GameState.RUNNING) game.tryEnd(WinReason.UNKNOWN);
                else game.cancelStartOrCountdown();
                return true;
            }

            case "reload": {
                if (!guard.requireAdmin(sender)) return true;
                List<String> notices = new ArrayList<>();
                if (plugin.reloadAllConfigs(notices::add)) {
                    notices.forEach(sender::sendMessage);
                    msg.send(sender, "cmd.reload.ok");
                } else {
                    msg.send(sender, "cmd.reload.fail", String.join(" / ", notices));
                }
                return true;
            }

            case "reset": {
                if (!guard.requireAdmin(sender)) return true;
                msg.send(sender, game.getState() == GameState.RESET_FAILED && game.retryReset() ? "cmd.reset.retrying" : "cmd.reset.not_needed");
                return true;
            }

            case "status": {
                if (!guard.requireAdmin(sender)) return true;

                GameState s = game.getState();
                int online = Bukkit.getOnlinePlayers().size();
                int part = playerRoleManager.countAliveRunners() + playerRoleManager.countAliveHunters();
                boolean locked = game.isRolesLocked();

                boolean resetting = worlds.isResetting();
                boolean nextPreparing = worlds.isNextPreparing();
                boolean nextReady = worlds.isNextReady();
                int nextPct = worlds.getNextProgressPercent();

                msg.send(sender, "cmd.status",
                        s.name(),
                        online,
                        part,
                        locked,
                        resetting
                );

                msg.send(sender, "cmd.status.extra", nextPreparing, nextReady, nextPct);
                return true;
            }

            case "join": {
                if (!guard.requirePlayer(sender)) return true;
                Player p = (Player) sender;

                PlayerRole requested = args.length == 2 ? switch (args[1].toLowerCase(Locale.ROOT)) {
                    case "runner", "r" -> PlayerRole.RUNNER;
                    case "hunter", "h" -> PlayerRole.HUNTER;
                    case "spectator", "spec", "s" -> PlayerRole.SPECTATOR;
                    default -> null;
                } : null;
                if (args.length > 1 && requested == null) {
                    msg.send(p, "cmd.join.usage");
                    return true;
                }
                var result = joinService.join(p, requested);
                msg.send(p, result.messageKey(), result.args());
                return true;
            }

            case "lockroles": {
                if (!guard.requireAdmin(sender)) return true;
                if (!guard.requireState(sender, GameState.LOBBY, GameState.COUNTDOWN, GameState.RUNNING)) return true;
                if (args.length < 2) {
                    msg.send(sender, "cmd.lockroles.usage");
                    return true;
                }
                String onoff = args[1].toLowerCase(Locale.ROOT);
                if (onoff.equals("on") || onoff.equals("true")) {
                    game.lockRoles(true);
                    msg.send(sender, "cmd.lockroles.on");
                } else if (onoff.equals("off") || onoff.equals("false")) {
                    game.lockRoles(false);
                    msg.send(sender, "cmd.lockroles.off");
                } else {
                    msg.send(sender, "cmd.lockroles.usage");
                }
                return true;
            }

            case "setlobby": {
                if (!guard.requireAdmin(sender)) return true;
                if (!guard.requirePlayer(sender)) return true;
                if (args.length != 1) {
                    msg.send(sender, "cmd.setlobby.usage");
                    return true;
                }

                Player player = (Player) sender;
                World w = player.getWorld();
                if (w == null) {
                    msg.send(sender, "cmd.setlobby.no_world", "null");
                    return true;
                }
                if (!w.getName().equalsIgnoreCase(settings.lobbyWorld)) {
                    msg.send(sender, "cmd.setlobby.must_in_lobby", settings.lobbyWorld);
                    return true;
                }

                Location loc = player.getLocation();
                FileConfiguration cfg = plugin.getConfig();
                cfg.set("lobby.spawn.enabled", true);
                cfg.set("lobby.spawn.x", loc.getX());
                cfg.set("lobby.spawn.y", loc.getY());
                cfg.set("lobby.spawn.z", loc.getZ());
                try {
                    plugin.saveConfig();
                    plugin.reloadSettingsOnly();
                } catch (RuntimeException ex) {
                    plugin.getLogger().log(java.util.logging.Level.WARNING, "Failed to update lobby spawn", ex);
                    msg.send(sender, "cmd.reload.fail", ex.getMessage());
                    return true;
                }

                msg.send(sender, "cmd.setlobby.ok", w.getName(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
                return true;
            }

            case "goto": {
                if (!guard.requirePlayer(sender)) return true;
                if (!guard.requireAdmin(sender)) return true;
                Player p = (Player) sender;

                if (args.length < 2) {
                    msg.send(p, "cmd.goto.usage");
                    return true;
                }

                String which = args[1].toLowerCase(Locale.ROOT);
                String base = settings.gameWorld;
                if (guard.isNextWorld(which, base)) {
                    msg.send(p, "cmd.goto.blocked_next");
                    return true;
                }
                if (guard.blockIfResetting(sender)) return true;
                World target = switch (which) {
                    case "lobby" -> Bukkit.getWorld(settings.lobbyWorld);
                    case "game" -> Bukkit.getWorld(base);
                    case "nether" -> Bukkit.getWorld(base + "_nether");
                    case "end" -> Bukkit.getWorld(base + "_the_end");
                    default -> Bukkit.getWorld(which);
                };

                if (target == null) {
                    msg.send(p, "cmd.goto.no_world", which);
                    return true;
                }

                try {
                    Location targetLoc = "lobby".equals(which)
                            ? settings.getLobbySpawn(target)
                            : target.getSpawnLocation();
                    if (guard.isNextWorld(target.getName(), base)) msg.send(p, "cmd.goto.blocked_next");
                    else msg.send(p, playerRoleManager.safeTeleport(p, targetLoc) ? "cmd.goto.ok" : "cmd.goto.failed", target.getName());
                } catch (RuntimeException ex) {
                    msg.send(p, "cmd.goto.failed", which);
                }
                return true;
            }

            case "wait": {
                if (!guard.requireAdmin(sender)) return true;
                if (game.getState() != GameState.COUNTDOWN) {
                    msg.send(sender, "cmd.wait.not_countdown");
                    return true;
                }
                game.extendCountdown(90);
                msg.send(sender, "cmd.wait.ok");
                return true;
            }

            default: {
                sendHelp(sender, label);
                return true;
            }
        }
    }

    private void sendHelp(CommandSender to, String label) {
        msg.send(to, "cmd.help.header");
        msg.send(to, "cmd.help.help", "/" + label + " help");
        msg.send(to, "cmd.help.join", "/" + label + " join [runner|hunter|spectator]");
        if (!to.hasPermission("minehunt.admin")) return;
        msg.send(to, "cmd.help.reload", "/" + label + " reload");
        msg.send(to, "cmd.help.start", "/" + label + " start");
        msg.send(to, "cmd.help.forcestart", "/" + label + " forcestart");
        msg.send(to, "cmd.help.end", "/" + label + " end");
        msg.send(to, "cmd.help.status", "/" + label + " status");
        msg.send(to, "cmd.help.lock", "/" + label + " lockroles <on|off>");
        msg.send(to, "cmd.help.lobby", "/" + label + " setlobby");
        msg.send(to, "cmd.help.goto", "/" + label + " goto <lobby|game|nether|end|world>");
        msg.send(to, "cmd.help.reset", "/" + label + " reset");
        msg.send(to, "cmd.help.wait", "/" + label + " wait");
    }

    /** Tab 补全：第一参数按权限给出子指令列表；其余参数按各子指令补全角色 / 开关 / 世界名等。 */
    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String alias, String[] args) {
        boolean isAdmin = sender.hasPermission("minehunt.admin");
        List<String> result = new ArrayList<>();

        if (args.length == 1) {
            List<String> subs = isAdmin ? SUB_COMMANDS_ADMIN : SUB_COMMANDS_PLAYER;
            StringUtil.copyPartialMatches(args[0], subs, result);
            if (!(sender instanceof Player)) result.removeAll(List.of("join", "setlobby", "goto"));
            return result;
        }

        if (args.length == 0) return List.of();
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (!(sender instanceof Player) && (sub.equals("join") || sub.equals("goto"))) return List.of();
        switch (sub) {
            case "join":
                if (args.length == 2) {
                    return StringUtil.copyPartialMatches(args[1], ROLES, result);
                }
                break;

            case "lockroles":
                if (!isAdmin) return Collections.emptyList();
                if (args.length == 2) return StringUtil.copyPartialMatches(args[1], ONOFF, result);
                break;

            case "setlobby":
                if (!isAdmin) return Collections.emptyList();
                return Collections.emptyList();

            case "goto":
                if (!isAdmin) return Collections.emptyList();
                if (args.length == 2) {
                    StringUtil.copyPartialMatches(args[1], TARGETS_BASE, result);
                    for (World w : Bukkit.getWorlds()) {
                        String name = w.getName();
                        if (!guard.isNextWorld(name, settingsProvider.get().gameWorld) && StringUtil.startsWithIgnoreCase(name, args[1])) {
                            result.add(name);
                        }
                    }
                    return result;
                }
                break;
        }

        return Collections.emptyList();
    }
}
