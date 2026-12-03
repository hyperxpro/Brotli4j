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

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Static data from RFC 7932: the static dictionary, word transforms, context
 * lookup tables and length prefix codes.
 *
 * <p>The tables are taken from the Google brotli sources (MIT license, see
 * {@code LICENSES/LICENSE.googlebrotli.txt}).
 */
final class Tables {
    private Tables() {
    }

    /** Copy length codes 0..23: base value and extra bits (RFC 7932 section 5). */
    static final int[] COPY_LENGTH_BASE = {
            2, 3, 4, 5, 6, 7, 8, 9, 10, 12, 14, 18, 22, 30, 38, 54, 70, 102, 134, 198, 326, 582, 1094, 2118
    };
    static final int[] COPY_LENGTH_EXTRA = {
            0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 24
    };

    /** Insert length codes 0..23: base value and extra bits (RFC 7932 section 5). */
    static final int[] INSERT_LENGTH_BASE = {
            0, 1, 2, 3, 4, 5, 6, 8, 10, 14, 18, 26, 34, 50, 66, 98, 130, 194, 322, 578, 1090, 2114, 6210, 22594
    };
    static final int[] INSERT_LENGTH_EXTRA = {
            0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 12, 14, 24
    };

    /** Block count codes 0..25: base value and extra bits (RFC 7932 section 6). */
    static final int[] BLOCK_LENGTH_BASE = {
            1, 5, 9, 13, 17, 25, 33, 41, 49, 65, 81, 97, 113, 145, 177, 209, 241, 305, 369, 497,
            753, 1265, 2289, 4337, 8433, 16625
    };
    static final int[] BLOCK_LENGTH_EXTRA = {
            2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 6, 6, 7, 8, 9, 10, 11, 12, 13, 24
    };

    /** Insert-and-copy code cells (RFC 7932 section 5): insert code base, copy code base. */
    static final int[] CELL_INSERT_BASE = {0, 0, 0, 0, 8, 8, 0, 16, 8, 16, 16};
    static final int[] CELL_COPY_BASE = {0, 8, 0, 8, 0, 8, 16, 0, 16, 8, 16};

    /** Order in which code length code lengths are stored (RFC 7932 section 3.5). */
    static final int[] CODE_LENGTH_CODE_ORDER = {1, 2, 3, 4, 0, 5, 17, 6, 16, 7, 8, 9, 10, 11, 12, 13, 14, 15};

    /** Static prefix code for code length code lengths, indexed by the next 4 bits. */
    static final int[] CODE_LENGTH_PREFIX_LENGTH = {2, 2, 2, 3, 2, 2, 2, 4, 2, 2, 2, 3, 2, 2, 2, 4};
    static final int[] CODE_LENGTH_PREFIX_VALUE = {0, 4, 3, 2, 0, 4, 3, 1, 0, 4, 3, 2, 0, 4, 3, 5};

