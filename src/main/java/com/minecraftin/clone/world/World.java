package com.minecraftin.clone.world;

import com.minecraftin.clone.config.GameConfig;
import org.joml.Vector3f;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

// World manages the live chunks, lighting, water, block selection, and saves on the game thread.
public final class World implements AutoCloseable {

    // Each save starts with the ASCII letters MCLN so the loader can recognize the file.
    private static final int SAVE_MAGIC = 0x4D434C4E;

    // The game writes version 4 and can read versions 1 through 4.
    private static final int SAVE_VERSION = 4;

    // Start new worlds shortly after sunrise.
    private static final float DEFAULT_TIME_OF_DAY = 0.03f;

    // Place the player's feet 0.05 blocks above the top of a full floor block.
    private static final float SPAWN_Y_OFFSET = 1.05f;

    // Run one scheduled water update every quarter second of simulation time.
    private static final float WATER_TICK_SECONDS = 0.25f;

    // Limit how many cells one water tick handles and leave the rest for later ticks.
    private static final int WATER_MAX_CELLS_PER_TICK = 4096;

    // Limit how far the search for a large forest can go from the origin.
    private static final int FOREST_SPAWN_SEARCH_MAX_RADIUS = 1536;

    // Sample the landscape every 64 blocks during the first search.
    private static final int FOREST_SPAWN_SEARCH_STEP = 64;

    // Limit the local safe-spawn search around the selected forest center.
    private static final int FOREST_LOCAL_SPAWN_RADIUS = 56;

    // Check possible spawn points every eight blocks near the forest center.
    private static final int FOREST_LOCAL_SPAWN_STEP = 8;

    // Only the game thread may access live chunks, so background mesh workers read snapshots.
    private final Map<ChunkPos, Chunk> chunks = new HashMap<>();

    private final LightEngine lightEngine = new LightEngine(this);

    // Time wraps at 1, with sunrise at 0, noon at 0.25, and sunset at 0.5.
    private float timeOfDay = DEFAULT_TIME_OF_DAY;

    // Keep each water cell in the queue once and process cells in the order they were added.
    private final LinkedHashSet<Long> scheduledWaterCells = new LinkedHashSet<>();

    // Reuse a bounded batch array so each water tick does not allocate a new one.
    private final long[] waterTickBatch = new long[WATER_MAX_CELLS_PER_TICK];

    // Reject a duplicate session in this JVM before opening another channel to the lock file.
    // On some systems, closing a second channel can release the first session's lock.
    private static final Set<Path> OPEN_LOCK_PATHS = ConcurrentHashMap.newKeySet();

    private Path worldFile;
    private boolean registeredSessionPath;
    private Path sessionLockPath;

    // Hold a separate lock file open for the session because each save replaces the world file.
    private FileChannel sessionLockChannel;
    private FileLock sessionLock;
    private boolean initialized;
    private boolean closed;

    private long seed;

    private TerrainGenerator terrainGenerator;

    private final Vector3f savedRespawnPosition = new Vector3f();

    private boolean hasSavedRespawnPosition;

    private boolean respawnPositionDirty;

    private float waterTickTimer;

    // Use the default seed until initialize() loads the seed from an existing save.
    public World(Path worldFile, long defaultSeed) {
        this.worldFile = worldFile;
        this.seed = defaultSeed;
        this.terrainGenerator = new TerrainGenerator(seed, 62);
    }

    // Lock the world before loading it so only one session can use the save at a time.
    // Start a new world only when the save is missing and report any other loading error.
    public void initialize() {
        if (initialized || closed) {
            throw new IllegalStateException("World session is already initialized or closed");
        }
        try {
            Path target = worldFile.toAbsolutePath().normalize();
            Files.createDirectories(target.getParent());
            // Resolve links to the save or its parent so different paths use the same lock.
            // Reject a broken save link to avoid replacing it with an unrelated world.
            worldFile = Files.exists(target) || Files.isSymbolicLink(target)
                    ? target.toRealPath()
                    : target.getParent().toRealPath().resolve(target.getFileName());
            Path lockFile = worldFile.resolveSibling(worldFile.getFileName() + ".lock");
            try {
                Files.createFile(lockFile);
            } catch (FileAlreadyExistsException e) {
                // An existing lock file may belong to a session that has already ended.
            }
            // Use the lock file's real path to match aliases even before the first save.
            // This also covers case differences on file systems that ignore them.
            sessionLockPath = lockFile.toRealPath();
            if (!OPEN_LOCK_PATHS.add(sessionLockPath)) {
                throw new IllegalStateException("World is already open in another session: " + worldFile);
            }
            registeredSessionPath = true;
            sessionLockChannel = FileChannel.open(sessionLockPath, StandardOpenOption.WRITE);
            try {
                sessionLock = sessionLockChannel.tryLock();
            } catch (OverlappingFileLockException e) {
                throw new IllegalStateException("World is already open in another session: " + worldFile, e);
            }
            if (sessionLock == null) {
                throw new IllegalStateException("World is already open in another session: " + worldFile);
            }

            if (!load()) {
                chunks.clear();
                terrainGenerator = new TerrainGenerator(seed, 62);
                clearSavedRespawnPosition();
                timeOfDay = DEFAULT_TIME_OF_DAY;
            }
            initialized = true;
        } catch (IOException e) {
            IllegalStateException failure = new IllegalStateException("Failed to open world session: " + worldFile, e);
            closeAfterFailedInitialization(failure);
            throw failure;
        } catch (RuntimeException | Error e) {
            closeAfterFailedInitialization(e);
            throw e;
        }
    }

    // Release any resources acquired so far and keep the original error if cleanup also fails.
    private void closeAfterFailedInitialization(Throwable failure) {
        try {
            close();
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
        }
    }

