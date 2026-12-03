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

import java.util.Arrays;

/**
 * A prefix code built from symbol frequencies, and its serialization
 * (RFC 7932 sections 3.2 to 3.5).
 */
final class PrefixCode {
    private static final int CODE_LENGTH_CODES = 18;
    private static final int MAX_CODE_LENGTH_CODE_LENGTH = 5;
    /** Static code for code length code lengths 0..5: bit pattern (written LSB first) and length. */
    private static final int[] CODE_LENGTH_CODE_LENGTH_BITS = {0, 7, 3, 2, 1, 15};
    private static final int[] CODE_LENGTH_CODE_LENGTH_SIZE = {2, 4, 3, 2, 2, 4};

    /** Code length for each symbol. */
    final int[] lengths;
    /** Code for each symbol, bit-reversed so it can be written LSB first. */
    final int[] codes;

    private PrefixCode(int[] lengths) {
        this.lengths = lengths;
        this.codes = canonicalCodes(lengths);
    }

    void writeSymbol(BitWriter writer, int symbol) {
        writer.writeBits(lengths[symbol], codes[symbol]);
    }

    /**
     * Builds a prefix code for the histogram and writes its description.
     *
     * @param histogram     symbol frequencies
     * @param alphabetSize  the alphabet size the decoder will assume
     */
    static PrefixCode buildAndWrite(BitWriter writer, int[] histogram, int alphabetSize) {
        int used = 0;
        int[] symbols = new int[4];
        for (int s = 0; s < alphabetSize; s++) {
            if (histogram[s] != 0) {
                if (used < 4) {
                    symbols[used] = s;
                }
                used++;
            }
        }
        if (used <= 1) {
            // A single symbol (or none, if the code is never used) takes zero bits.
            writeSimple(writer, alphabetSize, new int[]{symbols[0]}, false);
            return new PrefixCode(new int[alphabetSize]);
        }
        int[] lengths = buildLengths(histogram, alphabetSize, HuffmanCode.MAX_LENGTH);
        if (used <= 4) {
            int[] ordered = Arrays.copyOf(symbols, used);
            // Shorter codes first; the decoder assigns lengths by position.
            sortByLength(ordered, lengths);
            boolean treeSelect = used == 4 && lengths[ordered[0]] == 1;
            writeSimple(writer, alphabetSize, ordered, treeSelect);
        } else {
            writeComplex(writer, lengths, alphabetSize);
        }
        return new PrefixCode(lengths);
    }

    private static void sortByLength(int[] symbols, int[] lengths) {
        for (int i = 1; i < symbols.length; i++) {
            for (int j = i; j > 0 && lengths[symbols[j]] < lengths[symbols[j - 1]]; j--) {
                int t = symbols[j];
                symbols[j] = symbols[j - 1];
                symbols[j - 1] = t;
            }
        }
    }

    private static void writeSimple(BitWriter writer, int alphabetSize, int[] symbols, boolean treeSelect) {
        int symbolBits = 32 - Integer.numberOfLeadingZeros(alphabetSize - 1);
        writer.writeBits(2, 1); // HSKIP = 1: simple prefix code
        writer.writeBits(2, symbols.length - 1);
        for (int symbol : symbols) {
            writer.writeBits(symbolBits, symbol);
        }
        if (symbols.length == 4) {
            writer.writeBits(1, treeSelect ? 1 : 0);
        }
    }

    private static void writeComplex(BitWriter writer, int[] lengths, int alphabetSize) {
        // Run-length encode the code lengths with symbols 0..15, 16 (repeat
        // previous non-zero length) and 17 (repeat zero). Consecutive repeat
        // codes of the same kind would combine in the decoder, so long runs
        // are split with a literal length.
        int last = alphabetSize - 1;
        while (lengths[last] == 0) {
            last--;
        }
        int[] tokens = new int[2 * (last + 1)];
        int[] extras = new int[tokens.length];
        int numTokens = 0;
        int previous = 8;
        int i = 0;
        while (i <= last) {
            int len = lengths[i];
            int run = 1;
            while (i + run <= last && lengths[i + run] == len) {
                run++;
            }
            i += run;
            if (len == 0) {
                while (run > 0) {
                    if (run >= 3) {
                        int r = Math.min(run, 10);
                        tokens[numTokens] = 17;
                        extras[numTokens++] = r - 3;
                        run -= r;
                        if (run > 0) {
                            tokens[numTokens++] = 0;
                            run--;
                        }
                    } else {
                        tokens[numTokens++] = 0;
                        run--;
                    }
                }
            } else {
                if (len != previous) {
                    tokens[numTokens++] = len;
                    previous = len;
                    run--;
                }
                while (run > 0) {
                    if (run >= 3) {
                        int r = Math.min(run, 6);
                        tokens[numTokens] = 16;
                        extras[numTokens++] = r - 3;
                        run -= r;
                        if (run > 0) {
                            tokens[numTokens++] = len;
                            run--;
                        }
                    } else {
                        tokens[numTokens++] = len;
                        run--;
                    }
                }
            }
        }

        int[] histogram = new int[CODE_LENGTH_CODES];
        for (int t = 0; t < numTokens; t++) {
            histogram[tokens[t]]++;
        }
        int used = 0;
        int single = 0;
        for (int s = 0; s < CODE_LENGTH_CODES; s++) {
            if (histogram[s] != 0) {
                used++;
                single = s;
            }
        }
        int[] codeLengthLengths;
        if (used == 1) {
            codeLengthLengths = new int[CODE_LENGTH_CODES];
            codeLengthLengths[single] = 1; // Any non-zero value: a lone symbol takes zero bits.
        } else {
            codeLengthLengths = buildLengths(histogram, CODE_LENGTH_CODES, MAX_CODE_LENGTH_CODE_LENGTH);
        }

        int[] order = Tables.CODE_LENGTH_CODE_ORDER;
        int hskip = 0;
        if (codeLengthLengths[order[0]] == 0 && codeLengthLengths[order[1]] == 0) {
            hskip = codeLengthLengths[order[2]] == 0 ? 3 : 2;
        }
        writer.writeBits(2, hskip);
        int space = 32;
        for (int k = hskip; k < CODE_LENGTH_CODES; k++) {
            int v = codeLengthLengths[order[k]];
            writer.writeBits(CODE_LENGTH_CODE_LENGTH_SIZE[v], CODE_LENGTH_CODE_LENGTH_BITS[v]);
            if (v != 0) {
                space -= 32 >> v;
                if (used > 1 && space == 0) {
                    break; // The decoder stops reading here.
                }
            }
        }

        int[] codeLengthCodes = used == 1 ? new int[CODE_LENGTH_CODES] : canonicalCodes(codeLengthLengths);
        int[] codeLengthSizes = used == 1 ? new int[CODE_LENGTH_CODES] : codeLengthLengths;
        for (int t = 0; t < numTokens; t++) {
            int token = tokens[t];
            writer.writeBits(codeLengthSizes[token], codeLengthCodes[token]);
            if (token == 16) {
                writer.writeBits(2, extras[t]);
            } else if (token == 17) {
                writer.writeBits(3, extras[t]);
            }
        }
    }

