package com.minecraftin.clone.world;

import com.minecraftin.clone.config.GameConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.fail;

// Most tests use a raised platform to control where water can flow.
// The ocean test looks for existing water in terrain generated from a fixed seed.
final class WaterFlowTest {

    @TempDir
    Path tempDir;

    private World world;

    // The platform is centered at (x, z) with its stone floor at floorY.
    private int x;
    private int z;
    private int floorY;

    // Release the save file lock even if a water check fails.
    @AfterEach
    void closeSession() {
        if (world != null) world.close();
    }

    // Start each case with the same terrain and an empty platform.
    @BeforeEach
    void setUp() {
        world = new World(tempDir.resolve("world.dat"), 20260219L);
        world.initialize();

        x = 8;
        z = 8;
        floorY = buildPlatform(x, z);
    }

    // Surround the platform with a one-block wall to keep ordinary spreading tests contained.
    private int buildPlatform(int centerX, int centerZ) {
        int areaTop = world.seaLevel();
        for (int dx = -9; dx <= 9; dx++) {
            for (int dz = -9; dz <= 9; dz++) {
                areaTop = Math.max(areaTop, world.topSolidY(centerX + dx, centerZ + dz));
            }
        }

        int platformY = Math.min(areaTop + 6, GameConfig.CHUNK_HEIGHT - 12);
        for (int dx = -7; dx <= 7; dx++) {
            for (int dz = -7; dz <= 7; dz++) {
                world.setBlock(centerX + dx, platformY, centerZ + dz, BlockType.STONE);

                boolean edge = Math.abs(dx) == 7 || Math.abs(dz) == 7;
                if (edge) {
                    world.setBlock(centerX + dx, platformY + 1, centerZ + dz, BlockType.STONE);
                }
            }
        }
        return platformY;
    }

    // Advance the world by a quarter of a second per step so water has time to spread or recede.
    private void tick(int ticks) {
        for (int i = 0; i < ticks; i++) {
            world.update(0.25f);
        }
    }

    // Leave the only open side of the source facing an unloaded chunk.
    // The flow must wait for that chunk to load and then cross the border on the next update.
    @Test
    void waterResumesWhenNeighborChunkLoads() {
        try (World borderWorld = new World(tempDir.resolve("border.dat"), 20260219L)) {
            borderWorld.initialize();
            int borderX = GameConfig.CHUNK_SIZE - 1;
            int waterY = GameConfig.CHUNK_HEIGHT - 2;
            borderWorld.setBlock(borderX, waterY - 1, 8, BlockType.STONE);
            borderWorld.setBlock(borderX - 1, waterY, 8, BlockType.STONE);
            borderWorld.setBlock(borderX, waterY, 7, BlockType.STONE);
            borderWorld.setBlock(borderX, waterY, 9, BlockType.STONE);
            borderWorld.setBlock(borderX, waterY, 8, BlockType.WATER);
            for (int i = 0; i < 8; i++) {
                borderWorld.update(0.25f);
            }
            assertNull(borderWorld.getChunkIfLoaded(1, 0));

            borderWorld.getOrCreateChunk(1, 0);
            borderWorld.update(0.25f);
            assertEquals(7, borderWorld.getBlock(borderX + 1, waterY, 8).waterStrength());
        }
    }

    // Save immediately after placing the source so the first chance to spread comes after loading.
    @Test
    void sourceSavedBeforeFirstTickStillSpreadsAfterReload() {
        world.setBlock(x, floorY + 1, z, BlockType.WATER);
        world.save();
        world.close();
        world = new World(tempDir.resolve("world.dat"), 20260219L);
        world.initialize();
        tick(3);
        assertEquals(7, world.getBlock(x + 1, floorY + 1, z).waterStrength());
    }

    // Replace the source with stone and save before the next water update.
    // The flow that lost its supply must still dry up after loading.
    @Test
    void recedingWaterContinuesAfterReload() {
        world.setBlock(x, floorY + 1, z, BlockType.WATER);
        tick(10);
        world.setBlock(x, floorY + 1, z, BlockType.STONE);
        world.save();
        world.close();
        world = new World(tempDir.resolve("world.dat"), 20260219L);
        world.initialize();
        tick(20);
        assertFalse(world.getBlock(x + 3, floorY + 1, z).isWaterBlock());
    }

