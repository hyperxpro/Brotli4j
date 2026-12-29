/* Copyright 2017 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT
*/
package com.aayushatharva.brotli4j.decoder;

import com.aayushatharva.brotli4j.common.annotations.Local;
import com.aayushatharva.brotli4j.common.annotations.Upstream;

import java.io.IOException;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.util.ArrayList;

/**
 * Base class for InputStream / Channel implementations.
 */
@Upstream
@Local
public class Decoder implements AutoCloseable {
    private static final ByteBuffer EMPTY_BUFFER = ByteBuffer.allocate(0);
    private final ReadableByteChannel source;
    private final DecoderJNI.Wrapper decoder;
    ByteBuffer buffer;
    boolean closed;
    boolean eager;

    /**
     * Creates a Decoder wrapper.
     *
     * @param source          underlying source
     * @param inputBufferSize read buffer size
     * @throws IOException If any failure during initialization
     */
    public Decoder(ReadableByteChannel source, int inputBufferSize)
            throws IOException {
        this(source, inputBufferSize, 0);
    }

    /**
     * Creates a Decoder wrapper with a per-pull output cap.
     *
     * @param source             underlying source
     * @param inputBufferSize    read buffer size
     * @param maxOutputChunkSize per-pull output cap in bytes; {@code 0} for no cap
     * @throws IOException If any failure during initialization
     */
    @Local
    public Decoder(ReadableByteChannel source, int inputBufferSize, int maxOutputChunkSize)
            throws IOException {
        if (inputBufferSize <= 0) {
            throw new IllegalArgumentException("buffer size must be positive");
        }
        if (source == null) {
            throw new NullPointerException("source can not be null");
        }
        this.source = source;
        this.decoder = new DecoderJNI.Wrapper(inputBufferSize, maxOutputChunkSize);
    }

    /**
     * Decodes the given data buffer.
     *
     * @param data byte array of data to be decoded
     * @return {@link DirectDecompress} instance
     * @throws IOException If an error occurs during decoding
     */
    @Local
    public static DirectDecompress decompress(byte[] data) throws IOException {
        return decompress(data, 0);
    }

    /**
     * Decodes the given data buffer, failing if decompressed output would
     * exceed {@code maxOutputSize} bytes. Use to mitigate decompression bombs.
     *
     * @param data          byte array of data to be decoded
     * @param maxOutputSize cap on total decompressed bytes; {@code 0} for no cap
     * @return {@link DirectDecompress} instance
     * @throws IOException If an error occurs during decoding, or output exceeds {@code maxOutputSize}
     */
    @Local
    public static DirectDecompress decompress(byte[] data, int maxOutputSize) throws IOException {
        return decompress(data, maxOutputSize, false);
    }

    /**
     * Decodes the given data buffer with an output cap, optionally accepting
     * large-window brotli streams.
     *
     * <p>
     * Large-window streams (RFC 9841 / RFC 7932 extension) may use windows up to
     * 1 GiB and are rejected by default. Only enable this for trusted input: a
     * tiny stream can make the decoder allocate the full 1 GiB, and
     * {@code maxOutputSize} does not prevent that. For untrusted input use
     * {@link #decompress(byte[], int, boolean, int)}.
     *
     * @param data          byte array of data to be decoded
     * @param maxOutputSize cap on total decompressed bytes; {@code 0} for no cap
     * @param largeWindow   {@code true} to accept large-window streams
     * @return {@link DirectDecompress} instance
     * @throws IOException If an error occurs during decoding, or output exceeds {@code maxOutputSize}
     */
    @Local
    public static DirectDecompress decompress(byte[] data, int maxOutputSize, boolean largeWindow) throws IOException {
        return decompress(data, maxOutputSize, largeWindow, 30);
    }

