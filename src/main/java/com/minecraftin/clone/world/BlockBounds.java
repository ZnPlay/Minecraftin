package com.minecraftin.clone.world;

// Each box uses coordinates relative to the block's origin.
// Stairs and fences use several boxes, and fence posts reach 1.5 blocks high.
public record BlockBounds(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {

    // Translate to world coordinates and require overlap on all three axes.
    // Touching faces alone do not count as a collision.
    public boolean intersectsWorldBox(int blockX, int blockY, int blockZ,
            float minWorldX, float minWorldY, float minWorldZ,
            float maxWorldX, float maxWorldY, float maxWorldZ) {
        float worldMinX = blockX + minX;
        float worldMinY = blockY + minY;
        float worldMinZ = blockZ + minZ;
        float worldMaxX = blockX + maxX;
        float worldMaxY = blockY + maxY;
        float worldMaxZ = blockZ + maxZ;

        return maxWorldX > worldMinX && minWorldX < worldMaxX
                && maxWorldY > worldMinY && minWorldY < worldMaxY
                && maxWorldZ > worldMinZ && minWorldZ < worldMaxZ;
    }
}
