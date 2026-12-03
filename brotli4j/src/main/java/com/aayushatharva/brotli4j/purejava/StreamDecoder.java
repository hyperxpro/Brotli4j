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
 * Decodes one brotli stream (RFC 7932, plus the large-window extension of
 * RFC 9841) from a {@link BitReader} to an {@link OutputStream}.
 */
final class StreamDecoder {
    private static final int NUM_LITERAL_SYMBOLS = 256;
    private static final int NUM_COMMAND_SYMBOLS = 704;
    private static final int NUM_BLOCK_LENGTH_SYMBOLS = 26;
    private static final int NUM_DISTANCE_SHORT_CODES = 16;
    private static final int MAX_DISTANCE_BITS = 24;
    private static final int LARGE_MAX_DISTANCE_BITS = 62;
    private static final int LARGE_MIN_WBITS = 10;
    private static final int LARGE_MAX_WBITS = 30;
    private static final int MAX_ALLOWED_DISTANCE = 0x7FFFFFFC;
    private static final int WINDOW_GAP = 16;
    private static final int INITIAL_RING_SIZE = 1 << 16;
    private static final int NO_BLOCK_SWITCH = Integer.MAX_VALUE;

    private final BitReader br;
    private final OutputStream out;
    private final long maxOutputSize;
    private final boolean largeWindowAllowed;

    private boolean largeWindow;
    private int windowSize;
    private int maxBackwardDistance;

    /** Sliding window; grows by doubling up to {@link #windowSize}. */
    private byte[] ring;
    /** Total number of bytes decoded. */
    private long pos;
    /** Number of bytes written to {@link #out}. */
    private long flushed;
    /** Bytes can be stored at positions below this without growing, flushing or checking the output cap. */
    private long fastLimit;

    /** The last four distances; the most recent is {@code distRb[(distRbIdx - 1) & 3]}. */
    private final int[] distRb = {16, 15, 11, 4};
    private int distRbIdx;

    // Per meta-block state.
    /** Block types of the current meta-block, per category (also read by tests). */
    final int[] numBlockTypes = new int[3];
    private final int[] blockLength = new int[3];
    /** For each category: second-to-last and last block type. */
    private final int[] blockTypeRb = new int[6];
    private final HuffmanCode[] blockTypeCodes = new HuffmanCode[3];
    private final HuffmanCode[] blockLengthCodes = new HuffmanCode[3];
    private int lastNumTrees;

    private final byte[] transformBuffer = new byte[64];

    StreamDecoder(BitReader br, OutputStream out, long maxOutputSize, boolean largeWindowAllowed) {
        this.br = br;
        this.out = out;
        this.maxOutputSize = maxOutputSize;
        this.largeWindowAllowed = largeWindowAllowed;
    }

    /** Total number of bytes decoded so far. */
    long outputSize() {
        return pos;
    }

    /** Decodes the whole stream. */
    void decode() throws IOException {
        while (decodeNext()) {
            // Keep going until the last meta-block.
        }
    }

    private boolean started;
    private boolean finished;

    /**
     * Decodes the stream header, if not done yet, and the next meta-block,
     * and writes its output.
     *
     * @return {@code false} once the end of the stream has been decoded
     */
    boolean decodeNext() throws IOException {
        if (finished) {
            return false;
        }
        if (!started) {
            started = true;
            int windowBits = readWindowBits();
            windowSize = 1 << windowBits;
            maxBackwardDistance = windowSize - WINDOW_GAP;
            ring = new byte[Math.min(windowSize, INITIAL_RING_SIZE)];
            updateFastLimit();
        }
        boolean last = br.readBits(1) == 1;
        if (last && br.readBits(1) == 1) {
            return finish(); // ISLASTEMPTY
        }
        int nibbles = br.readBits(2) + 4;
        if (nibbles == 7) {
            skipMetadata();
            return last ? finish() : true;
        }
        int metaBlockLength = 0;
        for (int i = 0; i < nibbles; i++) {
            int nibble = br.readBits(4);
            if (i + 1 == nibbles && nibbles > 4 && nibble == 0) {
                throw formatError("exuberant nibble in meta-block length");
            }
            metaBlockLength |= nibble << (4 * i);
        }
        metaBlockLength++;
        boolean uncompressed = !last && br.readBits(1) == 1;
        if (uncompressed) {
            br.alignToByte();
            for (int i = 0; i < metaBlockLength; i++) {
                put(br.readBits(8));
            }
        } else {
            decodeCompressedMetaBlock(metaBlockLength);
        }
        flush();
        return last ? finish() : true;
    }

