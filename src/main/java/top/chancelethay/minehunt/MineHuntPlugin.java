package top.chancelethay.minehunt;

import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import top.chancelethay.minehunt.command.*;
import top.chancelethay.minehunt.menu.LobbyMenuService;
import top.chancelethay.minehunt.stats.StatsService;
import top.chancelethay.minehunt.utils.*;
import top.chancelethay.minehunt.game.listener.*;
import top.chancelethay.minehunt.game.manager.*;

import org.bukkit.configuration.file.YamlConfiguration;
import top.chancelethay.minehunt.game.GameState;

import java.io.File;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * MineHunt 插件主类
 * 负责插件的生命周期管理、配置文件加载、依赖注入以及各模块的初始化。
 * 采用分步装配策略以解决管理器之间的循环依赖问题。
 */
@SuppressWarnings("unused")
public final class MineHuntPlugin extends JavaPlugin {

    // 基础设施
    private SettingsProvider settingsProvider;
    private JoinService joinService;
    private MessageService msg;
    private Tasks tasks;

    // 核心管理器
    private PlayerRoleManager playerRoleManager;
    private GameManager gameManager;
    private GameWorldManager worldManager;

    // 业务服务
    private SpawnScatterManager spawnScatterManager;
    private TrackingListener trackingListener;
    private LobbyListener lobbyListener;
    private StatsService statsService;
    private LobbyMenuService lobbyMenuService;

    // 监听器与指令
    private BoardListener boardListener;
    private CommandGuard commandGuard;
    private MineHuntCommand mineHuntCommand;
    private PortalLinkListener portalLinkListener;
    private PlayerLifecycleListener playerLifecycleListener;
    private MiscListener miscListener;

    private MineHuntPapiExpansion papiExpansion;
    private boolean shutDown;

