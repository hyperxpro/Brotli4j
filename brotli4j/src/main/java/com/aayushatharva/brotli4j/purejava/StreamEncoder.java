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
 * A simple brotli encoder: LZ77 with hash chains, literal context modeling
 * (from quality 4), and otherwise one prefix code per category for each
 * meta-block (no block splitting). From quality 4, it also uses static
 * dictionary references for common transforms.
 * Incompressible meta-blocks are stored uncompressed.
 */
final class StreamEncoder {
    /** Input bytes per meta-block. */
    static final int BLOCK_SIZE = 1 << 20;

    private static final int MIN_MATCH = 4;
    private static final int HASH_BITS = 16;
    private static final int MAX_PREV_SIZE = 1 << 20;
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
    private final int maxChain;
    private final int niceLength;
    private final boolean lazy;
    private final boolean hashInsideMatches;
    /** Whether literals are split between several prefix codes by context. */
    private final boolean contextModeling;
    private final int maxLiteralClusters;
    /** After {@code 1 << skipShift} positions without a match, the search starts skipping positions. */
    private final int skipShift;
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
        int prevSize = Math.min(1 << windowBits, MAX_PREV_SIZE);
        if (expectedInputSize >= 0) {
            prevSize = Math.min(prevSize, Math.max(1 << 10, Integer.highestOneBit(Math.max(1, expectedInputSize)) << 1));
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

    private void encodeBlock(int start, int end, boolean last, OutputStream out) throws IOException {
        int[] savedRb = distRb.clone();
        int savedRbIdx = distRbIdx;
        findCommands(start, end);

        BitWriter compressed = pending.forkPending((end - start) / 2 + 64);
        writeCompressedMetaBlock(compressed, start, end, last);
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

    private void writeCompressedMetaBlock(BitWriter writer, int start, int end, boolean last) {
        int[] commandHistogram = new int[NUM_COMMAND_SYMBOLS];
        int[] distanceHistogram = new int[NUM_DISTANCE_SYMBOLS];
        int[] commandSymbol = new int[numCommands];
        int[] distanceSymbol = new int[numCommands];
        int[] distanceExtraBits = new int[numCommands];
        int[] distanceExtra = new int[numCommands];

        LiteralContextModel literalModel = chooseLiteralModel(start);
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

        writeMetaBlockHeader(writer, end - start, last, false);
        writer.writeBits(3, 0); // NBLTYPESL, NBLTYPESI, NBLTYPESD = 1
        writer.writeBits(6, 0); // NPOSTFIX = 0, NDIRECT = 0
        writer.writeBits(2, literalModel.mode); // context mode of the literal block type
        writeContextMap(writer, literalModel.contextMap, literalModel.numClusters);
        writer.writeBits(1, 0); // NTREESD = 1
        PrefixCode[] literalCodes = new PrefixCode[literalModel.numClusters];
        for (int i = 0; i < literalCodes.length; i++) {
            literalCodes[i] = PrefixCode.buildAndWrite(writer, literalModel.histograms[i], NUM_LITERAL_SYMBOLS);
        }
        // With one code for all literals, there is no need to track the context.
        PrefixCode singleLiteralCode = literalCodes.length == 1 ? literalCodes[0] : null;
        int[] contextMap = literalModel.contextMap;
        int mode = literalModel.mode;
        PrefixCode commandCode = PrefixCode.buildAndWrite(writer, commandHistogram, NUM_COMMAND_SYMBOLS);
        PrefixCode distanceCode = PrefixCode.buildAndWrite(writer, distanceHistogram, NUM_DISTANCE_SYMBOLS);

        int position = start;
        for (int k = 0; k < numCommands; k++) {
            int symbol = commandSymbol[k];
            commandCode.writeSymbol(writer, symbol);
            int cell = symbol >>> 6;
            int insertCode = Tables.CELL_INSERT_BASE[cell] + ((symbol >>> 3) & 7);
            int copyCode = Tables.CELL_COPY_BASE[cell] + (symbol & 7);
            writer.writeBits(Tables.INSERT_LENGTH_EXTRA[insertCode],
                    commandInsert[k] - Tables.INSERT_LENGTH_BASE[insertCode]);
            int copyLength = Math.max(commandCopy[k], Tables.COPY_LENGTH_BASE[copyCode]);
            writer.writeBits(Tables.COPY_LENGTH_EXTRA[copyCode], copyLength - Tables.COPY_LENGTH_BASE[copyCode]);
            for (int i = 0; i < commandInsert[k]; i++) {
                int literal = buffer[position] & 0xFF;
                if (singleLiteralCode != null) {
                    singleLiteralCode.writeSymbol(writer, literal);
                } else {
                    int context = LiteralContextModel.context(mode, byteAt(position - 1), byteAt(position - 2));
                    literalCodes[contextMap[context]].writeSymbol(writer, literal);
                }
                position++;
            }
            if (distanceSymbol[k] >= 0) {
                distanceCode.writeSymbol(writer, distanceSymbol[k]);
                writer.writeBits(distanceExtraBits[k], distanceExtra[k]);
            }
            position += commandOutput[k];
        }
    }

    /** The byte at buffer index {@code i}, or 0 before the start of the stream. */
    private int byteAt(int i) {
        return i >= 0 ? buffer[i] & 0xFF : 0;
    }

    /** Collects the literals of the current commands and picks how to code them. */
    private LiteralContextModel chooseLiteralModel(int start) {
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
        if (!contextModeling) {
            int[] histogram = new int[NUM_LITERAL_SYMBOLS];
            for (byte b : literals) {
                histogram[b & 0xFF]++;
            }
            return LiteralContextModel.single(histogram);
        }
        return LiteralContextModel.choose(literals, previous1, previous2, count, maxLiteralClusters);
    }

    /** Writes the number of trees and a context map (RFC 7932 section 7.3), without run-length coding. */
    private static void writeContextMap(BitWriter writer, int[] map, int numTrees) {
        writeVarLenUint8(writer, numTrees - 1);
        if (numTrees < 2) {
            return;
        }
        writer.writeBits(1, 0); // RLEMAX = 0
        int[] histogram = new int[numTrees];
        for (int v : map) {
            histogram[v]++;
        }
        PrefixCode code = PrefixCode.buildAndWrite(writer, histogram, numTrees);
        for (int v : map) {
            code.writeSymbol(writer, v);
        }
        writer.writeBits(1, 0); // no inverse move-to-front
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
}
