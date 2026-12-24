package net.lunix.exprepair.api;

import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Lets other mods stop expRepair from repairing a player's gear, e.g. while they are in combat.
 *
 * <pre>{@code
 * ExpRepairApi.Registration reg = ExpRepairApi.registerBlocker("mymod",
 *         player -> CombatTracker.inCombat(player),
 *         player -> Component.literal("Repair is disabled while in combat."));
 * // later, if needed:
 * reg.unregister();
 * }</pre>
 *
 * A blocker is checked for both manual (shift + right-click) and passive repair. The reason, if
 * given, is shown to the player when a manual repair is blocked. Blockers run on the server
 * thread; one that throws is logged once and treated as "not blocking".
 */
public final class ExpRepairApi {

    /** Bumped when this API gains features, so mods can check what they can use. */
    public static final int API_VERSION = 1;

    private static final Logger LOGGER = LoggerFactory.getLogger("expRepair");
    private static final List<Blocker> BLOCKERS = new CopyOnWriteArrayList<>();

    private ExpRepairApi() {}

    /** Handle returned by {@link #registerBlocker}; call {@link #unregister()} to remove it. */
    public interface Registration {
        void unregister();
    }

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
        Blocker b = new Blocker(modId, blocks, reason);
        BLOCKERS.add(b);
        LOGGER.info("[expRepair] Repair blocker registered by {}", modId);
        return () -> BLOCKERS.remove(b);
    }

    /** True if any registered blocker currently blocks repair for this player. */
    public static boolean isBlocked(ServerPlayer player) {
        return firstBlocker(player) != null;
    }

    /**
     * The first blocker that blocks this player, or null. Internal to expRepair, but public so
     * the main class (another package) can show the blocker's reason.
     */
    public static Blocker firstBlocker(ServerPlayer player) {
        for (Blocker b : BLOCKERS) {
            if (b.test(player)) return b;
        }
        return null;
    }

    public static final class Blocker {
        private final String modId;
        private final Predicate<ServerPlayer> blocks;
        private final Function<ServerPlayer, Component> reason;
        private boolean loggedFailure = false;

        private Blocker(String modId, Predicate<ServerPlayer> blocks, Function<ServerPlayer, Component> reason) {
            this.modId = modId;
            this.blocks = blocks;
            this.reason = reason;
        }

        private boolean test(ServerPlayer player) {
            try {
                return blocks.test(player);
            } catch (RuntimeException e) {
                if (!loggedFailure) {
                    loggedFailure = true;
                    LOGGER.warn("[expRepair] Repair blocker from {} threw; ignoring it: {}", modId, e.toString());
                }
                return false;
            }
        }

        /** The message to show for a blocked manual repair, or null. */
        public Component reason(ServerPlayer player) {
            if (reason == null) return null;
            try {
                return reason.apply(player);
            } catch (RuntimeException e) {
                return null;
            }
        }
    }
}
