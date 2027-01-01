package io.utililabs.jsm.api;

import java.nio.file.Path;

/** Verify a saved plan against the current inputs without applying it. Instances are immutable. */
public final class VerifyRequest {
    final Path plan;
    final MigrationRequest migration;

    /**
     * Verify a saved plan against the current inputs without applying it.
     *
     * @param plan local plan file
     * @param migration original migration settings and input scope
     * @throws IllegalArgumentException if plan or migration is null
     */
    public VerifyRequest(Path plan,MigrationRequest migration) {
        this.plan=MigrationRequest.required(plan,"PLAN_PATH_REQUIRED");
        this.migration=MigrationRequest.required(migration,"MIGRATION_REQUEST_REQUIRED");
    }
}
