package com.rox.clock;

/**
 * Notified on every tick of a {@link Clock} it's {@link Clock#addListener added} to
 */
@FunctionalInterface
public interface ClockWatcher {
    void tick();
}
