package dev.elemore.vulkrow.ui;

import net.minecraft.client.gui.screens.Screen;

/**
 * The screen behind the tier button. "Shader Settings" (OFF/GLSL) is the pack list screen of
 * (ShaderPackScreen). NO_RT..CRAZY have no screen of their own: their options are on the Shaders tab itself, so the
 * button is greyed there.
 */
public final class TierScreens {
    private TierScreens() {}

    public static Screen shaderSettings(Screen parent) {
        return new dev.elemore.vulkrow.ui.packs.ShaderPackScreen(parent); // the real pack list / per-pack options
    }
}