    /**
     * Context lookup (RFC 7932 section 7.1): for context mode m, the context
     * id is {@code LUT[m * 512 + p1] | LUT[m * 512 + 256 + p2]}.
     */
    static final byte[] CONTEXT_LOOKUP = toBytes(new int[]{
            0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,
            16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31,
            32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47,
            48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63,
            0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,
            16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31,
            32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47,
            48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63,
            0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,
            16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31,
            32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47,
            48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63,
            0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,
            16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31,
            32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47,
            48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3,
            4, 4, 4, 4, 5, 5, 5, 5, 6, 6, 6, 6, 7, 7, 7, 7,
            8, 8, 8, 8, 9, 9, 9, 9, 10, 10, 10, 10, 11, 11, 11, 11,
            12, 12, 12, 12, 13, 13, 13, 13, 14, 14, 14, 14, 15, 15, 15, 15,
            16, 16, 16, 16, 17, 17, 17, 17, 18, 18, 18, 18, 19, 19, 19, 19,
            20, 20, 20, 20, 21, 21, 21, 21, 22, 22, 22, 22, 23, 23, 23, 23,
            24, 24, 24, 24, 25, 25, 25, 25, 26, 26, 26, 26, 27, 27, 27, 27,
            28, 28, 28, 28, 29, 29, 29, 29, 30, 30, 30, 30, 31, 31, 31, 31,
            32, 32, 32, 32, 33, 33, 33, 33, 34, 34, 34, 34, 35, 35, 35, 35,
            36, 36, 36, 36, 37, 37, 37, 37, 38, 38, 38, 38, 39, 39, 39, 39,
            40, 40, 40, 40, 41, 41, 41, 41, 42, 42, 42, 42, 43, 43, 43, 43,
            44, 44, 44, 44, 45, 45, 45, 45, 46, 46, 46, 46, 47, 47, 47, 47,
            48, 48, 48, 48, 49, 49, 49, 49, 50, 50, 50, 50, 51, 51, 51, 51,
            52, 52, 52, 52, 53, 53, 53, 53, 54, 54, 54, 54, 55, 55, 55, 55,
            56, 56, 56, 56, 57, 57, 57, 57, 58, 58, 58, 58, 59, 59, 59, 59,
            60, 60, 60, 60, 61, 61, 61, 61, 62, 62, 62, 62, 63, 63, 63, 63,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 4, 4, 0, 0, 4, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            8, 12, 16, 12, 12, 20, 12, 16, 24, 28, 12, 12, 32, 12, 36, 12,
            44, 44, 44, 44, 44, 44, 44, 44, 44, 44, 32, 32, 24, 40, 28, 12,
            12, 48, 52, 52, 52, 48, 52, 52, 52, 48, 52, 52, 52, 52, 52, 48,
            52, 52, 52, 52, 52, 48, 52, 52, 52, 52, 52, 24, 12, 28, 12, 12,
            12, 56, 60, 60, 60, 56, 60, 60, 60, 56, 60, 60, 60, 60, 60, 56,
            60, 60, 60, 60, 60, 56, 60, 60, 60, 60, 60, 24, 12, 28, 12, 0,
            0, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1,
            0, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1,
            0, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1,
            0, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1,
            2, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 3,
            2, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 3,
            2, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 3,
            2, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 3, 2, 3,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1, 1, 1, 1,
            1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1, 1, 1,
            1, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3,
            3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 1, 1, 1, 1, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            0, 8, 8, 8, 8, 8, 8, 8, 8, 8, 8, 8, 8, 8, 8, 8,
            16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16,
            16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16,
            16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16, 16,
            24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24,
            24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24,
            24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24,
            24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24, 24,
            32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32,
            32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32,
            32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32,
            32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32,
            40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40,
            40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40,
            40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40, 40,
            48, 48, 48, 48, 48, 48, 48, 48, 48, 48, 48, 48, 48, 48, 48, 56,
            0, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
            3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3,
            3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3,
            3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3,
            3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3,
            4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4,
            4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4,
            4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4,
            4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4,
            5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5,
            5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5,
            5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5,
            6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 6, 7,
    });

    static final int TRANSFORM_UPPERCASE_FIRST = 10;
    static final int TRANSFORM_UPPERCASE_ALL = 11;
    static final int TRANSFORM_OMIT_FIRST_1 = 12;
    static final int TRANSFORM_OMIT_FIRST_9 = 20;
    static final int TRANSFORM_OMIT_LAST_9 = 9;

    /** The 121 word transforms (RFC 7932 appendix B): prefix, type, suffix. */
    private static final Object[] TRANSFORMS_DATA = {
            "", 0, "",
            "", 0, " ",
            " ", 0, " ",
            "", 12, "",
            "", 10, " ",
            "", 0, " the ",
            " ", 0, "",
            "s ", 0, " ",
            "", 0, " of ",
            "", 10, "",
            "", 0, " and ",
            "", 13, "",
            "", 1, "",
            ", ", 0, " ",
            "", 0, ", ",
            " ", 10, " ",
            "", 0, " in ",
            "", 0, " to ",
            "e ", 0, " ",
            "", 0, "\"",
            "", 0, ".",
            "", 0, "\">",
            "", 0, "\n",
            "", 3, "",
            "", 0, "]",
            "", 0, " for ",
            "", 14, "",
            "", 2, "",
            "", 0, " a ",
            "", 0, " that ",
            " ", 10, "",
            "", 0, ". ",
            ".", 0, "",
            " ", 0, ", ",
            "", 15, "",
            "", 0, " with ",
            "", 0, "'",
            "", 0, " from ",
            "", 0, " by ",
            "", 16, "",
            "", 17, "",
            " the ", 0, "",
            "", 4, "",
            "", 0, ". The ",
            "", 11, "",
            "", 0, " on ",
            "", 0, " as ",
            "", 0, " is ",
            "", 7, "",
            "", 1, "ing ",
            "", 0, "\n\t",
            "", 0, ":",
            " ", 0, ". ",
            "", 0, "ed ",
            "", 20, "",
            "", 18, "",
            "", 6, "",
            "", 0, "(",
            "", 10, ", ",
            "", 8, "",
            "", 0, " at ",
            "", 0, "ly ",
            " the ", 0, " of ",
            "", 5, "",
            "", 9, "",
            " ", 10, ", ",
            "", 10, "\"",
            ".", 0, "(",
            "", 11, " ",
            "", 10, "\">",
            "", 0, "=\"",
            " ", 0, ".",
            ".com/", 0, "",
            " the ", 0, " of the ",
            "", 10, "'",
            "", 0, ". This ",
            "", 0, ",",
            ".", 0, " ",
            "", 10, "(",
            "", 10, ".",
            "", 0, " not ",
            " ", 0, "=\"",
            "", 0, "er ",
            " ", 11, " ",
            "", 0, "al ",
            " ", 11, "",
            "", 0, "='",
            "", 11, "\"",
            "", 10, ". ",
            " ", 0, "(",
            "", 0, "ful ",
            " ", 10, ". ",
            "", 0, "ive ",
            "", 0, "less ",
            "", 11, "'",
            "", 0, "est ",
            " ", 10, ".",
            "", 11, "\">",
            " ", 0, "='",
            "", 10, ",",
            "", 0, "ize ",
            "", 11, ".",
            "\u00c2\u00a0", 0, "",
            " ", 0, ",",
            "", 10, "=\"",
            "", 11, "=\"",
            "", 0, "ous ",
            "", 11, ", ",
            "", 10, "='",
            " ", 10, ",",
            " ", 11, "=\"",
            " ", 11, ", ",
            "", 11, ",",
            "", 11, "(",
            "", 11, ". ",
            " ", 11, ".",
            "", 11, "='",
            " ", 11, ". ",
            " ", 10, "=\"",
            " ", 11, "='",
            " ", 10, "='",
    };

