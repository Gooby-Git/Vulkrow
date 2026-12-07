package dev.elemore.vulkrow.nav.light;

import dev.elemore.vulkrow.rt.RtMaterialRules;

import java.util.HashMap;
import java.util.Map;

/**
 * the No-RT coloured light's emitter colours, Minecraft-free. Values are DISPLAY-space hues (the light apply mixes them
 * with vanilla's lightmap, which is display-referred), Vulkrow's own numbers measured from the nv3light shot set (Iris +
 * Navidson reference on grey stone), not taken from any pack. Each hue is the colour BEFORE the
 * apply's saturation step (sat 1.2 extrapolates away from vanilla's warm block colour, light_apply.frag relitBlock), so a
 * table value sits between vanilla's tint (about 1, 0.85, 0.55) and the colour seen on screen.
 * <p>
 * Strength (0..1] scales the packed rgb8: the flood mixes hues by level^2 x rgb, so a weak emitter (a redstone torch) tints
 * less where its light meets a stronger one, while its own pool keeps its full hue (the apply normalises by the max channel).
 * Emitters not listed here: RtMaterialRules' linear colour converted to display (gamma 1/2.2), else the caller's fallback.
 */
public final class LightColours {
    private LightColours() {}

    record Look(float r, float g, float b, float strength, float boost) {
        Look(float r, float g, float b, float strength) {
            this(r, g, b, strength, 0f);
        }
    }

    /** the table (kill switch -Dvulkrow.nav.lit=off) */
    static final Map<String, Look> LOOK_NV3T = new HashMap<>();
    /** table: each light's DISPLAYED colour on grey stone at vanilla level 8 (LitModel's hue h before linearising,
     *  max channel 1), measured from Iris + Navidson shots (nv3falloff corridors, nv3light), and its boost in levels */
    static final Map<String, Look> LOOK_LIT = new HashMap<>();
    static final Map<String, Look> LOOK = LitModel.ON ? LOOK_LIT : LOOK_NV3T;

    static void l(float r, float g, float b, float strength, String... ids) {
        for (String id : ids) LOOK_NV3T.put("minecraft:" + id, new Look(r, g, b, strength));
    }

    static void lit(float r, float g, float b, float strength, float boost, String... ids) {
        for (String id : ids) LOOK_LIT.put("minecraft:" + id, new Look(r, g, b, strength, boost));
    }

    static {
        // flame family: torch corridor (nv3falloff F1) level 8 linear (1, 0.315, 0.087); the level-dependent saturation
        // (LitModel.sat) makes it near white at level 2 and deep orange at 10, as measured
        lit(1.00f, 0.59f, 0.33f, 0.85f, 0f, "torch", "wall_torch", "lantern", "campfire", "fire", "jack_o_lantern");
        // soul family (nv3falloff F2): linear (0.15, 0.90, 1) at level 4 = effective 6 -> (0.09, 0.87, 1) at 8; about two
        // levels brighter than a torch at the same vanilla level (soul level 4 ~ torch level 6 on every channel's max)
        lit(0.33f, 0.94f, 1.00f, 1f, 2f, "soul_torch", "soul_wall_torch", "soul_lantern", "soul_campfire", "soul_fire");
        // sea lantern family (nv3falloff F3): linear (0.70, 0.84, 1) at level 9; about one level dimmer than a torch
        lit(0.85f, 0.92f, 1.00f, 0.85f, -1f, "sea_lantern", "beacon", "conduit");
        // glowstone / lamps: nv3light wall round a glowstone (1, 0.73, 0.51) incl. ambient; no corridor yet (boost 0); strength 0.3:
        // in the reference the soul lanterns win the L2 floor under the glowstone (the first GPU run had it greyed by glowstone)
        lit(1.00f, 0.70f, 0.45f, 0.3f, 0f, "glowstone", "redstone_lamp");
        // redstone: nv3light floor (1, 0.43, 0.41) incl. ambient; weak, so it does not stain the torch-lit floor beside it
        lit(1.00f, 0.40f, 0.36f, 0.4f, 0f, "redstone_torch", "redstone_wall_torch", "redstone_ore", "deepslate_redstone_ore");
    }

