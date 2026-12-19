package top.chancelethay.minehunt.game.listener;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import io.papermc.paper.scoreboard.numbers.NumberFormat;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.scoreboard.*;
import io.papermc.paper.event.player.AsyncChatEvent;
import top.chancelethay.minehunt.utils.MessageService;
import top.chancelethay.minehunt.utils.SettingsProvider;
import top.chancelethay.minehunt.game.GameState;
import top.chancelethay.minehunt.game.PlayerRole;
import top.chancelethay.minehunt.game.manager.GameManager;
import top.chancelethay.minehunt.game.manager.PlayerRoleManager;
import top.chancelethay.minehunt.utils.Tasks;

import java.util.*;
import java.util.logging.Level;

/**
 * 记分板监听器
 *
 * 负责管理游戏的记分板显示，包括侧边栏状态信息和队伍列表。
 * 同时处理玩家头顶名字颜色和聊天格式。
 */
public final class BoardListener implements Listener {

    private static final String TEAM_HUNTER = "MH_HUNTER";
    private static final String TEAM_RUNNER = "MH_RUNNER";
    private static final String TEAM_SPEC   = "MH_SPEC";
    private static final String TEAM_LOBBY  = "MH_LOBBY";

    private static final int LIST_LIMIT = 3;
    private final GameManager gameManager;
    private PlayerRoleManager playerRoleManager;
    private final Tasks tasks;
    private final SettingsProvider settingsProvider;

    private Scoreboard board;
    private Objective sidebarObj;

    private Team teamHunter;
    private Team teamRunner;
    private Team teamSpec;
    private Team teamLobby;

    private record Line(String text, int score) {}
    private final Map<String, Line> lastSidebarLines = new HashMap<>();
    private final MessageService msg;
    private final LegacyComponentSerializer legacy = LegacyComponentSerializer.legacySection();
    private volatile boolean sidebarDirty;
    private GameState renderedState;
    private org.bukkit.scheduler.BukkitTask sidebarTickTask;

    private final List<String> cachedHunters = new ArrayList<>();
    private final List<String> cachedRunners = new ArrayList<>();

    public BoardListener(
            GameManager gameManager,
            PlayerRoleManager playerRoleManager,
            Tasks tasks,
            SettingsProvider settingsProvider, MessageService msg
    ) {
        this.gameManager = gameManager;
        this.playerRoleManager = playerRoleManager;
        this.tasks = tasks;
        this.settingsProvider = settingsProvider;
        this.msg = msg;
    }

    public void setPlayerRoleManager(PlayerRoleManager svc) {
        this.playerRoleManager = svc;
    }

    public void enable() {
        ScoreboardManager mgr = Bukkit.getScoreboardManager();
        if (mgr == null) return;
        board = mgr.getMainScoreboard();

        Objective oldObj = board.getObjective("minehunt");
        if (oldObj != null) {
            oldObj.unregister();
        }

        sidebarObj = board.registerNewObjective(
                "minehunt",
                Criteria.DUMMY,
                legacy.deserialize(msg.tr("board.title"))
        );
        sidebarObj.numberFormat(NumberFormat.blank());
        sidebarObj.setDisplaySlot(DisplaySlot.SIDEBAR);

        teamHunter = ensureTeam(board, TEAM_HUNTER, NamedTextColor.RED);
        teamRunner = ensureTeam(board, TEAM_RUNNER, NamedTextColor.GREEN);
        teamSpec   = ensureTeam(board, TEAM_SPEC,   NamedTextColor.GRAY);
        teamLobby  = ensureTeam(board, TEAM_LOBBY,  NamedTextColor.YELLOW);

        for (Player p : Bukkit.getOnlinePlayers()) {
            movePlayerBetweenTeams(p, null, playerRoleManager.getRole(p.getUniqueId()), false);
        }
        rebuildSidebarLines();

        sidebarTickTask = tasks.repeat(() -> {
            if (sidebarDirty || renderedState == GameState.RUNNING || renderedState == GameState.COUNTDOWN) {
                sidebarDirty = false;
                rebuildSidebarLines();
            }
        }, 20L, 20L);
    }

