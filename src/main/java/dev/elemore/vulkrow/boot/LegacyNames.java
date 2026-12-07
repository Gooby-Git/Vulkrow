package dev.elemore.vulkrow.boot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * RENAME (the mod "Iroh" is now "Vulkrow"): the one place that still knows the old names, for ONE release. (rename:keep)
 * <ul>
 *   <li>{@link #migrateConfig}: config files of the old name are copied to the new name once (old file kept in place, so a
 *   rollback to an old jar still finds its settings). New file present: it wins, the old one is ignored. Neither: defaults.</li>
 *   <li>{@link #aliasProperties}: every {@code -Diroh.X} system property is copied to {@code vulkrow.X} unless that is set (rename:keep)
 *   (the new key wins). Done once at pre-launch, before any Vulkrow class reads a property, so the ~480 distinct property keys need
 *   no fallback of their own.</li>
 *   <li>{@link #getenv}: {@code VULKROW_X}, else the old {@code IROH_X}.</li> (rename:keep)
 * </ul>
 * The old spellings below carry the {@code rename:keep} marker. Remove this class
 * (and its calls in VulkrowPreLaunch / MixinPlugin) one release after the rename.
 */
public final class LegacyNames {
    private LegacyNames() {}

    static final String OLD_PROP = "iroh.";      // rename:keep
    static final String NEW_PROP = "vulkrow.";
    static final String OLD_ENV = "IROH_";       // rename:keep
    static final String NEW_ENV = "VULKROW_";

    /** old file name -> new file name, all directly under the game's config dir. */
    static final String[][] CONFIG_FILES = {
            {"iroh.json", "vulkrow.json"},                                        // rename:keep
            {"iroh-lod-server.json", "vulkrow-lod-server.json"},                  // rename:keep
            {"iroh-selftest.properties", "vulkrow-selftest.properties"},          // rename:keep
    };
    /** user-placed natives not bundled for licence reasons (NativeLib vendor folder): copied file by file, existing kept. */
    static final String[] VENDOR_DIR = {"iroh/vendor", "vulkrow/vendor"};                // rename:keep
    // config/iroh/cache (DiskCache) is NOT copied: it is a derived cache whose keys include shader text that the rename changed; // rename:keep
    // it is rebuilt on demand (deliberate invalidation) and the old folder may be deleted by hand.

    private static volatile boolean propsDone;

    /**
     * Copies each old-name config file to its new name when only the old one exists. Never throws (pre-launch must not break
     * the boot); every action and failure is a returned log line.
     */
    public static List<String> migrateConfig(Path configDir) {
        List<String> log = new ArrayList<>();
        if (configDir == null) return log;
        for (String[] p : CONFIG_FILES) {
            Path oldF = configDir.resolve(p[0]), newF = configDir.resolve(p[1]);
            try {
                if (Files.exists(newF) || !Files.isRegularFile(oldF)) continue;
                Path tmp = configDir.resolve(p[1] + ".migrating");
                Files.copy(oldF, tmp, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                Files.move(tmp, newF, StandardCopyOption.ATOMIC_MOVE);
                log.add("migrated config/" + p[0] + " -> config/" + p[1] + " (old file kept)");
            } catch (IOException | RuntimeException e) {
                log.add("could not migrate config/" + p[0] + ": " + e);
            }
        }
        Path oldV = configDir.resolve(VENDOR_DIR[0]), newV = configDir.resolve(VENDOR_DIR[1]);
        if (Files.isDirectory(oldV)) {
            try (var files = Files.list(oldV)) {
                for (Path f : files.sorted().toList()) {
                    Path to = newV.resolve(f.getFileName().toString());
                    if (!Files.isRegularFile(f) || Files.exists(to)) continue;
                    Files.createDirectories(newV);
                    Path tmp = newV.resolve(f.getFileName() + ".migrating");
                    Files.copy(f, tmp, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                    Files.move(tmp, to, StandardCopyOption.ATOMIC_MOVE);
                    log.add("migrated config/" + VENDOR_DIR[0] + "/" + f.getFileName() + " -> config/" + VENDOR_DIR[1] + "/ (old file kept)");
                }
            } catch (IOException | RuntimeException e) {
                log.add("could not migrate config/" + VENDOR_DIR[0] + ": " + e);
            }
        }
        return log;
    }

    /** {@code iroh.X} -> {@code vulkrow.X} unless set. @return the old keys that were copied (sorted) */ // rename:keep
    public static List<String> aliasProperties(Properties props) {
        List<String> copied = new ArrayList<>();
        for (String k : props.stringPropertyNames().stream().sorted().toList()) {
            if (!k.startsWith(OLD_PROP)) continue;
            String nk = NEW_PROP + k.substring(OLD_PROP.length());
            if (props.getProperty(nk) == null) {
                props.setProperty(nk, props.getProperty(k));
                copied.add(k);
            }
        }
        return copied;
    }

    /** Pre-launch: config files, then the property alias (idempotent; also run again after the self-test's jvm.* entries). */
    public static void preLaunch(Path configDir) {
        try {
            for (String l : migrateConfig(configDir)) System.out.println("[Vulkrow] " + l);
            aliasSystemProperties();
        } catch (Throwable t) {
            // pre-launch must never break the boot
        }
    }

    public static void aliasSystemProperties() {
        List<String> copied = aliasProperties(System.getProperties());
        if (!copied.isEmpty() && !propsDone)
            System.out.println("[Vulkrow] deprecated -D" + OLD_PROP + "* properties read as -D" + NEW_PROP + "* (rename them; the old "
                    + "names stop working next release): " + String.join(", ", copied));
        propsDone = true;
    }

    /** {@code VULKROW_X}, else the old {@code IROH_X}; {@code name} is the new name. */ // rename:keep
    public static String getenv(String name) {
        String v = System.getenv(name);
        if (v == null && name.startsWith(NEW_ENV)) v = System.getenv(OLD_ENV + name.substring(NEW_ENV.length()));
        return v;
    }
}
