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
 * Splits a sequence of symbols into blocks, each with a block type, so that
 * the symbols of each type can have their own prefix code (RFC 7932 section
 * 6). The approach follows the reference encoder: start from histograms of
 * samples spread over the sequence, assign each symbol to a histogram by
 * dynamic programming with a cost per switch, recompute the histograms from
 * the assignment and repeat, then merge similar types.
 */
final class BlockSplitter {
    /** Sequences shorter than this are not split. */
    private static final int MIN_LENGTH = 128;
    private static final int MAX_TYPES = 256;

    /** The type of each symbol. */
    final int[] types;
    final int numTypes;

    private BlockSplitter(int[] types, int numTypes) {
        this.types = types;
        this.numTypes = numTypes;
    }

    /** No split: all symbols have type 0. */
    static BlockSplitter single(int length) {
        return new BlockSplitter(new int[length], 1);
    }

    /**
     * Splits {@code symbols[0, length)}.
     *
     * @param alphabetSize        symbols are below this
     * @param symbolsPerHistogram initial number of symbols per histogram
     * @param maxHistograms       initial number of histograms at most
     * @param stride              symbols per sample when seeding the histograms
     * @param switchCost          estimated cost in bits of a block switch
     * @param iterations          rounds of assigning symbols to histograms, at most
     */
    static BlockSplitter split(int[] symbols, int length, int alphabetSize, int symbolsPerHistogram,
                               int maxHistograms, int stride, double switchCost, int iterations) {
        if (length < MIN_LENGTH) {
            return single(length);
        }
        int numHistograms = Math.min(length / symbolsPerHistogram + 1, maxHistograms);
        int[][] histograms = new int[numHistograms][alphabetSize];
        long seed = 7;
        stride = Math.min(stride, length - 1);
        // Seed each histogram with a sample from its part of the sequence.
        int blockLength = length / numHistograms;
        for (int h = 0; h < numHistograms; h++) {
            int pos = (int) ((long) length * h / numHistograms);
            if (h != 0) {
                seed = nextRandom(seed);
                pos += (int) (seed % blockLength);
            }
            pos = Math.min(pos, length - stride - 1);
            for (int k = 0; k < stride; k++) {
                histograms[h][symbols[pos + k]]++;
            }
        }
        // Add random samples to the histograms in turn.
        int samples = 2 * length / stride + 100;
        samples = (samples + numHistograms - 1) / numHistograms * numHistograms;
        for (int it = 0; it < samples; it++) {
            seed = nextRandom(seed);
            int pos = (int) (seed % (length - stride));
            int[] histogram = histograms[it % numHistograms];
            for (int k = 0; k < stride; k++) {
                histogram[symbols[pos + k]]++;
            }
        }

        int[] types = new int[length];
        int[] previous = null;
        for (int it = 0; it < iterations && numHistograms > 1; it++) {
            assign(symbols, length, histograms, numHistograms, alphabetSize, (float) switchCost, types);
            numHistograms = renumber(types, length);
            if (previous != null && Arrays.equals(types, previous)) {
                break; // The histograms would not change.
            }
            previous = previous == null ? types.clone() : copy(types, previous);
            histograms = new int[numHistograms][alphabetSize];
            for (int i = 0; i < length; i++) {
                histograms[types[i]][symbols[i]]++;
            }
        }
        if (numHistograms > 1) {
            numHistograms = merge(types, length, histograms, numHistograms, switchCost);
        }
        if (numHistograms > MAX_TYPES) {
            return single(length);
        }
        return new BlockSplitter(types, numHistograms);
    }

    private static long nextRandom(long seed) {
        return (seed * 16807) % 2147483647;
    }

    private static int[] copy(int[] from, int[] to) {
        System.arraycopy(from, 0, to, 0, from.length);
        return to;
    }

