package io.utililabs.jsm.api;

import java.util.*;
import java.util.concurrent.*;

/** Request-local counters. Heartbeats and state transitions share one serialized listener. */
final class ProgressTracker implements AutoCloseable {
    final long start=System.nanoTime();
    long analysisStart=start;
    MigrationProgress.Stage stage=MigrationProgress.Stage.DISCOVERY;
    int files,completed,total=-1,sql,processed,knownSql=-1;
    Counts counts=new Counts();
    // Only admitted physical files participate. Root errors, aliases and
    // synthetic scope diagnostics cannot satisfy another file's completion.
    private enum Outcome { PENDING, DONE, NO_SQL, SUPPORT, SQL, SUSPECT, EXCLUDED, FAILED }
    private static final class FileCount {
        Outcome outcome=Outcome.PENDING;
        int found,processed;
        long represented;
        boolean unknown,sqlCountKnown;
    }
    private final Map<String,FileCount> inventory=new LinkedHashMap<>();
    final List<String> sqlConflicts=new ArrayList<>();
    private int sqlCountsKnown;
    private void closeSqlCount(FileCount file) {
        if (file==null || file.sqlCountKnown) return;
        file.sqlCountKnown=true;
        sqlCountsKnown++;
        if (completeSql && !inventoryConflict && total>0 && total==sqlCountsKnown && inventory.size()==total)
            knownSql=sql;
    }
    private boolean inventoryConflict;
    boolean reconciled,sqlConflict;
    private final Map<String,Long> exclusions=new TreeMap<>();
    private Map<String,Long> exclusionSnapshot=Collections.emptyMap();

    synchronized void skip(String reason) {
        exclusions.merge(reason,1L,Long::sum);
        exclusionSnapshot=null;
    }

    synchronized Map<String,Long> exclusions() {
        if (exclusionSnapshot==null) exclusionSnapshot=Collections.unmodifiableMap(new TreeMap<>(exclusions));
        return exclusionSnapshot;
    }

    private boolean completeInventory=true,completeSql=true,closed;
    private final Map<String,String> active=new LinkedHashMap<>();
    private String discoveryPath="";
    private final ProgressDispatch dispatch;
    final boolean verifying;
    final boolean recovering;
    private final ScheduledExecutorService timer;
    private long lastEvent;
    int compared;

    ProgressTracker(JsmSession owner,ProgressListener listener,java.util.function.IntConsumer legacy,boolean verifying) {
        this(owner,listener,legacy,verifying,null,false);
    }

    static ProgressTracker forApply(JsmSession owner,MigrationRequest request,MigrationResult prepared) {
        if (prepared==null) return new ProgressTracker(owner,request.progressListener,request.progress,true);
        return new ProgressTracker(owner,request.progressListener,null,false,prepared.progress,false);
    }

    static ProgressTracker forRecovery(JsmSession owner,MigrationRequest request) {
        return new ProgressTracker(owner,request.progressListener,null,false,null,true);
    }

