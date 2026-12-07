package dev.elemore.vulkrow.rt;

import dev.elemore.vulkrow.tier.RenderTier;
import dev.elemore.vulkrow.tier.TierGate;
import dev.elemore.vulkrow.tier.TierMigration;

import java.util.Map;

/**
 * RT settings: the render tier and a development gate. RT is ACTIVE only when the tier is LOW..CRAZY
 * ({@link RenderTier#rt}), the device supports it, and (until RT ships) a dev gate is set ({@code -Dvulkrow.rt=true} or
 * {@code -Dvulkrow.dev=true}). Everything else leaves the RT core inert: no device features requested, no listeners, no
 * allocations (RtSeamTest proves it).
 * the selection is the ONE {@code renderTier} setting (config/vulkrow.json key {@code renderTier}, property
 * {@code vulkrow.rt.tier}). {@link RtLook} and {@link RtPreset} are derived views ({@link #look()}, {@link #preset()}); the
 * old dev flags {@code vulkrow.rt.look} / {@code vulkrow.rt.preset} still work and map through TierMigration.
 */
public record RtSettings(RenderTier tier, boolean devGate) {
    public static final RtSettings DEFAULT = new RtSettings(RenderTier.OFF, false);

    /** RAY_TRACED for LOW..CRAZY, else NAVIDSON (the pack look); kept for the arbiter's vocabulary. */
    public RtLook look() {
        return tier.rt() ? RtLook.RAY_TRACED : RtLook.NAVIDSON;
    }

    /** The tuning table of the tier (CRAZY = the designed path-traced preset); MEDIUM when the tier is not RT. */
    public RtPreset preset() {
        return switch (tier) {
            case LOW -> RtPreset.LOW;
            case HIGH -> RtPreset.HIGH;
            case CRAZY -> RtPreset.PATH_TRACED;
            default -> RtPreset.MEDIUM;
        };
    }

    /**
     * From string properties (system properties or config): vulkrow.rt.tier; else the legacy dev flags vulkrow.rt.look
     * (RAY_TRACED) + vulkrow.rt.preset; gate = vulkrow.rt or vulkrow.dev. Bad values -> defaults.
     */
    public static RtSettings from(Map<?, ?> p) {
        RenderTier t = RenderTier.parse(str(p.get("vulkrow.rt.tier")));
        if (t == null) {
            Object l = p.get("vulkrow.rt.look");
            if (l != null && l.toString().trim().equalsIgnoreCase("RAY_TRACED"))
                t = TierMigration.preset(str(p.get("vulkrow.rt.preset")), new java.util.ArrayList<>());
        }
        boolean gate = "true".equals(String.valueOf(p.get("vulkrow.rt"))) || "true".equals(String.valueOf(p.get(TierGate.DEV_PROPERTY)));
        return new RtSettings(t == null ? RenderTier.OFF : t, gate);
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    public boolean active(RtCapabilities caps) {
        return devGate && tier.rt() && caps != null && caps.supported();
    }
}