    // Water flowing across a flat floor should lose one level of strength per block.
    @Test
    void placedSourceSpreadsOutward() {
        world.setBlock(x, floorY + 1, z, BlockType.WATER);
        tick(3);

        assertTrue(world.getBlock(x + 1, floorY + 1, z).isFlowingWater(), "水源旁應出現流動水");
        assertEquals(7, world.getBlock(x + 1, floorY + 1, z).waterStrength(), "緊鄰水源的流動水強度應為 7");

        tick(8);
        assertTrue(world.getBlock(x + 4, floorY + 1, z).isWaterBlock(), "水應持續向外擴散");
        assertEquals(4, world.getBlock(x + 4, floorY + 1, z).waterStrength(), "距離水源 4 格的強度應為 4");
    }

    // Wait for water to reach a distant cell before cutting off its supply.
    // Check that cells both near and far from the source dry up.
    @Test
    void blockingSourceMakesWaterRecede() {
        world.setBlock(x, floorY + 1, z, BlockType.WATER);
        tick(10);
        assertTrue(world.getBlock(x + 3, floorY + 1, z).isWaterBlock(), "前置條件：水已擴散開");

        world.setBlock(x, floorY + 1, z, BlockType.STONE);
        tick(20);

        assertFalse(world.getBlock(x + 1, floorY + 1, z).isWaterBlock(), "水源被擋住後，緊鄰的水應退去");
        assertFalse(world.getBlock(x + 3, floorY + 1, z).isWaterBlock(), "更遠處的水也應全部退去");
    }

    // Remove a floor block under flowing water and check that the water drops into the new hole.
    @Test
    void waterFlowsIntoBrokenBlockHole() {
        world.setBlock(x, floorY + 1, z, BlockType.WATER);
        tick(6);
        assertTrue(world.getBlock(x + 2, floorY + 1, z).isWaterBlock(), "前置條件：水流到了洞的上方");

        world.setBlock(x + 2, floorY, z, BlockType.AIR);
        tick(6);

        assertTrue(world.getBlock(x + 2, floorY, z).isWaterBlock(), "破壞方塊後水應自動流入空洞");
    }

    // A supported cell between two water sources should become a third source.
    @Test
    void twoSourcesCreateInfiniteWater() {
        world.setBlock(x - 1, floorY + 1, z, BlockType.WATER);
        world.setBlock(x + 1, floorY + 1, z, BlockType.WATER);
        tick(6);

        assertEquals(BlockType.WATER, world.getBlock(x, floorY + 1, z), "兩水源之間應生成新的水源");
    }

    // Place the source on a raised stone block so water can fall to the platform below.
    @Test
    void waterfallDriesUpWhenSourceBlocked() {
        int ledgeY = floorY + 4;
        world.setBlock(x, ledgeY, z, BlockType.STONE);
        world.setBlock(x, ledgeY + 1, z, BlockType.WATER);
        tick(10);

        assertTrue(world.getBlock(x + 1, floorY + 1, z).isWaterBlock()
                || world.getBlock(x + 1, ledgeY + 1, z).isWaterBlock(), "前置條件：水從高處流下");

        // Replace the source with stone and check that the waterfall and the pool beneath it dry up.
        world.setBlock(x, ledgeY + 1, z, BlockType.STONE);
        tick(30);

        for (int y = floorY + 1; y <= ledgeY + 1; y++) {
            for (int dx = -3; dx <= 3; dx++) {
                for (int dz = -3; dz <= 3; dz++) {
                    if (world.getBlock(x + dx, y, z + dz).isWaterBlock()) {
                        fail("水源被擋住後，瀑布與積水應全部退去，但 (" + (x + dx) + "," + y + "," + (z + dz)
                                + ") 仍是水");
                    }
                }
            }
        }
    }

    // Find a surface cell with water sources on both sides and below it.
    // After digging a hole, check that water returns and the cell becomes a source again.
    @Test
    void oceanHoleRefillsAndHealsToSource() {
        int sea = world.seaLevel();
        for (int sx = 0; sx < 256; sx += 4) {
            for (int sz = 0; sz < 256; sz += 4) {
                if (world.getBlock(sx, sea, sz) != BlockType.WATER
                        || world.getBlock(sx + 1, sea, sz) != BlockType.WATER
                        || world.getBlock(sx - 1, sea, sz) != BlockType.WATER
                        || world.getBlock(sx, sea - 1, sz) != BlockType.WATER) {
                    continue;
                }

                // Fill the surface cell with stone and dig it out to leave an empty space.
                world.setBlock(sx, sea, sz, BlockType.STONE);
                world.setBlock(sx, sea, sz, BlockType.AIR);
                tick(8);

                assertTrue(world.getBlock(sx, sea, sz).isWaterBlock(), "海面的空缺應被周圍的水回填");

                tick(8);
                assertEquals(BlockType.WATER, world.getBlock(sx, sea, sz), "回填的水應依無限水源規則癒合成水源");
                return;
            }
        }
        fail("在搜尋範圍內找不到合適的海面測試點");
    }
}
