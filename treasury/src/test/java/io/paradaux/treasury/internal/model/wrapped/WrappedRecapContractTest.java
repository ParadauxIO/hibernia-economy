package io.paradaux.treasury.internal.model.wrapped;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.paradaux.hibernia.framework.usher.DialogView;
import io.paradaux.hibernia.framework.usher.Text;
import io.paradaux.treasury.dialogs.WrappedDialog;
import io.paradaux.treasury.dialogs.WrappedState;
import io.paradaux.treasury.internal.model.wrapped.WrappedRecap.Screen;
import io.paradaux.treasury.internal.model.wrapped.WrappedRecap.Segment;
import io.paradaux.treasury.internal.model.wrapped.WrappedRecap.Style;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The recap format is shared with the operator script in {@code ops/wrapped}, which is JavaScript
 * and cannot share code with this plugin. {@code wrapped/recap-samples.json} is where the two meet:
 * real recaps the script built from its test fixture, with the limits and styles it works to. The
 * script's own test ({@code ops/wrapped/test/contract.test.mjs}) fails when that file falls behind
 * what the script writes. These tests are the plugin's half: the limits and styles must match, and
 * every sample must parse, mean the same once parsed, and render.
 */
class WrappedRecapContractTest {

    private static final String SAMPLES = "/wrapped/recap-samples.json";

    /** The style each key in the stored format stands for. A segment with no key is plain. */
    private static final Map<String, Style> STYLE_OF =
            Map.of("hl", Style.HIGHLIGHT, "money", Style.MONEY, "muted", Style.MUTED, "strong", Style.STRONG);

    private static JsonObject document() {
        try (InputStream in = WrappedRecapContractTest.class.getResourceAsStream(SAMPLES)) {
            assertThat(in).as("%s on the test classpath", SAMPLES).isNotNull();
            try (Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                return JsonParser.parseReader(reader).getAsJsonObject();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Stream<Arguments> samples() {
        List<Arguments> samples = new ArrayList<>();
        for (JsonElement sample : document().getAsJsonArray("samples")) {
            JsonObject object = sample.getAsJsonObject();
            samples.add(Arguments.of(object.get("name").getAsString(), object.getAsJsonObject("recap")));
        }
        return samples.stream();
    }

    /** What the script wrote, read without the parser under test. */
    private static WrappedRecap expected(JsonObject recap) {
        List<Screen> screens = new ArrayList<>();
        for (JsonElement screenElement : recap.getAsJsonArray("screens")) {
            JsonObject screen = screenElement.getAsJsonObject();
            List<List<Segment>> lines = new ArrayList<>();
            for (JsonElement line : screen.getAsJsonArray("lines")) {
                List<Segment> segments = new ArrayList<>();
                for (JsonElement segmentElement : line.getAsJsonArray()) {
                    JsonObject segment = segmentElement.getAsJsonObject();
                    Style style = Style.PLAIN;
                    if (segment.has("s")) {
                        String key = segment.get("s").getAsString();
                        assertThat(STYLE_OF).as("a style the plugin knows").containsKey(key);
                        style = STYLE_OF.get(key);
                    }
                    segments.add(new Segment(segment.get("t").getAsString(), style));
                }
                lines.add(segments);
            }
            screens.add(new Screen(screen.get("title").getAsString(), lines));
        }
        return new WrappedRecap(screens);
    }

    private static String plain(Text text) {
        return PlainTextComponentSerializer.plainText().serialize(((Text.Literal) text).component());
    }

    @Test
    void theScriptWorksToTheLimitsThisParserEnforces() {
        JsonObject document = document();
        JsonObject limits = document.getAsJsonObject("limits");

        assertThat(document.get("version").getAsInt()).isEqualTo(WrappedRecapParser.VERSION);
        // A limit the script gains and this parser lacks would let it store recaps Treasury refuses.
        assertThat(limits.keySet()).containsExactlyInAnyOrder("screens", "lines", "segments", "text", "title");
        assertThat(limits.get("screens").getAsInt()).isEqualTo(WrappedRecapParser.MAX_SCREENS);
        assertThat(limits.get("lines").getAsInt()).isEqualTo(WrappedRecapParser.MAX_LINES);
        assertThat(limits.get("segments").getAsInt()).isEqualTo(WrappedRecapParser.MAX_SEGMENTS);
        assertThat(limits.get("text").getAsInt()).isEqualTo(WrappedRecapParser.MAX_TEXT_LENGTH);
        assertThat(limits.get("title").getAsInt()).isEqualTo(WrappedRecapParser.MAX_TITLE_LENGTH);
    }

    @Test
    void theScriptAndThePluginKnowTheSameStyles() {
        List<String> scriptStyles = new ArrayList<>();
        document().getAsJsonArray("styles").forEach(style -> scriptStyles.add(style.getAsString()));

        assertThat(scriptStyles).containsExactlyInAnyOrderElementsOf(STYLE_OF.keySet());
        STYLE_OF.forEach((key, style) -> assertThat(Style.fromKey(key)).as(key).isEqualTo(style));
        // Every style here has a key the script can write; only plain text has none.
        assertThat(EnumSet.complementOf(EnumSet.of(Style.PLAIN)))
                .containsExactlyInAnyOrderElementsOf(STYLE_OF.values());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("samples")
    void aRecapTheScriptWroteParsesToWhatItSays(String name, JsonObject recap) {
        assertThat(WrappedRecapParser.parse(recap.toString())).as(name).contains(expected(recap));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("samples")
    void aRecapTheScriptWroteRendersPageByPage(String name, JsonObject recap) {
        WrappedRecap parsed = WrappedRecapParser.parse(recap.toString()).orElseThrow();
        WrappedState state = new WrappedState(parsed);
        WrappedDialog dialog = new WrappedDialog();
        int pageLine = parsed.screens().size() > 1 ? 1 : 0;

        for (Screen screen : expected(recap).screens()) {
            DialogView view = dialog.main(state);

            assertThat(plain(view.title())).as(name).isEqualTo(screen.title());
            assertThat(view.bodies()).as(screen.title()).hasSize(screen.lines().size() + pageLine);
            for (int i = 0; i < screen.lines().size(); i++) {
                String written = String.join(
                        "", screen.lines().get(i).stream().map(Segment::text).toList());
                assertThat(plain(((DialogView.Body.Message) view.bodies().get(i)).text()))
                        .as(screen.title())
                        .isEqualTo(written);
            }
            state.next();
        }
        assertThat(state.hasNext()).as("every page was shown").isFalse();
        assertThat(state.page()).isEqualTo(parsed.screens().size() - 1);
    }
}
