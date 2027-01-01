package io.utililabs.jsm.cli;

import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import io.utililabs.jsm.api.*;
import io.utililabs.jsm.report.*;
import io.utililabs.jsm.sql.Dialect;
import io.utililabs.jsm.sql.DialectProfile;
import io.utililabs.jsm.sql.Rule;
import io.utililabs.jsm.sql.StrictJson;
import io.utililabs.jsm.source.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.Callable;
import picocli.CommandLine;
import picocli.CommandLine.*;

@Command(name="java -jar jsm.jar", description="Java SQL Migration Kit · SQL 변환 계획 및 검토",
        synopsisHeading="%n사용법%n  ", optionListHeading="%n기본 옵션%n", commandListHeading="%n자주 쓰는 명령%n",
        footer="%n예시%n  java -jar jsm.jar c -h%n  java -jar jsm.jar d%n",
        subcommands={Main.Convert.class,Main.Analyze.class,Main.Verify.class,Main.Apply.class,Main.Recover.class,
                Main.Dialects.class,Main.Doctor.class,Main.Init.class,Main.Explain.class,Main.Compare.class})
public final class Main implements Runnable {
    @Spec Model.CommandSpec spec;
    @Option(names={"-h","--help"},usageHelp=true,description="명령 목록과 예제를 표시합니다.") boolean help;
    @Option(names={"-V","--version"},description="실행 중인 JAR 버전을 표시합니다.") boolean version;
    @Option(names="--no-color",scope=ScopeType.INHERIT,description="도움말을 포함해 ANSI 색상 없이 표시합니다.") boolean noColor;
    static final Gson JSON=new GsonBuilder().disableHtmlEscaping().create();

    static String version() {
        String value=Main.class.getPackage().getImplementationVersion();
        return value==null ? "development" : value;
    }
    public void run() {
        if (version) spec.commandLine().getOut().println(version());
        else spec.commandLine().usage(spec.commandLine().getOut());
    }

    public static void main(String[] args) {
        System.exit(commandLine().execute(args));
    }

    static CommandLine commandLine() {
        Main root=new Main();
        CommandLine cli=new CommandLine(root);
        for (CommandLine sub : new LinkedHashSet<>(cli.getSubcommands().values())) {
            Model.CommandSpec model=sub.getCommandSpec();
            String names=String.join(", ",model.aliases());
            model.usageMessage().synopsisHeading("%n사용법 · "+model.name()+
                    (names.isEmpty()?"":" ("+names+")")+"%n  ").optionListHeading("%n옵션 (필수 표시 외 선택)%n")
                    .sortOptions(false).width(104);
        }
        // Keep the typed failure rather than relying on the message of
        // picocli's reflective converter, which can contain the path.
        cli.registerConverter(Path.class,java.nio.file.Paths::get);
        cli.setExpandAtFiles(false);
        cli.setPosixClusteredShortOptionsAllowed(false);
        PrintStream stdout=System.out;
        cli.setOut(new PrintWriter(new BufferedWriter(new OutputStreamWriter(stdout,StandardCharsets.UTF_8)),true) {
            @Override public boolean checkError() { return super.checkError() || stdout.checkError(); }
        });
        CommandLine.IExecutionStrategy run=cli.getExecutionStrategy();
        cli.setExecutionStrategy(parse->{
            if (!root.noColor) return delivery(cli,run.execute(parse));
            Help.ColorScheme original=cli.getColorScheme();
            try {
                cli.setColorScheme(Help.defaultColorScheme(Help.Ansi.OFF));
                return delivery(cli,run.execute(parse));
            } finally {
                cli.setColorScheme(original);
            }
        });
        cli.setErr(new PrintWriter(new OutputStreamWriter(System.err,StandardCharsets.UTF_8),true));
        cli.setParameterExceptionHandler((ex,argv)->{
            CommandLine command=ex.getCommandLine();
            PrintWriter error=command.getErr();
            if (removedJdbcInput(argv)) {
                if ("metadata".equals(argv[0]) || "m".equals(argv[0]))
                    error.println("metadata --side … --config … --output … 형식의 DB 수집 명령은 제공하지 않습니다.");
                error.println(Configuration.OFFLINE_ONLY);
                error.println("도움말  java -jar jsm.jar convert -h");
                return failure(command,Arrays.asList(argv),2,"ARGUMENTS","OFFLINE_ONLY");
            }
            String code="INVALID_ARGUMENTS";
            Throwable detail=ex;
            for (int depth=0;detail!=null && depth<5;depth++,detail=detail.getCause())
                if (detail instanceof java.nio.file.InvalidPathException) { code="INPUT_PATH_INVALID"; break; }
            error.println("INVALID_ARGUMENTS".equals(code)?"명령 또는 옵션을 확인하세요.":failureAction(code));
            if (ex instanceof UnmatchedArgumentException) {
                List<String> hints=((UnmatchedArgumentException)ex).getSuggestions();
                if (!hints.isEmpty()) error.println("사용 가능한 입력  "+String.join(", ",hints));
            }
            if (ex instanceof MissingParameterException) {
                for (Model.ArgSpec arg:((MissingParameterException)ex).getMissing()) optionHint(error,arg);
            } else if (ex.getArgSpec()!=null) optionHint(error,ex.getArgSpec());
            error.println("도움말  "+command.getCommandSpec().qualifiedName()+" -h");
            return failure(command,Arrays.asList(argv),2,"ARGUMENTS",code);
        });
        cli.setExecutionExceptionHandler((ex,command,parse)->{
            if (ex instanceof InterruptedIOException && "CANCELLED".equals(ex.getMessage())) {
                command.getErr().println("CANCELLED  작업이 취소되었습니다. 다시 실행하려면 동일한 명령을 사용하세요.");
                return failure(command,parse.originalArgs(),5,"EXECUTION","CANCELLED");
            }
            // A library failure may contain raw SQL or credentials.
            boolean input=ex instanceof InvalidInput || ex instanceof java.nio.file.InvalidPathException ||
                    ex instanceof java.nio.charset.IllegalCharsetNameException ||
                    ex instanceof java.nio.charset.UnsupportedCharsetException;
            if (FileInput.hasCode(ex,"PLAN_FORMAT_INVALID") || ex instanceof InvalidInput && "PLAN_FORMAT_INVALID".equals(ex.getMessage())) {
                command.getErr().println("PLAN_FORMAT_INVALID  "+failureAction("PLAN_FORMAT_INVALID"));
                return failure(command,parse.originalArgs(),2,"INPUT","PLAN_FORMAT_INVALID");
            }
            String reason=ex instanceof InvalidInput?ex.getMessage():"";
            if (Configuration.OFFLINE_ONLY.equals(reason)) {
                command.getErr().println(reason);
                return failure(command,parse.originalArgs(),2,"INPUT","OFFLINE_ONLY");
            }
            String inputCode=input?inputCode(ex,reason):"";
            if (input && !"INVALID_CONFIGURATION".equals(inputCode))
                reason=inputCode+"  "+failureAction(inputCode);
            if ("LOWER_CASE_TABLE_NAMES_PROFILE_INVALID".equals(reason))
                reason+="  MySQL·MariaDB의 실제 서버 설정을 확인하고 lower-case-table-names에 문자열 0, 1, 2 중 하나를 지정하세요.";
            if ("QUOTED_IDENTIFIER_PROFILE_INVALID".equals(reason))
                reason+="  SQL Server 방향의 세션에만 quoted-identifier 값을 문자열 \"ON\" 또는 \"OFF\"로 지정하세요.";
            if ("STRING_ESCAPE_PROFILE_CONFLICT".equals(reason))
                reason+="  DB 종류와 같은 방향의 string-backslash, escape-mode, compatibility-mode 설정을 대조하세요.";
            command.getErr().println(input ? "입력 또는 설정을 확인하세요. "+ConsoleProgress.display(reason) :
                    ex instanceof IOException?"파일 접근 또는 작업 실행에 실패했습니다.":
                            "INTERNAL_FAILURE  "+failureAction("INTERNAL_FAILURE"));
            command.getErr().println("도움말  "+command.getCommandSpec().qualifiedName()+" -h");
            boolean encoding=ex instanceof java.nio.charset.CharacterCodingException;
            boolean jsonLimit=FileInput.hasCode(ex,"JSON_DOCUMENT_VALUE_LIMIT") || ex instanceof InvalidInput && "JSON_DOCUMENT_VALUE_LIMIT".equals(ex.getMessage());
            boolean memoryLimit=FileInput.hasCode(ex,"INPUT_MEMORY_LIMIT");
            boolean limited=jsonLimit || memoryLimit || FileInput.hasCode(ex,"FILE_SIZE_LIMIT");
            if (encoding) command.getErr().println("표준입력과 설정 파일은 UTF-8로 제공하세요.");
            if (jsonLimit) command.getErr().println(failureAction("JSON_DOCUMENT_VALUE_LIMIT"));
            else if (memoryLimit) command.getErr().println(failureAction("INPUT_MEMORY_LIMIT"));
            else if (limited) command.getErr().println("입력 크기와 max-file-bytes 한도를 확인하세요.");
            String code=encoding?"ENCODING_INVALID":jsonLimit?"JSON_DOCUMENT_VALUE_LIMIT":memoryLimit?"INPUT_MEMORY_LIMIT":limited?"FILE_SIZE_LIMIT":
                    input?inputCode:ex instanceof IOException?"IO_FAILURE":"INTERNAL_FAILURE";
            return failure(command,parse.originalArgs(),limited?3:input || encoding?2:5,
                    input || encoding || limited?"INPUT":"EXECUTION",code);
        });
        return cli;
    }

