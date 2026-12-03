/*
 *    Copyright (c) 2026, Andreas Røsdal
 *
 *    Brotli4j licenses this file to you under the
 *    Apache License, Version 2.0 (the "License");
 *    you may not use this file except in compliance with the License.
 *    You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS,
 *    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *    See the License for the specific language governing permissions and
 *    limitations under the License.
 */
package com.aayushatharva.brotli4j.purejava;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * Writes bits least-significant first, as described in RFC 7932 section 2.
 */
final class BitWriter {
    private byte[] buffer;
    private int length;
    /** Pending bits, fewer than 8. */
    private long accumulator;
    private int bitCount;

    BitWriter(int initialCapacity) {
        buffer = new byte[Math.max(16, initialCapacity)];
    }

    /** Returns a new writer that starts with this writer's pending (incomplete byte) bits. */
    BitWriter forkPending(int initialCapacity) {
        BitWriter writer = new BitWriter(initialCapacity);
        writer.accumulator = accumulator;
        writer.bitCount = bitCount;
        return writer;
    }

    /** Writes the {@code n} low bits of {@code value}, 0 &lt;= n &lt;= 32. */
    void writeBits(int n, long value) {
        if (n == 0) {
            return;
        }
        accumulator |= (value & ((1L << n) - 1)) << bitCount;
        bitCount += n;
        while (bitCount >= 8) {
            put((byte) accumulator);
            accumulator >>>= 8;
            bitCount -= 8;
        }
    }

    /** Pads with zero bits to the next byte boundary. */
    void alignToByte() {
        if (bitCount > 0) {
            put((byte) accumulator);
            accumulator = 0;
            bitCount = 0;
        }
    }

    /** Writes whole bytes; the writer must be byte aligned. */
    void writeBytes(byte[] data, int offset, int count) {
        if (bitCount != 0) {
            throw new IllegalStateException("not byte aligned");
        }
        ensureCapacity(count);
        System.arraycopy(data, offset, buffer, length, count);
        length += count;
    }

    /** Writes all bits written to {@code other}, which must have started empty. */
    void append(BitWriter other) {
        for (int i = 0; i < other.length; i++) {
            writeBits(8, other.buffer[i] & 0xFF);
        }
        writeBits(other.bitCount, other.accumulator);
    }

    long bitLength() {
        return length * 8L + bitCount;
    }

    /** Writes the complete bytes to {@code out} and keeps the pending bits. */
    void flushBytes(OutputStream out) throws IOException {
        out.write(buffer, 0, length);
        length = 0;
    }

    private void put(byte b) {
        if (length == buffer.length) {
            ensureCapacity(1);
        }
        buffer[length++] = b;
    }

    private void ensureCapacity(int extra) {
        if (buffer.length - length < extra) {
            long newSize = Math.max((long) buffer.length * 2, (long) length + extra);
            if (newSize > Integer.MAX_VALUE - 8) {
                throw new OutOfMemoryError("output too large");
            }
            buffer = Arrays.copyOf(buffer, (int) newSize);
        }
    }
}
