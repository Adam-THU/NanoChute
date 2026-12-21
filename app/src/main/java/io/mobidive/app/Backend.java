package io.mobidive.app;

/**
 * Session-owned inference. The audio lane may run in parallel with decide().
 * Cancellation is best effort. Only the runtime can authorize an action.
 */
interface Backend extends AutoCloseable {
    Update listen(byte[] pcm, String goal, boolean partial) throws Exception;
    Action decide(String goal, String history, Scene scene) throws Exception;
    // Implementations must return immediately even when the provider cannot abort.
    default void cancelListening() {}
    void cancelDecision();
    @Override void close();
}
