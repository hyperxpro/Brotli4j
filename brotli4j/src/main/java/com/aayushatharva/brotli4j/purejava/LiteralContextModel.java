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

/**
 * Chooses how literals are split between prefix codes (RFC 7932 section 7):
 * a context mode, and a context map that groups the 64 literal contexts
 * into clusters that share a prefix code.
 */
final class LiteralContextModel {
    static final int NUM_CONTEXTS = 64;
    private static final int NUM_MODES = 4;
    private static final int NUM_SYMBOLS = 256;
    /** Rough cost in bits of describing a prefix code: a constant plus a cost per used symbol. */
    private static final double CODE_BASE_COST = 30;
    private static final double CODE_SYMBOL_COST = 5;
    /** Rough cost in bits of one context map entry. */
    private static final double MAP_ENTRY_COST = 2.5;

    final int mode;
    /** Cluster of each context. */
    final int[] contextMap;
    final int numClusters;
    /** Literal histogram of each cluster. */
    final int[][] histograms;

    private LiteralContextModel(int mode, int[] contextMap, int numClusters, int[][] histograms) {
        this.mode = mode;
        this.contextMap = contextMap;
        this.numClusters = numClusters;
        this.histograms = histograms;
    }

    /** The context id of a literal preceded by {@code p1} and then {@code p2} (most recent first). */
    static int context(int mode, int p1, int p2) {
        return Tables.CONTEXT_LOOKUP[(mode << 9) + p1] | Tables.CONTEXT_LOOKUP[(mode << 9) + 256 + p2];
    }

    /** A model with a single prefix code for all literals. */
    static LiteralContextModel single(int[] histogram) {
        return new LiteralContextModel(0, new int[NUM_CONTEXTS], 1, new int[][]{histogram});
    }

    /**
     * Picks the context mode and clustering with the lowest estimated cost.
     *
     * @param literals    the literal bytes of the meta-block, in order
     * @param previous1   for each literal, the byte before it
     * @param previous2   for each literal, the byte two before it
     * @param count       number of literals
     * @param maxClusters upper bound on the number of prefix codes
     */
    static LiteralContextModel choose(byte[] literals, byte[] previous1, byte[] previous2, int count,
                                      int maxClusters) {
        int[] total = new int[NUM_SYMBOLS];
        for (int i = 0; i < count; i++) {
            total[literals[i] & 0xFF]++;
        }
        // Rank the modes by the entropy of their unclustered contexts, and
        // cluster only the best one.
        int bestMode = 0;
        int[][] bestHistograms = null;
        double bestEntropy = Double.MAX_VALUE;
        for (int mode = 0; mode < NUM_MODES; mode++) {
            int[][] histograms = new int[NUM_CONTEXTS][NUM_SYMBOLS];
            for (int i = 0; i < count; i++) {
                histograms[context(mode, previous1[i] & 0xFF, previous2[i] & 0xFF)][literals[i] & 0xFF]++;
            }
            double entropy = 0;
            for (int[] histogram : histograms) {
                entropy += cost(histogram);
            }
            if (entropy < bestEntropy) {
                bestEntropy = entropy;
                bestMode = mode;
                bestHistograms = histograms;
            }
        }
        LiteralContextModel model = cluster(bestMode, bestHistograms, maxClusters);
        double modelCost = NUM_CONTEXTS * MAP_ENTRY_COST;
        for (int[] histogram : model.histograms) {
            modelCost += cost(histogram);
        }
        return modelCost < cost(total) ? model : single(total);
    }

