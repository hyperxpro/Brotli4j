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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * A brotli encoder: LZ77 with hash chains, and literal context modeling
 * (from quality 4). From quality 4, it also uses static dictionary
 * references for common transforms. At quality 10 and 11, a cost-based parse
 * chooses between literals and copies, and meta-blocks are split into block
 * types with their own prefix codes when that is smaller.
 * Incompressible meta-blocks are stored uncompressed.
 */
final class StreamEncoder {
    /** Input bytes per meta-block. */
    static final int BLOCK_SIZE = 1 << 20;

    private static final int MIN_MATCH = 4;
    private static final int HASH_BITS = 16;
    private static final int MAX_PREV_SIZE = 1 << 20;
    private static final int MAX_OPTIMAL_PREV_SIZE = 1 << 24;
    private static final int WINDOW_GAP = 16;
    private static final int NUM_LITERAL_SYMBOLS = 256;
    private static final int NUM_COMMAND_SYMBOLS = 704;
    /** Distance alphabet with NPOSTFIX = 0 and NDIRECT = 0. */
    private static final int NUM_DISTANCE_SYMBOLS = 16 + 48;
    /** Rebase hash positions when they pass this value, to avoid int overflow. */
    private static final int REBASE_THRESHOLD = 1 << 30;

    private static final int[] MAX_CHAIN = {2, 4, 8, 12, 16, 32, 48, 64, 96, 128, 192, 256};
    private static final int[] NICE_LENGTH = {8, 16, 24, 32, 48, 64, 96, 128, 160, 192, 224, 258};
    /** Command cell for (insert code range, copy code range) with an explicit distance. */
    private static final int[][] EXPLICIT_CELL = {{2, 3, 6}, {4, 5, 8}, {7, 9, 10}};

    private static final int SCORE_PER_BYTE = 135;
    private static final int DISTANCE_BIT_PENALTY = 30;
    private static final int LAZY_COST = 175;
    /** Extra cost of a dictionary reference over a backward reference of the same length and distance. */
    private static final int DICTIONARY_PENALTY = 100;

    private final int windowBits;
    private final int maxBackwardDistance;
    /** Search depth of the greedy parser; lowered for the cost-based parser's first pass. */
    private int maxChain;
    private final int niceLength;
    private final boolean lazy;
    private final boolean hashInsideMatches;
    /** Whether literals are split between several prefix codes by context. */
    private final boolean contextModeling;
    private final int maxLiteralClusters;
    /** After {@code 1 << skipShift} positions without a match, the search starts skipping positions. */
    private final int skipShift;
    /** Whether blocks are parsed by estimated cost, rather than greedily. */
    private final boolean costBasedParsing;
    /** Whether meta-blocks are split into blocks with their own prefix codes. */
    private final boolean blockSplitting;
    private final int splitIterations;
    /** Search depth and long-match threshold of the cost-based parser, which searches at every position. */
    private final int optimalChain;
    /** Search depth of the greedy pass that gives the cost-based parser its symbol costs. */
    private final int prepassChain;
    private final int optimalNice;
    /** Finds static dictionary references; {@code null} if not used. */
    private final DictionaryMatcher dictionary;

    /** Input data; {@code buffer[i]} is at stream position {@code base + i}. */
    private byte[] buffer;
    private int base;
    private long rebased;

    private final int[] head = new int[1 << HASH_BITS];
    private final int[] prev;
    private final int prevMask;
    private int nextToHash;

    private final int[] distRb = {16, 15, 11, 4};
    private int distRbIdx;

    // Result of findMatch. For a static dictionary reference, matchLength is the
    // length of the output and matchCopyLength the length of the dictionary word.
    private int matchLength;
    private int matchCopyLength;
    private int matchDistance;
    private int matchScore;
    private boolean matchIsDictionary;

    // Commands of the current meta-block.
    private int numCommands;
    private int[] commandInsert = new int[1024];
    /** Copy length as coded: the word length for dictionary references. */
    private int[] commandCopy = new int[1024];
    /** Number of bytes the copy produces. */
    private int[] commandOutput = new int[1024];
    private int[] commandDistanceCode = new int[1024];
    private int[] commandDistance = new int[1024];

    private BitWriter pending;

    StreamEncoder(int quality, int windowBits, int expectedInputSize) {
        this.windowBits = windowBits;
        this.maxBackwardDistance = (1 << windowBits) - WINDOW_GAP;
        this.maxChain = MAX_CHAIN[quality];
        this.niceLength = NICE_LENGTH[quality];
        this.lazy = quality >= 4;
        this.hashInsideMatches = quality >= 1;
        this.contextModeling = quality >= 4;
        this.maxLiteralClusters = quality >= 9 ? 32 : 16;
        this.skipShift = quality <= 4 ? 6 : quality <= 9 ? 7 : 8;
        this.dictionary = quality >= 4 ? DictionaryMatcher.create() : null;
        this.costBasedParsing = quality >= 10;
        this.blockSplitting = quality >= 10;
        this.splitIterations = quality >= 11 ? 10 : 3;
        this.optimalChain = quality >= 11 ? 192 : 32;
        this.prepassChain = quality >= 11 ? maxChain : 16;
        this.optimalNice = quality >= 11 ? 258 : 96;
        // The cost-based parser searches the whole window; the greedy parser does not search deep enough to need it.
        int prevSize = Math.min(1 << windowBits, costBasedParsing ? MAX_OPTIMAL_PREV_SIZE : MAX_PREV_SIZE);
        // Only sizes below prevSize can lower it; doubling a size of 1 GiB or more would overflow.
        if (expectedInputSize >= 0 && expectedInputSize < prevSize) {
            prevSize = Math.min(prevSize, Math.max(1 << 10, Integer.highestOneBit(expectedInputSize) << 1));
        }
        this.prev = new int[prevSize];
        this.prevMask = prevSize - 1;
        Arrays.fill(head, -1);
    }

    /** The smallest window, of at most {@code maxWindowBits} bits, that holds {@code size} bytes. */
    static int windowBitsFor(long size, int maxWindowBits) {
        int bits = 10;
        while (bits < maxWindowBits && (1L << bits) - WINDOW_GAP < size) {
            bits++;
        }
        return bits;
    }

