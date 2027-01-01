package io.utililabs.jsm.api;

import java.nio.file.Path;
import java.util.*;

/** File transaction outcome. Inspect recovery instructions before retrying an interrupted write. */
public final class ApplyResult {
    static String failureCode(java.io.IOException failure,String fallback) {
        if (failure instanceof java.nio.channels.ClosedByInterruptException ||
                failure instanceof java.io.InterruptedIOException && "CANCELLED".equals(failure.getMessage()))
            return "CANCELLED";
        if (failure instanceof java.nio.file.AccessDeniedException) return "WRITE_ACCESS_DENIED";
        // FileSystemException messages may be paths, even when they resemble identifiers.
        String code=failure.getClass()==java.io.IOException.class?failure.getMessage():null;
        return code!=null && failureStatus(code)!=null?code:fallback;
    }

    static String recoveryCode(java.io.IOException failure,String fallback) {
        String code=failureCode(failure,fallback);
        return Thread.currentThread().isInterrupted() || "CANCELLED".equals(code) ||
                failure instanceof java.io.InterruptedIOException?"RECOVERY_CANCELLED":code;
    }

    static String failureStatus(String code) {
        switch (code) {
            case "RECOVERY_REQUIRED": return "RECOVERY_REQUIRED";
            case "PATCH_EVIDENCE_MISMATCH": case "PATCH_COORDINATE_MISMATCH": case "PATCH_SOURCE_CONFLICT":
            case "PLAN_REPLAY_MISMATCH": case "TARGET_RESULT_CONFLICT": case "SOURCE_CHANGED": case "JOURNAL_AUTHORITY_MISMATCH":
            case "SCHEMA_SNAPSHOT_EXPIRED": case "RESULT_VERIFICATION_MISMATCH": case "SCHEMA_CHANGED": return "MISMATCH";
            case "GIT_SOURCE_DIRTY": case "GIT_PATCH_OVERLAP": case "APPLY_REVIEW_REQUIRED": case "SCHEMA_WRITE_CONFLICT":
            case "GIT_SOURCE_TRACKING_REQUIRED": case "GIT_FILTER_CONTEXT_REQUIRED": case "GIT_DIRTY_COORDINATE_UNAVAILABLE":
            case "SOURCE_AUTHORITY_CONFLICT": case "ATOMIC_SOURCE_REPLACEMENT_UNAVAILABLE": case "SOURCE_LINK_COUNT_CONFLICT":
            case "PATCH_PAYLOAD_LIMIT": case "JSON_DOCUMENT_VALUE_LIMIT": case "VERIFICATION_EVIDENCE_LIMIT":
            case "RESULT_VERIFICATION_INCOMPLETE": case "SOURCE_ATTRIBUTES_CHANGED": case "SOURCE_ATTRIBUTES_UNCONFIRMED": return "REVIEW_REQUIRED";
            case "APPLY_PLAN_PATH_REQUIRED": case "BACKUP_SIZE_LIMIT": case "CANCELLATION_SIGNAL_FAILED":
            case "CANCELLED": case "EXPORT_CONTENT_CHANGED": case "EXPORT_OUTPUT_CONFLICT":
            case "EXPORT_PATH_COLLISION": case "EXPORT_SCOPE_CONFLICT": case "FILE_READ_INVALID_COUNT":
            case "INPUT_MEMORY_LIMIT": case "PATCH_MEMORY_LIMIT": case "FILE_SIZE_LIMIT": case "GIT_STATUS_UNAVAILABLE": case "JOURNAL_DUPLICATE_SOURCE":
            case "JOURNAL_FORMAT_INVALID": case "JOURNAL_PATH_INVALID": case "JOURNAL_SCOPE_MISMATCH":
            case "JOURNAL_SIZE_LIMIT": case "JOURNAL_STATE_INVALID": case "JOURNAL_SYNC_UNAVAILABLE":
            case "LOCAL_PATH_REQUIRED": case "OUTPUT_LINK_OR_DIRECTORY_CONFLICT": case "PATCH_BYTE_MISMATCH":
            case "PATCH_CONFLICT": case "PATCH_EVIDENCE_INCOMPLETE": case "PATCH_SIZE_LIMIT":
            case "PLAN_FORMAT_INVALID": case "PLAN_INPUT_UNAVAILABLE": case "PRIVATE_OUTPUT_PERMISSIONS_UNAVAILABLE":
            case "RECOVERY_SOURCE_CHANGED": case "RESULT_MARKER_INVALID": case "SOURCE_ANALYSIS_INCOMPLETE":
            case "SOURCE_IDENTITY_UNAVAILABLE": case "SOURCE_LINK": case "SOURCE_LOCKED":
            case "SOURCE_OR_BACKUP_HASH_MISMATCH": case "SOURCE_PATH_REQUIRED": case "SOURCE_SCOPE_CHANGED":
            case "SOURCE_SYNC_UNAVAILABLE": case "SQL_ENCODING_SIZE_MISMATCH": case "STAGED_SOURCE_CHANGED":
            case "VERIFICATION_EVIDENCE_INVALID": case "WRITE_ACCESS_DENIED": case "WRITE_IO_FAILED":
            case "WRITE_SIZE_INVALID": case "WRITE_SPACE_INSUFFICIENT": case "WRITE_STORE_READ_ONLY":
                return "ERROR";
            case "WRITE_FAILED": return "ERROR";
            default: return null;
        }
    }

