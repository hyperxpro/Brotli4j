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
import java.io.InputStream;

/**
 * Reads bits least-significant first, as described in RFC 7932 section 2.
 */
final class BitReader {
    private static final int BUFFER_SIZE = 8192;

    private final InputStream in;
    private final byte[] buffer;
    private int bufferPos;
    private int bufferLimit;
    private boolean eof;

    /** Bits that have been read from the input but not yet consumed (read directly by {@link HuffmanCode}). */
    long accumulator;
    int bitCount;

    BitReader(InputStream in) {
        this.in = in;
        this.buffer = new byte[BUFFER_SIZE];
    }

    BitReader(byte[] data, int offset, int length) {
        this.in = null;
        this.buffer = data;
        this.bufferPos = offset;
        this.bufferLimit = offset + length;
        this.eof = true;
    }

    private int nextByte() throws IOException {
        if (bufferPos == bufferLimit) {
            if (eof) {
                return -1;
            }
            int n;
            do {
                n = in.read(buffer, 0, buffer.length);
            } while (n == 0);
            if (n < 0) {
                eof = true;
                return -1;
            }
            bufferPos = 0;
            bufferLimit = n;
        }
        return buffer[bufferPos++] & 0xFF;
    }

    /**
     * Makes at least {@code n} bits (at most 56) available, unless the input
     * ends first. Reads ahead as far as the buffer allows.
     */
    void fill(int n) throws IOException {
        if (bitCount >= n) {
            return;
        }
        if (bitCount <= 32 && bufferLimit - bufferPos >= 4) {
            long word = (buffer[bufferPos] & 0xFF) | (buffer[bufferPos + 1] & 0xFF) << 8
                    | (buffer[bufferPos + 2] & 0xFF) << 16 | (long) (buffer[bufferPos + 3] & 0xFF) << 24;
            accumulator |= word << bitCount;
            bitCount += 32;
            bufferPos += 4;
        }
        while (bitCount <= 48) {
            if (bufferPos < bufferLimit) {
                accumulator |= ((long) (buffer[bufferPos++] & 0xFF)) << bitCount;
                bitCount += 8;
            } else if (bitCount >= n) {
                return;
            } else {
                int b = nextByte();
                if (b < 0) {
                    return;
                }
                accumulator |= ((long) b) << bitCount;
                bitCount += 8;
            }
        }
    }

    /** Returns the buffered bits without consuming them; call {@link #fill(int)} first. */
    int peek() {
        return (int) accumulator;
    }

    void skip(int n) throws IOException {
        if (n > bitCount) {
            throw new IOException("Truncated brotli stream");
        }
        accumulator >>>= n;
        bitCount -= n;
    }

    /** Reads {@code n} bits, 0 &lt;= n &lt;= 32. */
    int readBits(int n) throws IOException {
        if (bitCount < n) {
            fill(n);
        }
        if (n > bitCount) {
            throw new IOException("Truncated brotli stream");
        }
        int value = (int) (accumulator & ((1L << n) - 1));
        accumulator >>>= n;
        bitCount -= n;
        return value;
    }

    /** Skips to the next byte boundary; the skipped bits must be zero. */
    void alignToByte() throws IOException {
        int padding = bitCount & 7;
        if (padding != 0 && readBits(padding) != 0) {
            throw new IOException("Invalid brotli stream: non-zero padding bits");
        }
    }

    /** Returns true if input remains after the current position (byte aligned). */
    boolean hasRemainingInput() throws IOException {
        if (bitCount > 0) {
            return true;
        }
        if (bufferPos < bufferLimit) {
            return true;
        }
        if (eof) {
            return false;
        }
        int b = nextByte();
        if (b < 0) {
            return false;
        }
        bufferPos--;
        return true;
    }
}
