package io.utililabs.jsm.api;

/** File percentages describe the analysis phase. An unknown total, percentage or ETA is -1. */
public final class MigrationProgress {
    /** Processing phases in an operation. */
    public enum Stage {
        /** Find and classify inputs. */
        DISCOVERY,
        /** Analyze statements and plan changes. */
        ANALYSIS,
        /** Verify results against evidence. */
        VERIFICATION,
        /** Apply approved changes. */
        APPLICATION,
        /** Recover an interrupted transaction. */
        RECOVERY,
        /** Reconcile results and close resources. */
        FINALIZATION
    }
    /** Phase at snapshot creation. */
    public final Stage stage;
    /** Current phase number and total phases in this operation. */
    public final int stageNumber, stageCount;
    /** Files discovered, finished and expected across all selected paths. */
    public final int discoveredFiles, completedFiles, totalFiles;
    /** Exclusive outcomes for admitted files, available after reference resolution. */
    public final int sqlFiles,suspectedFiles,noSqlFiles,supportFiles,failedFiles,excludedFiles;
    /** Whether file classification totals have been reconciled with discovery. */
    public final boolean filesReconciled;
    /** SQL units discovered, finished and expected across all selected paths. */
    public final int discoveredSql, completedSql, totalSql;
    /** Percentage of identified statements processed, independent of file completion.
     * @return -1 until every input has a known SQL count or if there are no statements */
    public int sqlPercent() {
        return totalSql>0 && completedSql>=0 && completedSql<=totalSql?(int)(100L*completedSql/totalSql):-1;
    }
    /** SQL units compared during verification. */
    public final int comparedSql;
    /** Outcome counts and overall completion percentage when known. */
    public final int ready, unchanged, review, failed, excluded, percent;
    /** Skipped entries by cause. A pruned directory is one entry, not a count of unseen files. */
    public final java.util.Map<String,Long> discoveryExclusions;
    /** Whether the current phase can still honor cancellation. */
    public final boolean cancellable;
    /** Elapsed time and estimated time left in milliseconds when available. */
    public final long elapsedMillis, estimatedRemainingMillis;
    /** Current file, operation and applicable diagnostic code. */
    public final String currentFile, operation, diagnosticCode;

    MigrationProgress(ProgressTracker tracker,String file,String operation,String diagnostic) {
        discoveryExclusions=tracker.exclusions();
        stage=tracker.stage;
        stageCount=tracker.writeOnly?2:tracker.verifying?4:3;
        stageNumber=stage==Stage.FINALIZATION?stageCount:tracker.writeOnly?1:
                stage==Stage.APPLICATION?stageCount-1:stage.ordinal()+1;
        discoveredFiles=tracker.files;
        completedFiles=tracker.completed;
        totalFiles=tracker.total;
        filesReconciled=tracker.reconciled;
        sqlFiles=tracker.counts.sqlFiles; suspectedFiles=tracker.counts.suspectedFiles;
        noSqlFiles=tracker.counts.noSqlFiles; supportFiles=tracker.counts.supportFiles;
        failedFiles=tracker.counts.failedFiles; excludedFiles=tracker.counts.excludedFiles;
        discoveredSql=tracker.sql;
        completedSql=tracker.processed;
        totalSql=tracker.knownSql;
        comparedSql=tracker.compared;
        ready=tracker.counts.ready; unchanged=tracker.counts.unchanged; review=tracker.counts.review; failed=tracker.counts.failed; excluded=tracker.counts.excluded;
        int denominator=totalFiles==0?totalSql:totalFiles;
        int numerator=totalFiles==0?completedSql:completedFiles;
        percent=(stage==Stage.ANALYSIS || stage==Stage.FINALIZATION && !tracker.recovering) && denominator>0?
                (int)(100L*numerator/denominator):-1;
        currentFile=file; this.operation=operation; diagnosticCode=diagnostic;
        elapsedMillis=(System.nanoTime()-tracker.start)/1000000L;
        long analysisMillis=(System.nanoTime()-tracker.analysisStart)/1000000L;
        estimatedRemainingMillis=stage==Stage.ANALYSIS && numerator>0 && denominator>numerator && analysisMillis>=1000?
                (long)((double)analysisMillis*(denominator-numerator)/numerator):-1;
        cancellable=stage!=Stage.FINALIZATION;
    }
}