    private boolean finish() throws IOException {
        finished = true;
        br.alignToByte();
        flush();
        return false;
    }

    private int readWindowBits() throws IOException {
        if (br.readBits(1) == 0) {
            return 16;
        }
        int n = br.readBits(3);
        if (n != 0) {
            return 17 + n;
        }
        n = br.readBits(3);
        if (n == 1) {
            if (!largeWindowAllowed) {
                throw formatError("large-window stream, but large-window decoding is not enabled");
            }
            if (br.readBits(1) != 0) {
                throw formatError("invalid window bits");
            }
            int bits = br.readBits(6);
            if (bits < LARGE_MIN_WBITS || bits > LARGE_MAX_WBITS) {
                throw formatError("invalid large window bits");
            }
            largeWindow = true;
            return bits;
        }
        return n != 0 ? 8 + n : 17;
    }

    private void skipMetadata() throws IOException {
        if (br.readBits(1) != 0) {
            throw formatError("reserved bit is set");
        }
        int skipBytes = br.readBits(2);
        int skipLength = 0;
        if (skipBytes != 0) {
            for (int i = 0; i < skipBytes; i++) {
                int b = br.readBits(8);
                if (i + 1 == skipBytes && skipBytes > 1 && b == 0) {
                    throw formatError("exuberant metadata length byte");
                }
                skipLength |= b << (8 * i);
            }
            skipLength++;
        }
        br.alignToByte();
        for (int i = 0; i < skipLength; i++) {
            br.readBits(8);
        }
    }