    @Override
    public void onEnable() {
        shutDown = false;
        try {
            loadAll();
            getLogger().info("MineHunt enabled.");
        } catch (Throwable failure) {
            getLogger().log(Level.SEVERE, "MineHunt initialization failed", failure);
            shutdownAll();
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    @Override
    public void onDisable() {
        shutdownAll();
    }

    private void shutdownAll() {
        if (shutDown) return;
        shutDown = true;
        if (lobbyMenuService != null) cleanup("menu", lobbyMenuService::shutdown);
        if (gameManager != null) cleanup("game", gameManager::shutdown);
        if (worldManager != null) cleanup("worlds", worldManager::shutdown);
        if (trackingListener != null) cleanup("tracking", trackingListener::stop);
        if (boardListener != null) cleanup("scoreboard", boardListener::disable);
        if (papiExpansion != null) cleanup("PlaceholderAPI", () -> {
            if (!papiExpansion.unregister()) getLogger().warning("PlaceholderAPI could not unregister MineHunt");
            papiExpansion = null;
        });
        if (lobbyListener != null) cleanup("lobby", lobbyListener::disable);
        if (tasks != null) cleanup("tasks", tasks::close);
        if (statsService != null) cleanup("stats", statsService::shutdown);
    }

    private void cleanup(String component, Runnable action) {
        try {
            action.run();
        } catch (Throwable failure) {
            getLogger().log(Level.SEVERE, "Failed to stop " + component, failure);
        }
    }

    private void loadAll() {
        // 1. 初始化基础配置与工具
        Settings settings = SettingsLoader.load(this);
        this.settingsProvider = new SettingsProvider(settings);
        this.msg = new MessageService(this, settings.messagesPrefix, settings.localeTag);
        this.tasks = new Tasks(this);
        this.statsService = new StatsService(this, tasks);

        // 2. 初始化世界管理并加载必要世界
        getServer().getPluginManager().registerEvents(new AntiSeedCrackListener(settingsProvider), this);
        this.worldManager = new GameWorldManager(tasks, settingsProvider);
        this.worldManager.ensureWorlds(settings);

        // 3. 初始化基础服务
        this.trackingListener = new TrackingListener(msg, tasks, this, null, settingsProvider);
        this.spawnScatterManager = new SpawnScatterManager(settingsProvider, tasks);

        // 4. 构建核心管理器
        // 实例化 GameManager，RoleManager 暂留空
        this.gameManager = new GameManager(
                settingsProvider,
                msg,
                worldManager,
                tasks,
                spawnScatterManager,
                trackingListener,
                null
        );

        // 实例化 BoardListener，传入 Tasks
        this.boardListener = new BoardListener(gameManager, null, tasks, settingsProvider, msg);

        // 实例化 RoleManager，注入所有依赖
        this.playerRoleManager = new PlayerRoleManager(
                gameManager,
                boardListener,
                trackingListener,
                settingsProvider,
                msg,
                tasks
        );

        // 5. 补全延迟依赖注入
        this.trackingListener.setPlayerRoleManager(playerRoleManager);
        this.spawnScatterManager.setPlayerRoleManager(playerRoleManager);
        this.gameManager.setPlayerRoleManager(playerRoleManager);
        this.boardListener.setPlayerRoleManager(playerRoleManager);
        this.trackingListener.setGameManager(gameManager);
        this.playerRoleManager.setSpawnScatterManager(spawnScatterManager);
        this.gameManager.setStatsService(statsService);

        // 6. 构建上层服务与监听器
        this.joinService = new JoinService(gameManager, playerRoleManager, msg);
        this.lobbyListener = new LobbyListener(
                settingsProvider,
                gameManager,
                playerRoleManager,
                tasks, joinService
        );

        this.lobbyMenuService = new LobbyMenuService(
                this,
                settingsProvider,
                msg,
                gameManager,
                worldManager,
                playerRoleManager,
                statsService,
                tasks, joinService
        );

        this.playerLifecycleListener = new PlayerLifecycleListener(
                gameManager,
                msg,
                lobbyListener,
                trackingListener,
                settingsProvider,
                playerRoleManager,
                tasks,
                lobbyMenuService,
                statsService
        );

        // 7. 完成最终连接
        this.gameManager.setLobbyCoordinator(lobbyListener);
        this.gameManager.setLobbyMenuService(lobbyMenuService);

        PluginCommand cmd = Objects.requireNonNull(getCommand("minehunt"), "Missing minehunt command in plugin.yml");
        commandGuard = new CommandGuard(msg, gameManager, worldManager);
        mineHuntCommand = new MineHuntCommand(this, msg, settingsProvider, gameManager, worldManager,
                playerRoleManager, commandGuard, joinService);
        portalLinkListener = new PortalLinkListener(settingsProvider);
        miscListener = new MiscListener(gameManager, msg, settingsProvider, playerRoleManager);

        // 所有依赖已就绪，开始接收事件。
        PluginManager pm = getServer().getPluginManager();
        lobbyListener.enable();
        boardListener.enable();
        lobbyMenuService.enable();
        trackingListener.start();
        pm.registerEvents(portalLinkListener, this);
        pm.registerEvents(playerLifecycleListener, this);
        pm.registerEvents(lobbyMenuService, this);
        pm.registerEvents(miscListener, this);
        pm.registerEvents(boardListener, this);
        cmd.setExecutor(mineHuntCommand);
        cmd.setTabCompleter(mineHuntCommand);

        if (pm.isPluginEnabled("PlaceholderAPI")) {
            var expansion = new MineHuntPapiExpansion(this, gameManager, playerRoleManager);
            if (expansion.register()) papiExpansion = expansion;
            else getLogger().warning("PlaceholderAPI declined MineHunt registration.");
        }
    }

    public boolean reloadAllConfigs(Consumer<String> warningConsumer) {
        try {
            Settings candidate = readSettings(warningConsumer);
            Runnable installLanguage = msg.prepareReload(candidate.messagesPrefix, candidate.localeTag);
            Runnable installMenu = lobbyMenuService.prepareReload();
            Settings previous = getSettings();
            publishSettings(candidate);
            installLanguage.run();
            installMenu.run();
            boardListener.refreshSettings(previous.useExternalTab);
            return true;
        } catch (Exception ex) {
            getLogger().log(Level.WARNING, "MineHunt reload failed", ex);
            warningConsumer.accept(Objects.toString(ex.getMessage(), ex.getClass().getSimpleName()));
            return false;
        }
    }

    public void reloadSettingsOnly() {
        try {
            Settings previous = getSettings();
            publishSettings(readSettings(getLogger()::warning));
            boardListener.refreshSettings(previous.useExternalTab);
        } catch (Exception ex) {
            throw new IllegalStateException("Cannot reload config.yml", ex);
        }
    }

    private Settings readSettings(Consumer<String> warningConsumer) throws java.io.IOException,
            org.bukkit.configuration.InvalidConfigurationException {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(new File(getDataFolder(), "config.yml"));
        if (yaml.getKeys(false).isEmpty()) throw new IllegalArgumentException("Empty config.yml");
        Settings old = getSettings();
        if (gameManager.getState() != GameState.LOBBY
                && (!old.gameWorld.equals(yaml.getString("game.world", "minehunt_game"))
                || !old.lobbyWorld.equals(yaml.getString("lobby.world", "world")))) {
            yaml.set("game.world", old.gameWorld);
            yaml.set("lobby.world", old.lobbyWorld);
            String warning = msg.tr("cmd.reload.world_change_ignored");
            getLogger().warning(warning);
            warningConsumer.accept(warning);
        }
        return SettingsLoader.loadFromConfig(yaml, getLogger());
    }

    private void publishSettings(Settings next) {
        Settings old = getSettings();
        boolean worldsChanged = !old.gameWorld.equals(next.gameWorld) || !old.lobbyWorld.equals(next.lobbyWorld);
        // WorldInitEvent 需立即看到候选世界名。
        settingsProvider.update(next);
        try {
            if (worldsChanged) worldManager.ensureWorlds(next);
            reloadConfig();
        } catch (RuntimeException | Error failure) {
            settingsProvider.update(old);
            throw failure;
        }
    }

    public Settings getSettings() { return settingsProvider.get(); }
    public GameManager getGameManager() { return gameManager; }
    public PlayerRoleManager getPlayerRoleManager() { return playerRoleManager; }
}
