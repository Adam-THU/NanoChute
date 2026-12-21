package io.mobidive.app;

/** An immutable snapshot. The producer transfers ownership of the optional JPEG. */
final class Scene {
    final String window;
    final String text;
    final String signature;
    final byte[] jpeg;
    final int width, height;
    final long capturedNanos;

    Scene(String window, String text, String signature) {
        this(window, text, signature, null, 0, 0, System.nanoTime());
    }

    Scene(String window, String text, String signature, byte[] jpeg,
          int width, int height, long capturedNanos) {
        this.window = window;
        this.text = text;
        this.signature = signature;
        this.jpeg = jpeg;
        this.width = width;
        this.height = height;
        this.capturedNanos = capturedNanos;
    }

    Scene identity() {
        return new Scene(window, "", signature);
    }

    boolean sameSurface(Scene other) {
        return other != null && window.equals(other.window) && signature.equals(other.signature);
    }
}
