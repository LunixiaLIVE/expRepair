package net.lunix.exprepair;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.Reader;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Per-player settings, saved to config/exprepair/playerdata.json.
 * A player with no entry gets the server defaults.
 */
public class PlayerDataStore {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type MAP_TYPE = new TypeToken<Map<String, PlayerEntry>>() {}.getType();

    private static Path dataPath;
    private static Map<String, PlayerEntry> data = new HashMap<>();

    public static class PlayerEntry {
        public boolean passivePermanent = false;
        public boolean manualPermanent  = false;
        public int     passiveThreshold = 0;
        public boolean loginMessage     = true;
    }

    /** Called by Exprepair.setup() before load() or save(). */
    public static void init(Path configDir) {
        dataPath = configDir.resolve("exprepair").resolve("playerdata.json");
    }

    public static void load() {
        data = new HashMap<>();
        if (!Files.exists(dataPath)) return;
        try (Reader reader = Files.newBufferedReader(dataPath)) {
            Map<String, PlayerEntry> loaded = GSON.fromJson(reader, MAP_TYPE);
            if (loaded != null) data = loaded;
        } catch (Exception e) {
            JsonFiles.keepBroken(dataPath, e);
        }
    }

    public static void save() {
        try {
            JsonFiles.write(dataPath, GSON.toJson(data, MAP_TYPE));
        } catch (Exception e) {
            RepairBlockers.LOGGER.warn("[expRepair] Could not save player data: {}", e.toString());
        }
    }

    /** The player's entry; a new one starts from the server defaults, not from all-off. */
    private static PlayerEntry entry(UUID uuid) {
        return data.computeIfAbsent(uuid.toString(), k -> {
            PlayerEntry e = new PlayerEntry();
            e.passivePermanent = Exprepair.defaultPassive;
            e.manualPermanent  = Exprepair.defaultManual;
            e.passiveThreshold = Exprepair.defaultThreshold;
            return e;
        });
    }

    /** Changes a player's entry and saves once. */
    private static void update(UUID uuid, Consumer<PlayerEntry> change) {
        change.accept(entry(uuid));
        save();
    }

    /** Turns passive or manual repair on or off; turning one on turns the other off. */
    public static void setMode(UUID uuid, boolean passive, boolean on) {
        update(uuid, e -> {
            if (passive) e.passivePermanent = on;
            else         e.manualPermanent  = on;
            if (on) {
                if (passive) e.manualPermanent  = false;
                else         e.passivePermanent = false;
            }
        });
    }

    public static void reset(UUID uuid, boolean passive, boolean manual, int threshold) {
        update(uuid, e -> {
            e.passivePermanent = passive;
            e.manualPermanent  = manual;
            e.passiveThreshold = threshold;
        });
    }

    public static boolean isPassivePermanent(UUID uuid) {
        PlayerEntry entry = data.get(uuid.toString());
        return entry != null ? entry.passivePermanent : Exprepair.defaultPassive;
    }

    public static boolean isManualPermanent(UUID uuid) {
        PlayerEntry entry = data.get(uuid.toString());
        return entry != null ? entry.manualPermanent : Exprepair.defaultManual;
    }

    public static int getPassiveThreshold(UUID uuid) {
        PlayerEntry entry = data.get(uuid.toString());
        return entry != null ? entry.passiveThreshold : Exprepair.defaultThreshold;
    }

    public static void setPassiveThreshold(UUID uuid, int value) {
        update(uuid, e -> e.passiveThreshold = value);
    }

    public static boolean isLoginMessageEnabled(UUID uuid) {
        PlayerEntry entry = data.get(uuid.toString());
        return entry == null || entry.loginMessage;
    }

    public static void setLoginMessageEnabled(UUID uuid, boolean value) {
        update(uuid, e -> e.loginMessage = value);
    }
}
