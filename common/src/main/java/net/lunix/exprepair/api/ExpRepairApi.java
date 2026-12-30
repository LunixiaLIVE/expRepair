package net.lunix.exprepair.api;

import net.lunix.exprepair.RepairBlockers;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Lets other mods stop expRepair from repairing a player's gear, for example while the player is
 * in PvP or in combat.
 *
 * <pre>{@code
 * ExpRepairApi.Registration reg = ExpRepairApi.registerBlocker("mymod",
 *         player -> CombatTracker.inCombat(player),
 *         player -> Component.literal("Repair is disabled while in combat."));
 * // later, if needed:
 * reg.unregister();
 * }</pre>
 *
 * A blocker is checked for both manual (sneak + sprint + right-click) and passive repair. The
 * reason, if given, is shown to the player when a manual repair is blocked. Blockers run on the
 * server thread; one that throws is logged once and treated as "not blocking". Admins can list
 * the registered mods with /exprepair admin blockers.
 *
 * Register once, when your mod starts, not on every server start: in singleplayer that would add
 * another blocker each time a world is opened.
 *
 * To avoid a hard dependency, call this through reflection, or only when the mod "exprepair" is loaded.
 */
public final class ExpRepairApi {

    /** Bumped when this API gains features, so mods can check what they can use. */
    public static final int API_VERSION = 1;

    private ExpRepairApi() {}

    /** Handle returned by {@link #registerBlocker}; call {@link #unregister()} to remove the blocker. */
    public interface Registration {
        void unregister();
    }

    /** Same as {@link #registerBlocker(String, Predicate, Function)} with no reason message. */
    public static Registration registerBlocker(String modId, Predicate<ServerPlayer> blocks) {
        return registerBlocker(modId, blocks, null);
    }

    /**
     * @param modId  the registering mod's id, used in log messages
     * @param blocks returns true when repair should be blocked for this player
     * @param reason message shown on a blocked manual repair; may be null (no message)
     */
    public static Registration registerBlocker(String modId, Predicate<ServerPlayer> blocks,
                                               Function<ServerPlayer, Component> reason) {
        if (modId == null || blocks == null) throw new IllegalArgumentException("modId and blocks are required");
        Runnable remove = RepairBlockers.add(modId, blocks, reason);
        RepairBlockers.LOGGER.info("[expRepair] Repair blocker registered by {}", modId);
        return remove::run;
    }

    /** True if any registered blocker currently blocks repair for this player. */
    public static boolean isBlocked(ServerPlayer player) {
        return RepairBlockers.first(player) != null;
    }
}
