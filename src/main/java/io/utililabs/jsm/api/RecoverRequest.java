package io.utililabs.jsm.api;

import java.nio.file.Path;

/** Recover the original files from a journal and its backups. Instances are immutable. */
public final class RecoverRequest {
    final Path journal;
    final MigrationRequest migration;

    /**
     * Recover the original files from a journal and its backups.
     *
     * @param journal local recovery journal
     * @param migration original migration settings and input scope
     * @throws IllegalArgumentException if journal or migration is null
     */
    public RecoverRequest(Path journal,MigrationRequest migration) {
        this.journal=MigrationRequest.required(journal,"JOURNAL_PATH_REQUIRED");
        this.migration=MigrationRequest.required(migration,"MIGRATION_REQUEST_REQUIRED");
    }
}
