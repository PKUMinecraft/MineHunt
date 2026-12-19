package top.chancelethay.minehunt.menu;

import org.bukkit.Material;
import org.bukkit.Sound;

import java.util.List;
import java.util.Map;

/** 校验完成的菜单快照。渲染与点击共用同一份槽位映射。 */
public record MenuDefinition(boolean lobbyOnly, long cooldownMillis, int updateTicks,
                             Sound openSound, Sound clickSound, Sound denySound,
                             boolean lobbyItemEnabled, int lobbySlot, Icon lobbyItem,
                             Map<String, String> permissions, Map<MenuType, Page> pages) {
    public MenuDefinition {
        permissions = Map.copyOf(permissions);
        pages = Map.copyOf(pages);
    }

    public enum MenuType { MAIN, JOIN, TEAM }

    public record Icon(Material material, int amount, int damage, String name, List<String> lore, String skullOwner) {
        public Icon { lore = List.copyOf(lore); }
    }

    public record Button(Icon icon, String action, List<String> permissions) {
        public Button { permissions = List.copyOf(permissions); }
    }

    public record Page(String title, int size, Map<Integer, Icon> decorations, Map<Integer, Button> actions) {
        public Page {
            decorations = Map.copyOf(decorations);
            actions = Map.copyOf(actions);
        }

        /** 先铺装饰，再用动作覆盖同一槽位。 */
        public Icon itemAt(int slot) {
            Button button = actions.get(slot);
            return button == null ? decorations.get(slot) : button.icon();
        }
    }
}
