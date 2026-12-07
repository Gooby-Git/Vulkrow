package dev.elemore.vulkrow.api;

import dev.elemore.vulkrow.apiimpl.SkyHooks;
import net.minecraft.client.multiplayer.ClientLevel;

import java.util.function.Predicate;

/**
 * Sky hooks (api 3): other mods' native replacement for HEAD-cancel mixins into {@code LevelRenderer.renderClouds}
 * and {@code renderSnowAndRain}, which only worked by mixin priority ordering (Vulkrow's own cloud mixin runs at 1500 so
 * that third-party mods at 1000 still go first; that rule stays for them).
 * <p>
 * Where they run: inside Vulkrow's cloud / weather points of the frame (render thread). Order: suppressors first (any true:
 * nothing is drawn), then overrides in ascending priority, first {@code true} claims the stage, else Vulkrow draws its own
 * clouds / vanilla weather. Cost with nothing registered: one array-length test per point. The PACK and RT paths
 * (Phases 3, 5, 7) must honour the same registrations.
 */
public final class VulkrowSky {
    private VulkrowSky() {
    }

    /** No clouds while {@code suppressed} tests true for the current level (asked once per frame; Outside of Time). */
    public static VulkrowFrame.Registration setCloudsSuppressed(Predicate<ClientLevel> suppressed) {
        return SkyHooks.addCloudSuppressor(suppressed);
    }

    /** Draw clouds instead of Vulkrow (Tempest's deck, Phase 7). Hook shape only in Phase 1: the default is Vulkrow's clouds. */
    public static VulkrowFrame.Registration overrideClouds(int priority, CloudOverride override) {
        return SkyHooks.addCloudOverride(priority, override);
    }

    /** Draw rain / snow instead of vanilla (Tempest). Hook shape in Phase 1. */
    public static VulkrowFrame.Registration overrideWeather(int priority, WeatherOverride override) {
        return SkyHooks.addWeatherOverride(priority, override);
    }
}
