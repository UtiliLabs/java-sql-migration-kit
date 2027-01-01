package io.utililabs.jsm.cli;

import io.utililabs.jsm.api.*;
import java.io.PrintWriter;
import java.util.Locale;
import java.util.concurrent.*;

/** Transient terminal status, or sparse newline-delimited milestones when redirected. */
final class ConsoleProgress implements ProgressListener, AutoCloseable {
    private final PrintWriter err;
    private final boolean terminal, verbose, quiet;
    private final int terminalColumns;
    private MigrationProgress.Stage lastStage;
    private long lastPrint;
    private int width;
    private ScheduledExecutorService reportTimer;
    private final long start=System.nanoTime();
    private String reportName="";
    private int reportsDone,reportsTotal;

    ConsoleProgress(PrintWriter err,boolean terminal,boolean verbose,boolean quiet) {
        this.err=err; this.terminal=terminal; this.verbose=verbose; this.quiet=quiet;
        String columns=System.getenv("COLUMNS");
        terminalColumns=columns!=null && columns.matches("[0-9]{1,3}")?Math.max(20,Integer.parseInt(columns)):80;
    }
    public synchronized void onProgress(MigrationProgress p) {
        if (!p.diagnosticCode.isEmpty()) {
            clear();
            err.println("진단  "+safe(p.currentFile)+"  "+p.diagnosticCode);
            err.flush();
        }
        if (quiet) return;
        long now=System.nanoTime();
        boolean changed=lastStage!=p.stage;
        long interval=terminal?500000000L:verbose?2000000000L:30000000000L;
        if (!changed && now-lastPrint<interval) return;
        lastStage=p.stage;
        lastPrint=now;
        String phase=p.stage==MigrationProgress.Stage.DISCOVERY?"탐색":p.stage==MigrationProgress.Stage.ANALYSIS?"분석":
                p.stage==MigrationProgress.Stage.VERIFICATION?"검증":p.stage==MigrationProgress.Stage.APPLICATION?"적용":
                p.stage==MigrationProgress.Stage.RECOVERY?"복구":"결과 정리";
        StringBuilder line=new StringBuilder().append('[').append(p.stageNumber).append('/').append(p.stageCount).append("] ").append(phase);
        if (p.totalFiles<0) line.append("  파일 ").append(p.discoveredFiles).append(" 발견 · ").append(p.completedFiles).append(" 완료");
        else line.append("  파일 ").append(p.completedFiles).append('/').append(p.totalFiles);
        if (p.percent>=0 && p.totalFiles>0) line.append(" (").append(p.percent).append("%)");
        line.append("  SQL ").append(p.completedSql).append('/').append(p.totalSql<0?"?":p.totalSql);
        if (p.sqlPercent()>=0) line.append(" (").append(p.sqlPercent()).append("%)");
        if (p.comparedSql>0) line.append("  정적 재검증 ").append(p.comparedSql);
        if (p.stage!=MigrationProgress.Stage.DISCOVERY)
            line.append("  변환 ").append(p.ready).append(" 유지 ").append(p.unchanged).append(" 검토 ").append(p.review).append(" 실패 ").append(p.failed);
        line.append("  ").append(time(p.elapsedMillis));
        if (p.estimatedRemainingMillis>=0) line.append("  남음 약 ").append(time(p.estimatedRemainingMillis));
        if (!p.currentFile.isEmpty()) line.append("  ").append(operation(p.operation)).append(' ').append(safe(p.currentFile));
        if (verbose && !p.currentFile.isEmpty()) line.append(" · ").append(p.operation);
        if (terminal) {
            String compact=p.stageNumber+"/"+p.stageCount+" "+phase+" "+p.completedFiles+"/"+(p.totalFiles<0?"?":p.totalFiles)+
                    (p.percent<0 || p.totalFiles==0?"":" "+p.percent+"%")+" SQL "+p.completedSql+"/"+(p.totalSql<0?"?":p.totalSql)+
                    (p.sqlPercent()>=0?" "+p.sqlPercent()+"%":"")+
                    " 변"+p.ready+" 유"+p.unchanged+" 검"+p.review+" 실"+p.failed+" "+time(p.elapsedMillis)+
                    (p.estimatedRemainingMillis<0?"":" ~"+time(p.estimatedRemainingMillis))+
                    (p.currentFile.isEmpty()?"":" "+operation(p.operation)+" "+safe(p.currentFile));
            String activity=p.stageNumber+"/"+p.stageCount+" "+phase+" "+time(p.elapsedMillis)+
                    (p.estimatedRemainingMillis<0?"":" ~"+time(p.estimatedRemainingMillis))+
                    (p.currentFile.isEmpty()?"":" "+operation(p.operation));
            String outcomes="변환 "+p.ready+" 유지 "+p.unchanged+" 검토 "+p.review+" 실패 "+p.failed;
            String visible=terminalStatus(verbose?line.toString():compact,activity,outcomes,p.currentFile,
                    terminalColumns-1,p.elapsedMillis);
            err.print('\r');
            err.print(visible);
            int next=columns(visible);
            for (int i=next;i<width;i++) err.print(' ');
            width=next;
        } else err.println(line);
        err.flush();
    }
    synchronized void reporting(String name,int total) {
        if (quiet) return;
        clear();
        err.println("[3/3] 보고서 작성  "+safe(name));
        err.flush();
        reportsTotal=total;
        long seconds=terminal?1:verbose?2:30;
        reportTimer=Executors.newSingleThreadScheduledExecutor(r->{
            Thread thread=new Thread(r,"jsm-report-progress"); thread.setDaemon(true); return thread;
        });
        reportTimer.scheduleAtFixedRate(this::reportHeartbeat,seconds,seconds,TimeUnit.SECONDS);
    }
    synchronized void reportingFinished() {
        if (reportTimer!=null) { reportTimer.shutdownNow(); reportTimer=null; }
        clear();
    }
    synchronized void writing(String name) { reportName=safe(name); }
    synchronized void reported() { reportsDone++; }
    private synchronized void reportHeartbeat() {
        if (reportTimer==null) return;
        String line="[3/3] 보고서 "+reportsDone+"/"+reportsTotal+"  "+reportName+"  "+time((System.nanoTime()-start)/1000000L);
        if (terminal) {
            clear(); String shown=fit(line,terminalColumns-1);
            err.print(shown); width=columns(shown);
        } else err.println(line);
        err.flush();
    }
    private static final java.util.regex.Pattern CONTROLS=
            java.util.regex.Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");