    public void disable() {
        if (sidebarTickTask != null) tasks.cancel(sidebarTickTask);
        sidebarTickTask = null;
        if (sidebarObj != null) clean("sidebar", () -> {
            if (sidebarObj.getScoreboard() != null) sidebarObj.unregister();
        });
        sidebarObj = null;
        for (Team team : new Team[]{teamHunter, teamRunner, teamSpec, teamLobby}) {
            if (team != null) clean("team", () -> {
                if (team.getScoreboard() != null) team.unregister();
            });
        }
        teamHunter = teamRunner = teamSpec = teamLobby = null;
        if (board != null) {
            for (Player p : Bukkit.getOnlinePlayers()) clean(p.getName(), () -> clearPlayerDisplayOverrides(p));
        }
        board = null;
        cachedHunters.clear();
        cachedRunners.clear();
        lastSidebarLines.clear();
        renderedState = null;
        sidebarDirty = false;
    }

    private void clean(String name, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (RuntimeException ex) {
            tasks.getPlugin().getLogger().log(Level.WARNING, "Failed to clear scoreboard for " + name, ex);
        }
    }

    public void refreshSettings(boolean previouslyExternalTab) {
        if (sidebarObj == null) return;
        sidebarObj.displayName(legacy.deserialize(msg.tr("board.title")));
        if (!previouslyExternalTab && settingsProvider.get().useExternalTab) {
            Bukkit.getOnlinePlayers().forEach(this::resetDisplay);
        }
        renderedState = null;
        rebuildSidebarLines();
    }

    public void markDirty() {
        sidebarDirty = true;
    }

    /** 自定义聊天渲染：在玩家名前加上其阵营颜色。当配置启用外部聊天插件（{@code useExternalChat}）时跳过。 */
    @EventHandler
    public void onAsyncChat(AsyncChatEvent e) {
        if (settingsProvider.get().useExternalChat) return;

        final Player sender = e.getPlayer();
        NamedTextColor color = NamedTextColor.WHITE;
        if (playerRoleManager != null) {
            color = resolvePlayerColor(sender.getUniqueId());
        }
        final Component coloredName = Component.text(sender.getName(), color);
        e.renderer((source, displayName, message, viewer) ->
                Component.empty()
                        .append(coloredName)
                        .append(Component.text(": ", NamedTextColor.WHITE))
                        .append(message)
        );
    }

    public void movePlayerBetweenTeams(Player p, PlayerRole oldRole, PlayerRole newRole, boolean updateSidebar) {
        if (p == null) return;
        String name = p.getName();

        Team team = getTeamForRole(newRole);
        if (team == null) return;
        // Bukkit 会在加入新队伍时移除同一记分板中的旧队伍成员关系。
        if (!team.hasEntry(name)) team.addEntry(name);
        if (updateSidebar) markDirty();
    }

    public void removeFromTeam(String playerName, PlayerRole role) {
        if (board == null || playerName == null || role == null) return;
        Team team = getTeamForRole(role);
        if (team != null) team.removeEntry(playerName);
    }

    public void clearPlayerDisplayOverrides(Player p) {
        if (settingsProvider.get().useExternalTab) return;
        if (p == null) return;
        resetDisplay(p);
    }

    private void resetDisplay(Player p) {
        p.playerListName(null);
        p.displayName(null);
    }

    public void applySinglePlayerColor(Player p) {
        if (settingsProvider.get().useExternalTab) return;
        if (p == null || playerRoleManager == null) return;
        NamedTextColor c = resolvePlayerColor(p.getUniqueId());
        Component colored = Component.text(p.getName()).color(c);
        p.playerListName(colored);
        p.displayName(colored);
    }

    private Team ensureTeam(Scoreboard b, String name, NamedTextColor color) {
        Team t = b.getTeam(name);
        if (t == null) t = b.registerNewTeam(name);
        t.color(color);
        t.prefix(Component.empty());
        t.suffix(Component.empty());
        t.setOption(Team.Option.NAME_TAG_VISIBILITY, Team.OptionStatus.ALWAYS);
        t.setOption(Team.Option.COLLISION_RULE, Team.OptionStatus.NEVER);
        t.setCanSeeFriendlyInvisibles(true);
        return t;
    }

    private Team getTeamForRole(PlayerRole role) {
        if (role == null) return teamLobby;
        return switch (role) {
            case HUNTER    -> teamHunter;
            case RUNNER    -> teamRunner;
            case SPECTATOR -> teamSpec;
            case LOBBY     -> teamLobby;
        };
    }

