/* Copyright 2017 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT
*/
package com.aayushatharva.brotli4j.decoder;

import com.aayushatharva.brotli4j.common.annotations.Local;
import com.aayushatharva.brotli4j.common.annotations.Upstream;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ReadableByteChannel;

/**
 * ReadableByteChannel that wraps native brotli decoder.
 */
@Upstream
public class BrotliDecoderChannel extends Decoder implements ReadableByteChannel {
    /**
     * The default internal buffer size used by the decoder.
     */
    private static final int DEFAULT_BUFFER_SIZE = 16384;

    private final Object mutex = new Object();

    /**
     * Creates a BrotliDecoderChannel.
     *
     * @param source underlying source
     * @throws IOException If any failure during initialization
     */
    public BrotliDecoderChannel(ReadableByteChannel source) throws IOException {
        this(source, DEFAULT_BUFFER_SIZE);
    }

    /**
     * Creates a BrotliDecoderChannel.
     *
     * @param source     underlying source
     * @param bufferSize intermediate buffer size
     * @throws IOException If any failure during initialization
     */
    public BrotliDecoderChannel(ReadableByteChannel source, int bufferSize) throws IOException {
        super(source, bufferSize);
    }

    /**
     * Creates a BrotliDecoderChannel with a per-pull output cap.
     *
     * @param source             underlying source
     * @param bufferSize         intermediate buffer size
     * @param maxOutputChunkSize per-pull output cap in bytes; {@code 0} for no cap
     * @throws IOException If any failure during initialization
     */
    @Local
    public BrotliDecoderChannel(ReadableByteChannel source, int bufferSize, int maxOutputChunkSize) throws IOException {
        super(source, bufferSize, maxOutputChunkSize);
    }

    @Override
    public void attachDictionary(ByteBuffer dictionary) throws IOException {
        synchronized (mutex) {
            super.attachDictionary(dictionary);
        }
    }

    @Local
    @Override
    public void enableLargeWindow() throws IOException {
        synchronized (mutex) {
            super.enableLargeWindow();
        }
    }

    @Local
    @Override
    public void enableLargeWindow(int maxWindowBits) throws IOException {
        synchronized (mutex) {
            super.enableLargeWindow(maxWindowBits);
        }
    }

    @Override
    public boolean isOpen() {
        synchronized (mutex) {
            return !closed;
        }
    }

    @Override
    public void close() throws IOException {
        synchronized (mutex) {
            super.close();
        }
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
        synchronized (mutex) {
            if (closed) {
                throw new ClosedChannelException();
            }
            int result = 0;
            while (dst.hasRemaining()) {
                int outputSize = decode();
                if (outputSize <= 0) {
                    return result == 0 ? outputSize : result;
                }
                result += consume(dst);
            }
            return result;
        }
    }
}
