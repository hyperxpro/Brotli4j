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
 * Finds references to the static dictionary (RFC 7932 section 8) for the
 * encoder. Only a subset of the transforms is searched: those with an empty
 * or single-space prefix whose word is either unchanged or has its first
 * letter uppercased, with any suffix. Those cover most dictionary matches
 * in text.
 */
final class DictionaryMatcher {
    private static final int HASH_BITS = 15;
    private static final int MAX_CANDIDATES = 32;
    private static final int TYPE_IDENTITY = 0;
    private static final int TYPE_UPPERCASE_FIRST = Tables.TRANSFORM_UPPERCASE_FIRST;

    /** Shared index; {@code null} if the dictionary resource is missing. */
    private static final DictionaryMatcher SHARED = createShared();

    private final byte[] dictionary;
    /** Hash of a word's first four bytes to the first word with that hash, or -1. */
    private final int[] head;
    /** Next word with the same hash, or -1. */
    private final int[] next;
    private final byte[] wordLength;
    private final int[] wordOffset;
    private final int[] wordIndex;
    /** Transforms searched, for prefix 0 ("") and prefix 1 (" "), and type 0 (identity) and 1 (uppercase first). */
    private final int[][][] transforms;
    /** The longest output of any searched transform. */
    private final int maxOutputLength;

    // Result of find.
    int outputLength;
    int copyLength;
    /** Word index plus transform index shifted by the length's size bits. */
    int address;

    /** A matcher for one encoder (matchers are not thread-safe), or {@code null} without a dictionary. */
    static DictionaryMatcher create() {
        return SHARED == null ? null : new DictionaryMatcher(SHARED);
    }

    /** Shares the immutable index of {@code shared}. */
    private DictionaryMatcher(DictionaryMatcher shared) {
        dictionary = shared.dictionary;
        head = shared.head;
        next = shared.next;
        wordLength = shared.wordLength;
        wordOffset = shared.wordOffset;
        wordIndex = shared.wordIndex;
        transforms = shared.transforms;
        maxOutputLength = shared.maxOutputLength;
    }

    private static DictionaryMatcher createShared() {
        byte[] dictionary;
        try {
            dictionary = Tables.dictionary();
        } catch (java.io.IOException e) {
            return null;
        }
        return new DictionaryMatcher(dictionary);
    }

    private DictionaryMatcher(byte[] dictionary) {
        this.dictionary = dictionary;
        this.head = new int[1 << HASH_BITS];
        this.transforms = new int[2][2][];
        int count = 0;
        for (int len = Tables.MIN_WORD_LENGTH; len <= Tables.MAX_WORD_LENGTH; len++) {
            count += 1 << Tables.DICTIONARY_SIZE_BITS_BY_LENGTH[len];
        }
        next = new int[count];
        wordLength = new byte[count];
        wordOffset = new int[count];
        wordIndex = new int[count];
        Arrays.fill(head, -1);
        int w = 0;
        // Insert longer words last, so that they are found first.
        for (int len = Tables.MIN_WORD_LENGTH; len <= Tables.MAX_WORD_LENGTH; len++) {
            int words = 1 << Tables.DICTIONARY_SIZE_BITS_BY_LENGTH[len];
            for (int i = 0; i < words; i++, w++) {
                int offset = Tables.DICTIONARY_OFFSETS_BY_LENGTH[len] + i * len;
                wordLength[w] = (byte) len;
                wordOffset[w] = offset;
                wordIndex[w] = i;
                int h = hash(dictionary, offset);
                next[w] = head[h];
                head[h] = w;
            }
        }
        for (int prefix = 0; prefix < 2; prefix++) {
            for (int type = 0; type < 2; type++) {
                int[] list = new int[Tables.NUM_TRANSFORMS];
                int n = 0;
                for (int t = 0; t < Tables.NUM_TRANSFORMS; t++) {
                    byte[] p = Tables.TRANSFORM_PREFIX[t];
                    boolean prefixMatches = prefix == 0 ? p.length == 0 : p.length == 1 && p[0] == ' ';
                    int wanted = type == 0 ? TYPE_IDENTITY : TYPE_UPPERCASE_FIRST;
                    if (prefixMatches && Tables.TRANSFORM_TYPE[t] == wanted) {
                        list[n++] = t;
                    }
                }
                transforms[prefix][type] = Arrays.copyOf(list, n);
            }
        }
        int longestSuffix = 0;
        for (int t = 0; t < Tables.NUM_TRANSFORMS; t++) {
            longestSuffix = Math.max(longestSuffix, Tables.TRANSFORM_SUFFIX[t].length);
        }
        maxOutputLength = 1 + Tables.MAX_WORD_LENGTH + longestSuffix;
    }

    private static int hash(byte[] data, int i) {
        return hash(data, i, data[i] & 0xFF);
    }

    /** Hash of the four bytes at {@code i}, with the first one replaced by {@code first}. */
    private static int hash(byte[] data, int i, int first) {
        int v = first | (data[i + 1] & 0xFF) << 8 | (data[i + 2] & 0xFF) << 16 | data[i + 3] << 24;
        return (v * 0x1E35A7BD) >>> (32 - HASH_BITS);
    }

    private static boolean isLower(int b) {
        return b >= 'a' && b <= 'z';
    }

    /**
     * Finds the longest dictionary reference for {@code data[i, end)}. On
     * success, sets {@link #outputLength}, {@link #copyLength} and
     * {@link #address} and returns {@code true}.
     */
    boolean find(byte[] data, int i, int end, int minOutputLength) {
        if (minOutputLength > maxOutputLength) {
            return false;
        }
        best = minOutputLength - 1;
        boolean found = false;
        for (int prefix = 0; prefix < 2; prefix++) {
            int p = i + prefix;
            if (p + Tables.MIN_WORD_LENGTH > end || (prefix == 1 && data[i] != ' ')) {
                continue;
            }
            int first = data[p] & 0xFF;
            found |= search(data, i, p, end, prefix, hash(data, p, first), false);
            if (first >= 'A' && first <= 'Z') {
                // Also a lower-case dictionary word with its first letter uppercased.
                found |= search(data, i, p, end, prefix, hash(data, p, first | 0x20), true);
            }
        }
        return found;
    }

    private int best;

    private boolean search(byte[] data, int i, int p, int end, int prefix, int h, boolean uppercased) {
        boolean found = false;
        int candidates = 0;
        for (int w = head[h]; w >= 0 && candidates < MAX_CANDIDATES; w = next[w], candidates++) {
            int len = wordLength[w];
            if (p + len > end) {
                continue;
            }
            int offset = wordOffset[w];
            if (uppercased
                    ? !isLower(dictionary[offset]) || (data[p] | 0x20) != dictionary[offset]
                    : data[p] != dictionary[offset]) {
                continue;
            }
            int k = 1;
            while (k < len && data[p + k] == dictionary[offset + k]) {
                k++;
            }
            if (k < len) {
                continue;
            }
            for (int t : transforms[prefix][uppercased ? 1 : 0]) {
                byte[] suffix = Tables.TRANSFORM_SUFFIX[t];
                int total = prefix + len + suffix.length;
                if (total <= best || i + total > end) {
                    continue;
                }
                int s = 0;
                while (s < suffix.length && data[p + len + s] == suffix[s]) {
                    s++;
                }
                if (s == suffix.length) {
                    best = total;
                    found = true;
                    outputLength = total;
                    copyLength = len;
                    address = wordIndex[w] + (t << Tables.DICTIONARY_SIZE_BITS_BY_LENGTH[len]);
                }
            }
        }
        return found;
    }
}
