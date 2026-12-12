package com.minecraftin.clone.world;

// Each face points to a neighbor, with north along -Z, east along +X, and up along +Y.
// The mesh stores each face's brightness so the shader can use it directly.
public enum Face {

    NORTH(0, 0, -1, 0.80f),

    SOUTH(0, 0, 1, 0.80f),

    WEST(-1, 0, 0, 0.72f),

    EAST(1, 0, 0, 0.72f),

    UP(0, 1, 0, 1.0f),

    DOWN(0, -1, 0, 0.55f);

    private final int dx;

    private final int dy;

    private final int dz;

    private final float light;

    // Use the offset to find the adjacent block and the light factor to shade faces by direction.
    Face(int dx, int dy, int dz, float light) {
        this.dx = dx;
        this.dy = dy;
        this.dz = dz;
        this.light = light;
    }

    public int dx() {
        return dx;
    }

    public int dy() {
        return dy;
    }

    public int dz() {
        return dz;
    }

    public float light() {
        return light;
    }
}