    private static boolean removedJdbcInput(String[] args) {
        if (args.length==0) return false;
        if (args[0].equals("metadata") || args[0].equals("m")) return true;
        boolean verify=args[0].equals("verify") || args[0].equals("v");
        for (String arg:args) {
            if ("--".equals(arg)) break;
            int end=arg.indexOf('=');
            String option=end<0?arg:arg.substring(0,end);
            if (verify && ("-i".equals(option) || "-w".equals(option))) return true;
            if (option.startsWith("--") && Configuration.removedDatabaseKey(option.substring(2))) return true;
        }
        return false;
    }

    private static void optionHint(PrintWriter error,Model.ArgSpec arg) {
        if (arg instanceof Model.OptionSpec)
            error.println("입력 형식  "+String.join(", ",((Model.OptionSpec)arg).names())+" "+arg.paramLabel()+
                    "  "+String.join(" ",arg.description()));
    }

    static final class DbIds implements Iterable<String> {
        public Iterator<String> iterator() { return Arrays.stream(Dialect.values()).map(Dialect::id).iterator(); }
    }

    // Parsing may stop before picocli binds the format option. Only inspect
    // its explicit values, and never echo raw arguments or exception messages.
    private static int delivery(CommandLine cli,int exit) {
        if (!cli.getOut().checkError()) return exit;
        cli.getErr().println("RESULT_OUTPUT_FAILED  결과 출력 경로와 저장 공간을 확인하세요.");
        return Math.max(exit,5);
    }

    // Only stable, explicitly recognized codes cross the structured output
    // boundary. Provider exception messages may contain the entire input.
    private static String inputCode(Exception ex,String reason) {
        if (ex instanceof java.nio.file.InvalidPathException) return "INPUT_PATH_INVALID";
        if (ex instanceof java.nio.charset.IllegalCharsetNameException ||
                ex instanceof java.nio.charset.UnsupportedCharsetException) return "INPUT_CHARSET_INVALID";
        if (reason==null) return "INVALID_CONFIGURATION";
        if (reason.startsWith("UNKNOWN_DIALECT ·")) return "UNKNOWN_DIALECT";
        switch (reason) {
            case "LOCAL_PATH_REQUIRED": case "FILE_EXTENSION_REQUIRED": case "APPLY_MODE_CONFLICT":
            case "YAML_SIZE_LIMIT": case "YAML_MAPPING_REQUIRED": case "YAML_NULL_NOT_ALLOWED": case "YAML_ALIAS_NOT_ALLOWED":
            case "YAML_DUPLICATE_KEY": case "YAML_STRING_KEY_REQUIRED": case "YAML_VALUE_TYPE_INVALID":
            case "YAML_INTEGER_OUT_OF_RANGE":
            case "INPUT_CHARSET_INVALID": case "DB_VERSION_INVALID": return reason;
            default: return "INVALID_CONFIGURATION";
        }
    }

    private static String failureAction(String code) {
        switch (code) {
            case "OFFLINE_ONLY": return Configuration.OFFLINE_ONLY;
            case "INVALID_ARGUMENTS": return "명령별 도움말에서 옵션 이름과 필수 인자를 확인한 뒤 다시 실행하세요.";
            case "INVALID_CONFIGURATION": return "입력 방식, DB와 버전, YAML 키 및 옵션 조합을 확인하세요.";
            case "YAML_SIZE_LIMIT": return "주석과 공백을 포함한 YAML 문서를 1,048,576 코드 포인트 이내로 줄이세요.";
            case "YAML_NULL_NOT_ALLOWED": return "미지정 설정은 키를 생략하세요. null은 migration의 schema-source와 schema-target에서만 허용합니다.";
            case "YAML_MAPPING_REQUIRED": return "YAML 최상위에는 source, migration 등 설정 이름과 값을 지정하세요.";
            case "YAML_ALIAS_NOT_ALLOWED": return "YAML 별칭을 제거하고 설정값을 직접 지정하세요.";
            case "YAML_DUPLICATE_KEY": return "같은 단계에서 중복된 YAML 키를 하나로 합치세요.";
            case "YAML_STRING_KEY_REQUIRED": return "YAML 키를 문자열로 지정하고 숫자나 예약어는 따옴표로 감싸세요.";
            case "YAML_VALUE_TYPE_INVALID": return "YAML 값의 자료형을 확인하고 버전과 경로는 문자열로 지정하세요.";
            case "YAML_INTEGER_OUT_OF_RANGE": return "YAML 정수 설정의 허용 범위와 자릿수를 확인하세요.";
            case "LOCAL_PATH_REQUIRED": return "공유 경로 대신 로컬 파일이나 폴더를 지정하세요.";
            case "INPUT_PATH_INVALID": return "경로의 예약 문자와 파일 이름을 확인하고 공백이 있는 경로는 따옴표로 감싸세요.";
            case "INPUT_CHARSET_INVALID": return "문자셋 이름을 확인하세요. 예: UTF-8, MS949, ISO-8859-1, auto";
            case "UNKNOWN_DIALECT": return "java -jar jsm.jar ls에서 원본·대상 DB의 허용값을 확인하세요.";
            case "DB_VERSION_INVALID": return "--from-version과 --to-version에 DB별 버전을 지정하세요. 예: --from-version 19c --to-version 16";
            case "APPLY_MODE_CONFLICT": return "--apply와 --dry-run 중 하나만 지정하세요. 기본 동작은 원본 보존입니다.";
            case "FILE_EXTENSION_REQUIRED": return "점 없이 영문·숫자·밑줄·하이픈으로 확장자를 지정하세요. 예: --extensions sql,xml --add-extensions qry";
            case "ENCODING_INVALID": return "표준입력과 설정 파일의 UTF-8 인코딩을 확인하세요.";
            case "PLAN_FORMAT_INVALID": return "저장 계획의 UTF-8 인코딩과 JSON 구조를 확인하고 convert로 다시 생성하세요.";
            case "JSON_DOCUMENT_VALUE_LIMIT": return "JSON 값과 컨테이너 합계가 한도를 초과했습니다. 독립 경로 단위로 계획과 보고서를 다시 생성하세요.";
            case "INPUT_MEMORY_LIMIT": return "입력 파일을 나누거나 JVM 최대 힙(-Xmx)을 늘리세요. 단일 입력 버퍼는 최대 힙의 1/8까지입니다.";
            case "FILE_SIZE_LIMIT": return "입력 크기와 max-file-bytes 제한을 확인하세요.";
            case "CANCELLED": return "적용 중 취소했다면 저널 상태를 먼저 확인하세요.";
            case "IO_FAILURE": return "파일 경로, 접근 권한과 남은 저장 공간을 확인하세요.";
            default: return "원본과 저널을 보존하고 버전, 단계와 오류 코드를 기록하세요.";
        }
    }

    private static int failure(CommandLine command,List<String> arguments,int exit,String stage,String code) {
        boolean fixed=command.getCommand() instanceof JsonAction;
        boolean json=fixed;
        for (int i=0;!fixed && i<arguments.size();i++) {
            String option=arguments.get(i);
            if ("--".equals(option)) break;
            if ("--format".equals(option) || "-F".equals(option)) {
                if (i+1<arguments.size()) json="json".equals(arguments.get(++i));
            } else if (option.startsWith("--format=") || option.startsWith("-F="))
                json="json".equals(option.substring(option.indexOf('=')+1));
        }
        if (json) {
            Map<String,Object> result=new LinkedHashMap<>();
            result.put("version",version());
            result.put("status","ERROR");
            result.put("exitCode",exit);
            result.put("failureStage",stage);
            result.put("code",code);
            result.put("action",failureAction(code));
            result.put("help","OFFLINE_ONLY".equals(code)?"java -jar jsm.jar convert --help":
                    command.getCommandSpec().qualifiedName()+" --help");
            command.getOut().println(JSON.toJson(result));
            return delivery(command,exit);
        }
        return exit;
    }