    final boolean writeOnly;
    private ProgressTracker(JsmSession owner,ProgressListener listener,java.util.function.IntConsumer legacy,
                    boolean verifying,MigrationProgress prepared,boolean recovery) {
        this.verifying=verifying;
        writeOnly=prepared!=null || recovery;
        recovering=recovery;
        if (recovery) completeSql=false;
        if (writeOnly) {
            stage=recovery?MigrationProgress.Stage.RECOVERY:MigrationProgress.Stage.APPLICATION;
            active.put(recovery?"<journal>":"<plan>",recovery?"RECOVERY_PREFLIGHT":"APPLY_PREFLIGHT");
            if (prepared!=null) {
                // The preparation run has closed. Copy immutable counters before
                // scheduling either the first listener event or the heartbeat.
                files=prepared.discoveredFiles;
                completed=prepared.completedFiles;
                total=prepared.totalFiles;
                reconciled=prepared.filesReconciled;
                exclusionSnapshot=prepared.discoveryExclusions;
                sql=prepared.discoveredSql;
                processed=prepared.completedSql;
                knownSql=prepared.totalSql;
                completeSql=knownSql>=0;
                counts.ready=prepared.ready;
                counts.unchanged=prepared.unchanged;
                counts.review=prepared.review;
                counts.failed=prepared.failed;
                counts.excluded=prepared.excluded;
                counts.sqlFiles=prepared.sqlFiles;
                counts.suspectedFiles=prepared.suspectedFiles;
                counts.noSqlFiles=prepared.noSqlFiles;
                counts.supportFiles=prepared.supportFiles;
                counts.failedFiles=prepared.failedFiles;
                counts.excludedFiles=prepared.excludedFiles;
            }
        }
        if (listener==null && legacy==null) { dispatch=null; timer=null; return; }
        dispatch=new ProgressDispatch(owner,listener,legacy);
        timer=Executors.newSingleThreadScheduledExecutor(r->{
            Thread thread=new Thread(r,"jsm-progress");
            thread.setDaemon(true);
            return thread;
        });
        boolean started=false;
        try {
            emit(true,"","");
            timer.scheduleAtFixedRate(this::heartbeat,1,1,TimeUnit.SECONDS);
            started=true;
        } finally {
            if (!started) close();
        }
    }
    private synchronized void heartbeat() { emit(false,"",""); }
    synchronized void discover(String path) { discoveryPath=path; files++; emit(false,"",""); }
    synchronized void incompleteInventory() { completeInventory=false; completeSql=false; total=-1; knownSql=-1; }
    synchronized void analysis() {
        analysis(files);
    }
    synchronized void analysis(int distinct) {
        stage=MigrationProgress.Stage.ANALYSIS;
        analysisStart=System.nanoTime();
        total=completeInventory?distinct:-1;
        discoveryPath="";
        emit(true,"","");
    }
    synchronized void begin(String file) { active.put(file,"READ"); emit(completed==0 && active.size()==1,"",""); }
    synchronized void indexed(String file) { active.remove(file); }
    synchronized void operation(String file,String name) { active.put(file,name); emit(false,"",""); }
    synchronized void task(String file,String operation) { active.clear(); active.put(file,operation); emit(true,"",""); }
    synchronized void verified(int count) { compared=count; emit(false,"",""); }
    synchronized void verification() { stage=MigrationProgress.Stage.VERIFICATION; task("<plan>","PLAN_REPLAY"); }
    synchronized void application() {
        stage=MigrationProgress.Stage.APPLICATION;
        task("<plan>","APPLY_PREFLIGHT");
    }
    void foundSql(int n,boolean all) { foundSql(null,n,all); }
    synchronized void foundSql(String path,int n,boolean all) {
        FileCount file=inventory.get(path);
        if (file!=null) file.found+=n;
        sql+=n;
        // ScriptLayout only sends the count after finding every boundary.
        // Other containers can still contribute units until their file closes.
        if (all && completeSql) knownSql=sql;
        else closeSqlCount(file);
    }
    void processedSql() { processedSql(null); }
    synchronized void processedSql(String path) {
        FileCount file=inventory.get(path);
        if (file!=null) file.processed++;
        processed++;
        emit(false,"","");
    }
    void containerSql(int n) { containerSql(null,n); }
    synchronized void containerSql(String path,int n) {
        FileCount file=inventory.get(path);
        if (file!=null) { file.found+=n; file.processed+=n; }
        sql+=n; processed+=n;
        emit(false,"","");
    }
    synchronized void count(MigrationResult.Entry entry) { counts.include(entry); }
    static final class Counts {
        int ready,unchanged,review,failed,excluded;
        int sqlFiles,suspectedFiles,noSqlFiles,supportFiles,failedFiles,excludedFiles;
        void include(MigrationResult.Entry entry) {
            // A delimiter edit belongs to the script but is not another SQL.
            // File-level failures remain visible even with an unknown denominator.
            int units=Math.max(1,entry.sqlUnits);
            switch (entry.status) {
                case "READY_STATIC": ready+=entry.migrationSqlUnits(); break;
                case "UNCHANGED": unchanged+=entry.migrationSqlUnits(); break;
                case "REVIEW_REQUIRED":
                    // A schema advisory guards application but contributes no business statement.
                    if (entry.sqlUnits!=0 || !Diagnostic.schemaOwner(entry.path)) review+=units;
                    break;
                case "FAILED": case "INVALID_INPUT": failed+=units; break;
                case "EXCLUDED_BINARY": excluded++; break;
                default: break;
            }
        }
    }
    synchronized void incompleteSql() { completeSql=false; knownSql=-1; }
    synchronized void incompleteSql(String path) {
        FileCount file=inventory.get(path);
        if (file!=null) file.unknown=true;
        incompleteSql();
    }
    synchronized void admit(String path) {
        if (inventory.putIfAbsent(path,new FileCount())!=null) inventoryConflict=true;
    }
    private static Outcome outcome(MigrationResult.Entry entry) {
        switch (entry.status) {
            case "FAILED": case "INVALID_INPUT": return Outcome.FAILED;
            case "EXCLUDED_BINARY": return Outcome.EXCLUDED;
            case "NO_SQL": return Outcome.NO_SQL;
            default:
                if (entry.sqlUnits<0 || entry.sqlUnits==0 && entry.status.equals("REVIEW_REQUIRED"))
                    return Outcome.SUSPECT;
                return entry.sqlUnits>0?Outcome.SQL:Outcome.SUPPORT;
        }
    }
    List<String> reconcile(List<MigrationResult.Entry> entries) {
        return reconcile(entries,()->{});
    }

