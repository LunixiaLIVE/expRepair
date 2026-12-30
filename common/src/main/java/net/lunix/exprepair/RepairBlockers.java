package net.lunix.exprepair;

import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The repair blockers other mods have registered. Internal: other mods use
 * {@link net.lunix.exprepair.api.ExpRepairApi}. Public only because that class is in another package.
 */
public final class RepairBlockers {

    public static final Logger LOGGER = LoggerFactory.getLogger("expRepair");

    private static final List<Blocker> BLOCKERS = new CopyOnWriteArrayList<>();

    private RepairBlockers() {}

    /** Adds a blocker; run the returned Runnable to remove it again. */
    public static Runnable add(String modId, Predicate<ServerPlayer> blocks, Function<ServerPlayer, Component> reason) {
        Blocker b = new Blocker(modId, blocks, reason);
        BLOCKERS.add(b);
        return () -> BLOCKERS.remove(b);
    }

    /** The first blocker that blocks repair for this player, or null. */
    public static Blocker first(ServerPlayer player) {
        for (Blocker b : BLOCKERS) {
            if (b.test(player)) return b;
        }
        return null;
    }

    /** The ids of the mods that registered a blocker, in order, without repeats. */
    public static List<String> modIds() {
        return BLOCKERS.stream().map(b -> b.modId).distinct().toList();
    }

    public static final class Blocker {
        private final String modId;
        private final Predicate<ServerPlayer> blocks;
        private final Function<ServerPlayer, Component> reason;
        private boolean loggedFailure = false;

        private Blocker(String modId, Predicate<ServerPlayer> blocks, Function<ServerPlayer, Component> reason) {
            this.modId  = modId;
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
        Component reason(ServerPlayer player) {
            if (reason == null) return null;
            try {
                return reason.apply(player);
            } catch (RuntimeException e) {
                return null;
            }
        }
    }
}
