package io.mobidive.app;

/** Ephemeral. Only text is model input. The signature identifies the observed controls. */
final class Scene {
    final String window;
    final String text;
    final String signature;

    Scene(String window, String text, String signature) {
        this.window = window;
        this.text = text;
        this.signature = signature;
    }

    boolean sameSurface(Scene other) {
        return other != null && window.equals(other.window) && signature.equals(other.signature);
    }
}