    /** Greedily merges the pair of clusters whose merge saves the most bits. */
    private static LiteralContextModel cluster(int mode, int[][] contextHistograms, int maxClusters) {
        int n = 0;
        int[][] clusters = new int[NUM_CONTEXTS][];
        int[] owner = new int[NUM_CONTEXTS]; // context -> cluster index, or -1 if empty
        for (int c = 0; c < NUM_CONTEXTS; c++) {
            owner[c] = -1;
            for (int v : contextHistograms[c]) {
                if (v != 0) {
                    owner[c] = n;
                    clusters[n++] = contextHistograms[c];
                    break;
                }
            }
        }
        if (n == 0) {
            return single(new int[NUM_SYMBOLS]);
        }
        double[] costs = new double[n];
        for (int i = 0; i < n; i++) {
            costs[i] = cost(clusters[i]);
        }
        boolean[] alive = new boolean[n];
        java.util.Arrays.fill(alive, true);
        double[][] delta = new double[n][n];
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                delta[i][j] = mergeDelta(clusters, costs, i, j);
            }
        }
        int aliveCount = n;
        int[] mergedInto = new int[n];
        for (int i = 0; i < n; i++) {
            mergedInto[i] = i;
        }
        while (aliveCount > 1) {
            int bestI = -1;
            int bestJ = -1;
            double bestDelta = Double.MAX_VALUE;
            for (int i = 0; i < n; i++) {
                if (!alive[i]) {
                    continue;
                }
                for (int j = i + 1; j < n; j++) {
                    if (alive[j] && delta[i][j] < bestDelta) {
                        bestDelta = delta[i][j];
                        bestI = i;
                        bestJ = j;
                    }
                }
            }
            if (bestDelta >= 0 && aliveCount <= maxClusters) {
                break;
            }
            int[] merged = clusters[bestI].clone();
            for (int s = 0; s < NUM_SYMBOLS; s++) {
                merged[s] += clusters[bestJ][s];
            }
            clusters[bestI] = merged;
            costs[bestI] = cost(merged);
            alive[bestJ] = false;
            mergedInto[bestJ] = bestI;
            aliveCount--;
            for (int k = 0; k < n; k++) {
                if (alive[k] && k != bestI) {
                    double d = mergeDelta(clusters, costs, bestI, k);
                    if (k < bestI) {
                        delta[k][bestI] = d;
                    } else {
                        delta[bestI][k] = d;
                    }
                }
            }
        }

        // Number the surviving clusters and build the context map.
        int[] id = new int[n];
        int numClusters = 0;
        int[][] histograms = new int[aliveCount][];
        for (int i = 0; i < n; i++) {
            if (alive[i]) {
                id[i] = numClusters;
                histograms[numClusters++] = clusters[i];
            }
        }
        int[] contextMap = new int[NUM_CONTEXTS];
        for (int c = 0; c < NUM_CONTEXTS; c++) {
            int cluster = owner[c];
            if (cluster < 0) {
                contextMap[c] = 0;
                continue;
            }
            while (mergedInto[cluster] != cluster) {
                cluster = mergedInto[cluster];
            }
            contextMap[c] = id[cluster];
        }
        return new LiteralContextModel(mode, contextMap, numClusters, histograms);
    }

    private static double mergeDelta(int[][] clusters, double[] costs, int a, int b) {
        int[] x = clusters[a];
        int[] y = clusters[b];
        long total = 0;
        double sum = 0;
        int used = 0;
        for (int s = 0; s < NUM_SYMBOLS; s++) {
            int c = x[s] + y[s];
            if (c != 0) {
                total += c;
                sum += cLog2c(c);
                used++;
            }
        }
        double merged = cLog2c(total) - sum + CODE_BASE_COST + CODE_SYMBOL_COST * used;
        return merged - costs[a] - costs[b];
    }

    /** Estimated bits to encode a histogram with its own prefix code. */
    static double cost(int[] histogram) {
        long total = 0;
        double sum = 0;
        int used = 0;
        for (int c : histogram) {
            if (c != 0) {
                total += c;
                sum += cLog2c(c);
                used++;
            }
        }
        if (total == 0) {
            return 0;
        }
        return cLog2c(total) - sum + CODE_BASE_COST + CODE_SYMBOL_COST * used;
    }

    private static final int C_LOG2_C_TABLE_SIZE = 1 << 12;
    private static final double[] C_LOG2_C = new double[C_LOG2_C_TABLE_SIZE];

    static {
        for (int c = 1; c < C_LOG2_C_TABLE_SIZE; c++) {
            C_LOG2_C[c] = c * Math.log(c) * 1.4426950408889634;
        }
    }

    /** {@code c * log2(c)}. */
    private static double cLog2c(long c) {
        return c < C_LOG2_C_TABLE_SIZE ? C_LOG2_C[(int) c] : c * Math.log(c) * 1.4426950408889634;
    }
}
