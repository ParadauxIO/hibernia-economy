package io.paradaux.treasury.dialogs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.paradaux.hibernia.framework.usher.ButtonSpec;
import io.paradaux.hibernia.framework.usher.DialogFlow;
import io.paradaux.hibernia.framework.usher.DialogView;
import io.paradaux.hibernia.framework.usher.Text;
import io.paradaux.treasury.internal.model.wrapped.WrappedRecap;
import io.paradaux.treasury.internal.model.wrapped.WrappedRecap.Screen;
import io.paradaux.treasury.internal.model.wrapped.WrappedRecap.Segment;
import io.paradaux.treasury.internal.model.wrapped.WrappedRecap.Style;
import java.util.List;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

class WrappedDialogTest {

    private final WrappedDialog dialog = new WrappedDialog();

    private static Screen screen(String title) {
        return new Screen(title, List.of(List.of(new Segment("line of " + title, Style.PLAIN))));
    }

    private static WrappedState state(int pages) {
        return new WrappedState(new WrappedRecap(java.util.stream.IntStream.rangeClosed(1, pages)
                .mapToObj(i -> screen("Page " + i))
                .toList()));
    }

    private static String plain(Text text) {
        return PlainTextComponentSerializer.plainText().serialize(((Text.Literal) text).component());
    }

    private static List<String> buttonKeys(DialogView view) {
        return view.buttons().stream().map(b -> ((Text.Keyed) b.label()).key()).toList();
    }

    @Test
    void firstPageOfSeveralShowsNextAndClose() {
        DialogView view = dialog.main(state(3));

        assertThat(plain(view.title())).isEqualTo("Page 1");
        assertThat(buttonKeys(view)).containsExactly("treasury.wrapped.button.next");
        assertThat(view.buttons().get(0).target()).isEqualTo("next");
        assertThat(view.columns()).isEqualTo(1);
        assertThat(view.exitButton().kind()).isEqualTo(ButtonSpec.Kind.CLOSE);
        assertThat(((Text.Keyed) view.exitButton().label()).key()).isEqualTo("treasury.wrapped.button.close");
        assertThat(view.kind()).isEqualTo(DialogView.Kind.MULTI_ACTION);
    }

    @Test
    void middlePageShowsBackAndNextInTwoColumns() {
        WrappedState state = state(3);
        state.next();

        DialogView view = dialog.main(state);

        assertThat(plain(view.title())).isEqualTo("Page 2");
        assertThat(buttonKeys(view)).containsExactly("treasury.wrapped.button.back", "treasury.wrapped.button.next");
        assertThat(view.columns()).isEqualTo(2);
    }

    @Test
    void lastPageShowsBackAndClose() {
        WrappedState state = state(3);
        state.next();
        state.next();

        DialogView view = dialog.main(state);

        assertThat(plain(view.title())).isEqualTo("Page 3");
        assertThat(buttonKeys(view)).containsExactly("treasury.wrapped.button.back");
        assertThat(view.buttons().get(0).target()).isEqualTo("back");
        assertThat(view.columns()).isEqualTo(1);
    }

    @Test
    void pageLineIsLastBodyAndCountsFromOne() {
        WrappedState state = state(3);
        state.next();

        List<DialogView.Body> bodies = dialog.main(state).bodies();

        assertThat(bodies).hasSize(2);
        Text last = ((DialogView.Body.Message) bodies.get(1)).text();
        assertThat(last).isEqualTo(Text.key("treasury.wrapped.page", "page", 2, "pages", 3));
    }

    @Test
    void singlePageHasNoPageLineAndOnlyClose() {
        DialogView view = dialog.main(state(1));

        assertThat(view.bodies()).hasSize(1);
        assertThat(((DialogView.Body.Message) view.bodies().get(0)).text()).isInstanceOf(Text.Literal.class);
        // The framework needs one action button, so Close is a regular button here.
        assertThat(buttonKeys(view)).containsExactly("treasury.wrapped.button.close");
        assertThat(view.buttons().get(0).kind()).isEqualTo(ButtonSpec.Kind.CLOSE);
        assertThat(view.exitButton()).isNull();
        assertThat(view.columns()).isEqualTo(1);
    }

    @Test
    void markupInStoredTextIsShownLiterally() {
        Screen screen = new Screen(
                "<red>Title</red>",
                List.of(List.of(
                        new Segment("<red>not red</red> ", Style.PLAIN),
                        new Segment("<click:run_command:'/op me'>x", Style.HIGHLIGHT))));

        DialogView view = dialog.main(new WrappedState(new WrappedRecap(List.of(screen))));

        assertThat(plain(view.title())).isEqualTo("<red>Title</red>");
        Component body =
                ((Text.Literal) ((DialogView.Body.Message) view.bodies().get(0)).text()).component();
        assertThat(PlainTextComponentSerializer.plainText().serialize(body))
                .isEqualTo("<red>not red</red> <click:run_command:'/op me'>x");
        assertThat(body.clickEvent()).isNull();
        assertThat(body.children())
                .allSatisfy(child -> assertThat(child.clickEvent()).isNull());
    }

    @Test
    void segmentsJoinIntoOneComponentWithTheirStyles() {
        Component line = WrappedDialog.line(List.of(
                new Segment("a", Style.PLAIN),
                new Segment("b", Style.HIGHLIGHT),
                new Segment("c", Style.MONEY),
                new Segment("d", Style.MUTED),
                new Segment("e", Style.STRONG)));

        List<Component> parts = line.children();
        assertThat(parts).hasSize(5);
        assertThat(parts.get(0).color()).isNull();
        assertThat(parts.get(1).color()).isEqualTo(TextColor.color(0xaabfff));
        assertThat(parts.get(2).color()).isEqualTo(NamedTextColor.GREEN);
        assertThat(parts.get(3).color()).isEqualTo(TextColor.color(0xb8b8b8));
        assertThat(parts.get(4).decoration(TextDecoration.BOLD)).isEqualTo(TextDecoration.State.TRUE);
        assertThat(PlainTextComponentSerializer.plainText().serialize(line)).isEqualTo("abcde");
    }

    @Test
    void nextAndBackMoveThePageAndRefresh() {
        WrappedState state = state(3);
        DialogFlow flow = mock(DialogFlow.class);

        dialog.next(state, flow);
        dialog.next(state, flow);
        dialog.back(state, flow);

        assertThat(state.page()).isEqualTo(1);
        verify(flow, times(3)).refresh();
    }

    @Test
    void pageNeverLeavesTheRecap() {
        WrappedState state = state(2);

        state.previous();
        assertThat(state.page()).isZero();
        state.next();
        state.next();
        assertThat(state.page()).isEqualTo(1);
        assertThat(state.hasNext()).isFalse();
        assertThat(state.hasPrevious()).isTrue();
    }
}
