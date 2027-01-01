package io.utililabs.jsm;

import io.utililabs.jsm.api.*;
import java.io.InterruptedIOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Reproducible integration workload, excluded from ordinary unit test discovery. */
public final class CorpusMeasurement {
    private static final int BATCH=100;
    private CorpusMeasurement() {}

    public static void main(String[] args) throws Exception {
        int count=Integer.parseInt(args[0]);
        if (count!=1000 && count!=10000 && count!=100000) throw new IllegalArgumentException();
        java.lang.management.OperatingSystemMXBean os=ManagementFactory.getOperatingSystemMXBean();
        Object memory=ManagementFactory.getPlatformMBeanServer().getAttribute(
                new javax.management.ObjectName("java.lang:type=OperatingSystem"),"TotalMemorySize");
        System.out.printf(Locale.ROOT,"java=%s os=%s %s arch=%s cpuCount=%d physicalBytes=%s maxHeapBytes=%d%n",
                System.getProperty("java.version"),os.getName(),os.getVersion(),os.getArch(),os.getAvailableProcessors(),
                memory,Runtime.getRuntime().maxMemory());
        Path dir=Files.createTempDirectory("jsm-corpus-");
        List<Path> owned=new ArrayList<>();
        try {
            for (int file=0;file<count/BATCH;file++) {
                StringBuilder input=new StringBuilder();
                for (int i=0;i<BATCH;i++) input.append("SELECT CAST(").append(file*BATCH+i)
                        .append(" AS DECIMAL(6,0)) AS [value_key] /* 보존 */;\n");
                Path path=dir.resolve("part-"+file+".sql");
                Files.write(path,input.toString().getBytes(StandardCharsets.UTF_8),StandardOpenOption.CREATE_NEW);
                owned.add(path);
            }
            run("cold",dir,count);
            run("warm",dir,count);
            long[] durations=new long[20];
            for (int i=0;i<durations.length;i++) durations[i]=measure(owned.get(i%owned.size()),BATCH);
            Arrays.sort(durations);
            System.out.println("requestSql="+BATCH+" observations=20 p95Nanos="+durations[18]);
            concurrent(owned);
            cancel(dir);
            // Request a deliberately small depth. A limit must not be reported as success.
            try (JsmSession session=Jsm.open()) {
                StringBuilder nested=new StringBuilder("SELECT ");
                for (int i=0;i<128;i++) nested.append('(');
                nested.append("CAST(1 AS DECIMAL(6,0))");
                for (int i=0;i<128;i++) nested.append(')');
                MigrationResult result=session.convert(request().sql(nested.append(" AS [n]").toString())
                        .limits(Limits.builder().maxParseDepth(16).build()).build());
                if (result.exitCode()==0 || result.getDiagnostics().stream().noneMatch(d->
                        d.code.contains("DEPTH") || d.code.contains("LIMIT"))) throw new AssertionError("depth not diagnosed");
                System.out.println("complexLimit="+result.getDiagnostics().get(0).code);
            }
        } finally {
            for (Path file:owned) Files.deleteIfExists(file);
            Files.deleteIfExists(dir);
        }
    }

    private static MigrationRequest.Builder request() {
        return MigrationRequest.builder().from("sqlserver").to("postgresql");
    }

