package com.minecraftin.clone.world;

import com.minecraftin.clone.config.GameConfig;
import com.minecraftin.clone.util.LongQueue;
import java.util.Collection;

// The engine tracks sky light and light from blocks separately, each on a scale of 0 to 15.
// When a source disappears, clear the light it supplied before letting other sources fill the gap.
public final class LightEngine {

    public static final int MAX_LIGHT = 15;

    private static final int CHANNEL_SKY = 0;
    private static final int CHANNEL_BLOCK = 1;

    // The same index in all three arrays gives the offset to one of the six neighboring cells.
    private static final int[] DIRECTION_X = { 0, 0, -1, 1, 0, 0 };
    private static final int[] DIRECTION_Y = { 1, -1, 0, 0, 0, 0 };
    private static final int[] DIRECTION_Z = { 0, 0, 0, 0, -1, 1 };
    private static final int DIRECTION_COUNT = DIRECTION_X.length;
    private static final int DIRECTION_DOWN = 1;

    private final World world;

    // Reuse propagation queues between updates.
    private final LongQueue spreadQueue = new LongQueue(4096);
    private final LongQueue removalQueue = new LongQueue(1024);
    private final LongQueue blockSeedQueue = new LongQueue(1024);
    private final LongQueue retainedSources = new LongQueue(64);

    public LightEngine(World world) {
        this.world = world;
    }

    // Calculate direct light in the new chunk, then exchange light with its loaded neighbors.
    public void onChunkLoaded(Chunk chunk) {
        WorldBounds.requireChunk(chunk.chunkX(), chunk.chunkZ());
        initializeDirectLight(chunk);
        spreadChunkLight(chunk, false);
    }

    // Initialize every chunk first so no later setup overwrites light from a neighbor.
    // Process the queues one chunk at a time to limit memory use.
    void onWorldLoaded(Collection<Chunk> chunks) {
        for (Chunk chunk : chunks) initializeDirectLight(chunk);
        for (Chunk chunk : chunks) spreadChunkLight(chunk, true);
    }

    // Scan each column from the top down to record sky light and each block's own light.
    private static void initializeDirectLight(Chunk chunk) {
        // Opaque full cubes stop sky light, while water and leaves dim it.
        for (int z = 0; z < GameConfig.CHUNK_SIZE; z++) {
            for (int x = 0; x < GameConfig.CHUNK_SIZE; x++) {
                int level = MAX_LIGHT;
                for (int y = GameConfig.CHUNK_HEIGHT - 1; y >= 0; y--) {
                    BlockType block = chunk.get(x, y, z);
                    if (level > 0) {
                        level = Math.max(0, propagatedLevel(CHANNEL_SKY, level, block.lightOpacity(), true));
                    }
                    chunk.setSkyLight(x, y, z, level);
                    chunk.setBlockLight(x, y, z, block.lightEmission());
                }
            }
        }
    }

    // Queue cells that could brighten their neighbors, then spread sky light and block light separately.
    private void spreadChunkLight(Chunk chunk, boolean reloadingWorld) {
        int minX = chunk.worldMinX();
        int minZ = chunk.worldMinZ();
        // The column scan already accounts for direct sky light moving down.
        // A sideways step loses at least one level, so only a larger difference can brighten a neighbor.
        // If a cell brightens later, spread() queues it again.
        int last = GameConfig.CHUNK_SIZE - 1;
        for (int y = 0; y < GameConfig.CHUNK_HEIGHT; y++) {
            for (int z = 0; z <= last; z++) {
                for (int x = 0; x <= last; x++) {
                    int target = chunk.skyLight(x, y, z) - 1;
                    if (target > 0 && ((x > 0 && chunk.skyLight(x - 1, y, z) < target)
                            || (x < last && chunk.skyLight(x + 1, y, z) < target)
                            || (z > 0 && chunk.skyLight(x, y, z - 1) < target)
                            || (z < last && chunk.skyLight(x, y, z + 1) < target))) {
                        spreadQueue.add(pack(minX + x, y, minZ + z));
                    }

                    // Light from another chunk may already have reached this cell during loading.
                    // Only blocks that produce their own light need to start spreading it here.
                    if (chunk.blockLight(x, y, z) > 1 && chunk.get(x, y, z).lightEmission() > 1) {
                        blockSeedQueue.add(pack(minX + x, y, minZ + z));
                    }
                }
            }
        }

        // During a reload, check each shared border once and process each source in its own chunk.
        // A single new chunk needs light from all four neighbors.
        if (!reloadingWorld) {
            seedBorder(chunk, -1, 0, true);
            seedBorder(chunk, 0, -1, true);
        }
        seedBorder(chunk, 1, 0, !reloadingWorld);
        seedBorder(chunk, 0, 1, !reloadingWorld);
        spread(CHANNEL_SKY);
        while (!blockSeedQueue.isEmpty()) {
            spreadQueue.add(blockSeedQueue.poll());
        }
        spread(CHANNEL_BLOCK);
    }