    /** Operation state, reason, journal and output locations, and the first replay difference. */
    public final String status,code,journal,output,replayDifference;
    /** First differing live entry, absent when a mismatch cannot be localized. */
    public final VerificationResult.Location replayLocation;
    /** Separate from the file outcome so cleanup can never erase an applied journal. */
    public final String cleanupCode,defectSignature;
    /** Number of files affected by the operation. */
    public final int affectedFiles;
    /** Per-file disposition keyed by the same root-relative identity as the plan. */
    public final Map<String,String> fileOutcomes;
    /** In live plan order. An exported sibling never implies that a held SQL was exported. */
    public final List<StatementOutcome> statementOutcomes;
    /** Dispositions for materialized evidence only. Counts never infer SQL from a published sibling. */
    public final OutcomeCounts outcomeCounts;
    /** First matching live failure, absent if analysis was not the reason for denial or no cause was localized. */
    public final Diagnostic analysisProblem;

    /** Counts by actual outcome, separating files from statements. */
    public static final class OutcomeCounts {
        /** Number of distinct plan file keys by final file disposition. */
        public final Map<String,Integer> files;
        /** Number of statement records by disposition, excluding entries with no SQL identity. */
        public final Map<String,Integer> statements;

        /** Identified SQL units per outcome, including a separately selected key statement. */
        public final Map<String,Long> sqlUnits;
        /** Records whose SQL count is unknown, grouped without guessing a unit count. */
        public final Map<String,Integer> unresolved;

        private OutcomeCounts(Map<String,String> outcomes,List<StatementOutcome> entries) {
            Map<String,Integer> byFile=new TreeMap<>(),byStatement=new TreeMap<>();
            for (String outcome:outcomes.values()) byFile.merge(outcome,1,Integer::sum);
            Map<String,Long> bySql=new TreeMap<>();
            Map<String,Integer> unknown=new TreeMap<>();
            for (StatementOutcome entry:entries) {
                byStatement.merge(entry.status,1,Integer::sum);
                if (entry.sqlUnits<0) unknown.merge(entry.status,1,Integer::sum);
                else if (entry.sqlUnits>0) bySql.merge(entry.status,(long)entry.sqlUnits,Long::sum);
            }
            sqlUnits=Collections.unmodifiableMap(bySql);
            unresolved=Collections.unmodifiableMap(unknown);
            files=Collections.unmodifiableMap(byFile);
            statements=Collections.unmodifiableMap(byStatement);
        }
    }

    /** One statement's plan status and subsequent write decision. */
    public static final class StatementOutcome {
        /** Location, query identity, planned result and actual outcome. */
        public final String path,queryId,planStatus,status;
        /** Original editor position and number of SQL units represented. */
        public final int line,column,sqlUnits;
        private StatementOutcome(MigrationResult.Entry entry,String outcome) {
            path=entry.path; queryId=entry.queryId; planStatus=entry.status; status=outcome;
            line=entry.sourceLine; column=entry.sourceColumn; sqlUnits=entry.sqlUnits;
        }
    }
    /** Problems delivering progress, independent of committed file changes. */
    public final List<String> progressDiagnostics;
    /** Recommended next steps and arguments for an explicit recovery operation. */
    public final List<String> guidance,recoveryArguments;

