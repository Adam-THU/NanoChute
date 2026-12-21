package io.mobidive.app;

import java.util.function.BooleanSupplier;

/** The adapter must re-evaluate valid immediately before it dispatches the input. */
interface Surface {
    Scene observe() throws Exception;
    boolean perform(Scene expected, Action action, BooleanSupplier valid) throws Exception;
}
