/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.benchmark;

import java.io.IOException;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FilterDirectory;
import org.apache.lucene.store.FilterIndexInput;
import org.apache.lucene.store.IOContext;
import org.apache.lucene.store.IndexInput;

/**
 * Count distinct file blocks touched by a query sweep. Only the single-threaded
 * reference searcher uses these wrappers, outside of JMH's measurement.
 */
final class ReadFootprint extends FilterDirectory {
    private final Map<String, Blocks> files = new HashMap<>();
    private final int blockSize;

    ReadFootprint(Directory source, int blockSize) {
        super(source);
        this.blockSize = blockSize;
    }

    @Override
    public IndexInput openInput(String name, IOContext context) throws IOException {
        IndexInput input = super.openInput(name, context);
        // Inline payloads bypass the directory block cache.
        if (input.length() <= blockSize) {
            return input;
        }
        Blocks blocks = files.computeIfAbsent(name, key -> new Blocks(input.length(), blockSize, new BitSet()));
        return new TracedInput(input, blocks, 0);
    }

    long readAndReset() {
        long total = 0;
        for (Blocks file : files.values()) {
            total += file.bytes();
            file.seen.clear();
        }
        return total;
    }

    private record Blocks(long size, int width, BitSet seen) {
        void mark(long offset, int bytes) {
            if (bytes > 0) {
                int first = Math.toIntExact(offset / width);
                int last = Math.toIntExact((offset + bytes - 1) / width);
                seen.set(first, last + 1);
            }
        }

        long bytes() {
            long sum = (long) seen.cardinality() * width;
            long tail = size % width;
            if (tail > 0 && seen.get(Math.toIntExact(size / width))) {
                sum -= width - tail;
            }
            return sum;
        }
    }

    private static final class TracedInput extends FilterIndexInput {
        private final Blocks blocks;
        private final long start;

        TracedInput(IndexInput input, Blocks blocks, long start) {
            super(input.toString(), input);
            this.blocks = blocks;
            this.start = start;
        }

        @Override
        public IndexInput clone() {
            return new TracedInput(in.clone(), blocks, start);
        }

        @Override
        public IndexInput slice(String description, long offset, long length) throws IOException {
            return new TracedInput(in.slice(description, offset, length), blocks, start + offset);
        }

        @Override
        public byte readByte() throws IOException {
            blocks.mark(start + in.getFilePointer(), 1);
            return in.readByte();
        }

        @Override
        public void readBytes(byte[] target, int offset, int length) throws IOException {
            blocks.mark(start + in.getFilePointer(), length);
            in.readBytes(target, offset, length);
        }

        @Override
        public void readFloats(float[] target, int offset, int length) throws IOException {
            blocks.mark(start + in.getFilePointer(), Math.multiplyExact(length, Float.BYTES));
            in.readFloats(target, offset, length);
        }
    }
}
