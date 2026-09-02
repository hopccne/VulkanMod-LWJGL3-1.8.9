package net.vulkanmod.config;

import net.vulkanmod.Initializer;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Properties;

/**
 * Settings for the in-game menu, persisted next to the game's other configuration.
 *
 * <p>Read from the render path every frame, so the values are plain static fields rather than
 * map lookups, and writing only happens when the menu changes something.
 */
public final class VulkanModConfig {

    private VulkanModConfig() {}

    /**
     * How often queued chunk sections are allowed to be sent to the mesher, in client ticks.
     *
     * <p>Chunk meshing is the most expensive thing the game does while terrain is streaming in,
     * and it competes with the frame it is streaming into. Spacing the uploads out trades how
     * quickly terrain appears for a steadier frame rate. OFF keeps vanilla's behaviour of draining
     * the queue every frame.
     */
    public enum LazyChunkLoading {
        OFF("OFF", 0),
        LOWEST("Lowest", 30),
        LOW("Low", 15),
        MEDIUM("Medium", 10),
        HIGH("High", 5),
        HIGHEST("Highest", 2);

        public final String label;
        /** Ticks between chunk queue drains; 0 means every frame, as vanilla does. */
        public final int ticks;

        LazyChunkLoading(String label, int ticks) {
            this.label = label;
            this.ticks = ticks;
        }

        public String display() {
            return ticks == 0 ? "OFF (Vanilla chunk loading - NO FPS BOOST)"
                              : label + " (Every " + ticks + " ticks)";
        }

        public LazyChunkLoading next() {
            LazyChunkLoading[] all = values();
            return all[(ordinal() + 1) % all.length];
        }
    }

    public static LazyChunkLoading lazyChunkLoading = LazyChunkLoading.OFF;
    public static boolean shadows = true;

    /** Client ticks since launch, so the chunk throttle can space drains out in game time. */
    public static int tickCounter = 0;

    private static File file;

    private static File file() {
        if (file == null) {
            File dir = new File("config");
            if (!dir.exists()) dir.mkdirs();
            file = new File(dir, "vulkanmod.properties");
        }
        return file;
    }

    public static void load() {
        File f = file();
        if (!f.exists()) return;

        Properties props = new Properties();
        try (FileInputStream in = new FileInputStream(f)) {
            props.load(in);
        } catch (Exception e) {
            Initializer.LOGGER.warn("[Config] could not read {}, using defaults", f, e);
            return;
        }

        String lazy = props.getProperty("lazyChunkLoading");
        if (lazy != null) {
            try {
                lazyChunkLoading = LazyChunkLoading.valueOf(lazy);
            } catch (IllegalArgumentException ignored) {
                // A value from a newer or hand edited file; the default stands.
            }
        }
        shadows = Boolean.parseBoolean(props.getProperty("shadows", "true"));
    }

    public static void save() {
        Properties props = new Properties();
        props.setProperty("lazyChunkLoading", lazyChunkLoading.name());
        props.setProperty("shadows", Boolean.toString(shadows));

        try (FileOutputStream out = new FileOutputStream(file())) {
            props.store(out, "VulkanMod settings");
        } catch (Exception e) {
            Initializer.LOGGER.warn("[Config] could not write {}", file(), e);
        }
    }
}