    private void decodeCompressedMetaBlock(int remaining) throws IOException {
        for (int category = 0; category < 3; category++) {
            numBlockTypes[category] = readVarLenUint8() + 1;
            blockTypeRb[2 * category] = 1;
            blockTypeRb[2 * category + 1] = 0;
            if (numBlockTypes[category] >= 2) {
                int alphabetSize = numBlockTypes[category] + 2;
                blockTypeCodes[category] = readPrefixCode(alphabetSize, alphabetSize);
                blockLengthCodes[category] = readPrefixCode(NUM_BLOCK_LENGTH_SYMBOLS, NUM_BLOCK_LENGTH_SYMBOLS);
                blockLength[category] = readBlockLength(blockLengthCodes[category]);
            } else {
                blockLength[category] = NO_BLOCK_SWITCH;
            }
        }

        int postfixBits = br.readBits(2);
        int numDirect = br.readBits(4) << postfixBits;

        int[] contextModes = new int[numBlockTypes[0]];
        for (int i = 0; i < contextModes.length; i++) {
            contextModes[i] = br.readBits(2);
        }

        int[] literalContextMap = readContextMap(numBlockTypes[0] << 6);
        int numLiteralTrees = lastNumTrees;
        int[] distanceContextMap = readContextMap(numBlockTypes[2] << 2);
        int numDistanceTrees = lastNumTrees;

        int distanceAlphabetMax = NUM_DISTANCE_SHORT_CODES + numDirect + (MAX_DISTANCE_BITS << (postfixBits + 1));
        int distanceAlphabetLimit = distanceAlphabetMax;
        if (largeWindow) {
            distanceAlphabetMax = NUM_DISTANCE_SHORT_CODES + numDirect
                    + (LARGE_MAX_DISTANCE_BITS << (postfixBits + 1));
            distanceAlphabetLimit = distanceCodeLimit(MAX_ALLOWED_DISTANCE, postfixBits, numDirect);
        }

        HuffmanCode[] literalCodes = new HuffmanCode[numLiteralTrees];
        for (int i = 0; i < numLiteralTrees; i++) {
            literalCodes[i] = readPrefixCode(NUM_LITERAL_SYMBOLS, NUM_LITERAL_SYMBOLS);
        }
        HuffmanCode[] commandCodes = new HuffmanCode[numBlockTypes[1]];
        for (int i = 0; i < commandCodes.length; i++) {
            commandCodes[i] = readPrefixCode(NUM_COMMAND_SYMBOLS, NUM_COMMAND_SYMBOLS);
        }
        HuffmanCode[] distanceCodes = new HuffmanCode[numDistanceTrees];
        for (int i = 0; i < numDistanceTrees; i++) {
            distanceCodes[i] = readPrefixCode(distanceAlphabetMax, distanceAlphabetLimit);
        }

        byte[] contextLookup = Tables.CONTEXT_LOOKUP;
        int literalType = 0;
        int contextOffset = contextModes[0] << 9;

        int p1 = previousByte(1);
        int p2 = previousByte(2);
        while (remaining > 0) {
            if (blockLength[1] == 0) {
                switchBlockType(1);
            }
            blockLength[1]--;
            int command = commandCodes[blockTypeRb[3]].read(br);
            int cell = command >>> 6;
            int insertCode = Tables.CELL_INSERT_BASE[cell] + ((command >>> 3) & 7);
            int copyCode = Tables.CELL_COPY_BASE[cell] + (command & 7);
            int insertLength = Tables.INSERT_LENGTH_BASE[insertCode]
                    + br.readBits(Tables.INSERT_LENGTH_EXTRA[insertCode]);
            int copyLength = Tables.COPY_LENGTH_BASE[copyCode]
                    + br.readBits(Tables.COPY_LENGTH_EXTRA[copyCode]);

            if (insertLength > remaining) {
                throw formatError("insert length exceeds meta-block length");
            }
            remaining -= insertLength;
            if (blockLength[0] >= insertLength && pos + insertLength <= fastLimit) {
                // No block switch, and room in the window: a tighter loop.
                blockLength[0] -= insertLength;
                byte[] window = ring;
                int mask = window.length - 1;
                int at = (int) pos;
                // The bit buffer is kept in locals, and prefix codes are
                // decoded inline (as in HuffmanCode.read).
                long bits = br.accumulator;
                int available = br.bitCount;
                int[] singleTable = numLiteralTrees == 1 ? literalCodes[0].table : null;
                int mapOffset = literalType << 6;
                for (int i = 0; i < insertLength; i++) {
                    int[] table;
                    if (singleTable != null) {
                        table = singleTable;
                    } else {
                        int context = contextLookup[contextOffset + p1] | contextLookup[contextOffset + 256 + p2];
                        table = literalCodes[literalContextMap[mapOffset + context]].table;
                    }
                    if (available < HuffmanCode.MAX_LENGTH) {
                        br.accumulator = bits;
                        br.bitCount = available;
                        br.fill(HuffmanCode.MAX_LENGTH);
                        bits = br.accumulator;
                        available = br.bitCount;
                    }
                    int entry = table[(int) bits & (HuffmanCode.ROOT_SIZE - 1)];
                    int n = entry & 0xF;
                    if (n > HuffmanCode.ROOT_BITS) {
                        entry = table[(entry >>> 4)
                                + ((int) (bits >>> HuffmanCode.ROOT_BITS) & ((1 << (n - HuffmanCode.ROOT_BITS)) - 1))];
                        n = HuffmanCode.ROOT_BITS + (entry & 0xF);
                    }
                    if (n > available) {
                        throw new IOException("Truncated brotli stream");
                    }
                    bits >>>= n;
                    available -= n;
                    int literal = entry >>> 4;
                    window[(at + i) & mask] = (byte) literal;
                    p2 = p1;
                    p1 = literal;
                }
                br.accumulator = bits;
                br.bitCount = available;
                pos += insertLength;
                insertLength = 0;
            }
            for (int i = 0; i < insertLength; i++) {
                if (blockLength[0] == 0) {
                    switchBlockType(0);
                    literalType = blockTypeRb[1];
                    contextOffset = contextModes[literalType] << 9;
                }
                blockLength[0]--;
                int context = contextLookup[contextOffset + p1] | contextLookup[contextOffset + 256 + p2];
                int literal = literalCodes[literalContextMap[(literalType << 6) + context]].read(br);
                if (pos < fastLimit) {
                    ring[(int) pos & (ring.length - 1)] = (byte) literal;
                    pos++;
                } else {
                    put(literal);
                }
                p2 = p1;
                p1 = literal;
            }
            if (remaining == 0) {
                break; // The copy part of the last command is ignored.
            }

            int distanceCode;
            int distance;
            if (command < 128) {
                distanceCode = 0;
                distance = distRb[(distRbIdx - 1) & 3];
            } else {
                if (blockLength[2] == 0) {
                    switchBlockType(2);
                }
                blockLength[2]--;
                int distanceContext = copyLength > 4 ? 3 : copyLength - 2;
                int tree = distanceContextMap[(blockTypeRb[5] << 2) + distanceContext];
                distanceCode = distanceCodes[tree].read(br);
                distance = translateDistance(distanceCode, postfixBits, numDirect);
            }

            int maxDistance = (int) Math.min(pos, maxBackwardDistance);
            if (distance > maxDistance) {
                remaining -= copyDictionaryWord(distance, maxDistance, copyLength, remaining);
            } else {
                if (distanceCode != 0) {
                    distRb[distRbIdx & 3] = distance;
                    distRbIdx++;
                }
                if (copyLength > remaining) {
                    throw formatError("copy length exceeds meta-block length");
                }
                copy(distance, copyLength);
                remaining -= copyLength;
            }
            if (pos >= 2) {
                int mask = ring.length - 1;
                p1 = ring[(int) (pos - 1) & mask] & 0xFF;
                p2 = ring[(int) (pos - 2) & mask] & 0xFF;
            } else {
                p1 = previousByte(1);
                p2 = previousByte(2);
            }
        }
    }

