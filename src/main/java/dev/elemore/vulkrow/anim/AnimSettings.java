package dev.elemore.vulkrow.anim;

import net.vulkanmod.config.Config;

/** immutable snapshot of the Animations tab, read by the decider (so a test can build any combination). */
public record AnimSettings(boolean enabled, int distance, int permanentDistance, int speedPct, boolean redstone,
                           boolean doors, boolean trapdoors, boolean fenceGates, boolean levers, boolean buttons, boolean repeaters,
                           boolean cauldron, boolean composter, boolean dripleaf, boolean redstoneDust, boolean bookshelf,
                           boolean campfire, boolean chest, boolean shulker, boolean lectern,
                           boolean bell, boolean endFrame, boolean lantern, boolean chain, int swingIntensityPct,
                           boolean swingWeather, AnimEasing easing) {

    /** The shipped defaults (lantern and chain swinging on). */
    public static AnimSettings defaults() { return of(new Config()); }

    public static AnimSettings of(Config c) {
        AnimEasing e;
        try { e = AnimEasing.valueOf(c.animEasing); } catch (RuntimeException x) { e = AnimEasing.DEFAULT; }
        return new AnimSettings(c.animEnabled, c.animDistance, c.animPermanentDistance, c.animSpeed, c.animRedstone,
                c.animDoors, c.animTrapdoors, c.animFenceGates, c.animLevers, c.animButtons, c.animRepeaters,
                c.animCauldron, c.animComposter, c.animDripleaf, c.animRedstoneDust, c.animBookshelf,
                c.animCampfire, c.animChest, c.animShulker, c.animLectern,
                c.animBell, c.animEndFrame, c.animLantern, c.animChain, c.animSwingIntensity, c.animSwingWeather, e);
    }
}