    /** Assigns canonical codes, bit-reversed for LSB-first output. */
    private static int[] canonicalCodes(int[] lengths) {
        int[] count = new int[HuffmanCode.MAX_LENGTH + 1];
        for (int len : lengths) {
            count[len]++;
        }
        count[0] = 0;
        int[] next = new int[HuffmanCode.MAX_LENGTH + 2];
        int code = 0;
        for (int len = 1; len <= HuffmanCode.MAX_LENGTH; len++) {
            code = (code + count[len - 1]) << 1;
            next[len] = code;
        }
        int[] codes = new int[lengths.length];
        for (int s = 0; s < lengths.length; s++) {
            int len = lengths[s];
            if (len != 0) {
                codes[s] = Integer.reverse(next[len]++) >>> (32 - len);
            }
        }
        return codes;
    }

    /**
     * Huffman code lengths limited to {@code maxLength}. When the optimal code
     * is too deep, small counts are raised and the code is rebuilt.
     */
    static int[] buildLengths(int[] histogram, int alphabetSize, int maxLength) {
        int used = 0;
        for (int s = 0; s < alphabetSize; s++) {
            if (histogram[s] != 0) {
                used++;
            }
        }
        int[] lengths = new int[alphabetSize];
        if (used < 2) {
            return lengths;
        }
        int[] leafSymbols = new int[used];
        long[] leafWeights = new long[used];
        for (long minCount = 1; ; minCount *= 2) {
            int n = 0;
            for (int s = 0; s < alphabetSize; s++) {
                if (histogram[s] != 0) {
                    leafSymbols[n] = s;
                    leafWeights[n++] = Math.max(histogram[s], minCount);
                }
            }
            sortLeaves(leafSymbols, leafWeights);
            // Two-queue Huffman construction; nodes 0..used-1 are leaves.
            long[] weight = new long[2 * used - 1];
            int[] parent = new int[2 * used - 1];
            System.arraycopy(leafWeights, 0, weight, 0, used);
            int leaf = 0;
            int nextInternal = used;
            int internal = used;
            for (; nextInternal < 2 * used - 1; nextInternal++) {
                int a = (leaf < used && (internal >= nextInternal || weight[leaf] <= weight[internal]))
                        ? leaf++ : internal++;
                int b = (leaf < used && (internal >= nextInternal || weight[leaf] <= weight[internal]))
                        ? leaf++ : internal++;
                weight[nextInternal] = weight[a] + weight[b];
                parent[a] = nextInternal;
                parent[b] = nextInternal;
            }
            int[] depth = new int[2 * used - 1];
            int maxDepth = 0;
            for (int node = 2 * used - 3; node >= 0; node--) {
                depth[node] = depth[parent[node]] + 1;
                if (node < used) {
                    maxDepth = Math.max(maxDepth, depth[node]);
                }
            }
            if (maxDepth <= maxLength) {
                for (int k = 0; k < used; k++) {
                    lengths[leafSymbols[k]] = depth[k];
                }
                return lengths;
            }
        }
    }

    private static void sortLeaves(int[] symbols, long[] weights) {
        Integer[] order = new Integer[symbols.length];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        final long[] w = weights.clone();
        final int[] s = symbols.clone();
        Arrays.sort(order, (x, y) -> w[x] != w[y] ? Long.compare(w[x], w[y]) : Integer.compare(s[x], s[y]));
        for (int i = 0; i < order.length; i++) {
            symbols[i] = s[order[i]];
            weights[i] = w[order[i]];
        }
    }
}
