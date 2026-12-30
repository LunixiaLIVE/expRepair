package net.lunix.exprepair;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandPermissionLevels;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;

import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

public class Exprepair {

    public static final String MOD_ID = "exprepair";

    // Server defaults from config/exprepair.json; players with no saved settings use these
    static boolean defaultPassive   = false;
    static boolean defaultManual    = false;
    static int     defaultThreshold = 0;
    static int     maxXpPerRepair   = 8;

    // Server-wide switches; when off, no player can use that mode
    static boolean allowPassive     = true;
    static boolean allowManual      = true;

    // Set by the loader entrypoint through setup()
    private static Path configDir;
    private static String modVersion = "unknown";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static Holder<Enchantment> mendingEntry = null;   // looked up when the server starts

    private static final EquipmentSlot[] SLOTS = {
        EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND,
        EquipmentSlot.HEAD, EquipmentSlot.CHEST,
        EquipmentSlot.LEGS, EquipmentSlot.FEET
    };

    // =========================================================================
    // Init
    // =========================================================================

    public static void setup(Path configDir, String modVersion) {
        Exprepair.configDir  = configDir;
        Exprepair.modVersion = modVersion;
        PlayerDataStore.init(configDir);
    }

    public static void onServerStarted(MinecraftServer server) {
        loadConfig();
        PlayerDataStore.load();
        mendingEntry = server.registryAccess()
            .lookupOrThrow(Registries.ENCHANTMENT)
            .get(Enchantments.MENDING)
            .orElse(null);
        if (mendingEntry == null) {
            RepairBlockers.LOGGER.warn("[expRepair] Mending is not registered (removed by a mod or datapack); repair is off.");
        }
    }

    public static void onServerStopped() {
        mendingEntry = null;
    }

    // =========================================================================
    // Manual repair
    // =========================================================================

    // Sneak + sprint + right-click. Nobody holds sneak and sprint together in normal play, so
    // shields, bows and other items keep their own sneak + right-click.
    public static InteractionResult onUseItem(Player player, Level world, InteractionHand hand) {
        if (world.isClientSide() || !(player instanceof ServerPlayer serverPlayer)) return InteractionResult.PASS;
        Input keys = serverPlayer.getLastClientInput();
        if (!keys.shift() || !keys.sprint()) return InteractionResult.PASS;

        ItemStack stack = player.getItemInHand(hand);
        if (!isEligible(serverPlayer) || !canMend(stack)) return InteractionResult.PASS;
        if (!allowManual || !PlayerDataStore.isManualPermanent(serverPlayer.getUUID())) return InteractionResult.PASS;
        RepairBlockers.Blocker blocker = RepairBlockers.first(serverPlayer);
        if (blocker != null) {
            Component reason = blocker.reason(serverPlayer);
            if (reason != null) player.sendOverlayMessage(reason);
            return InteractionResult.PASS;
        }

        int availableXp = (int) Math.min(maxXpPerRepair, getTotalXp(player));
        if (availableXp <= 0) {
            // PASS, so the item still does its normal right-click
            player.sendOverlayMessage(Component.literal("Not enough XP to repair.").withStyle(ChatFormatting.RED));
            return InteractionResult.PASS;
        }

        int xpToUse = repair(stack, availableXp);
        drainXp(serverPlayer, xpToUse);

        String msg = stack.getDamageValue() == 0
            ? "Item fully repaired."
            : "Partially repaired (" + (xpToUse * 2) + " durability).";
        player.sendOverlayMessage(Component.literal(msg).withStyle(ChatFormatting.GREEN));
        // SUCCESS_SERVER: the server plays the arm swing, so it shows without the mod on the client
        return InteractionResult.SUCCESS_SERVER;
    }

    // =========================================================================
    // Passive repair
    // =========================================================================

