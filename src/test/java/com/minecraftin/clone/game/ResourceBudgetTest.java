package com.minecraftin.clone.game;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

// This test checks the memory estimate for chunks and the limits that trigger a warning.
final class ResourceBudgetTest {
    // Raise chunk count, heap usage and save time to their warning thresholds one at a time.
    @Test
    void prototypeBudgetAccountsForPayloadAndWarnsOnAnyResource() {
        assertEquals(96 * 1024, ResourceBudget.CHUNK_PAYLOAD_BYTES);
        assertEquals(192 * 1024 * 1024, ResourceBudget.chunkPayloadBytes(2048));
        assertFalse(ResourceBudget.exceeded(529, 500, 2000, 100));
        assertTrue(ResourceBudget.exceeded(2048, 500, 2000, 100));
        assertTrue(ResourceBudget.exceeded(529, 1500, 2000, 100));
        assertTrue(ResourceBudget.exceeded(529, 500, 2000, 1000));
    }
}
