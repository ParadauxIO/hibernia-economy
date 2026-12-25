package io.paradaux.treasury.internal.model.wrapped;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.treasury.internal.model.wrapped.WrappedRecap.Segment;
import io.paradaux.treasury.internal.model.wrapped.WrappedRecap.Style;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WrappedRecapParserTest {

    private static final String VALID = """
            {"v":1,"screens":[{"title":"Your 2026","lines":[
              [{"t":"You moved money on "},{"t":"142 days","s":"hl"},{"t":" this year."}],
              [{"t":"Wages: "},{"t":"$12,400.00","s":"money"}],
              [{"t":"Figures cover 30 May to 31 December.","s":"muted"},{"t":"!","s":"strong"}]
            ]}]}
            """;

    private static String recap(String version, String screens) {
        return "{\"v\":" + version + ",\"screens\":" + screens + "}";
    }

    private static String screen(String title, String lines) {
        return "{\"title\":" + title + ",\"lines\":" + lines + "}";
    }

    private static String repeat(String item, int count) {
        return IntStream.range(0, count).mapToObj(i -> item).collect(Collectors.joining(",", "[", "]"));
    }

    private static final String SEGMENT = "{\"t\":\"x\"}";
    private static final String LINE = "[" + SEGMENT + "]";
    private static final String SCREEN = screen("\"Title\"", "[" + LINE + "]");

    @Test
    void parsesAValidRecapWithEveryStyle() {
        WrappedRecap recap = WrappedRecapParser.parse(VALID).orElseThrow();

        assertThat(recap.screens()).hasSize(1);
        WrappedRecap.Screen screen = recap.screens().get(0);
        assertThat(screen.title()).isEqualTo("Your 2026");
        assertThat(screen.lines()).hasSize(3);
        assertThat(screen.lines().get(0))
                .containsExactly(
                        new Segment("You moved money on ", Style.PLAIN),
                        new Segment("142 days", Style.HIGHLIGHT),
                        new Segment(" this year.", Style.PLAIN));
        assertThat(screen.lines().get(1).get(1)).isEqualTo(new Segment("$12,400.00", Style.MONEY));
        assertThat(screen.lines().get(2))
                .containsExactly(
                        new Segment("Figures cover 30 May to 31 December.", Style.MUTED),
                        new Segment("!", Style.STRONG));
    }

    @Test
    void unknownStyleNonStringStyleAndExtraKeysAreTolerated() {
        String json = """
                {"v":1,"future":{"a":1},"screens":[{"title":"T","extra":[],"lines":[
                  [{"t":"a","s":"sparkle","x":1},{"t":"b","s":7},{"t":"c","s":null},{"t":"d"}]
                ]}]}
                """;

        WrappedRecap recap = WrappedRecapParser.parse(json).orElseThrow();

        assertThat(recap.screens().get(0).lines().get(0))
                .extracting(Segment::style)
                .containsOnly(Style.PLAIN)
                .hasSize(4);
    }

    @Test
    void textIsKeptVerbatimIncludingMarkup() {
        String json = recap("1", "[" + screen("\"<red>T</red>\"", "[[{\"t\":\"<bold>x</bold> {y} %s\"}]]") + "]");

        WrappedRecap recap = WrappedRecapParser.parse(json).orElseThrow();

        assertThat(recap.screens().get(0).title()).isEqualTo("<red>T</red>");
        assertThat(recap.screens().get(0).lines().get(0).get(0).text()).isEqualTo("<bold>x</bold> {y} %s");
    }

    @ParameterizedTest
    @ValueSource(strings = {"2", "0", "1.0", "1e0", "\"1\"", "true", "null", "[1]"})
    void anyVersionOtherThanTheIntegerOneIsNoRecap(String version) {
        assertThat(WrappedRecapParser.parse(recap(version, "[" + SCREEN + "]"))).isEmpty();
    }

    @Test
    void missingVersionIsNoRecap() {
        assertThat(WrappedRecapParser.parse("{\"screens\":[" + SCREEN + "]}")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "not json", "{\"v\":1,", "[]", "\"text\"", "null", "42"})
    void malformedOrWrongShapedJsonIsNoRecap(String json) {
        assertThat(WrappedRecapParser.parse(json)).isEmpty();
    }

    @Test
    void screenCountIsBoundedToTwelve() {
        assertThat(WrappedRecapParser.parse(recap("1", repeat(SCREEN, 12)))).isPresent();
        assertThat(WrappedRecapParser.parse(recap("1", repeat(SCREEN, 13)))).isEmpty();
        assertThat(WrappedRecapParser.parse(recap("1", "[]"))).isEmpty();
        assertThat(WrappedRecapParser.parse(recap("1", "{}"))).isEmpty();
        assertThat(WrappedRecapParser.parse("{\"v\":1}")).isEmpty();
    }

    @Test
    void lineCountIsBoundedToFourteen() {
        assertThat(parseLines(repeat(LINE, 14))).isPresent();
        assertThat(parseLines(repeat(LINE, 15))).isEmpty();
        assertThat(parseLines("[]")).isEmpty();
        assertThat(parseLines("\"lines\"")).isEmpty();
    }

    @Test
    void segmentCountIsBoundedToTwelve() {
        assertThat(parseLines("[" + repeat(SEGMENT, 12) + "]")).isPresent();
        assertThat(parseLines("[" + repeat(SEGMENT, 13) + "]")).isEmpty();
        assertThat(parseLines("[[]]")).isEmpty();
        assertThat(parseLines("[{\"t\":\"not an array\"}]")).isEmpty();
    }

    @Test
    void titleMustBeNonBlankAndAtMostSixtyCharacters() {
        assertThat(parseTitle("\"" + "a".repeat(60) + "\"")).isPresent();
        assertThat(parseTitle("\"" + "a".repeat(61) + "\"")).isEmpty();
        assertThat(parseTitle("\"\"")).isEmpty();
        assertThat(parseTitle("\"   \"")).isEmpty();
        assertThat(parseTitle("null")).isEmpty();
        assertThat(parseTitle("12")).isEmpty();
    }

    @Test
    void segmentTextMustBeNonEmptyAndAtMostThreeHundredCharacters() {
        assertThat(parseSegment("{\"t\":\"" + "a".repeat(300) + "\"}")).isPresent();
        assertThat(parseSegment("{\"t\":\"" + "a".repeat(301) + "\"}")).isEmpty();
        assertThat(parseSegment("{\"t\":\"\"}")).isEmpty();
        assertThat(parseSegment("{\"t\":5}")).isEmpty();
        assertThat(parseSegment("{\"s\":\"hl\"}")).isEmpty();
        assertThat(parseSegment("\"text\"")).isEmpty();
    }

    @Test
    void oneBadScreenSpoilsTheWholeRecap() {
        String bad = screen("\"\"", "[" + LINE + "]");

        assertThat(WrappedRecapParser.parse(recap("1", "[" + SCREEN + "," + bad + "]")))
                .isEmpty();
    }

    @Test
    void screenThatIsNotAnObjectIsNoRecap() {
        assertThat(WrappedRecapParser.parse(recap("1", "[\"screen\"]"))).isEmpty();
    }

    @Test
    void styleKeysMapToStyles() {
        assertThat(Style.fromKey("hl")).isEqualTo(Style.HIGHLIGHT);
        assertThat(Style.fromKey("money")).isEqualTo(Style.MONEY);
        assertThat(Style.fromKey("muted")).isEqualTo(Style.MUTED);
        assertThat(Style.fromKey("strong")).isEqualTo(Style.STRONG);
        assertThat(Style.fromKey("plain")).isEqualTo(Style.PLAIN);
        assertThat(Style.fromKey(null)).isEqualTo(Style.PLAIN);
    }

    private static Optional<WrappedRecap> parseLines(String lines) {
        return WrappedRecapParser.parse(recap("1", "[" + screen("\"T\"", lines) + "]"));
    }

    private static Optional<WrappedRecap> parseTitle(String title) {
        return WrappedRecapParser.parse(recap("1", "[" + screen(title, "[" + LINE + "]") + "]"));
    }

    private static Optional<WrappedRecap> parseSegment(String segment) {
        return parseLines("[[" + segment + "]]");
    }
}
