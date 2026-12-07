package dev.elemore.vulkrow.anim.pose;

/** how a lever or button is attached; {@link #up(Facing)} is the unit vector pointing away from the surface it sits on. */
public enum Mount {
    FLOOR, WALL, CEILING;

    public double[] up(Facing facing) {
        return switch (this) {
            case FLOOR -> new double[]{0, 1, 0};
            case CEILING -> new double[]{0, -1, 0};
            case WALL -> new double[]{facing.dx, 0, facing.dz};
        };
    }
}
