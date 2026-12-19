package dev.srwi.gintype.extension.multiglide;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Unit tests for Gboard DynamicLm protobuf iteration/merging, persistent learned words,
 * and normal-typing trailing word extraction (MG-17).
 */
public class GboardDynamicLmAndLearningTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @After
    public void tearDown() {
        GboardMultiGlideDictionaryManager.resetPersistedStateForTests();
    }

    @Test
    public void dynamicLmIterationParsesPaginatedNgramsAndMergesIntoCompactedTrie() {
        byte[] ngram1 = GboardDynamicLmReader.encodeNgramForTest("Turjo", "", 5, 1700000000L);
        byte[] ngram2 = GboardDynamicLmReader.encodeNgramForTest("Turjo", "hey there", 3, 1700000001L);
        byte[] invalidToken = GboardDynamicLmReader.encodeNgramForTest("<UNK>", "", 10, 1700000002L);
        byte[] tokenPage1 = new byte[] { 0x01, 0x02, 0x03, 0x04 };

        byte[] page1 = buildResponse(tokenPage1, ngram1, invalidToken);
        byte[] page2 = buildResponse(null, ngram2);

        final int[] calls = { 0 };
        final boolean[] closed = { false };
        GboardDynamicLmReader.NativeBridge fakeBridge = new GboardDynamicLmReader.NativeBridge() {
            @Override
            public boolean open(byte[] descriptorBytes) {
                return descriptorBytes != null && descriptorBytes.length > 0;
            }

            @Override
            public byte[] iterate(byte[] requestBytes) {
                calls[0]++;
                if (calls[0] == 1) return page1;
                if (calls[0] == 2) return page2;
                return null;
            }

            @Override
            public void close(byte[] descriptorBytes) {
                closed[0] = true;
            }
        };

        GboardDynamicLmReader.DynamicLmEntries result = GboardDynamicLmReader.readWithBridge(
                fakeBridge,
                "/tmp/userhistory.lm",
                GboardDynamicLmReader.LM_TYPE_USER_HISTORY,
                "en",
                "US");

        assertTrue("DynamicLm handle must be closed", closed[0]);
        assertEquals(2, calls[0]);
        assertEquals(2, result.entries.size());
        assertEquals("Turjo", result.entries.get(0).word);
        assertEquals(5, result.entries.get(0).count);
        assertEquals("hey there", result.entries.get(1).context);

        MultiGlideTrie trie = new MultiGlideTrie(1024);
        trie.insert("hello", 200, "hello", false);
        trie.compact();
        MultiGlideBigramTable bigrams = new MultiGlideBigramTable();

        int merged = GboardDynamicLmReader.mergeIntoPack(result, trie, bigrams, "en", false);
        trie.compact();

        assertEquals(2, merged);
        assertTrue("Learned word 'Turjo' must be present in trie", trie.lookupFrequency("turjo") >= 124);
        int node = trie.findNode("turjo");
        assertTrue(node > 0);
        List<MultiGlideTrie.WordForm> forms = trie.getWordForms(node);
        assertNotNull(forms);
        assertEquals("Turjo", forms.get(0).displayWord);
        assertTrue(forms.get(0).isProperNoun);
        assertTrue("Bigram 'there -> Turjo' should be recorded", bigrams.score("there", "Turjo") > 0f);
    }

    @Test
    public void dynamicLmIterationStopsOnRepeatedToken() {
        byte[] ngram = GboardDynamicLmReader.encodeNgramForTest("GinType", "", 2, 1L);
        byte[] stuckToken = new byte[] { 0x7F, 0x00, 0x11 };
        byte[] stuckPage = buildResponse(stuckToken, ngram);

        final int[] calls = { 0 };
        GboardDynamicLmReader.NativeBridge stuckBridge = new GboardDynamicLmReader.NativeBridge() {
            @Override
            public boolean open(byte[] descriptorBytes) {
                return true;
            }

            @Override
            public byte[] iterate(byte[] requestBytes) {
                calls[0]++;
                return stuckPage;
            }

            @Override
            public void close(byte[] descriptorBytes) {
            }
        };

        GboardDynamicLmReader.DynamicLmEntries result = GboardDynamicLmReader.readWithBridge(
                stuckBridge, "/tmp/userhistory.lm", GboardDynamicLmReader.LM_TYPE_USER_HISTORY, "en", "");
        assertEquals("Should break on repeated token after 2 iterations", 2, calls[0]);
        assertEquals(2, result.entries.size());
    }

    @Test
    public void isValidLearnedWordFiltersNoiseAndAllowsRealWords() {
        assertTrue(GboardDynamicLmReader.isValidLearnedWord("Turjo"));
        assertTrue(GboardDynamicLmReader.isValidLearnedWord("don't"));
        assertTrue(GboardDynamicLmReader.isValidLearnedWord("Rheinland-Pfalz"));
        assertTrue(GboardDynamicLmReader.isValidLearnedWord("Müller"));

        assertFalse(GboardDynamicLmReader.isValidLearnedWord(null));
        assertFalse(GboardDynamicLmReader.isValidLearnedWord("a"));
        assertFalse(GboardDynamicLmReader.isValidLearnedWord("<UNK>"));
        assertFalse(GboardDynamicLmReader.isValidLearnedWord("_prefix"));
        assertFalse(GboardDynamicLmReader.isValidLearnedWord("word123"));
        assertFalse(GboardDynamicLmReader.isValidLearnedWord("-hyphen"));
        assertFalse(GboardDynamicLmReader.isValidLearnedWord("hyphen-"));
    }

    @Test
    public void persistedCommitsRoundTripPreservesCapitalizationAndThreshold() throws Exception {
        GboardMultiGlideDictionaryManager.resetPersistedStateForTests();
        // Record "Turjo" twice (meets PERSONAL_MERGE_MIN_COUNT = 2) and "OnceOnly" once.
        GboardMultiGlideDictionaryManager.recordCommittedWord(null, "Turjo", "en");
        GboardMultiGlideDictionaryManager.recordCommittedWord(null, "turjo", "en");
        GboardMultiGlideDictionaryManager.recordCommittedWord(null, "OnceOnly", "en");

        File file = new File(tempFolder.getRoot(), "multiglide_learned_words.tsv");
        GboardMultiGlideDictionaryManager.savePersistedCommitsToFile(file);
        assertTrue(file.isFile());

        // Simulate Gboard process restart.
        GboardMultiGlideDictionaryManager.resetPersistedStateForTests();
        GboardMultiGlideDictionaryManager.loadPersistedCommitsFromFile(file);

        MultiGlideTrie trie = new MultiGlideTrie(1024);
        GboardMultiGlideDictionaryManager.applyRecordedCommitsForTest(trie, "en", false);
        trie.compact();

        assertTrue("Turjo must survive restart and merge into trie", trie.lookupFrequency("turjo") >= 128);
        assertEquals("Turjo", trie.getWordForms(trie.findNode("turjo")).get(0).displayWord);
        assertEquals("Single-commit word should not merge yet", 0, trie.lookupFrequency("onceonly"));
    }

    @Test
    public void extractTrailingWordPairHandlesNormalTypingAndGuardsAgainstDoubleCount() {
        assertArrayEquals(
                new String[] { "Turjo", "Hello" },
                GboardMultiGlideRuntime.extractTrailingWordPair("Hello Turjo"));
        assertArrayEquals(
                new String[] { "Turjo", null },
                GboardMultiGlideRuntime.extractTrailingWordPair("Turjo"));
        assertArrayEquals(
                new String[] { "Turjo", null },
                GboardMultiGlideRuntime.extractTrailingWordPair("Hello, Turjo"));
        assertNull(
                "Trailing space must not re-record previous word",
                GboardMultiGlideRuntime.extractTrailingWordPair("Hello Turjo "));
        assertNull(
                "Email/handle fragment must be skipped",
                GboardMultiGlideRuntime.extractTrailingWordPair("user@turjo"));
        assertNull(
                "Alphanumeric token must be skipped",
                GboardMultiGlideRuntime.extractTrailingWordPair("pass123word"));
        assertNull(GboardMultiGlideRuntime.extractTrailingWordPair(""));
        assertNull(GboardMultiGlideRuntime.extractTrailingWordPair(null));
    }

    private static byte[] buildResponse(byte[] token, byte[]... ngrams) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (token != null && token.length > 0) {
            writeBytesField(out, 1, token);
        }
        for (byte[] ng : ngrams) {
            writeBytesField(out, 2, ng);
        }
        return out.toByteArray();
    }

    private static void writeBytesField(ByteArrayOutputStream out, int fieldNum, byte[] bytes) {
        writeVarint(out, ((long) fieldNum << 3) | 2L);
        writeVarint(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        long v = value;
        while ((v & ~0x7FL) != 0L) {
            out.write((int) ((v & 0x7FL) | 0x80L));
            v >>>= 7;
        }
        out.write((int) v);
    }
}
