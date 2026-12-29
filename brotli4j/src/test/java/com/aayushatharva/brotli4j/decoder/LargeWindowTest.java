/*
 *   Copyright (c) 2020-2026, Aayush Atharva
 *
 *   Brotli4j licenses this file to you under the
 *   Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */
package com.aayushatharva.brotli4j.decoder;

import com.aayushatharva.brotli4j.Brotli4jLoader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LargeWindowTest {
    private static final String[] STREAMS = {
        "1159fd7f047e67821d3bc54a87d99742506f452497204674a990c656043d56216084fc931cf52200",
        "115efd7f047e67821d3bc54a87d99742506f452497204674a990c656043d56216084fc931cf52200"
    };

    private static byte[] hex(String value) {
        byte[] result = new byte[value.length() / 2];
        for (int i = 0; i < result.length; i++) {
            result[i] = (byte) Integer.parseInt(value.substring(i * 2, i * 2 + 2), 16);
        }
        return result;
    }

    private static byte[] expected() {
        byte[] text = "Brotli PDF stream\n".getBytes(StandardCharsets.US_ASCII);
        byte[] result = new byte[text.length * 4096];
        for (int i = 0; i < 4096; i++) {
            System.arraycopy(text, 0, result, i * text.length, text.length);
        }
        return result;
    }

    @BeforeAll
    static void load() { Brotli4jLoader.ensureAvailability(); }

    @Test
    void largeWindowIsOptInAndHonorsOutputCap() throws Exception {
        for (String encoded : STREAMS) {
            byte[] data = hex(encoded);
            assertEquals(DecoderJNI.Status.ERROR, DirectDecompress.decompress(data).getResultStatus());
            DirectDecompress result = DirectDecompress.decompress(data, expected().length, true);
            assertEquals(DecoderJNI.Status.DONE, result.getResultStatus());
            assertArrayEquals(expected(), result.getDecompressedData());
            assertThrows(IOException.class, () -> DirectDecompress.decompress(data, 64, true));
        }
    }

    @Test
    void streamingAcceptsOneByteInputAndBoundedPulls() throws Exception {
        for (String encoded : STREAMS) {
            try (BrotliInputStream stream = new BrotliInputStream(new ByteArrayInputStream(hex(encoded)), 1, 17)) {
                stream.enableLargeWindow();
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                byte[] buffer = new byte[7];
                int count;
                while ((count = stream.read(buffer)) != -1) { output.write(buffer, 0, count); }
                assertArrayEquals(expected(), output.toByteArray());
            }
        }
    }

    @Test
    void windowLimitRejectsLargerWindows() throws Exception {
        byte[] window25 = hex(STREAMS[0]);
        byte[] window30 = hex(STREAMS[1]);
        assertEquals(DecoderJNI.Status.ERROR,
            DirectDecompress.decompress(window25, 0, true, 24).getResultStatus());
        assertEquals(DecoderJNI.Status.ERROR,
            DirectDecompress.decompress(window30, 0, true, 29).getResultStatus());
        assertArrayEquals(expected(), DirectDecompress.decompress(window25, 0, true, 25).getDecompressedData());
        assertArrayEquals(expected(), DirectDecompress.decompress(window30, 0, true, 30).getDecompressedData());
        for (int bufferSize : new int[]{1, 2, 64}) {
            try (BrotliInputStream stream = new BrotliInputStream(new ByteArrayInputStream(window30), bufferSize)) {
                stream.enableLargeWindow(25);
                assertThrows(IOException.class, stream::read);
            }
            try (BrotliInputStream stream = new BrotliInputStream(new ByteArrayInputStream(window25), bufferSize)) {
                stream.enableLargeWindow(25);
                assertEquals('B', stream.read());
            }
        }
    }

    @Test
    void windowLimitIsCheckedBeforeNativeDecoding() throws Exception {
        DecoderJNI.Wrapper decoder = new DecoderJNI.Wrapper(1);
        try {
            decoder.enableLargeWindow(24);
            decoder.getInputBuffer().put(0, (byte) 0x11);
            decoder.push(1);
            assertEquals(DecoderJNI.Status.NEEDS_MORE_INPUT, decoder.getStatus());
            decoder.getInputBuffer().put(0, (byte) 0x5e);
            decoder.push(1);
            assertEquals(DecoderJNI.Status.ERROR, decoder.getStatus());
            assertFalse(decoder.hasOutput());
        } finally { decoder.destroy(); }
    }

    @Test
    void windowLimitMustBeInRange() throws Exception {
        for (int bits : new int[]{-1, 0, 23, 31}) {
            assertThrows(IllegalArgumentException.class,
                () -> DirectDecompress.decompress(hex(STREAMS[0]), 0, true, bits));
        }
    }

    @Test
    void channelConfigurationIsSafeAgainstConcurrentClose() throws Exception {
        ByteBuffer dictionary = ByteBuffer.allocateDirect(64);
        for (int i = 0; i < 2000; i++) {
            BrotliDecoderChannel channel = new BrotliDecoderChannel(
                Channels.newChannel(new ByteArrayInputStream(hex(STREAMS[0]))));
            Thread closer = new Thread(() -> {
                try { channel.close(); } catch (IOException e) { throw new UncheckedIOException(e); }
            });
            closer.start();
            try {
                channel.enableLargeWindow(25);
                channel.attachDictionary(dictionary);
            } catch (IllegalStateException expected) { /* The channel was closed first. */ }
            closer.join();
            assertFalse(channel.isOpen());
            assertThrows(IllegalStateException.class, channel::enableLargeWindow);
            assertThrows(IllegalStateException.class, () -> channel.attachDictionary(dictionary));
        }
    }

    @Test
    void cannotEnableAfterInputOrDestruction() throws Exception {
        DecoderJNI.Wrapper decoder = new DecoderJNI.Wrapper(1);
        try {
            decoder.getInputBuffer().put((byte) 0x11);
            decoder.push(1);
            assertThrows(IllegalStateException.class, decoder::enableLargeWindow);
        } finally { decoder.destroy(); }
        assertThrows(IllegalStateException.class, decoder::enableLargeWindow);
    }

    @Test
    void truncationAndInvalidWindowNeverReportDone() throws Exception {
        for (String encoded : STREAMS) {
            byte[] data = hex(encoded);
            for (int length = 0; length < data.length; length++) {
                try {
                    assertNotEquals(DecoderJNI.Status.DONE,
                        DirectDecompress.decompress(Arrays.copyOf(data, length), 0, true).getResultStatus());
                } catch (IOException expected) { /* An incomplete stream may fail initialization. */ }
            }
        }
        assertEquals(DecoderJNI.Status.ERROR,
            DirectDecompress.decompress(new byte[]{0x11, 0x1f}, 0, true).getResultStatus());
    }
}