    ApplyResult(String status,String code,Path journal,int affectedFiles) {
        this(status,code,journal==null?"":journal.toString(),"",affectedFiles,Collections.emptyList(),PlanVerifier.Difference.NONE.name());
    }
    ApplyResult(PlanVerifier.ReplayMismatch mismatch) {
        this("MISMATCH",mismatch.getMessage(),"","",0,Collections.emptyList(),mismatch.difference.name(),
                "","",Collections.emptyMap(),mismatch.location,Collections.emptyList());
    }
    private ApplyResult(String status,String code,String journal,String output,int affectedFiles,List<String> diagnostics,
                        String replayDifference) {
        this(status,code,journal,output,affectedFiles,diagnostics,replayDifference,"","",Collections.emptyMap(),null,Collections.emptyList());
    }
    private ApplyResult(String status,String code,String journal,String output,int affectedFiles,List<String> diagnostics,
                        String replayDifference,String cleanupCode,String defectSignature,Map<String,String> outcomes,
                        VerificationResult.Location replayLocation,List<StatementOutcome> statements) {
        this(status,code,journal,output,affectedFiles,diagnostics,replayDifference,cleanupCode,defectSignature,
                outcomes,replayLocation,statements,new OutcomeCounts(outcomes,statements),null);
    }
    private ApplyResult(String status,String code,String journal,String output,int affectedFiles,List<String> diagnostics,
                        String replayDifference,String cleanupCode,String defectSignature,Map<String,String> outcomes,
                        VerificationResult.Location replayLocation,List<StatementOutcome> statements,OutcomeCounts counts,
                        Diagnostic analysisProblem) {
        this.analysisProblem=analysisProblem;
        this.outcomeCounts=counts;
        this.statementOutcomes=statements;
        this.replayLocation=replayLocation;
        this.fileOutcomes=outcomes;
        this.cleanupCode=cleanupCode;
        this.defectSignature=defectSignature;
        this.replayDifference=replayDifference;
        this.status=status; this.code=code; this.journal=journal; this.affectedFiles=affectedFiles;
        this.output=output;
        List<String> steps=new ArrayList<>();
        if (!output.isEmpty()) steps.add("내보낸 파일을 원본과 비교하세요. 작업 경로는 그대로 유지됩니다.");
        if (affectedFiles>0 && output.isEmpty())
            steps.add("각 작업 저장소에서 git status --short 및 git diff -- 로 기존 변경과 적용 범위를 확인하세요.");
        if (status.equals("RECOVERY_REQUIRED"))
            steps.add("추가 적용을 중단하고 저널과 현재 파일의 충돌을 먼저 확인하세요.");
        if (!journal.isEmpty() && (status.equals("APPLIED") || status.equals("PARTIAL") || status.equals("RECOVERY_REQUIRED"))) {
            recoveryArguments=Collections.unmodifiableList(Arrays.asList("java","-jar","jsm.jar","recover","--journal",journal));
            steps.add("복구 시 java -jar jsm.jar rec -j <journal.json> 에 위 저널 경로를 지정하세요. 설정을 사용했다면 동일한 -C 옵션을 추가하세요.");
        } else recoveryArguments=Collections.emptyList();
        if (status.equals("PARTIAL") || status.equals("REVIEW_REQUIRED"))
            steps.add("보고서의 이전 우선순위에서 차단, 정보 필요, 수동 검토 순으로 사유와 의존 그룹을 확인한 후 다시 변환하세요.");
        if (replayDifference.equals("REVERSE_DIRECTION"))
            steps.add("역방향 변환에는 새 계획이 필요합니다. 원본을 복원하려면 적용 당시의 저널과 백업으로 recover를 실행하세요.");
        else if (replayDifference.equals("ENTRIES"))
            steps.add("파일 해시와 쿼리별 변경 범위를 확인하세요. 이전 적용 결과에 같은 계획을 다시 적용하지 마세요.");
        else if (status.equals("MISMATCH"))
            steps.add("계획과 현재 입력·설정의 차이를 확인한 후 convert로 새 계획을 생성하세요.");
        switch (code) {
            case "VERIFICATION_EVIDENCE_INVALID":
                steps.add("검증 보고서의 내용이나 파일 목록을 확인하세요. 동시 실행을 마친 뒤 동일한 계획으로 다시 검증하세요.");
                break;
            case "INPUT_MEMORY_LIMIT": case "PATCH_MEMORY_LIMIT":
                steps.add("단일 버퍼가 JVM 최대 힙의 1/8을 넘습니다. 입력을 분리하거나 -Xmx를 늘려 재분석하세요.");
                break;
            case "SOURCE_SYNC_UNAVAILABLE":
            case "JOURNAL_SYNC_UNAVAILABLE":
                steps.add("원본과 저널을 보존하고 저장 장치의 동기화 지원 및 쓰기 권한을 확인하세요. 미완료 저널이 있으면 먼저 복구하세요.");
                break;
            case "SOURCE_ANALYSIS_INCOMPLETE":
                if (analysisProblem!=null) steps.add(analysisProblem.code+"  "+analysisProblem.action);
                steps.add("작업·참조 경로와 스키마 입력을 확인한 뒤 같은 설정으로 다시 분석하세요. 분석 실패는 --allow-partial로 건너뛸 수 없습니다.");
                break;
            case "SCHEMA_CHANGED":
            case "SCHEMA_SNAPSHOT_EXPIRED":
                steps.add("스키마 파일 위치와 유효 기간을 확인하고 최신 스냅샷으로 계획을 다시 생성하세요.");
                break;
            case "SOURCE_SCOPE_CHANGED":
            case "SOURCE_LINK":
                steps.add("작업 경로와 참조 경로가 변경되었는지 확인하고 링크가 없는 실제 파일 경로로 다시 분석하세요.");
                break;
            case "SOURCE_IDENTITY_UNAVAILABLE":
            case "ATOMIC_SOURCE_REPLACEMENT_UNAVAILABLE":
            case "SOURCE_ATTRIBUTES_UNCONFIRMED":
            case "SOURCE_LINK_COUNT_CONFLICT":
                steps.add("원자적 교체와 링크·권한 보존 조건을 확인하세요. 복구 중에는 원본과 저널을 보존하세요. 신규 변환 결과만 내보내려면 apply 명령에 -o와 새 결과 폴더 경로를 지정하세요.");
                break;
            case "SOURCE_LOCKED":
                steps.add("같은 파일을 적용·복구 중인 세션과 잠금 파일의 변경 여부를 확인하세요. 잠금 파일을 삭제하지 말고 기존 작업 종료 후 다시 검증하세요.");
                break;
            case "PRIVATE_OUTPUT_PERMISSIONS_UNAVAILABLE":
                steps.add("결과 폴더가 소유자 전용이거나 실행 계정 전용 ACL을 파일과 하위 폴더에 상속할 수 있는 로컬 저장소를 선택하세요.");
                break;
            case "GIT_SOURCE_DIRTY":
            case "GIT_PATCH_OVERLAP":
            case "GIT_DIRTY_COORDINATE_UNAVAILABLE":
                steps.add("git diff와 git diff --cached를 모두 확인하세요. 기존 변경과 겹치거나 인코딩·행 경계를 확인할 수 없으면 원본을 보존하고 새 폴더에 결과를 내보내세요.");
                break;
            case "GIT_STATUS_UNAVAILABLE":
            case "GIT_SOURCE_TRACKING_REQUIRED":
            case "GIT_FILTER_CONTEXT_REQUIRED":
                steps.add("대상 저장소의 git status --short와 파일 추적 상태와 접근 권한을 확인하세요. .gitattributes의 filter와 working-tree-encoding을 파일의 실제 인코딩 및 BOM과 대조하세요.");
                break;
            default: break;
        }
        if (code.equals("STAGED_SOURCE_CHANGED"))
            steps.add("교체용 임시 파일이 변경되었습니다. 원본과 저널을 보존하고 동시 작업 및 쓰기 권한을 확인한 뒤 재검증하세요.");
        if (status.equals("RECOVERY_REQUIRED")) {
            switch (code) {
                case "SOURCE_ATTRIBUTES_CHANGED": case "SOURCE_ATTRIBUTES_UNCONFIRMED":
                    steps.add("저널의 수정 시각·권한과 현재 파일 속성을 확인하세요. 원본과 바이트가 같아도 이후 변경이 있으면 자동 복구하지 않습니다.");
                    break;
                case "RECOVERY_SOURCE_CHANGED": case "SOURCE_CHANGED":
                    steps.add("현재 파일을 별도로 보존하고 백업과 적용 후보 양쪽에 대해 후속 변경을 확인하세요.");
                    break;
                case "JOURNAL_AUTHORITY_MISMATCH": case "JOURNAL_STATE_INVALID":
                    steps.add("저널의 작업 ID와 상태, 작업 경로의 잠금 및 복구 표식을 대조하세요. 표식을 직접 변경하거나 삭제하지 마세요.");
                    break;
                case "RECOVERY_CANCELLED":
                    steps.add("복구가 중단됐습니다. 이미 복구된 파일과 백업을 유지하고 같은 저널로 복구를 재개하세요.");
                    break;
                default: break;
            }
        }
        if (code.equals("WRITE_SPACE_INSUFFICIENT"))
            steps.add("백업·후보 또는 교체 파일을 저장할 공간이 부족합니다. 저널과 백업을 보존하고 각 저장 장치의 여유 공간과 할당량을 확인하세요.");
        if (code.equals("WRITE_ACCESS_DENIED"))
            steps.add("파일 또는 폴더 접근이 거부되었습니다. 실행 계정의 읽기·쓰기 권한과 다른 프로그램의 잠금을 확인하세요.");
        if (code.equals("WRITE_STORE_READ_ONLY"))
            steps.add("저장 장치가 읽기 전용입니다. 적용 상태와 대상 경로의 쓰기 권한을 확인하세요.");
        if (code.equals("BACKUP_SIZE_LIMIT") || code.equals("PATCH_SIZE_LIMIT") || code.equals("PATCH_PAYLOAD_LIMIT") || code.equals("JOURNAL_SIZE_LIMIT"))
            steps.add("원본·후보 파일과 저널은 각각 16 MiB 이내여야 합니다. 의존 관계를 유지할 수 있는 범위로 입력을 나누고 계획을 다시 검증하세요.");
        if (code.equals("SOURCE_OR_BACKUP_HASH_MISMATCH"))
            steps.add("백업과 변경 후보의 해시가 일치하지 않습니다. 기존 자료를 보존하고 저장 장치와 파일 변경 여부를 확인하세요.");
        if (code.equals("TARGET_RESULT_CONFLICT"))
            steps.add("같은 대상 DB로 적용한 파일과 내용이 같습니다. 해당 파일의 원본 방언을 대상 DB로 지정하거나 복구 후 계획을 다시 생성하세요.");
        if (code.equals("NO_CHANGES")) steps.add("적용할 변경이 없습니다. 변환 계획에서 원본 유지 및 검토 사유를 확인하세요.");
        if (!cleanupCode.isEmpty()) steps.add("파일 잠금 해제 중 오류가 발생했습니다. 적용 상태와 저널을 확인하고 잠금이 해제된 후 후속 작업을 실행하세요.");
        if (!defectSignature.isEmpty()) steps.add("내부 오류 식별자와 실행 단계를 기록하고 파일 상태를 확인하세요.");
        guidance=Collections.unmodifiableList(steps);
        this.progressDiagnostics=Collections.unmodifiableList(new ArrayList<>(diagnostics));
    }
    ApplyResult withFiles(Map<String,String> outcomes) {
        return new ApplyResult(status,code,journal,output,affectedFiles,progressDiagnostics,replayDifference,
                cleanupCode,defectSignature,Collections.unmodifiableMap(new TreeMap<>(outcomes)),replayLocation,statementOutcomes);
    }

