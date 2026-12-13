package inkdark.smartanvil.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;

/** Persistent client settings. Defaults are deliberately conservative. */
public final class SmartAnvilConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("smartanvil.json");
    private static SmartAnvilConfig INSTANCE = new SmartAnvilConfig();

    public enum Mode { SMART, PRIORITY }
    public enum SidePriority { LEFT, RIGHT }
    public enum RemovalMode { NONE, CHEST, DROP }

    /** Master switch for Smart Anvil automation; OFF by default for safety. */
    public boolean enabled = false;
    /** Config schema version used for one-time migrations. */
    public int configVersion = 2;
    /** Maximum block distance used by the future anvil locator. */
    public int anvilSearchRadius = 8;
    public Mode mode = Mode.SMART;
    public SidePriority sidePriority = SidePriority.LEFT;
    /** Item removal is opt-in; never drop items by default. */
    public RemovalMode removalMode = RemovalMode.NONE;
    public int actionDelayTicks = 4;
    public int maxEnchantmentLines = 6;
    /** Maximum distinct enchantment IDs allowed on a book candidate; higher-count books are ignored, never deleted. */
    public int maxBookEnchantments = 4;
    public int maxTotalEnchantmentLevels = 100;
    public boolean autoRemoveMaxedBooks = false;
    public boolean preserveCompatibleEnchantments = true;
    public boolean requireEnoughExperience = true;
    public boolean showStatusMessages = true;
    public String enchantmentPriorityCsv = "minecraft:mending,minecraft:unbreaking,minecraft:efficiency,minecraft:sharpness";

    public static SmartAnvilConfig get() { return INSTANCE; }

    public static void load() {
        try {
            if (Files.exists(FILE)) {
                try (Reader reader = Files.newBufferedReader(FILE)) {
                    SmartAnvilConfig loaded = GSON.fromJson(reader, SmartAnvilConfig.class);
                    if (loaded != null) INSTANCE = loaded;
                }
            } else save();
            // One-time migration: completed enchanted books must remain in inventory.
            // Override the previous auto-drop setting, including old persisted configs.
            if (INSTANCE.configVersion < 2) {
                INSTANCE.autoRemoveMaxedBooks = false;
                INSTANCE.configVersion = 2;
            }
            INSTANCE.sanitize();
            save();
        } catch (Exception e) {
            System.err.println("[SmartAnvil] Could not load config; using safe defaults: " + e.getMessage());
            INSTANCE = new SmartAnvilConfig();
        }
    }

    public static void save() {
        try {
            Files.createDirectories(FILE.getParent());
            try (Writer writer = Files.newBufferedWriter(FILE)) { GSON.toJson(INSTANCE, writer); }
        } catch (Exception e) {
            System.err.println("[SmartAnvil] Could not save config: " + e.getMessage());
        }
    }

    private void sanitize() {
        anvilSearchRadius = Math.max(1, Math.min(16, anvilSearchRadius));
        actionDelayTicks = Math.max(1, Math.min(40, actionDelayTicks));
        maxEnchantmentLines = Math.max(1, Math.min(30, maxEnchantmentLines));
        maxBookEnchantments = Math.max(1, Math.min(16, maxBookEnchantments));
        maxTotalEnchantmentLevels = Math.max(1, Math.min(1000, maxTotalEnchantmentLevels));
        if (mode == null) mode = Mode.SMART;
        if (sidePriority == null) sidePriority = SidePriority.LEFT;
        if (removalMode == null) removalMode = RemovalMode.NONE;
        autoRemoveMaxedBooks = false;
        if (enchantmentPriorityCsv == null) enchantmentPriorityCsv = "";
    }
}
