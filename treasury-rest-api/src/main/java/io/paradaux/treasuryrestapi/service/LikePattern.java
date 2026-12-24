package io.paradaux.treasuryrestapi.service;

import java.text.Normalizer;
import java.util.Arrays;

/**
 * {@code LIKE} for the item directory search, evaluated in memory (ADT-237).
 *
 * <p>The pattern syntax is MariaDB's: {@code %} matches any run of characters,
 * {@code _} matches exactly one, and a backslash makes the next character
 * literal. Matching never backtracks further than the last {@code %}, so its
 * cost is at most pattern length times text length, whatever the pattern.
 *
 * <p>Characters compare approximately as under {@code utf8mb4_unicode_ci}: letter
 * case and accents are ignored (see {@link #fold}). Characters that the collation
 * equates in other ways, such as a letter with a stroke through it, compare as
 * different here.
 */
final class LikePattern {

    private static final int ANY_ONE = -1;
    private static final int ANY_RUN = -2;

    /** Folded code points, or {@link #ANY_ONE} / {@link #ANY_RUN}. */
    private final int[] tokens;

    private LikePattern(int[] tokens) {
        this.tokens = tokens;
    }

    /** The pattern {@code CONCAT('%', search, '%')}. */
    static LikePattern containing(String search) {
        return new LikePattern(parse("%" + search + "%"));
    }

    /** Whether the whole of {@code folded} (a {@link #fold folded} text) matches. */
    boolean matches(String folded) {
        final int length = folded.length();
        int t = 0;
        int p = 0;
        // Where to resume after a mismatch: the token after the last '%', and the
        // text position that '%' would then have to stretch to.
        int runToken = -1;
        int runText = -1;
        while (t < length) {
            int cp = folded.codePointAt(t);
            if (p < tokens.length && (tokens[p] == ANY_ONE || tokens[p] == cp)) {
                t += Character.charCount(cp);
                p++;
            } else if (p < tokens.length && tokens[p] == ANY_RUN) {
                runToken = p++;
                runText = t;
            } else if (runToken >= 0) {
                p = runToken + 1;
                runText += Character.charCount(folded.codePointAt(runText));
                t = runText;
            } else {
                return false;
            }
        }
        while (p < tokens.length && tokens[p] == ANY_RUN) {
            p++;
        }
        return p == tokens.length;
    }

    private static int[] parse(String pattern) {
        int[] raw = pattern.codePoints().toArray();
        int[] out = new int[raw.length];
        int n = 0;
        for (int i = 0; i < raw.length; i++) {
            int cp = raw[i];
            if (cp == '\\' && i + 1 < raw.length) {
                // An escaped character is literal, including '%', '_' and '\' itself.
                out[n++] = foldCodePoint(raw[++i]);
            } else if (cp == '%') {
                if (n == 0 || out[n - 1] != ANY_RUN) {
                    out[n++] = ANY_RUN;
                }
            } else if (cp == '_') {
                out[n++] = ANY_ONE;
            } else {
                out[n++] = foldCodePoint(cp);
            }
        }
        return Arrays.copyOf(out, n);
    }

    /**
     * The form of a text that matching compares: lower case, without accents. One
     * code point in, one out, so {@code _} still counts characters.
     */
    static String fold(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        int firstChange = -1;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            if (foldCodePoint(cp) != cp) {
                firstChange = i;
                break;
            }
            i += Character.charCount(cp);
        }
        if (firstChange < 0) {
            return s;
        }
        StringBuilder sb = new StringBuilder(s.length());
        sb.append(s, 0, firstChange);
        for (int i = firstChange; i < s.length(); ) {
            int cp = s.codePointAt(i);
            sb.appendCodePoint(foldCodePoint(cp));
            i += Character.charCount(cp);
        }
        return sb.toString();
    }

    private static int foldCodePoint(int cp) {
        if (cp < 0x80) {
            return cp >= 'A' && cp <= 'Z' ? cp + ('a' - 'A') : cp;
        }
        String decomposed = Normalizer.normalize(Character.toString(cp), Normalizer.Form.NFKD);
        int base = decomposed.codePointAt(0);
        // Drop what follows the base only when it is all combining marks. Any other
        // decomposition (a Hangul syllable, a ligature) keeps the original character.
        for (int i = Character.charCount(base); i < decomposed.length(); ) {
            int next = decomposed.codePointAt(i);
            if (!isCombiningMark(next)) {
                return Character.toLowerCase(cp);
            }
            i += Character.charCount(next);
        }
        return Character.toLowerCase(base);
    }

    private static boolean isCombiningMark(int cp) {
        int type = Character.getType(cp);
        return type == Character.NON_SPACING_MARK
                || type == Character.COMBINING_SPACING_MARK
                || type == Character.ENCLOSING_MARK;
    }
}