    @FunctionalInterface
    private interface StatusWriter { void write(OutputStream output) throws IOException; }

    // The operation has its own outcome. A failed delivery must not erase a
    // journal path or turn an already committed write into a failed write.
    private static Path saveStatus(Path folder,Collection<Path> references,String prefix,StatusWriter writer) throws IOException {
        if (folder==null || !FileInput.local(folder) || !folder.equals(folder.toRealPath()) ||
                SourceScope.inReferenceScope(folder,references)) throw new IOException("STATUS_SCOPE_INVALID");
        Path file=folder.resolve(prefix+"-"+UUID.randomUUID()+".json");
        try (OutputStream output=java.nio.channels.Channels.newOutputStream(LocalOutput.createFile(file))) {
            writer.write(output);
        }
        return file;
    }

    static abstract class Action implements Callable<Integer> {
        @Spec Model.CommandSpec spec;
        @Option(names={"-h","--help"},usageHelp=true,description="이 명령의 옵션과 예제를 표시합니다.") boolean help;
        PrintWriter out() { return spec.commandLine().getOut(); }
        void json(Object result) {
            PrintWriter destination=out();
            JSON.toJson(result,destination);
            destination.println();
        }
        static String writeSummary(ApplyResult result,String action) {
            Diagnostic problem=result.analysisProblem;
            String cause=problem==null?"":"  "+problem.code+"  "+problem.editorLocation()+
                    (problem.queryId.isEmpty()?"":"  "+problem.queryId);
            return action+" "+result.status+(result.code.isEmpty()?"":"  "+result.code)+cause+"  변경 파일 "+result.affectedFiles+
                    (result.outcomeCounts.files.isEmpty()?"":"  파일 "+result.outcomeCounts.files)+
                    statementTotals(result.outcomeCounts);
        }

        private static String statementTotals(ApplyResult.OutcomeCounts counts) {
            if (counts.statements.isEmpty()) return "";
            String summary="  구문 "+counts.statements;
            if (!counts.unresolved.isEmpty() || counts.statements.entrySet().stream().anyMatch(entry->
                    counts.sqlUnits.getOrDefault(entry.getKey(),0L).longValue()!=entry.getValue().longValue()))
                summary+="  확인 SQL "+counts.sqlUnits;
            if (!counts.unresolved.isEmpty()) summary+="  SQL 수 미확정 기록 "+counts.unresolved;
            return summary;
        }

        int deliver(Path folder,Configuration values,String prefix,Object result,int exit,StatusWriter writer,boolean quiet,long started) {
            PrintWriter errors=spec.commandLine().getErr();
            try {
                Path evidence=saveStatus(folder,values.referenceRoots,prefix,writer);
                if (!quiet) errors.println(ConsoleProgress.display("상태 파일  "+evidence));
            } catch (IOException | SecurityException failure) {
                if (FileInput.hasCode(failure,"REPLAY_DOCUMENT_LIMIT"))
                    errors.println("REPLAY_DOCUMENT_LIMIT  검증 문서 한도를 초과했습니다. 참조 관계를 유지한 독립 범위로 나누어 다시 실행하세요.");
                else errors.println("STATUS_OUTPUT_FAILED  상태 파일을 기록하지 못했습니다. 출력 결과를 보관하고 작업 폴더 권한과 공간을 확인하세요.");
                exit=Math.max(exit,5);
            }
            if (!quiet) {
                String summary;
                if (result instanceof ApplyResult) summary=writeSummary((ApplyResult)result,
                        "recovery".equals(prefix)?"복구":this instanceof Apply && ((Apply)this).output!=null?"내보내기":"적용");
                else {
                    VerificationResult verified=(VerificationResult)result;
                    summary="정적 검증 "+verified.verification+"  대조 "+verified.compared;
                }
                errors.println(ConsoleProgress.display(summary)+"  소요 "+ConsoleProgress.time((System.nanoTime()-started)/1000000L)+
                        "  종료 코드 "+exit);
                errors.flush();
            }
            json(result);
            return exit;
        }

    }
    /** Commands with a fixed JSON response, including option and execution failures. */
    static abstract class JsonAction extends Action {}

    static final class ProgressOptions {
        @Option(names={"-q","--quiet"},description="일반 진행 상태와 텍스트 요약을 숨깁니다.") boolean quiet;
        @Option(names={"-v","--verbose"},description="상세 작업과 진행 상태를 stderr에 표시합니다. 기본은 간결한 진행 표시입니다.") boolean verbose;
        ConsoleProgress display(Model.CommandSpec spec) {
            return new ConsoleProgress(spec.commandLine().getErr(),System.console()!=null,verbose,quiet);
        }
    }
    static final class WriteOptions {
        @Option(names="--allow-partial",description="검토 항목과 독립적인 변경만 적용합니다. 기본 false") boolean partial;
        @Option(names="--allow-dirty",description="추적 파일의 스테이징·미스테이징 수정과 적용 행이 겹치지 않을 때만 허용합니다. 기본 false") boolean dirty;
    }

    static abstract class Migration extends Action {
        // Borrowed for this invocation. Neither close nor replace the process stream.
        InputStream input=System.in;
        @Option(names={"-s","--source"},paramLabel="PATH",description="작업 파일 또는 폴더. 여러 경로는 옵션을 반복합니다. --stdin과 상호 배타적입니다.") List<Path> sources;
        @Option(names={"-r","--reference-root"},paramLabel="PATH",description="읽기 전용 참조 파일 또는 폴더. 반복 가능, 기본 없음") List<Path> references;
        @Option(names={"-i","--stdin"},description="표준입력의 UTF-8 SQL을 읽습니다. 기본은 파일 입력입니다.") boolean stdin;
        @Option(names={"-f","--from"},paramLabel="DB",completionCandidates=DbIds.class,description="기본 원본 DB (필수, YAML에서 지정 가능). 허용값 ${COMPLETION-CANDIDATES}") String from;
        @Option(names={"-t","--to"},paramLabel="DB",completionCandidates=DbIds.class,description="필수 대상 DB (또는 YAML). 허용값 ${COMPLETION-CANDIDATES}") String to;
        @Option(names={"-C","--config"},paramLabel="FILE",description="선택 YAML 파일. 명시 옵션이 우선합니다.") Path config;
        @Option(names="--from-version",paramLabel="VERSION",description="원본 DB 버전. 기본 unspecified") String fromVersion;
        @Option(names="--to-version",paramLabel="VERSION",description="대상 DB 버전. 기본 unspecified") String toVersion;
        @Option(names="--from-recursion-limit",paramLabel="N",description="확인된 원본 MySQL·MariaDB 재귀 세션 한도. 양의 정수, 기본 미확정") Integer fromRecursionLimit;
        @Option(names="--to-recursion-limit",paramLabel="N",description="확인된 대상 MySQL·MariaDB 재귀 세션 한도. 양의 정수, 기본 미확정") Integer toRecursionLimit;
        @Option(names="--schema-source",paramLabel="FILE",description="원본 스키마를 제공하는 로컬 DDL 또는 metadata.json") Path sourceSchema;
        @Option(names="--schema-target",paramLabel="FILE",description="대상 스키마를 제공하는 로컬 DDL 또는 metadata.json") Path targetSchema;
        @Option(names={"-o","--output"},paramLabel="DIR",description="파일 분석 결과를 저장할 새 폴더. 기본 .jsm/runs/<run-id>") Path output;
        @Option(names={"-F","--format"},paramLabel="text|json",description="콘솔 출력 형식. 기본 text") String format="text";
        @Option(names={"-e","--encoding"},paramLabel="CHARSET",description="전역 입력 인코딩. 기본 auto (BOM·XML 선언 후 UTF-8). 파일별 설정은 YAML source.encodings") String encoding;
        @Option(names="--extensions",split=",",paramLabel="EXT",description="YAML에서 추가한 항목까지 교체해 확장자를 제한합니다. 기본은 내용으로 자동 탐색합니다. 예: --extensions sql,xml") List<String> extensions;
        @Option(names="--add-extensions",split=",",paramLabel="EXT",description="기존 목록에 추가합니다. --extensions와 함께 쓰면 교체 후 추가합니다. 예: --add-extensions qry,custom") List<String> additional;
        @Option(names="--include",paramLabel="GLOB",description="루트 기준 포함 패턴. 반복 가능, 기본 전체") List<String> include;
        @Option(names="--exclude",paramLabel="GLOB",description="루트 기준 제외 패턴. 포함보다 우선합니다.") List<String> exclude;
        @Option(names="--threads",paramLabel="N",description="병렬 파일 작업 수. 기본 4, 허용 1~256") Integer threads;
        @Option(names="--include-sql-text",description="직접 SQL 입력 결과에 변환문 또는 보존된 원문을 포함합니다.") boolean showSql;
        @Option(names={"-G","--show-config"},description="SQL을 읽거나 파일을 쓰지 않고 민감정보를 제외한 적용 설정을 표시합니다. 예: java -jar jsm.jar analyze -G") boolean showConfig;
        @Mixin ProgressOptions progress;

