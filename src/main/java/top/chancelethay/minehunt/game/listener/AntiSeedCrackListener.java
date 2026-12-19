package top.chancelethay.minehunt.game.listener;

import net.minecraft.core.Holder;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldInitEvent;
import top.chancelethay.minehunt.utils.SettingsProvider;

import java.lang.reflect.Field;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;

/** 仅替换当前维度的普通随机分布策略，保留 Paper 带 key 的实现及同心环。 */
public final class AntiSeedCrackListener implements Listener {
    private final SettingsProvider settingsProvider;
    private final SecureRandom random = new SecureRandom();

    public AntiSeedCrackListener(SettingsProvider settingsProvider) {
        this.settingsProvider = settingsProvider;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onWorldInit(WorldInitEvent e) {
        String name = e.getWorld().getName();
        var s = settingsProvider.get();
        if (!s.isManagedGameWorld(name) && !s.isManagedNextWorld(name)) return;
        try {
            var state = ((CraftWorld) e.getWorld()).getHandle().getChunkSource().getGeneratorState();
            int count = randomize(state);
            String result = "[MineHunt] " + name + " randomized structure placements: " + count;
            Bukkit.getLogger().log(count > 0 ? Level.INFO : Level.WARNING, result);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
            Bukkit.getLogger().log(Level.WARNING, "[MineHunt] Cannot update structure salts for " + name, ex);
        }
    }

    private int randomize(ChunkGeneratorStructureState state) throws ReflectiveOperationException {
        List<Holder<StructureSet>> sets = new ArrayList<>(state.possibleStructureSets());
        int count = 0;
        for (int i = 0; i < sets.size(); i++) {
            StructureSet original = sets.get(i).value();
            RandomSpreadStructurePlacement replacement;
            if (original.placement() instanceof ChunkGeneratorStructureState.KeyedRandomSpreadStructurePlacement kp) {
                int salt;
                do { salt = random.nextInt(Integer.MAX_VALUE); } while (salt == kp.salt);
                replacement = new ChunkGeneratorStructureState.KeyedRandomSpreadStructurePlacement(
                        kp.key, kp.locateOffset, kp.frequencyReductionMethod, kp.frequency, salt,
                        kp.exclusionZone, kp.spacing(), kp.separation(), kp.spreadType());
            } else if (original.placement().getClass() == RandomSpreadStructurePlacement.class) {
                var p = (RandomSpreadStructurePlacement) original.placement();
                int salt;
                do { salt = random.nextInt(Integer.MAX_VALUE); } while (salt == p.salt);
                replacement = new RandomSpreadStructurePlacement(p.locateOffset, p.frequencyReductionMethod,
                        p.frequency, salt, p.exclusionZone, p.spacing(), p.separation(), p.spreadType());
            } else {
                continue;
            }
            sets.set(i, Holder.direct(new StructureSet(original.structures(), replacement)));
            count++;
        }
        if (count > 0) {
            Field field = ChunkGeneratorStructureState.class.getDeclaredField("possibleStructureSets");
            field.setAccessible(true);
            field.set(state, List.copyOf(sets));
        }
        return count;
    }
}
