/* Copyright 2017 Google Inc. All Rights Reserved.

   Distributed under MIT license.
   See file LICENSE for detail or copy at https://opensource.org/licenses/MIT
*/
package com.aayushatharva.brotli4j.decoder;

import com.aayushatharva.brotli4j.common.annotations.Local;
import com.aayushatharva.brotli4j.common.annotations.Upstream;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * JNI wrapper for brotli decoder.
 */
@Upstream
public class DecoderJNI {
    private static native ByteBuffer nativeCreate(long[] context);

    private static native void nativePush(long[] context, int length);

    private static native ByteBuffer nativePull(long[] context);

    private static native ByteBuffer nativePullBounded(long[] context, int maxBytes);

    private static native void nativeDestroy(long[] context);

    private static native boolean nativeEnableLargeWindow(long[] context);

    private static native boolean nativeAttachDictionary(long[] context, ByteBuffer dictionary);

    public enum Status {
        ERROR,
        DONE,
        NEEDS_MORE_INPUT,
        NEEDS_MORE_OUTPUT,
        OK
    }

    public static class Wrapper {
        private static final int MIN_WINDOW_LIMIT_BITS = 24;
        private static final int MAX_WINDOW_LIMIT_BITS = 30;
        private static final int LARGE_WINDOW_MARKER = 0x11;
        private static final int WINDOW_BITS_MASK = 0x3F;

        private final long[] context = new long[3];
        private final ByteBuffer inputBuffer;
        private final int maxOutputChunkSize;
        private Status lastStatus = Status.NEEDS_MORE_INPUT;
        private boolean fresh = true;
        private int maxWindowBits = MAX_WINDOW_LIMIT_BITS;
        private boolean windowChecked;
        private boolean largeWindowMarkerSeen;

        public Wrapper(int inputBufferSize) throws IOException {
            this(inputBufferSize, 0);
        }

        /**
         * Creates a Wrapper that caps every {@link #pull()} to at most
         * {@code maxOutputChunkSize} bytes. A zero-or-negative value disables
         * the cap (equivalent to the single-argument constructor).
         *
         * <p>Each pull returns a {@link ByteBuffer} whose {@code remaining()} is
         * at most {@code maxOutputChunkSize}, with remaining decoded output
         * served by subsequent pulls. This bounds only the size of each pull, not
         * the native decoder's memory, which includes a ring buffer as large as
         * the window declared in the stream: up to 16 MiB by default, and up to
         * 1 GiB with {@link #enableLargeWindow()}. Use
         * {@link #enableLargeWindow(int)} to limit the window size.
         *
         * @param inputBufferSize     size of the decoder's input buffer
         * @param maxOutputChunkSize  per-pull output cap in bytes; {@code 0} for no cap
         * @throws IOException if native decoder initialization fails
         */
        @Local
        public Wrapper(int inputBufferSize, int maxOutputChunkSize) throws IOException {
            this.maxOutputChunkSize = Math.max(maxOutputChunkSize, 0);
            this.context[1] = inputBufferSize;
            this.inputBuffer = nativeCreate(this.context);
            if (this.context[0] == 0) {
                throw new IOException("failed to initialize native brotli decoder");
            }
        }

        /**
         * Enables decoding of large-window brotli streams with windows up to
         * 1 GiB. Must be called before any input is pushed.
         *
         * <p>A tiny stream can make the native decoder allocate the full 1 GiB
         * before any output is pulled, so only use this for trusted input.
         * Otherwise use {@link #enableLargeWindow(int)}.
         *
         * @throws IOException           if the native decoder rejects the parameter
         * @throws IllegalStateException if decoding has started or the decoder is destroyed
         */
        @Local
        public void enableLargeWindow() throws IOException {
            enableLargeWindow(MAX_WINDOW_LIMIT_BITS);
        }

        /**
         * Enables decoding of large-window brotli streams with windows up to
         * {@code 1 << maxWindowBits} bytes. Must be called before any input is
         * pushed.
         *
         * <p>A stream that declares a larger window puts the decoder in the
         * {@link Status#ERROR} state before its window is allocated.
         *
         * @param maxWindowBits base-2 logarithm of the largest accepted window, from
         *                      24 (16 MiB, the limit of regular streams) to 30 (1 GiB)
         * @throws IOException              if the native decoder rejects the parameter
         * @throws IllegalArgumentException if {@code maxWindowBits} is out of range
         * @throws IllegalStateException    if decoding has started or the decoder is destroyed
         */
        @Local
        public void enableLargeWindow(int maxWindowBits) throws IOException {
            if (maxWindowBits < MIN_WINDOW_LIMIT_BITS || maxWindowBits > MAX_WINDOW_LIMIT_BITS) {
                throw new IllegalArgumentException("maxWindowBits must be between "
                        + MIN_WINDOW_LIMIT_BITS + " and " + MAX_WINDOW_LIMIT_BITS);
            }
            if (context[0] == 0) {
                throw new IllegalStateException("brotli decoder is already destroyed");
            }
            if (!fresh) {
                throw new IllegalStateException("decoding is already started");
            }
            if (!nativeEnableLargeWindow(context)) {
                throw new IOException("failed to enable large-window brotli decoding");
            }
            this.maxWindowBits = maxWindowBits;
        }

