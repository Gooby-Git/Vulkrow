package dev.elemore.vulkrow.deferred;

/**
 * the two No-RT shadow rows (vulkrow.json {@code noRtShadows}, {@code noRtShadowDistance}; Quality section, shown and
 * used only with the No-RT tier). The NAVIDSON default (one map, Navidson's shipped values); the distance row drives
 * the cascaded qualities only. Minecraft-free apart from the vulkrow.json migration types.
 */
public final class ShadowSettings {
    private ShadowSettings() {}

    /**
     * NAVIDSON is the default ("exact first": the shipped Navidson shadow, one map); the cascaded qualities are
     * Vulkrow extras, opt-in.
     */
    public enum Quality {
        OFF(0, 0, false, 0, false), NAVIDSON(NAV_SIZE, 4, false, 1, false), LOW(1024, 4, false, 4, false), MEDIUM(2048, 8, false, 4, true),
        HIGH(2048, 12, true, 4, true);

        /** map / cascade size in texels, PCF taps (each a 2x2 gather), PCSS blocker search + variable kernel, maps */
        public final int size, taps, cascades;
        public final boolean pcss;
        /** screen-space contact shadows in the apply (cascaded qualities with room for the extra taps) */
        public final boolean contact;

        Quality(int size, int taps, boolean pcss, int cascades, boolean contact) {
            this.size = size;
            this.taps = taps;
            this.pcss = pcss;
            this.cascades = cascades;
            this.contact = contact;
        }

        public boolean navidson() {
            return this == NAVIDSON;
        }

        public static Quality parse(String s) {
            if (s != null)
                for (Quality q : values()) if (q.name().equalsIgnoreCase(s.trim())) return q;
            return HIGH;
        }
    }

    /**
     * the ONE shadow shape both No-RT paths use, the legacy api-4 maps (ShadowPass /
     * ShadowFrame) and the graph cascades (nav.shadow.ShadowChain.Settings): a quality row capped by the preset
     * (nav.NortPreset is the ceiling of cascades, map size, PCF taps, PCSS and contact shadows; it SETS the contact reach).
     * NAVIDSON keeps its one 1024 map. One shared instance per (quality, preset): callers compare by identity, no allocation.
     */
    public static final class Shape {
        public final Quality quality;
        public final dev.elemore.vulkrow.nav.NortPreset preset;
        /** maps drawn, texels per side, PCF taps (1..16); PCSS / contact shadows allowed; contact reach in blocks */
        public final int cascades, size, taps;
        public final boolean pcss, contact;
        public final float contactMax;

        private Shape(Quality q, dev.elemore.vulkrow.nav.NortPreset p) {
            quality = q;
            preset = p;
            cascades = q == Quality.OFF ? 0 : q.navidson() ? 1 : Math.max(1, Math.min(Math.min(ShadowMath.CASCADES, p.maxCascades), q.cascades));
            size = q == Quality.OFF ? 0 : Math.max(512, Math.min(p.maxMapSize, q.size));
            taps = Math.max(1, Math.min(Math.min(16, p.maxTaps), Math.max(1, q.taps)));
            pcss = q.pcss && p.pcss;
            contact = q.contact && p.contact;
            contactMax = p.contactMax;
        }

        @Override
        public String toString() {
            return quality + "/" + preset + " " + cascades + " x " + size + "^2, " + taps + " taps" + (pcss ? ", PCSS" : "") + (contact ? ", contact" : "");
        }
    }

    private static final Shape[][] SHAPES = new Shape[Quality.values().length][dev.elemore.vulkrow.nav.NortPreset.values().length];

    static {
        for (Quality q : Quality.values())
            for (dev.elemore.vulkrow.nav.NortPreset p : dev.elemore.vulkrow.nav.NortPreset.values()) SHAPES[q.ordinal()][p.ordinal()] = new Shape(q, p);
    }

    /** the shape of a quality under a preset (shared instance) */
    public static Shape shape(Quality q, dev.elemore.vulkrow.nav.NortPreset p) {
        return SHAPES[q.ordinal()][p.ordinal()];
    }

    // ---- the shipped Navidson shadow (Navidson.txt at 340a1b20: SHADOW_QUALITY 1 + SHADOW_SMOOTHING 4 -> 1024^2,
    // shadowDistance 96, ENTITY_SHADOW -1, PIXELATED_SHADOWS with PIXEL_SCALE 2, SHADER_STYLE 4 -> sunPathRotation -40;
    // Iris' shadow camera with its default shadowIntervalSize 2; the classic radial distortion xy / (|xy| b + 1 - b) with
    // b = 1 - 25.6 / shadowDistance, the published shadow-map warp Navidson's shadow pass uses) ----
    public static final int NAV_SIZE = 1024;
    public static final double NAV_DISTANCE = 96.0, NAV_SUN_PATH_ROTATION = -40.0, NAV_INTERVAL = 2.0;
    /** PIXEL_SCALE 2: the lookup is snapped to cells of 2 texels of a 16-texel block face = 8 cells per block */
    public static final float NAV_PIXEL_CELLS = 8f;
    public static final float NAV_DISTORT = (float) (1.0 - 25.6 / NAV_DISTANCE);
    /** Iris' default shadow depth range around the shadow camera (PackShadowDirectives near / far) */
    public static final double NAV_NEAR = -100.05, NAV_FAR = 156.0;

