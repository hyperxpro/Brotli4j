/*
 *    Copyright (c) 2020-2025, Aayush Atharva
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
package com.aayushatharva.brotli4j.decoder;

import com.aayushatharva.brotli4j.common.annotations.Local;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;

import java.io.IOException;

/**
 * Directly decompresses data using {@link Decoder#decompress(byte[])}
 */
@Local
public final class DirectDecompress {
    private final DecoderJNI.Status resultStatus;
    private byte[] decompressedData;
    private ByteBuf byteBuf;

    DirectDecompress(DecoderJNI.Status resultStatus, byte[] decompressedData, ByteBuf byteBuf) {
        this.resultStatus = resultStatus;
        this.decompressedData = decompressedData;
        this.byteBuf = byteBuf;
    }

    /**
     * Initiate direct decompression of data
     *
     * @param compressedData Compressed data as Byte Array
     * @return {@link DirectDecompress} Instance
     * @throws IOException In case of some error during decompression
     */
    public static DirectDecompress decompress(byte[] compressedData) throws IOException {
        return Decoder.decompress(compressedData);
    }

    /**
     * Initiate direct decompression of data, failing if the decompressed
     * output would exceed {@code maxOutputSize} bytes. Use to mitigate
     * decompression bombs.
     *
     * @param compressedData Compressed data as Byte Array
     * @param maxOutputSize  cap on total decompressed bytes; {@code 0} for no cap
     * @return {@link DirectDecompress} Instance
     * @throws IOException If output exceeds {@code maxOutputSize}, or other decoding error
     */
    public static DirectDecompress decompress(byte[] compressedData, int maxOutputSize) throws IOException {
        return Decoder.decompress(compressedData, maxOutputSize);
    }

    /**
     * Decodes the given data with an output cap, optionally accepting
     * large-window brotli streams with windows up to 1 GiB. Only enable
     * {@code largeWindow} for trusted input: {@code maxOutputSize} does not
     * limit the memory allocated for the window.
     *
     * @param compressedData compressed data
     * @param maxOutputSize  cap on total decompressed bytes; {@code 0} for no cap
     * @param largeWindow    {@code true} to accept large-window streams
     * @return {@link DirectDecompress} instance
     * @throws IOException If an error occurs during decoding, or output exceeds {@code maxOutputSize}
     * @see Decoder#decompress(byte[], int, boolean)
     */
    public static DirectDecompress decompress(byte[] compressedData, int maxOutputSize, boolean largeWindow) throws IOException {
        return Decoder.decompress(compressedData, maxOutputSize, largeWindow);
    }

    /**
     * Decodes the given data with an output cap, optionally accepting
     * large-window brotli streams with a limited window size.
     *
     * @param compressedData compressed data
     * @param maxOutputSize  cap on total decompressed bytes; {@code 0} for no cap
     * @param largeWindow    {@code true} to accept large-window streams
     * @param maxWindowBits  base-2 logarithm of the largest accepted window, from 24 (16 MiB)
     *                       to 30 (1 GiB); ignored if {@code largeWindow} is {@code false}
     * @return {@link DirectDecompress} instance
     * @throws IOException              If an error occurs during decoding, or output exceeds {@code maxOutputSize}
     * @throws IllegalArgumentException If {@code largeWindow} is set and {@code maxWindowBits} is out of range
     * @see Decoder#decompress(byte[], int, boolean, int)
     */
    public static DirectDecompress decompress(byte[] compressedData, int maxOutputSize, boolean largeWindow,
                                              int maxWindowBits) throws IOException {
        return Decoder.decompress(compressedData, maxOutputSize, largeWindow, maxWindowBits);
    }

    /**
     * Get the result of decompression.
     *
     * @return {@link DecoderJNI.Status}
     */
    public DecoderJNI.Status getResultStatus() {
        return resultStatus;
    }

    /**
     * Get decompressed data.
     *
     * @return {@code byte} array if decompression was successful else {@code null}
     */
    public byte[] getDecompressedData() {
        // If byte array is null but bytebuffer is not null
        // then convert bytebuffer to byte array and return.
        if (decompressedData == null && byteBuf != null) {
            this.decompressedData = ByteBufUtil.getBytes(byteBuf);
        }
        return decompressedData;
    }

    /**
     * Get decompressed data.
     *
     * @return {@link ByteBuf} if decompression was successful else {@code null}
     */
    public ByteBuf getDecompressedDataByteBuf() {
        if (byteBuf == null && decompressedData != null) {
            this.byteBuf = Unpooled.wrappedBuffer(decompressedData);
        }
        return byteBuf;
    }
}
