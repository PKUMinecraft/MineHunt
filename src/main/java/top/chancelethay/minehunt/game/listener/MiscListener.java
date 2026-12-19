package top.chancelethay.minehunt.game.listener;

import org.bukkit.NamespacedKey;
import org.bukkit.Material;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.EnderDragon;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.PiglinBarterEvent;
import org.bukkit.inventory.ItemStack;
import java.util.HashSet;
import java.util.concurrent.ThreadLocalRandom;
import top.chancelethay.minehunt.utils.SettingsProvider;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import top.chancelethay.minehunt.game.PlayerRole;
import top.chancelethay.minehunt.game.manager.PlayerRoleManager;
import top.chancelethay.minehunt.utils.Settings;
import top.chancelethay.minehunt.game.GameState;
import top.chancelethay.minehunt.game.WinReason;
import top.chancelethay.minehunt.game.manager.GameManager;
import top.chancelethay.minehunt.utils.MessageService;

import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * 游戏流程杂项监听器
 * 监听特定的游戏内事件以触发胜负判定或特殊规则。
 * 包括末影龙击杀判定和伤害减免规则。
 */
public final class MiscListener implements Listener {

    private final GameManager gameManager;
    private final MessageService msg;
    private final SettingsProvider settingsProvider;
    private final PlayerRoleManager playerRoleManager;

    private long strongholdRound = -1;
    private final Set<UUID> announced = new HashSet<>();
    private static final NamespacedKey FOLLOW_ENDER_EYE_KEY = NamespacedKey.minecraft("story/follow_ender_eye");

    private static final Set<String> PRIVATE_CMD = Set.of(
            "msg", "tell", "w", "r", "reply", "whisper"
    );

    private static final Set<String> BLOCKED_CMD = Set.of(
            "locate", "seed"
    );

    public MiscListener(GameManager gameManager,
                        MessageService msg,
                        SettingsProvider settingsProvider,
                        PlayerRoleManager playerRoleManager) {
        this.gameManager = gameManager;
        this.msg = msg;
        this.settingsProvider = settingsProvider;
        this.playerRoleManager = playerRoleManager;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDragonDeath(EntityDeathEvent e) {
        if (gameManager.getState() == GameState.RUNNING && e.getEntity() instanceof EnderDragon dragon
                && dragon.getWorld().getName().equals(settingsProvider.get().gameWorld + "_the_end")) {
            gameManager.tryEnd(WinReason.RUNNERS_Kill_Dragon);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onAdvancement(PlayerAdvancementDoneEvent e) {
        Player p = e.getPlayer();
        if (gameManager.getState() != GameState.RUNNING || !FOLLOW_ENDER_EYE_KEY.equals(e.getAdvancement().getKey())
                || playerRoleManager.getRole(p.getUniqueId()) != PlayerRole.RUNNER
                || !p.getWorld().getName().equals(settingsProvider.get().gameWorld)) return;
        long round = gameManager.getRoundId();
        if (strongholdRound != round) {
            strongholdRound = round;
            announced.clear();
        }
        if (announced.add(p.getUniqueId())) {
            var loc = p.getLocation();
            msg.broadcast("runner.stronghold", p.getName(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGHEST)
    public void onPlayerDamageReduction(EntityDamageEvent e) {
        if (gameManager.getState() != GameState.RUNNING || !(e.getEntity() instanceof Player p)
                || !playerRoleManager.isGameWorld(p.getWorld())) return;
        Settings s = settingsProvider.get();
        if (e.getDamageSource().getDamageType() == DamageType.BAD_RESPAWN_POINT) {
            e.setDamage(e.getDamage() * s.blockExplosionDamageMultiplier);
        } else if (e.getCause() == EntityDamageEvent.DamageCause.LAVA) {
            e.setDamage(e.getDamage() * s.lavaDamageMultiplier);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onBarter(PiglinBarterEvent e) {
        Settings s = settingsProvider.get();
        if (gameManager.getState() != GameState.RUNNING || !s.piglinPearlBoostEnabled
                || !e.getEntity().getWorld().getName().equals(s.gameWorld + "_nether")
                || e.getOutcome().stream().anyMatch(item -> item.getType() == Material.ENDER_PEARL)) return;
        var random = ThreadLocalRandom.current();
        if (random.nextDouble() < s.piglinPearlChance) {
            e.getOutcome().clear();
            e.getOutcome().add(new ItemStack(Material.ENDER_PEARL, random.nextInt(2, 5)));
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.LOWEST)
    public void onCommandPreprocess(PlayerCommandPreprocessEvent e) {
        String msgRaw = e.getMessage().trim();
        if (msgRaw.length() < 2) return;

        String[] parts = msgRaw.substring(1).split("\\s+");
        if (parts.length == 0) return;

        if (e.getPlayer().hasPermission("minehunt.admin")) return;
        String command = parts[0].toLowerCase(Locale.ROOT);
        String cmd = command.substring(command.lastIndexOf(':') + 1);
        if (BLOCKED_CMD.contains(cmd)) {
            e.setCancelled(true);
            msg.send(e.getPlayer(), "guard.blocked_cmd");
        } else if (settingsProvider.get().disablePrivateChat && PRIVATE_CMD.contains(cmd)) {
            e.setCancelled(true);
            msg.send(e.getPlayer(), "guard.no_private_chat");
        }
    }
}