    /**
     * 重建侧边栏全部行：标题、状态、提示、猎人/速通名单（超出 {@link #LIST_LIMIT} 折叠为“等...”）与观战人数。
     * 通过对比 {@code lastSidebarLines} 做增量更新——移除消失的旧行、写入新行，避免整屏闪烁。
     */
    public void rebuildSidebarLines() {
        if (board == null || sidebarObj == null) return;
        if (playerRoleManager == null) return;

        cachedHunters.clear();
        cachedRunners.clear();
        int specCount = 0;

        for (Player p : Bukkit.getOnlinePlayers()) {
            PlayerRole role = playerRoleManager.getRole(p.getUniqueId());
            switch (role) {
                case HUNTER -> cachedHunters.add(p.getName());
                case RUNNER -> cachedRunners.add(p.getName());
                case SPECTATOR -> specCount++;
            }
        }

        Collections.sort(cachedHunters);
        Collections.sort(cachedRunners);

        GameState st = gameManager.getState();
        if (st != renderedState) {
            Bukkit.getOnlinePlayers().forEach(this::applySinglePlayerColor);
            renderedState = st;
        }
        String suffix = st.name().toLowerCase(Locale.ROOT);
        List<String> lines = new ArrayList<>(15);
        lines.add(msg.tr("board.state." + suffix));
        lines.add(switch (st) {
            case COUNTDOWN -> msg.tr("board.time.countdown", gameManager.getCountdownLeft());
            case RUNNING -> {
                long secs = Math.max(0, System.currentTimeMillis() - gameManager.getRoundStartMillis()) / 1000;
                yield msg.tr("board.time.running", String.format(Locale.ROOT, "%02d:%02d", secs / 60, secs % 60));
            }
            default -> msg.tr("board.time." + suffix);
        });
        lines.add("");
        appendRoleBlock(lines, "board.header.hunter", cachedHunters, "§c");
        lines.add("");
        appendRoleBlock(lines, "board.header.runner", cachedRunners, "§a");
        lines.add("");
        lines.add(msg.tr("board.spectator_count", specCount));

        int previousSize = lastSidebarLines.size();
        for (int i = 0; i < lines.size(); i++) {
            String entry = "mh_line_" + i;
            Line next = new Line(lines.get(i), 15 - i);
            Line old = lastSidebarLines.get(entry);
            if (next.equals(old)) continue;
            Score score = sidebarObj.getScore(entry);
            if (old == null || !old.text().equals(next.text())) score.customName(legacy.deserialize(next.text()));
            if (old == null || old.score() != next.score()) score.setScore(next.score());
            lastSidebarLines.put(entry, next);
        }
        for (int i = lines.size(); i < previousSize; i++) {
            String entry = "mh_line_" + i;
            sidebarObj.getScore(entry).resetScore();
            lastSidebarLines.remove(entry);
        }
    }

    private void appendRoleBlock(List<String> dest, String header, List<String> names, String color) {
        dest.add(msg.tr(header));
        if (names.isEmpty()) dest.add(msg.tr("board.empty"));
        for (int i = 0; i < Math.min(LIST_LIMIT, names.size()); i++) {
            String more = i == LIST_LIMIT - 1 && names.size() > LIST_LIMIT
                    ? msg.tr("board.more_suffix", names.size() - LIST_LIMIT) : "";
            dest.add(" " + color + "- " + names.get(i) + more);
        }
    }

    /** 解析玩家名应显示的颜色：游戏中按阵营着色（猎人红/速通绿/观战灰/大厅黄），结算阶段参赛者白、未参赛灰。 */
    public NamedTextColor resolvePlayerColor(UUID id) {
        if (playerRoleManager == null) return NamedTextColor.WHITE;
        GameState st = gameManager.getState();
        PlayerRole role = playerRoleManager.getRole(id);
        boolean participated = playerRoleManager.hasParticipatedThisRound(id);

        if (st == GameState.RUNNING || st == GameState.COUNTDOWN || st == GameState.STARTING || st == GameState.LOBBY) {
            if (role == PlayerRole.HUNTER)    return NamedTextColor.RED;
            if (role == PlayerRole.RUNNER)    return NamedTextColor.GREEN;
            if (role == PlayerRole.SPECTATOR) return NamedTextColor.GRAY;
            return NamedTextColor.YELLOW;
        }
        if (st == GameState.ENDED) {
            return participated ? NamedTextColor.WHITE : NamedTextColor.GRAY;
        }
        return NamedTextColor.WHITE;
    }

}
