package top.chancelethay.minehunt;

import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import top.chancelethay.minehunt.menu.MenuConfig;
import top.chancelethay.minehunt.menu.MenuDefinition;

import java.io.File;
import java.util.*;
import java.util.logging.Logger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static top.chancelethay.minehunt.menu.MenuDefinition.MenuType.*;

class MenuDefinitionTest {
    private final List<String> soundQueries = new ArrayList<>();

    private YamlConfiguration defaults() throws Exception {
        var yaml = new YamlConfiguration();
        yaml.load(new File("src/main/resources/menu.yml"));
        return yaml;
    }

    private MenuDefinition parse(YamlConfiguration yaml) {
        // Paper 的 isItem/isAir/getMaxStackSize 需要在线注册表，只替换注册表查询。
        return MenuConfig.parse(yaml, Logger.getAnonymousLogger(), mat -> switch (mat) {
            case WATER, AIR -> 0;
            case IRON_SWORD, DIAMOND_BOOTS, IRON_AXE -> 1;
            default -> 64;
        }, key -> {
            soundQueries.add(key.toString());
            return null;
        });
    }

    @Test void expandsAllBordersAndOverlaysActionsOnSlot22() throws Exception {
        var definition = parse(defaults());
        Set<Integer> border = new TreeSet<>(List.of(9, 17));
        IntStream.rangeClosed(0, 8).forEach(border::add);
        IntStream.rangeClosed(18, 26).forEach(border::add);
        for (var type : List.of(MAIN, JOIN, TEAM)) {
            var page = definition.pages().get(type);
            var actual = new TreeSet<Integer>();
            page.decorations().forEach((slot, item) -> {
                if (item.material().name().endsWith("GLASS_PANE")) actual.add(slot);
            });
            assertEquals(border, actual);
            assertEquals(type == MAIN ? "close" : "back", page.actions().get(22).action());
            assertEquals(type == MAIN ? Material.BARRIER : Material.ARROW, page.itemAt(22).material());
            assertThrows(UnsupportedOperationException.class, page.actions()::clear);
        }
        assertEquals(List.of("minecraft:ui.button.click", "minecraft:ui.button.click",
                "minecraft:block.note_block.bass"), soundQueries);
    }

    @Test void rejectsNonItemsClampsStacksAndSkipsInvalidSlots() throws Exception {
        var yaml = defaults();
        yaml.set("menus.main.size", 26);
        yaml.set("menus.main.decorations.status.material", "WATER");
        yaml.set("menus.main.decorations.status.amount", 999);
        yaml.set("menus.main.decorations.stats.material", "AIR");
        yaml.set("menus.main.decorations.stats.amount", -100);
        yaml.set("menus.main.actions.open_team.amount", 100);
        yaml.set("menus.main.actions.close.slots", List.of(-1, 11, "27", "25-2147483647", "999999999999"));
        yaml.set("menu.sounds.open", "UI_BUTTON_CLICK");
        yaml.set("menu.sounds.deny", "BLOCK_NOTE_BLOCK_BASS");
        var page = parse(yaml).pages().get(MAIN);
        assertEquals(27, page.size());
        assertEquals(Material.STONE, page.itemAt(12).material());
        assertEquals(Material.STONE, page.itemAt(16).material());
        assertEquals(64, page.itemAt(12).amount());
        assertEquals(1, page.itemAt(16).amount());
        assertEquals(1, page.itemAt(10).amount());
        assertEquals(Set.of(10, 11, 22, 25, 26), page.actions().keySet());
        assertEquals("minecraft:ui.button.click", soundQueries.getFirst());
        assertEquals("minecraft:block.note_block.bass", soundQueries.getLast());
    }

    @Test void refusesEmptyConfigurationAndCyclesAndPreservesChainedPermissions() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> parse(new YamlConfiguration()));
        var yaml = defaults();
        yaml.set("menus.join.rooms.a.slot", 11);
        yaml.set("menus.join.rooms.a.action", "room:b");
        yaml.set("menus.join.rooms.a.permission", "room.a");
        yaml.set("menus.join.rooms.b.slot", 13);
        yaml.set("menus.join.rooms.b.action", "room:a");
        yaml.set("menus.join.rooms.b.permission", "room.b");
        assertThrows(IllegalArgumentException.class, () -> parse(yaml));
        yaml.set("menus.join.rooms.b.action", "join_runner");
        var button = parse(yaml).pages().get(JOIN).actions().get(11);
        assertEquals("join_runner", button.action());
        assertEquals(List.of("room.a", "room.b", "minehunt.play"), button.permissions());
    }
}
