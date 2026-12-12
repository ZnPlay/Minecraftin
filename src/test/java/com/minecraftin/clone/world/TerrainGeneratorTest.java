package com.minecraftin.clone.world;

import org.junit.jupiter.api.Test;
import java.util.Arrays;
import static org.junit.jupiter.api.Assertions.assertEquals;

// This test detects unexpected changes in terrain and trees for a fixed seed and sea level.
final class TerrainGeneratorTest {
    // Compare hashes of whole chunks on both sides of zero so changes to any block can affect the result.
    @Test
    void generatedTerrainMatchesOriginalIncludingTreesAndNegativeCoordinates() {
        // Each row gives the chunk's X and Z coordinates and the expected hash of its block array.
        // Update these hashes only when the terrain or tree changes are intentional.
        int[][] cases = {{0, 0, -233657283}, {-3, 2, -498815393}, {40, -30, -2003365409},
                {-16, -6, 469392088}, {-14, -6, 2130032968}};
        TerrainGenerator generator = new TerrainGenerator(20260219L, 62);
        for (int[] sample : cases) {
            Chunk chunk = new Chunk(sample[0], sample[1]);
            generator.generate(chunk);
            assertEquals(sample[2], Arrays.hashCode(chunk.rawBlocks()), chunk.pos().toString());
        }
    }
}
