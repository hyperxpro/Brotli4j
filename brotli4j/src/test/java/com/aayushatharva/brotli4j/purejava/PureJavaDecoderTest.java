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

import com.aayushatharva.brotli4j.Brotli4jLoader;
import com.aayushatharva.brotli4j.decoder.DecoderJNI;
import com.aayushatharva.brotli4j.decoder.DirectDecompress;
import com.aayushatharva.brotli4j.encoder.Encoder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PureJavaDecoderTest {

    /** Large-window streams (25 and 30 window bits) from issue #278. */
    private static final String[] LARGE_WINDOW_STREAMS = {
            "1159fd7f047e67821d3bc54a87d99742506f452497204674a990c656043d56216084fc931cf52200",
            "115efd7f047e67821d3bc54a87d99742506f452497204674a990c656043d56216084fc931cf52200"
    };

    private static byte[] sampleText;

    @BeforeAll
    static void load() throws IOException {
        Brotli4jLoader.ensureAvailability();
        try (InputStream in = PureJavaDecoderTest.class.getClassLoader().getResourceAsStream("sample_data.txt")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                out.write(buffer, 0, n);
            }
            sampleText = out.toByteArray();
        }
    }

    private static List<byte[]> inputs() {
        Random random = new Random(42);
        List<byte[]> inputs = new ArrayList<>();
        inputs.add(new byte[0]);
        inputs.add(new byte[]{'a'});
        inputs.add("Hello, World! HELLO world. The the THE. Hello, World!".getBytes(StandardCharsets.UTF_8));
        inputs.add(sampleText);
        inputs.add(Arrays.copyOf(sampleText, 1000));

        byte[] randomBytes = new byte[100_000];
        random.nextBytes(randomBytes);
        inputs.add(randomBytes);

        byte[] lowEntropy = new byte[300_000];
        for (int i = 0; i < lowEntropy.length; i++) {
            lowEntropy[i] = (byte) ("abcd".charAt(random.nextInt(4)) + (i % 1000 == 0 ? 1 : 0));
        }
        inputs.add(lowEntropy);

        byte[] zeros = new byte[1 << 20];
        inputs.add(zeros);

        // Repeated text, longer than the smallest windows, to exercise window wrapping.
        byte[] repeated = new byte[sampleText.length * 5];
        for (int i = 0; i < 5; i++) {
            System.arraycopy(sampleText, 0, repeated, i * sampleText.length, sampleText.length);
        }
        inputs.add(repeated);

        StringBuilder unicode = new StringBuilder();
        for (int i = 0; i < 2000; i++) {
            unicode.append("Ærlig talt, ørret på ålen — ").append("日本語のテキスト ").append(i % 7).append('\n');
        }
        inputs.add(unicode.toString().getBytes(StandardCharsets.UTF_8));
        return inputs;
    }

    @Test
    void decodesNativeEncoderOutput() throws IOException {
        int[] qualities = {0, 1, 2, 5, 9, 11};
        int[] windows = {10, 16, 22, 24};
        for (byte[] input : inputs()) {
            for (int quality : qualities) {
                for (int window : windows) {
                    for (Encoder.Mode mode : Encoder.Mode.values()) {
                        if (input.length > 200_000 && quality > 9) {
                            continue; // Keeps the test fast.
                        }
                        Encoder.Parameters params = new Encoder.Parameters()
                                .setQuality(quality).setWindow(window).setMode(mode);
                        byte[] compressed = Encoder.compress(input, params);
                        byte[] decoded = PureJavaDecoder.decompress(compressed);
                        if (!Arrays.equals(input, decoded)) {
                            fail("Mismatch for length " + input.length + ", quality " + quality
                                    + ", window " + window + ", mode " + mode);
                        }
                    }
                }
            }
        }
    }

    @Test
    void streamingDecodeWithOneByteReads() throws IOException {
        byte[] compressed = Encoder.compress(sampleText, new Encoder.Parameters().setQuality(11).setWindow(16));
        InputStream oneByteAtATime = new FilterInputStream(new ByteArrayInputStream(compressed)) {
            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                return super.read(b, off, Math.min(len, 1));
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long size = PureJavaDecoder.decompress(oneByteAtATime, out);
        assertEquals(sampleText.length, size);
        assertArrayEquals(sampleText, out.toByteArray());
    }

    @Test
    void handWrittenStreams() throws IOException {
        // Empty stream: WBITS=16, ISLAST, ISLASTEMPTY.
        assertArrayEquals(new byte[0], PureJavaDecoder.decompress(new byte[]{0x06}));
        // An empty metadata block followed by an empty last meta-block.
        assertArrayEquals(new byte[0], PureJavaDecoder.decompress(new byte[]{0x0C, 0x03}));
        // Non-zero padding bits after the last meta-block.
        assertThrows(IOException.class, () -> PureJavaDecoder.decompress(new byte[]{0x16}));
        // Empty input.
        assertThrows(IOException.class, () -> PureJavaDecoder.decompress(new byte[0]));
    }

    @Test
    void rejectsTrailingData() throws IOException {
        byte[] compressed = Encoder.compress(sampleText);
        byte[] withTrailer = Arrays.copyOf(compressed, compressed.length + 1);
        assertThrows(IOException.class, () -> PureJavaDecoder.decompress(withTrailer));
    }

    @Test
    void inputStreamWithMixedReads() throws IOException {
        // Several meta-blocks: the native encoder starts a new one every few hundred KB.
        byte[] input = new byte[3_000_000];
        Random random = new Random(21);
        for (int i = 0; i < input.length; i += sampleText.length) {
            System.arraycopy(sampleText, 0, input, i, Math.min(sampleText.length, input.length - i));
            input[Math.min(input.length - 1, i + random.nextInt(sampleText.length))] ^= 1;
        }
        byte[] compressed = Encoder.compress(input, new Encoder.Parameters().setQuality(5).setWindow(18));
        InputStream chunky = new FilterInputStream(new ByteArrayInputStream(compressed)) {
            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                return super.read(b, off, Math.min(len, 1 + random.nextInt(5000)));
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (PureJavaBrotliInputStream in = new PureJavaBrotliInputStream(chunky)) {
            byte[] chunk = new byte[100_000];
            while (true) {
                int kind = random.nextInt(4);
                if (kind == 0) {
                    int b = in.read();
                    if (b < 0) {
                        break;
                    }
                    out.write(b);
                } else if (kind == 1) {
                    long skipped = in.skip(random.nextInt(300));
                    out.write(Arrays.copyOfRange(input, out.size(), out.size() + (int) skipped));
                } else {
                    int n = in.read(chunk, 0, 1 + random.nextInt(chunk.length));
                    if (n < 0) {
                        break;
                    }
                    out.write(chunk, 0, n);
                }
            }
            assertEquals(-1, in.read());
            assertEquals(0, in.available());
        }
        assertArrayEquals(input, out.toByteArray());
    }

    @Test
    void inputStreamErrors() throws IOException {
        byte[] compressed = Encoder.compress(sampleText);
        // Output cap.
        try (InputStream in = new PureJavaBrotliInputStream(new ByteArrayInputStream(compressed), 100, false)) {
            assertThrows(IOException.class, () -> readAll(in));
            assertThrows(IOException.class, in::read);
        }
        // Truncated input.
        byte[] truncated = Arrays.copyOf(compressed, compressed.length / 2);
        try (InputStream in = new PureJavaBrotliInputStream(new ByteArrayInputStream(truncated))) {
            assertThrows(IOException.class, () -> readAll(in));
        }
        // Closed stream.
        InputStream in = new PureJavaBrotliInputStream(new ByteArrayInputStream(compressed));
        in.close();
        assertThrows(IOException.class, in::read);
        // Empty brotli stream.
        try (InputStream empty = new PureJavaBrotliInputStream(new ByteArrayInputStream(new byte[]{6}))) {
            assertEquals(-1, empty.read());
        }
    }

    @Test
    void honorsMaxOutputSize() throws IOException {
        byte[] compressed = Encoder.compress(sampleText);
        assertArrayEquals(sampleText, PureJavaDecoder.decompress(compressed, sampleText.length));
        assertThrows(IOException.class, () -> PureJavaDecoder.decompress(compressed, sampleText.length - 1));
        assertThrows(IOException.class, () -> PureJavaDecoder.decompress(compressed, 64));
    }

    @Test
    void largeWindowIsOptIn() throws IOException {
        byte[] text = "Brotli PDF stream\n".getBytes(StandardCharsets.US_ASCII);
        byte[] expected = new byte[text.length * 4096];
        for (int i = 0; i < 4096; i++) {
            System.arraycopy(text, 0, expected, i * text.length, text.length);
        }
        for (String hex : LARGE_WINDOW_STREAMS) {
            byte[] data = hex(hex);
            assertThrows(IOException.class, () -> PureJavaDecoder.decompress(data));
            assertArrayEquals(expected, PureJavaDecoder.decompress(data, 0, true));
            assertThrows(IOException.class, () -> PureJavaDecoder.decompress(data, 64, true));
        }
    }

    @Test
    void truncatedStreamsAreRejected() throws IOException {
        byte[] compressed = Encoder.compress(Arrays.copyOf(sampleText, 5000),
                new Encoder.Parameters().setQuality(11));
        for (int length = 0; length < compressed.length; length++) {
            byte[] truncated = Arrays.copyOf(compressed, length);
            assertThrows(IOException.class, () -> PureJavaDecoder.decompress(truncated), "length " + length);
        }
    }

    /**
     * Corrupts valid streams at random and checks that the pure Java decoder
     * accepts exactly the streams the native decoder accepts, with the same output.
     */
    @Test
    void agreesWithNativeDecoderOnCorruptedStreams() throws IOException {
        Random random = new Random(1234);
        List<byte[]> seeds = new ArrayList<>();
        seeds.add(Encoder.compress(Arrays.copyOf(sampleText, 3000), new Encoder.Parameters().setQuality(11)));
        seeds.add(Encoder.compress(Arrays.copyOf(sampleText, 3000), new Encoder.Parameters().setQuality(5)));
        seeds.add(Encoder.compress(Arrays.copyOf(sampleText, 500), new Encoder.Parameters().setQuality(1)));
        seeds.add(Encoder.compress("aaaaaaaaaaaaaaaaaaaabbbbbbbbbbbbbbbbbbb The".getBytes(StandardCharsets.US_ASCII),
                new Encoder.Parameters().setQuality(11).setWindow(10)));
        int accepted = 0;
        for (int iteration = 0; iteration < 20_000; iteration++) {
            byte[] data = seeds.get(iteration % seeds.size()).clone();
            int flips = 1 + random.nextInt(3);
            for (int i = 0; i < flips; i++) {
                int bit = random.nextInt(data.length * 8);
                data[bit >> 3] ^= (byte) (1 << (bit & 7));
            }
            DirectDecompress expected;
            try {
                expected = DirectDecompress.decompress(data, 1 << 20);
            } catch (IOException e) {
                expected = null; // Output limit exceeded.
            }
            byte[] actual;
            try {
                actual = PureJavaDecoder.decompress(data, 1 << 20);
            } catch (IOException e) {
                actual = null;
            }
            boolean nativeAccepted = expected != null && expected.getResultStatus() == DecoderJNI.Status.DONE;
            if (nativeAccepted != (actual != null)) {
                fail("Native decoder " + (nativeAccepted ? "accepted" : "rejected")
                        + " but pure Java decoder " + (actual != null ? "accepted" : "rejected") + ": " + hex(data));
            }
            if (nativeAccepted) {
                accepted++;
                assertArrayEquals(expected.getDecompressedData(), actual, hex(data));
            }
        }
        assertTrue(accepted > 0);
    }

    @Test
    void dictionaryMatchesRfc() throws Exception {
        byte[] dictionary = Tables.dictionary();
        assertEquals(122784, dictionary.length);
        assertEquals(122784, Tables.DICTIONARY_OFFSETS_BY_LENGTH[Tables.MAX_WORD_LENGTH + 1]);
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(dictionary);
        // SHA-256 of the RFC 7932 static dictionary.
        assertEquals("20e42eb1b511c21806d4d227d07e5dd06877d8ce7b3a817f378f313653f35c70", hex(digest));
    }

    /** Cross-checks the command tables against the reference decoder's lookup table. */
    @Test
    void commandTablesMatchReferenceDecoder() throws IOException {
        Path prefix = Paths.get("..", "brotli", "dec", "prefix_inc.h");
        assumeTrue(Files.exists(prefix), "brotli sources not available");
        String source = new String(Files.readAllBytes(prefix), StandardCharsets.US_ASCII);
        Matcher m = Pattern.compile("\\{ 0x([0-9a-f]+), 0x([0-9a-f]+), (-?\\d+), 0x([0-9a-f]+), 0x([0-9a-f]+), 0x([0-9a-f]+) }")
                .matcher(source);
        int command = 0;
        while (m.find()) {
            int cell = command >>> 6;
            int insertCode = Tables.CELL_INSERT_BASE[cell] + ((command >>> 3) & 7);
            int copyCode = Tables.CELL_COPY_BASE[cell] + (command & 7);
            String what = "command " + command;
            assertEquals(Integer.parseInt(m.group(1), 16), Tables.INSERT_LENGTH_EXTRA[insertCode], what);
            assertEquals(Integer.parseInt(m.group(2), 16), Tables.COPY_LENGTH_EXTRA[copyCode], what);
            assertEquals(command < 128 ? 0 : -1, Integer.parseInt(m.group(3)), what);
            assertEquals(Integer.parseInt(m.group(5), 16), Tables.INSERT_LENGTH_BASE[insertCode], what);
            assertEquals(Integer.parseInt(m.group(6), 16), Tables.COPY_LENGTH_BASE[copyCode], what);
            command++;
        }
        assertEquals(704, command);
    }

    private static void assertTrue(boolean condition) {
        org.junit.jupiter.api.Assertions.assertTrue(condition);
    }

    private static byte[] hex(String value) {
        byte[] result = new byte[value.length() / 2];
        for (int i = 0; i < result.length; i++) {
            result[i] = (byte) Integer.parseInt(value.substring(i * 2, i * 2 + 2), 16);
        }
        return result;
    }

    private static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) {
            sb.append(String.format("%02x", b & 0xFF));
        }
        return sb.toString();
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) != -1) {
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }
}