        public Integer call() throws Exception {
            Convert convert=this instanceof Convert?(Convert)this:null;
            boolean apply=convert!=null && convert.apply;
            if (showConfig && (apply || showSql || convert!=null && convert.preview))
                throw new InvalidInput("--show-config cannot apply or display SQL");
            Configuration values=Configuration.load(config,apply);
            if (sources==null && !stdin) sources=values.sources;
            if (references==null && !stdin) references=values.referenceRoots;
            if (stdin ? sources!=null || references!=null : !showConfig && sources==null) throw new InvalidInput("파일은 -s PATH, 표준입력은 -i 중 하나를 지정하세요.");
            if (!format.equals("text") && !format.equals("json")) throw new InvalidInput("--format text|json");
            if (stdin && output!=null) throw new InvalidInput("--stdin outputs to stdout");
            if (!stdin && showSql) throw new InvalidInput("--include-sql-text requires --stdin");
            boolean preview=convert!=null && convert.preview;
            if (preview && stdin) throw new InvalidInput("--preview-diff에는 -s로 파일이나 폴더를 지정하세요.");
            if (preview) spec.commandLine().getErr().println("주의  preview.patch에 변경 줄의 원문과 민감한 값이 포함될 수 있습니다. 로컬에서만 보관하세요.");
            if (apply && stdin) throw new InvalidInput("표준입력은 미리보기 전용입니다. 적용할 파일은 -s로 지정하세요.");
            if (apply && convert.dryRun) throw new InvalidInput("APPLY_MODE_CONFLICT");
            if (convert!=null && !apply && (convert.write.partial || convert.write.dirty))
                throw new InvalidInput("부분 적용과 Git 변경 허용 옵션에는 --apply를 지정하세요.");
            String sourceDb=from!=null ? from : values.from;
            String targetDb=to!=null ? to : values.to;
            if (!showConfig && (sourceDb==null || targetDb==null)) throw new InvalidInput("-f 원본DB와 -t 대상DB를 지정하거나 -C로 YAML을 선택하세요.");
            if (sourceDb!=null) Dialect.parse(sourceDb);
            if (targetDb!=null) Dialect.parse(targetDb);
            if (threads!=null) values.limits.threads(threads);
            MigrationRequest.Builder builder=values.defaults().from(sourceDb).to(targetDb);
            if (fromVersion!=null) builder.fromVersion(fromVersion);
            if (toVersion!=null) builder.toVersion(toVersion);
            Integer sourceRecursion=fromRecursionLimit!=null?fromRecursionLimit:values.fromRecursionLimit;
            Integer targetRecursion=toRecursionLimit!=null?toRecursionLimit:values.toRecursionLimit;
            builder.recursionLimits(sourceRecursion,targetRecursion);
            if (sourceSchema!=null) builder.sourceSchema(sourceSchema);
            if (targetSchema!=null) builder.targetSchema(targetSchema);
            if (stdin && !showConfig) builder.sql(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(FileInput.read(input,values.limits.build().maxFileBytes))).toString());
            else if (sources!=null) builder.sources(sources);
            if (references!=null) builder.referenceRoots(references);
            values.configure(builder,encoding,extensions,additional,include,exclude);
            if (showConfig) {
                Map<String,Object> settings=new LinkedHashMap<>(builder.redactedSettings());
                settings.put("input",stdin?"stdin":sources==null?"unset":"files");
                settings.put("reportFormats",stdin?Collections.emptyList():values.formats);
                settings.put("customOutput",!stdin && (output!=null || values.directory!=null));
                settings.put("apply",false);
                if ("json".equals(format)) json(settings);
                else settings.forEach((key,value)->out().printf("%-25s %s%n",key,value));
                return 0;
            }
            Path destination=stdin?null:output!=null?output:values.directory!=null?values.directory:
                    Paths.get(".jsm","runs",UUID.randomUUID().toString());
            // Only a fresh, disjoint destination can own an exclusion. A rejected
            // destination must not suppress an explicitly selected input or become
            // writable if another process removes it during analysis.
            String destinationFailure=destinationProblem(destination,values);
            if (destination!=null && destinationFailure.isEmpty()) builder.outputDirectory(destination);
            long started=System.nanoTime();
            try (ConsoleProgress display=progress.display(spec)) {
            MigrationResult result;
            MigrationRequest request=builder.progressListener(display).build();
            try (JsmSession session=Jsm.open()) {
                result=convert==null?session.analyze(request):(apply || preview)?session.prepareApply(request):session.convert(request);
            }
            boolean filePlan=!stdin && this instanceof Convert;
            Map<String,Object> fields=result.reportFields(filePlan);
            Map<String,Object> report=new LinkedHashMap<>(fields);
            if (filePlan) {
                report.remove("kind");
                report.remove("source");
            }
            if (showSql) report.put("sql",result.getSql());
            List<String> outputFailures=new ArrayList<>();
            Path reportDirectory=null;
            // Revalidate both physical prefixes immediately before publication.
            if (destinationFailure.isEmpty()) destinationFailure=destinationProblem(destination,values);
            if (!destinationFailure.isEmpty()) outputFailures.add(destinationFailure);
            else if (!stdin) {
                try {
                    Path absolute=LocalOutput.createDirectory(destination);
                    report.put("output",absolute.toString());
                    display.reporting(absolute.toString(),values.formats.size()+(this instanceof Convert?1:0)+(preview?1:0));
                    if (values.formats.contains("html")) publish(absolute,"report.html",outputFailures,display,p->ReportFiles.writeHtml(p,result));
                    if (values.formats.contains("csv")) publish(absolute,"report.csv",outputFailures,display,p->ReportFiles.writeCsv(p,result));
                    if (values.formats.contains("xlsx")) publish(absolute,"report.xlsx",outputFailures,display,p->ReportFiles.writeSpreadsheet(p,result));
                    if (filePlan) {
                        Map<String,Object> plan=new LinkedHashMap<>(fields);
                        plan.put("output",absolute.toString());
                        publish(absolute,"plan.json",outputFailures,display,p->ReportFiles.writeJson(
                                ()->io.utililabs.jsm.sql.StrictJson.replayOutput(p.open()),plan,JSON));
                    }
                    if (preview) {
                        publish(absolute,"preview.patch",outputFailures,display,p->{
                            try (Writer writer=p.utf8()) {
                                result.writePreview(writer);
                            }
                        });
                        if (outputFailures.stream().noneMatch(f->f.startsWith("preview.patch"))) report.put("previewDiff",absolute.resolve("preview.patch").toString());
                    }
                    reportDirectory=absolute;
                } catch (InterruptedIOException cancelled) { throw cancelled; }
                catch (IOException | SecurityException | ReadOnlyFileSystemException ex) {
                    outputFailures.add(storageFailure(ex,"OUTPUT_DIRECTORY"));
                }
            }
            if ("json".equals(format) || values.formats.contains("json"))
                report.putAll(result.assessmentFields());
            ApplyResult applied=null;
            if (apply && reportDirectory!=null && outputFailures.isEmpty()) {
                display.reportingFinished();
                try (JsmSession session=Jsm.open()) {
                    applied=session.apply(new ApplyRequest(reportDirectory.resolve("plan.json"),request,convert.write.partial,convert.write.dirty),result);
                    report.put("application",applied.status);
                    report.put("applicationResult",applied);
                    try {
                        Path evidence=saveStatus(reportDirectory,references,"application",applied::writeStatus);
                        report.put("applicationEvidence",evidence.toString());
                    } catch (IOException | SecurityException delivery) {
                        outputFailures.add("STATUS_OUTPUT_FAILED");
                    }
                } catch (IOException failure) {
                    report.put("application","ERROR");
                    report.put("applicationError","WRITE_IO_FAILED");
                }
            }
            int outcome=apply && "ERROR".equals(report.get("application"))?5:applied==null?result.exitCode():applied.exitCode();
            report.put("elapsedMillis",(System.nanoTime()-started)/1000000L);
            if (destination!=null && reportDirectory==null && !outputFailures.isEmpty()) {
                // Record the requested location separately. No report was published
                // and resolving links here could revisit an unsafe destination.
                String requested=destination.toAbsolutePath().toString();
                report.put("failedOutput",requested);
                spec.commandLine().getErr().println("출력 실패 경로  "+ConsoleProgress.display(requested));
            }
            report.put("reportFailures",outputFailures);
            report.put("exitCode",outputFailures.isEmpty()?outcome:Math.max(outcome,5));
            if (!outputFailures.isEmpty()) report.put("failureStage","REPORT_GENERATION");
            if (reportDirectory!=null && values.formats.contains("json")) {
                publish(reportDirectory,"report.json",outputFailures,display,p->ReportFiles.writeJson(p,report,JSON));
                if (!outputFailures.isEmpty()) {
                    report.put("exitCode",Math.max(outcome,5));
                    report.put("failureStage","REPORT_GENERATION");
                }
                report.put("elapsedMillis",(System.nanoTime()-started)/1000000L);
            }
            display.reportingFinished();
            int exit=outputFailures.isEmpty()?outcome:Math.max(outcome,5);
            if ("json".equals(format) && !progress.quiet && !stdin) {
                MigrationProgress stats=result.progress;
                PrintWriter errors=spec.commandLine().getErr();
                errors.println(summary(stats,outputFailures.size(),started,exit));
                if (applied!=null) errors.println(ConsoleProgress.display(writeSummary(applied,"적용")));
                if (reportDirectory!=null) errors.println("보고서 폴더  "+ConsoleProgress.display(reportDirectory));
                errors.flush();
            }
            for (String failure:outputFailures) spec.commandLine().getErr().println("보고서 작성 실패  "+failure+
                    (failure.endsWith(" REPLAY_DOCUMENT_LIMIT")?"  재검증 가능한 문서 크기 또는 값 개수를 초과했습니다. 참조 관계를 유지한 독립 범위로 나누어 다시 실행하세요.":
                    failure.endsWith("WRITE_SPACE_INSUFFICIENT")?"  출력 장치의 여유 공간과 계정 할당량을 확인한 뒤 새 출력 경로로 실행하세요.":
                    failure.endsWith("WRITE_STORE_READ_ONLY")?"  쓰기 가능한 로컬 장치의 새 폴더를 -o로 지정하세요.":
                    "OUTPUT_SCOPE_CONFLICT".equals(failure)?"  참조 전용 경로 밖에 작업 입력·스키마와 겹치지 않는 새 보고서 폴더를 지정하세요.":
                            "  새 출력 위치와 권한을 확인하세요."));
            if (format.equals("json")) json(report);
            else {
                if (!progress.quiet) {
                    MigrationProgress p=result.progress;
                    MigrationResult.SqlCoverage coverage=result.sqlCoverage;
                    out().println("대상 SQL "+coverage.identified+(coverage.complete?"":" (확인분)")+
                            "  참조 SQL "+coverage.references+"  매퍼 경로 "+coverage.mapperPaths+"  Java 조건 경로 "+coverage.javaPaths+
                            "  추가 분기 "+coverage.extraPaths+"  제외 파일 "+coverage.excludedFiles);
                    if (p.filesReconciled && p.completedFiles>0)
                        out().println("파일 대조  SQL "+p.sqlFiles+"  의심 "+p.suspectedFiles+"  SQL 없음 "+p.noSqlFiles+
                                "  참조·설정 "+p.supportFiles+"  바이너리 "+p.excludedFiles+"  실패 "+p.failedFiles);
                    if (!p.discoveryExclusions.isEmpty()) out().println("탐색 제외 (폴더는 각 1건) "+p.discoveryExclusions);
                    if (coverage.ready>0)
                        out().println("의존 차단 없는 계획 "+result.getIndependentReadySql()+"/"+coverage.ready+"  (적용 전 검사 별도)");
                    if (coverage.conversionPercent>=0)
                        out().printf(java.util.Locale.ROOT,"변환 계획 %d/%d (%.1f%%)  정적 검증 %d/%d (%.1f%%)%n",
                                coverage.ready,coverage.identified,coverage.conversionPercent,
                                coverage.ready+coverage.unchanged,coverage.identified,coverage.staticVerificationPercent);
                    out().println(summary(p,outputFailures.size(),started,exit));
                }
                PrintWriter errors=spec.commandLine().getErr();
                for (Diagnostic d:result.getDiagnostics()) {
                    errors.println(ConsoleProgress.display(d.editorLocation()+"  "+d.code+"  "+d.action));
                    if (!d.fragmentLocation.isEmpty()) errors.println(ConsoleProgress.display("  공통 SQL  "+d.fragmentLocation));
                    if (!d.valueFlow.isEmpty()) errors.println(ConsoleProgress.display("  값 흐름  "+d.valueFlow));
                }
                if (!progress.quiet && report.containsKey("output")) out().println(ConsoleProgress.display(report.get("output")));
                if (apply) {
                    if (!progress.quiet) out().println(applied==null?"적용 "+report.get("application"):ConsoleProgress.display(writeSummary(applied,"적용")));
                    if (applied!=null) {
                        if (!progress.quiet && report.containsKey("applicationEvidence")) out().println(ConsoleProgress.display(report.get("applicationEvidence")));
                        if (!applied.journal.isEmpty()) out().println(ConsoleProgress.display(applied.journal));
                        for (String step:applied.guidance) out().println(ConsoleProgress.display(step));
                    }
                }
                if (showSql) out().println(result.getSql());
            }
            return exit;
            }
        }
        private static String summary(MigrationProgress stats,int failures,long started,int exit) {
            return "처리 파일 "+stats.completedFiles+"  확인된 SQL "+stats.completedSql+
                    "  변환 계획 "+stats.ready+"  유지 "+stats.unchanged+"  검토 "+stats.review+
                    "  실패 "+stats.failed+"  보고서 오류 "+failures+
                    "  소요 "+ConsoleProgress.time((System.nanoTime()-started)/1000000L)+"  종료 코드 "+exit;
        }