    // World replaces the block first so the engine can recalculate light using the new material.
    // Rebuild block light if the cell emits or absorbs a different amount of light.
    public void onBlockChanged(int x, int y, int z, BlockType oldBlock, BlockType newBlock) {
        if (!WorldBounds.containsCell(x, y, z)) {
            throw new IllegalArgumentException("Light update outside supported world bounds");
        }
        boolean opacityChanged = oldBlock.lightOpacity() != newBlock.lightOpacity();
        if (opacityChanged || oldBlock.lightEmission() != newBlock.lightEmission()) {
            removeLight(CHANNEL_BLOCK, x, y, z);
            int emission = newBlock.lightEmission();
            if (emission > 0) {
                setLight(CHANNEL_BLOCK, x, y, z, emission);
                spreadQueue.add(pack(x, y, z));
            }
            enqueueNeighbors(x, y, z);
            spread(CHANNEL_BLOCK);
        }

        // A change in water strength or door direction leaves sky light unchanged.
        if (opacityChanged) {
            removeLight(CHANNEL_SKY, x, y, z);
            if (y == GameConfig.CHUNK_HEIGHT - 1) {
                setLight(CHANNEL_SKY, x, y, z, Math.max(0, MAX_LIGHT - newBlock.lightOpacity()));
                spreadQueue.add(pack(x, y, z));
            }
            enqueueNeighbors(x, y, z);
            spread(CHANNEL_SKY);
        }
    }

    // Return zero sky light below Y = 0 and full sky light above the top layer.
    // Within the build height, use full sky light for a missing chunk without loading it.
    public int skyLightAt(int x, int y, int z) {
        if (y >= GameConfig.CHUNK_HEIGHT) {
            return MAX_LIGHT;
        }
        if (y < 0) {
            return 0;
        }
        int chunkX = World.chunkCoord(x);
        int chunkZ = World.chunkCoord(z);
        Chunk chunk = world.getChunkIfLoaded(chunkX, chunkZ);
        if (chunk == null) {
            return MAX_LIGHT;
        }
        return chunk.skyLight(World.localCoord(x, chunkX), y, World.localCoord(z, chunkZ));
    }

    // Treat missing chunks as having no block light.
    public int blockLightAt(int x, int y, int z) {
        if (y < 0 || y >= GameConfig.CHUNK_HEIGHT) {
            return 0;
        }
        int chunkX = World.chunkCoord(x);
        int chunkZ = World.chunkCoord(z);
        Chunk chunk = world.getChunkIfLoaded(chunkX, chunkZ);
        if (chunk == null) {
            return 0;
        }
        return chunk.blockLight(World.localCoord(x, chunkX), y, World.localCoord(z, chunkZ));
    }

    // Queue a cell on the brighter side of a border when the gap exceeds one light level.
    private void seedBorder(Chunk chunk, int dx, int dz, boolean includeNeighborBlockLight) {
        Chunk neighbor = world.getChunkIfLoaded(chunk.chunkX() + dx, chunk.chunkZ() + dz);
        if (neighbor == null) return;

        int last = GameConfig.CHUNK_SIZE - 1;
        for (int y = 0; y < GameConfig.CHUNK_HEIGHT; y++) {
            for (int i = 0; i <= last; i++) {
                int x = dx == 0 ? i : dx < 0 ? 0 : last;
                int z = dz == 0 ? i : dz < 0 ? 0 : last;
                int nx = dx == 0 ? i : last - x;
                int nz = dz == 0 ? i : last - z;
                int difference = chunk.skyLight(x, y, z) - neighbor.skyLight(nx, y, nz);
                if (difference > 1) {
                    spreadQueue.add(pack(chunk.worldMinX() + x, y, chunk.worldMinZ() + z));
                } else if (difference < -1) {
                    spreadQueue.add(pack(neighbor.worldMinX() + nx, y, neighbor.worldMinZ() + nz));
                }
                // Emitters in the new chunk are already queued, including those on the border.
                if (includeNeighborBlockLight && neighbor.blockLight(nx, y, nz) > chunk.blockLight(x, y, z) + 1) {
                    blockSeedQueue.add(pack(neighbor.worldMinX() + nx, y, neighbor.worldMinZ() + nz));
                }
            }
        }
    }