    static final int NUM_TRANSFORMS = TRANSFORMS_DATA.length / 3;
    static final byte[][] TRANSFORM_PREFIX = new byte[NUM_TRANSFORMS][];
    static final int[] TRANSFORM_TYPE = new int[NUM_TRANSFORMS];
    static final byte[][] TRANSFORM_SUFFIX = new byte[NUM_TRANSFORMS][];

    static {
        for (int i = 0; i < NUM_TRANSFORMS; i++) {
            TRANSFORM_PREFIX[i] = latin1((String) TRANSFORMS_DATA[3 * i]);
            TRANSFORM_TYPE[i] = (Integer) TRANSFORMS_DATA[3 * i + 1];
            TRANSFORM_SUFFIX[i] = latin1((String) TRANSFORMS_DATA[3 * i + 2]);
        }
    }

    /** log2 of the number of dictionary words of each length (RFC 7932 appendix A). */
    static final int[] DICTIONARY_SIZE_BITS_BY_LENGTH = {
            0, 0, 0, 0, 10, 10, 11, 11, 10, 10, 10, 10, 10, 9, 9, 8, 7, 7, 8, 7, 7, 6, 6, 5, 5
    };
    static final int MIN_WORD_LENGTH = 4;
    static final int MAX_WORD_LENGTH = 24;
    static final int[] DICTIONARY_OFFSETS_BY_LENGTH = new int[MAX_WORD_LENGTH + 2];
    static final int DICTIONARY_SIZE = 122784;

    static {
        for (int len = 0; len <= MAX_WORD_LENGTH; len++) {
            int bits = DICTIONARY_SIZE_BITS_BY_LENGTH[len];
            DICTIONARY_OFFSETS_BY_LENGTH[len + 1] = DICTIONARY_OFFSETS_BY_LENGTH[len] + (bits == 0 ? 0 : len << bits);
        }
    }

    /** Returns the static dictionary, loading it on first use. */
    static byte[] dictionary() throws IOException {
        byte[] data = DictionaryHolder.DATA;
        if (data == null) {
            throw new IOException("brotli static dictionary resource is missing");
        }
        return data;
    }

    private static final class DictionaryHolder {
        static final byte[] DATA = load();

        private static byte[] load() {
            InputStream in = Tables.class.getResourceAsStream("dictionary.bin");
            if (in == null) {
                return null;
            }
            try (DataInputStream data = new DataInputStream(in)) {
                byte[] result = new byte[DICTIONARY_SIZE];
                data.readFully(result);
                if (data.read() != -1) {
                    return null;
                }
                return result;
            } catch (IOException e) {
                return null;
            }
        }
    }

    private static byte[] toBytes(int[] values) {
        byte[] result = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            result[i] = (byte) values[i];
        }
        return result;
    }

    private static byte[] latin1(String s) {
        byte[] result = new byte[s.length()];
        for (int i = 0; i < result.length; i++) {
            result[i] = (byte) s.charAt(i);
        }
        return result;
    }
}
