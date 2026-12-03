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
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class PureJavaEncoderTest {

    private static byte[] sampleText;

    @BeforeAll
    static void load() throws IOException {
        Brotli4jLoader.ensureAvailability();
        try (InputStream in = PureJavaEncoderTest.class.getClassLoader().getResourceAsStream("sample_data.txt")) {
            sampleText = readAll(in);
        }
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

    private static List<byte[]> inputs() {
        Random random = new Random(7);
        List<byte[]> inputs = new ArrayList<>();
        inputs.add(new byte[0]);
        inputs.add(new byte[]{'x'});
        inputs.add("abc".getBytes(StandardCharsets.US_ASCII));
        inputs.add("abcdabcdabcdabcdabcd".getBytes(StandardCharsets.US_ASCII));
        inputs.add(sampleText);
        inputs.add(Arrays.copyOf(sampleText, 777));

        byte[] randomBytes = new byte[50_000];
        random.nextBytes(randomBytes);
        inputs.add(randomBytes);

        byte[] fewSymbols = new byte[100_000];
        for (int i = 0; i < fewSymbols.length; i++) {
            fewSymbols[i] = (byte) "ab".charAt(random.nextInt(2));
        }
        inputs.add(fewSymbols);

        inputs.add(new byte[200_000]);

        byte[] mixed = new byte[150_000];
        for (int i = 0; i < mixed.length; i++) {
            mixed[i] = (i / 1000) % 2 == 0 ? (byte) random.nextInt() : sampleText[i % sampleText.length];
        }
        inputs.add(mixed);

        StringBuilder unicode = new StringBuilder();
        for (int i = 0; i < 1000; i++) {
            unicode.append("Ærlig talt, ørret på ålen — ").append("日本語のテキスト ").append(i % 13).append('\n');
        }
        inputs.add(unicode.toString().getBytes(StandardCharsets.UTF_8));

        // Words from the static dictionary, with capitals, spaces and punctuation.
        StringBuilder words = new StringBuilder();
        String[] vocabulary = {"the ", "The ", "Information", "time", "Time.", "people, ", " and ", "World\n",
                "\"Home\"", "<a href=\"", "Software ", "of the ", "zxqv", "Développement "};
        for (int i = 0; i < 3000; i++) {
            words.append(vocabulary[random.nextInt(vocabulary.length)]);
        }
        inputs.add(words.toString().getBytes(StandardCharsets.UTF_8));
        return inputs;
    }

    private static void assertDecodes(byte[] expected, byte[] compressed, String what) throws IOException {
        DirectDecompress nativeResult = DirectDecompress.decompress(compressed);
        if (nativeResult.getResultStatus() != DecoderJNI.Status.DONE) {
            fail("native decoder rejected output for " + what + ": " + nativeResult.getResultStatus());
        }
        byte[] nativeDecoded = nativeResult.getDecompressedData();
        if (!Arrays.equals(expected, nativeDecoded == null ? new byte[0] : nativeDecoded)) {
            fail("native decoder output differs for " + what);
        }
        if (!Arrays.equals(expected, PureJavaDecoder.decompress(compressed))) {
            fail("pure Java decoder output differs for " + what);
        }
    }

    @Test
    void outputDecodesWithNativeAndPureJavaDecoders() throws IOException {
        int[] qualities = {0, 1, 2, 4, 6, 9, 10, 11};
        int[] windows = {10, 16, 22, 24};
        for (byte[] input : inputs()) {
            for (int quality : qualities) {
                for (int window : windows) {
                    byte[] compressed = PureJavaEncoder.compress(input, quality, window);
                    assertDecodes(input, compressed,
                            "length " + input.length + ", quality " + quality + ", window " + window);
                }
            }
        }
    }

    @Test
    void streamingAcrossBlocksAndSmallWindow() throws IOException {
        // Several 1 MiB blocks, with a window smaller than a block.
        byte[] input = new byte[3 * StreamEncoder.BLOCK_SIZE + 12345];
        Random random = new Random(99);
        for (int i = 0; i < input.length; i += sampleText.length) {
            System.arraycopy(sampleText, 0, input, i, Math.min(sampleText.length, input.length - i));
            if (i + 100 < input.length) {
                input[i + random.nextInt(100)] ^= 1;
            }
        }
        for (int window : new int[]{16, 22}) {
            InputStream chunky = new FilterInputStream(new ByteArrayInputStream(input)) {
                private final Random r = new Random(5);

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    return super.read(b, off, Math.min(len, 1 + r.nextInt(70_000)));
                }
            };
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            long read = PureJavaEncoder.compress(chunky, out, 5, window);
            assertEquals(input.length, read);
            assertDecodes(input, out.toByteArray(), "stream with window " + window);
            // A 64 KiB window cannot reach the previous copy of the 80 KB text; a 4 MiB window can.
            int maxSize = window == 16 ? input.length / 5 : input.length / 50;
            assertTrue(out.size() < maxSize, "compressed size " + out.size() + " with window " + window);
        }

        // The byte[] API splits input into the same blocks.
        assertDecodes(input, PureJavaEncoder.compress(input, 1, 24), "array");
        // Cost-based parsing rewinds the hash chains for each block.
        assertDecodes(input, PureJavaEncoder.compress(input, 10, 16), "array, quality 10");
    }

    @Test
    void streamingEmptyInput() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertEquals(0, PureJavaEncoder.compress(new ByteArrayInputStream(new byte[0]), out));
        assertDecodes(new byte[0], out.toByteArray(), "empty stream");
    }

    @Test
    void compressesText() throws IOException {
        byte[] compressed = PureJavaEncoder.compress(sampleText);
        byte[] nativeCompressed = Encoder.compress(sampleText);
        assertDecodes(sampleText, compressed, "sample text");
        // Simpler than the native encoder, but still much smaller than the input.
        assertTrue(compressed.length < sampleText.length / 3,
                "compressed " + compressed.length + " of " + sampleText.length
                        + " (native: " + nativeCompressed.length + ")");
    }

    @Test
    void costBasedParsingCompressesBetter() throws IOException {
        byte[] greedy = PureJavaEncoder.compress(sampleText, 9, 22);
        byte[] costBased = PureJavaEncoder.compress(sampleText, 11, 22);
        assertDecodes(sampleText, costBased, "quality 11");
        assertTrue(costBased.length < greedy.length * 97 / 100,
                costBased.length + " bytes at quality 11, " + greedy.length + " at quality 9");
    }

    @Test
    void splitsSymbolsIntoBlockTypes() {
        // Random symbols, alternately from the first and second half of the alphabet.
        Random random = new Random(11);
        int stretch = 5000;
        int[] symbols = new int[8 * stretch];
        for (int i = 0; i < symbols.length; i++) {
            symbols[i] = (i / stretch % 2) * 13 + random.nextInt(13);
        }
        BlockSplitter split = BlockSplitter.split(symbols, symbols.length, 26, 544, 100, 70, 28.1, 10);
        assertEquals(2, split.numTypes);
        int wrong = 0;
        for (int i = 0; i < symbols.length; i++) {
            if (split.types[i] != i / stretch % 2) {
                wrong++;
            }
        }
        assertTrue(wrong < symbols.length / 100, wrong + " symbols in the wrong block");
    }

    @Test
    void blockSplittingOnMixedContent() throws IOException {
        // Stretches of differently distributed data, so that literals,
        // commands and distances all get several block types.
        Random random = new Random(11);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int part = 0; part < 24; part++) {
            switch (part % 3) {
                case 0:
                    out.write(sampleText, part * 2000, 10_000);
                    break;
                case 1:
                    for (int i = 0; i < 10_000; i++) {
                        out.write(random.nextInt(4) == 0 ? random.nextInt(256) : 'a' + random.nextInt(3));
                    }
                    break;
                default:
                    for (int i = 0; i < 2_000; i++) {
                        out.write(i % 7 == 0 ? random.nextInt(256) : out.size() % 251);
                        out.write(random.nextInt(16));
                    }
                    break;
            }
        }
        byte[] input = out.toByteArray();
        boolean split = false;
        for (int quality : new int[]{10, 11}) {
            byte[] compressed = PureJavaEncoder.compress(input, quality, 22);
            assertDecodes(input, compressed, "mixed content, quality " + quality);
            StreamDecoder decoder = new StreamDecoder(new BitReader(compressed, 0, compressed.length),
                    new ByteArrayOutputStream(), 0, false);
            decoder.decodeNext();
            for (int category = 0; category < 3; category++) {
                split |= decoder.numBlockTypes[category] > 1;
            }
        }
        assertTrue(split, "no block types");
    }

    @Test
    void usesStaticDictionary() throws IOException {
        // Short text without repeats: only the static dictionary can compress it much.
        byte[] text = ("The International Conference on Information Technology took place in "
                + "Washington. Participants discussed security, management and development of "
                + "software, and presented results about performance.").getBytes(StandardCharsets.US_ASCII);
        byte[] withDictionary = PureJavaEncoder.compress(text, 5, 22);
        byte[] withoutDictionary = PureJavaEncoder.compress(text, 3, 22);
        assertDecodes(text, withDictionary, "dictionary text");
        assertTrue(withDictionary.length < withoutDictionary.length * 3 / 4,
                withDictionary.length + " bytes with dictionary, " + withoutDictionary.length + " without");
    }

    @Test
    void incompressibleDataIsStored() throws IOException {
        byte[] random = new byte[300_000];
        new Random(3).nextBytes(random);
        byte[] compressed = PureJavaEncoder.compress(random);
        assertDecodes(random, compressed, "random data");
        assertTrue(compressed.length <= random.length + 16, "compressed size " + compressed.length);
    }

    @Test
    void outputStreamWithMixedWritesAndFlushes() throws IOException {
        byte[] input = new byte[StreamEncoder.BLOCK_SIZE * 2 + 5000];
        for (int i = 0; i < input.length; i += sampleText.length) {
            System.arraycopy(sampleText, 0, input, i, Math.min(sampleText.length, input.length - i));
        }
        Random random = new Random(11);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (PureJavaBrotliOutputStream brotli = new PureJavaBrotliOutputStream(out, 6, 18)) {
            int position = 0;
            while (position < input.length) {
                int kind = random.nextInt(10);
                if (kind == 0) {
                    brotli.write(input[position++]);
                } else {
                    int n = Math.min(input.length - position, 1 + random.nextInt(kind < 5 ? 100 : 300_000));
                    brotli.write(input, position, n);
                    position += n;
                }
                if (random.nextInt(20) == 0) {
                    brotli.flush();
                    // Everything written so far must be decodable now.
                    assertArrayEquals(Arrays.copyOf(input, position), decodeAvailable(out.toByteArray()));
                }
            }
        }
        assertDecodes(input, out.toByteArray(), "output stream");
    }

    @Test
    void outputStreamLifecycle() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PureJavaBrotliOutputStream brotli = new PureJavaBrotliOutputStream(out);
        brotli.finish();
        assertThrows(IOException.class, () -> brotli.write(1));
        brotli.close();
        brotli.close();
        assertDecodes(new byte[0], out.toByteArray(), "empty output stream");

        ByteArrayOutputStream flushedOnly = new ByteArrayOutputStream();
        try (PureJavaBrotliOutputStream s = new PureJavaBrotliOutputStream(flushedOnly)) {
            s.flush();
            s.flush();
        }
        assertDecodes(new byte[0], flushedOnly.toByteArray(), "flush without data");
    }

    /** Decodes a possibly unfinished stream with the native decoder, returning all available output. */
    private static byte[] decodeAvailable(byte[] compressed) throws IOException {
        DecoderJNI.Wrapper decoder = new DecoderJNI.Wrapper(Math.max(1, compressed.length));
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        try {
            decoder.getInputBuffer().put(compressed);
            decoder.push(compressed.length);
            while (true) {
                if (decoder.hasOutput() || decoder.getStatus() == DecoderJNI.Status.NEEDS_MORE_OUTPUT) {
                    ByteBuffer chunk = decoder.pull();
                    byte[] bytes = new byte[chunk.remaining()];
                    chunk.get(bytes);
                    result.write(bytes);
                } else if (decoder.getStatus() == DecoderJNI.Status.OK) {
                    decoder.push(0);
                } else {
                    break;
                }
            }
            assertEquals(DecoderJNI.Status.NEEDS_MORE_INPUT, decoder.getStatus());
        } finally {
            decoder.destroy();
        }
        return result.toByteArray();
    }

    @Test
    void rejectsInvalidParameters() {
        assertThrows(IllegalArgumentException.class, () -> PureJavaEncoder.compress(sampleText, -1, 22));
        assertThrows(IllegalArgumentException.class, () -> PureJavaEncoder.compress(sampleText, 12, 22));
        assertThrows(IllegalArgumentException.class, () -> PureJavaEncoder.compress(sampleText, 5, 9));
        assertThrows(IllegalArgumentException.class, () -> PureJavaEncoder.compress(sampleText, 5, 25));
    }
}
