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
import java.util.Arrays;

/**
 * A canonical prefix code (RFC 7932 section 3.2), decoded with a two-level
 * lookup table: the first {@value #ROOT_BITS} bits index a root table, whose
 * entries either hold a symbol or point to a second-level table for longer
 * codes.
 */
final class HuffmanCode {
    static final int MAX_LENGTH = 15;
    private static final int ROOT_BITS = 8;
    private static final int ROOT_SIZE = 1 << ROOT_BITS;

    /**
     * Entries are {@code value << 4 | bits}. In the root table, {@code bits}
     * &lt;= {@value #ROOT_BITS} is a code length and {@code value} its symbol;
     * a larger {@code bits} links to a second-level table at offset
     * {@code value} with {@code bits - ROOT_BITS} index bits. Second-level
     * entries hold a symbol and its code length minus {@value #ROOT_BITS}.
     */
    private final int[] table;

    private HuffmanCode(int[] table) {
        this.table = table;
    }

    /** A code with a single symbol, which takes no bits to encode. */
    static HuffmanCode single(int symbol) {
        int[] table = new int[ROOT_SIZE];
        Arrays.fill(table, symbol << 4);
        return new HuffmanCode(table);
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

        // Canonical codes, bit-reversed so that they match the bit reader's order.
        int[] nextCode = new int[MAX_LENGTH + 1];
        int code = 0;
        for (int len = 1; len <= MAX_LENGTH; len++) {
            code = (code + count[len - 1]) << 1;
            nextCode[len] = code;
        }
        int[] reversed = new int[alphabetSize];
        int[] maxSubLength = new int[ROOT_SIZE];
        for (int symbol = 0; symbol < alphabetSize; symbol++) {
            int len = lengths[symbol];
            if (len != 0) {
                int r = Integer.reverse(nextCode[len]++) >>> (32 - len);
                reversed[symbol] = r;
                if (len > ROOT_BITS) {
                    int root = r & (ROOT_SIZE - 1);
                    maxSubLength[root] = Math.max(maxSubLength[root], len - ROOT_BITS);
                }
            }
        }

        int size = ROOT_SIZE;
        for (int root = 0; root < ROOT_SIZE; root++) {
            if (maxSubLength[root] != 0) {
                size += 1 << maxSubLength[root];
            }
        }
        int[] table = new int[size];
        int offset = ROOT_SIZE;
        for (int root = 0; root < ROOT_SIZE; root++) {
            if (maxSubLength[root] != 0) {
                table[root] = (offset << 4) | (ROOT_BITS + maxSubLength[root]);
                offset += 1 << maxSubLength[root];
            }
        }
        for (int symbol = 0; symbol < alphabetSize; symbol++) {
            int len = lengths[symbol];
            if (len == 0) {
                continue;
            }
            int r = reversed[symbol];
            if (len <= ROOT_BITS) {
                for (int j = r; j < ROOT_SIZE; j += 1 << len) {
                    table[j] = (symbol << 4) | len;
                }
            } else {
                int link = table[r & (ROOT_SIZE - 1)];
                int base = link >>> 4;
                int subSize = 1 << ((link & 0xF) - ROOT_BITS);
                int subLength = len - ROOT_BITS;
                for (int j = r >>> ROOT_BITS; j < subSize; j += 1 << subLength) {
                    table[base + j] = (symbol << 4) | subLength;
                }
            }
        }
        return new HuffmanCode(table);
    }

    int read(BitReader br) throws IOException {
        if (br.bitCount < MAX_LENGTH) {
            br.fill(MAX_LENGTH);
        }
        long bits = br.accumulator;
        int entry = table[(int) bits & (ROOT_SIZE - 1)];
        int n = entry & 0xF;
        if (n > ROOT_BITS) {
            entry = table[(entry >>> 4) + ((int) (bits >>> ROOT_BITS) & ((1 << (n - ROOT_BITS)) - 1))];
            n = ROOT_BITS + (entry & 0xF);
        }
        if (n > br.bitCount) {
            throw new IOException("Truncated brotli stream");
        }
        br.accumulator = bits >>> n;
        br.bitCount -= n;
        return entry >>> 4;
    }
}
