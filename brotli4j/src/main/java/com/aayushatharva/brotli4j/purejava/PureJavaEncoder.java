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
import java.io.InputStream;
import java.io.OutputStream;

/**
 * A brotli encoder written in pure Java (RFC 7932).
 *
 * <p>Unlike the rest of Brotli4j, this class does not use JNI: it needs no
 * native library and works on any platform that runs Java 8 or later. Its
 * output is a standard brotli stream that any brotli decoder can read.
 *
 * <p>The encoder uses LZ77 matching with hash chains; from quality 4 also
 * literal context modeling and static dictionary references; and at quality
 * 10 and 11 a parse that chooses between literals and copies by estimated
 * cost in bits, and block splitting. At the highest qualities its output is
 * still somewhat larger than that of the native encoder. Quality 10 and 11
 * are much slower than quality 9 and below.
 * Prefer {@link com.aayushatharva.brotli4j.encoder.Encoder} where native
 * libraries are available. For an {@link OutputStream} that compresses, see
 * {@link PureJavaBrotliOutputStream}.
 *
 * <p>All methods are thread-safe; each call uses its own encoder state.
 */
public final class PureJavaEncoder {

    /** The default quality, 0 (fastest) to 11 (smallest output). */
    public static final int DEFAULT_QUALITY = 11;
    /** The default (maximum) window size, as a base-2 logarithm. */
    public static final int DEFAULT_WINDOW = 22;
    /** The smallest window size, as a base-2 logarithm. */
    public static final int MIN_WINDOW = 10;
    /** The largest window size, as a base-2 logarithm. */
    public static final int MAX_WINDOW = 24;

    private PureJavaEncoder() {
    }

    /**
     * Compresses data with the default quality and window.
     *
     * @param data data to compress
     * @return a brotli stream
     */
    public static byte[] compress(byte[] data) {
        return compress(data, DEFAULT_QUALITY, DEFAULT_WINDOW);
    }

    /**
     * Compresses data.
     *
     * @param data    data to compress
     * @param quality 0 (fastest) to 11 (smallest output)
     * @param lgwin   base-2 logarithm of the maximum window size, 10 to 24;
     *                a smaller window is used when the data fits in one
     * @return a brotli stream
     */
    public static byte[] compress(byte[] data, int quality, int lgwin) {
        if (data == null) {
            throw new NullPointerException("data");
        }
        checkParameters(quality, lgwin);
        int windowBits = StreamEncoder.windowBitsFor(data.length, lgwin);
        return new StreamEncoder(quality, windowBits, data.length).compress(data);
    }

    /**
     * Compresses {@code in} to {@code out} with the default quality and window.
     * Neither stream is closed.
     *
     * @param in  data to compress
     * @param out receives the brotli stream
     * @return the number of bytes read from {@code in}
     * @throws IOException if reading or writing fails
     */
    public static long compress(InputStream in, OutputStream out) throws IOException {
        return compress(in, out, DEFAULT_QUALITY, DEFAULT_WINDOW);
    }

    /**
     * Compresses {@code in} to {@code out}. Neither stream is closed.
     *
     * <p>Input is encoded in blocks of 1 MiB. Between blocks, the encoder
     * keeps about {@code 2^lgwin} bytes plus 8 MiB up to quality 9, and about
     * {@code 9 * 2^lgwin} bytes plus 8 MiB at quality 10 and 11 (44 MiB with
     * the default window). It needs more while it encodes a block.
     *
     * @param in      data to compress
     * @param out     receives the brotli stream
     * @param quality 0 (fastest) to 11 (smallest output)
     * @param lgwin   base-2 logarithm of the window size, 10 to 24
     * @return the number of bytes read from {@code in}
     * @throws IOException if reading or writing fails
     */
    public static long compress(InputStream in, OutputStream out, int quality, int lgwin) throws IOException {
        if (in == null) {
            throw new NullPointerException("in");
        }
        if (out == null) {
            throw new NullPointerException("out");
        }
        checkParameters(quality, lgwin);
        return new StreamEncoder(quality, lgwin, -1).compress(in, out);
    }

    static void checkParameters(int quality, int lgwin) {
        if (quality < 0 || quality > 11) {
            throw new IllegalArgumentException("quality must be between 0 and 11: " + quality);
        }
        if (lgwin < MIN_WINDOW || lgwin > MAX_WINDOW) {
            throw new IllegalArgumentException("lgwin must be between 10 and 24: " + lgwin);
        }
    }
}