    /** vulkrow.json marker: noRtShadows was migrated to the Navidson default once */
    public static final String DEFAULTS_KEY = "noRtShadowsDefaults";
    /** marker of the second default flip (NAVIDSON -> HIGH) */
    public static final String DEFAULTS_KEY2 = "noRtShadowsDefaults2";

    /**
     * an vulkrow.json written before NAVIDSON became the default saved noRtShadows = MEDIUM (the old default, not a
     * choice): it becomes NAVIDSON once; LOW / HIGH / OFF were choices and stay. The caller saves (the marker is written
     * by VulkrowOptions.toJsonText). @return true when the caller must save
     */
    public static boolean migrateDefault(com.google.gson.JsonObject root, net.vulkanmod.config.Config c, java.util.List<String> log) {
        if (root == null) return false;
        boolean save = false;
        if (!root.has(DEFAULTS_KEY)) {
            if (Quality.parse(c.noRtShadows) == Quality.MEDIUM) {
                c.noRtShadows = Quality.NAVIDSON.name();
                log.add("No-RT sun shadows set to the Navidson default once (" + DEFAULTS_KEY + " was missing; MEDIUM was the old default)");
            }
            save = true;
        }
        if (!root.has(DEFAULTS_KEY2)) { // NAVIDSON (and the MEDIUM it replaced) were defaults, never choices, before this marker
            Quality q = Quality.parse(c.noRtShadows);
            if (q == Quality.NAVIDSON || q == Quality.MEDIUM) {
                c.noRtShadows = Quality.HIGH.name();
                log.add("No-RT sun shadows set to the High default once (" + DEFAULTS_KEY2 + " was missing; " + q + " was a default)");
            }
            save = true;
        }
        return save;
    }

    public static final int DISTANCE_MIN = 64, DISTANCE_MAX = 256, DISTANCE_STEP = 32, DISTANCE_DEFAULT = 128;
    /** the fourth cascade with Distant Terrain on / off (blocks) */
    public static final int LOD_CASCADE_FAR = 512, LAST_CASCADE_FAR_NO_LOD = 256;

    public static int distance(int v) {
        int c = Math.max(DISTANCE_MIN, Math.min(DISTANCE_MAX, v));
        return DISTANCE_MIN + (c - DISTANCE_MIN + DISTANCE_STEP / 2) / DISTANCE_STEP * DISTANCE_STEP;
    }

    /** far end of cascade 3: Distant Terrain's cascade, else twice the near distance (at least the render distance) */
    public static double lastFar(int nearDistance, boolean lod, int renderDistanceBlocks) {
        if (lod) return Math.max(LOD_CASCADE_FAR, nearDistance * 2);
        return Math.max(nearDistance * 1.5, Math.min(Math.max(renderDistanceBlocks, nearDistance * 2), LAST_CASCADE_FAR_NO_LOD * 2));
    }

    /** bytes of the maps (four cascades, or Navidson's one) at a quality and texel size */
    public static long bytes(Quality q, int bytesPerTexel) {
        return (long) q.cascades * q.size * q.size * bytesPerTexel;
    }

    // ---- contact shadows (shadow_apply.frag contactShadow); -Dvulkrow.nav.shadow.contact=<strength> (0 = off) ----
    public static final float CONTACT_STRENGTH = 0.85f, CONTACT_LENGTH = 0.9f, CONTACT_THICKNESS = 0.6f, CONTACT_RANGE = 48f;

    public static float contactStrength(Quality q) {
        String o = System.getProperty("vulkrow.nav.shadow.contact");
        if (o != null)
            try {
                return Math.max(0f, Math.min(1f, Float.parseFloat(o.trim())));
            } catch (NumberFormatException e) {
                // fall through to the preset
            }
        return q.contact ? CONTACT_STRENGTH : 0f;
    }

    /** as above for a shape (the preset may turn contact shadows off) */
    public static float contactStrength(Shape s) {
        return s.contact || System.getProperty("vulkrow.nav.shadow.contact") != null ? contactStrength(s.quality) : 0f;
    }

    /** sky light share the sun / the moon removes in full shadow (ShadowMath.strength fades and cuts it) */
    public static final float SUN_SHARE = 0.55f, MOON_SHARE = 0.35f;
}