    private enum Disposition {
        REFERENCE_ONLY, INACTIVE_VENDOR, NO_SQL, EXCLUDED_BINARY, ALREADY_TARGET, UNCHANGED, HELD,
        NOT_APPLIED, NOT_COMMITTED, CHECK_JOURNAL;

        static Disposition strongest(Disposition a,Disposition b) {
            return a.compareTo(b)>=0?a:b;
        }
    }

    private Disposition disposition(MigrationResult.Entry entry) {
        if (entry.changes>0) {
            if ("RECOVERY_REQUIRED".equals(status)) return Disposition.CHECK_JOURNAL;
            if ("ROLLED_BACK".equals(status)) return Disposition.NOT_COMMITTED;
            return Disposition.NOT_APPLIED;
        }
        switch (entry.status) {
            case "FAILED": case "INVALID_INPUT": case "REVIEW_REQUIRED": return Disposition.HELD;
            case "ALREADY_TARGET": return Disposition.ALREADY_TARGET;
            case "INACTIVE_VENDOR": return Disposition.INACTIVE_VENDOR;
            case "NO_SQL": return Disposition.NO_SQL;
            case "EXCLUDED_BINARY": return Disposition.EXCLUDED_BINARY;
            default: return entry.outsideMigration()?Disposition.REFERENCE_ONLY:Disposition.UNCHANGED;
        }
    }

