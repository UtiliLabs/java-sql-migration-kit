package io.utililabs.jsm.api;

import java.nio.file.Path;

/** Compare two reports, optionally checking recurrence against earlier evidence. Instances are immutable. */
public final class CompareRequest {
    final Path baseline,current,history;
    /**
     * Compare two reports, optionally checking recurrence against earlier evidence.
     *
     * @param baseline baseline report
     * @param current current report
     * @throws IllegalArgumentException if baseline or current is null
     */
    public CompareRequest(Path baseline,Path current) {
        this(baseline,current,null);
    }

    /**
     * Compare two reports, optionally checking recurrence against earlier evidence.
     *
     * @param baseline baseline report
     * @param current current report
     * @param history optional report preceding the baseline, or null
     * @throws IllegalArgumentException if baseline or current is null
     */
    public CompareRequest(Path baseline,Path current,Path history) {
        this.history=history;
        this.baseline=MigrationRequest.required(baseline,"BASELINE_PATH_REQUIRED");
        this.current=MigrationRequest.required(current,"CURRENT_PATH_REQUIRED");
    }
}
