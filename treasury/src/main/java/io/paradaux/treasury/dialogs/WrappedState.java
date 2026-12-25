package io.paradaux.treasury.dialogs;

import io.paradaux.treasury.internal.model.wrapped.WrappedRecap;

/** The dialog's model: the recap being shown and the page the player is on (zero-based). */
public final class WrappedState {

    private final WrappedRecap recap;
    private int page;

    public WrappedState(WrappedRecap recap) {
        this.recap = recap;
    }

    public WrappedRecap recap() {
        return recap;
    }

    public int page() {
        return page;
    }

    public int pages() {
        return recap.screens().size();
    }

    public boolean hasPrevious() {
        return page > 0;
    }

    public boolean hasNext() {
        return page < pages() - 1;
    }

    public void previous() {
        if (hasPrevious()) {
            page--;
        }
    }

    public void next() {
        if (hasNext()) {
            page++;
        }
    }
}
