package com.minecraftin.clone.game;

import com.minecraftin.clone.world.Chunk;

// Warn the player about memory pressure or slow saves while allowing play to continue.
// Saving leaves explored chunks in memory.
final class ResourceBudget {
    static final int CHUNK_WARNING = 2048;
    static final double HEAP_WARNING_FRACTION = 0.75;
    static final double SAVE_WARNING_MILLIS = 1000.0;
    static final long CHUNK_PAYLOAD_BYTES = Chunk.ARRAY_PAYLOAD_BYTES;

    // Count only the bytes used for block IDs and lighting, excluding Java object overhead.
    static long chunkPayloadBytes(int chunks) {
        return Math.max(0L, chunks) * CHUNK_PAYLOAD_BYTES;
    }

    // Reaching any one limit triggers a warning, even when the other two values are low.
    static boolean exceeded(int chunks, long usedHeap, long maxHeap, double saveMillis) {
        return chunks >= CHUNK_WARNING || usedHeap >= maxHeap * HEAP_WARNING_FRACTION
                || saveMillis >= SAVE_WARNING_MILLIS;
    }

    private ResourceBudget() { }
}
