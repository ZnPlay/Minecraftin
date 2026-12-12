package com.minecraftin.clone.engine;

import static org.lwjgl.opengl.GL33C.*;

// Store vertices on the GPU and tell OpenGL how to read their attributes.
// Create, update, draw and close the mesh with its OpenGL context active.
public final class Mesh implements AutoCloseable {
    private final int vao;
    private final int vbo;
    private final int mode;
    private final int strideFloats;
    private int vertexCount;

    // Each attribute size counts the floats for one shader input, in location order.
    // Their sum is the stride, or the number of floats in one vertex.
    public Mesh(float[] vertices, int mode, int... attributeSizes) {
        if (attributeSizes.length == 0) {
            throw new IllegalArgumentException("attributeSizes must not be empty");
        }
        int stride = 0;
        for (int size : attributeSizes) {
            if (size < 1 || size > 4) {
                throw new IllegalArgumentException("attributeSizes must be between 1 and 4");
            }
            stride = Math.addExact(stride, size);
        }
        validateVertexLayout(vertices, stride);
        this.strideFloats = stride;
        this.mode = mode;

        try (ResourceScope resources = new ResourceScope()) {
            vao = glGenVertexArrays();
            resources.add(() -> glDeleteVertexArrays(vao));
            vbo = glGenBuffers();
            resources.add(() -> glDeleteBuffers(vbo));
            try {
                glBindVertexArray(vao);
                glBindBuffer(GL_ARRAY_BUFFER, vbo);
                glBufferData(GL_ARRAY_BUFFER, vertices, GL_DYNAMIC_DRAW);
                int offset = 0;
                for (int i = 0; i < attributeSizes.length; i++) {
                    glEnableVertexAttribArray(i);
                    glVertexAttribPointer(i, attributeSizes[i], GL_FLOAT, false,
                            strideFloats * Float.BYTES, (long) offset * Float.BYTES);
                    offset += attributeSizes[i];
                }
            } finally {
                glBindBuffer(GL_ARRAY_BUFFER, 0);
                glBindVertexArray(0);
            }
            vertexCount = vertices.length / strideFloats;
            resources.release();
        }
    }

    // Replace the vertex data using the original layout so OpenGL still reads each attribute correctly.
    public void update(float[] vertices) {
        validateVertexLayout(vertices, strideFloats);
        glBindBuffer(GL_ARRAY_BUFFER, vbo);
        try {
            glBufferData(GL_ARRAY_BUFFER, vertices, GL_DYNAMIC_DRAW);
            vertexCount = vertices.length / strideFloats;
        } finally {
            glBindBuffer(GL_ARRAY_BUFFER, 0);
        }
    }

    // Use the stored layout and drawing mode to draw all vertices in one call.
    public void draw() {
        if (vertexCount == 0) {
            return;
        }
        glBindVertexArray(vao);
        glDrawArrays(mode, 0, vertexCount);
        glBindVertexArray(0);
    }

    @Override
    public void close() {
        glDeleteBuffers(vbo);
        glDeleteVertexArrays(vao);
    }

    // Reject incomplete vertices before uploading any data to the GPU.
    private static void validateVertexLayout(float[] vertices, int stride) {
        if (vertices.length % stride != 0) {
            throw new IllegalArgumentException("vertices length must be divisible by stride");
        }
    }
}
