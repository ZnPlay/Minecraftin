package com.minecraftin.clone.world;

import org.joml.Vector3f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class WorldPersistenceTest {
    // Versions 1–4 encode a fixed number of 16-bit IDs per chunk.
    private static final int SAVED_BLOCK_COUNT = 16 * 128 * 16;

    @TempDir
    Path tempDir;

    private final List<World> sessions = new ArrayList<>();

    private World world(Path file, long seed) {
        World world = new World(file, seed);
        sessions.add(world);
        return world;
    }

    @AfterEach
    void closeSessions() {
        sessions.forEach(World::close);
    }

    @Test
    void roundTripPreservesBlocksSeedPositionAndTime() {
        Path file = tempDir.resolve("world.dat");
        World original = world(file, 123);
        original.initialize();
        original.setBlock(-1, 120, -17, BlockType.GLASS);
        original.setRespawnPosition(-0.5f, 121, -16.5f);
        original.update(2);
        original.save();
        assertFalse(original.hasPendingSave());

        original.close();
        World loaded = world(file, 456);
        loaded.initialize();
        assertEquals(123, loaded.seed());
        assertEquals(BlockType.GLASS, loaded.getBlock(-1, 120, -17));
        Vector3f position = new Vector3f();
        assertTrue(loaded.tryGetSavedRespawnPosition(position));
        assertEquals(new Vector3f(-0.5f, 121, -16.5f), position);
        assertEquals(original.timeOfDay(), loaded.timeOfDay());
        assertFalse(loaded.hasPendingSave());
    }

    @Test
    void multipleChunksKeepVersionFourShortOrderAndRecordBoundaries() throws Exception {
        Path file = tempDir.resolve("world.dat");
        World original = world(file, 123);
        original.initialize();
        Chunk west = original.getOrCreateChunk(-1, 0);
        Chunk east = original.getOrCreateChunk(1, 0);
        west.set(0, 0, 0, BlockType.GLASS);
        west.set(15, 127, 15, BlockType.RED_WOOL);
        east.set(0, 0, 0, BlockType.STONE);
        east.set(15, 127, 15, BlockType.BLUE_WOOL);
        original.save();

        // Read the wire format independently so matching mistakes in save and load cannot cancel.
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            assertEquals(0x4D434C4E, in.readInt());
            assertEquals(4, in.readInt());
            assertEquals(123, in.readLong());
            assertFalse(in.readBoolean());
            assertEquals(original.timeOfDay(), in.readFloat());
            assertEquals(2, in.readInt());
            for (int i = 0; i < 2; i++) {
                Chunk expected = original.getChunkIfLoaded(in.readInt(), in.readInt());
                assertNotNull(expected);
                assertEquals(SAVED_BLOCK_COUNT, in.readInt());
                short[] ids = new short[SAVED_BLOCK_COUNT];
                for (int j = 0; j < ids.length; j++) ids[j] = in.readShort();
                assertArrayEquals(expected.rawBlocks(), ids);
            }
            assertEquals(0.0f, in.readFloat());
            assertEquals(0, in.readInt());
            assertEquals(-1, in.read());
        }
        original.close();
        World loaded = world(file, 456);
        loaded.initialize();
        assertArrayEquals(west.rawBlocks(), loaded.getChunkIfLoaded(-1, 0).rawBlocks());
        assertArrayEquals(east.rawBlocks(), loaded.getChunkIfLoaded(1, 0).rawBlocks());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectsTruncatedOrUnknownLastIdWithoutApplyingEarlierChunks(boolean truncate) throws Exception {
        Path file = tempDir.resolve("world.dat");
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(file))) {
            out.writeInt(0x4D434C4E);
            out.writeInt(1);
            out.writeLong(123);
            out.writeInt(2);
            for (int x = 0; x < 2; x++) {
                out.writeInt(x);
                out.writeInt(0);
                out.writeInt(SAVED_BLOCK_COUNT);
                out.write(new byte[(SAVED_BLOCK_COUNT - 1) * Short.BYTES]);
                if (x == 0) out.writeShort(BlockType.GLASS.id());
                else if (truncate) out.writeByte(0);
                else out.writeShort(Short.MAX_VALUE);
            }
        }
        byte[] before = Files.readAllBytes(file);
        World loaded = world(file, 456);
        IllegalStateException failure = assertThrows(IllegalStateException.class, loaded::initialize);
        if (truncate) assertInstanceOf(EOFException.class, failure.getCause());
        else assertEquals("Unknown block ID: " + Short.MAX_VALUE, failure.getCause().getMessage());
        assertEquals(0, loaded.chunkCount());
        assertArrayEquals(before, Files.readAllBytes(file));
    }

    @Test
    void corruptExistingSaveIsRejectedWithoutReplacingIt() throws Exception {
        Path file = tempDir.resolve("world.dat");
        byte[] corrupt = {1, 2, 3};
        Files.write(file, corrupt);
        World world = world(file, 123);
        assertThrows(IllegalStateException.class, world::initialize);
        assertArrayEquals(corrupt, Files.readAllBytes(file));
        assertEquals(0, world.chunkCount());
    }

    @Test
    void negativeChunkCountIsRejected() throws Exception {
        Path file = tempDir.resolve("world.dat");
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(file))) {
            out.writeInt(0x4D434C4E);
            out.writeInt(1);
            out.writeLong(123);
            out.writeInt(-1);
        }
        assertThrows(IllegalStateException.class, () -> world(file, 123).initialize());
    }

    @ParameterizedTest
    @CsvFileSource(resources = "/save-v3-block-ids.csv", numLinesToSkip = 1)
    void preservesHistoricalBlockIds(short savedId, BlockType expectedBlock) {
        Chunk chunk = new Chunk(0, 0);
        chunk.set(0, 0, 0, expectedBlock);
        assertEquals(savedId, chunk.rawBlocks()[0]);
        chunk.setRaw(0, 0, 0, savedId);
        assertEquals(expectedBlock, chunk.get(0, 0, 0));
    }

    @Test
    void everyBlockRoundTripsThroughPersistedStorage() {
        Chunk chunk = new Chunk(0, 0);
        for (BlockType block : BlockType.values()) {
            chunk.set(0, 0, 0, block);
            assertEquals(block, chunk.get(0, 0, 0), block.name());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void readsLegacySaveVersions(int version) throws Exception {
        Path file = tempDir.resolve("world.dat");
        Chunk chunk = new Chunk(-1, 0);
        chunk.setRaw(15, 120, 8, (short) BlockType.TORCH.id());
        chunk.setRaw(8, 120, 8, (short) BlockType.WATER.id());
        chunk.setRaw(8, 119, 8, (short) BlockType.STONE.id());
        // Write legacy bytes directly so the current serializer cannot hide compatibility
        // regressions in the loader.
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(file))) {
            out.writeInt(0x4D434C4E);
            out.writeInt(version);
            out.writeLong(789);
            if (version >= 2) {
                out.writeBoolean(true);
                out.writeFloat(-0.5f);
                out.writeFloat(121);
                out.writeFloat(8.5f);
            }
            if (version >= 3) out.writeFloat(0.5f);
            out.writeInt(1);
            out.writeInt(-1);
            out.writeInt(0);
            out.writeInt(chunk.rawBlocks().length);
            for (short block : chunk.rawBlocks()) out.writeShort(block);
        }
        World loaded = world(file, 123);
        loaded.initialize();
        assertEquals(789, loaded.seed());
        assertEquals(BlockType.TORCH, loaded.getBlock(-1, 120, 8));
        assertEquals(14, loaded.blockLightAt(-1, 120, 8));
        assertEquals(version >= 2, loaded.tryGetSavedRespawnPosition(new Vector3f()));
        assertEquals(version >= 3 ? 0.5f : 0.03f, loaded.timeOfDay());
        loaded.update(0.25f);
        assertEquals(7, loaded.getBlock(-7, 120, 8).waterStrength());
    }

    @Test
    void failedSaveKeepsChangesPendingAndCleansTemporaryFiles() throws Exception {
        Path file = tempDir.resolve("world.dat");
        World world = world(file, 123);
        world.initialize();
        world.setBlock(8, 120, 8, BlockType.GLASS);
        // Use a nonempty directory as the target to force replacement failure without relying on
        // platform permission rules.
        Files.createDirectory(file);
        Files.writeString(file.resolve("keep.txt"), "existing data");
        assertThrows(IllegalStateException.class, world::save);
        assertTrue(world.hasPendingSave());
        assertEquals("existing data", Files.readString(file.resolve("keep.txt")));
        try (var files = Files.list(tempDir)) {
            assertEquals(0, files.filter(path -> path.getFileName().toString().endsWith(".tmp")).count());
        }
    }
}