    // Recheck all six neighbors inside the world so they can shine into a changed cell.
    private void enqueueNeighbors(int x, int y, int z) {
        for (int i = 0; i < DIRECTION_COUNT; i++) {
            int nx = x + DIRECTION_X[i];
            int ny = y + DIRECTION_Y[i];
            int nz = z + DIRECTION_Z[i];
            if (WorldBounds.containsCell(nx, ny, nz)) spreadQueue.add(pack(nx, ny, nz));
        }
    }

    // Spread light through loaded cells until no neighboring cell can get brighter.
    // Read each queued cell's latest level in case another source has already brightened it.
    private void spread(int channel) {
        while (!spreadQueue.isEmpty()) {
            long packed = spreadQueue.poll();
            int x = unpackX(packed);
            int y = unpackY(packed);
            int z = unpackZ(packed);

            // Light at level 1 or lower fades to zero before reaching the next cell.
            int level = getLight(channel, x, y, z);
            if (level <= 1) {
                continue;
            }

            for (int i = 0; i < DIRECTION_COUNT; i++) {
                int nx = x + DIRECTION_X[i];
                int ny = y + DIRECTION_Y[i];
                int nz = z + DIRECTION_Z[i];

                if (ny < 0 || ny >= GameConfig.CHUNK_HEIGHT) {
                    continue;
                }

                int chunkX = World.chunkCoord(nx);
                int chunkZ = World.chunkCoord(nz);
                Chunk chunk = world.getChunkIfLoaded(chunkX, chunkZ);
                if (chunk == null) {
                    continue;
                }

                int localX = World.localCoord(nx, chunkX);
                int localZ = World.localCoord(nz, chunkZ);
                int opacity = chunk.get(localX, ny, localZ).lightOpacity();

                int target = propagatedLevel(channel, level, opacity, i == DIRECTION_DOWN);

                if (target <= 0) {
                    continue;
                }

                int current = channel == CHANNEL_SKY
                        ? chunk.skyLight(localX, ny, localZ)
                        : chunk.blockLight(localX, ny, localZ);
                if (target <= current) {
                    continue;
                }

                writeLight(channel, chunk, localX, ny, localZ, target);
                spreadQueue.add(pack(nx, ny, nz));
            }
        }
    }

    // Use the same light loss for initial columns and later updates.
    // Only full sky light moving straight down can cross a clear cell without fading.
    private static int propagatedLevel(int channel, int level, int opacity, boolean downward) {
        if (channel == CHANNEL_SKY && downward && level == MAX_LIGHT) {
            return level - opacity;
        }
        return level - Math.max(1, opacity);
    }

    // Clear cells that may have received light from the changed block.
    // Queue the remaining sources so the caller can light the cleared area again.
    private void removeLight(int channel, int x, int y, int z) {
        int old = getLight(channel, x, y, z);
        setLight(channel, x, y, z, 0);
        if (old <= 0) {
            return;
        }

        removalQueue.clear();
        retainedSources.clear();
        removalQueue.add(packWithLevel(x, y, z, old));

        while (!removalQueue.isEmpty()) {
            long packed = removalQueue.poll();
            int cx = unpackX(packed);
            int cy = unpackY(packed);
            int cz = unpackZ(packed);
            int level = unpackLevel(packed);

            for (int i = 0; i < DIRECTION_COUNT; i++) {
                int nx = cx + DIRECTION_X[i];
                int ny = cy + DIRECTION_Y[i];
                int nz = cz + DIRECTION_Z[i];

                int neighborLevel = getLight(channel, nx, ny, nz);
                if (neighborLevel <= 0) {
                    continue;
                }

                // Full sky light can pass straight down without losing brightness.
                // Clear the cell below even if its sky light is just as bright.
                boolean dependsOnRemoved = neighborLevel < level
                        || (channel == CHANNEL_SKY && i == DIRECTION_DOWN
                                && level == MAX_LIGHT && neighborLevel == MAX_LIGHT);

                if (dependsOnRemoved) {
                    if (channel == CHANNEL_BLOCK && world.peekBlock(nx, ny, nz).lightEmission() > 0) {
                        retainedSources.add(pack(nx, ny, nz));
                    }
                    setLight(channel, nx, ny, nz, 0);
                    removalQueue.add(packWithLevel(nx, ny, nz, neighborLevel));
                } else {
                    // Use this surviving light to refill the cleared area later.
                    spreadQueue.add(pack(nx, ny, nz));
                }
            }
        }
        // Restore weaker light sources that were cleared along with the stronger light.
        while (!retainedSources.isEmpty()) {
            long source = retainedSources.poll();
            int sx = unpackX(source);
            int sy = unpackY(source);
            int sz = unpackZ(source);
            setLight(CHANNEL_BLOCK, sx, sy, sz, world.peekBlock(sx, sy, sz).lightEmission());
            spreadQueue.add(source);
        }
    }

