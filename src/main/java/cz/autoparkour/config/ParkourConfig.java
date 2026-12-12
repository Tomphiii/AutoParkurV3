package cz.autoparkour.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public class ParkourConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance()
            .getConfigDir()
            .resolve("autoparkour_pro.json");

    public enum Mode {
        AUTO_PILOT("AUTO-PILOT"),
        EDGE_ASSIST("EDGE ASSIST");

        private final String displayName;

        Mode(String displayName) {
            this.displayName = displayName;
        }

        public String displayName() {
            return displayName;
        }

        public Mode next() {
            Mode[] values = values();
            return values[(ordinal() + 1) % values.length];
        }
    }

    public boolean enabled = false;
    public Mode mode = Mode.AUTO_PILOT;

    /** Automatický sprint při běhu a skocích. */
    public boolean autoSprint = true;

    /** Fázově přesný rozběh pro těžké skoky (3b+1y, 4b, diagonály). */
    public boolean runwayOptimizer = true;

    /** Automatický 45° air-strafe boost na extrémní skoky (3b+1y, 4b). */
    public boolean strafe45Boost = true;

    /** Chytré přibrzdění při dopadu na 1x1 blok, pokud nenavazuje plynulý řetěz. */
    public boolean airBrake = true;

    /** 360° skenování pro generovací parkour a ostré zatáčky. */
    public boolean omnidirectionalScan = true;

    /** Automatické řešení neo-jumpů kolem zdí/sloupů. */
    public boolean neoJumps = true;

    /** Rychlost pružinového vyhlazování kamery (14-24 působí přirozeně lidsky). */
    public float cameraSmoothness = 18.0f;

    /** Automatický přirozený sklon kamery (pitch) směrem k dalším blokům. */
    public boolean autoPitch = true;

    /** Horizontální dosah skenování bloků. */
    public double scanRadius = 6.5;

    /** Ochrana před lávou, ohněm, kaktusem, magmou a prašanem. */
    public boolean avoidHazards = true;

    /** HUD panel vpravo nahoře. */
    public boolean hudEnabled = true;
    public int hudMarginRight = 10;
    public int hudMarginTop = 10;

    public static ParkourConfig load() {
        if (Files.exists(CONFIG_PATH)) {
            try {
                String json = Files.readString(CONFIG_PATH);
                ParkourConfig loaded = GSON.fromJson(json, ParkourConfig.class);
                if (loaded != null) {
                    if (loaded.mode == null) loaded.mode = Mode.AUTO_PILOT;
                    if (loaded.cameraSmoothness < 5.0f) loaded.cameraSmoothness = 18.0f;
                    if (loaded.scanRadius < 5.0) loaded.scanRadius = 6.5;
                    if (loaded.hudMarginRight <= 0) loaded.hudMarginRight = 10;
                    if (loaded.hudMarginTop <= 0) loaded.hudMarginTop = 10;
                    return loaded;
                }
            } catch (Exception ignored) {
            }
        }
        ParkourConfig fresh = new ParkourConfig();
        fresh.save();
        return fresh;
    }

    public void save() {
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            Files.writeString(CONFIG_PATH, GSON.toJson(this));
        } catch (IOException ignored) {
        }
    }
}