    /** Returns the distance for a distance code; non-positive results are invalid. */
    private int translateDistance(int code, int postfixBits, int numDirect) throws IOException {
        if (code < NUM_DISTANCE_SHORT_CODES) {
            long result;
            if (code < 4) {
                result = distRb[(distRbIdx - 1 - code) & 3];
            } else {
                int base = code < 10 ? distRb[(distRbIdx - 1) & 3] : distRb[(distRbIdx - 2) & 3];
                int k = code < 10 ? code - 4 : code - 10;
                int delta = (k >> 1) + 1;
                result = (k & 1) == 0 ? (long) base - delta : (long) base + delta;
            }
            if (result <= 0) {
                throw formatError("invalid distance");
            }
            return (int) result;
        }
        if (code < NUM_DISTANCE_SHORT_CODES + numDirect) {
            return code - NUM_DISTANCE_SHORT_CODES + 1;
        }
        int d = code - NUM_DISTANCE_SHORT_CODES - numDirect;
        int hcode = d >> postfixBits;
        int lcode = d & ((1 << postfixBits) - 1);
        int extraBits = 1 + (hcode >> 1);
        if (extraBits > 31) {
            throw formatError("invalid distance");
        }
        long offset = ((2L + (hcode & 1)) << extraBits) - 4;
        long extra = br.readBits(extraBits) & 0xFFFFFFFFL;
        long result = ((offset + extra) << postfixBits) + lcode + numDirect + 1;
        if (result > MAX_ALLOWED_DISTANCE) {
            throw formatError("invalid distance");
        }
        return (int) result;
    }

    /** Writes a (transformed) static dictionary word and returns its length. */
    private int copyDictionaryWord(int distance, int maxDistance, int copyLength, int remaining) throws IOException {
        if (distance > MAX_ALLOWED_DISTANCE
                || copyLength < Tables.MIN_WORD_LENGTH || copyLength > Tables.MAX_WORD_LENGTH) {
            throw formatError("invalid backward reference");
        }
        int sizeBits = Tables.DICTIONARY_SIZE_BITS_BY_LENGTH[copyLength];
        int address = distance - maxDistance - 1;
        int wordIndex = address & ((1 << sizeBits) - 1);
        int transformIndex = address >>> sizeBits;
        if (transformIndex >= Tables.NUM_TRANSFORMS) {
            throw formatError("invalid dictionary transform");
        }
        int offset = Tables.DICTIONARY_OFFSETS_BY_LENGTH[copyLength] + wordIndex * copyLength;
        int length = transformWord(Tables.dictionary(), offset, copyLength, transformIndex, transformBuffer);
        if (length == 0 && distance <= 120) {
            // Mirrors the reference decoder, which rejects these references.
            throw formatError("invalid length-0 dictionary word after transform");
        }
        if (length > remaining) {
            throw formatError("copy length exceeds meta-block length");
        }
        for (int i = 0; i < length; i++) {
            put(transformBuffer[i]);
        }
        return length;
    }

