package io.paradaux.treasury.internal.model.wrapped;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import io.paradaux.treasury.internal.model.wrapped.WrappedRecap.Screen;
import io.paradaux.treasury.internal.model.wrapped.WrappedRecap.Segment;
import io.paradaux.treasury.internal.model.wrapped.WrappedRecap.Style;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Reads the {@code recap} JSON (version 1). Anything outside the format's bounds, including a
 * different version, gives {@link Optional#empty()} so that a newer script can never crash an older
 * plugin. Unknown keys are ignored and an unknown or missing style means plain text.
 */
public final class WrappedRecapParser {

    static final int VERSION = 1;
    static final int MAX_SCREENS = 12;
    static final int MAX_TITLE_LENGTH = 60;
    static final int MAX_LINES = 14;
    static final int MAX_SEGMENTS = 12;
    static final int MAX_TEXT_LENGTH = 300;

    private WrappedRecapParser() {}

    public static Optional<WrappedRecap> parse(String json) {
        try {
            JsonObject root = object(JsonParser.parseString(json));
            JsonElement version = root.get("v");
            // Compare the source text so that 1.0 and 1e0 are not accepted as the integer 1.
            if (version == null
                    || !version.isJsonPrimitive()
                    || !version.getAsJsonPrimitive().isNumber()
                    || !String.valueOf(VERSION).equals(version.getAsString())) {
                return Optional.empty();
            }
            List<Screen> screens = new ArrayList<>();
            for (JsonElement screen : array(root.get("screens"), MAX_SCREENS)) {
                screens.add(screen(object(screen)));
            }
            return Optional.of(new WrappedRecap(List.copyOf(screens)));
        } catch (InvalidRecap | JsonParseException e) {
            return Optional.empty();
        }
    }

    private static Screen screen(JsonObject screen) throws InvalidRecap {
        String title = string(screen.get("title"), MAX_TITLE_LENGTH);
        if (title.isBlank()) {
            throw new InvalidRecap();
        }
        List<List<Segment>> lines = new ArrayList<>();
        for (JsonElement line : array(screen.get("lines"), MAX_LINES)) {
            List<Segment> segments = new ArrayList<>();
            for (JsonElement segment : array(line, MAX_SEGMENTS)) {
                segments.add(segment(object(segment)));
            }
            lines.add(List.copyOf(segments));
        }
        return new Screen(title, List.copyOf(lines));
    }

    private static Segment segment(JsonObject segment) throws InvalidRecap {
        String text = string(segment.get("t"), MAX_TEXT_LENGTH);
        JsonElement style = segment.get("s");
        boolean named = style != null
                && style.isJsonPrimitive()
                && style.getAsJsonPrimitive().isString();
        return new Segment(text, named ? Style.fromKey(style.getAsString()) : Style.PLAIN);
    }

    private static JsonObject object(JsonElement element) throws InvalidRecap {
        if (element == null || !element.isJsonObject()) {
            throw new InvalidRecap();
        }
        return element.getAsJsonObject();
    }

    /** A JSON array of 1 to {@code max} items. */
    private static JsonArray array(JsonElement element, int max) throws InvalidRecap {
        if (element == null || !element.isJsonArray()) {
            throw new InvalidRecap();
        }
        JsonArray array = element.getAsJsonArray();
        if (array.isEmpty() || array.size() > max) {
            throw new InvalidRecap();
        }
        return array;
    }

    /** A non-empty JSON string of at most {@code max} characters. */
    private static String string(JsonElement element, int max) throws InvalidRecap {
        if (element == null
                || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isString()) {
            throw new InvalidRecap();
        }
        String value = element.getAsString();
        if (value.isEmpty() || value.length() > max) {
            throw new InvalidRecap();
        }
        return value;
    }

    /** Internal signal that the recap broke the format. It carries no detail on purpose. */
    private static final class InvalidRecap extends Exception {
        InvalidRecap() {
            super(null, null, false, false);
        }
    }
}