    /** Assigns each symbol the type that minimizes the total cost, switches included. */
    private static void assign(int[] symbols, int length, int[][] histograms, int n, int alphabetSize,
                               float switchCost, int[] types) {
        // costs[s * n + h]: bits to code symbol s with histogram h.
        float[] costs = new float[alphabetSize * n];
        for (int h = 0; h < n; h++) {
            long total = 0;
            for (int c : histograms[h]) {
                total += c;
            }
            double log2Total = log2(Math.max(total, 1));
            for (int s = 0; s < alphabetSize; s++) {
                int c = histograms[h][s];
                costs[s * n + h] = (float) (log2Total - (c == 0 ? -2 : log2(c)));
            }
        }
        float[] cost = new float[n];
        int words = (n + 63) >>> 6;
        long[] switched = new long[length * words];
        for (int i = 0; i < length; i++) {
            int offset = symbols[i] * n;
            float min = Float.MAX_VALUE;
            int best = 0;
            for (int h = 0; h < n; h++) {
                float c = cost[h] + costs[offset + h];
                cost[h] = c;
                if (c < min) {
                    min = c;
                    best = h;
                }
            }
            types[i] = best;
            float limit = i < 2000 ? switchCost * (0.77f + 0.07f * i / 2000) : switchCost;
            float clamp = min + limit;
            int base = i * words;
            for (int h = 0; h < n; h++) {
                float c = cost[h];
                if (c >= clamp) {
                    cost[h] = limit;
                    switched[base + (h >>> 6)] |= 1L << h;
                } else {
                    cost[h] = c - min;
                }
            }
        }
        // Trace back: stay in a type until switching to it was cheaper.
        int current = types[length - 1];
        for (int i = length - 2; i >= 0; i--) {
            if ((switched[(i + 1) * words + (current >>> 6)] & (1L << current)) != 0) {
                current = types[i];
            }
            types[i] = current;
        }
    }

    /** Renumbers the types in order of first use; returns the number of types. */
    private static int renumber(int[] types, int length) {
        int[] id = new int[MAX_TYPES * 4];
        Arrays.fill(id, -1);
        int next = 0;
        for (int i = 0; i < length; i++) {
            int t = types[i];
            if (t >= id.length) {
                id = Arrays.copyOf(id, t + 1);
            }
            if (id[t] < 0) {
                id[t] = next++;
            }
            types[i] = id[t];
        }
        return next;
    }

    /**
     * Greedily merges the pair of types whose merge saves the most bits,
     * counting the cost of a prefix code per type and of the block switches
     * between them; then renumbers.
     */
    private static int merge(int[] types, int length, int[][] histograms, int n, double switchCost) {
        int[] switches = new int[n];
        for (int i = 1; i < length; i++) {
            if (types[i] != types[i - 1]) {
                switches[types[i]]++;
            }
        }
        double[] costs = new double[n];
        for (int h = 0; h < n; h++) {
            costs[h] = LiteralContextModel.cost(histograms[h]);
        }
        int[] mergedInto = new int[n];
        for (int h = 0; h < n; h++) {
            mergedInto[h] = h;
        }
        boolean[] alive = new boolean[n];
        Arrays.fill(alive, true);
        int aliveCount = n;
        while (aliveCount > 1) {
            double bestDelta = 0;
            int bestA = -1;
            int bestB = -1;
            for (int a = 0; a < n; a++) {
                if (!alive[a]) {
                    continue;
                }
                for (int b = a + 1; b < n; b++) {
                    if (!alive[b]) {
                        continue;
                    }
                    // Merging removes at least the switches into the smaller type's blocks,
                    // which is a lower bound; count half of them.
                    double delta = LiteralContextModel.mergedCost(histograms[a], histograms[b])
                            - costs[a] - costs[b] - 0.5 * switchCost * Math.min(switches[a], switches[b]);
                    if (delta < bestDelta) {
                        bestDelta = delta;
                        bestA = a;
                        bestB = b;
                    }
                }
            }
            if (bestA < 0) {
                break;
            }
            int[] merged = histograms[bestA];
            for (int s = 0; s < merged.length; s++) {
                merged[s] += histograms[bestB][s];
            }
            costs[bestA] = LiteralContextModel.cost(merged);
            switches[bestA] += switches[bestB];
            alive[bestB] = false;
            mergedInto[bestB] = bestA;
            aliveCount--;
        }
        for (int i = 0; i < length; i++) {
            int t = types[i];
            while (mergedInto[t] != t) {
                t = mergedInto[t];
            }
            types[i] = t;
        }
        return renumber(types, length);
    }

    private static double log2(double x) {
        return Math.log(x) * 1.4426950408889634;
    }
}