    private int getLight(int channel, int x, int y, int z) {
        return channel == CHANNEL_SKY ? skyLightAtInternal(x, y, z) : blockLightAt(x, y, z);
    }

    // Treat unloaded space as dark during simulation so it cannot shine into loaded chunks.
    private int skyLightAtInternal(int x, int y, int z) {
        if (y < 0 || y >= GameConfig.CHUNK_HEIGHT) {
            return 0;
        }
        int chunkX = World.chunkCoord(x);
        int chunkZ = World.chunkCoord(z);
        Chunk chunk = world.getChunkIfLoaded(chunkX, chunkZ);
        if (chunk == null) {
            return 0;
        }
        return chunk.skyLight(World.localCoord(x, chunkX), y, World.localCoord(z, chunkZ));
    }

    // Translate world coordinates to a loaded chunk and ignore cells outside loaded terrain.
    private void setLight(int channel, int x, int y, int z, int value) {
        if (y < 0 || y >= GameConfig.CHUNK_HEIGHT) {
            return;
        }
        int chunkX = World.chunkCoord(x);
        int chunkZ = World.chunkCoord(z);
        Chunk chunk = world.getChunkIfLoaded(chunkX, chunkZ);
        if (chunk == null) {
            return;
        }
        writeLight(channel, chunk, World.localCoord(x, chunkX), y, World.localCoord(z, chunkZ), value);
    }

    // Mark the affected mesh and any neighboring meshes that sample this cell for rebuilding.
    private void writeLight(int channel, Chunk chunk, int localX, int y, int localZ, int value) {
        boolean changed = channel == CHANNEL_SKY
                ? chunk.setSkyLight(localX, y, localZ, value)
                : chunk.setBlockLight(localX, y, localZ, value);
        if (!changed) {
            return;
        }

        chunk.markMeshDirty();

        world.markNeighborMeshesDirty(chunk, localX, localZ);
    }

    // Store only the coordinates when the queue needs the latest light level at processing time.
    private static long pack(int x, int y, int z) {
        return packWithLevel(x, y, z, 0);
    }

    // Removal needs the old light level even after the cell has gone dark.
    // Pack X and Z into 24 signed bits each, Y into 8 unsigned bits, and the level into 4 bits.
    private static long packWithLevel(int x, int y, int z, int level) {
        if (!WorldBounds.containsCell(x, y, z) || level < 0 || level > MAX_LIGHT) {
            throw new IllegalArgumentException("Light queue entry outside supported world bounds");
        }
        return ((long) (x & 0xFFFFFF) << 36)
                | ((long) (z & 0xFFFFFF) << 12)
                | ((long) (y & 0xFF) << 4)
                | (level & 0xF);
    }

    // Shift the X sign bit to the left edge before shifting back to preserve negative coordinates.
    private static int unpackX(long packed) {
        return (int) (packed << 4 >> 40);
    }

    // Use the same signed shift for Z after skipping the X bits.
    private static int unpackZ(long packed) {
        return (int) (packed << 28 >> 40);
    }

    private static int unpackY(long packed) {
        return (int) ((packed >> 4) & 0xFF);
    }

    private static int unpackLevel(long packed) {
        return (int) (packed & 0xF);
    }
}
