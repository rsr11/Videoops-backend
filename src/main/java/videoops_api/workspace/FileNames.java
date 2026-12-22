package videoops_api.workspace;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Locale;
import java.util.UUID;

/** Sanitizes user-supplied file names and builds safe download names and Content-Disposition values. */
public final class FileNames {
    public static final int MAX_LENGTH = 200;
    private static final String RESERVED = "<>:\"|?*";
    private static final String ATTR_CHARS = "!#$&+-.^_`|~";

    private FileNames() {}

    /** Returns a display-safe name, or null when nothing usable remains. */
    public static String sanitize(String raw) {
        if (raw == null) return null;
        String name = Normalizer.normalize(raw, Normalizer.Form.NFC).replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        StringBuilder out = new StringBuilder(name.length());
        boolean pendingSpace = false;
        for (int i = 0; i < name.length(); ) {
            int cp = name.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) { pendingSpace = out.length() > 0; continue; }
            if (!allowed(cp)) continue;
            if (pendingSpace) { out.append(' '); pendingSpace = false; }
            out.appendCodePoint(RESERVED.indexOf(cp) >= 0 ? '_' : cp);
        }
        String result = trimDotsAndSpaces(truncate(out.toString(), MAX_LENGTH));
        return result.isEmpty() ? null : result;
    }

    /** "summer-sale.mp4" + VERTICAL -> "summer-sale-vertical.mp4"; no stored name -> "videoops-<jobId>.mp4". */
    public static String downloadName(String storedName, String preset, UUID jobId) {
        String base = storedName == null ? "" : storedName;
        int dot = base.lastIndexOf('.');
        if (dot >= 0) base = base.substring(0, dot);
        base = trimDotsAndSpaces(base);
        if (base.isEmpty() || preset == null) return "videoops-" + jobId + ".mp4";
        return base + "-" + preset.toLowerCase(Locale.ROOT) + ".mp4";
    }

    /** ASCII-only version of a download name for the plain filename= parameter. */
    public static String asciiFallback(String name, UUID jobId) {
        String stripped = Normalizer.normalize(name, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        String ascii = stripped.replaceAll("[^A-Za-z0-9 ._()-]+", "_");
        String base = ascii.endsWith(".mp4") ? ascii.substring(0, ascii.length() - 4) : ascii;
        base = base.replaceAll("^[_\\- .]+|[_\\- .]+$", "");
        if (!base.matches(".*[A-Za-z0-9].*")) return "videoops-" + jobId + ".mp4";
        return base + ".mp4";
    }

    /** attachment; filename="ascii" [; filename*=UTF-8''percent-encoded] (RFC 6266 / RFC 5987). */
    public static String contentDisposition(String name, UUID jobId) {
        String fallback = asciiFallback(name, jobId);
        String header = "attachment; filename=\"" + fallback + "\"";
        return fallback.equals(name) ? header : header + "; filename*=UTF-8''" + rfc5987(name);
    }

    static String rfc5987(String value) {
        StringBuilder out = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || ATTR_CHARS.indexOf(c) >= 0) {
                out.append((char) c);
            } else {
                out.append('%').append(String.format("%02X", c));
            }
        }
        return out.toString();
    }

    private static boolean allowed(int cp) {
        return switch (Character.getType(cp)) {
            case Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.UNASSIGNED,
                 Character.PRIVATE_USE, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> false;
            default -> true;
        };
    }

    private static String truncate(String value, int maxCodePoints) {
        if (value.codePointCount(0, value.length()) <= maxCodePoints) return value;
        return value.substring(0, value.offsetByCodePoints(0, maxCodePoints));
    }

    private static String trimDotsAndSpaces(String value) {
        int start = 0, end = value.length();
        while (start < end && (value.charAt(start) == '.' || value.charAt(start) == ' ')) start++;
        while (end > start && (value.charAt(end - 1) == '.' || value.charAt(end - 1) == ' ')) end--;
        return value.substring(start, end);
    }
}