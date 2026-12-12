package com.minecraftin.clone.world;

import com.minecraftin.clone.config.GameConfig;
import java.util.Arrays;

// A chunk stores blocks and light and tracks when it needs a new mesh or a save.
// The World class handles changes that affect more than one chunk.
public final class Chunk {
    static final int BLOCK_COUNT = GameConfig.CHUNK_SIZE * GameConfig.CHUNK_HEIGHT * GameConfig.CHUNK_SIZE;
    public static final int ARRAY_PAYLOAD_BYTES = BLOCK_COUNT * (Short.BYTES + Byte.BYTES);

    private final int chunkX;

    private final int chunkZ;

    // Reuse a stable value key when looking up this chunk in renderer maps.
    private final ChunkPos pos;

    // The save format stores blocks in rows along X, then advances Z and finally Y.
    private final short[] blocks;

    // Each byte stores sky light in the low four bits and block light in the high four.
    // Loading a world rebuilds both light levels from its blocks.
    private final byte[] light;

    // Rebuild the mesh when blocks or light samples from nearby cells change.
    private boolean meshDirty = true;

    // Block edits, including water flow, stay marked as unsaved until a save succeeds.
    private boolean modified;

    // Start with an empty, unlit chunk only after checking its coordinates.
    public Chunk(int chunkX, int chunkZ) {
        WorldBounds.requireChunk(chunkX, chunkZ);
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.pos = new ChunkPos(chunkX, chunkZ);
        this.blocks = new short[BLOCK_COUNT];
        Arrays.fill(this.blocks, (short) BlockType.AIR.id());
        this.light = new byte[BLOCK_COUNT];
    }

    public int chunkX() {
        return chunkX;
    }

    public int chunkZ() {
        return chunkZ;
    }

    public ChunkPos pos() {
        return pos;
    }

    public int worldMinX() {
        return chunkX * GameConfig.CHUNK_SIZE;
    }

    public int worldMinZ() {
        return chunkZ * GameConfig.CHUNK_SIZE;
    }

    // Loading and saving use the live array of block IDs.
    // Direct writes skip change tracking, lighting updates, and water scheduling.
    // Use World.setBlock() for edits during play.
    public short[] rawBlocks() {
        return blocks;
    }

    // Return AIR for local coordinates outside this chunk.
    public BlockType get(int localX, int y, int localZ) {
        if (!inBounds(localX, y, localZ)) {
            return BlockType.AIR;
        }
        return BlockType.byId(blocks[index(localX, y, localZ)]);
    }

    // Ignore writes outside the chunk and writes that leave the block unchanged.
    // A new block ID marks the chunk for a mesh rebuild and a save.
    public void set(int localX, int y, int localZ, BlockType type) {
        if (!inBounds(localX, y, localZ)) {
            return;
        }

        int index = index(localX, y, localZ);
        short old = blocks[index];
        short now = (short) type.id();

        if (old == now) {
            return;
        }

        blocks[index] = now;

        meshDirty = true;
        modified = true;
    }

    // Write a block ID during bulk setup and leave lighting and change tracking to the caller.
    public void setRaw(int localX, int y, int localZ, short blockId) {
        if (!inBounds(localX, y, localZ)) {
            return;
        }
        blocks[index(localX, y, localZ)] = blockId;
    }

    // Return zero for sky light outside this chunk and let the caller handle neighboring chunks.
    public int skyLight(int localX, int y, int localZ) {
        if (!inBounds(localX, y, localZ)) {
            return 0;
        }
        return unpackSky(light[index(localX, y, localZ)]);
    }

    // Change only the sky light and tell LightEngine whether any meshes may need rebuilding.
    public boolean setSkyLight(int localX, int y, int localZ, int value) {
        if (!inBounds(localX, y, localZ)) {
            return false;
        }
        int index = index(localX, y, localZ);
        checkLightLevel(value);
        if (unpackSky(light[index]) == value) {
            return false;
        }
        light[index] = (byte) ((light[index] & 0xf0) | value);
        return true;
    }

    // Return zero for block light outside this chunk.
    public int blockLight(int localX, int y, int localZ) {
        if (!inBounds(localX, y, localZ)) {
            return 0;
        }
        return unpackBlock(light[index(localX, y, localZ)]);
    }

    // Change only the block light and tell LightEngine whether any meshes may need rebuilding.
    public boolean setBlockLight(int localX, int y, int localZ, int value) {
        if (!inBounds(localX, y, localZ)) {
            return false;
        }
        int index = index(localX, y, localZ);
        checkLightLevel(value);
        if (unpackBlock(light[index]) == value) {
            return false;
        }
        light[index] = (byte) ((light[index] & 0x0f) | (value << 4));
        return true;
    }

    static int unpackSky(byte light) {
        return light & 0x0f;
    }

    static int unpackBlock(byte light) {
        return (light & 0xff) >>> 4;
    }

    private static void checkLightLevel(int value) {
        if (value < 0 || value > LightEngine.MAX_LIGHT) {
            throw new IllegalArgumentException("Invalid light level: " + value);
        }
    }

    // Copy a row along X so mesh workers can read the data without sharing live arrays.
    void copyRow(int x, int y, int z, int length, short[] blocksOut, byte[] lightOut, int offset) {
        int start = index(x, y, z);
        System.arraycopy(blocks, start, blocksOut, offset, length);
        System.arraycopy(light, start, lightOut, offset, length);
    }

    // Return true when the renderer needs a fresh snapshot of the blocks and lighting.
    // A false result can mean a new mesh is still being built while the GPU draws the old one.
    public boolean isMeshDirty() {
        return meshDirty;
    }

    // Request a new snapshot even for a lighting change that leaves the saved block data untouched.
    public void markMeshDirty() {
        meshDirty = true;
    }

    // The renderer clears this flag after taking a snapshot, before sending it to a worker.
    // Any later change can then flag that snapshot as outdated before upload.
    public void clearMeshDirty() {
        meshDirty = false;
    }

    // Report unsaved block edits independently of whether the renderer needs a new mesh.
    public boolean isModified() {
        return modified;
    }

    // Clear the record of pending block edits without changing the state of the mesh.
    public void clearModified() {
        modified = false;
    }

    // Store X positions next to each other so the renderer can copy an entire row at once.
    private int index(int localX, int y, int localZ) {
        return (y * GameConfig.CHUNK_SIZE + localZ) * GameConfig.CHUNK_SIZE + localX;
    }

    // Check local coordinates before indexing so an out-of-range X cannot spill into the next row.
    private boolean inBounds(int localX, int y, int localZ) {
        return localX >= 0
                && localX < GameConfig.CHUNK_SIZE
                && y >= 0
                && y < GameConfig.CHUNK_HEIGHT
                && localZ >= 0
                && localZ < GameConfig.CHUNK_SIZE;
    }
}