    public static void onServerTick(MinecraftServer server) {
        if (!allowPassive || mendingEntry == null || server.getTickCount() % 20 != 0) return;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!isEligible(player) || !PlayerDataStore.isPassivePermanent(player.getUUID())) continue;
            repairEquippedItems(player);
        }
    }

    private static void repairEquippedItems(ServerPlayer player) {
        // Cheap checks first; other mods' blockers only run when there is something to repair
        boolean anyToRepair = false;
        for (EquipmentSlot slot : SLOTS) {
            if (canMend(player.getItemBySlot(slot))) { anyToRepair = true; break; }
        }
        if (!anyToRepair) return;

        long reservedXp = getXpToReachLevel(PlayerDataStore.getPassiveThreshold(player.getUUID()));
        int availableXp = (int) Math.min(maxXpPerRepair, Math.max(0, getTotalXp(player) - reservedXp));
        if (availableXp <= 0) return;
        if (RepairBlockers.first(player) != null) return;

        int xpUsed = 0;
        for (EquipmentSlot slot : SLOTS) {
            ItemStack stack = player.getItemBySlot(slot);
            if (!canMend(stack)) continue;
            int remainingXp = availableXp - xpUsed;
            if (remainingXp <= 0) break;
            xpUsed += repair(stack, remainingXp);
        }
        if (xpUsed > 0) drainXp(player, xpUsed);
    }

    /** Damaged and has Mending. */
    private static boolean canMend(ItemStack stack) {
        return mendingEntry != null && !stack.isEmpty() && stack.isDamaged()
            && stack.getEnchantments().getLevel(mendingEntry) > 0;
    }

    /** Repairs up to maxXp worth of damage, 2 durability per XP like vanilla Mending. Returns the XP used. */
    private static int repair(ItemStack stack, int maxXp) {
        int damage  = stack.getDamageValue();
        int xpToUse = Math.min(maxXp, (damage + 1) / 2);
        stack.setDamageValue(Math.max(0, damage - xpToUse * 2));
        return xpToUse;
    }

    // =========================================================================
    // Login message
    // =========================================================================

    public static void onPlayerJoin(ServerPlayer player) {
        if (!PlayerDataStore.isLoginMessageEnabled(player.getUUID())) return;
        boolean passivePerm = PlayerDataStore.isPassivePermanent(player.getUUID());
        boolean manualPerm  = PlayerDataStore.isManualPermanent(player.getUUID());
        boolean passiveOn   = passivePerm && allowPassive;
        boolean manualOn    = manualPerm  && allowManual;
        int threshold       = PlayerDataStore.getPassiveThreshold(player.getUUID());

        player.sendSystemMessage(header("expRepair", "XP-based mending for your gear"));

        MutableComponent passiveStatus = allowPassive
            ? statusLabel(passivePerm).append(Component.literal("  "))
                .append(suggestButton("configure", "/exprepair passive",
                    "Toggle passive repair on/off"))
            : disabledLabel(" (admin)");
        player.sendSystemMessage(
            Component.literal("  Passive repair: ").withStyle(ChatFormatting.GRAY).append(passiveStatus));

        MutableComponent manualStatus = allowManual
            ? statusLabel(manualPerm).append(Component.literal("  "))
                .append(suggestButton("configure", "/exprepair manual",
                    "Toggle manual repair on/off"))
            : disabledLabel(" (admin)");
        player.sendSystemMessage(
            Component.literal("  Manual repair:  ").withStyle(ChatFormatting.GRAY).append(manualStatus));

        if (passiveOn) {
            player.sendSystemMessage(
                Component.literal("  XP threshold:   ").withStyle(ChatFormatting.GRAY)
                    .append(thresholdLabel(threshold))
                    .append(Component.literal("  "))
                    .append(suggestButton("change", "/exprepair threshold ",
                        "Set min XP levels passive repair won't spend below\n"
                        + "Usage: /exprepair threshold <levels>\nUse 0 to clear")));
        }

        MutableComponent tip = Component.literal("  ");
        if (manualOn) {
            tip.append(Component.literal("Sneak + sprint + right-click in air to manually repair.  ")
                .withStyle(ChatFormatting.GRAY));
        }
        tip.append(runButton("? help", "/exprepair", "View all expRepair commands"));
        player.sendSystemMessage(tip);
    }

    // =========================================================================
    // Command registration
    // =========================================================================

    public static void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
            Commands.literal("exprepair")
                .executes(ctx -> showHelp(ctx.getSource()))

                // Player commands
                .then(Commands.literal("passive")
                    .executes(ctx -> toggleMode(ctx.getSource(), true))
                )
                .then(Commands.literal("manual")
                    .executes(ctx -> toggleMode(ctx.getSource(), false))
                )
                .then(Commands.literal("threshold")
                    .executes(ctx -> showThreshold(ctx.getSource()))
                    .then(Commands.argument("levels", IntegerArgument.integer(0))
                        .executes(ctx -> setThreshold(ctx.getSource(),
                            IntegerArgument.getInteger(ctx, "levels"))))
                )
                .then(Commands.literal("loginmessage")
                    .executes(ctx -> toggleLoginMessage(ctx.getSource()))
                )

                // Admin: per-player
                .then(Commands.literal("admin")
                    .requires(Commands.hasPermission(CommandPermissionLevels.LEVEL_GAMEMASTERS))
                    .then(Commands.argument("target", EntityArgument.player())
                        .executes(ctx -> adminStatus(ctx.getSource(),
                            EntityArgument.getPlayer(ctx, "target")))
                        .then(Commands.literal("reset")
                            .executes(ctx -> adminReset(ctx.getSource(),
                                EntityArgument.getPlayer(ctx, "target"))))
                        .then(Commands.literal("passive")
                            .then(Commands.literal("on")
                                .executes(ctx -> adminSetMode(ctx.getSource(),
                                    EntityArgument.getPlayer(ctx, "target"), true, true)))
                            .then(Commands.literal("off")
                                .executes(ctx -> adminSetMode(ctx.getSource(),
                                    EntityArgument.getPlayer(ctx, "target"), true, false)))
                        )
                        .then(Commands.literal("manual")
                            .then(Commands.literal("on")
                                .executes(ctx -> adminSetMode(ctx.getSource(),
                                    EntityArgument.getPlayer(ctx, "target"), false, true)))
                            .then(Commands.literal("off")
                                .executes(ctx -> adminSetMode(ctx.getSource(),
                                    EntityArgument.getPlayer(ctx, "target"), false, false)))
                        )
                        .then(Commands.literal("threshold")
                            .then(Commands.argument("levels", IntegerArgument.integer(0))
                                .executes(ctx -> adminSetThreshold(ctx.getSource(),
                                    EntityArgument.getPlayer(ctx, "target"),
                                    IntegerArgument.getInteger(ctx, "levels"))))
                        )
                    )

                    // Admin: server settings
                    .executes(ctx -> showDefaults(ctx.getSource()))
                    .then(Commands.literal("passive")
                        .then(Commands.literal("on")
                            .executes(ctx -> setDefaultMode(ctx.getSource(), true, true)))
                        .then(Commands.literal("off")
                            .executes(ctx -> setDefaultMode(ctx.getSource(), true, false)))
                        .then(Commands.literal("allow")
                            .then(Commands.literal("on")
                                .executes(ctx -> setAllowMode(ctx.getSource(), true, true, true))
                                .then(Commands.literal("silent")
                                    .executes(ctx -> setAllowMode(ctx.getSource(), true, true, false)))
                            )
                            .then(Commands.literal("off")
                                .executes(ctx -> setAllowMode(ctx.getSource(), true, false, true))
                                .then(Commands.literal("silent")
                                    .executes(ctx -> setAllowMode(ctx.getSource(), true, false, false)))
                            )
                        )
                    )
                    .then(Commands.literal("manual")
                        .then(Commands.literal("on")
                            .executes(ctx -> setDefaultMode(ctx.getSource(), false, true)))
                        .then(Commands.literal("off")
                            .executes(ctx -> setDefaultMode(ctx.getSource(), false, false)))
                        .then(Commands.literal("allow")
                            .then(Commands.literal("on")
                                .executes(ctx -> setAllowMode(ctx.getSource(), false, true, true))
                                .then(Commands.literal("silent")
                                    .executes(ctx -> setAllowMode(ctx.getSource(), false, true, false)))
                            )
                            .then(Commands.literal("off")
                                .executes(ctx -> setAllowMode(ctx.getSource(), false, false, true))
                                .then(Commands.literal("silent")
                                    .executes(ctx -> setAllowMode(ctx.getSource(), false, false, false)))
                            )
                        )
                    )
                    .then(Commands.literal("threshold")
                        .executes(ctx -> showAdminThreshold(ctx.getSource()))
                        .then(Commands.argument("levels", IntegerArgument.integer(0))
                            .executes(ctx -> setDefaultThreshold(ctx.getSource(),
                                IntegerArgument.getInteger(ctx, "levels"))))
                    )
                    .then(Commands.literal("maxXpPerRepair")
                        .executes(ctx -> showAdminMaxXp(ctx.getSource()))
                        .then(Commands.argument("xp", IntegerArgument.integer(1))
                            .executes(ctx -> setDefaultMaxXp(ctx.getSource(),
                                IntegerArgument.getInteger(ctx, "xp"))))
                    )

                    // Admin: which mods can block repair
                    .then(Commands.literal("blockers")
                        .executes(ctx -> showBlockers(ctx.getSource()))
                    )

                    // Admin: reload
                    .then(Commands.literal("reload")
                        .executes(ctx -> adminReload(ctx.getSource(), true))
                        .then(Commands.literal("silent")
                            .executes(ctx -> adminReload(ctx.getSource(), false)))
                    )
                )

                // Player: version
                .then(Commands.literal("version")
                    .executes(ctx -> showVersion(ctx.getSource()))
                )

                // Player: view own status
                .then(Commands.literal("status")
                    .executes(ctx -> showPlayerStatus(ctx.getSource()))
                )

                // Player: view server defaults (read-only)
                .then(Commands.literal("serverdefaults")
                    .executes(ctx -> showServerDefaults(ctx.getSource()))
                )
        );
        dispatcher.register(Commands.literal("er")
            .redirect(dispatcher.getRoot().getChild("exprepair")));
    }

    // =========================================================================
    // Player command handlers
    // =========================================================================

    private static int showHelp(CommandSourceStack source) {
        String version = modVersion;
        source.sendSuccess(() -> header("expRepair v" + version, "Player Commands"), false);
        source.sendSuccess(() -> Component.empty(), false);

        source.sendSuccess(() -> Component.literal("  ")
            .append(suggestButton("/exprepair passive", "/exprepair passive", "Open passive repair options"))
            .append(Component.literal("\n    Auto-repairs all equipped Mending items once per second,\n"
                + "    spending up to " + maxXpPerRepair + " XP. Runs in the background.").withStyle(ChatFormatting.GRAY)), false);
        source.sendSuccess(() -> Component.empty(), false);

        source.sendSuccess(() -> Component.literal("  ")
            .append(suggestButton("/exprepair manual", "/exprepair manual", "Open manual repair options"))
            .append(Component.literal("\n    Sneak + sprint + right-click in air to repair the held Mending item.\n"
                + "    Uses up to " + maxXpPerRepair + " XP per click.").withStyle(ChatFormatting.GRAY)), false);
        source.sendSuccess(() -> Component.empty(), false);

        source.sendSuccess(() -> Component.literal("  ")
            .append(suggestButton("/exprepair threshold <levels>", "/exprepair threshold ",
                "Click to type: /exprepair threshold <levels>\nExample: /exprepair threshold 30"))
            .append(Component.literal("\n    Set an XP floor. Passive repair will not spend XP that\n"
                + "    would drop you below this many levels. Use 0 to clear.").withStyle(ChatFormatting.GRAY)), false);
        source.sendSuccess(() -> Component.literal("      ")
            .append(runButton("view", "/exprepair threshold", "View your current XP threshold"))
            .append(Component.literal("  "))
            .append(suggestButton("set to...", "/exprepair threshold ",
                "Type a level number then Enter.\nExample: /exprepair threshold 30\nUse 0 to clear."))
            .append(Component.literal("  "))
            .append(runButton("clear", "/exprepair threshold 0",
                "Remove the XP floor. Passive repair may use all XP.")), false);
        source.sendSuccess(() -> Component.empty(), false);

        source.sendSuccess(() -> Component.literal("  ")
            .append(runButton("/exprepair status", "/exprepair status",
                "View your current repair settings"))
            .append(Component.literal("\n    View your current passive, manual, and threshold settings.")
                .withStyle(ChatFormatting.GRAY)), false);
        source.sendSuccess(() -> Component.empty(), false);

        source.sendSuccess(() -> Component.literal("  ")
            .append(runButton("/exprepair serverdefaults", "/exprepair serverdefaults",
                "View server default settings"))
            .append(Component.literal("\n    View the server's default repair settings for new players.")
                .withStyle(ChatFormatting.GRAY)), false);
        source.sendSuccess(() -> Component.empty(), false);

        source.sendSuccess(() -> Component.literal("  ")
            .append(runButton("/exprepair loginmessage", "/exprepair loginmessage",
                "Toggle the login status message on or off"))
            .append(Component.literal("\n    Toggle whether the expRepair status message appears on login.")
                .withStyle(ChatFormatting.GRAY)), false);

        if (source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)) {
            source.sendSuccess(() -> Component.empty(), false);
            source.sendSuccess(() -> header("expRepair", "Admin Commands"), false);
            source.sendSuccess(() -> Component.empty(), false);

            source.sendSuccess(() -> Component.literal("  ")
                .append(suggestButton("/exprepair admin <player>", "/exprepair admin ",
                    "Click to type: /exprepair admin <player>\nSub-commands: reset,\n  passive on|off\n  manual on|off\n  threshold <n>"))
                .append(Component.literal("\n    View or set a player's repair settings.").withStyle(ChatFormatting.GRAY)), false);
            source.sendSuccess(() -> Component.empty(), false);

            source.sendSuccess(() -> Component.literal("  ")
                .append(runButton("/exprepair admin", "/exprepair admin",
                    "View server settings"))
                .append(Component.literal("\n    View or change server-wide settings.\n"
                    + "    Saves to config/exprepair.json immediately.\n"
                    + "    Sub-commands: passive on|off, manual on|off,\n"
                    + "      passive allow on|off, manual allow on|off,\n"
                    + "      threshold <n>, maxXpPerRepair <n>,\n"
                    + "      blockers, reload [silent]").withStyle(ChatFormatting.GRAY)), false);
            source.sendSuccess(() -> Component.empty(), false);

            source.sendSuccess(() -> Component.literal("  ")
                .append(runButton("/exprepair admin reload", "/exprepair admin reload",
                    "Re-read exprepair.json from disk.\nNo restart required."))
                .append(Component.literal("\n    Reload config/exprepair.json without restarting.\n"
                    + "    Updates all defaults immediately.").withStyle(ChatFormatting.GRAY)), false);
        }

        return 1;
    }

    private static int toggleMode(CommandSourceStack source, boolean passive) throws CommandSyntaxException {
        ServerPlayer player     = source.getPlayerOrException();
        String       label      = passive ? "Passive repair" : "Manual repair";
        String       otherLabel = passive ? "Manual repair"  : "Passive repair";
        String       subcommand = passive ? "passive" : "manual";
        if (!(passive ? allowPassive : allowManual)) {
            source.sendFailure(Component.literal("  " + label + " has been disabled by the server administrator.")
                .withStyle(ChatFormatting.RED));
            return 0;
        }

        UUID    uuid       = player.getUUID();
        boolean newState   = !(passive ? PlayerDataStore.isPassivePermanent(uuid) : PlayerDataStore.isManualPermanent(uuid));
        boolean otherWasOn = newState && (passive ? PlayerDataStore.isManualPermanent(uuid) : PlayerDataStore.isPassivePermanent(uuid));
        PlayerDataStore.setMode(uuid, passive, newState);

        source.sendSuccess(() -> Component.literal("  " + label + " ").withStyle(ChatFormatting.GRAY)
            .append(statusLabel(newState)), false);

        if (otherWasOn) {
            source.sendSuccess(() -> Component.literal("  " + otherLabel + " ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal("OFF").withStyle(ChatFormatting.RED))
                .append(Component.literal("  (only one mode can be active at a time)").withStyle(ChatFormatting.GRAY)), false);
        }
        if (newState && !passive) {
            source.sendSuccess(() -> Component.literal("  Tip: sneak + sprint + right-click in air while holding a damaged Mending item.")
                .withStyle(ChatFormatting.GRAY), false);
        }
        if (newState && passive) {
            source.sendSuccess(() -> Component.literal("  Tip: use ").withStyle(ChatFormatting.GRAY)
                .append(suggestButton("/exprepair threshold <levels>", "/exprepair threshold ",
                    "Protect a minimum XP level from passive repair.\nExample: /exprepair threshold 30"))
                .append(Component.literal(" to protect a minimum XP level.").withStyle(ChatFormatting.GRAY)), false);
        }
        source.sendSuccess(() -> Component.literal("  ")
            .append(runButton("undo", "/exprepair " + subcommand,
                "Undo: turn " + label + " back " + (newState ? "OFF" : "ON") + ".")), false);

        return 1;
    }

    private static int showThreshold(CommandSourceStack source) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        int threshold = PlayerDataStore.getPassiveThreshold(player.getUUID());

        source.sendSuccess(() -> header("XP Threshold", "passive repair floor"), false);
        source.sendSuccess(() -> Component.empty(), false);
        source.sendSuccess(() -> Component.literal(
            "  Passive repair only spends XP above this level floor.\n"
            + "  If you drop to or below the threshold, passive repair\n"
            + "  pauses until you regain enough XP.").withStyle(ChatFormatting.GRAY), false);
        source.sendSuccess(() -> Component.empty(), false);

        if (threshold == 0) {
            source.sendSuccess(() -> Component.literal("  Current: ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal("none").withStyle(ChatFormatting.YELLOW))
                .append(Component.literal(". All XP may be used for repairs.").withStyle(ChatFormatting.GRAY)), false);
        } else {
            source.sendSuccess(() -> Component.literal("  Current: ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal(threshold + " levels").withStyle(ChatFormatting.AQUA))
                .append(Component.literal(". XP below this will not be spent.").withStyle(ChatFormatting.GRAY)), false);
        }

        source.sendSuccess(() -> Component.empty(), false);
        source.sendSuccess(() -> Component.literal("  ")
            .append(suggestButton("set threshold", "/exprepair threshold ",
                "Type a level number then Enter.\nExamples:\n  /exprepair threshold 30\n  /exprepair threshold 0  (clear)"))
            .append(Component.literal("  "))
            .append(runButton("clear", "/exprepair threshold 0",
                "Remove the XP floor. Passive repair may use all XP.")), false);

        return 1;
    }

    private static int setThreshold(CommandSourceStack source, int levels) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        PlayerDataStore.setPassiveThreshold(player.getUUID(), levels);

        if (levels == 0) {
            source.sendSuccess(() -> Component.literal("  XP threshold cleared. Passive repair may use all stored XP.")
                .withStyle(ChatFormatting.GREEN), false);
        } else {
            source.sendSuccess(() -> Component.literal("  XP threshold set to ").withStyle(ChatFormatting.GREEN)
                .append(Component.literal(levels + " levels").withStyle(ChatFormatting.AQUA))
                .append(Component.literal(".").withStyle(ChatFormatting.GREEN)), false);
        }
        source.sendSuccess(() -> Component.literal("  ")
            .append(runButton("view threshold", "/exprepair threshold", "View your current XP threshold")), false);

        return 1;
    }

    private static int toggleLoginMessage(CommandSourceStack source) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        boolean current = PlayerDataStore.isLoginMessageEnabled(player.getUUID());
        boolean next = !current;
        PlayerDataStore.setLoginMessageEnabled(player.getUUID(), next);
        if (next) {
            source.sendSuccess(() -> Component.literal("  Login message enabled.")
                .withStyle(ChatFormatting.GREEN), false);
        } else {
            source.sendSuccess(() -> Component.literal("  Login message disabled.")
                .withStyle(ChatFormatting.GRAY), false);
        }
        return 1;
    }

    // =========================================================================
    // Admin: per-player management
    // =========================================================================

    private static int adminStatus(CommandSourceStack source, ServerPlayer target) {
        boolean passiveOn = PlayerDataStore.isPassivePermanent(target.getUUID());
        boolean manualOn  = PlayerDataStore.isManualPermanent(target.getUUID());
        int     threshold = PlayerDataStore.getPassiveThreshold(target.getUUID());
        String  name      = target.getName().getString();

        source.sendSuccess(() -> header(name, "expRepair Status"), false);
        source.sendSuccess(() -> Component.empty(), false);

        source.sendSuccess(() -> Component.literal("  Passive repair: ").withStyle(ChatFormatting.GRAY)
            .append(statusLabel(passiveOn)), false);

        source.sendSuccess(() -> Component.literal("  Manual repair:  ").withStyle(ChatFormatting.GRAY)
            .append(statusLabel(manualOn)), false);

        source.sendSuccess(() -> Component.literal("  XP threshold:   ").withStyle(ChatFormatting.GRAY)
            .append(thresholdLabel(threshold)), false);

        source.sendSuccess(() -> Component.empty(), false);
        source.sendSuccess(() -> Component.literal("  Actions:  ").withStyle(ChatFormatting.GRAY)
            .append(runButton("reset " + name, "/exprepair admin " + name + " reset",
                "Reset " + name + " to server defaults:\n"
                + "  Passive: " + (defaultPassive ? "ON" : "OFF") + "\n"
                + "  Manual: "  + (defaultManual  ? "ON" : "OFF") + "\n"
                + "  Threshold: " + thresholdText(defaultThreshold)))
            .append(Component.literal("  "))
            .append(suggestButton("passive...", "/exprepair admin " + name + " passive ",
                "/exprepair admin " + name + " passive on|off"))
            .append(Component.literal("  "))
            .append(suggestButton("manual...", "/exprepair admin " + name + " manual ",
                "/exprepair admin " + name + " manual on|off"))
            .append(Component.literal("  "))
            .append(suggestButton("threshold...", "/exprepair admin " + name + " threshold ",
                "/exprepair admin " + name + " threshold <levels>")), false);

        return 1;
    }

    private static int adminReset(CommandSourceStack source, ServerPlayer target) {
        PlayerDataStore.reset(target.getUUID(), defaultPassive, defaultManual, defaultThreshold);

        String name = target.getName().getString();

        source.sendSuccess(() -> Component.literal("  " + name + " reset to server defaults.")
            .withStyle(ChatFormatting.GREEN), true);
        source.sendSuccess(() -> Component.literal("  Passive: ").withStyle(ChatFormatting.GRAY)
            .append(statusLabel(defaultPassive))
            .append(Component.literal("  Manual: ").withStyle(ChatFormatting.GRAY))
            .append(statusLabel(defaultManual))
            .append(Component.literal("  Threshold: ").withStyle(ChatFormatting.GRAY))
            .append(thresholdLabel(defaultThreshold)), false);

        target.sendSystemMessage(header("expRepair", "your settings were reset by an admin"));
        target.sendSystemMessage(
            Component.literal("  Passive: ").withStyle(ChatFormatting.GRAY)
                .append(statusLabel(defaultPassive))
                .append(Component.literal("  Manual: ").withStyle(ChatFormatting.GRAY))
                .append(statusLabel(defaultManual))
                .append(Component.literal("  Threshold: ").withStyle(ChatFormatting.GRAY))
                .append(thresholdLabel(defaultThreshold)));
        target.sendSystemMessage(
            Component.literal("  ").append(runButton("? help", "/exprepair", "View all expRepair commands")));

        return 1;
    }

    private static int adminSetMode(CommandSourceStack source, ServerPlayer target, boolean passive, boolean state) {
        String name  = target.getName().getString();
        String mode  = passive ? "passive" : "manual";
        String other = passive ? "manual" : "passive";
        PlayerDataStore.setMode(target.getUUID(), passive, state);

        source.sendSuccess(() -> Component.literal("  " + name + " " + mode + " repair ").withStyle(ChatFormatting.GRAY)
            .append(statusLabel(state)), true);
        if (state) {
            source.sendSuccess(() -> Component.literal("  " + name + " " + other + " repair ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal("OFF").withStyle(ChatFormatting.RED))
                .append(Component.literal("  (only one mode active at a time)").withStyle(ChatFormatting.GRAY)), false);
        }

        target.sendSystemMessage(
            Component.literal("  expRepair ").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
                .append(Component.literal(passive ? "Passive repair " : "Manual repair ")
                    .withStyle(s -> s.withColor(ChatFormatting.GRAY).withBold(false)))
                .append(statusLabel(state))
                .append(Component.literal(" set by admin.").withStyle(ChatFormatting.GRAY)));
        if (state && !passive) {
            target.sendSystemMessage(
                Component.literal("  Sneak + sprint + right-click in air to repair a held Mending item.")
                    .withStyle(ChatFormatting.GRAY));
        }

        return 1;
    }

    private static int adminSetThreshold(CommandSourceStack source, ServerPlayer target, int levels) {
        PlayerDataStore.setPassiveThreshold(target.getUUID(), levels);
        String name = target.getName().getString();

        source.sendSuccess(() -> Component.literal("  " + name + " XP threshold set to ").withStyle(ChatFormatting.GREEN)
            .append(thresholdLabel(levels))
            .append(Component.literal(".").withStyle(ChatFormatting.GREEN)), true);

        target.sendSystemMessage(
            Component.literal("  expRepair ").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
                .append(Component.literal("XP threshold set to ").withStyle(s -> s.withColor(ChatFormatting.GRAY).withBold(false)))
                .append(thresholdLabel(levels))
                .append(Component.literal(" by admin.").withStyle(ChatFormatting.GRAY)));

        return 1;
    }

    private static int adminReload(CommandSourceStack source, boolean doBroadcast) {
        loadConfig();
        source.sendSuccess(() -> header("expRepair", "config reloaded"), false);
        source.sendSuccess(() -> Component.empty(), false);
        source.sendSuccess(() -> Component.literal("  maxXpPerRepair:    ").withStyle(ChatFormatting.GRAY)
            .append(Component.literal(maxXpPerRepair + " XP").withStyle(ChatFormatting.AQUA)), false);
        source.sendSuccess(() -> Component.literal("  Default passive:   ").withStyle(ChatFormatting.GRAY)
            .append(statusLabel(defaultPassive)), false);
        source.sendSuccess(() -> Component.literal("  Allow passive:     ").withStyle(ChatFormatting.GRAY)
            .append(statusLabel(allowPassive)), false);
        source.sendSuccess(() -> Component.literal("  Default manual:    ").withStyle(ChatFormatting.GRAY)
            .append(statusLabel(defaultManual)), false);
        source.sendSuccess(() -> Component.literal("  Allow manual:      ").withStyle(ChatFormatting.GRAY)
            .append(statusLabel(allowManual)), false);
        source.sendSuccess(() -> Component.literal("  Default threshold: ").withStyle(ChatFormatting.GRAY)
            .append(thresholdLabel(defaultThreshold)), false);
        if (doBroadcast) {
            MutableComponent broadcast = header("expRepair", "config reloaded")
                .append(Component.literal("\n  Max XP/repair: ").withStyle(ChatFormatting.GRAY))
                .append(Component.literal(maxXpPerRepair + " XP").withStyle(ChatFormatting.AQUA))
                .append(Component.literal("  |  Passive: ").withStyle(ChatFormatting.GRAY))
                .append(allowPassive ? statusLabel(defaultPassive) : disabledLabel(""))
                .append(Component.literal("  |  Manual: ").withStyle(ChatFormatting.GRAY))
                .append(allowManual ? statusLabel(defaultManual) : disabledLabel(""))
                .append(Component.literal("  |  Threshold: ").withStyle(ChatFormatting.GRAY))
                .append(thresholdLabel(defaultThreshold));
            source.getServer().getPlayerList().getPlayers()
                .forEach(p -> p.sendSystemMessage(broadcast));
        }
        return 1;
    }

    private static int showBlockers(CommandSourceStack source) {
        List<String> mods = RepairBlockers.modIds();
        source.sendSuccess(() -> header("expRepair", "Repair Blockers"), false);
        source.sendSuccess(() -> Component.literal("  Mods that can pause repair for a player:").withStyle(ChatFormatting.GRAY), false);
        if (mods.isEmpty()) {
            source.sendSuccess(() -> Component.literal("  none").withStyle(ChatFormatting.YELLOW), false);
        }
        for (String mod : mods) {
            source.sendSuccess(() -> Component.literal("  - ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal(mod).withStyle(ChatFormatting.AQUA)), false);
        }
        return 1;
    }

    private static int showVersion(CommandSourceStack source) {
        String version = modVersion;
        source.sendSuccess(() -> Component.literal("◆ ").withStyle(ChatFormatting.GOLD)
            .append(Component.literal("expRepair").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD))
            .append(Component.literal(" v" + version).withStyle(s -> s.withColor(ChatFormatting.AQUA).withBold(false))), false);
        return 1;
    }

    private static int showPlayerStatus(CommandSourceStack source) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        boolean passiveOn = PlayerDataStore.isPassivePermanent(player.getUUID());
        boolean manualOn  = PlayerDataStore.isManualPermanent(player.getUUID());
        int     threshold = PlayerDataStore.getPassiveThreshold(player.getUUID());

        source.sendSuccess(() -> header("expRepair", "Your Settings"), false);
        source.sendSuccess(() -> Component.empty(), false);

        MutableComponent passiveLine = Component.literal("  Passive repair: ").withStyle(ChatFormatting.GRAY);
        if (!allowPassive) {
            passiveLine.append(disabledLabel(" (blocked by admin)"));
        } else {
            passiveLine.append(statusLabel(passiveOn));
        }
        source.sendSuccess(() -> passiveLine, false);

        MutableComponent manualLine = Component.literal("  Manual repair:  ").withStyle(ChatFormatting.GRAY);
        if (!allowManual) {
            manualLine.append(disabledLabel(" (blocked by admin)"));
        } else {
            manualLine.append(statusLabel(manualOn));
        }
        source.sendSuccess(() -> manualLine, false);

        source.sendSuccess(() -> Component.literal("  XP threshold:   ").withStyle(ChatFormatting.GRAY)
            .append(thresholdLabel(threshold)), false);

        source.sendSuccess(() -> Component.empty(), false);
        source.sendSuccess(() -> Component.literal("  ")
            .append(runButton("toggle passive", "/exprepair passive", "Toggle passive repair on/off"))
            .append(Component.literal("  "))
            .append(runButton("toggle manual", "/exprepair manual", "Toggle manual repair on/off"))
            .append(Component.literal("  "))
            .append(suggestButton("set threshold", "/exprepair threshold ",
                "Set your XP floor\n/exprepair threshold <levels>")), false);

        return 1;
    }

    private static int showServerDefaults(CommandSourceStack source) {
        source.sendSuccess(() -> header("expRepair", "Server Defaults"), false);
        source.sendSuccess(() -> Component.empty(), false);
        source.sendSuccess(() -> Component.literal(
            "  These are the server's default settings for new players.").withStyle(ChatFormatting.GRAY), false);
        source.sendSuccess(() -> Component.empty(), false);

        source.sendSuccess(() -> Component.literal("  Passive repair:    ").withStyle(ChatFormatting.GRAY)
            .append(allowPassive ? statusLabel(defaultPassive)
                : disabledLabel(" (blocked by admin)")), false);

        source.sendSuccess(() -> Component.literal("  Manual repair:     ").withStyle(ChatFormatting.GRAY)
            .append(allowManual ? statusLabel(defaultManual)
                : disabledLabel(" (blocked by admin)")), false);

        source.sendSuccess(() -> Component.literal("  Default threshold: ").withStyle(ChatFormatting.GRAY)
            .append(thresholdLabel(defaultThreshold)), false);

        source.sendSuccess(() -> Component.literal("  Max XP per repair: ").withStyle(ChatFormatting.GRAY)
            .append(Component.literal(maxXpPerRepair + " XP").withStyle(ChatFormatting.AQUA)), false);

        return 1;
    }

    // =========================================================================
    // Admin: server defaults
    // =========================================================================

    private static int showDefaults(CommandSourceStack source) {
        source.sendSuccess(() -> header("expRepair", "Server Defaults"), false);
        source.sendSuccess(() -> Component.empty(), false);
        source.sendSuccess(() -> Component.literal(
            "  Applied to new players with no saved data.\n"
            + "  Stored in config/exprepair.json.").withStyle(ChatFormatting.GRAY), false);
        source.sendSuccess(() -> Component.empty(), false);

        source.sendSuccess(() -> Component.literal("  Passive repair:    ").withStyle(ChatFormatting.GRAY)
            .append(statusLabel(defaultPassive)).append(Component.literal("  "))
            .append(runButton("on",  "/exprepair admin passive on",  "Set default passive repair ON"))
            .append(Component.literal("  "))
            .append(runButton("off", "/exprepair admin passive off", "Set default passive repair OFF")), false);

        source.sendSuccess(() -> Component.literal("  Passive allowed:   ").withStyle(ChatFormatting.GRAY)
            .append(statusLabel(allowPassive)).append(Component.literal("  "))
            .append(runButton("allow", "/exprepair admin passive allow on",
                "Allow players to enable passive repair"))
            .append(Component.literal("  "))
            .append(runButton("block", "/exprepair admin passive allow off",
                "Prevent players from using passive repair entirely")), false);

        source.sendSuccess(() -> Component.literal("  Manual repair:     ").withStyle(ChatFormatting.GRAY)
            .append(statusLabel(defaultManual)).append(Component.literal("  "))
            .append(runButton("on",  "/exprepair admin manual on",  "Set default manual repair ON"))
            .append(Component.literal("  "))
            .append(runButton("off", "/exprepair admin manual off", "Set default manual repair OFF")), false);

        source.sendSuccess(() -> Component.literal("  Manual allowed:    ").withStyle(ChatFormatting.GRAY)
            .append(statusLabel(allowManual)).append(Component.literal("  "))
            .append(runButton("allow", "/exprepair admin manual allow on",
                "Allow players to enable manual repair"))
            .append(Component.literal("  "))
            .append(runButton("block", "/exprepair admin manual allow off",
                "Prevent players from using manual repair entirely")), false);

        source.sendSuccess(() -> Component.literal("  Default threshold: ").withStyle(ChatFormatting.GRAY)
            .append(thresholdLabel(defaultThreshold))
            .append(Component.literal("  "))
            .append(suggestButton("set", "/exprepair admin threshold ",
                "Set default XP threshold\n/exprepair admin threshold <levels>"))
            .append(Component.literal("  "))
            .append(runButton("clear", "/exprepair admin threshold 0", "Set default threshold to 0")), false);

        source.sendSuccess(() -> Component.literal("  Max XP per repair: ").withStyle(ChatFormatting.GRAY)
            .append(Component.literal(maxXpPerRepair + " XP").withStyle(ChatFormatting.AQUA))
            .append(Component.literal("  "))
            .append(suggestButton("set", "/exprepair admin maxXpPerRepair ",
                "Set max XP spent per repair tick\n/exprepair admin maxXpPerRepair <xp>")), false);

        return 1;
    }

    private static int setDefaultMode(CommandSourceStack source, boolean passive, boolean state) {
        String mode  = passive ? "passive" : "manual";
        String other = passive ? "manual" : "passive";
        if (passive) { defaultPassive = state; if (state) defaultManual  = false; }
        else         { defaultManual  = state; if (state) defaultPassive = false; }
        saveConfig();
        source.sendSuccess(() -> Component.literal("  Default " + mode + " repair set to ").withStyle(ChatFormatting.GREEN)
            .append(statusLabel(state))
            .append(Component.literal(". Saved to config.").withStyle(ChatFormatting.GREEN)), true);
        if (state) {
            source.sendSuccess(() -> Component.literal("  Default " + other + " repair set to ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal("OFF").withStyle(ChatFormatting.RED))
                .append(Component.literal("  (only one mode can be default at a time)").withStyle(ChatFormatting.GRAY)), false);
        }
        source.sendSuccess(() -> Component.literal("  Use ").withStyle(ChatFormatting.GRAY)
            .append(suggestButton("/exprepair admin <player> reset", "/exprepair admin ",
                "Reset a specific player to apply new defaults"))
            .append(Component.literal(" to apply to an existing player.").withStyle(ChatFormatting.GRAY)), false);
        return 1;
    }

    private static int setAllowMode(CommandSourceStack source, boolean passive, boolean state, boolean doBroadcast) {
        String label = passive ? "Passive repair" : "Manual repair";
        String mode  = passive ? "passive" : "manual";
        if (passive) allowPassive = state;
        else         allowManual  = state;
        saveConfig();
        if (state) {
            source.sendSuccess(() -> Component.literal("  " + label + " is now ")
                .withStyle(ChatFormatting.GREEN)
                .append(Component.literal("ALLOWED").withStyle(ChatFormatting.GREEN))
                .append(Component.literal(". Players may enable it. Saved to config.").withStyle(ChatFormatting.GREEN)), true);
        } else {
            source.sendSuccess(() -> Component.literal("  " + label + " is now ")
                .withStyle(ChatFormatting.RED)
                .append(Component.literal("BLOCKED").withStyle(ChatFormatting.RED))
                .append(Component.literal(". No player can use " + mode + " repair. Saved to config.").withStyle(ChatFormatting.RED)), true);
        }
        if (doBroadcast) {
            MutableComponent broadcast = header("expRepair", "server update")
                .append(Component.literal("\n  " + label + " has been ").withStyle(ChatFormatting.GRAY))
                .append(state
                    ? Component.literal("ALLOWED").withStyle(ChatFormatting.GREEN)
                    : Component.literal("BLOCKED").withStyle(ChatFormatting.RED))
                .append(Component.literal(" by an administrator.").withStyle(ChatFormatting.GRAY));
            source.getServer().getPlayerList().getPlayers()
                .forEach(p -> p.sendSystemMessage(broadcast));
        }
        return 1;
    }

    private static int showAdminThreshold(CommandSourceStack source) {
        source.sendSuccess(() -> Component.literal("  Default XP threshold: ").withStyle(ChatFormatting.GRAY)
            .append(thresholdLabel(defaultThreshold))
            .append(Component.literal("  "))
            .append(suggestButton("set", "/exprepair admin threshold ",
                "Set default XP threshold\n/exprepair admin threshold <levels>\nUse 0 to clear"))
            .append(Component.literal("  "))
            .append(runButton("clear", "/exprepair admin threshold 0", "Clear default XP threshold")), false);
        return 1;
    }

    private static int showAdminMaxXp(CommandSourceStack source) {
        source.sendSuccess(() -> Component.literal("  Max XP per repair: ").withStyle(ChatFormatting.GRAY)
            .append(Component.literal(maxXpPerRepair + " XP").withStyle(ChatFormatting.AQUA))
            .append(Component.literal("  "))
            .append(suggestButton("set", "/exprepair admin maxXpPerRepair ",
                "Set max XP spent per repair tick\n/exprepair admin maxXpPerRepair <xp>")), false);
        return 1;
    }

    private static int setDefaultThreshold(CommandSourceStack source, int levels) {
        defaultThreshold = levels;
        saveConfig();
        source.sendSuccess(() -> Component.literal("  Default XP threshold set to ").withStyle(ChatFormatting.GREEN)
            .append(thresholdLabel(levels))
            .append(Component.literal(". Saved to config.").withStyle(ChatFormatting.GREEN)), true);
        return 1;
    }

    private static int setDefaultMaxXp(CommandSourceStack source, int xp) {
        maxXpPerRepair = xp;
        saveConfig();
        source.sendSuccess(() -> Component.literal("  Max XP per repair set to ").withStyle(ChatFormatting.GREEN)
            .append(Component.literal(xp + " XP").withStyle(ChatFormatting.AQUA))
            .append(Component.literal(". Saved to config.").withStyle(ChatFormatting.GREEN)), true);
        return 1;
    }

    // =========================================================================
    // Config
    // =========================================================================

    private static void loadConfig() {
        Path configPath = configDir.resolve("exprepair.json");
        if (!Files.exists(configPath)) {
            saveConfig();
            return;
        }
        try (Reader reader = Files.newBufferedReader(configPath)) {
            JsonObject obj = GSON.fromJson(reader, JsonObject.class);
            if (obj == null) return;
            if (obj.has("maxXpPerRepair"))   maxXpPerRepair   = Math.max(1, obj.get("maxXpPerRepair").getAsInt());
            if (obj.has("defaultPassive"))   defaultPassive   = obj.get("defaultPassive").getAsBoolean();
            if (obj.has("defaultManual"))    defaultManual    = obj.get("defaultManual").getAsBoolean();
            if (obj.has("defaultThreshold")) defaultThreshold = Math.max(0, obj.get("defaultThreshold").getAsInt());
            if (obj.has("allowPassive"))     allowPassive     = obj.get("allowPassive").getAsBoolean();
            if (obj.has("allowManual"))      allowManual      = obj.get("allowManual").getAsBoolean();
            // Only one mode can be the default; manual wins
            if (defaultPassive && defaultManual) defaultPassive = false;
        } catch (Exception e) {
            JsonFiles.keepBroken(configPath, e);
        }
    }

    private static void saveConfig() {
        JsonObject obj = new JsonObject();
        obj.addProperty("maxXpPerRepair",   maxXpPerRepair);
        obj.addProperty("defaultPassive",   defaultPassive);
        obj.addProperty("defaultManual",    defaultManual);
        obj.addProperty("defaultThreshold", defaultThreshold);
        obj.addProperty("allowPassive",     allowPassive);
        obj.addProperty("allowManual",      allowManual);
        try {
            JsonFiles.write(configDir.resolve("exprepair.json"), GSON.toJson(obj));
        } catch (Exception e) {
            RepairBlockers.LOGGER.warn("[expRepair] Could not save exprepair.json: {}", e.toString());
        }
    }

    // =========================================================================
    // UI helpers
    // =========================================================================

    private static MutableComponent header(String title, String subtitle) {
        return Component.literal("◆ ").withStyle(ChatFormatting.GOLD)
            .append(Component.literal(title).withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD))
            .append(Component.literal(" - " + subtitle)
                .withStyle(s -> s.withColor(ChatFormatting.GRAY).withBold(false)));
    }

    private static String thresholdText(int levels) {
        return levels == 0 ? "none" : levels + " levels";
    }

    private static MutableComponent thresholdLabel(int levels) {
        return Component.literal(thresholdText(levels))
            .withStyle(levels == 0 ? ChatFormatting.YELLOW : ChatFormatting.AQUA);
    }

    /** "DISABLED" in dark gray, with an optional gray note such as " (admin)". */
    private static MutableComponent disabledLabel(String note) {
        MutableComponent label = Component.literal("DISABLED").withStyle(ChatFormatting.DARK_GRAY);
        if (!note.isEmpty()) label.append(Component.literal(note).withStyle(ChatFormatting.GRAY));
        return label;
    }

    private static MutableComponent statusLabel(boolean on) {
        return on
            ? Component.literal("ON").withStyle(ChatFormatting.GREEN)
            : Component.literal("OFF").withStyle(ChatFormatting.RED);
    }

    private static MutableComponent suggestButton(String label, String command, String tooltip) {
        return Component.literal("[" + label + "]")
            .withStyle(style -> style
                .withColor(ChatFormatting.AQUA)
                .withUnderlined(true)
                .withClickEvent(new ClickEvent.SuggestCommand(command))
                .withHoverEvent(new HoverEvent.ShowText(Component.literal(tooltip)))
            );
    }

    private static MutableComponent runButton(String label, String command, String tooltip) {
        return Component.literal("[" + label + "]")
            .withStyle(style -> style
                .withColor(ChatFormatting.GREEN)
                .withUnderlined(true)
                .withClickEvent(new ClickEvent.RunCommand(command))
                .withHoverEvent(new HoverEvent.ShowText(Component.literal(tooltip)))
            );
    }

    // =========================================================================
    // Shared helpers
    // =========================================================================

    private static boolean isEligible(ServerPlayer player) {
        return player.isAlive()
            && player.gameMode.getGameModeForPlayer() == GameType.SURVIVAL;
    }


    // XP totals are long: past about 21,000 levels they no longer fit in an int

    private static long getTotalXp(Player player) {
        return getXpToReachLevel(player.experienceLevel)
            + Math.round(player.experienceProgress * player.getXpNeededForNextLevel());
    }

    private static void drainXp(ServerPlayer player, int amount) {
        long remaining = Math.max(0, getTotalXp(player) - amount);
        // Draining only lowers the level, so count down from the current one
        int newLevel = player.experienceLevel;
        while (newLevel > 0 && getXpToReachLevel(newLevel) > remaining) newLevel--;
        player.setExperienceLevels(newLevel);
        player.setExperiencePoints((int) (remaining - getXpToReachLevel(newLevel)));
    }

    /** Total XP needed to reach a level (vanilla formula). Very large levels cap at Long.MAX_VALUE. */
    private static long getXpToReachLevel(int level) {
        if (level <= 16) return (long) level * level + 6L * level;
        if (level <= 31) return (long) (2.5 * level * level - 40.5 * level + 360);
        return (long) (4.5 * level * level - 162.5 * level + 2220);
    }

}
