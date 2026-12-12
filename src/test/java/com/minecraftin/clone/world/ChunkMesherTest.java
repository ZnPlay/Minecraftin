package com.minecraftin.clone.world;

import com.minecraftin.clone.config.GameConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.Arrays;
import static org.junit.jupiter.api.Assertions.*;

// These tests check how chunks store light and how a frozen copy of the blocks becomes a mesh.
final class ChunkMesherTest {
    @TempDir Path tempDir;

    // Try all pairs of light levels because sky light and block light share one byte.
    // Changing one value must leave the other intact, and writing the same value must report no change.
    @Test
    void packedLightPreservesBothChannelsAndReportsOnlyChanges() {
        Chunk chunk = new Chunk(0, 0);
        for (int sky = 0; sky <= 15; sky++) {
            for (int block = 0; block <= 15; block++) {
                chunk.setSkyLight(0, 0, 0, sky);
                chunk.setBlockLight(0, 0, 0, block);
                assertEquals(sky, chunk.skyLight(0, 0, 0));
                assertEquals(block, chunk.blockLight(0, 0, 0));
                assertFalse(chunk.setSkyLight(0, 0, 0, sky));
                assertFalse(chunk.setBlockLight(0, 0, 0, block));
                assertTrue(chunk.setSkyLight(0, 0, 0, 15 - sky));
                assertEquals(block, chunk.blockLight(0, 0, 0));
                assertTrue(chunk.setBlockLight(0, 0, 0, 15 - block));
                assertEquals(15 - sky, chunk.skyLight(0, 0, 0));
            }
        }
        assertThrows(IllegalArgumentException.class, () -> chunk.setSkyLight(0, 0, 0, 16));
        assertThrows(IllegalArgumentException.class, () -> chunk.setBlockLight(0, 0, 0, -1));
        assertFalse(chunk.setSkyLight(-1, 0, 0, 15));
        assertFalse(chunk.setBlockLight(0, GameConfig.CHUNK_HEIGHT, 0, 15));
    }

    // Compare the center chunk and its one-block border with the world, including all four corners.
    // Using a chunk just below zero on both axes catches mistakes when converting negative coordinates.
    @Test
    void snapshotMatchesAllNineChunksAcrossNegativeCoordinates() {
        try (World world = new World(tempDir.resolve("world.dat"), 123)) {
            int size = GameConfig.CHUNK_SIZE;
            Chunk center = world.getOrCreateChunk(-1, -1);
            world.ensureChunksAround(-1, -1, 2);
            // Vary both channels and block IDs even on the flat top and bottom layers.
            BlockType[] types = BlockType.values();
            int n = 0;
            for (int z = -1; z <= size; z++) {
                for (int x = -1; x <= size; x++) {
                    int wx = center.worldMinX() + x;
                    int wz = center.worldMinZ() + z;
                    Chunk source = world.getChunkIfLoaded(Math.floorDiv(wx, size), Math.floorDiv(wz, size));
                    int lx = Math.floorMod(wx, size);
                    int lz = Math.floorMod(wz, size);
                    for (int y : new int[] {0, GameConfig.CHUNK_HEIGHT - 1}) {
                        source.set(lx, y, lz, types[n % types.length]);
                        source.setSkyLight(lx, y, lz, n & 15);
                        source.setBlockLight(lx, y, lz, (n >> 4) & 15);
                        n++;
                    }
                }
            }
            ChunkSnapshot snapshot = ChunkSnapshot.capture(center, world);
            for (int z = -1; z <= size; z++) {
                for (int x = -1; x <= size; x++) {
                    int wx = center.worldMinX() + x;
                    int wz = center.worldMinZ() + z;
                    for (int y = 0; y < GameConfig.CHUNK_HEIGHT; y++) {
                        assertEquals(world.peekBlock(wx, y, wz), snapshot.get(x, y, z));
                        assertEquals(world.skyLightAt(wx, y, wz), snapshot.sky(x, y, z));
                        assertEquals(world.blockLightAt(wx, y, wz), snapshot.block(x, y, z));
                    }
                }
            }
        }
    }

    // Edit the world on both sides of a chunk corner after taking a snapshot.
    // Building from the same snapshot again must produce identical vertices and lighting.
    @Test
    void snapshotAndMeshRemainUnchangedAfterWorldMutation() {
        World world = new World(tempDir.resolve("world.dat"), 123);
        Chunk center = world.getOrCreateChunk(0, 0);
        world.setBlock(15, 120, 15, BlockType.STONE);
        world.setBlock(16, 120, 16, BlockType.TORCH);
        ChunkSnapshot snapshot = ChunkSnapshot.capture(center, world);
        ChunkMesher.MeshData first = ChunkMesher.build(snapshot);
        int light = snapshot.block(16, 120, 16);
        int sky = snapshot.sky(15, 121, 15);
        world.setBlock(15, 120, 15, BlockType.AIR);
        world.setBlock(16, 120, 16, BlockType.AIR);
        world.setBlock(15, 121, 15, BlockType.STONE);

        assertEquals(BlockType.STONE, snapshot.get(15, 120, 15));
        assertEquals(BlockType.TORCH, snapshot.get(16, 120, 16));
        assertEquals(light, snapshot.block(16, 120, 16));
        assertEquals(sky, snapshot.sky(15, 121, 15));
        ChunkMesher.MeshData second = ChunkMesher.build(snapshot);
        assertArrayEquals(first.opaqueVertices(), second.opaqueVertices());
        assertArrayEquals(first.translucentVertices(), second.translucentVertices());
    }

    // Stone hides one water face, but the water still lets all six stone faces be drawn.
    @Test
    void waterDoesNotDrawFacesAgainstOpaqueBlocks() {
        World world = new World(tempDir.resolve("world.dat"), 123);
        Chunk chunk = world.getOrCreateChunk(0, 0);
        Arrays.fill(chunk.rawBlocks(), (short) 0);
        chunk.setRaw(8, 100, 8, (short) BlockType.WATER.id());
        chunk.setRaw(9, 100, 8, (short) BlockType.STONE.id());
        ChunkMesher.MeshData mesh = ChunkMesher.build(ChunkSnapshot.capture(chunk, world));
        assertEquals(5 * 6 * ChunkMesher.STRIDE_FLOATS, mesh.translucentVertices().length);
        assertEquals(6 * 6 * ChunkMesher.STRIDE_FLOATS, mesh.opaqueVertices().length);
    }

    // Missing neighbors should look like sunlit air without loading new chunks.
    // Below the world, the snapshot should return bedrock instead.
    @Test
    void missingNeighborsHaveStableAirAndSkyWithoutGeneratingTerrain() {
        World world = new World(tempDir.resolve("world.dat"), 123);
        Chunk chunk = world.getOrCreateChunk(-1, -1);
        ChunkSnapshot snapshot = ChunkSnapshot.capture(chunk, world);
        assertEquals(1, world.chunkCount());
        assertEquals(BlockType.AIR, snapshot.get(-1, 120, -1));
        assertEquals(15, snapshot.sky(-1, 120, -1));
        assertEquals(0, snapshot.block(-1, 120, -1));
        assertEquals(15, snapshot.sky(16, 0, 3));
        assertEquals(0, snapshot.block(5, 0, 16));
        assertEquals(15, snapshot.sky(0, GameConfig.CHUNK_HEIGHT, 0));
        assertEquals(0, snapshot.block(0, -1, 0));
        assertEquals(BlockType.BEDROCK, snapshot.get(0, -1, 0));
    }
}
