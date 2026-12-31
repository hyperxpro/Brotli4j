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
 * An {@link InputStream} that decompresses a brotli stream read from another
 * stream, using {@link PureJavaDecoder}'s pure Java decoder (no native
 * library).
 *
 * <p>Data is decoded one meta-block at a time, as it is read. A meta-block
 * holds at most 16 MiB of output, which bounds the memory used for buffering.
 * The underlying stream is read in blocks, so this stream may read past the
 * end of the brotli stream. Invalid input makes {@code read} throw an
 * {@link IOException}, possibly after some of the output has been returned.
 *
 * <p>This class is not thread-safe.
 */
public final class PureJavaBrotliInputStream extends InputStream {
    private final InputStream in;
    private final StreamDecoder decoder;
    private final OutputBuffer buffer = new OutputBuffer();
    private boolean eof;
    /** The error that stopped decoding; later reads fail too. */
    private IOException failure;
    private boolean closed;

    /**
     * Creates a stream that decompresses {@code in}.
     *
     * @param in the brotli stream
     */
    public PureJavaBrotliInputStream(InputStream in) {
        this(in, 0, false);
    }

    /**
     * Creates a stream that decompresses {@code in}, with a cap on the output.
     *
     * @param in            the brotli stream
     * @param maxOutputSize cap on decompressed bytes; {@code 0} for no cap
     * @param largeWindow   {@code true} to accept large-window streams (RFC 9841)
     */
    public PureJavaBrotliInputStream(InputStream in, long maxOutputSize, boolean largeWindow) {
        if (in == null) {
            throw new NullPointerException("in");
        }
        if (maxOutputSize < 0) {
            throw new IllegalArgumentException("maxOutputSize must not be negative");
        }
        this.in = in;
        this.decoder = new StreamDecoder(new BitReader(in), buffer, maxOutputSize, largeWindow);
    }

    @Override
    public int read() throws IOException {
        if (!fill()) {
            return -1;
        }
        return buffer.data[buffer.start++] & 0xFF;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (off < 0 || len < 0 || len > b.length - off) {
            throw new IndexOutOfBoundsException();
        }
        if (len == 0) {
            ensureOpen();
            return 0;
        }
        if (!fill()) {
            return -1;
        }
        int n = Math.min(len, buffer.end - buffer.start);
        System.arraycopy(buffer.data, buffer.start, b, off, n);
        buffer.start += n;
        return n;
    }

    @Override
    public long skip(long n) throws IOException {
        long skipped = 0;
        while (skipped < n && fill()) {
            int k = (int) Math.min(n - skipped, buffer.end - buffer.start);
            buffer.start += k;
            skipped += k;
        }
        return skipped;
    }

    /** The number of decompressed bytes that can be read without decoding more input. */
    @Override
    public int available() throws IOException {
        ensureOpen();
        return buffer.end - buffer.start;
    }

    @Override
    public void close() throws IOException {
        if (!closed) {
            closed = true;
            buffer.data = new byte[0];
            buffer.start = buffer.end = 0;
            in.close();
        }
    }

    /** Decodes until there is output to read; returns {@code false} at the end of the stream. */
    private boolean fill() throws IOException {
        ensureOpen();
        while (buffer.start == buffer.end) {
            if (eof) {
                return false;
            }
            if (failure != null) {
                throw new IOException(failure.getMessage(), failure);
            }
            buffer.start = buffer.end = 0;
            try {
                if (!decoder.decodeNext()) {
                    eof = true;
                }
            } catch (IOException | RuntimeException e) {
                failure = e instanceof IOException ? (IOException) e : new IOException(e);
                throw failure;
            }
        }
        return true;
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("stream is closed");
        }
    }

    /** Receives the decoder's output; {@code data[start, end)} is not read yet. */
    private static final class OutputBuffer extends OutputStream {
        byte[] data = new byte[1 << 16];
        int start;
        int end;

        @Override
        public void write(int b) {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            if (len > data.length - end) {
                int unread = end - start;
                if (len > data.length - unread) {
                    byte[] bigger = new byte[Math.max(data.length * 2, unread + len)];
                    System.arraycopy(data, start, bigger, 0, unread);
                    data = bigger;
                } else {
                    System.arraycopy(data, start, data, 0, unread);
                }
                start = 0;
                end = unread;
            }
            System.arraycopy(b, off, data, end, len);
            end += len;
        }
    }
}
