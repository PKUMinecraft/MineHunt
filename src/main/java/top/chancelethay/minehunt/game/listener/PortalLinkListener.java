package top.chancelethay.minehunt.game.listener;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPortalEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import top.chancelethay.minehunt.utils.Settings;
import top.chancelethay.minehunt.utils.SettingsProvider;

import java.util.logging.Level;

public final class PortalLinkListener implements Listener {
    private final SettingsProvider settingsProvider;

    private enum PortalKind { NETHER, END, END_GATEWAY }
    private record Target(Location to, int search, int creation) {}

    public PortalLinkListener(SettingsProvider settingsProvider) { this.settingsProvider = settingsProvider; }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerPortal(PlayerPortalEvent e) {
        PortalKind kind = switch (e.getCause()) {
            case NETHER_PORTAL -> PortalKind.NETHER;
            case END_PORTAL -> PortalKind.END;
            case END_GATEWAY -> PortalKind.END_GATEWAY;
            default -> null;
        };
        Target target = route(e, e.getFrom(), e.getTo(), kind);
        if (target == null) return;
        e.setTo(target.to());
        e.setSearchRadius(target.search());
        e.setCreationRadius(target.creation());
        e.setCanCreatePortal(kind == PortalKind.NETHER);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityPortal(EntityPortalEvent e) {
        PortalKind kind = switch (e.getPortalType()) {
            case NETHER -> PortalKind.NETHER;
            case ENDER -> PortalKind.END;
            case END_GATEWAY -> PortalKind.END_GATEWAY;
            default -> null;
        };
        Target target = route(e, e.getFrom(), e.getTo(), kind);
        if (target == null) return;
        e.setTo(target.to());
        e.setSearchRadius(target.search());
        e.setCreationRadius(target.creation());
        e.setCanCreatePortal(kind == PortalKind.NETHER);
    }

    private Target route(Cancellable event, Location from, Location to, PortalKind kind) {
        Settings s = settingsProvider.get();
        World source = from.getWorld();
        World proposed = to == null ? null : to.getWorld();
        try {
            if (source == null || s.isManagedNextWorld(source.getName())
                    || (proposed != null && s.isManagedNextWorld(proposed.getName()))) {
                throw new IllegalStateException("Missing source or reserved next dimension");
            }
            if (!s.isManagedGameWorld(source.getName()) || kind == null) return null;
            // 折跃门在同一末地内部移动，保留原版已计算的目的地。
            if (kind == PortalKind.END_GATEWAY && source.getEnvironment() == World.Environment.THE_END) {
                if (proposed != source) throw new IllegalStateException("Invalid End gateway destination");
                return null;
            }
            if (kind == PortalKind.NETHER) {
                boolean entering = source.getEnvironment() == World.Environment.NORMAL;
                if (!entering && source.getEnvironment() != World.Environment.NETHER) {
                    throw new IllegalStateException("Nether portal outside overworld/nether");
                }
                World target = required(s.gameWorld + (entering ? "_nether" : ""));
                double factor = entering ? 0.125 : 8.0;
                return new Target(clampToBorder(target, from.getX() * factor, from.getY(), from.getZ() * factor),
                        entering ? 16 : 128, 16);
            }
            if (source.getEnvironment() == World.Environment.THE_END) {
                return new Target(required(s.gameWorld).getSpawnLocation(), 0, 0);
            }
            World end = required(s.gameWorld + "_the_end");
            Location entry = clampToBorder(end, 100.5, 49.0, 0.5);
            ensureEndEntryPlatform(end, entry.getBlockX(), entry.getBlockZ());
            return new Target(new Location(end, entry.getBlockX() + 0.5, 49, entry.getBlockZ() + 0.5, 90, 0), 0, 0);
        } catch (RuntimeException ex) {
            event.setCancelled(true);
            Bukkit.getLogger().log(Level.WARNING, "[MineHunt] Blocked portal from " + from + " to " + to, ex);
            return null;
        }
    }

    private World required(String name) {
        World world = Bukkit.getWorld(name);
        if (world == null || !settingsProvider.get().isManagedGameWorld(world.getName())) {
            throw new IllegalStateException("Missing portal dimension: " + name);
        }
        return world;
    }

    private Location clampToBorder(World world, double x, double y, double z) {
        WorldBorder border = world.getWorldBorder();
        Location center = border.getCenter();
        double radius = Math.max(0.0, border.getSize() / 2.0 - 16.0);
        double clampedY = world.getEnvironment() == World.Environment.NETHER
                ? Math.clamp(y, 5.0, 118.0) : Math.clamp(y, world.getMinHeight() + 2.0, world.getMaxHeight() - 4.0);
        return new Location(world, Math.clamp(x, center.getX() - radius, center.getX() + radius), clampedY,
                Math.clamp(z, center.getZ() - radius, center.getZ() + radius));
    }

    private void ensureEndEntryPlatform(World end, int cx, int cz) {
        for (int x = cx - 2; x <= cx + 2; x++) {
            for (int z = cz - 2; z <= cz + 2; z++) {
                Block floor = end.getBlockAt(x, 48, z);
                if (floor.getType() != Material.OBSIDIAN) floor.setType(Material.OBSIDIAN, false);
                for (int y = 49; y <= 52; y++) {
                    Block block = end.getBlockAt(x, y, z);
                    if (!block.getType().isAir()) block.setType(Material.AIR, false);
                }
            }
        }
    }
}