    static int transformWord(byte[] dictionary, int offset, int length, int transformIndex, byte[] dst) {
        int idx = 0;
        byte[] prefix = Tables.TRANSFORM_PREFIX[transformIndex];
        System.arraycopy(prefix, 0, dst, 0, prefix.length);
        idx += prefix.length;

        int type = Tables.TRANSFORM_TYPE[transformIndex];
        if (type <= Tables.TRANSFORM_OMIT_LAST_9) {
            length -= type;
        } else if (type >= Tables.TRANSFORM_OMIT_FIRST_1 && type <= Tables.TRANSFORM_OMIT_FIRST_9) {
            int skip = type - (Tables.TRANSFORM_OMIT_FIRST_1 - 1);
            offset += skip;
            length -= skip;
        }
        for (int i = 0; i < length; i++) {
            dst[idx++] = dictionary[offset + i];
        }
        if (type == Tables.TRANSFORM_UPPERCASE_FIRST) {
            toUpperCase(dst, idx - length);
        } else if (type == Tables.TRANSFORM_UPPERCASE_ALL) {
            int p = idx - length;
            while (length > 0) {
                int step = toUpperCase(dst, p);
                p += step;
                length -= step;
            }
        }

        byte[] suffix = Tables.TRANSFORM_SUFFIX[transformIndex];
        System.arraycopy(suffix, 0, dst, idx, suffix.length);
        return idx + suffix.length;
    }

    /** The simplified UTF-8 upper-casing of RFC 7932 section 8. */
    private static int toUpperCase(byte[] p, int i) {
        int c = p[i] & 0xFF;
        if (c < 0xC0) {
            if (c >= 'a' && c <= 'z') {
                p[i] ^= 32;
            }
            return 1;
        }
        if (c < 0xE0) {
            p[i + 1] ^= 32;
            return 2;
        }
        p[i + 2] ^= 5;
        return 3;
    }

    private void switchBlockType(int category) throws IOException {
        if (numBlockTypes[category] < 2) {
            throw formatError("block switch without block types");
        }
        int type = blockTypeCodes[category].read(br);
        blockLength[category] = readBlockLength(blockLengthCodes[category]);
        if (type == 1) {
            type = blockTypeRb[2 * category + 1] + 1;
        } else if (type == 0) {
            type = blockTypeRb[2 * category];
        } else {
            type -= 2;
        }
        if (type >= numBlockTypes[category]) {
            type -= numBlockTypes[category];
        }
        blockTypeRb[2 * category] = blockTypeRb[2 * category + 1];
        blockTypeRb[2 * category + 1] = type;
    }

    private int readBlockLength(HuffmanCode code) throws IOException {
        int symbol = code.read(br);
        return Tables.BLOCK_LENGTH_BASE[symbol] + br.readBits(Tables.BLOCK_LENGTH_EXTRA[symbol]);
    }

    private int readVarLenUint8() throws IOException {
        if (br.readBits(1) == 0) {
            return 0;
        }
        int n = br.readBits(3);
        if (n == 0) {
            return 1;
        }
        return (1 << n) + br.readBits(n);
    }

    /** Reads a context map of the given size; the number of trees is left in {@link #lastNumTrees}. */
    private int[] readContextMap(int size) throws IOException {
        int numTrees = readVarLenUint8() + 1;
        lastNumTrees = numTrees;
        int[] map = new int[size];
        if (numTrees < 2) {
            return map;
        }
        int maxRunLengthPrefix = 0;
        if (br.readBits(1) == 1) {
            maxRunLengthPrefix = br.readBits(4) + 1;
        }
        int alphabetSize = numTrees + maxRunLengthPrefix;
        HuffmanCode code = readPrefixCode(alphabetSize, alphabetSize);
        for (int i = 0; i < size; ) {
            int symbol = code.read(br);
            if (symbol == 0) {
                map[i++] = 0;
            } else if (symbol <= maxRunLengthPrefix) {
                int repeat = (1 << symbol) + br.readBits(symbol);
                if (repeat > size - i) {
                    throw formatError("context map run exceeds its size");
                }
                i += repeat; // The map is already zero-filled.
            } else {
                map[i++] = symbol - maxRunLengthPrefix;
            }
        }
        if (br.readBits(1) == 1) {
            inverseMoveToFront(map);
        }
        return map;
    }

    private static void inverseMoveToFront(int[] values) {
        int[] mtf = new int[256];
        for (int i = 0; i < 256; i++) {
            mtf[i] = i;
        }
        for (int i = 0; i < values.length; i++) {
            int index = values[i];
            int value = mtf[index];
            values[i] = value;
            System.arraycopy(mtf, 0, mtf, 1, index);
            mtf[0] = value;
        }
    }

