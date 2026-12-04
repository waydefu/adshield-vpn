package com.waydefu.adshield;

import java.util.function.Consumer;

/** Mutations and callbacks run on the same owner thread. Workers can read the active identity. */
final class VpnSessionEvents<T> {
    private final Consumer<Runnable> dispatch;
    private volatile T current;

    VpnSessionEvents(Consumer<Runnable> dispatch) {
        this.dispatch = dispatch;
    }

    T get() {
        return current;
    }

    void set(T session) {
        current = session;
    }

    void post(T source, Runnable callback) {
        if (source == null) return;
        dispatch.accept(() -> {
            if (current == source) callback.run();
        });
    }
}
