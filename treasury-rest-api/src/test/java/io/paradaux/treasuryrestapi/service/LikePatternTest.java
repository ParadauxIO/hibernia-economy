package io.paradaux.treasuryrestapi.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/** The in-memory {@code LIKE} behind the item directory search (ADT-237). */
class LikePatternTest {

    private static boolean contains(String search, String text) {
        return LikePattern.containing(search).matches(LikePattern.fold(text));
    }

    @Test
    void plainText_matchesAnywhere_ignoringCaseAndAccents() {
        assertThat(contains("mond", "Diamond Sword")).isTrue();
        assertThat(contains("DIAMOND", "diamond")).isTrue();
        assertThat(contains("cafe", "Café Menu")).isTrue();
        assertThat(contains("CAFÉ", "cafe menu")).isTrue();
        assertThat(contains("sword diamond", "Diamond Sword")).isFalse();
        assertThat(contains("x", "")).isFalse();
    }

    @Test
    void underscore_matchesExactlyOneCharacter() {
        assertThat(contains("di_mond", "diamond")).isTrue();
        assertThat(contains("di_mond", "dimond")).isFalse();
        assertThat(contains("di_mond", "diaamond")).isFalse();
        assertThat(contains("__", "a")).isFalse();
        assertThat(contains("__", "ab")).isTrue();
        // One character, not one UTF-16 unit.
        assertThat(contains("a_b", "a😀b")).isTrue();
        assertThat(contains("a__b", "a😀b")).isFalse();
    }

    @Test
    void percent_matchesAnyRun_includingNone() {
        assertThat(contains("d%d", "diamond")).isTrue();
        assertThat(contains("d%d", "dd")).isTrue();
        assertThat(contains("d%d", "dirt")).isFalse();
        assertThat(contains("%", "")).isTrue();
        assertThat(contains("%%", "anything")).isTrue();
        assertThat(contains("oak%log%x", "Oak Log")).isFalse();
        assertThat(contains("a%b%c", "xxaxxbxxcxx")).isTrue();
        assertThat(contains("a%b%c", "xxcxxbxxaxx")).isFalse();
    }

    @Test
    void backslash_makesTheNextCharacterLiteral() {
        assertThat(contains("diamond\\_sword", "diamond_sword")).isTrue();
        assertThat(contains("diamond\\_sword", "diamond sword")).isFalse();
        assertThat(contains("100\\%", "100% wool")).isTrue();
        assertThat(contains("100\\%", "1000 wool")).isFalse();
        assertThat(contains("a\\\\b", "a\\b")).isTrue();
        // A backslash before an ordinary character is that character.
        assertThat(contains("\\d\\i", "Dirt")).isTrue();
    }

    @Test
    void trailingBackslash_escapesTheClosingPercent() {
        // CONCAT('%', 'dirt\', '%') is '%dirt\%': the text must end in a literal '%'.
        assertThat(contains("dirt\\", "coarse dirt%")).isTrue();
        assertThat(contains("dirt\\", "coarse dirt")).isFalse();
        assertThat(contains("dirt\\", "dirt% block")).isFalse();
    }

    @Test
    void fold_keepsOneCharacterPerCharacter() {
        assertThat(LikePattern.fold("Café")).isEqualTo("cafe");
        assertThat(LikePattern.fold("already folded")).isSameAs("already folded");
        assertThat(LikePattern.fold(null)).isEmpty();
        // A Hangul syllable decomposes into several letters; it is kept whole, so
        // two different syllables stay different.
        assertThat(LikePattern.fold("가")).isEqualTo("가");
        assertThat(contains("가", "각")).isFalse();
        // Full-width letters fold to their plain form.
        assertThat(contains("abc", "ＡＢＣ")).isTrue();
    }

    @Test
    void repetitivePatterns_againstRepetitiveText_finishQuickly() {
        // The longest text a column holds, and searches at the service's limit of
        // 100 characters: one with a '%' after every character, one with none.
        String text = LikePattern.fold("a".repeat(255));
        LikePattern manyRuns = LikePattern.containing("a%".repeat(49) + "ab");
        LikePattern longLiteral = LikePattern.containing("a".repeat(99) + "b");

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            for (int i = 0; i < 2_000; i++) {
                assertThat(manyRuns.matches(text)).isFalse();
                assertThat(longLiteral.matches(text)).isFalse();
            }
        });
        assertThat(LikePattern.containing("a%".repeat(49) + "aa").matches(text)).isTrue();
        assertThat(LikePattern.containing("a".repeat(100)).matches(text)).isTrue();
    }
}
