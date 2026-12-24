package io.paradaux.treasury.internal.model.wrapped;

import java.util.List;

/**
 * A player's Wrapped recap as stored in {@code treasury_wrapped.recap}: screens that are already
 * worded and formatted. Treasury only displays it. Every string here can contain player-influenced
 * text (firm names, for example), so it must only ever become a literal component.
 */
public record WrappedRecap(List<Screen> screens) {

    /** One dialog page: a title and its lines. */
    public record Screen(String title, List<List<Segment>> lines) {}

    /** A run of text with one style. */
    public record Segment(String text, Style style) {}

    /** The styles version 1 of the recap format allows. Anything else is plain text. */
    public enum Style {
        PLAIN(null),
        HIGHLIGHT("hl"),
        MONEY("money"),
        MUTED("muted"),
        STRONG("strong");

        private final String key;

        Style(String key) {
            this.key = key;
        }

        static Style fromKey(String key) {
            for (Style style : values()) {
                if (style.key != null && style.key.equals(key)) {
                    return style;
                }
            }
            return PLAIN;
        }
    }
}
