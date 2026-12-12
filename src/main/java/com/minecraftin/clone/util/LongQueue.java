package com.minecraftin.clone.util;

import java.util.NoSuchElementException;

// Store lighting updates in arrival order using a single array of primitive long values.
public final class LongQueue {

    private long[] data;
    // Read from head and write at tail, wrapping each index back to zero at the end of the array.
    private int head;
    private int tail;
    private int size;

    public LongQueue(int initialCapacity) {
        data = new long[Math.max(16, initialCapacity)];
    }

    public boolean isEmpty() {
        return size == 0;
    }

    // Reuse space freed by earlier reads and grow the array only when all slots are full.
    public void add(long value) {
        if (size == data.length) {
            grow();
        }
        data[tail] = value;
        tail++;
        if (tail == data.length) {
            tail = 0;
        }
        size++;
    }

    // Remove the oldest value or throw NoSuchElementException if the queue is empty.
    public long poll() {
        if (isEmpty()) {
            throw new NoSuchElementException("Queue is empty");
        }
        long value = data[head];
        head++;
        if (head == data.length) {
            head = 0;
        }
        size--;
        return value;
    }

    // Forget all queued updates while keeping the array for the next lighting pass.
    public void clear() {
        head = 0;
        tail = 0;
        size = 0;
    }

    // Copy the oldest entries first, then copy any entries that wrapped back to the start.
    // The new array holds the same queue in a single stretch starting at index zero.
    private void grow() {
        long[] next = new long[data.length * 2];
        int first = Math.min(size, data.length - head);
        System.arraycopy(data, head, next, 0, first);
        System.arraycopy(data, 0, next, first, size - first);
        data = next;
        head = 0;
        tail = size;
    }
}