    /**
     * Decodes the given data buffer with an output cap, optionally accepting
     * large-window brotli streams with a limited window size.
     *
     * <p>
     * A stream that declares a window larger than {@code 1 << maxWindowBits}
     * bytes is rejected with {@link DecoderJNI.Status#ERROR} before its window
     * is allocated.
     *
     * @param data          byte array of data to be decoded
     * @param maxOutputSize cap on total decompressed bytes; {@code 0} for no cap
     * @param largeWindow   {@code true} to accept large-window streams
     * @param maxWindowBits base-2 logarithm of the largest accepted window, from 24 (16 MiB)
     *                      to 30 (1 GiB); ignored if {@code largeWindow} is {@code false}
     * @return {@link DirectDecompress} instance
     * @throws IOException              If an error occurs during decoding, or output exceeds {@code maxOutputSize}
     * @throws IllegalArgumentException If {@code largeWindow} is set and {@code maxWindowBits} is out of range
     */
    @Local
    public static DirectDecompress decompress(byte[] data, int maxOutputSize, boolean largeWindow, int maxWindowBits)
            throws IOException {
        DecoderJNI.Wrapper decoder = new DecoderJNI.Wrapper(data.length);
        ArrayList<byte[]> output = new ArrayList<>();
        int totalOutputSize = 0;
        try {
            if (largeWindow) {
                decoder.enableLargeWindow(maxWindowBits);
            }
            decoder.getInputBuffer().put(data);
            decoder.push(data.length);
            while (decoder.getStatus() != DecoderJNI.Status.DONE) {
                switch (decoder.getStatus()) {
                    case OK:
                        decoder.push(0);
                        break;

                    case NEEDS_MORE_OUTPUT:
                        ByteBuffer buffer = maxOutputSize > 0
                                ? decoder.pull(Math.max(1, maxOutputSize - totalOutputSize))
                                : decoder.pull();
                        byte[] chunk = new byte[buffer.remaining()];
                        buffer.get(chunk);
                        output.add(chunk);
                        totalOutputSize += chunk.length;
                        if (maxOutputSize > 0 && totalOutputSize >= maxOutputSize
                                && decoder.getStatus() == DecoderJNI.Status.NEEDS_MORE_OUTPUT) {
                            throw new IOException("decompressed size exceeds maximum size " + maxOutputSize);
                        }
                        break;

                    case NEEDS_MORE_INPUT:
                        // Give decoder a chance to process the remaining of the buffered byte.
                        decoder.push(0);
                        // If decoder still needs input, this means that stream is truncated.
                        if (decoder.getStatus() == DecoderJNI.Status.NEEDS_MORE_INPUT) {
                            return new DirectDecompress(decoder.getStatus(), null, null);
                        }
                        break;

                    default:
                        return new DirectDecompress(decoder.getStatus(), null, null);
                }
            }
        } finally {
            decoder.destroy();
        }
        if (output.size() == 1) {
            return new DirectDecompress(decoder.getStatus(), output.get(0), null);
        }
        byte[] result = new byte[totalOutputSize];
        int offset = 0;
        for (byte[] chunk : output) {
            System.arraycopy(chunk, 0, result, offset, chunk.length);
            offset += chunk.length;
        }
        return new DirectDecompress(decoder.getStatus(), result, null);
    }

    /**
     * Enables decoding of large-window brotli streams with windows up to 1 GiB.
     * Must be called before any data is read.
     *
     * <p>
     * A tiny stream can make the decoder allocate the full 1 GiB, whatever the
     * per-pull output cap, so only use this for trusted input. Otherwise use
     * {@link #enableLargeWindow(int)}.
     *
     * @throws IOException           if the native decoder rejects the parameter
     * @throws IllegalStateException if decoding has started or the decoder is closed
     */
    @Local
    public void enableLargeWindow() throws IOException {
        decoder.enableLargeWindow();
    }

    /**
     * Enables decoding of large-window brotli streams with windows up to
     * {@code 1 << maxWindowBits} bytes. Must be called before any data is read.
     * Streams that declare a larger window fail as corrupted input before the
     * window is allocated.
     *
     * @param maxWindowBits base-2 logarithm of the largest accepted window, from 24 (16 MiB) to 30 (1 GiB)
     * @throws IOException              if the native decoder rejects the parameter
     * @throws IllegalArgumentException if {@code maxWindowBits} is out of range
     * @throws IllegalStateException    if decoding has started or the decoder is closed
     */
    @Local
    public void enableLargeWindow(int maxWindowBits) throws IOException {
        decoder.enableLargeWindow(maxWindowBits);
    }

    @Upstream
    private void fail(String message) throws IOException {
        try {
            close();
        } catch (IOException ex) {
            /* Ignore */
        }
        throw new IOException(message);
    }

    @Upstream
    void attachDictionary(ByteBuffer dictionary) throws IOException {
        if (!decoder.attachDictionary(dictionary)) {
            fail("failed to attach dictionary");
        }
    }

    @Upstream
    public void enableEagerOutput() {
        this.eager = true;
    }

    /**
     * Continue decoding.
     *
     * @return -1 if stream is finished, or number of bytes available in read buffer (> 0)
     */
    @Upstream
    int decode() throws IOException {
        while (true) {
            if (buffer != null) {
                if (!buffer.hasRemaining()) {
                    buffer = null;
                } else {
                    return buffer.remaining();
                }
            }

            switch (decoder.getStatus()) {
                case DONE:
                    return -1;

                case OK:
                    decoder.push(0);
                    break;

                case NEEDS_MORE_INPUT:
                    // In "eager" more pulling preempts pushing.
                    if (eager && decoder.hasOutput()) {
                        buffer = decoder.pull();
                        break;
                    }
                    ByteBuffer inputBuffer = decoder.getInputBuffer();
                    ((Buffer) inputBuffer).clear();
                    int bytesRead = source.read(inputBuffer);
                    if (bytesRead == -1) {
                        fail("unexpected end of input");
                    }
                    if (bytesRead == 0) {
                        // No input data is currently available.
                        buffer = EMPTY_BUFFER;
                        return 0;
                    }
                    decoder.push(bytesRead);
                    break;

                case NEEDS_MORE_OUTPUT:
                    buffer = decoder.pull();
                    break;

                default:
                    fail("corrupted input");
            }
        }
    }