        /**
         * Checks the window size declared in the stream header, which takes the
         * first two bytes of a large-window stream. The native decoder allocates
         * the window only after it has read both.
         */
        private boolean exceedsWindowLimit(int length) {
            if (windowChecked || length == 0) {
                return false;
            }
            int index = 0;
            if (!largeWindowMarkerSeen) {
                if ((inputBuffer.get(index++) & 0xFF) != LARGE_WINDOW_MARKER) {
                    windowChecked = true;
                    return false;
                }
                largeWindowMarkerSeen = true;
            }
            if (index == length) {
                return false;
            }
            windowChecked = true;
            return (inputBuffer.get(index) & WINDOW_BITS_MASK) > maxWindowBits;
        }

        public boolean attachDictionary(ByteBuffer dictionary) {
            if (!dictionary.isDirect()) {
                throw new IllegalArgumentException("only direct buffers allowed");
            }
            if (context[0] == 0) {
                throw new IllegalStateException("brotli decoder is already destroyed");
            }
            if (!fresh) {
                throw new IllegalStateException("decoding is already started");
            }
            return nativeAttachDictionary(context, dictionary);
        }

        public void push(int length) {
            if (length < 0) {
                throw new IllegalArgumentException("negative block length");
            }
            if (context[0] == 0) {
                throw new IllegalStateException("brotli decoder is already destroyed");
            }
            if (lastStatus != Status.NEEDS_MORE_INPUT && lastStatus != Status.OK) {
                throw new IllegalStateException("pushing input to decoder in " + lastStatus + " state");
            }
            if (lastStatus == Status.OK && length != 0) {
                throw new IllegalStateException("pushing input to decoder in OK state");
            }
            fresh = false;
            if (exceedsWindowLimit(length)) {
                lastStatus = Status.ERROR;
                return;
            }
            nativePush(context, length);
            parseStatus();
        }

        private void parseStatus() {
            long status = context[1];
            if (status == 1) {
                lastStatus = Status.DONE;
            } else if (status == 2) {
                lastStatus = Status.NEEDS_MORE_INPUT;
            } else if (status == 3) {
                lastStatus = Status.NEEDS_MORE_OUTPUT;
            } else if (status == 4) {
                lastStatus = Status.OK;
            } else {
                lastStatus = Status.ERROR;
            }
        }

        public Status getStatus() {
            return lastStatus;
        }

        public ByteBuffer getInputBuffer() {
            return inputBuffer;
        }

        public boolean hasOutput() {
            return context[2] != 0;
        }

        public ByteBuffer pull() {
            if (context[0] == 0) {
                throw new IllegalStateException("brotli decoder is already destroyed");
            }
            if (lastStatus != Status.NEEDS_MORE_OUTPUT && !hasOutput()) {
                throw new IllegalStateException("pulling output from decoder in " + lastStatus + " state");
            }
            fresh = false;
            ByteBuffer result = (maxOutputChunkSize > 0)
                    ? nativePullBounded(context, maxOutputChunkSize)
                    : nativePull(context);
            parseStatus();
            return result;
        }

        /**
         * Pulls decompressed output, returning at most {@code maxBytes} bytes.
         * Use this to bound a single allocation when handling untrusted input;
         * any remaining decoded output is served by subsequent pulls.
         *
         * @param maxBytes positive upper bound on the returned buffer size
         * @return direct {@link ByteBuffer} with {@code remaining() <= maxBytes}
         */
        @Local
        public ByteBuffer pull(int maxBytes) {
            if (maxBytes <= 0) {
                throw new IllegalArgumentException("maxBytes must be positive");
            }
            if (context[0] == 0) {
                throw new IllegalStateException("brotli decoder is already destroyed");
            }
            if (lastStatus != Status.NEEDS_MORE_OUTPUT && !hasOutput()) {
                throw new IllegalStateException("pulling output from decoder in " + lastStatus + " state");
            }
            fresh = false;
            ByteBuffer result = nativePullBounded(context, maxBytes);
            parseStatus();
            return result;
        }

        /**
         * Releases native resources.
         */
        public void destroy() {
            if (context[0] == 0) {
                throw new IllegalStateException("brotli decoder is already destroyed");
            }
            nativeDestroy(context);
            context[0] = 0;
        }

    }
}
