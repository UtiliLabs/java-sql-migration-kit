package io.utililabs.jsm.api;

import java.nio.file.Path;

/** Apply a saved plan in place or to a separate destination. Instances are immutable. */
public final class ApplyRequest {
    final Path plan;
    final Path output;
    final MigrationRequest migration;
    final boolean allowPartial, allowDirty;

    /**
     * Apply a saved plan in place or to a separate destination.
     *
     * @param plan local plan file
     * @param migration original migration settings and input scope
     * @param allowPartial whether to permit eligible independent changes when other work is unresolved
     * @param allowDirty whether to allow pre-existing Git changes
     * @throws IllegalArgumentException if plan or migration is null
     */
    public ApplyRequest(Path plan,MigrationRequest migration,boolean allowPartial,boolean allowDirty) {
        this(plan,migration,allowPartial,allowDirty,null);
    }

    /**
     * Apply a saved plan in place or to a separate destination.
     *
     * @param plan local plan file
     * @param migration original migration settings and input scope
     * @param allowPartial whether to permit eligible independent changes when other work is unresolved
     * @param allowDirty whether to allow pre-existing Git changes
     * @param output separate destination, or null for in-place application
     * @throws IllegalArgumentException if plan or migration is null
     */
    public ApplyRequest(Path plan,MigrationRequest migration,boolean allowPartial,boolean allowDirty,Path output) {
        this.plan=MigrationRequest.required(plan,"PLAN_PATH_REQUIRED");
        this.migration=MigrationRequest.required(migration,"MIGRATION_REQUEST_REQUIRED");
        this.allowPartial=allowPartial;
        this.allowDirty=allowDirty;
        this.output=output;
    }
}
