package videoops_api.workspace;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class FileNamesTest {
    static final UUID JOB = UUID.fromString("11111111-2222-3333-4444-555555555555");

    @Test void keepsOrdinaryNames() {
        assertEquals("summer-sale.mp4", FileNames.sanitize("summer-sale.mp4"));
        assertEquals("Summer Sale (final).mp4", FileNames.sanitize("Summer Sale (final).mp4"));
    }

    @Test void stripsWindowsAndUnixPaths() {
        assertEquals("clip.mp4", FileNames.sanitize("C:\\fakepath\\clip.mp4"));
        assertEquals("clip.mp4", FileNames.sanitize("../../etc/clip.mp4"));
        assertNull(FileNames.sanitize("folder/"));
    }

    @Test void removesControlAndBidiCharacters() {
        assertEquals("ab.mp4", FileNames.sanitize("a\u0000b.mp4"));
        // U+202E (right-to-left override) can disguise an extension.
        assertEquals("invoicefdp.mp4", FileNames.sanitize("invoice\u202Efdp.mp4"));
        assertEquals("a b.mp4", FileNames.sanitize("a\r\n\tb.mp4"));
    }

    @Test void keepsUnicodeLettersAndNormalizesToNfc() {
        assertEquals("गर्मी सेल.mp4", FileNames.sanitize("गर्मी सेल.mp4"));
        assertEquals("\u00C9t\u00E9.mp4", FileNames.sanitize("E\u0301te\u0301.mp4"));
        assertEquals("夏のセール 🎉.mp4", FileNames.sanitize("夏のセール 🎉.mp4"));
    }

    @Test void replacesReservedCharactersAndCollapsesSpaces() {
        assertEquals("a_b_c_.mp4", FileNames.sanitize("a<b>c\".mp4"));
        assertEquals("a b.mp4", FileNames.sanitize("  a \u00A0  b.mp4  "));
        assertEquals("hidden.mp4", FileNames.sanitize("...hidden.mp4..."));
    }

    @Test void emptyOrUnusableNamesBecomeNull() {
        assertNull(FileNames.sanitize(null));
        assertNull(FileNames.sanitize(""));
        assertNull(FileNames.sanitize("   "));
        assertNull(FileNames.sanitize("..."));
        assertNull(FileNames.sanitize("\u0000\u202E"));
    }

    @Test void limitsLengthWithoutSplittingSurrogatePairs() {
        String longName = "🎉".repeat(250);
        String result = FileNames.sanitize(longName);
        assertEquals(FileNames.MAX_LENGTH, result.codePointCount(0, result.length()));
        assertFalse(Character.isHighSurrogate(result.charAt(result.length() - 1)));
        assertEquals(200, FileNames.sanitize("a".repeat(500)).length());
    }

    @Test void downloadNameUsesBaseAndPreset() {
        assertEquals("summer-sale-vertical.mp4", FileNames.downloadName("summer-sale.mp4", "VERTICAL", JOB));
        assertEquals("clip.final-square.mp4", FileNames.downloadName("clip.final.mov", "SQUARE", JOB));
        assertEquals("noext-landscape.mp4", FileNames.downloadName("noext", "LANDSCAPE", JOB));
    }

    @Test void downloadNameFallsBackWithoutStoredName() {
        assertEquals("videoops-" + JOB + ".mp4", FileNames.downloadName(null, "VERTICAL", JOB));
        assertEquals("videoops-" + JOB + ".mp4", FileNames.downloadName(".mp4", "VERTICAL", JOB));
    }

    @Test void asciiNameHasPlainFilenameOnly() {
        assertEquals("attachment; filename=\"summer sale-vertical.mp4\"",
            FileNames.contentDisposition("summer sale-vertical.mp4", JOB));
    }

    @Test void unicodeNameGetsAsciiFallbackAndRfc5987Value() {
        String header = FileNames.contentDisposition("Été sale-vertical.mp4", JOB);
        assertEquals("attachment; filename=\"Ete sale-vertical.mp4\"; "
            + "filename*=UTF-8''%C3%89t%C3%A9%20sale-vertical.mp4", header);
    }

    @Test void nonLatinNameFallsBackToJobIdForAsciiPart() {
        String header = FileNames.contentDisposition("सेल-vertical.mp4", JOB);
        assertTrue(header.startsWith("attachment; filename=\"vertical.mp4\"; filename*=UTF-8''%E0%A4%B8"), header);
        String onlyNonLatin = FileNames.contentDisposition("सेल.mp4", JOB);
        assertTrue(onlyNonLatin.startsWith("attachment; filename=\"videoops-" + JOB + ".mp4\"; filename*=UTF-8''"), onlyNonLatin);
    }

    @Test void headerValueIsAlwaysAscii() {
        String header = FileNames.contentDisposition("夏のセール 🎉-vertical.mp4", JOB);
        assertTrue(header.chars().allMatch(c -> c >= 0x20 && c < 0x7f), header);
    }
}