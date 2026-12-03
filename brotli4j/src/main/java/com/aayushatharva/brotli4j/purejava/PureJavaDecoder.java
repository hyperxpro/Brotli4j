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

/**
 * A brotli decoder written in pure Java (RFC 7932).
 *
 * <p>Unlike the rest of Brotli4j, this class does not use JNI: it needs no
 * native library and works on any platform that runs Java 8 or later. It is
 * slower than the native decoder, so prefer
 * {@link com.aayushatharva.brotli4j.decoder.Decoder} where native libraries are
 * available. For an {@link InputStream} that decompresses, see
 * {@link PureJavaBrotliInputStream}.
 *
 * <p>Large-window brotli streams (RFC 9841) are rejected unless
 * {@code largeWindow} is {@code true}. Such streams may use a window of up to
 * 1 GiB, which the decoder allocates as output grows.
 *
 * <p>All methods are thread-safe; each call uses its own decoder state.
 */
public final class PureJavaDecoder {

    private PureJavaDecoder() {
    }

    /**
     * Decompresses a complete brotli stream.
     *
     * @param data compressed data
     * @return decompressed data
     * @throws IOException if the data is not a valid brotli stream
     */
    public static byte[] decompress(byte[] data) throws IOException {
        return decompress(data, 0, false);
    }

    /**
     * Decompresses a complete brotli stream, failing if the output would
     * exceed {@code maxOutputSize} bytes. Use to mitigate decompression bombs.
     *
     * @param data          compressed data
     * @param maxOutputSize cap on decompressed bytes; {@code 0} for no cap
     * @return decompressed data
     * @throws IOException if the data is not a valid brotli stream, or the
     *                     output exceeds {@code maxOutputSize}
     */
    public static byte[] decompress(byte[] data, int maxOutputSize) throws IOException {
        return decompress(data, maxOutputSize, false);
    }

    /**
     * Decompresses a complete brotli stream, optionally accepting large-window
     * streams.
     *
     * @param data          compressed data
     * @param maxOutputSize cap on decompressed bytes; {@code 0} for no cap
     * @param largeWindow   {@code true} to accept large-window streams
     * @return decompressed data
     * @throws IOException if the data is not a valid brotli stream, is followed
     *                     by extra bytes, or the output exceeds {@code maxOutputSize}
     */
    public static byte[] decompress(byte[] data, int maxOutputSize, boolean largeWindow) throws IOException {
        if (data == null) {
            throw new NullPointerException("data");
        }
        BitReader br = new BitReader(data, 0, data.length);
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(Math.max(32L, data.length * 4L), 1 << 20));
        new StreamDecoder(br, out, maxOutputSize, largeWindow).decode();
        if (br.hasRemainingInput()) {
            throw new IOException("Invalid brotli stream: unused data after end of stream");
        }
        return out.toByteArray();
    }

    /**
     * Decompresses a brotli stream from {@code in} to {@code out}.
     *
     * <p>The decoder reads {@code in} in blocks, so it may read past the end
     * of the brotli stream. Neither stream is closed.
     *
     * @param in  compressed input
     * @param out receives the decompressed output
     * @return the number of decompressed bytes
     * @throws IOException if the input is not a valid brotli stream, or reading
     *                     or writing fails
     */
    public static long decompress(InputStream in, OutputStream out) throws IOException {
        return decompress(in, out, 0, false);
    }

    /**
     * Decompresses a brotli stream from {@code in} to {@code out}, failing if
     * the output would exceed {@code maxOutputSize} bytes.
     *
     * <p>The decoder reads {@code in} in blocks, so it may read past the end
     * of the brotli stream. Neither stream is closed. If decoding fails, part
     * of the output may already have been written.
     *
     * @param in            compressed input
     * @param out           receives the decompressed output
     * @param maxOutputSize cap on decompressed bytes; {@code 0} for no cap
     * @param largeWindow   {@code true} to accept large-window streams
     * @return the number of decompressed bytes
     * @throws IOException if the input is not a valid brotli stream, the output
     *                     exceeds {@code maxOutputSize}, or reading or writing fails
     */
    public static long decompress(InputStream in, OutputStream out, long maxOutputSize, boolean largeWindow)
            throws IOException {
        if (in == null) {
            throw new NullPointerException("in");
        }
        if (out == null) {
            throw new NullPointerException("out");
        }
        StreamDecoder decoder = new StreamDecoder(new BitReader(in), out, maxOutputSize, largeWindow);
        decoder.decode();
        return decoder.outputSize();
    }
}