    // Rendering only. Keep API, JSON and patch paths byte-for-byte intact.
    static String display(Object value) {
        return CONTROLS.matcher(String.valueOf(value)).replaceAll("?");
    }

    private static String safe(String file) {
        String name=display(file);
        if (name.length()<=64 || name.codePointCount(0,name.length())<=64) return name;
        return "…"+name.substring(name.offsetByCodePoints(name.length(),-63));
    }
    private static String operation(String name) {
        switch (name) {
            case "READ": return "읽기";
            case "SQL_ANALYSIS": return "SQL 분석";
            case "EXTRACT_AND_ANALYZE": return "추출·분석";
            case "DISCOVERY": return "탐색";
            default: return name;
        }
    }
    // Keep one line even on non-ANSI terminals. If the complete status
    // would wrap, alternate totals, active file and outcomes without scrolling.
    static String terminalStatus(String full,String activity,String outcomes,String path,int limit,long millis) {
        if (columns(full)<=limit) return full;
        int page=(int)(millis/3000%3);
        if (page==0) return fit(full,limit);
        if (page==2) return fit(outcomes,limit);
        if (path.isEmpty()) return fit(activity,limit);
        String name=safe(path);
        int available=limit-columns(activity)-1;
        if (available<8) return suffix(name,limit);
        return activity+" "+suffix(name,available);
    }
    private static String suffix(String text,int limit) {
        if (columns(text)<=limit) return text;
        int start=text.length(),used=1;
        while (start>0) {
            int cp=text.codePointBefore(start);
            used+=cp>=0x1100?2:1;
            if (used>limit) break;
            start-=Character.charCount(cp);
        }
        return "…"+text.substring(start);
    }

    private static String fit(String text,int limit) {
        int width=0;
        for (int i=0;i<text.length();) {
            int cp=text.codePointAt(i);
            width+=cp>=0x1100?2:1;
            if (width>limit) return text.substring(0,i);
            i+=Character.charCount(cp);
        }
        return text;
    }
    static String time(long millis) {
        long seconds=millis/1000;
        return String.format(Locale.ROOT,"%d:%02d:%02d",seconds/3600,seconds/60%60,seconds%60);
    }
    private void clear() {
        if (width==0) return;
        err.print('\r');
        char[] blank=new char[width];
        java.util.Arrays.fill(blank,' ');
        err.print(blank);
        err.print('\r');
        width=0;
    }
    private static int columns(CharSequence line) {
        int n=0;
        for (int i=0;i<line.length();) {
            int cp=Character.codePointAt(line,i);
            n+=cp>=0x1100?2:1;
            i+=Character.charCount(cp);
        }
        return n;
    }
    public synchronized void close() {
        if (reportTimer!=null) { reportTimer.shutdownNow(); reportTimer=null; }
        if (width>0) { err.println(); width=0; err.flush(); }
    }
}