    private static Diagnostic blockingProblem(MigrationResult live) {
        for (Diagnostic d:live.getDiagnostics())
            if ("INTERNAL_DEFECT".equals(d.category) || "PROGRESS_DELIVERY".equals(d.stage)) return d;
        // Do not blame an unrelated review item from another statement in the same file.
        Map<String,Set<String>> failures=new HashMap<>();
        for (MigrationResult.Entry e:live.getPlan()) if ("FAILED".equals(e.status))
            failures.computeIfAbsent(e.path,k->new HashSet<>()).add(e.queryId);
        for (Diagnostic d:live.getDiagnostics())
            if (failures.getOrDefault(d.path,Collections.emptySet()).contains(d.queryId)) return d;
        for (Diagnostic d:live.getDiagnostics()) if (WriteSet.preventsPartial(d)) return d;
        return null;
    }

    ApplyResult withPlan(MigrationResult live,WriteSet set) {
        Map<String,Disposition> other=new HashMap<>();
        List<StatementOutcome> statements=new ArrayList<>();
        for (MigrationResult.Entry entry:live.getPlan()) {
            String key=entry.path;
            if (key.isEmpty() || key.startsWith("<") && !live.getFileTypes().containsKey(key)) continue;
            String published=fileOutcomes.get(key);
            Disposition fallback=set!=null && set.held(entry)?Disposition.HELD:disposition(entry);
            if (published==null) other.merge(key,fallback,Disposition::strongest);
            if (entry.sqlUnits==0 && entry.queryId.isEmpty()) continue;
            String outcome=fallback.name();
            if (entry.status.equals("READY_STATIC") && fallback!=Disposition.HELD) {
                if (entry.changes>0 && published!=null && set!=null) outcome=published;
                else if (entry.changes==0 && !entry.sharedGroup.isEmpty()) outcome="DEPENDENCY_ONLY";
            }
            statements.add(new StatementOutcome(entry,outcome));
        }
        Map<String,String> outcomes=new TreeMap<>(fileOutcomes);
        other.forEach((key,state)->outcomes.put(key,state.name()));
        return new ApplyResult(status,code,journal,output,affectedFiles,progressDiagnostics,replayDifference,
                cleanupCode,defectSignature,Collections.unmodifiableMap(outcomes),replayLocation,
                Collections.unmodifiableList(statements),new OutcomeCounts(outcomes,statements),
                "SOURCE_ANALYSIS_INCOMPLETE".equals(code)?blockingProblem(live):null);
    }

