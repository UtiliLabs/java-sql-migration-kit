package io.utililabs.jsm.api;

/** Receives immutable, serialized observations on the processing or heartbeat thread. Return promptly. */
@FunctionalInterface
public interface ProgressListener {
    /**
     * Receive a snapshot without reentering the active session.
     * @param progress current operation counters and stage
     */
    void onProgress(MigrationProgress progress);
}