    // All workers have joined. Keep the last complete snapshot visible to
    // heartbeats and do not call a cancellation supplier under our monitor.
    List<String> reconcile(List<MigrationResult.Entry> entries,Runnable checkpoint) {
        Counts totals=new Counts();
        long represented=0;
        int visited=0;
        for (MigrationResult.Entry entry:entries) {
            if ((visited++&255)==0) checkpoint.run();
            FileCount file=inventory.get(entry.path);
            if (entry.sqlUnits<0) incompleteSql(entry.path);
            else if (!entry.sharedDefinition) {
                represented+=entry.sqlUnits;
                if (file!=null) file.represented+=entry.sqlUnits;
            }
            totals.include(entry);
            if (file==null || file.outcome==Outcome.PENDING) continue;
            Outcome next=outcome(entry);
            if (next.ordinal()>file.outcome.ordinal()) file.outcome=next;
        }
        List<String> missing=new ArrayList<>();
        for (Map.Entry<String,FileCount> file:inventory.entrySet()) {
            if ((visited++&255)==0) checkpoint.run();
            FileCount item=file.getValue();
            // A damaged sibling makes only the global denominator unknown.
            // It must not hide a lost or double-counted statement here.
            if (!item.unknown && item.outcome.ordinal()>Outcome.DONE.ordinal() &&
                    (item.found!=item.processed || item.represented!=item.found)) {
                sqlConflicts.add(file.getKey());
                item.outcome=Outcome.FAILED;
            }
            switch (item.outcome) {
                case SQL: totals.sqlFiles++; break;
                case SUSPECT: totals.suspectedFiles++; break;
                case NO_SQL: totals.noSqlFiles++; break;
                case SUPPORT: totals.supportFiles++; break;
                case EXCLUDED: totals.excludedFiles++; break;
                case FAILED: totals.failedFiles++; break;
                default: missing.add(file.getKey()); totals.failedFiles++;
            }
        }
        if (inventoryConflict || total>=0 && total!=inventory.size()) missing.add("<scope>");
        inventory.clear();
        checkpoint.run();
        synchronized (this) {
            counts=totals;
            sqlConflict=!sqlConflicts.isEmpty() || completeSql && (represented!=sql || represented!=processed);
            if (sqlConflict) incompleteSql();
            reconciled=missing.isEmpty();
            if (!reconciled) incompleteInventory();
        }
        return missing;
    }
    synchronized void error(String path,String code) { emit(true,path,code); }
    synchronized void done(String path) {
        active.remove(path);
        FileCount file=inventory.get(path);
        if (file==null || file.outcome!=Outcome.PENDING) { inventoryConflict=true; return; }
        if (!file.unknown && file.processed!=file.found) incompleteSql();
        closeSqlCount(file);
        file.outcome=Outcome.DONE;
        completed++;
        emit(completed==1 || completed==total,"","");
    }
    synchronized MigrationProgress finish() {
        stage=MigrationProgress.Stage.FINALIZATION;
        active.clear();
        return analysisSnapshot();
    }
    private MigrationProgress emit(boolean force,String file,String code) {
        if (closed || !force && (dispatch==null || System.nanoTime()-lastEvent<250000000L)) return null;
        String op=stage.name();
        if (file.isEmpty() && !active.isEmpty()) file=active.keySet().iterator().next();
        if (!file.isEmpty()) op=active.getOrDefault(file,op);
        if (file.isEmpty() && stage==MigrationProgress.Stage.DISCOVERY) file=discoveryPath;
        lastEvent=System.nanoTime();
        MigrationProgress snapshot=new MigrationProgress(this,file,op,code);
        if (dispatch!=null) dispatch.offer(snapshot);
        return snapshot;
    }
    // Freeze the analysis denominator before replay as well as at finalization.
    synchronized MigrationProgress analysisSnapshot() {
        knownSql=completeSql && sql==processed?sql:-1;
        return emit(true,"","");
    }
    List<String> finishDelivery() throws java.io.InterruptedIOException {
        if (timer!=null) timer.shutdownNow();
        return dispatch==null?Collections.emptyList():dispatch.finish();
    }
    public synchronized void close() {
        closed=true;
        if (timer!=null) timer.shutdownNow();
        if (dispatch!=null) dispatch.close();
    }
}
