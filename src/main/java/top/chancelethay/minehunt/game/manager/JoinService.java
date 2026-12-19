package top.chancelethay.minehunt.game.manager;

import org.bukkit.entity.Player;
import top.chancelethay.minehunt.game.GameState;
import top.chancelethay.minehunt.game.PlayerRole;
import top.chancelethay.minehunt.utils.MessageService;

import java.util.Locale;
import java.util.UUID;

/** 命令、菜单和大厅自动分配共用的主线程入口。null 表示自动平衡。 */
public final class JoinService {
    public record JoinResult(boolean success, PlayerRole assignedRole, String messageKey, Object... args) {}

    private final GameManager game;
    private final PlayerRoleManager roles;
    private final MessageService msg;

    public JoinService(GameManager game, PlayerRoleManager roles, MessageService msg) {
        this.game = game;
        this.roles = roles;
        this.msg = msg;
    }

    public JoinResult join(Player p, PlayerRole requested) {
        UUID id = p.getUniqueId();
        PlayerRole old = roles.getRole(id);
        GameState state = game.getState();
        if (!p.hasPermission("minehunt.play")) return new JoinResult(false, old, "guard.no.perm");
        if (state == GameState.STARTING) return new JoinResult(false, old, "cmd.join.starting_blocked");
        if (state != GameState.LOBBY && state != GameState.COUNTDOWN && state != GameState.RUNNING) {
            return new JoinResult(false, old, "cmd.join.locked");
        }
        boolean running = state == GameState.RUNNING;
        boolean active = roles.isActiveCompetitor(id);
        if (requested == PlayerRole.SPECTATOR) {
            if (running && active) {
                msg.broadcast("cmd.join.forfeit_broadcast", p.getName());
                roles.eliminateAndCheckEnd(id, old, p, null);
            } else if (old != requested && !roles.setRole(p, requested, false, true, false)) {
                return new JoinResult(false, old, "cmd.join.failed");
            }
            if (!running) game.onTeamsChanged();
            return new JoinResult(true, requested, running ? "cmd.join.spectator.running" : "cmd.join.spectator.after_clear");
        }
        if (requested == PlayerRole.LOBBY) return new JoinResult(false, old, "cmd.join.usage");
        if (running && !active) {
            if (roles.hasParticipatedThisRound(id)) return new JoinResult(false, old, "cmd.join.already_eliminated");
            if (!game.isLateJoinAllowed()) return new JoinResult(false, old, "cmd.join.locked");
        } else if (game.isRolesLocked()) {
            return new JoinResult(false, old, "cmd.join.locked");
        }

        PlayerRole target = requested == null ? roles.pickBalancedRole() : requested;
        if (old != target) {
            if (!roles.setRole(p, target, false, true, false)) return new JoinResult(false, old, "cmd.join.failed");
            if (running) {
                roles.recordParticipant(id, target);
                game.checkVictoryConditions();
            } else game.onTeamsChanged();
        }
        return new JoinResult(true, target, "cmd.join.ok", msg.tr("role." + target.name().toLowerCase(Locale.ROOT)));
    }
}
