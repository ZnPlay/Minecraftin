package com.minecraftin.clone.world;

// A ray hit records the block and the outward direction of the face the ray entered.
// A ray starting inside a box can return distance zero with a zero normal.
public record RaycastHit(
                int x,

                int y,

                int z,

                int normalX,

                int normalY,

                int normalZ,

                // World.raycast normalizes the ray direction so distance is measured in blocks.
                float distance,

                BlockType block) {
}
