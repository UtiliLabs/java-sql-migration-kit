package io.utililabs.jsm.api;

import java.io.InterruptedIOException;
import java.util.*;
import java.util.function.IntConsumer;

/** Bounded delivery of cumulative snapshots. No user code runs on a worker or under a tracker lock. */
final class ProgressDispatch implements AutoCloseable {
    private static final ThreadLocal<JsmSession> OWNER=new ThreadLocal<>();
    private final ArrayDeque<MigrationProgress> queue=new ArrayDeque<>();
    private final Set<String> failures=new LinkedHashSet<>();
    private final Thread worker;
    private boolean ending;
    private volatile boolean disposed;
    private volatile Error fatal;

    ProgressDispatch(JsmSession owner,ProgressListener listener,IntConsumer legacy) {
        worker=new Thread(()->{
            OWNER.set(owner);
            try { deliver(listener,legacy); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            // End this worker immediately. offer/finish transfer the same
            // Error to the caller. Rethrowing on this daemon as well would
            // expose arbitrary listener data to the JVM stderr handler.
            catch (Error error) { fatal=error; }
            finally { OWNER.remove(); }
        },"jsm-progress-listener");
        worker.setDaemon(true);
        worker.start();
    }

    static boolean checkReentry(JsmSession session) {
        JsmSession owner=OWNER.get();
        if (owner==session) throw new IllegalStateException("PROGRESS_SESSION_REENTRY");
        return owner!=null;
    }

    synchronized void offer(MigrationProgress event) {
        if (fatal!=null) throw fatal;
        if (ending) return;
        if (queue.size()==64) {
            // Coalesce repeated snapshots before discarding a diagnostic or
            // the first event of a phase. The incoming totals are cumulative.
            MigrationProgress.Stage prior=null;
            boolean removed=false;
            for (Iterator<MigrationProgress> iterator=queue.iterator();iterator.hasNext();) {
                MigrationProgress queued=iterator.next();
                if (queued.stage==prior && queued.diagnosticCode.isEmpty()) {
                    iterator.remove();
                    removed=true;
                    break;
                }
                prior=queued.stage;
            }
            if (!removed) queue.removeLast();
        }
        queue.addLast(event);
        notifyAll();
    }

    private synchronized MigrationProgress next() throws InterruptedException {
        while (queue.isEmpty() && !ending) wait();
        return queue.pollFirst();
    }

    private void deliver(ProgressListener listener,IntConsumer legacy) throws InterruptedException {
        int delivered=0;
        for (MigrationProgress event; (event=next())!=null;) {
            if (disposed) return;
            if (listener!=null) {
                try { listener.onProgress(event); }
                catch (RuntimeException ex) { record("PROGRESS_LISTENER_FAILED"); listener=null; }
                if (disposed) return;
                if (Thread.interrupted()) {
                    record("PROGRESS_LISTENER_FAILED");
                    listener=null;
                }
            }
            while (legacy!=null && delivered<event.completedFiles && !disposed) {
                try { legacy.accept(++delivered); }
                catch (RuntimeException ex) { record("PROGRESS_FILE_LISTENER_FAILED"); legacy=null; }
                if (disposed) return;
                if (Thread.interrupted()) {
                    record("PROGRESS_FILE_LISTENER_FAILED");
                    legacy=null;
                }
            }
        }
    }

    private synchronized void record(String code) { failures.add(code); }

    List<String> finish() throws InterruptedIOException {
        synchronized (this) { ending=true; notifyAll(); }
        try { worker.join(1000); }
        catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("CANCELLED");
        }
        if (worker.isAlive()) { record("PROGRESS_LISTENER_TIMEOUT"); close(); }
        if (fatal!=null) throw fatal;
        synchronized (this) { return new ArrayList<>(failures); }
    }

    public synchronized void close() {
        disposed=true;
        ending=true;
        queue.clear();
        notifyAll();
        worker.interrupt();
    }
}
