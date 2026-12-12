package com.minecraftin.clone.world;

import com.minecraftin.clone.config.GameConfig;
import java.util.Arrays;

// Mesh workers read this fixed copy of a chunk's blocks and light while the game continues.
// A one-cell border supplies the neighboring blocks needed for visible faces and corner shading.
// All queries use local X and Z coordinates from -1 through CHUNK_SIZE, including both edges.
public final class ChunkSnapshot {
    private static final int WIDTH = GameConfig.CHUNK_SIZE + 2;
    private final short[] blocks = new short[WIDTH * WIDTH * GameConfig.CHUNK_HEIGHT];
    private final byte[] light = new byte[blocks.length];

    private ChunkSnapshot() {
    }

    // Use center only for its coordinates and copy all data from loaded chunks in World.
    // The center chunk must also be loaded for its blocks to appear in the snapshot.
    // Missing chunks supply air with full sky light and zero block light.
    public static ChunkSnapshot capture(Chunk center, World world) {
        ChunkSnapshot snapshot = new ChunkSnapshot();
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                Chunk source = world.getChunkIfLoaded(center.chunkX() + dx, center.chunkZ() + dz);
                snapshot.copyRegion(source, dx, dz);
            }
        }
        return snapshot;
    }

    // Copy one region at a time along X, covering the center, four edge strips, and four corner columns.
    private void copyRegion(Chunk source, int dx, int dz) {
        int size = GameConfig.CHUNK_SIZE;
        int x = dx < 0 ? -1 : dx * size;
        int firstZ = dz < 0 ? -1 : dz * size;
        int length = dx == 0 ? size : 1;
        int endZ = firstZ + (dz == 0 ? size : 1);
        for (int y = 0; y < GameConfig.CHUNK_HEIGHT; y++) {
            for (int z = firstZ; z < endZ; z++) {
                int offset = index(x, y, z);
                if (source == null) {
                    // Keep missing cells as air with no block light and give them full sky light.
                    Arrays.fill(light, offset, offset + length, (byte) LightEngine.MAX_LIGHT);
                } else {
                    source.copyRow(x - dx * size, y, z - dz * size, length, blocks, light, offset);
                }
            }
        }
    }

    // Treat cells below the world as bedrock and those above it as air.
    public BlockType get(int x, int y, int z) {
        if (y < 0) {
            return BlockType.BEDROCK;
        }
        if (y >= GameConfig.CHUNK_HEIGHT) {
            return BlockType.AIR;
        }
        return BlockType.byId(blocks[index(x, y, z)]);
    }

    // Sky light is strongest above the world and absent below it.
    public int sky(int x, int y, int z) {
        if (y >= GameConfig.CHUNK_HEIGHT) {
            return LightEngine.MAX_LIGHT;
        }
        return y < 0 ? 0 : Chunk.unpackSky(light[index(x, y, z)]);
    }

    // Return the block light reaching this cell, or zero outside the chunk's height.
    public int block(int x, int y, int z) {
        return y < 0 || y >= GameConfig.CHUNK_HEIGHT ? 0 : Chunk.unpackBlock(light[index(x, y, z)]);
    }

    // Only a full, opaque cube blocks the light sample at a corner.
    public boolean occludes(int x, int y, int z) {
        BlockType block = get(x, y, z);
        return block.isFullCube() && block.isOpaque();
    }

    // Shift X and Z by one so the border at -1 fits in the array.
    private static int index(int x, int y, int z) {
        return (y * WIDTH + z + 1) * WIDTH + x + 1;
    }
}
