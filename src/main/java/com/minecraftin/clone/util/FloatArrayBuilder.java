package com.minecraftin.clone.util;

import java.util.Arrays;

// Build one flat array of vertex data so the renderer can send it to the graphics card in one batch.
public final class FloatArrayBuilder {

    private float[] data;

    private int size;

    public FloatArrayBuilder(int initialCapacity) {
        data = new float[Math.max(16, initialCapacity)];
    }

    // Append a 3D position for shapes that use a single color.
    public void add(float a, float b, float c) {
        ensure(size + 3);
        data[size++] = a;
        data[size++] = b;
        data[size++] = c;
    }

    // Store a world vertex in shader order with its position, texture coordinates and three light values.
    public void add(float a, float b, float c, float d, float e, float f, float g, float h) {
        ensure(size + 8);
        data[size++] = a;
        data[size++] = b;
        data[size++] = c;
        data[size++] = d;
        data[size++] = e;
        data[size++] = f;
        data[size++] = g;
        data[size++] = h;
    }

    // Store a HUD vertex in shader order with its screen position, color, opacity and texture coordinates.
    public void add(float a, float b, float c, float d, float e, float f, float g, float h, float i) {
        ensure(size + 9);
        data[size++] = a;
        data[size++] = b;
        data[size++] = c;
        data[size++] = d;
        data[size++] = e;
        data[size++] = f;
        data[size++] = g;
        data[size++] = h;
        data[size++] = i;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    // Copy only the filled part so reusing the builder cannot change the finished mesh.
    public float[] toArray() {
        return Arrays.copyOf(data, size);
    }

    // Reset the length while retaining capacity for the next mesh.
    public void clear() {
        size = 0;
    }

    // Double the array until the next vertex fits, which keeps repeated copying to a minimum.
    private void ensure(int needed) {
        if (needed <= data.length) {
            return;
        }

        int newCap = data.length;

        while (newCap < needed) {
            newCap *= 2;
        }

        data = Arrays.copyOf(data, newCap);
    }
}
