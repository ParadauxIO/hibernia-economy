package io.paradaux.business.dialogs;

import io.paradaux.business.internal.model.wrapped.WrappedRecap;
import io.paradaux.business.internal.model.wrapped.WrappedRecap.Segment;
import io.paradaux.hibernia.framework.usher.ButtonSpec;
import io.paradaux.hibernia.framework.usher.DialogFlow;
import io.paradaux.hibernia.framework.usher.DialogView;
import io.paradaux.hibernia.framework.usher.Text;
import io.paradaux.hibernia.framework.usher.annotations.Action;
import io.paradaux.hibernia.framework.usher.annotations.Dialog;
import io.paradaux.hibernia.framework.usher.annotations.Model;
import io.paradaux.hibernia.framework.usher.annotations.Screen;
import io.paradaux.hibernia.framework.usher.spi.DialogHandler;
import java.util.List;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.Style;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;

/**
 * {@code /firm wrapped}: shows a firm's year-end recap (PAR-657) one screen at a time. The recap text is
 * player-influenced, so it only ever becomes {@code Component.text(...)}, never MiniMessage or a
 * message template.
 */
@Dialog("firm-wrapped")
public final class WrappedDialog implements DialogHandler {

    private static final TextColor HIGHLIGHT = TextColor.color(0xaabfff);
    private static final TextColor MUTED = TextColor.color(0xb8b8b8);

    @Screen
    public DialogView main(@Model WrappedState state) {
        WrappedRecap.Screen screen = state.recap().screens().get(state.page());
        DialogView.Builder view =
                DialogView.multiAction(Text.of(Component.text(screen.title()))).canCloseWithEscape(true);
        for (List<Segment> line : screen.lines()) {
            view.body(Text.of(line(line)));
        }
        if (state.pages() > 1) {
            view.body(Text.key("business.wrapped.page", "page", state.page() + 1, "pages", state.pages()));
        }
        if (state.hasPrevious()) {
            view.button(Text.key("business.wrapped.button.back"), "back");
        }
        if (state.hasNext()) {
            view.button(Text.key("business.wrapped.button.next"), "next");
        }
        // A multi-action dialog needs at least one action button, and an exit button does not count.
        // A single-page recap has no Back or Next, so Close is its action button instead.
        if (state.pages() > 1) {
            view.exit("business.wrapped.button.close");
        } else {
            view.button(ButtonSpec.close(Text.key("business.wrapped.button.close")));
        }
        return view.columns(state.hasPrevious() && state.hasNext() ? 2 : 1).build();
    }

    @Action("back")
    public void back(@Model WrappedState state, DialogFlow flow) {
        state.previous();
        flow.refresh();
    }

    @Action("next")
    public void next(@Model WrappedState state, DialogFlow flow) {
        state.next();
        flow.refresh();
    }

    static Component line(List<Segment> segments) {
        TextComponent.Builder line = Component.text();
        for (Segment segment : segments) {
            line.append(Component.text(segment.text(), style(segment.style())));
        }
        return line.build();
    }

    private static Style style(WrappedRecap.Style style) {
        return switch (style) {
            case PLAIN -> Style.empty();
            case HIGHLIGHT -> Style.style(HIGHLIGHT);
            case MONEY -> Style.style(NamedTextColor.GREEN);
            case MUTED -> Style.style(MUTED);
            case STRONG -> Style.style(TextDecoration.BOLD);
        };
    }
}
