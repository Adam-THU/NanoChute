package io.mobidive.app;

import java.util.function.BooleanSupplier;

/** The adapter must re-evaluate valid immediately before it dispatches the input. */
interface Surface {
    Scene observe() throws Exception;
    /** False if a newer observation invalidated a pending decision. */
    default boolean current(Scene expected) { return true; }
    boolean perform(Scene expected, Action action, BooleanSupplier valid) throws Exception;
}