    /** Reads a prefix code (RFC 7932 section 3.4 and 3.5). */
    private HuffmanCode readPrefixCode(int alphabetSizeMax, int alphabetSizeLimit) throws IOException {
        int hskip = br.readBits(2);
        if (hskip == 1) {
            return readSimplePrefixCode(alphabetSizeMax, alphabetSizeLimit);
        }

        int[] codeLengthCodeLengths = new int[Tables.CODE_LENGTH_CODE_ORDER.length];
        int space = 32;
        int numCodes = 0;
        for (int i = hskip; i < Tables.CODE_LENGTH_CODE_ORDER.length; i++) {
            br.fill(4);
            int ix = br.peek() & 0xF;
            br.skip(Tables.CODE_LENGTH_PREFIX_LENGTH[ix]);
            int v = Tables.CODE_LENGTH_PREFIX_VALUE[ix];
            codeLengthCodeLengths[Tables.CODE_LENGTH_CODE_ORDER[i]] = v;
            if (v != 0) {
                space -= 32 >> v;
                numCodes++;
                if (space <= 0) {
                    break;
                }
            }
        }
        if (numCodes != 1 && space != 0) {
            throw formatError("invalid code length code lengths");
        }
        HuffmanCode codeLengthCode = HuffmanCode.build(codeLengthCodeLengths, codeLengthCodeLengths.length);

        int[] lengths = new int[alphabetSizeLimit];
        int symbol = 0;
        int prevCodeLength = 8;
        int repeat = 0;
        int repeatCodeLength = 0;
        space = 32768;
        while (symbol < alphabetSizeLimit && space > 0) {
            int codeLength = codeLengthCode.read(br);
            if (codeLength < 16) {
                repeat = 0;
                lengths[symbol++] = codeLength;
                if (codeLength != 0) {
                    prevCodeLength = codeLength;
                    space -= 32768 >> codeLength;
                }
                continue;
            }
            int extraBits = codeLength == 16 ? 2 : 3;
            int newLength = codeLength == 16 ? prevCodeLength : 0;
            int repeatDelta = br.readBits(extraBits);
            if (repeatCodeLength != newLength) {
                repeat = 0;
                repeatCodeLength = newLength;
            }
            int oldRepeat = repeat;
            if (repeat > 0) {
                repeat = (repeat - 2) << extraBits;
            }
            repeat += repeatDelta + 3;
            repeatDelta = repeat - oldRepeat;
            if (repeatDelta > alphabetSizeLimit - symbol) {
                throw formatError("code length repeat exceeds alphabet size");
            }
            for (int i = 0; i < repeatDelta; i++) {
                lengths[symbol++] = repeatCodeLength;
            }
            if (repeatCodeLength != 0) {
                space -= repeatDelta << (15 - repeatCodeLength);
            }
        }
        if (space != 0) {
            throw formatError("invalid prefix code");
        }
        return HuffmanCode.build(lengths, alphabetSizeLimit);
    }

    private HuffmanCode readSimplePrefixCode(int alphabetSizeMax, int alphabetSizeLimit) throws IOException {
        int numSymbols = br.readBits(2) + 1;
        int symbolBits = 32 - Integer.numberOfLeadingZeros(alphabetSizeMax - 1);
        int[] symbols = new int[numSymbols];
        for (int i = 0; i < numSymbols; i++) {
            symbols[i] = br.readBits(symbolBits);
            if (symbols[i] >= alphabetSizeLimit) {
                throw formatError("simple prefix code symbol out of range");
            }
            for (int j = 0; j < i; j++) {
                if (symbols[j] == symbols[i]) {
                    throw formatError("duplicate symbol in simple prefix code");
                }
            }
        }
        if (numSymbols == 1) {
            return HuffmanCode.single(symbols[0]);
        }
        int[] lengths = new int[alphabetSizeLimit];
        switch (numSymbols) {
            case 2:
                lengths[symbols[0]] = 1;
                lengths[symbols[1]] = 1;
                break;
            case 3:
                lengths[symbols[0]] = 1;
                lengths[symbols[1]] = 2;
                lengths[symbols[2]] = 2;
                break;
            default:
                if (br.readBits(1) == 0) {
                    Arrays.fill(lengths, 0);
                    for (int s : symbols) {
                        lengths[s] = 2;
                    }
                } else {
                    lengths[symbols[0]] = 1;
                    lengths[symbols[1]] = 2;
                    lengths[symbols[2]] = 3;
                    lengths[symbols[3]] = 3;
                }
                break;
        }
        return HuffmanCode.build(lengths, alphabetSizeLimit);
    }

