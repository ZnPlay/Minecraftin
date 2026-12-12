package com.minecraftin.clone.world;

// Chunks with the same X and Z coordinates share a map key.
public record ChunkPos(int x, int z) {
}