    // Save any pending changes before closing because close() only releases the session.
    // Leave the lock file in place so other processes keep locking the same file.
    @Override
    public void close() {
        closed = true;
        IOException failure = null;
        try {
            if (sessionLock != null) {
                sessionLock.release();
            }
        } catch (IOException e) {
            failure = e;
        } finally {
            sessionLock = null;
            try {
                if (sessionLockChannel != null) {
                    sessionLockChannel.close();
                }
            } catch (IOException e) {
                if (failure == null) failure = e;
                else failure.addSuppressed(e);
            } finally {
                sessionLockChannel = null;
                if (registeredSessionPath) {
                    OPEN_LOCK_PATHS.remove(sessionLockPath);
                    registeredSessionPath = false;
                }
            }
        }
        if (failure != null) {
            throw new IllegalStateException("Failed to close world session: " + worldFile, failure);
        }
    }

    public long seed() {
        return seed;
    }

    public int seaLevel() {
        return terrainGenerator.seaLevel();
    }

    // Advance the day using elapsed time and let water run on its own fixed schedule.
    public void update(float deltaSeconds) {
        if (deltaSeconds > 0.0f) {
            timeOfDay = (timeOfDay + deltaSeconds / GameConfig.DAY_LENGTH_SECONDS) % 1.0f;
        }
        updateWaterSimulation(deltaSeconds);
    }

    // Return the fraction of a day since sunrise, wrapping back to zero at the next sunrise.
    public float timeOfDay() {
        return timeOfDay;
    }

    public int skyLightAt(int x, int y, int z) {
        return lightEngine.skyLightAt(x, y, z);
    }

    public int blockLightAt(int x, int y, int z) {
        return lightEngine.blockLightAt(x, y, z);
    }

    public int chunkCount() {
        return chunks.size();
    }

    // Look for unsaved block changes, including those made by flowing water.
    public boolean hasModifiedChunks() {
        for (Chunk chunk : chunks.values()) {
            if (chunk.isModified()) {
                return true;
            }
        }
        return false;
    }

    // Only block edits and changes to the respawn position request an autosave.
    // The next save also records the time of day and the water timer.
    public boolean hasPendingSave() {
        return respawnPositionDirty || hasModifiedChunks();
    }

    // Check the player's bounds and request a save only if the respawn point changes.
    public void setRespawnPosition(float x, float y, float z) {
        WorldBounds.requirePlayerPosition(x, y, z);
        if (hasSavedRespawnPosition
                && Float.compare(savedRespawnPosition.x, x) == 0
                && Float.compare(savedRespawnPosition.y, y) == 0
                && Float.compare(savedRespawnPosition.z, z) == 0) {
            return;
        }

        savedRespawnPosition.set(x, y, z);
        hasSavedRespawnPosition = true;
        respawnPositionDirty = true;
    }

    // Copy the respawn point from memory, which can include changes that have yet to reach disk.
    // Return false and leave the output unchanged if the world has no respawn point.
    public boolean tryGetSavedRespawnPosition(Vector3f out) {
        if (!hasSavedRespawnPosition) {
            return false;
        }
        out.set(savedRespawnPosition);
        return true;
    }

    // Generate any missing chunks within the circular radius, stopping at the edges of the world.
    public void ensureChunksAround(int centerChunkX, int centerChunkZ, int radius) {
        WorldBounds.requireChunk(centerChunkX, centerChunkZ);
        if (radius < 0 || radius > WorldBounds.MAX_CHUNK - WorldBounds.MIN_CHUNK) {
            throw new IllegalArgumentException("Invalid chunk radius: " + radius);
        }
        int radiusSq = radius * radius;
        int minX = Math.max(WorldBounds.MIN_CHUNK, centerChunkX - radius);
        int maxX = Math.min(WorldBounds.MAX_CHUNK, centerChunkX + radius);
        int minZ = Math.max(WorldBounds.MIN_CHUNK, centerChunkZ - radius);
        int maxZ = Math.min(WorldBounds.MAX_CHUNK, centerChunkZ + radius);
        for (int z = minZ; z <= maxZ; z++) {
            for (int x = minX; x <= maxX; x++) {
                int dx = x - centerChunkX;
                int dz = z - centerChunkZ;
                if (dx * dx + dz * dz <= radiusSq) getOrCreateChunk(x, z);
            }
        }
    }

    // Return null for unloaded or out-of-range chunks without generating terrain.
    public Chunk getChunkIfLoaded(int chunkX, int chunkZ) {
        if (!WorldBounds.containsChunk(chunkX, chunkZ)) return null;
        return chunks.get(new ChunkPos(chunkX, chunkZ));
    }

