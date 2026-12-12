package com.minecraftin.clone.world;

import com.minecraftin.clone.config.GameConfig;
import java.util.Arrays;

// Capture immutable block and light data on the game thread so workers never read mutable World or
// Chunk state.
// The one-cell X/Z border supplies face, corner-light, and ambient-occlusion samples.
public final class ChunkSnapshot {
    private static final int WIDTH = GameConfig.CHUNK_SIZE + 2;
    private final short[] blocks = new short[WIDTH * WIDTH * GameConfig.CHUNK_HEIGHT];
    private final byte[] light = new byte[blocks.length];

    private ChunkSnapshot() {
    }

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

    // Copy the center, four one-cell strips and four corner columns in contiguous X spans.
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
                    // Zero-initialized AIR and block light, with full sky in the low bits.
                    Arrays.fill(light, offset, offset + length, (byte) LightEngine.MAX_LIGHT);
                } else {
                    source.copyRow(x - dx * size, y, z - dz * size, length, blocks, light, offset);
                }
            }
        }
    }

    // Sampler X/Z coordinates are local to the center chunk and must stay in [-1, CHUNK_SIZE].
    // Only Y is handled outside the world height; X/Z bounds are not checked here.
    public BlockType get(int x, int y, int z) {
        if (y < 0) {
            return BlockType.BEDROCK;
        }
        if (y >= GameConfig.CHUNK_HEIGHT) {
            return BlockType.AIR;
        }
        return BlockType.byId(blocks[index(x, y, z)]);
    }

    public int sky(int x, int y, int z) {
        if (y >= GameConfig.CHUNK_HEIGHT) {
            return LightEngine.MAX_LIGHT;
        }
        return y < 0 ? 0 : Chunk.unpackSky(light[index(x, y, z)]);
    }

    public int block(int x, int y, int z) {
        return y < 0 || y >= GameConfig.CHUNK_HEIGHT ? 0 : Chunk.unpackBlock(light[index(x, y, z)]);
    }

    public boolean occludes(int x, int y, int z) {
        BlockType block = get(x, y, z);
        return block.isFullCube() && block.isOpaque();
    }

    private static int index(int x, int y, int z) {
        return (y * WIDTH + z + 1) * WIDTH + x + 1;
    }
}
