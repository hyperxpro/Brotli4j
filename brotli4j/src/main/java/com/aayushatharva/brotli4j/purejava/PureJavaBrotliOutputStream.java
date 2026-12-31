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

/**
 * An {@link OutputStream} that brotli-compresses everything written to it,
 * using {@link PureJavaEncoder}'s pure Java encoder (no native library).
 *
 * <p>Input is buffered and encoded in blocks of 1 MiB. {@link #flush()}
 * encodes the buffered input early, so that everything written so far can be
 * decoded, at some cost in compression. {@link #close()} finishes the brotli
 * stream and closes the underlying stream; {@link #finish()} finishes it
 * without closing.
 *
 * <p>This class is not thread-safe.
 */
public final class PureJavaBrotliOutputStream extends OutputStream {
    private final OutputStream out;
    private final StreamEncoder encoder;
    private final byte[] single = new byte[1];
    private boolean finished;
    private boolean closed;

    /**
     * Creates a stream with the default quality and window.
     *
     * @param out receives the brotli stream
     */
    public PureJavaBrotliOutputStream(OutputStream out) {
        this(out, PureJavaEncoder.DEFAULT_QUALITY, PureJavaEncoder.DEFAULT_WINDOW);
    }

    /**
     * Creates a stream.
     *
     * @param out     receives the brotli stream
     * @param quality 0 (fastest) to 11 (smallest output)
     * @param lgwin   base-2 logarithm of the window size, 10 to 24
     */
    public PureJavaBrotliOutputStream(OutputStream out, int quality, int lgwin) {
        if (out == null) {
            throw new NullPointerException("out");
        }
        PureJavaEncoder.checkParameters(quality, lgwin);
        this.out = out;
        this.encoder = new StreamEncoder(quality, lgwin, -1);
        this.encoder.startStream();
    }

    @Override
    public void write(int b) throws IOException {
        single[0] = (byte) b;
        write(single, 0, 1);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        if (off < 0 || len < 0 || len > b.length - off) {
            throw new IndexOutOfBoundsException();
        }
        ensureOpen();
        encoder.write(b, off, len, out);
    }

    /**
     * Encodes the buffered input and flushes the underlying stream, so that
     * everything written so far can be decoded.
     */
    @Override
    public void flush() throws IOException {
        ensureOpen();
        encoder.flush(out);
        out.flush();
    }

    /**
     * Finishes the brotli stream without closing the underlying stream. No
     * more data can be written afterwards.
     *
     * @throws IOException if writing fails
     */
    public void finish() throws IOException {
        if (!finished) {
            finished = true;
            encoder.finish(out);
            out.flush();
        }
    }

    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            finish();
        } finally {
            out.close();
        }
    }

    private void ensureOpen() throws IOException {
        if (finished) {
            throw new IOException("stream is finished");
        }
    }
}
