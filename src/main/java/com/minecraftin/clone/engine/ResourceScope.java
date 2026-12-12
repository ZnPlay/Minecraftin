package com.minecraftin.clone.engine;

import java.util.ArrayDeque;

// Track resources together so cleanup can still run if setup fails partway.
public final class ResourceScope implements AutoCloseable {
    private final ArrayDeque<AutoCloseable> resources = new ArrayDeque<>();

    // Register a resource for cleanup and return it for immediate use.
    public <T extends AutoCloseable> T add(T resource) {
        resources.push(resource);
        return resource;
    }

    // After setup succeeds, let the caller take over cleanup without closing any resources.
    public void release() {
        resources.clear();
    }

    // Close resources in reverse order and keep going if one fails.
    // Report the first failure and attach later failures as suppressed exceptions.
    @Override
    public void close() {
        Throwable failure = null;
        while (!resources.isEmpty()) {
            try {
                resources.pop().close();
            } catch (Throwable e) {
                if (failure == null) {
                    failure = e;
                } else if (failure != e) {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure instanceof RuntimeException exception) {
            throw exception;
        }
        if (failure != null) {
            throw new IllegalStateException("Failed to close resources", failure);
        }
    }
}