    /**
     * The number of distance symbols that can produce distances up to
     * {@code maxDistance} (BrotliCalculateDistanceCodeLimit in the reference
     * decoder). Only used for large-window streams.
     */
    static int distanceCodeLimit(int maxDistance, int postfixBits, int numDirect) {
        if (maxDistance <= numDirect) {
            return maxDistance + NUM_DISTANCE_SHORT_CODES;
        }
        long offset = ((long) maxDistance + 1) - numDirect - 1;
        int postfix = (1 << postfixBits) - 1;
        offset = (offset >> postfixBits) + 4;
        int distanceBits = 0;
        for (long tmp = offset / 2; tmp != 0; tmp >>= 1) {
            distanceBits++;
        }
        distanceBits--;
        int half = (int) ((offset >> distanceBits) & 1);
        int group = ((distanceBits - 1) << 1) | half;
        if (group == 0) {
            return numDirect + NUM_DISTANCE_SHORT_CODES;
        }
        group--;
        return ((group << postfixBits) | postfix) + numDirect + NUM_DISTANCE_SHORT_CODES + 1;
    }

    private int previousByte(int back) {
        return pos >= back ? ring[(int) (pos - back) & (ring.length - 1)] & 0xFF : 0;
    }

    /** Copies {@code length} bytes from {@code distance} bytes back. */
    private void copy(int distance, int length) throws IOException {
        byte[] r = ring;
        int mask = r.length - 1;
        int dst = (int) pos & mask;
        int src = (int) (pos - distance) & mask;
        if (length <= 16 && pos + length <= fastLimit && dst + length <= r.length && src + length <= r.length) {
            // A short copy that does not wrap: the common case.
            for (int i = 0; i < length; i++) {
                r[dst + i] = r[src + i];
            }
            pos += length;
            return;
        }
        while (length > 0) {
            if (pos >= fastLimit) {
                put(ring[(int) (pos - distance) & (ring.length - 1)]);
                length--;
                continue;
            }
            r = ring; // put() may have grown the ring buffer.
            mask = r.length - 1;
            dst = (int) pos & mask;
            src = (int) (pos - distance) & mask;
            int n = (int) Math.min(Math.min(length, fastLimit - pos), Math.min(r.length - dst, r.length - src));
            if (n < 16) {
                for (int i = 0; i < n; i++) {
                    r[dst + i] = r[src + i];
                }
            } else {
                // When the regions overlap, the bytes repeat with period
                // distance, so each chunk can be twice as long as the last.
                for (int copied = 0; copied < n; ) {
                    int chunk = Math.min(n - copied, distance + copied);
                    System.arraycopy(r, src, r, dst + copied, chunk);
                    copied += chunk;
                }
            }
            pos += n;
            length -= n;
        }
    }

    private void put(int b) throws IOException {
        if (pos == ring.length && ring.length < windowSize) {
            ring = Arrays.copyOf(ring, Math.min(ring.length * 2, windowSize));
        } else if (pos - flushed == ring.length) {
            flush();
        }
        if (maxOutputSize > 0 && pos >= maxOutputSize) {
            throw new IOException("decompressed size exceeds maximum size " + maxOutputSize);
        }
        ring[(int) pos & (ring.length - 1)] = (byte) b;
        pos++;
        updateFastLimit();
    }

    private void updateFastLimit() {
        long limit = flushed + ring.length;
        if (ring.length < windowSize) {
            limit = Math.min(limit, ring.length);
        }
        if (maxOutputSize > 0) {
            limit = Math.min(limit, maxOutputSize);
        }
        fastLimit = limit;
    }

    private void flush() throws IOException {
        int length = (int) (pos - flushed);
        if (length == 0) {
            return;
        }
        int mask = ring.length - 1;
        int start = (int) flushed & mask;
        int first = Math.min(length, ring.length - start);
        out.write(ring, start, first);
        if (first < length) {
            out.write(ring, 0, length - first);
        }
        flushed = pos;
        updateFastLimit();
    }

    private static IOException formatError(String message) {
        return new IOException("Invalid brotli stream: " + message);
    }
}