    private static long measure(Path input,int count) throws Exception {
        MigrationRequest request=request().source(input).build();
        long start=System.nanoTime();
        long elapsed;
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request);
            elapsed=System.nanoTime()-start;
            if (result.exitCode()!=0 || !result.sqlCoverage.complete || result.sqlCoverage.ready!=count ||
                    result.progress.completedSql!=count || result.getPlan().size()!=count)
                throw new AssertionError("incomplete conversion "+result.sqlCoverage.ready+"/"+count);
            verifyCoordinates(result,input,count);
        }
        return elapsed;
    }

    // A duplicate and an omission cancel out in the aggregate count. Check
    // the original file/line pairs outside the measured conversion interval.
    private static void verifyCoordinates(MigrationResult result,Path input,int count) {
        Map<String,BitSet> expected=new HashMap<>();
        for (int i=0;i<count/BATCH;i++)
            expected.put(count==BATCH?input.getFileName().toString():"part-"+i+".sql",new BitSet(BATCH));
        for (MigrationResult.Entry entry:result.getPlan()) {
            String key=entry.path.replace('\\','/');
            BitSet seen=expected.get(key.substring(key.lastIndexOf('/')+1));
            if (seen==null || entry.ranges.isEmpty()) throw new AssertionError("missing file or edit");
            int line=entry.ranges.get(0).startLine;
            if (line<1 || line>BATCH || seen.get(line-1)) throw new AssertionError("unexpected or duplicate line");
            seen.set(line-1);
            // Each preceding line has two three-byte Korean characters.
            int extraBytes=4*(line-1);
            for (MigrationResult.Change edit:entry.ranges) {
                if (edit.startLine!=line || edit.endLine!=line || edit.byteStart-edit.start!=extraBytes ||
                        edit.byteEnd-edit.end!=extraBytes) throw new AssertionError("edit outside expected UTF-8 span");
            }
        }
        for (BitSet seen:expected.values())
            if (seen.cardinality()!=BATCH) throw new AssertionError("missing line");
    }

    private static void run(String label,Path input,int count) throws Exception {
        MemoryMXBean heap=ManagementFactory.getMemoryMXBean();
        AtomicLong peak=new AtomicLong(heap.getHeapMemoryUsage().getUsed());
        ScheduledExecutorService sampler=Executors.newSingleThreadScheduledExecutor();
        try {
            sampler.scheduleAtFixedRate(()->peak.accumulateAndGet(heap.getHeapMemoryUsage().getUsed(),Math::max),
                    0,10,TimeUnit.MILLISECONDS);
            long time=measure(input,count);
            peak.accumulateAndGet(heap.getHeapMemoryUsage().getUsed(),Math::max);
            System.out.printf(Locale.ROOT,"%s sql=%d nanos=%d sqlPerSecond=%.2f sampledPeakHeapBytes=%d sampleMs=10%n",
                    label,count,time,1e9*count/time,peak.get());
        } finally { stop(sampler); }
    }

    private static void concurrent(List<Path> inputs) throws Exception {
        ExecutorService workers=Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier barrier=new CyclicBarrier(2);
            List<Future<Long>> jobs=new ArrayList<>();
            for (int i=0;i<2;i++) {
                Path input=inputs.get(i);
                jobs.add(workers.submit(()->{ barrier.await(30,TimeUnit.SECONDS); return measure(input,BATCH); }));
            }
            for (Future<Long> job:jobs) System.out.println("concurrentBatchNanos="+job.get(2,TimeUnit.MINUTES));
        } finally { stop(workers); }
    }

    private static void cancel(Path input) throws Exception {
        AtomicInteger checks=new AtomicInteger();
        AtomicLong requested=new AtomicLong();
        try (JsmSession session=Jsm.open()) {
            MigrationRequest request=request().source(input).cancelled(()->{
                if (checks.incrementAndGet()<100) return false;
                requested.compareAndSet(0,System.nanoTime());
                return true;
            }).build();
            MigrationResult stopped=session.convert(request);
            if (stopped.exitCode()==0 || stopped.getDiagnostics().stream().noneMatch(d->d.code.contains("CANCELLED")))
                throw new AssertionError("cancellation not diagnosed");
        } catch (InterruptedIOException cancelled) {
            if (!"CANCELLED".equals(cancelled.getMessage())) throw cancelled;
        }
        if (requested.get()==0) throw new AssertionError("cancellation not requested");
        System.out.println("cancelNanos="+(System.nanoTime()-requested.get()));
    }

    private static void stop(ExecutorService service) throws InterruptedException {
        service.shutdownNow();
        if (!service.awaitTermination(30,TimeUnit.SECONDS)) throw new AssertionError("worker leak");
    }
}
