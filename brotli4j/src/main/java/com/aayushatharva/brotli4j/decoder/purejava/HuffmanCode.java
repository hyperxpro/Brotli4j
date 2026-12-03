/*
 *    Copyright (c) 2020-2026, Aayush Atharva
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
package com.aayushatharva.brotli4j.decoder.purejava;

import java.io.IOException;

/**
 * A canonical prefix code (RFC 7932 section 3.2).
 *
 * <p>Codes of up to {@value #ROOT_BITS} bits are decoded with a single table
 * lookup; longer codes fall back to bit-by-bit canonical decoding.
 */
final class HuffmanCode {
    static final int MAX_LENGTH = 15;
    private static final int ROOT_BITS = 8;
    private static final int ROOT_SIZE = 1 << ROOT_BITS;

    /** Symbol of a zero-length code, or -1. */
    private final int singleSymbol;
    /** Entries are {@code symbol << 4 | length}, or -1 for prefixes of longer codes. */
    private final int[] root;
    private final int[] count;
    private final int[] sortedSymbols;

    private HuffmanCode(int singleSymbol, int[] root, int[] count, int[] sortedSymbols) {
        this.singleSymbol = singleSymbol;
        this.root = root;
        this.count = count;
        this.sortedSymbols = sortedSymbols;
    }

    /** A code with a single symbol, which takes no bits to encode. */
    static HuffmanCode single(int symbol) {
        return new HuffmanCode(symbol, null, null, null);
    }

    /**
     * Builds a code from code lengths. The caller must have checked that the
     * lengths form a complete code, or that exactly one length is non-zero.
     */
    static HuffmanCode build(int[] lengths, int alphabetSize) {
        int[] count = new int[MAX_LENGTH + 1];
        int used = 0;
        int lastSymbol = 0;
        for (int symbol = 0; symbol < alphabetSize; symbol++) {
            if (lengths[symbol] != 0) {
                count[lengths[symbol]]++;
                used++;
                lastSymbol = symbol;
            }
        }
        if (used == 1) {
            return single(lastSymbol);
        }

        int[] offsets = new int[MAX_LENGTH + 2];
        for (int len = 1; len <= MAX_LENGTH; len++) {
            offsets[len + 1] = offsets[len] + count[len];
        }
        int[] sorted = new int[used];
        for (int symbol = 0; symbol < alphabetSize; symbol++) {
            int len = lengths[symbol];
            if (len != 0) {
                sorted[offsets[len]++] = symbol;
            }
        }

        int[] root = new int[ROOT_SIZE];
        java.util.Arrays.fill(root, -1);
        int code = 0;
        int index = 0;
        for (int len = 1; len <= ROOT_BITS; len++) {
            for (int i = 0; i < count[len]; i++) {
                int reversed = Integer.reverse(code) >>> (32 - len);
                int entry = (sorted[index++] << 4) | len;
                for (int j = reversed; j < ROOT_SIZE; j += 1 << len) {
                    root[j] = entry;
                }
                code++;
            }
            code <<= 1;
        }
        return new HuffmanCode(-1, root, count, sorted);
    }

    int read(BitReader br) throws IOException {
        if (singleSymbol >= 0) {
            return singleSymbol;
        }
        br.fill(MAX_LENGTH);
        int bits = br.peek();
        int entry = root[bits & (ROOT_SIZE - 1)];
        if (entry >= 0) {
            br.skip(entry & 0xF);
            return entry >>> 4;
        }
        // Canonical decoding, one bit at a time.
        int code = 0;
        int first = 0;
        int index = 0;
        for (int len = 1; len <= MAX_LENGTH; len++) {
            code |= (bits >>> (len - 1)) & 1;
            int c = count[len];
            if (code - first < c) {
                br.skip(len);
                return sortedSymbols[index + code - first];
            }
            index += c;
            first = (first + c) << 1;
            code <<= 1;
        }
        throw new IOException("Invalid brotli stream: bad prefix code");
    }
}