    @Upstream
    void discard(int length) {
        ((Buffer) buffer).position(buffer.position() + length);
        if (!buffer.hasRemaining()) {
            buffer = null;
        }
    }

    @Upstream
    int consume(ByteBuffer dst) {
        ByteBuffer slice = buffer.slice();
        int limit = Math.min(slice.remaining(), dst.remaining());
        ((Buffer) slice).limit(limit);
        dst.put(slice);
        discard(limit);
        return limit;
    }

    @Override
    @Upstream
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        decoder.destroy();
        source.close();
    }

    /** Decodes the given data buffer starting at offset till length. */
    @Upstream
    public static byte[] decompress(byte[] data, int offset, int length) throws IOException {
        DecoderJNI.Wrapper decoder = new DecoderJNI.Wrapper(length);
        ArrayList<byte[]> output = new ArrayList<>();
        int totalOutputSize = 0;
        try {
            decoder.getInputBuffer().put(data, offset, length);
            decoder.push(length);
            while (decoder.getStatus() != DecoderJNI.Status.DONE) {
                switch (decoder.getStatus()) {
                    case OK:
                        decoder.push(0);
                        break;

                    case NEEDS_MORE_OUTPUT:
                        ByteBuffer buffer = decoder.pull();
                        byte[] chunk = new byte[buffer.remaining()];
                        buffer.get(chunk);
                        output.add(chunk);
                        totalOutputSize += chunk.length;
                        break;

                    case NEEDS_MORE_INPUT:
                        // Give decoder a chance to process the remaining of the buffered byte.
                        decoder.push(0);
                        // If decoder still needs input, this means that stream is truncated.
                        if (decoder.getStatus() == DecoderJNI.Status.NEEDS_MORE_INPUT) {
                            throw new IOException("corrupted input");
                        }
                        break;

                    default:
                        throw new IOException("corrupted input");
                }
            }
        } finally {
            decoder.destroy();
        }
        if (output.size() == 1) {
            return output.get(0);
        }
        byte[] result = new byte[totalOutputSize];
        int resultOffset = 0;
        for (byte[] chunk : output) {
            System.arraycopy(chunk, 0, result, resultOffset, chunk.length);
            resultOffset += chunk.length;
        }
        return result;
    }

    /**
     * Decodes the given data buffer starting at offset till length, failing
     * if decompressed output would exceed {@code maxOutputSize} bytes. Use to
     * mitigate decompression bombs.
     *
     * @param data          source byte array
     * @param offset        offset within {@code data}
     * @param length        compressed length
     * @param maxOutputSize cap on total decompressed bytes; {@code 0} for no cap
     * @return decompressed bytes
     * @throws IOException if input is corrupted, or output exceeds {@code maxOutputSize}
     */
    @Local
    public static byte[] decompress(byte[] data, int offset, int length, int maxOutputSize) throws IOException {
        DecoderJNI.Wrapper decoder = new DecoderJNI.Wrapper(length);
        ArrayList<byte[]> output = new ArrayList<>();
        int totalOutputSize = 0;
        try {
            decoder.getInputBuffer().put(data, offset, length);
            decoder.push(length);
            while (decoder.getStatus() != DecoderJNI.Status.DONE) {
                switch (decoder.getStatus()) {
                    case OK:
                        decoder.push(0);
                        break;

                    case NEEDS_MORE_OUTPUT:
                        ByteBuffer buffer = maxOutputSize > 0
                                ? decoder.pull(Math.max(1, maxOutputSize - totalOutputSize))
                                : decoder.pull();
                        byte[] chunk = new byte[buffer.remaining()];
                        buffer.get(chunk);
                        output.add(chunk);
                        totalOutputSize += chunk.length;
                        if (maxOutputSize > 0 && totalOutputSize >= maxOutputSize
                                && decoder.getStatus() == DecoderJNI.Status.NEEDS_MORE_OUTPUT) {
                            throw new IOException("decompressed size exceeds maximum size " + maxOutputSize);
                        }
                        break;

                    case NEEDS_MORE_INPUT:
                        decoder.push(0);
                        if (decoder.getStatus() == DecoderJNI.Status.NEEDS_MORE_INPUT) {
                            throw new IOException("corrupted input");
                        }
                        break;

                    default:
                        throw new IOException("corrupted input");
                }
            }
        } finally {
            decoder.destroy();
        }
        if (output.size() == 1) {
            return output.get(0);
        }
        byte[] result = new byte[totalOutputSize];
        int resultOffset = 0;
        for (byte[] chunk : output) {
            System.arraycopy(chunk, 0, result, resultOffset, chunk.length);
            resultOffset += chunk.length;
        }
        return result;
    }
}