    // Reuse a loaded chunk or generate one and connect its lighting and water to neighboring chunks.
    public Chunk getOrCreateChunk(int chunkX, int chunkZ) {
        WorldBounds.requireChunk(chunkX, chunkZ);
        ChunkPos key = new ChunkPos(chunkX, chunkZ);
        Chunk existing = chunks.get(key);
        if (existing != null) {
            return existing;
        }

        Chunk chunk = new Chunk(chunkX, chunkZ);
        terrainGenerator.generate(chunk);
        chunks.put(key, chunk);

        // Initialize lighting and exchange light with already loaded neighbors.
        lightEngine.onChunkLoaded(chunk);

        // Nearby meshes need new face and corner samples now that this chunk exists.
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                markChunkMeshDirty(chunkX + dx, chunkZ + dz);
            }
        }
        scheduleWaterBorders(chunk);

        return chunk;
    }

    // Require valid X and Z coordinates and generate missing terrain for reads within the chunk height.
    // Return bedrock below the world and air above it.
    public BlockType getBlock(int worldX, int y, int worldZ) {
        WorldBounds.requireBlock(worldX, worldZ);
        if (y < 0) {
            return BlockType.BEDROCK;
        }
        if (y >= GameConfig.CHUNK_HEIGHT) {
            return BlockType.AIR;
        }

        int chunkX = chunkCoord(worldX);
        int chunkZ = chunkCoord(worldZ);
        int localX = localCoord(worldX, chunkX);
        int localZ = localCoord(worldZ, chunkZ);

        Chunk chunk = getOrCreateChunk(chunkX, chunkZ);
        return chunk.get(localX, y, localZ);
    }

    // Read without loading chunks and return air outside the horizontal world bounds.
    // Within those bounds, return bedrock below Y = 0 even if the chunk is missing.
    // Return air above the top layer or for any cell in a missing chunk within the build height.
    public BlockType peekBlock(int worldX, int y, int worldZ) {
        if (!WorldBounds.containsBlock(worldX, worldZ)) return BlockType.AIR;
        if (y < 0) {
            return BlockType.BEDROCK;
        }
        if (y >= GameConfig.CHUNK_HEIGHT) {
            return BlockType.AIR;
        }

        int chunkX = chunkCoord(worldX);
        int chunkZ = chunkCoord(worldZ);
        int localX = localCoord(worldX, chunkX);
        int localZ = localCoord(worldZ, chunkZ);

        Chunk chunk = getChunkIfLoaded(chunkX, chunkZ);
        if (chunk == null) {
            return BlockType.AIR;
        }
        return chunk.get(localX, y, localZ);
    }

    // Return true only when the block type changes.
    // A valid write can still generate and light a chunk before returning false for a matching block.
    // Each change triggers checks for nearby light, water, and mesh updates.
    public boolean setBlock(int worldX, int y, int worldZ, BlockType type) {
        return setBlockInternal(worldX, y, worldZ, type, true);
    }

    // Apply the block change and schedule any work it causes.
    // Water passes false for createMissingChunk so it cannot generate terrain beyond loaded chunks.
    private boolean setBlockInternal(int worldX, int y, int worldZ, BlockType type, boolean createMissingChunk) {
        if (!WorldBounds.containsCell(worldX, y, worldZ)) {
            return false;
        }

        int chunkX = chunkCoord(worldX);
        int chunkZ = chunkCoord(worldZ);
        int localX = localCoord(worldX, chunkX);
        int localZ = localCoord(worldZ, chunkZ);

        Chunk chunk = createMissingChunk ? getOrCreateChunk(chunkX, chunkZ) : getChunkIfLoaded(chunkX, chunkZ);
        if (chunk == null) {
            return false;
        }

        BlockType existing = chunk.get(localX, y, localZ);
        if (existing == type) {
            return false;
        }

        chunk.set(localX, y, localZ, type);

        // Update light levels and mark meshes that use the changed light for rebuilding.
        lightEngine.onBlockChanged(worldX, y, worldZ, existing, type);

        // Wake nearby water after every block change, including changes made by water itself.
        scheduleWaterNeighborhood(worldX, y, worldZ);

        // A boundary block can also hide or expose faces in neighboring chunks.
        markNeighborMeshesDirty(chunk, localX, localZ);

        return true;
    }

    // Run at most four water ticks per update and carry any extra time into the next update.
    // Discard idle time if no water cells are waiting at the start of the update.
    private void updateWaterSimulation(float deltaSeconds) {
        if (scheduledWaterCells.isEmpty()) {
            waterTickTimer = 0.0f;
            return;
        }

        waterTickTimer += Math.max(0.0f, deltaSeconds);

        int ticks = 0;
        while (waterTickTimer >= WATER_TICK_SECONDS && ticks < 4) {
            waterTickTimer -= WATER_TICK_SECONDS;
            ticks++;
            runWaterTick();
        }
    }

    // Extract the current batch before updating it so newly queued work waits for a later tick.
    private void runWaterTick() {
        int count = Math.min(scheduledWaterCells.size(), WATER_MAX_CELLS_PER_TICK);
        if (count == 0) {
            return;
        }

        var iterator = scheduledWaterCells.iterator();
        for (int i = 0; i < count; i++) {
            waterTickBatch[i] = iterator.next();
            iterator.remove();
        }

        for (int i = 0; i < count; i++) {
            long packed = waterTickBatch[i];
            updateWaterCell(unpackWaterX(packed), unpackWaterY(packed), unpackWaterZ(packed));
        }
    }

    // Recheck that the cell still contains water before updating its flow and spreading it.
    private void updateWaterCell(int x, int y, int z) {
        BlockType block = peekBlock(x, y, z);
        if (!block.isWaterBlock()) {
            return;
        }

        int strength = block.waterStrength();

        // Sources stay at strength 8.
        // A flow can grow stronger or weaker, become a source, or dry up.
        if (strength < 8) {
            int desired = computeWaterStrength(x, y, z);
            if (desired != strength) {
                BlockType next = desired <= 0 ? BlockType.AIR
                        : desired >= 8 ? BlockType.WATER : BlockType.flowingWaterOfStrength(desired);
                setBlockInternal(x, y, z, next, false);
                if (desired <= 0) {
                    return;
                }
                strength = desired;
            }
        }

        spreadWater(x, y, z, strength);
    }

    // Check for water above first, then use the strongest horizontal supply.
    // A nonpositive result means the cell dries up.
    private int computeWaterStrength(int x, int y, int z) {
        // Any water directly above supplies a falling flow of strength 7.
        if (y + 1 < GameConfig.CHUNK_HEIGHT && peekBlock(x, y + 1, z).isWaterBlock()) {
            return 7;
        }

        BlockType east = peekBlock(x + 1, y, z);
        BlockType west = peekBlock(x - 1, y, z);
        BlockType south = peekBlock(x, y, z + 1);
        BlockType north = peekBlock(x, y, z - 1);

        int bestHorizontal = Math.max(
                Math.max(east.waterStrength(), west.waterStrength()),
                Math.max(south.waterStrength(), north.waterStrength()));
        int sourceNeighbors = 0;
        sourceNeighbors += east == BlockType.WATER ? 1 : 0;
        sourceNeighbors += west == BlockType.WATER ? 1 : 0;
        sourceNeighbors += south == BlockType.WATER ? 1 : 0;
        sourceNeighbors += north == BlockType.WATER ? 1 : 0;

        // Two or more adjacent sources can create a new source over solid ground or another source.
        if (sourceNeighbors >= 2) {
            BlockType below = peekBlock(x, y - 1, z);
            if (below.isSolid() || below == BlockType.WATER) {
                return 8;
            }
        }

        return Math.min(7, bestHorizontal - 1);
    }

    // Water falls first and loses one level of strength on each sideways step.
    private void spreadWater(int x, int y, int z, int strength) {
        BlockType below = y > 0 ? peekBlock(x, y - 1, z) : BlockType.BEDROCK;

        if (canWaterFlowInto(below, 7)) {
            setBlockInternal(x, y - 1, z, BlockType.flowingWaterOfStrength(7), false);
            return;
        }

        // Only sources or flows resting on a solid block or another source can spread sideways.
        boolean landed = strength == 8 || below.isSolid() || below == BlockType.WATER;
        if (!landed || strength <= 1) {
            return;
        }

        int spreadStrength = Math.min(7, strength - 1);
        trySpreadWaterTo(x + 1, y, z, spreadStrength);
        trySpreadWaterTo(x - 1, y, z, spreadStrength);
        trySpreadWaterTo(x, y, z + 1, spreadStrength);
        trySpreadWaterTo(x, y, z - 1, spreadStrength);
    }

    // Try to extend a flow into a loaded neighbor without generating a new chunk.
    private void trySpreadWaterTo(int x, int y, int z, int strength) {
        if (canWaterFlowInto(peekBlock(x, y, z), strength)) {
            setBlockInternal(x, y, z, BlockType.flowingWaterOfStrength(strength), false);
        }
    }

    // Water can replace only air or a weaker flow, so torches and doors stay in place.
    private boolean canWaterFlowInto(BlockType target, int incomingStrength) {
        if (target == BlockType.AIR) {
            return true;
        }
        return target.isFlowingWater() && target.waterStrength() < incomingStrength;
    }

    // Wake water in the changed cell and its six direct neighbors.
    private void scheduleWaterNeighborhood(int x, int y, int z) {
        scheduleWaterCell(x, y, z);
        scheduleWaterCell(x + 1, y, z);
        scheduleWaterCell(x - 1, y, z);
        scheduleWaterCell(x, y + 1, z);
        scheduleWaterCell(x, y - 1, z);
        scheduleWaterCell(x, y, z + 1);
        scheduleWaterCell(x, y, z - 1);
    }

    // Queue only water cells inside loaded terrain, ignoring duplicates until their turn arrives.
    private void scheduleWaterCell(int x, int y, int z) {
        if (!WorldBounds.containsCell(x, y, z) || !peekBlock(x, y, z).isWaterBlock()) {
            return;
        }
        scheduledWaterCells.add(packWaterCell(x, y, z));
    }

    // Version 4 saves pack each queued cell into one 64-bit value.
    // X and Z use 26 signed bits each, and Y uses 12 unsigned bits.
    private static long packWaterCell(int x, int y, int z) {
        if (!WorldBounds.containsCell(x, y, z)) {
            throw new IllegalArgumentException("Water cell outside supported world bounds");
        }
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
    }

    private static int unpackWaterX(long packed) {
        return (int) (packed >> 38);
    }

    // Shift past X and keep the sign of Z so cells north of the origin decode correctly.
    private static int unpackWaterZ(long packed) {
        return (int) (packed << 26 >> 38);
    }

    private static int unpackWaterY(long packed) {
        return (int) (packed & 0xFFF);
    }

    // Mark adjacent meshes for rebuilding after a change at a chunk edge.
    // Include diagonal neighbors at corners because their shading uses the changed cell too.
    void markNeighborMeshesDirty(Chunk chunk, int localX, int localZ) {
        int minDx = localX == 0 ? -1 : 0;
        int maxDx = localX == GameConfig.CHUNK_SIZE - 1 ? 1 : 0;
        int minDz = localZ == 0 ? -1 : 0;
        int maxDz = localZ == GameConfig.CHUNK_SIZE - 1 ? 1 : 0;
        for (int dz = minDz; dz <= maxDz; dz++) {
            for (int dx = minDx; dx <= maxDx; dx++) {
                if (dx != 0 || dz != 0) {
                    markChunkMeshDirty(chunk.chunkX() + dx, chunk.chunkZ() + dz);
                }
            }
        }
    }

    // Resume water flow across the four edges of a newly loaded chunk.
    private void scheduleWaterBorders(Chunk chunk) {
        scheduleWaterBorder(chunk, getChunkIfLoaded(chunk.chunkX() - 1, chunk.chunkZ()), -1, 0);
        scheduleWaterBorder(chunk, getChunkIfLoaded(chunk.chunkX() + 1, chunk.chunkZ()), 1, 0);
        scheduleWaterBorder(chunk, getChunkIfLoaded(chunk.chunkX(), chunk.chunkZ() - 1), 0, -1);
        scheduleWaterBorder(chunk, getChunkIfLoaded(chunk.chunkX(), chunk.chunkZ() + 1), 0, 1);
    }

    // Pair opposite edge cells and queue any water found on either side of the shared border.
    private void scheduleWaterBorder(Chunk chunk, Chunk neighbor, int dx, int dz) {
        if (neighbor == null) {
            return;
        }
        int last = GameConfig.CHUNK_SIZE - 1;
        for (int y = 0; y < GameConfig.CHUNK_HEIGHT; y++) {
            for (int i = 0; i < GameConfig.CHUNK_SIZE; i++) {
                int x = dx == 0 ? i : dx < 0 ? 0 : last;
                int z = dz == 0 ? i : dz < 0 ? 0 : last;
                int nx = dx == 0 ? i : last - x;
                int nz = dz == 0 ? i : last - z;
                if (chunk.get(x, y, z).isWaterBlock()) {
                    scheduledWaterCells.add(packWaterCell(chunk.worldMinX() + x, y, chunk.worldMinZ() + z));
                }
                if (neighbor.get(nx, y, nz).isWaterBlock()) {
                    scheduledWaterCells.add(packWaterCell(neighbor.worldMinX() + nx, y, neighbor.worldMinZ() + nz));
                }
            }
        }
    }

    // Only mark loaded chunks so editing an edge can request a new mesh without generating terrain.
    private void markChunkMeshDirty(int chunkX, int chunkZ) {
        Chunk chunk = getChunkIfLoaded(chunkX, chunkZ);
        if (chunk != null) {
            chunk.markMeshDirty();
        }
    }

    // Find the highest solid block above layer zero, ignoring leaves and water.
    // Generate the chunk if needed and fall back to height 1 if the column has no suitable block.
    public int topSolidY(int worldX, int worldZ) {
        WorldBounds.requireBlock(worldX, worldZ);
        int chunkX = chunkCoord(worldX);
        int chunkZ = chunkCoord(worldZ);
        int localX = localCoord(worldX, chunkX);
        int localZ = localCoord(worldZ, chunkZ);
        Chunk chunk = getOrCreateChunk(chunkX, chunkZ);

        for (int y = GameConfig.CHUNK_HEIGHT - 1; y >= 1; y--) {
            BlockType block = chunk.get(localX, y, localZ);
            if (block.isSolid() && block != BlockType.LEAVES && block != BlockType.WATER) {
                return y;
            }
        }
        return 1;
    }

    // Look for safe ground in a large forest first, then search around the origin.
    // Checking actual blocks at a candidate position can generate chunks.
    public Vector3f defaultSpawn(Vector3f out) {
        if (trySpawnInLargeForest(out)) {
            return out;
        }

        int maxRadius = 256;
        int step = 8;

        for (int radius = 0; radius <= maxRadius; radius += step) {
            if (trySpawnAt(out, -radius, -radius)) {
                return out;
            }
            if (trySpawnAt(out, radius, radius)) {
                return out;
            }

            for (int x = -radius; x <= radius; x += step) {
                if (trySpawnAt(out, x, -radius) || trySpawnAt(out, x, radius)) {
                    return out;
                }
            }

            for (int z = -radius + step; z <= radius - step; z += step) {
                if (trySpawnAt(out, -radius, z) || trySpawnAt(out, radius, z)) {
                    return out;
                }
            }
        }

        int fallbackX = 0;
        int fallbackZ = 0;
        if (trySpawnAt(out, fallbackX, fallbackZ) || tryFindNearestSafeSpawn(out, fallbackX, fallbackZ, 64, 4)) {
            return out;
        }

        // As a last resort, use the origin even though it failed the safety checks.
        int fallbackY = topSolidY(fallbackX, fallbackZ);
        out.set(fallbackX + 0.5f, fallbackY + SPAWN_Y_OFFSET, fallbackZ + 0.5f);
        return out;
    }

    // Score possible forest centers in expanding squares before checking the ground in the best area.
    private boolean trySpawnInLargeForest(Vector3f out) {
        int[] bestScore = new int[] { Integer.MIN_VALUE };
        int[] bestX = new int[] { 0 };
        int[] bestZ = new int[] { 0 };
        boolean[] foundForestRegion = new boolean[] { false };

        for (int radius = 0; radius <= FOREST_SPAWN_SEARCH_MAX_RADIUS; radius += FOREST_SPAWN_SEARCH_STEP) {
            evaluateForestSpawnCandidate(-radius, -radius, bestScore, bestX, bestZ, foundForestRegion);
            evaluateForestSpawnCandidate(radius, radius, bestScore, bestX, bestZ, foundForestRegion);

            for (int x = -radius; x <= radius; x += FOREST_SPAWN_SEARCH_STEP) {
                evaluateForestSpawnCandidate(x, -radius, bestScore, bestX, bestZ, foundForestRegion);
                evaluateForestSpawnCandidate(x, radius, bestScore, bestX, bestZ, foundForestRegion);
            }

            for (int z = -radius + FOREST_SPAWN_SEARCH_STEP; z <= radius
                    - FOREST_SPAWN_SEARCH_STEP; z += FOREST_SPAWN_SEARCH_STEP) {
                evaluateForestSpawnCandidate(-radius, z, bestScore, bestX, bestZ, foundForestRegion);
                evaluateForestSpawnCandidate(radius, z, bestScore, bestX, bestZ, foundForestRegion);
            }

            // Stop after the first ring that meets the preferred forest score.
            if (foundForestRegion[0] && bestScore[0] >= 290) {
                break;
            }
        }

        if (!foundForestRegion[0]) {
            return false;
        }

        return trySpawnNearForestCenter(out, bestX[0], bestZ[0]);
    }

    // Store the best score and coordinates in one-element arrays so later calls can improve them.
    private void evaluateForestSpawnCandidate(
            int x, int z, int[] bestScore, int[] bestX, int[] bestZ, boolean[] foundForestRegion) {
        int score = terrainGenerator.forestSpawnRegionScore(x, z);
        if (score > bestScore[0]) {
            bestScore[0] = score;
            bestX[0] = x;
            bestZ[0] = z;
            foundForestRegion[0] = true;
        }
    }

    // Search the edges of increasingly large squares and use the first safe point sampled.
    private boolean tryFindNearestSafeSpawn(Vector3f out, int centerX, int centerZ, int maxRadius, int step) {
        for (int radius = step; radius <= maxRadius; radius += step) {
            for (int x = centerX - radius; x <= centerX + radius; x += step) {
                if (trySpawnAt(out, x, centerZ - radius) || trySpawnAt(out, x, centerZ + radius)) {
                    return true;
                }
            }

            for (int z = centerZ - radius + step; z <= centerZ + radius - step; z += step) {
                if (trySpawnAt(out, centerX - radius, z) || trySpawnAt(out, centerX + radius, z)) {
                    return true;
                }
            }
        }
        return false;
    }

    // Look near the forest center for a safe spot with trees nearby.
    private boolean trySpawnNearForestCenter(Vector3f out, int centerX, int centerZ) {
        if (trySpawnAtForestVisible(out, centerX, centerZ)) {
            return true;
        }

        for (int radius = FOREST_LOCAL_SPAWN_STEP; radius <= FOREST_LOCAL_SPAWN_RADIUS; radius += FOREST_LOCAL_SPAWN_STEP) {
            for (int x = centerX - radius; x <= centerX + radius; x += FOREST_LOCAL_SPAWN_STEP) {
                if (trySpawnAtForestVisible(out, x, centerZ - radius)
                        || trySpawnAtForestVisible(out, x, centerZ + radius)) {
                    return true;
                }
            }

            for (int z = centerZ - radius + FOREST_LOCAL_SPAWN_STEP; z <= centerZ + radius
                    - FOREST_LOCAL_SPAWN_STEP; z += FOREST_LOCAL_SPAWN_STEP) {
                if (trySpawnAtForestVisible(out, centerX - radius, z)
                        || trySpawnAtForestVisible(out, centerX + radius, z)) {
                    return true;
                }
            }
        }

        // If tree cover is too sparse, repeat the search using only the safety checks.
        for (int radius = 0; radius <= FOREST_LOCAL_SPAWN_RADIUS; radius += FOREST_LOCAL_SPAWN_STEP) {
            for (int x = centerX - radius; x <= centerX + radius; x += FOREST_LOCAL_SPAWN_STEP) {
                if (trySpawnAt(out, x, centerZ - radius) || trySpawnAt(out, x, centerZ + radius)) {
                    return true;
                }
            }

            for (int z = centerZ - radius + FOREST_LOCAL_SPAWN_STEP; z <= centerZ + radius
                    - FOREST_LOCAL_SPAWN_STEP; z += FOREST_LOCAL_SPAWN_STEP) {
                if (trySpawnAt(out, centerX - radius, z) || trySpawnAt(out, centerX + radius, z)) {
                    return true;
                }
            }
        }

        return false;
    }

    // Accept safe ground only when the nearby samples suggest tree cover.
    // A failed tree check can still leave the candidate position in out.
    private boolean trySpawnAtForestVisible(Vector3f out, int x, int z) {
        int y = topSolidY(x, z);
        if (!isSafeSpawnAt(x, y, z)) {
            return false;
        }

        out.set(x + 0.5f, y + SPAWN_Y_OFFSET, z + 0.5f);
        return hasNearbyForestCover(x, y, z);
    }

    // Count each sampled column once if the ten cells above the floor include logs or leaves.
    // Six such columns suggest nearby trees without guaranteeing a clear view of them.
    private boolean hasNearbyForestCover(int x, int y, int z) {
        int treeColumns = 0;

        for (int dz = -18; dz <= 18; dz += 6) {
            for (int dx = -18; dx <= 18; dx += 6) {
                for (int dy = 1; dy <= 10; dy++) {
                    BlockType block = getBlock(x + dx, y + dy, z + dz);
                    if (block == BlockType.LOG || block == BlockType.LEAVES) {
                        treeColumns++;
                        break;
                    }
                }
            }
        }

        return treeColumns >= 6;
    }

    // Center the player over the selected block only if the floor and headroom checks pass.
    private boolean trySpawnAt(Vector3f out, int x, int z) {
        int y = topSolidY(x, z);
        if (!isSafeSpawnAt(x, y, z)) {
            return false;
        }

        out.set(x + 0.5f, y + SPAWN_Y_OFFSET, z + 0.5f);
        return true;
    }

    // Check for a solid floor above sea level, excluding leaves.
    // The player needs two empty cells above that floor.
    private boolean isSafeSpawnAt(int x, int y, int z) {
        if (y <= seaLevel()) {
            return false;
        }

        BlockType floor = getBlock(x, y, z);
        if (!floor.isSolid() || floor == BlockType.LEAVES || floor == BlockType.WATER) {
            return false;
        }

        BlockType feet = getBlock(x, y + 1, z);
        BlockType head = getBlock(x, y + 2, z);
        return feet == BlockType.AIR && head == BlockType.AIR;
    }

    // Follow the ray through cells and test the actual block shapes so it can pass through gaps.
    // Ignore air and water and return null for an invalid ray or a miss.
    // Checking blocks within the build height can generate and light a chunk even when the ray misses.
    public RaycastHit raycast(Vector3f origin, Vector3f direction, float maxDistance) {
        if (!WorldBounds.containsPosition(origin.x, origin.y, origin.z) || !direction.isFinite()
                || !Float.isFinite(maxDistance) || maxDistance < 0 || maxDistance > WorldBounds.MAX_RAY_DISTANCE) {
            return null;
        }
        double length = Math.sqrt((double) direction.x * direction.x
                + (double) direction.y * direction.y + (double) direction.z * direction.z);
        if (length == 0) {
            return null;
        }
        float dx = (float) (direction.x / length);
        float dy = (float) (direction.y / length);
        float dz = (float) (direction.z / length);

        int x = fastFloor(origin.x);
        int y = fastFloor(origin.y);
        int z = fastFloor(origin.z);

        int stepX = dx > 0 ? 1 : (dx < 0 ? -1 : 0);
        int stepY = dy > 0 ? 1 : (dy < 0 ? -1 : 0);
        int stepZ = dz > 0 ? 1 : (dz < 0 ? -1 : 0);

        // A ray parallel to a grid plane never crosses it, so that axis gets an infinite step distance.
        double invDx = dx == 0.0f ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dx);
        double invDy = dy == 0.0f ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dy);
        double invDz = dz == 0.0f ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dz);

        double tx = dx == 0.0f ? Double.POSITIVE_INFINITY
                : (dx > 0 ? (x + 1.0 - origin.x) * invDx : (origin.x - x) * invDx);
        double ty = dy == 0.0f ? Double.POSITIVE_INFINITY
                : (dy > 0 ? (y + 1.0 - origin.y) * invDy : (origin.y - y) * invDy);
        double tz = dz == 0.0f ? Double.POSITIVE_INFINITY
                : (dz > 0 ? (z + 1.0 - origin.z) * invDz : (origin.z - z) * invDz);

        double traveled = 0.0;
        // Estimate the step limit from the distance along each axis.
        // Allow for the starting cell and a partial step on each axis.
        int remainingSteps = (int) Math.ceil(maxDistance * ((double) Math.abs(dx) + Math.abs(dy) + Math.abs(dz))) + 4;

        // Stop at the finite world boundary, without generating any out-of-range chunks.
        while (remainingSteps-- > 0 && traveled <= maxDistance && WorldBounds.containsBlock(x, z)
                && y >= WorldBounds.MIN_Y && y <= WorldBounds.MAX_Y) {
            BlockType block = getBlock(x, y, z);
            float segmentEnd = (float) Math.min(maxDistance, Math.min(tx, Math.min(ty, tz)));
            RaycastHit hit = intersectBlock(x, y, z, block, origin, dx, dy, dz, segmentEnd);
            // Also test the cell below because fence render boxes extend above their own cell.
            if (y > 0 && y <= GameConfig.CHUNK_HEIGHT) {
                RaycastHit below = intersectBlock(x, y - 1, z, getBlock(x, y - 1, z),
                        origin, dx, dy, dz, segmentEnd);
                if (below != null && (hit == null || below.distance() < hit.distance())) {
                    hit = below;
                }
            }
            if (hit != null) {
                return hit;
            }

            // Cross the nearest cell boundary and advance the next crossing distance on that axis.
            if (tx < ty) {
                if (tx < tz) {
                    x += stepX;
                    traveled = tx;
                    tx += invDx;
                } else {
                    z += stepZ;
                    traveled = tz;
                    tz += invDz;
                }
            } else {
                if (ty < tz) {
                    y += stepY;
                    traveled = ty;
                    ty += invDy;
                } else {
                    z += stepZ;
                    traveled = tz;
                    tz += invDz;
                }
            }
        }

        return null;
    }

    // Find the closest box whose X, Y, and Z ranges all contain the ray at the same distance.
    // The axis with the latest entry tells us which way the hit face points.
    // A ray starting inside a box has zero hit distance and a zero normal.
    private static RaycastHit intersectBlock(int x, int y, int z, BlockType block, Vector3f origin,
            float dx, float dy, float dz, float maxDistance) {
        if (block == BlockType.AIR || block.isWaterBlock()) {
            return null;
        }
        RaycastHit closest = null;
        for (BlockBounds bounds : block.renderBoxes()) {
            float near = 0.0f;
            float far = maxDistance;
            int normalAxis = -1;
            int normalSign = 0;
            boolean missed = false;
            for (int axis = 0; axis < 3; axis++) {
                float start = axis == 0 ? origin.x : axis == 1 ? origin.y : origin.z;
                float direction = axis == 0 ? dx : axis == 1 ? dy : dz;
                float min = axis == 0 ? x + bounds.minX() : axis == 1 ? y + bounds.minY() : z + bounds.minZ();
                float max = axis == 0 ? x + bounds.maxX() : axis == 1 ? y + bounds.maxY() : z + bounds.maxZ();
                // A ray that never moves along this axis must already be inside its range.
                if (direction == 0.0f) {
                    if (start < min || start > max) {
                        missed = true;
                        break;
                    }
                    continue;
                }
                float entry = (min - start) / direction;
                float exit = (max - start) / direction;
                float axisNear = Math.min(entry, exit);
                if (axisNear > near) {
                    near = axisNear;
                    normalAxis = axis;
                    normalSign = direction > 0 ? -1 : 1;
                }
                far = Math.min(far, Math.max(entry, exit));
                // The ray misses if it leaves one axis range before it enters another.
                if (near > far) {
                    missed = true;
                    break;
                }
            }
            if (!missed && (closest == null || near < closest.distance())) {
                closest = new RaycastHit(x, y, z,
                        normalAxis == 0 ? normalSign : 0,
                        normalAxis == 1 ? normalSign : 0,
                        normalAxis == 2 ? normalSign : 0, near, block);
            }
        }
        return closest;
    }

    // Saving requires a successful initialize() call and an open session with a valid file lock.
    // Write the world to a temporary file and flush it to disk before replacing the save.
    // Clear the pending changes only after the replacement succeeds.
    public void save() {
        if (!initialized || closed || sessionLock == null || !sessionLock.isValid()) {
            throw new IllegalStateException("Saving requires an open world session: " + worldFile);
        }
        Path target = worldFile;
        Path temporary = null;
        try {
            Files.createDirectories(target.getParent());
            temporary = Files.createTempFile(target.getParent(), "world-", ".tmp");
            try (DataOutputStream out = new DataOutputStream(
                    new BufferedOutputStream(Files.newOutputStream(temporary)))) {
                // Version 1 stored the seed and chunks, version 2 added respawn, and version 3 added time.
                // Version 4 also stores the water timer and queue after the chunks.
                out.writeInt(SAVE_MAGIC);
                out.writeInt(SAVE_VERSION);
                out.writeLong(seed);
                out.writeBoolean(hasSavedRespawnPosition);
                if (hasSavedRespawnPosition) {
                    out.writeFloat(savedRespawnPosition.x);
                    out.writeFloat(savedRespawnPosition.y);
                    out.writeFloat(savedRespawnPosition.z);
                }
                out.writeFloat(timeOfDay);
                out.writeInt(chunks.size());
                // Write each chunk at offset zero so one buffer can serve the entire save.
                byte[] blockBytes = new byte[Chunk.BLOCK_COUNT * Short.BYTES];
                ShortBuffer blockIds = ByteBuffer.wrap(blockBytes).order(ByteOrder.BIG_ENDIAN).asShortBuffer();
                for (Chunk chunk : chunks.values()) {
                    out.writeInt(chunk.chunkX());
                    out.writeInt(chunk.chunkZ());
                    short[] data = chunk.rawBlocks();
                    out.writeInt(data.length);
                    blockIds.put(0, data);
                    out.write(blockBytes);
                }
                out.writeFloat(waterTickTimer);
                out.writeInt(scheduledWaterCells.size());
                for (long cell : scheduledWaterCells) {
                    out.writeLong(cell);
                }
            }
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            // Fail if the file system cannot replace the save in one atomic move.
            // Overwriting the old file directly could leave a partial save.
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            temporary = null;
            for (Chunk chunk : chunks.values()) {
                chunk.clearModified();
            }
            respawnPositionDirty = false;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to save world to " + worldFile, e);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException e) {
                    System.err.println("Failed to remove temporary save " + temporary + ": " + e.getMessage());
                }
            }
        }
    }

    // Return false only for a missing save so the caller can start a new world.
    // Reject unreadable, corrupt, or unsupported files to avoid overwriting them.
    private boolean load() {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(worldFile)))) {
            long fileSize = Files.size(worldFile);
            int magic = in.readInt();
            int version = in.readInt();
            if (magic != SAVE_MAGIC || version < 1 || version > SAVE_VERSION) {
                throw new IOException("Invalid save header or unsupported version: " + version);
            }

            long loadedSeed = in.readLong();
            boolean loadedRespawn = version >= 2 && in.readBoolean();
            Vector3f loadedPosition = new Vector3f();
            if (loadedRespawn) {
                loadedPosition.set(in.readFloat(), in.readFloat(), in.readFloat());
                if (!WorldBounds.containsPlayerPosition(loadedPosition.x, loadedPosition.y, loadedPosition.z)) {
                    throw new IOException("Respawn position outside supported world bounds: " + loadedPosition);
                }
            }
            float loadedTime = version >= 3 ? in.readFloat() : DEFAULT_TIME_OF_DAY;
            if (!(loadedTime >= 0.0f && loadedTime < 1.0f)) {
                throw new IOException("Invalid world time");
            }

            int count = in.readInt();
            // Reject a chunk count that cannot fit in this file.
            // Each chunk needs 12 bytes for X, Z, and block count, plus the block IDs.
            if (count < 0 || count > fileSize / (12L + Chunk.BLOCK_COUNT * Short.BYTES)) {
                throw new IOException("Invalid chunk count: " + count);
            }
            Map<ChunkPos, Chunk> loadedChunks = new HashMap<>();
            byte[] blockBytes = new byte[Chunk.BLOCK_COUNT * Short.BYTES];
            ShortBuffer blockIds = ByteBuffer.wrap(blockBytes).order(ByteOrder.BIG_ENDIAN).asShortBuffer();
            for (int i = 0; i < count; i++) {
                int chunkX = in.readInt();
                int chunkZ = in.readInt();
                if (!WorldBounds.containsChunk(chunkX, chunkZ)) {
                    throw new IOException("Chunk outside supported world bounds: " + chunkX + ", " + chunkZ);
                }
                int length = in.readInt();
                if (length != Chunk.BLOCK_COUNT) {
                    throw new IOException("Invalid chunk size: " + length);
                }
                // Reject a short record before decoding so no bytes carry over from the last chunk.
                in.readFully(blockBytes);
                Chunk chunk = new Chunk(chunkX, chunkZ);
                short[] data = chunk.rawBlocks();
                blockIds.get(0, data);
                for (short id : data) {
                    if (BlockType.byId(id).id() != id) {
                        throw new IOException("Unknown block ID: " + id);
                    }
                }
                if (loadedChunks.putIfAbsent(chunk.pos(), chunk) != null) {
                    throw new IOException("Duplicate chunk: " + chunk.pos());
                }
            }

            LinkedHashSet<Long> loadedWater = new LinkedHashSet<>();
            float loadedWaterTimer = 0.0f;
            if (version >= 4) {
                loadedWaterTimer = in.readFloat();
                if (!Float.isFinite(loadedWaterTimer) || loadedWaterTimer < 0.0f) {
                    throw new IOException("Invalid water tick timer");
                }
                int waterCount = in.readInt();
                if (waterCount < 0 || waterCount > fileSize / Long.BYTES) {
                    throw new IOException("Invalid water queue size: " + waterCount);
                }
                for (int i = 0; i < waterCount; i++) {
                    long cell = in.readLong();
                    if (!WorldBounds.containsCell(unpackWaterX(cell), unpackWaterY(cell), unpackWaterZ(cell))) {
                        throw new IOException("Water cell outside supported world bounds");
                    }
                    loadedWater.add(cell);
                }
            }
            if (in.read() != -1) {
                throw new IOException("Unexpected data after world save");
            }

            // Update the live world only after the entire file passes validation.
            // Restore every chunk before rebuilding lighting across their borders.
            seed = loadedSeed;
            terrainGenerator = new TerrainGenerator(seed, 62);
            savedRespawnPosition.set(loadedPosition);
            hasSavedRespawnPosition = loadedRespawn;
            respawnPositionDirty = false;
            timeOfDay = loadedTime;
            chunks.clear();
            chunks.putAll(loadedChunks);
            scheduledWaterCells.clear();
            scheduledWaterCells.addAll(loadedWater);
            waterTickTimer = loadedWaterTimer;
            lightEngine.onWorldLoaded(chunks.values());
            if (version < 4) {
                restoreLegacyWaterSimulation();
            }
            return true;
        } catch (NoSuchFileException e) {
            return false;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load world from " + worldFile, e);
        }
    }

    // Saves before version 4 lack a water queue.
    // Queue flowing water and sources with room to spread so most ocean cells can stay idle.
    private void restoreLegacyWaterSimulation() {
        for (Chunk chunk : chunks.values()) {
            for (int y = 0; y < GameConfig.CHUNK_HEIGHT; y++) {
                for (int z = 0; z < GameConfig.CHUNK_SIZE; z++) {
                    for (int x = 0; x < GameConfig.CHUNK_SIZE; x++) {
                        BlockType block = chunk.get(x, y, z);
                        if (!block.isWaterBlock()) {
                            continue;
                        }
                        int wx = chunk.worldMinX() + x;
                        int wz = chunk.worldMinZ() + z;
                        if (block.isFlowingWater()
                                || canWaterFlowInto(peekBlock(wx, y - 1, wz), 7)
                                || canWaterFlowInto(peekBlock(wx + 1, y, wz), 7)
                                || canWaterFlowInto(peekBlock(wx - 1, y, wz), 7)
                                || canWaterFlowInto(peekBlock(wx, y, wz + 1), 7)
                                || canWaterFlowInto(peekBlock(wx, y, wz - 1), 7)) {
                            scheduleWaterCell(wx, y, wz);
                        }
                    }
                }
            }
        }
    }

    private void clearSavedRespawnPosition() {
        savedRespawnPosition.zero();
        hasSavedRespawnPosition = false;
        respawnPositionDirty = false;
    }

    // Use floor division so negative world coordinates map to the chunk containing them.
    static int chunkCoord(int worldCoord) {
        return Math.floorDiv(worldCoord, GameConfig.CHUNK_SIZE);
    }

    // Subtract the chunk origin to get a local coordinate from 0 through CHUNK_SIZE minus one.
    static int localCoord(int worldCoord, int chunkCoord) {
        return worldCoord - chunkCoord * GameConfig.CHUNK_SIZE;
    }

    // Correct the cast for negative fractions so the ray starts in the cell containing its origin.
    private int fastFloor(float value) {
        int i = (int) value;
        return value < i ? i - 1 : i;
    }
}