    ApplyResult withDelivery(List<String> diagnostics) {
        return new ApplyResult(status,code,journal,output,affectedFiles,diagnostics,replayDifference,cleanupCode,defectSignature,fileOutcomes,replayLocation,statementOutcomes,outcomeCounts,analysisProblem);
    }
    ApplyResult cleanupFailure() {
        return new ApplyResult(status,code,journal,output,affectedFiles,progressDiagnostics,replayDifference,
                "SOURCE_LOCK_RELEASE_FAILED",defectSignature,fileOutcomes,replayLocation,statementOutcomes,outcomeCounts,analysisProblem);
    }
    ApplyResult defect(RuntimeException failure) {
        return new ApplyResult(status,code,journal,output,affectedFiles,progressDiagnostics,replayDifference,
                cleanupCode,io.utililabs.jsm.sql.SqlPlan.defectSignature(failure),fileOutcomes,replayLocation,statementOutcomes,outcomeCounts,analysisProblem);
    }
    static ApplyResult exported(Path directory,int files,boolean partial) {
        return new ApplyResult(partial?"PARTIAL":"SKIPPED","PATCHES_EXPORTED","",directory.toString(),files,Collections.emptyList(),PlanVerifier.Difference.NONE.name());
    }
    /**
     * Persist this apply, export or recovery outcome as UTF-8 JSON.
     * @param output caller-owned stream, flushed but never closed
     * @throws java.io.IOException if status delivery fails
     * @throws IllegalArgumentException if the stream is missing
     */
    public void writeStatus(java.io.OutputStream output) throws java.io.IOException {
        PlanVerifier.writeDocument(this,MigrationRequest.required(output,"STATUS_OUTPUT_REQUIRED"));
    }

    /**
     * Distinguish a committed operation, refusal, rollback and recovery failure.
     * @return CLI exit code, including 6 when recovery is required
     */
    public int exitCode() {
        if (status.equals("RECOVERY_REQUIRED")) return 6;
        if (status.equals("ROLLED_BACK") || status.equals("ERROR") || !cleanupCode.isEmpty() || !defectSignature.isEmpty() || !progressDiagnostics.isEmpty()) return 5;
        if (status.equals("MISMATCH")) return 4;
        if (status.equals("PARTIAL") || status.equals("REVIEW_REQUIRED")) return 3;
        return 0;
    }
}