    static {
        // flame family: shot target on stone (1, 0.55, 0.26); run1 (GPU) had b 0.47 on the torch floor: bluer than the target
        l(1.00f, 0.60f, 0.20f, 0.85f, "torch", "wall_torch", "lantern", "campfire", "fire", "jack_o_lantern");
        // soul family: target next to a soul lantern (0.56, 0.97, 1.00); the strongest pull (nv3falloff F2: the reference's
        // soul light is 1.4-1.6x Vulkrow's at 6+ blocks, and its teal wins the L2 floor)
        l(0.67f, 1.00f, 0.97f, 1f, "soul_torch", "soul_wall_torch", "soul_lantern", "soul_campfire", "soul_fire");
        // glowstone / lamps: target on the wall round a glowstone (1, 0.73, 0.51); 0.6: the reference lets a nearby soul
        // lantern win on the floor under it (nv3light L2)
        l(1.00f, 0.75f, 0.52f, 0.5f, "glowstone", "redstone_lamp");
        // sea lantern family: target (0.87, 0.95, 1.00), close to white against the warm vanilla tint; full strength again once the
        // flood weights by level squared (run1's greyed torch floor was the linear mix, not the strength)
        l(0.95f, 1.00f, 0.99f, 0.85f, "sea_lantern", "beacon", "conduit");
        // redstone: target (1, 0.43, 0.41); weak, so it does not stain the torch-lit floor beside it
        l(1.00f, 0.50f, 0.43f, 0.4f, "redstone_torch", "redstone_wall_torch", "redstone_ore", "deepslate_redstone_ore");
    }

    /** the boost code (LitModel) of a block id: the table's boost, else none */
    public static int boost(String id) {
        Look k = LOOK.get(id);
        return k == null ? LightModel.BOOST_NONE : LitModel.boostCode(k.boost());
    }

    /** whether the look table names the block */
    public static boolean listed(String id) {
        return LOOK.containsKey(id);
    }

    /**
     * rgb8 hue (max channel 255 x strength) of a block id that emits, or null when neither this table nor RtMaterialRules names
     * it (the caller then uses the map colour, already display space, or {@link #fallback()}).
     */
    public static int[] rgb8(String id) {
        Look k = LOOK.get(id);
        if (k != null) return scaled(k.r(), k.g(), k.b(), k.strength());
        if (RtMaterialRules.listed(id)) {
            RtMaterialRules.Emission e = RtMaterialRules.emission(id, 0);
            return fromLinear(e.r(), e.g(), e.b());
        }
        return null;
    }

    /** an unlisted emitter without a map colour: RtMaterialRules' default warm colour in display space */
    public static int[] fallback() {
        RtMaterialRules.Emission e = RtMaterialRules.DEFAULT_LIGHT_COLOUR;
        return fromLinear(e.r(), e.g(), e.b());
    }

    /** a linear colour (RtMaterialRules) as a display-space hue */
    public static int[] fromLinear(float r, float g, float b) {
        return scaled((float) Math.pow(Math.max(r, 0f), 1 / 2.2), (float) Math.pow(Math.max(g, 0f), 1 / 2.2), (float) Math.pow(Math.max(b, 0f), 1 / 2.2), 1f);
    }

    /** a display colour (any scale) as rgb8 with max channel 255 x strength */
    public static int[] scaled(float r, float g, float b, float strength) {
        int[] h = LightModel.hue(r, g, b);
        float s = Math.max(0.05f, Math.min(1f, strength));
        return new int[]{Math.round(h[0] * s), Math.round(h[1] * s), Math.round(h[2] * s)};
    }
}