    /** Compresses a whole array. */
    byte[] compress(byte[] data) {
        buffer = data;
        base = 0;
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(16, data.length / 2));
        pending = new BitWriter(256);
        writeWindowBits(pending);
        try {
            if (data.length == 0) {
                pending.writeBits(2, 3); // ISLAST, ISLASTEMPTY
            }
            for (int start = 0; start < data.length; start += BLOCK_SIZE) {
                int end = (int) Math.min((long) start + BLOCK_SIZE, data.length);
                encodeBlock(start, end, end == data.length, out);
            }
            pending.alignToByte();
            pending.flushBytes(out);
        } catch (IOException e) {
            throw new AssertionError(e); // ByteArrayOutputStream does not throw.
        }
        return out.toByteArray();
    }

    /** Compresses a stream and returns the number of input bytes. */
    long compress(InputStream in, OutputStream out) throws IOException {
        startStream();
        byte[] chunk = new byte[64 * 1024];
        int n;
        while ((n = in.read(chunk)) != -1) {
            write(chunk, 0, n, out);
        }
        finish(out);
        return totalIn;
    }

    // Streaming state: buffer[blockStart, filled) is the input not yet encoded.
    private int filled;
    private int blockStart;
    private long totalIn;

    /** Prepares for {@link #write}, {@link #flush} and {@link #finish}. */
    void startStream() {
        buffer = new byte[(1 << windowBits) + BLOCK_SIZE];
        base = 0;
        filled = 0;
        blockStart = 0;
        pending = new BitWriter(256);
        writeWindowBits(pending);
    }

    void write(byte[] data, int offset, int length, OutputStream out) throws IOException {
        totalIn += length;
        while (length > 0) {
            if (filled - blockStart == BLOCK_SIZE) {
                // More input follows, so this block is not the last one.
                encodeBlock(blockStart, filled, false, out);
                startNextBlock();
            }
            int n = Math.min(length, blockStart + BLOCK_SIZE - filled);
            System.arraycopy(data, offset, buffer, filled, n);
            filled += n;
            offset += n;
            length -= n;
        }
    }

    /**
     * Encodes the buffered input and pads the output to a byte boundary, so
     * that a decoder can recover everything written so far.
     */
    void flush(OutputStream out) throws IOException {
        if (filled > blockStart) {
            encodeBlock(blockStart, filled, false, out);
            startNextBlock();
        }
        // An empty metadata meta-block ends at a byte boundary.
        pending.writeBits(6, 6); // ISLAST = 0, MNIBBLES = 0 (metadata), reserved = 0, MSKIPBYTES = 0
        pending.alignToByte();
        pending.flushBytes(out);
    }

    /** Encodes the remaining input as the last meta-block. */
    void finish(OutputStream out) throws IOException {
        if (filled > blockStart) {
            encodeBlock(blockStart, filled, true, out);
        } else {
            pending.writeBits(2, 3); // ISLAST, ISLASTEMPTY
        }
        pending.alignToByte();
        pending.flushBytes(out);
        blockStart = filled;
    }

    /** Makes room for the next block, keeping one window of history. */
    private void startNextBlock() {
        if (filled + BLOCK_SIZE > buffer.length) {
            int keep = Math.min(filled, 1 << windowBits);
            System.arraycopy(buffer, filled - keep, buffer, 0, keep);
            base += filled - keep;
            filled = keep;
            if (base > REBASE_THRESHOLD) {
                rebase();
            }
        }
        blockStart = filled;
    }

    private void writeWindowBits(BitWriter writer) {
        if (windowBits == 16) {
            writer.writeBits(1, 0);
        } else if (windowBits > 17) {
            writer.writeBits(1, 1);
            writer.writeBits(3, windowBits - 17);
        } else if (windowBits == 17) {
            writer.writeBits(7, 1);
        } else {
            writer.writeBits(1, 1);
            writer.writeBits(3, 0);
            writer.writeBits(3, windowBits - 8);
        }
    }

    /** Subtracts a multiple of the window size from all stored positions. */
    private void rebase() {
        int delta = base & ~((1 << windowBits) - 1);
        for (int i = 0; i < head.length; i++) {
            head[i] = head[i] >= delta ? head[i] - delta : -1;
        }
        for (int i = 0; i < prev.length; i++) {
            prev[i] = prev[i] >= delta ? prev[i] - delta : -1;
        }
        base -= delta;
        nextToHash -= delta;
        rebased += delta;
    }

    /** Copies of the hash chains, kept between blocks to avoid reallocating them. */
    private int[] savedHead;
    private int[] savedPrev;

    private void encodeBlock(int start, int end, boolean last, OutputStream out) throws IOException {
        int[] savedRb = distRb.clone();
        int savedRbIdx = distRbIdx;
        if (!costBasedParsing) {
            findCommands(start, end);
        } else {
            // A greedy parse gives the estimated symbol costs for the
            // cost-based parse.
            if (savedHead == null) {
                savedHead = new int[head.length];
                savedPrev = new int[prev.length];
            }
            System.arraycopy(head, 0, savedHead, 0, head.length);
            System.arraycopy(prev, 0, savedPrev, 0, prev.length);
            int savedNextToHash = nextToHash;
            int chain = maxChain;
            maxChain = prepassChain;
            findCommands(start, end);
            maxChain = chain;
            CostModel model = buildCostModel(start);
            // Rewind the hash chains and distances to parse the block again.
            System.arraycopy(savedHead, 0, head, 0, head.length);
            System.arraycopy(savedPrev, 0, prev, 0, prev.length);
            nextToHash = savedNextToHash;
            System.arraycopy(savedRb, 0, distRb, 0, 4);
            distRbIdx = savedRbIdx;
            findCommandsOptimal(start, end, model);
        }

        BitWriter compressed = pending.forkPending((end - start) / 2 + 64);
        writeCompressedMetaBlock(compressed, start, end, last, false);
        if (blockSplitting) {
            BitWriter split = pending.forkPending((end - start) / 2 + 64);
            writeCompressedMetaBlock(split, start, end, last, true);
            if (split.bitLength() < compressed.bitLength()) {
                compressed = split;
            }
        }
        long rawBits = (end - start + 6) * 8L;
        BitWriter result = compressed;
        if (compressed.bitLength() > rawBits) {
            // Store the block uncompressed; the decoder's distances are then unchanged.
            System.arraycopy(savedRb, 0, distRb, 0, 4);
            distRbIdx = savedRbIdx;
            result = pending.forkPending(end - start + 16);
            writeMetaBlockHeader(result, end - start, false, true);
            result.alignToByte();
            result.writeBytes(buffer, start, end - start);
            if (last) {
                result.writeBits(2, 3); // ISLAST, ISLASTEMPTY
            }
        }
        result.flushBytes(out);
        pending = result;
    }

    private static void writeMetaBlockHeader(BitWriter writer, int length, boolean last, boolean uncompressed) {
        writer.writeBits(1, last ? 1 : 0);
        if (last) {
            writer.writeBits(1, 0); // ISLASTEMPTY
        }
        int nibbles = length - 1 < (1 << 16) ? 4 : length - 1 < (1 << 20) ? 5 : 6;
        writer.writeBits(2, nibbles - 4);
        writer.writeBits(4 * nibbles, length - 1);
        if (!last) {
            writer.writeBits(1, uncompressed ? 1 : 0);
        }
    }

    // ---------------------------------------------------------------- LZ77

    private int hash(int i) {
        int v = (buffer[i] & 0xFF) | (buffer[i + 1] & 0xFF) << 8 | (buffer[i + 2] & 0xFF) << 16 | buffer[i + 3] << 24;
        return (v * 0x1E35A7BD) >>> (32 - HASH_BITS);
    }

    /** Adds positions before {@code i} to the hash chains. */
    private void hashUpTo(int i, int end) {
        int limit = Math.min(i, end - MIN_MATCH + 1);
        for (int j = Math.max(nextToHash - base, 0); j < limit; j++) {
            int h = hash(j);
            int position = base + j;
            prev[position & prevMask] = head[h];
            head[h] = position;
        }
        // Positions too close to the end of the block are hashed with the next block.
        nextToHash = Math.max(nextToHash, base + Math.max(limit, 0));
    }

    private static int log2Floor(int x) {
        return 31 - Integer.numberOfLeadingZeros(x);
    }

    /** Finds the best match at {@code i}; sets matchLength (0 if none), matchDistance and matchScore. */
    private void findMatch(int i, int end) {
        matchLength = 0;
        matchScore = 0;
        matchIsDictionary = false;
        int maxLength = end - i;
        if (maxLength < MIN_MATCH) {
            return;
        }
        int maxDistance = (int) Math.min(rebased + base + i, maxBackwardDistance);
        int bestLength = MIN_MATCH - 1;

        // Recent distances are cheap to encode.
        for (int c = 0; c < 4; c++) {
            int d = distRb[(distRbIdx - 1 - c) & 3];
            if (d > maxDistance || i - d < 0) {
                continue;
            }
            int len = matchLength(i - d, i, maxLength);
            if (len >= MIN_MATCH) {
                int score = SCORE_PER_BYTE * len + 60 - 15 * c;
                if (score > matchScore) {
                    matchScore = score;
                    matchLength = len;
                    matchDistance = d;
                    bestLength = Math.max(bestLength, len);
                }
            }
        }

        int position = base + i;
        int candidate = head[hash(i)];
        for (int chain = maxChain; candidate >= 0 && chain > 0; chain--) {
            int d = position - candidate;
            if (d <= 0 || d > maxDistance) {
                break;
            }
            int ci = candidate - base;
            if (ci < 0) {
                break;
            }
            if (bestLength >= maxLength || buffer[ci + bestLength] == buffer[i + bestLength]) {
                int len = matchLength(ci, i, maxLength);
                if (len >= MIN_MATCH) {
                    int score = SCORE_PER_BYTE * len - DISTANCE_BIT_PENALTY * log2Floor(d);
                    if (score > matchScore) {
                        matchScore = score;
                        matchLength = len;
                        matchDistance = d;
                    }
                    if (len > bestLength) {
                        bestLength = len;
                    }
                    if (len >= niceLength || len == maxLength) {
                        break;
                    }
                }
            }
            if (d >= prev.length) {
                break; // Older chain entries have been overwritten.
            }
            int next = prev[candidate & prevMask];
            if (next >= candidate) {
                break;
            }
            candidate = next;
        }
        matchCopyLength = matchLength;

        if (dictionary != null && dictionary.find(buffer, i, end, Math.max(MIN_MATCH, matchLength + 1))) {
            int d = maxDistance + 1 + dictionary.address;
            int score = SCORE_PER_BYTE * dictionary.outputLength - DISTANCE_BIT_PENALTY * log2Floor(d)
                    - DICTIONARY_PENALTY;
            if (score > matchScore) {
                matchScore = score;
                matchLength = dictionary.outputLength;
                matchCopyLength = dictionary.copyLength;
                matchDistance = d;
                matchIsDictionary = true;
            }
        }
    }

    private int matchLength(int a, int b, int max) {
        int n = 0;
        while (n < max && buffer[a + n] == buffer[b + n]) {
            n++;
        }
        return n;
    }

    private void findCommands(int start, int end) {
        numCommands = 0;
        int i = start;
        int literalStart = start;
        int misses = 0;
        while (i < end) {
            hashUpTo(i, end);
            findMatch(i, end);
            if (matchLength == 0) {
                // Move faster through data that does not compress.
                int step = 1 + (++misses >> skipShift);
                if (step > 1) {
                    hashUpTo(i + 1, end);
                    nextToHash = Math.max(nextToHash, base + i + step);
                }
                i += step;
                continue;
            }
            misses = 0;
            int length = matchLength;
            int copyLength = matchCopyLength;
            int distance = matchDistance;
            int score = matchScore;
            boolean isDictionary = matchIsDictionary;
            while (lazy && length < niceLength && i + 1 < end) {
                hashUpTo(i + 1, end);
                findMatch(i + 1, end);
                if (matchLength == 0 || matchScore < score + LAZY_COST) {
                    break;
                }
                i++;
                length = matchLength;
                copyLength = matchCopyLength;
                distance = matchDistance;
                score = matchScore;
                isDictionary = matchIsDictionary;
            }
            addCommand(i - literalStart, length, copyLength, distance, isDictionary);
            i += length;
            literalStart = i;
            if (!hashInsideMatches) {
                nextToHash = Math.max(nextToHash, base + i);
            }
        }
        if (literalStart < end) {
            addCommand(end - literalStart, 0, 0, 0, false);
        }
    }

    /**
     * Records a command; a copy length of 0 marks the final insert-only
     * command. A static dictionary reference always has an explicit distance,
     * and is not added to the recent distances.
     */
    private void addCommand(int insertLength, int outputLength, int copyLength, int distance, boolean isDictionary) {
        if (numCommands == commandInsert.length) {
            int size = numCommands * 2;
            commandInsert = Arrays.copyOf(commandInsert, size);
            commandCopy = Arrays.copyOf(commandCopy, size);
            commandOutput = Arrays.copyOf(commandOutput, size);
            commandDistanceCode = Arrays.copyOf(commandDistanceCode, size);
            commandDistance = Arrays.copyOf(commandDistance, size);
        }
        int distanceCode = -1;
        if (isDictionary) {
            distanceCode = 16;
        } else if (copyLength > 0) {
            distanceCode = shortDistanceCode(distance);
            if (distanceCode != 0) {
                distRb[distRbIdx & 3] = distance;
                distRbIdx++;
            }
        }
        commandInsert[numCommands] = insertLength;
        commandCopy[numCommands] = copyLength;
        commandOutput[numCommands] = outputLength;
        commandDistanceCode[numCommands] = distanceCode;
        commandDistance[numCommands] = distance;
        numCommands++;
    }

    /** Returns the short distance code (0..15) for the distance, or 16 if there is none. */
    private int shortDistanceCode(int distance) {
        int last = distRb[(distRbIdx - 1) & 3];
        int secondLast = distRb[(distRbIdx - 2) & 3];
        for (int code = 0; code < 16; code++) {
            long d;
            if (code < 4) {
                d = distRb[(distRbIdx - 1 - code) & 3];
            } else {
                int k = code < 10 ? code - 4 : code - 10;
                int b = code < 10 ? last : secondLast;
                int delta = (k >> 1) + 1;
                d = (k & 1) == 0 ? (long) b - delta : (long) b + delta;
            }
            if (d == distance) {
                return code;
            }
        }
        return 16;
    }

    // ------------------------------------------------------ entropy coding

    private static int lengthCode(int[] base, int value) {
        int code = base.length - 1;
        while (base[code] > value) {
            code--;
        }
        return code;
    }

    /** Computes the command and distance symbols of the current commands, and their histograms. */
    private void computeSymbols(int[] commandSymbol, int[] distanceSymbol, int[] distanceExtraBits,
                                int[] distanceExtra, int[] commandHistogram, int[] distanceHistogram) {
        for (int k = 0; k < numCommands; k++) {
            int insertCode = lengthCode(Tables.INSERT_LENGTH_BASE, commandInsert[k]);
            int copyLength = commandCopy[k];
            int copyCode = copyLength == 0 ? 0 : lengthCode(Tables.COPY_LENGTH_BASE, copyLength);
            int distanceCode = commandDistanceCode[k];
            boolean implicitDistance = copyLength == 0
                    || (distanceCode == 0 && insertCode < 8 && copyCode < 16);
            int cell = implicitDistance && insertCode < 8 && copyCode < 16
                    ? copyCode >> 3
                    : EXPLICIT_CELL[insertCode >> 3][copyCode >> 3];
            commandSymbol[k] = (cell << 6) | ((insertCode & 7) << 3) | (copyCode & 7);
            commandHistogram[commandSymbol[k]]++;
            distanceSymbol[k] = -1;
            if (!implicitDistance) {
                if (distanceCode < 16) {
                    distanceSymbol[k] = distanceCode;
                } else {
                    int x = commandDistance[k] + 3;
                    int bits = log2Floor(x) - 1;
                    int half = (x >>> bits) & 1;
                    distanceSymbol[k] = 16 + 2 * (bits - 1) + half;
                    distanceExtraBits[k] = bits;
                    distanceExtra[k] = x & ((1 << bits) - 1);
                }
                distanceHistogram[distanceSymbol[k]]++;
            }
        }
    }

    private void writeCompressedMetaBlock(BitWriter writer, int start, int end, boolean last, boolean split) {
        int[] commandHistogram = new int[NUM_COMMAND_SYMBOLS];
        int[] distanceHistogram = new int[NUM_DISTANCE_SYMBOLS];
        int[] commandSymbol = new int[numCommands];
        int[] distanceSymbol = new int[numCommands];
        int[] distanceExtraBits = new int[numCommands];
        int[] distanceExtra = new int[numCommands];
        LiteralContextModel literalModel = chooseLiteralModel(start, split);
        BlockSwitches literalBlocks = new BlockSwitches(literalSplit);
        computeSymbols(commandSymbol, distanceSymbol, distanceExtraBits, distanceExtra,
                commandHistogram, distanceHistogram);

        // Split the commands and the explicit distances into block types too.
        int numDistances = 0;
        int[] distances = new int[numCommands];
        for (int k = 0; k < numCommands; k++) {
            if (distanceSymbol[k] >= 0) {
                distances[numDistances++] = distanceSymbol[k];
            }
        }
        BlockSplitter commandSplit = split
                ? BlockSplitter.split(commandSymbol, numCommands, NUM_COMMAND_SYMBOLS, 530, 50, 40, 13.5,
                        splitIterations)
                : BlockSplitter.single(numCommands);
        BlockSplitter distanceSplit = split
                ? BlockSplitter.split(distances, numDistances, NUM_DISTANCE_SYMBOLS, 544, 50, 40, 14.6,
                        splitIterations)
                : BlockSplitter.single(numDistances);
        int[][] commandHistograms = typeHistograms(commandSplit, commandSymbol, NUM_COMMAND_SYMBOLS);
        int[][] distanceHistograms = typeHistograms(distanceSplit, distances, NUM_DISTANCE_SYMBOLS);
        BlockSwitches commandBlocks = new BlockSwitches(commandSplit);
        BlockSwitches distanceBlocks = new BlockSwitches(distanceSplit);

        writeMetaBlockHeader(writer, end - start, last, false);
        literalBlocks.writeHeader(writer);
        commandBlocks.writeHeader(writer);
        distanceBlocks.writeHeader(writer);
        writer.writeBits(6, 0); // NPOSTFIX = 0, NDIRECT = 0
        for (int t = 0; t < literalSplit.numTypes; t++) {
            writer.writeBits(2, literalModel.mode); // context mode of each literal block type
        }
        writeContextMap(writer, literalModel.contextMap, literalModel.numClusters);
        // Each distance block type has its own prefix code.
        int[] distanceContextMap = new int[4 * distanceSplit.numTypes];
        for (int c = 0; c < distanceContextMap.length; c++) {
            distanceContextMap[c] = c >> 2;
        }
        writeContextMap(writer, distanceContextMap, distanceSplit.numTypes);
        PrefixCode[] literalCodes = new PrefixCode[literalModel.numClusters];
        for (int i = 0; i < literalCodes.length; i++) {
            literalCodes[i] = PrefixCode.buildAndWrite(writer, literalModel.histograms[i], NUM_LITERAL_SYMBOLS);
        }
        // With one code for all literals, there is no need to track the context.
        PrefixCode singleLiteralCode = literalCodes.length == 1 ? literalCodes[0] : null;
        int[] contextMap = literalModel.contextMap;
        int mode = literalModel.mode;
        PrefixCode[] commandCodes = new PrefixCode[commandSplit.numTypes];
        for (int t = 0; t < commandCodes.length; t++) {
            commandCodes[t] = PrefixCode.buildAndWrite(writer, commandHistograms[t], NUM_COMMAND_SYMBOLS);
        }
        PrefixCode[] distanceCodes = new PrefixCode[distanceSplit.numTypes];
        for (int t = 0; t < distanceCodes.length; t++) {
            distanceCodes[t] = PrefixCode.buildAndWrite(writer, distanceHistograms[t], NUM_DISTANCE_SYMBOLS);
        }

        int position = start;
        for (int k = 0; k < numCommands; k++) {
            int symbol = commandSymbol[k];
            commandBlocks.next(writer);
            commandCodes[commandBlocks.type].writeSymbol(writer, symbol);
            int cell = symbol >>> 6;
            int insertCode = Tables.CELL_INSERT_BASE[cell] + ((symbol >>> 3) & 7);
            int copyCode = Tables.CELL_COPY_BASE[cell] + (symbol & 7);
            writer.writeBits(Tables.INSERT_LENGTH_EXTRA[insertCode],
                    commandInsert[k] - Tables.INSERT_LENGTH_BASE[insertCode]);
            int copyLength = Math.max(commandCopy[k], Tables.COPY_LENGTH_BASE[copyCode]);
            writer.writeBits(Tables.COPY_LENGTH_EXTRA[copyCode], copyLength - Tables.COPY_LENGTH_BASE[copyCode]);
            for (int i = 0; i < commandInsert[k]; i++) {
                int literal = buffer[position] & 0xFF;
                literalBlocks.next(writer);
                if (singleLiteralCode != null) {
                    singleLiteralCode.writeSymbol(writer, literal);
                } else {
                    int context = LiteralContextModel.context(mode, byteAt(position - 1), byteAt(position - 2));
                    literalCodes[contextMap[(literalBlocks.type << 6) + context]].writeSymbol(writer, literal);
                }
                position++;
            }
            if (distanceSymbol[k] >= 0) {
                distanceBlocks.next(writer);
                distanceCodes[distanceBlocks.type].writeSymbol(writer, distanceSymbol[k]);
                writer.writeBits(distanceExtraBits[k], distanceExtra[k]);
            }
            position += commandOutput[k];
        }
    }

    /** The histogram of the symbols of each block type. */
    private static int[][] typeHistograms(BlockSplitter split, int[] symbols, int alphabetSize) {
        int[][] histograms = new int[split.numTypes][alphabetSize];
        for (int i = 0; i < split.types.length; i++) {
            histograms[split.types[i]][symbols[i]]++;
        }
        return histograms;
    }

    /** Writes the block types of one category: the header, and the block switches as symbols are coded. */
    private static final class BlockSwitches {
        private final int numTypes;
        private int[] blockTypes;
        private int[] blockLengths;
        private int[] typeSymbols;
        private PrefixCode typeCode;
        private PrefixCode lengthCode;
        private int block;
        private int left;
        /** The block type of the symbol being coded. */
        int type;

        BlockSwitches(BlockSplitter split) {
            numTypes = split.numTypes;
            if (numTypes < 2) {
                return;
            }
            int[] types = split.types;
            int numBlocks = 0;
            blockTypes = new int[16];
            blockLengths = new int[16];
            for (int i = 0; i < types.length; ) {
                int j = i + 1;
                while (j < types.length && types[j] == types[i]) {
                    j++;
                }
                if (numBlocks == blockTypes.length) {
                    blockTypes = Arrays.copyOf(blockTypes, numBlocks * 2);
                    blockLengths = Arrays.copyOf(blockLengths, numBlocks * 2);
                }
                blockTypes[numBlocks] = types[i];
                blockLengths[numBlocks++] = j - i;
                i = j;
            }
            blockTypes = Arrays.copyOf(blockTypes, numBlocks);
            blockLengths = Arrays.copyOf(blockLengths, numBlocks);
        }

        /** Writes NBLTYPES and, with several types, the type and count codes and the first count. */
        void writeHeader(BitWriter writer) {
            writeVarLenUint8(writer, numTypes - 1);
            if (numTypes < 2) {
                return;
            }
            int[] typeHistogram = new int[numTypes + 2];
            int[] lengthHistogram = new int[Tables.BLOCK_LENGTH_BASE.length];
            typeSymbols = new int[blockTypes.length];
            int lastType = 0;
            int secondLastType = 1;
            for (int b = 0; b < blockTypes.length; b++) {
                lengthHistogram[lengthCode(Tables.BLOCK_LENGTH_BASE, blockLengths[b])]++;
                if (b == 0) {
                    continue; // The first block has type 0.
                }
                int t = blockTypes[b];
                int symbol = t == lastType + 1 ? 1 : t == secondLastType ? 0 : t + 2;
                typeSymbols[b] = symbol;
                typeHistogram[symbol]++;
                secondLastType = lastType;
                lastType = t;
            }
            typeCode = PrefixCode.buildAndWrite(writer, typeHistogram, numTypes + 2);
            lengthCode = PrefixCode.buildAndWrite(writer, lengthHistogram, lengthHistogram.length);
            writeBlockLength(writer, blockLengths[0]);
            left = blockLengths[0];
        }

        /** Called before coding each symbol; writes a block switch when a block ends. */
        void next(BitWriter writer) {
            if (numTypes < 2) {
                return;
            }
            if (left == 0) {
                block++;
                typeCode.writeSymbol(writer, typeSymbols[block]);
                writeBlockLength(writer, blockLengths[block]);
                left = blockLengths[block];
                type = blockTypes[block];
            }
            left--;
        }

        private void writeBlockLength(BitWriter writer, int length) {
            int code = lengthCode(Tables.BLOCK_LENGTH_BASE, length);
            lengthCode.writeSymbol(writer, code);
            writer.writeBits(Tables.BLOCK_LENGTH_EXTRA[code], length - Tables.BLOCK_LENGTH_BASE[code]);
        }
    }

    /** The byte at buffer index {@code i}, or 0 before the start of the stream. */
    private int byteAt(int i) {
        return i >= 0 ? buffer[i] & 0xFF : 0;
    }

    /** Block types of the literals, from the last {@link #chooseLiteralModel}. */
    private BlockSplitter literalSplit;

    /**
     * Collects the literals of the current commands and picks how to code
     * them; with {@code split}, also splits them into block types.
     */
    private LiteralContextModel chooseLiteralModel(int start, boolean split) {
        int count = 0;
        for (int k = 0; k < numCommands; k++) {
            count += commandInsert[k];
        }
        byte[] literals = new byte[count];
        byte[] previous1 = contextModeling ? new byte[count] : null;
        byte[] previous2 = contextModeling ? new byte[count] : null;
        int n = 0;
        int position = start;
        for (int k = 0; k < numCommands; k++) {
            for (int i = 0; i < commandInsert[k]; i++) {
                literals[n] = buffer[position];
                if (contextModeling) {
                    previous1[n] = (byte) byteAt(position - 1);
                    previous2[n] = (byte) byteAt(position - 2);
                }
                n++;
                position++;
            }
            position += commandOutput[k];
        }
        literalSplit = BlockSplitter.single(count);
        if (split) {
            int[] symbols = new int[count];
            for (int i = 0; i < count; i++) {
                symbols[i] = literals[i] & 0xFF;
            }
            literalSplit = BlockSplitter.split(symbols, count, NUM_LITERAL_SYMBOLS, 544, 100, 70, 28.1,
                    splitIterations);
        }
        if (!contextModeling) {
            int[] histogram = new int[NUM_LITERAL_SYMBOLS];
            for (byte b : literals) {
                histogram[b & 0xFF]++;
            }
            return LiteralContextModel.single(histogram, 1);
        }
        int[] types = literalSplit.numTypes > 1 ? literalSplit.types : null;
        return LiteralContextModel.choose(literals, previous1, previous2, types, literalSplit.numTypes, count,
                maxLiteralClusters);
    }

    /**
     * Writes the number of trees and a context map (RFC 7932 section 7.3),
     * with the combination of move-to-front and zero-run coding that gives
     * the fewest bits.
     */
    private static void writeContextMap(BitWriter writer, int[] map, int numTrees) {
        writeVarLenUint8(writer, numTrees - 1);
        if (numTrees < 2) {
            return;
        }
        int[] transformed = moveToFront(map);
        BitWriter best = null;
        for (int useMtf = 0; useMtf < 2; useMtf++) {
            int[] values = useMtf == 1 ? transformed : map;
            int maxRun = 0;
            for (int i = 0, run = 0; i < values.length; i++) {
                run = values[i] == 0 ? run + 1 : 0;
                maxRun = Math.max(maxRun, run);
            }
            int maxPrefix = maxRun > 0 ? Math.min(log2Floor(maxRun), 16) : 0;
            for (int prefix = 0; prefix <= maxPrefix; prefix++) {
                BitWriter candidate = new BitWriter(64);
                writeContextMapValues(candidate, values, numTrees, prefix, useMtf == 1);
                if (best == null || candidate.bitLength() < best.bitLength()) {
                    best = candidate;
                }
            }
        }
        writer.append(best);
    }

    private static void writeContextMapValues(BitWriter writer, int[] values, int numTrees, int runPrefix,
                                              boolean mtf) {
        // Symbols 1..runPrefix code runs of zeros; values v > 0 become v + runPrefix.
        int[] symbols = new int[values.length];
        int[] extra = new int[values.length];
        int n = 0;
        for (int i = 0; i < values.length; ) {
            if (values[i] != 0 || runPrefix == 0) {
                symbols[n++] = values[i] == 0 ? 0 : values[i] + runPrefix;
                i++;
                continue;
            }
            int run = 0;
            while (i < values.length && values[i] == 0) {
                run++;
                i++;
            }
            while (run > 0) {
                if (run < (2 << runPrefix)) {
                    int prefix = log2Floor(run);
                    extra[n] = run - (1 << prefix);
                    symbols[n++] = prefix;
                    run = 0;
                } else {
                    extra[n] = (1 << runPrefix) - 1;
                    symbols[n++] = runPrefix;
                    run -= (2 << runPrefix) - 1;
                }
            }
        }
        if (runPrefix > 0) {
            writer.writeBits(1, 1);
            writer.writeBits(4, runPrefix - 1);
        } else {
            writer.writeBits(1, 0);
        }
        int alphabetSize = numTrees + runPrefix;
        int[] histogram = new int[alphabetSize];
        for (int i = 0; i < n; i++) {
            histogram[symbols[i]]++;
        }
        PrefixCode code = PrefixCode.buildAndWrite(writer, histogram, alphabetSize);
        for (int i = 0; i < n; i++) {
            code.writeSymbol(writer, symbols[i]);
            if (symbols[i] > 0 && symbols[i] <= runPrefix) {
                writer.writeBits(symbols[i], extra[i]);
            }
        }
        writer.writeBits(1, mtf ? 1 : 0);
    }

    /** The move-to-front transform, which the decoder inverts. */
    private static int[] moveToFront(int[] values) {
        int max = 0;
        for (int v : values) {
            max = Math.max(max, v);
        }
        int[] order = new int[max + 1];
        for (int i = 0; i <= max; i++) {
            order[i] = i;
        }
        int[] result = new int[values.length];
        for (int i = 0; i < values.length; i++) {
            int v = values[i];
            int index = 0;
            while (order[index] != v) {
                index++;
            }
            result[i] = index;
            System.arraycopy(order, 0, order, 1, index);
            order[0] = v;
        }
        return result;
    }

    private static void writeVarLenUint8(BitWriter writer, int value) {
        if (value == 0) {
            writer.writeBits(1, 0);
            return;
        }
        int bits = log2Floor(value);
        writer.writeBits(1, 1);
        writer.writeBits(3, bits);
        writer.writeBits(bits, value - (1 << bits));
    }

    // ------------------------------------------------------ cost-based parsing

    /** Positions per dynamic-programming run of the cost-based parser. */
    private static final int OPTIMAL_CHUNK = 1 << 16;
    private static final int MAX_MATCHES = 64;
    private static final int[] COPY_CODE = new int[512];

    static {
        for (int len = 2; len < COPY_CODE.length; len++) {
            COPY_CODE[len] = lengthCode(Tables.COPY_LENGTH_BASE, len);
        }
    }

    /** Estimated cost in bits of each symbol, from the histograms of a previous parse. */
    private static final class CostModel {
        int mode;
        int[] contextMap;
        float[][] literal;
        /** Cost of each literal for a single prefix code; {@code null} with context modeling. */
        float[] singleLiteral;
        final float[] command = new float[NUM_COMMAND_SYMBOLS];
        final float[] distance = new float[NUM_DISTANCE_SYMBOLS];
    }

    private static void costs(int[] histogram, float[] result) {
        long total = 0;
        for (int c : histogram) {
            total += c;
        }
        double log2Total = Math.log(Math.max(total, 1)) / Math.log(2);
        for (int s = 0; s < histogram.length; s++) {
            double cost = histogram[s] == 0 ? log2Total + 2
                    : log2Total - Math.log(histogram[s]) / Math.log(2);
            result[s] = (float) Math.min(Math.max(cost, 0.5), 16);
        }
    }

    private CostModel buildCostModel(int start) {
        CostModel model = new CostModel();
        LiteralContextModel literalModel = chooseLiteralModel(start, false);
        model.mode = literalModel.mode;
        model.contextMap = literalModel.contextMap;
        model.literal = new float[literalModel.numClusters][NUM_LITERAL_SYMBOLS];
        for (int i = 0; i < literalModel.numClusters; i++) {
            costs(literalModel.histograms[i], model.literal[i]);
        }
        if (literalModel.numClusters == 1) {
            model.singleLiteral = model.literal[0];
        }
        int[] commandHistogram = new int[NUM_COMMAND_SYMBOLS];
        int[] distanceHistogram = new int[NUM_DISTANCE_SYMBOLS];
        computeSymbols(new int[numCommands], new int[numCommands], new int[numCommands], new int[numCommands],
                commandHistogram, distanceHistogram);
        costs(commandHistogram, model.command);
        costs(distanceHistogram, model.distance);
        return model;
    }

    // Dynamic-programming state, per position of the current run: the
    // cheapest cost to get there, the literals since the last copy, the last
    // four distances (most recent first), and the step that got there.
    private float[] nodeCost = new float[0];
    private int[] nodeInsert;
    private int[] nodeRing;
    private int[] nodeLength;
    private int[] nodeCopyLength;
    private int[] nodeDistance;
    private boolean[] nodeDictionary;
    private final int[] matchLengths = new int[MAX_MATCHES];
    private final int[] matchDistances = new int[MAX_MATCHES];

    /** Like {@link #findCommands}, but chooses the parse with the lowest estimated cost. */
    private void findCommandsOptimal(int start, int end, CostModel model) {
        numCommands = 0;
        if (nodeCost.length < OPTIMAL_CHUNK + 1) {
            int n = OPTIMAL_CHUNK + 1;
            nodeCost = new float[n];
            nodeInsert = new int[n];
            nodeRing = new int[4 * n];
            nodeLength = new int[n];
            nodeCopyLength = new int[n];
            nodeDistance = new int[n];
            nodeDictionary = new boolean[n];
        }
        int literalStart = start;
        int[] steps = new int[OPTIMAL_CHUNK + 1];
        for (int s = start; s < end; ) {
            int e = Math.min(s + OPTIMAL_CHUNK, end);
            int n = e - s;
            Arrays.fill(nodeCost, 0, n + 1, Float.MAX_VALUE);
            nodeCost[0] = 0;
            nodeInsert[0] = s - literalStart;
            for (int c = 0; c < 4; c++) {
                nodeRing[c] = distRb[(distRbIdx - 1 - c) & 3];
            }
            int skipTo = 0;
            for (int j = 0; j < n; j++) {
                int i = s + j;
                hashUpTo(i, end);
                float cost = nodeCost[j];
                float literalCost = cost + literalCost(model, i);
                if (literalCost < nodeCost[j + 1]) {
                    nodeCost[j + 1] = literalCost;
                    nodeInsert[j + 1] = nodeInsert[j] + 1;
                    System.arraycopy(nodeRing, 4 * j, nodeRing, 4 * (j + 1), 4);
                    nodeLength[j + 1] = 0;
                }
                int maxLength = e - i;
                if (j < skipTo || maxLength < MIN_MATCH) {
                    continue;
                }
                int maxDistance = (int) Math.min(rebased + base + i, maxBackwardDistance);
                for (int c = 0; c < 4; c++) {
                    int d = nodeRing[4 * j + c];
                    if (d <= maxDistance && i - d >= 0) {
                        int len = matchLength(i - d, i, Math.min(maxLength, optimalNice));
                        if (len >= MIN_MATCH) {
                            relax(model, j, MIN_MATCH, len, d, false, 0);
                        }
                    }
                }
                int count = collectMatches(i, maxLength, maxDistance);
                int previous = MIN_MATCH - 1;
                for (int m = 0; m < count; m++) {
                    int len = matchLengths[m];
                    if (len >= optimalNice) {
                        // Take long matches whole, to bound the work.
                        relax(model, j, len, len, matchDistances[m], false, 0);
                        skipTo = j + len;
                    } else {
                        relax(model, j, previous + 1, len, matchDistances[m], false, 0);
                    }
                    previous = len;
                }
                if (dictionary != null && dictionary.find(buffer, i, e, MIN_MATCH)) {
                    relax(model, j, dictionary.outputLength, dictionary.outputLength,
                            maxDistance + 1 + dictionary.address, true, dictionary.copyLength);
                }
            }

            // Walk back from the end of the run, then emit the commands in order.
            int numSteps = 0;
            for (int k = n; k > 0; ) {
                steps[numSteps++] = k;
                k -= nodeLength[k] == 0 ? 1 : nodeLength[k];
            }
            int position = s;
            while (numSteps > 0) {
                int k = steps[--numSteps];
                int length = nodeLength[k];
                if (length == 0) {
                    position++;
                } else {
                    addCommand(position - literalStart, length, nodeCopyLength[k], nodeDistance[k], nodeDictionary[k]);
                    position += length;
                    literalStart = position;
                }
            }
            s = e;
        }
        if (literalStart < end) {
            addCommand(end - literalStart, 0, 0, 0, false);
        }
    }

    private float literalCost(CostModel model, int i) {
        int literal = buffer[i] & 0xFF;
        if (model.singleLiteral != null) {
            return model.singleLiteral[literal];
        }
        int context = LiteralContextModel.context(model.mode, byteAt(i - 1), byteAt(i - 2));
        return model.literal[model.contextMap[context]][literal];
    }

    /**
     * Considers copies of {@code minLength} to {@code maxLength} bytes at
     * {@code distance} from node {@code j}. A dictionary reference has a
     * single length, and its own copy length.
     */
    private void relax(CostModel model, int j, int minLength, int maxLength, int distance, boolean isDictionary,
                       int dictionaryCopyLength) {
        int ring = 4 * j;
        int distanceCode = isDictionary ? 16 : shortDistanceCode(distance, nodeRing[ring], nodeRing[ring + 1],
                nodeRing[ring + 2], nodeRing[ring + 3]);
        float distanceCost;
        if (distanceCode < 16) {
            distanceCost = model.distance[distanceCode];
        } else {
            int x = distance + 3;
            int bits = log2Floor(x) - 1;
            distanceCost = model.distance[16 + 2 * (bits - 1) + ((x >>> bits) & 1)] + bits;
        }
        int insertCode = lengthCode(Tables.INSERT_LENGTH_BASE, nodeInsert[j]);
        float base = nodeCost[j] + Tables.INSERT_LENGTH_EXTRA[insertCode];
        for (int len = minLength; len <= maxLength; len++) {
            int copyLength = isDictionary ? dictionaryCopyLength : len;
            int copyCode = copyLength < COPY_CODE.length ? COPY_CODE[copyLength]
                    : lengthCode(Tables.COPY_LENGTH_BASE, copyLength);
            boolean implicit = distanceCode == 0 && insertCode < 8 && copyCode < 16;
            int cell = implicit ? copyCode >> 3 : EXPLICIT_CELL[insertCode >> 3][copyCode >> 3];
            int symbol = (cell << 6) | ((insertCode & 7) << 3) | (copyCode & 7);
            float cost = base + model.command[symbol] + Tables.COPY_LENGTH_EXTRA[copyCode]
                    + (implicit ? 0 : distanceCost);
            int target = j + len;
            if (cost < nodeCost[target]) {
                nodeCost[target] = cost;
                nodeInsert[target] = 0;
                int t = 4 * target;
                if (isDictionary || distanceCode == 0) {
                    System.arraycopy(nodeRing, ring, nodeRing, t, 4);
                } else {
                    nodeRing[t] = distance;
                    nodeRing[t + 1] = nodeRing[ring];
                    nodeRing[t + 2] = nodeRing[ring + 1];
                    nodeRing[t + 3] = nodeRing[ring + 2];
                }
                nodeLength[target] = len;
                nodeCopyLength[target] = copyLength;
                nodeDistance[target] = distance;
                nodeDictionary[target] = isDictionary;
            }
        }
    }

    /**
     * Collects matches at {@code i} from the hash chain, in order of
     * increasing length; each is the closest match of its length.
     */
    private int collectMatches(int i, int maxLength, int maxDistance) {
        int count = 0;
        int bestLength = MIN_MATCH - 1;
        int position = base + i;
        int candidate = head[hash(i)];
        for (int chain = optimalChain; candidate >= 0 && chain > 0 && count < MAX_MATCHES; chain--) {
            int d = position - candidate;
            if (d <= 0 || d > maxDistance) {
                break;
            }
            int ci = candidate - base;
            if (ci < 0) {
                break;
            }
            if (buffer[ci + bestLength] == buffer[i + bestLength] || bestLength >= maxLength) {
                int len = matchLength(ci, i, maxLength);
                if (len > bestLength) {
                    bestLength = len;
                    matchLengths[count] = len;
                    matchDistances[count++] = d;
                    if (len >= optimalNice || len == maxLength) {
                        break;
                    }
                }
            }
            if (d >= prev.length) {
                break;
            }
            int next = prev[candidate & prevMask];
            if (next >= candidate) {
                break;
            }
            candidate = next;
        }
        return count;
    }

    /** {@link #shortDistanceCode(int)} for the last distances {@code r0} (most recent) to {@code r3}. */
    private static int shortDistanceCode(int distance, int r0, int r1, int r2, int r3) {
        if (distance == r0) {
            return 0;
        }
        if (distance == r1) {
            return 1;
        }
        if (distance == r2) {
            return 2;
        }
        if (distance == r3) {
            return 3;
        }
        int delta = distance - r0;
        if (delta >= -3 && delta <= 3) {
            return delta < 0 ? 4 + 2 * (-delta - 1) : 5 + 2 * (delta - 1);
        }
        delta = distance - r1;
        if (delta >= -3 && delta <= 3 && delta != 0) {
            return delta < 0 ? 10 + 2 * (-delta - 1) : 11 + 2 * (delta - 1);
        }
        return 16;
    }
}