        private static String storageFailure(Exception failure,String fallback) {
            if (FileInput.hasCode(failure,"WRITE_SPACE_INSUFFICIENT")) return "WRITE_SPACE_INSUFFICIENT";
            if (FileInput.hasCode(failure,"WRITE_STORE_READ_ONLY") || failure instanceof ReadOnlyFileSystemException)
                return "WRITE_STORE_READ_ONLY";
            return fallback;
        }

        private String destinationProblem(Path destination,Configuration values) throws InterruptedIOException {
            if (destination==null) return "";
            FileInput.requireLocal(destination);
            try {
                Path parent=LocalOutput.freshAncestor(destination);
                LocalOutput.requireSpace(parent,1);
                return SourceScope.outputConflict(destination,sources,references,false,
                        sourceSchema!=null?sourceSchema:values.sourceSchema,targetSchema!=null?targetSchema:values.targetSchema)?
                        "OUTPUT_SCOPE_CONFLICT":"";
            } catch (InterruptedIOException cancelled) { throw cancelled; }
            catch (IOException | SecurityException | ReadOnlyFileSystemException unavailable) {
                return storageFailure(unavailable,"OUTPUT_DIRECTORY");
            }
        }

        interface ReportWriter { void write(ReportFiles.Output file) throws IOException; }

        private static void requireOwnedReport(Path file,java.nio.file.attribute.BasicFileAttributes created) throws IOException {
            java.nio.file.attribute.BasicFileAttributes current=FileInput.identity(file);
            if (created==null || !Objects.equals(created.fileKey(),current.fileKey()) ||
                    !created.creationTime().equals(current.creationTime()))
                throw new IOException("REPORT_TEMP_CHANGED");
        }

        static void publish(Path directory,String name,List<String> failures,ConsoleProgress display,ReportWriter writer)
                throws InterruptedIOException {
            Path temporary=directory.resolve("."+UUID.randomUUID()+".part");
            display.writing(name);
            java.nio.file.attribute.BasicFileAttributes owned=null;
            try {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("CANCELLED");
                LocalOutput.requirePrivateDirectory(directory);
                // Establish ownership only after exclusive creation. A collision
                // must never mark somebody else's file for cleanup.
                try (OutputStream stream=java.nio.channels.Channels.newOutputStream(LocalOutput.createFile(temporary))) {
                    owned=FileInput.identity(temporary);
                    writer.write(()->stream);
                }
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("CANCELLED");
                LocalOutput.requirePrivateDirectory(directory);
                requireOwnedReport(temporary,owned);
                LocalOutput.requirePrivateFile(temporary);
                Files.move(temporary,directory.resolve(name));
                owned=null;
            } catch (InterruptedIOException stopped) {
                throw stopped;
            } catch (java.nio.channels.ClosedByInterruptException stopped) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("CANCELLED");
            } catch (java.util.concurrent.CancellationException stopped) {
                throw new InterruptedIOException("CANCELLED");
            } catch (IOException | SecurityException | ReadOnlyFileSystemException failure) {
                String reason=storageFailure(failure,FileInput.hasCode(failure,"REPLAY_DOCUMENT_LIMIT")?
                        "REPLAY_DOCUMENT_LIMIT":"");
                // A stream can exhaust a store after preflight. Observe the
                // store before cleanup without interpreting OS error text.
                if (reason.isEmpty() && failure instanceof IOException && !(failure instanceof FileAlreadyExistsException)) {
                    try {
                        LocalOutput.requirePrivateDirectory(directory);
                        LocalOutput.requireSpace(directory,1);
                    } catch (InterruptedIOException cancelled) { throw cancelled; }
                    catch (IOException | SecurityException unavailable) { reason=storageFailure(unavailable,""); }
                }
                failures.add(reason.isEmpty()?name:name+" "+reason);
            } catch (RuntimeException defect) {
                failures.add(name+" REPORT_INTERNAL_FAILURE "+io.utililabs.jsm.sql.SqlPlan.defectSignature(defect));
            } finally {
                if (owned!=null) {
                    try {
                        LocalOutput.requirePrivateDirectory(directory);
                        requireOwnedReport(temporary,owned);
                        Files.delete(temporary);
                    } catch (IOException | SecurityException unavailable) { failures.add(name+" TEMP_CLEANUP"); }
                }
                display.reported();
            }
        }

    }

    @Command(name="convert",aliases="c",description="의미 계약을 확인하고 변환 계획을 생성합니다.",
        footer="%n필수 입력  (--source PATH 또는 --stdin) 및 --from DB --to DB. YAML로 경로·방언을 지정할 수 있습니다.%n예시%n  java -jar jsm.jar c -s . -f oracle -t postgresql%n  java -jar jsm.jar convert --source src --source doc --from oracle --to postgresql --dry-run")
    static final class Convert extends Migration {
        @Option(names={"-n","--dry-run"},description="원본을 보존하고 계획을 생성합니다. 기본 동작입니다.") boolean dryRun;
        @Option(names={"-D","--preview-diff"},description="선택. 민감한 원문을 포함할 수 있는 로컬 preview.patch 생성에 동의합니다. 기본 false") boolean preview;
        @Option(names={"-A","--apply"},description="파일 계획을 검증한 뒤 원본에 적용합니다. 기본 false") boolean apply;
        @Mixin WriteOptions write;
    }
    @Command(name="analyze",aliases="a",description="입력 SQL의 정적 호환성과 검토 사유를 분석합니다.",
            footer="%n필수 입력  --source 또는 --stdin, --from, --to (또는 YAML)%n예시  java -jar jsm.jar a -s . -f oracle -t oracle")
    static final class Analyze extends Migration {}
    @Command(name="dialects",aliases="ls",description="DB 기준 버전, 변환 방향과 적용 가능한 규칙을 조회합니다.",
            footer="%n예시%n  java -jar jsm.jar ls -f oracle -t postgresql%n  java -jar jsm.jar dialects --from oracle --from-version 19c --to postgresql --to-version 16 --format json")
    static final class Dialects extends Action {
        @Option(names="--from-version",paramLabel="VERSION",description="원본 구문 조건 조회. -f 필요, 생략 시 unspecified") String fromVersion;
        @Option(names="--to-version",paramLabel="VERSION",description="대상 구문 조건 조회. -t 필요, 생략 시 unspecified") String toVersion;
        @Option(names={"-f","--from"},paramLabel="DB",description="원본 DB. 생략하면 전체 목록") String from;
        @Option(names={"-t","--to"},paramLabel="DB",description="대상 DB를 선택합니다.") String to;
        @Option(names={"-F","--format"},paramLabel="TYPE",defaultValue="text",description="출력 형식. text(기본) 또는 json") String format;
        public Integer call() {
            Dialect a=from==null?null:Dialect.parse(from), b=to==null?null:Dialect.parse(to);
            if (fromVersion!=null && a==null) throw new InvalidInput("--from-version 사용 시 -f/--from DB를 지정하세요.");
            if (toVersion!=null && b==null) throw new InvalidInput("--to-version 사용 시 -t/--to DB를 지정하세요.");
            Map<String,ProfileInfo> profiles=new LinkedHashMap<>();
            if (fromVersion!=null || toVersion!=null) {
                if (a!=null) profiles.put("from",new ProfileInfo(new DialectProfile(a,fromVersion)));
                if (b!=null) profiles.put("to",new ProfileInfo(new DialectProfile(b,toVersion)));
            }
            if (catalogJson(format)) {
                List<Map<String,String>> databases=new ArrayList<>();
                for (Dialect db:Dialect.values()) if (a==null && b==null || db==a || db==b) {
                    Map<String,String> record=new LinkedHashMap<>();
                    record.put("id",db.id()); record.put("baseline",db.baseline);
                    databases.add(record);
                }
                Map<String,Object> catalog=new LinkedHashMap<>();
                catalog.put("ruleVersion",MigrationResult.ruleVersion());
                catalog.put("databases",databases); catalog.put("directions",Rule.directions(a,b));
                if (!profiles.isEmpty()) catalog.put("profiles",profiles);
                if (a!=null && b!=null) {
                    List<Map<String,Object>> rules=new ArrayList<>();
                    DialectProfile origin=new DialectProfile(a,fromVersion),target=new DialectProfile(b,toVersion);
                    for (Rule rule:Rule.values()) if (rule.applicable(a,b))
                        rules.add(profiles.isEmpty()?rule.describe(a,b):rule.describeProfiles(origin,target));
                    catalog.put("rules",rules);
                }
                json(catalog);
                return 0;
            }
            for (Dialect d:Dialect.values()) if (a==null && b==null || d==a || d==b) out().println(d.id()+"  "+d.baseline);
            if (!profiles.isEmpty()) {
                out().println("구문별 버전 조건  ALLOWED 충족 / FORBIDDEN 프로필 범위 밖 / UNKNOWN 버전 정보 부족");
                profiles.forEach((role,profile)->{
                    out().println(role+"  "+profile.dialect+" "+profile.version);
                    for (String status:Arrays.asList("ALLOWED","UNKNOWN","FORBIDDEN")) {
                        StringJoiner names=new StringJoiner(", ");
                        profile.productionSupport.forEach((key,value)->{ if (status.equals(value)) names.add(key); });
                        if (names.length()>0) out().println("  "+status+"  "+names);
                    }
                });
            }
            if (a!=null && b!=null) for (Rule rule:Rule.values()) {
                if (rule.applicable(a,b)) out().println(rule.id+"  "+rule.precondition);
            }
            return 0;
        }
        private static final class ProfileInfo {
            final String dialect,version;
            final Map<String,String> productionSupport;
            ProfileInfo(DialectProfile profile) {
                dialect=profile.dialect.id();
                version=profile.version;
                productionSupport=profile.productionSupport();
            }
        }
    }
    @Command(name="doctor",aliases="d",description="JVM, 설정, 경로 접근 권한, 원본 교체 환경과 작업·참조 범위 충돌을 확인합니다.",
            footer="%n예시  java -jar jsm.jar d -s .")
    static final class Doctor extends Action {
        @Option(names={"-s","--source"},paramLabel="PATH",description="점검할 파일 또는 폴더. 반복 가능. 기본 YAML 경로 또는 현재 폴더") List<Path> sources;
        @Option(names={"-C","--config"},paramLabel="YAML",description="선택. 설정과 참조·스키마 경로 점검") Path config;
        @Option(names={"-o","--output"},paramLabel="DIR",description="생성할 새 출력 디렉터리. 실제 생성 없이 상위 권한 점검") Path output;
        @Option(names={"-F","--format"},paramLabel="text|json",description="출력 형식. 기본 text") String format="text";
        @Option(names={"-q","--quiet"},description="텍스트 요약 생략") boolean quiet;
        public Integer call() throws IOException {
            if (!"text".equals(format) && !"json".equals(format)) throw new InvalidInput("--format text|json");
            Configuration values=Configuration.load(config);
            values.limits.build();
            if (values.from!=null) new DialectProfile(Dialect.parse(values.from),values.fromVersion);
            if (values.to!=null) new DialectProfile(Dialect.parse(values.to),values.toVersion);
            MigrationRequest.Builder check=MigrationRequest.builder();
            values.configure(check,null,null,null,null,null);
            List<Path> paths=sources!=null?sources:values.sources!=null?values.sources:Collections.singletonList(Paths.get("."));
            List<Path> refs=values.referenceRoots==null?Collections.emptyList():values.referenceRoots;
            Path destination=output!=null?output:values.directory!=null?values.directory:
                    Paths.get(".jsm","runs",UUID.randomUUID().toString());
            if (values.from!=null && values.to!=null) {
                check.from(values.from).to(values.to).fromVersion(values.fromVersion).toVersion(values.toVersion)
                        .recursionLimits(values.fromRecursionLimit,values.toRecursionLimit).sources(paths).referenceRoots(refs)
                        .sourceSchema(values.sourceSchema).targetSchema(values.targetSchema).limits(values.limits.build()).build();
            }
            Map<String,Object> result=new LinkedHashMap<>();
            result.put("java",System.getProperty("java.version"));
            result.put("jvmCharset",java.nio.charset.Charset.defaultCharset().name());
            result.put("inputCharset",values.encoding==null?"auto":values.encoding);
            // Use the conversion engine's normalized root identities. File
            // readability alone does not establish which inputs can be edited.
            SourceScope scope=new SourceScope(paths,refs);
            Map<Path,String> rejected=new HashMap<>();
            for (SourceScope.Root root:scope.roots)
                if (!root.problem.isEmpty()) rejected.put(root.input,root.problem);
            boolean valid=!paths.isEmpty();
            Map<Path,String> providers=new HashMap<>();
            for (List<Path> group:Arrays.asList(paths,refs)) {
                int index=0;
                for (Path path:group) {
                    String slot=(group==paths?"source":"reference")+"["+(++index)+"]";
                    String issue=rejected.get(path.toAbsolutePath().normalize());
                    if (issue==null && !readable(path)) issue="SOURCE_READ_DENIED";
                    result.put(slot,issue==null);
                    if (group==paths) {
                        String support=issue==null?replacementStatus(path,providers):"NOT_CHECKED";
                        result.put(slot+".inPlaceProvider",support);
                    }
                    if (issue!=null) {
                        result.put(slot+".issue",issue);
                        valid=false;
                    }
                }
            }
            if (providers.containsValue("ATOMIC_SOURCE_REPLACEMENT_UNAVAILABLE"))
                result.put("inPlaceAction","원본 교체를 지원하지 않는 경로가 있습니다. apply -p <plan.json> -o <새 폴더>로 별도 내보내기를 사용하세요.");
            for (Path schema:Arrays.asList(values.sourceSchema,values.targetSchema)) if (schema!=null) {
                boolean accessible=readable(schema) && Files.isRegularFile(schema,LinkOption.NOFOLLOW_LINKS);
                result.put(schema==values.sourceSchema?"sourceSchema":"targetSchema",accessible);
                valid&=accessible;
            }
            boolean writable;
            try {
                Path parent=LocalOutput.freshAncestor(destination);
                LocalOutput.requireSpace(parent,1);
                writable=readable(parent) && Files.isWritable(parent) &&
                        !SourceScope.outputConflict(destination,paths,refs,false,values.sourceSchema,values.targetSchema);
            } catch (InterruptedIOException stopped) { throw stopped; }
            catch (IOException | SecurityException | ReadOnlyFileSystemException blocked) { writable=false; }
            result.put("outputWritable",writable);
            result.put("ok",valid && writable);
            if ("json".equals(format)) json(result);
            else if (!quiet) result.forEach((key,value)->out().println(ConsoleProgress.display(key+"="+value)));
            return valid && writable?0:2;
        }

        // Only probe the requested directory or a file's parent. Never
        // enumerate siblings, create a probe file or acquire write locks.
        private String replacementStatus(Path input,Map<Path,String> providers) throws InterruptedIOException {
            try {
                Path path=FileInput.checkedAbsolute(input);
                Path directory=Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS)?path:path.getParent();
                if (directory==null) return "UNCONFIRMED";
                String cached=providers.get(directory);
                if (cached!=null) return cached;
                if (FileInput.linkedParent(directory.resolve("."))) return "UNCONFIRMED";
                String status;
                try (DirectoryStream<Path> stream=Files.newDirectoryStream(directory)) {
                    status=SourceScope.replacementProvider(directory,stream)?"AVAILABLE":"ATOMIC_SOURCE_REPLACEMENT_UNAVAILABLE";
                }
                providers.put(directory,status);
                return status;
            } catch (InterruptedIOException cancelled) { throw cancelled; }
            catch (IOException | SecurityException unavailable) { return "UNCONFIRMED"; }
        }

        private boolean readable(Path input) {
            if (!FileInput.local(input)) return false;
            try {
                Path path=FileInput.checkedAbsolute(input);
                return !FileInput.linkedParent(path) && (Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) ||
                        Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS) && Files.isExecutable(path)) &&
                        Files.isReadable(path) && path.equals(path.toRealPath());
            } catch (IOException | SecurityException unavailable) { return false; }
        }
    }
    @Command(name="init-config",aliases="i",description="기본 YAML 파일을 생성합니다.",
            footer="%n예시  java -jar jsm.jar i -o migration.yml")
    static final class Init extends Action {
        @Option(names={"-o","--output"},paramLabel="FILE",defaultValue="migration.yml",description="새 설정 파일. 기본 migration.yml") Path path;
        public Integer call() throws IOException {
            Path target=FileInput.requireLocal(path).toAbsolutePath();
            if (target.getFileName()==null || FileInput.linkedParent(target))
                throw new InvalidInput("연결 경로를 피하고 로컬 폴더 안의 새 YAML 파일을 -o로 지정하세요.");
            target=target.normalize();
            if (target.getParent()==null) throw new InvalidInput("새 YAML 파일 이름을 -o로 지정하세요.");
            Set<OpenOption> options=new HashSet<>(Arrays.asList(StandardOpenOption.WRITE,StandardOpenOption.CREATE_NEW,
                    LinkOption.NOFOLLOW_LINKS));
            try (DirectoryStream<Path> parent=Files.newDirectoryStream(target.getParent());
                 java.nio.channels.SeekableByteChannel channel=parent instanceof SecureDirectoryStream?
                         ((SecureDirectoryStream<Path>)parent).newByteChannel(target.getFileName(),options):
                         Files.newByteChannel(target,options)) {
                ByteBuffer data=StandardCharsets.UTF_8.encode(Configuration.SAMPLE);
                while (data.hasRemaining()) if (channel.write(data)<=0) throw new IOException("CONFIG_WRITE_FAILED");
            } catch (FileAlreadyExistsException conflict) {
                throw new InvalidInput("기존 설정을 보존했습니다. -o 또는 --output으로 새 파일 이름을 지정하세요.");
            }
            out().println(ConsoleProgress.display(path));
            return 0;
        }
    }
    @Command(name="explain",aliases="e",description="규칙의 적용 전제, 근거와 검증 조건을 조회합니다.",
            footer="%n예시%n  java -jar jsm.jar e -r comment.line-delimiter%n  java -jar jsm.jar explain --rule join.named-equality --format json")
    static final class Explain extends Action {
        @Option(names={"-r","--rule"},required=true,paramLabel="ID",completionCandidates=RuleIds.class,description="필수 규칙 ID. dialects 명령에서 조회") String rule;
        @Option(names={"-F","--format"},paramLabel="TYPE",defaultValue="text",description="출력 형식. text(기본) 또는 json") String format;
        public Integer call() {
            Rule definition=Rule.find(rule);
            Map<String,Object> info=definition.describe(null,null);
            if (catalogJson(format)) { json(info); return 0; }
            out().println(info.get("id")+"  "+info.get("title"));
            out().println("입력  "+String.join(", ",definition.inputDomains));
            out().println("결과  "+definition.resultDomain);
            out().println("위험  "+String.join(", ",definition.lossRisks));
            out().println("전제  "+info.get("precondition"));
            out().println("버전  "+info.get("versionCondition"));
            out().println("검증  "+info.get("verification"));
            out().println("시험  "+String.join(System.lineSeparator()+"      ",definition.testIds));
            for (Object reference:(List<?>)info.get("references")) out().println("문서  "+reference);
            return 0;
        }
    }

    private static boolean catalogJson(String format) {
        if ("json".equalsIgnoreCase(format)) return true;
        if ("text".equalsIgnoreCase(format)) return false;
        throw new InvalidInput("--format에는 text 또는 json을 지정하세요.");
    }

    static final class RuleIds implements Iterable<String> {
        public Iterator<String> iterator() { return Arrays.stream(Rule.values()).map(rule->rule.id).iterator(); }
    }

    @Command(name="compare",aliases="cmp",description="이전 보고서와 현재 보고서의 쿼리별 차이를 조회합니다.",
            footer="%n예시  java -jar jsm.jar cmp -b before/report.json -c after/report.json")
    static final class Compare extends JsonAction {
        @Option(names={"-b","--baseline"},required=true,paramLabel="JSON",description="필수. 기준 report.json") Path baseline;
        @Option(names={"-c","--current"},required=true,paramLabel="JSON",description="필수. 현재 report.json") Path current;
        @Option(names={"-H","--history"},paramLabel="JSON",description="선택. 재발 확인용 기준 시점 이전 report.json") Path history;
        public Integer call() throws IOException {
            try (JsmSession session=Jsm.open()) {
                json(session.compare(new CompareRequest(baseline,current,history)).differences);
            }
            return 0;
        }
    }

    @Command(name="verify",aliases="v",description="저장된 계획과 원본·참조·설정의 정적 변환 계약을 대조하고 계획 폴더에 verification-*.json을 저장합니다.",
            footer="%n예시  java -jar jsm.jar v -p .jsm/migration/plan.json -C migration.yml")
    static final class Verify extends JsonAction {
        @Mixin ProgressOptions progress;
        @Option(names={"-p","--plan"},required=true,paramLabel="FILE",description="필수. convert가 생성한 plan.json") Path plan;
        @Option(names={"-C","--config"},paramLabel="YAML",description="계획에 사용한 입력·방언·로컬 스키마 설정") Path config;
        public Integer call() throws IOException {
            long started=System.nanoTime();
            Configuration values=Configuration.load(config);
            MigrationRequest.Builder request=replay(plan,values);
            Path folder=plan.toAbsolutePath().normalize().getParent();
            if (folder==null || !folder.equals(folder.toRealPath()) || SourceScope.inReferenceScope(folder,values.referenceRoots))
                throw new InvalidInput("검증 결과를 저장할 계획 폴더는 참조 전용 경로 밖의 실제 폴더여야 합니다.");
            try (JsmSession session=Jsm.open(); ConsoleProgress display=progress.display(spec)) {
                request.progressListener(display);
                VerificationResult result=session.verify(new VerifyRequest(plan,request.build()));
                return deliver(folder,values,"verification",result,result.exitCode(),result::writeVerification,progress.quiet,started);
            }
        }
    }

    private static MigrationRequest.Builder replay(Path plan,Configuration values) throws IOException {
        com.google.gson.JsonObject stored=StrictJson.plan(FileInput.readLocal(plan,FileInput.MAX_BYTES),
                ()->Thread.currentThread().isInterrupted());
        if (!"jsm-plan".equals(planString(stored.get("kind")))) throw new IOException("PLAN_FORMAT_INVALID");
        if (values.sources==null) values.sources=localPaths(stored.get(stored.has("sources")?"sources":"source"),false);
        if (values.referenceRoots==null) values.referenceRoots=stored.has("referenceRoots")?
                localPaths(stored.get("referenceRoots"),true):Collections.emptyList();
        if (values.from==null) values.from=planString(stored.get("from"));
        if (values.to==null) values.to=planString(stored.get("to"));
        MigrationRequest.Builder request=MigrationRequest.builder().sources(values.sources).referenceRoots(values.referenceRoots).from(values.from).to(values.to)
                .fromVersion(values.fromVersion!=null?values.fromVersion:planString(stored.get("fromVersion")))
                .toVersion(values.toVersion!=null?values.toVersion:planString(stored.get("toVersion")))
                .recursionLimits(storedLimit(stored,"fromRecursionLimit",values.fromRecursionLimit),
                        storedLimit(stored,"toRecursionLimit",values.toRecursionLimit))
                .sourceSchema(values.sourceSchema).targetSchema(values.targetSchema).limits(values.limits.build())
                .outputDirectory(plan.toAbsolutePath().normalize().getParent());
        values.configure(request,null,null,null,null,null);
        return request;
    }
    private static String planString(com.google.gson.JsonElement value) {
        if (value==null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new InvalidInput("PLAN_FORMAT_INVALID");
        return value.getAsString();
    }
    private static Integer storedLimit(com.google.gson.JsonObject manifest,String name,Integer configured) {
        if (configured!=null) return configured;
        com.google.gson.JsonElement value=manifest.get(name);
        if (value==null) return null;
        try {
            if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber())
                return Integer.valueOf(value.getAsString());
        } catch (NumberFormatException invalid) {
            throw new InvalidInput("PLAN_FORMAT_INVALID");
        }
        throw new InvalidInput("PLAN_FORMAT_INVALID");
    }
    private static List<Path> localPaths(com.google.gson.JsonElement stored,boolean allowEmpty) {
        List<String> names=new ArrayList<>();
        if (stored!=null && stored.isJsonArray()) {
            for (com.google.gson.JsonElement item:stored.getAsJsonArray()) names.add(planString(item));
        } else names.add(planString(stored));
        List<Path> paths=Configuration.paths(names,allowEmpty);
        Path cwd=Paths.get("").toAbsolutePath().normalize();
        for (Path path:paths) if (!path.toAbsolutePath().normalize().startsWith(cwd))
            throw new InvalidInput("외부 작업·참조 경로를 --config에 명시하세요.");
        return paths;
    }

    @Command(name="apply",aliases="ap",description="저장된 계획을 재검증하고 원본 파일에 적용합니다. 결과는 계획 폴더의 application-*.json에 기록합니다.",
            footer="%n예시  java -jar jsm.jar ap -p .jsm/migration/plan.json -C migration.yml")
    static final class Apply extends JsonAction {
        @Mixin ProgressOptions progress;
        @Option(names={"-p","--plan"},required=true,paramLabel="FILE",description="필수. convert가 생성한 plan.json") Path plan;
        @Option(names={"-C","--config"},paramLabel="YAML",description="계획과 동일한 입력·방언·인코딩·스키마 설정") Path config;
        @Mixin WriteOptions write;
        @Option(names={"-o","--output"},paramLabel="DIR",description="선택. 원본을 유지하며 변경 파일을 새 폴더에 내보냅니다.") Path output;
        public Integer call() throws IOException {
            long started=System.nanoTime();
            try (JsmSession session=Jsm.open(); ConsoleProgress display=progress.display(spec)) {
                Configuration values=Configuration.load(config,true);
                MigrationRequest request=replay(plan,values).progressListener(display).build();
                ApplyResult result=session.apply(new ApplyRequest(plan,request,write.partial,write.dirty,output));
                return deliver(plan.toAbsolutePath().normalize().getParent(),values,"application",result,
                        result.exitCode(),result::writeStatus,progress.quiet,started);
            }
        }
    }

    @Command(name="recover",aliases="rec",description="저널을 확인하고 해당 작업의 변경을 백업에서 복구합니다. 결과는 계획 폴더의 recovery-*.json에 기록합니다.",
            footer="%n예시  java -jar jsm.jar rec -j <journal.json> -C migration.yml")
    static final class Recover extends JsonAction {
        @Mixin ProgressOptions progress;
        @Option(names={"-j","--journal"},required=true,paramLabel="FILE",description="필수. 적용 결과의 journal 경로") Path journal;
        @Option(names={"-C","--config"},paramLabel="YAML",description="적용 시 사용한 작업 및 참조 경로 설정") Path config;
        public Integer call() throws IOException {
            long started=System.nanoTime();
            Path root=FileInput.checkedAbsolute(journal).getParent();
            if (root==null || root.getParent()==null) throw new InvalidInput("JOURNAL_PATH_INVALID");
            Configuration values=Configuration.load(config);
            MigrationRequest.Builder replayed=replay(root.getParent().resolve("plan.json"),values);
            try (JsmSession session=Jsm.open(); ConsoleProgress display=progress.display(spec)) {
                ApplyResult result=session.recover(new RecoverRequest(journal,replayed.progressListener(display).build()));
                return deliver(root.getParent(),values,"recovery",result,result.exitCode(),result::writeStatus,progress.quiet,started);
            }
        }
    }
}
