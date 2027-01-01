package io.utililabs.jsm.api;

/** A source location and a remediation without raw SQL, bind values or exception text. */
public final class Diagnostic {
    boolean incompleteDiscovery() {
        return code.equals("DISCOVERY_FILE_LIMIT") || code.equals("DISCOVERY_DIRECTORY_LIMIT") ||
                code.equals("SOURCE_PATH_UNREPRESENTABLE");
    }

    /** Stable reason code, affected location and recommended action. */
    public final String code, path, queryId, action;
    /** Failure category and shared remediation group. */
    public final String category, group;
    /** Value-flow evidence without input values. */
    public final String valueFlow;
    /** Processing step that emitted the diagnostic. */
    public final String stage;
    /** Location of the referenced fragment when the failure spans files. */
    public final String fragmentLocation;
    /** One-based editor coordinates when a precise position is available. */
    public final int line, column;
    final transient String verificationScope;

    Diagnostic(String code, String path, String id, String text, int offset) {
        this(code,path,id,text,offset,"","");
    }
    Diagnostic(String code,String path,String id,String text,int offset,String subject,String valueFlow) {
        this(code,path,id,location(text,offset),subject,valueFlow);
    }
    Diagnostic(String code,String path,String id,int[] location,String subject,String valueFlow) {
        this(code,path,id,location,subject,valueFlow,"");
    }
    Diagnostic(String code,String path,String id,int[] location,String subject,String valueFlow,String fragmentLocation) {
        this(code,path,id,location,subject,valueFlow,fragmentLocation,false);
    }
    Diagnostic(String code,String path,String id,int[] location,String subject,String valueFlow,String fragmentLocation,
               boolean scriptUnit) {
        verificationScope=scriptUnit?"SCRIPT":!id.isEmpty()?"SQL":
                "<progress>".equals(path) || "<scope>".equals(path)?"RUN":"FILE";
        this.fragmentLocation=fragmentLocation;
        this.code = code;
        this.stage=schemaOwner(path)?"SCHEMA_INPUT":stage(code);
        this.valueFlow=valueFlow;
        this.category=category(code);
        this.group=subject.isEmpty()?code:code+"-"+subject;
        this.path = path;
        this.queryId = id;
        line=location[0];
        column=location[1];
        String advice=action(code,subject);
        if ((code.equals("JPA_PARAMETER_PROFILE_REQUIRED") || code.equals("SPRING_PARAMETER_CONTRACT_REQUIRED") ||
                code.equals("JAVA_SHARED_BIND_CONFLICT")) && valueFlow!=null &&
                (valueFlow.startsWith("JPA_NATIVE(") || valueFlow.startsWith("SPRING_JDBC(")))
            advice+=" 값 흐름의 괄호는 Java 호출의 행·열입니다. 해당 호출의 인자와 표시된 SQL 위치를 대조하고 같은 경로를 재분석하세요.";
        if (category.equals("ENGINE_COVERAGE") && !advice.contains("엔진"))
            advice="엔진 규칙 보완이 필요합니다. "+advice;
        if (subject.startsWith("GRAMMAR_")) {
            if (subject.endsWith("_UNKNOWN"))
                advice+=" 실제 서버 버전과 호환 모드를 확인하고 정확한 버전으로 다시 분석하세요.";
            else if (subject.endsWith("_FORBIDDEN"))
                advice+=" 현재 방언과 버전의 문법 범위를 벗어납니다. 해당 환경이 지원하는 동등한 구문을 검토하세요.";
        }
        action=advice;
    }
    /**
     * Derived display text is deliberately outside the persisted plan identity.
     * @return editor location including available coordinates
     */
    public String editorLocation() {
        return line>0 && column>0?path+":"+line+":"+column:path;
    }

    static int[] location(String text,int offset) {
        return io.utililabs.jsm.source.Span.location(text,offset);
    }

    // SQL clauses and result readers are not resource limits or file IO.
    static boolean sourceReadFailed(String code) {
        return code.equals("READ_FAILED") || code.equals("SOURCE_READ_DENIED") ||
                code.equals("SOURCE_CHANGED") || code.equals("FILE_READ_INVALID_COUNT");
    }

    private static boolean inputRead(String code) {
        return sourceReadFailed(code) || code.equals("SCHEMA_READ_FAILED");
    }

    private static boolean parseFailure(String code) {
        return code.startsWith("SQL_PARSE") || code.startsWith("UNCLOSED") || code.startsWith("UNBALANCED") ||
                code.startsWith("AST_") && code.endsWith("_INCOMPLETE") || code.equals("UNEXPECTED_END") ||
                code.equals("SQL_TOKEN_EXPECTED") || code.equals("INVALID_Q_QUOTE") || code.equals("CLAUSE_TOKEN_PAIR_REQUIRED");
    }

    private static String category(String code) {
        if (code.equals("PLAN_ENTRY_MISMATCH")) return "CONTRACT_MISMATCH";
        if (code.startsWith("PROGRESS_")) return "CALLBACK_FAILURE";
        if (code.endsWith("INTERNAL_FAILURE")) return "INTERNAL_DEFECT";
        if (executionChanged(code) || code.equals("IN_SUBQUERY_LIMIT_UNAVAILABLE") ||
                code.equals("PATCH_UNOWNED_CONTENT") || code.equals("PATCH_LITERAL_RANGE_REQUIRED"))
            return "CONTRACT_CONFLICT";
        if (code.equals("SET_DISTINCT_SYNTAX_REQUIRED"))
            return "SYNTAX_DIAGNOSTIC";
        if (code.equals("FORMAT_RULE_REQUIRED") || code.equals("FORMAT_RULE_CONFLICT") ||
                code.equals("SOURCE_NOT_FOUND") || code.equals("SOURCE_CHANGED") ||
                code.equals("SOURCE_FILE_IDENTITY_CONFLICT") || code.equals("SOURCE_AUTHORITY_CONFLICT"))
            return "INPUT_DIAGNOSTIC";
        if (code.endsWith("_LIMIT") || code.equals("CANCELLED")) return "RESOURCE_LIMIT";
        if (code.contains("MISMATCH") || code.contains("CHANGED") || code.contains("CONFLICT")
                || code.contains("OVERFLOW") || code.contains("LOSS")) return "CONTRACT_CONFLICT";
        if (code.contains("IMPLEMENTATION") || code.contains("RULE_MISSING") || code.contains("RULE_REQUIRED")
                || code.startsWith("QUERY_SHAPE") || code.startsWith("STATEMENT_CONTRACT")
                || code.startsWith("TEMPLATE_PATH") || code.startsWith("QUERY_CLAUSE")
                || code.equals("IBATIS_TEMPLATE_PATH_REQUIRED")
                || code.startsWith("EXECUTABLE_COMMENT_BODY")) return "ENGINE_COVERAGE";
        if (parseFailure(code)) return "SYNTAX_DIAGNOSTIC";
        if (code.equals("LOCAL_PATH_REQUIRED") || code.equals("SOURCE_ATTRIBUTES_UNCONFIRMED") ||
                code.equals("XML_XINCLUDE_DISABLED")) return "INPUT_DIAGNOSTIC";
        if (inputRead(code) || code.contains("ENCODING") || code.contains("SOURCE_LINK") ||
                code.equals("SOURCE_PATH_UNREPRESENTABLE") || code.equals("SOURCE_IDENTITY_UNAVAILABLE")) return "INPUT_DIAGNOSTIC";
        return "EVIDENCE_REQUIRED";
    }

    private static boolean executionChanged(String code) {
        return code.equals("INACTIVE_SQL_ACTIVATED") || code.equals("ACTIVE_SQL_DEACTIVATED");
    }

    private static String stage(String code) {
        if (code.equals("PLAN_ENTRY_MISMATCH")) return "VERIFICATION";
        if (code.equals("LOCAL_PATH_REQUIRED")) return "DISCOVERY";
        if (code.equals("RESULT_MULTISET_CHANGED") || code.equals("ROW_SOURCE_CHANGED") ||
                code.equals("QUERY_STRUCTURE_CHANGED") || code.equals("TOKEN_BOUNDARY_CHANGED") ||
                code.equals("TOKEN_ATTACHMENT_CHANGED") || code.equals("TRIVIA_OR_BIND_CHANGED") ||
                code.equals("COMMENT_EXECUTION_BOUNDARY_CHANGED") || code.equals("COMMENT_EXECUTION_SCOPE_CHANGED") ||
                code.equals("BINARY_VALUE_CHANGED") ||
                code.endsWith("_CONTRACT_CHANGED") && !code.startsWith("FUNCTION_") &&
                        !code.startsWith("PROCEDURE_") && !code.startsWith("DATABASE_ID_"))
            return "TARGET_VERIFICATION";
        if (executionChanged(code) || code.equals("SCRIPT_BOUNDARIES_CHANGED") ||
                code.equals("SOURCE_CONTRACT_MISMATCH") ||
                code.equals("VERIFICATION_CONTRACT_MISMATCH") ||
                code.startsWith("PATCH_") || code.equals("EVALUATION_SCOPE_CHANGED")) return "TARGET_VERIFICATION";
        if (code.equals("TARGET_SCHEMA_REQUIRED") || code.equals("TARGET_RELATION_UNRESOLVED") ||
                code.equals("TARGET_COLUMN_UNRESOLVED") || code.equals("PROJECTION_COUNT_CHANGED") || code.equals("ORDER_UNIQUENESS_CHANGED") ||
                code.equals("QUERY_CARDINALITY_CHANGED") || code.endsWith("_EVALUATION_CONTRACT_CHANGED") ||
                code.equals("CLOCK_EVALUATION_MISMATCH") || code.equals("NULL_CHOICE_EVALUATION_CHANGED")) return "TARGET_VERIFICATION";
        if (code.startsWith("PROGRESS_")) return "PROGRESS_DELIVERY";
        if (code.startsWith("SCHEMA_")) return "SCHEMA_INPUT";
        if (code.startsWith("REFERENCE_")) return "REFERENCE_RESOLUTION";
        if (code.startsWith("SOURCE_") || code.startsWith("DISCOVERY") || code.equals("READ_FAILED")) return "DISCOVERY";
        if (code.startsWith("FORMAT_RULE_") || code.startsWith("CLIENT_DELIMITER_") ||
                code.startsWith("CUSTOM_PARAMETER_")) return "EXTRACTION";
        if (code.startsWith("STRUCTURED_") || code.startsWith("XML_") || code.startsWith("JAVA_") || code.startsWith("ENCODING") ||
                code.startsWith("IBATIS_") || code.startsWith("MYBATIS_DTD_")) return "EXTRACTION";
        if (code.startsWith("WORKER_")) return "FILE_ANALYSIS";
        if (parseFailure(code) || code.contains("UNCLOSED")) return "PARSING";
        return "SEMANTIC_ANALYSIS";
    }

    static boolean schemaOwner(String path) {
        return "<source-schema>".equals(path) || "<target-schema>".equals(path) || "<profile-schema>".equals(path) ||
                path!=null && path.startsWith("<profile-schema-") && path.endsWith(">");
    }

    boolean conditionalDependency() {
        return code.equals("SCHEMA_CONDITIONAL_TABLE_REQUIRED") && group.endsWith("_DEPENDENCY") && schemaOwner(path);
    }

    private static String action(String code,String subject) {
        switch (code) {
            case "INACTIVE_SQL_ACTIVATED": case "ACTIVE_SQL_DEACTIVATED":
                return "실행 범위가 달라져 적용할 수 없습니다. 두 방언의 주석 시작 조건, 실행형 주석의 버전과 줄 끝을 확인하고 비활성 SQL이 그대로인지 대조하세요.";
            case "TIBERO_LITERAL_PROFILE_REQUIRED":
                return "Tibero 버전과 tbSQL 전처리에서 대체 인용 구분자를 확인하세요. Oracle의 q 인용과 같다고 가정하지 말고 문자열 내부의 따옴표와 개행을 대조하세요.";
            case "CLAUSE_TOKEN_PAIR_REQUIRED": case "QUERY_SOURCE_RANGE_REQUIRED": case "DERIVED_QUERY_RANGE_REQUIRED":
            case "LABEL_RANGE_REQUIRED":
                return "절의 시작·끝, 파생 테이블 괄호와 별칭이 원문 토큰에 대응하는지 확인하세요. 주석·바인딩이 범위에 걸치면 편집을 적용하지 말고 원본 위치로 재분석하세요.";
            case "IDENTIFIER_FOLDING_REQUIRED": case "IMPLICIT_LABEL_CONTRACT_REQUIRED":
                return "양쪽 DB의 인용 여부와 대소문자 규칙을 확인하세요. 반환 이름을 명시할 때는 JDBC 컬럼 label과 매퍼 속성 이름도 대조하세요.";
            case "RELATION_ALIAS_CONFLICT": case "QUERY_COLUMN_NAME_CONFLICT":
                return "같은 조회 범위에서 테이블 별칭과 출력 열 이름이 중복되는지 확인하세요. 대상의 대소문자 접기와 객체 매핑 후의 충돌도 대조하세요.";
            case "RELATION_ALIAS_COLUMNS_REQUIRED": case "RELATION_ALIAS_COLUMN_COUNT_REQUIRED":
                return "파생 테이블과 CTE의 별칭 목록을 실제 출력 열 순서에 맞춰 대조하세요. 별표를 사용했다면 원본 DDL에서 열 개수와 순서를 확인하세요.";
            case "WILDCARD_COLUMN_ORIGIN_REQUIRED": case "WILDCARD_CONTRACT_REQUIRED":
                return "별표가 가리키는 관계별 DDL과 열 순서를 제공하세요. NATURAL·USING 병합 열과 중복 label을 대조한 뒤 명시적 열 목록을 검토하세요.";
            case "RELATION_SCOPE_RULE_REQUIRED": case "RELATION_CONTRACT_REQUIRED":
                return "조회 범위별 테이블·별칭과 열 소유자를 확인하세요. JOIN과 하위 조회에서 이름이 모호하면 한정자를 검토하고 양쪽 DDL과 행 수 근거를 제공하세요.";
            case "SINGLE_ROW_RELATION_REQUIRED": case "EXISTS_QUERY_REQUIRED":
                return "스칼라 조회와 존재 검사를 구별하세요. 0행·1행·복수 행의 NULL과 오류 동작을 대조하고 유일 키나 집계로 행 수를 입증하세요.";
            case "IN_EMPTY_LIST": case "IN_CAPACITY_PROFILE_REQUIRED": case "IN_RELATION_CONTRACT_REQUIRED":
                return "IN의 빈 목록 분기와 DB 버전별 항목 한도를 확인하세요. 하위 조회로 바꿀 때는 비교 열 타입, NULL, NOT IN의 미확정 결과와 바인딩 개수를 대조하세요.";
            case "NESTED_ORDER_CONTRACT_REQUIRED": case "ORDER_NULL_SYNTAX_UNAVAILABLE":
                return "내부 정렬이 행 제한에 쓰이는지 확인하세요. 최종 정렬의 동순위 키와 NULL 위치를 명시하고 대상의 정렬 표현식이 행 선택을 바꾸지 않는지 대조하세요.";
            case "BOOLEAN_TEST_PROFILE_REQUIRED": case "COMPARISON_RULE_REQUIRED": case "PREDICATE_RULE_REQUIRED":
            case "PREDICATE_CAST_CONTRACT_CHANGED":
                return "조건식의 양쪽 타입과 암묵 변환, TRUE·FALSE·UNKNOWN 결과를 확인하세요. WHERE와 외부 조인의 ON에서 NULL 행이 남는 조건을 각각 대조하세요.";
            case "DATE_INPUT_CONTRACT_CHANGED": case "FRACTION_PRECISION_REQUIRED":
                return "입력 시간 타입과 소수 초 자릿수를 DDL, JDBC 바인딩과 포맷에서 확인하세요. 대상 정밀도가 부족하면 반올림·절삭 없이 원본을 보존하세요.";
            case "INTEGER_VALUE_CONTRACT_REQUIRED": case "EXPRESSION_TYPE_REQUIRED": case "COLUMN_TYPE_RULE_MISSING":
                return "열 정의, 정수 부호와 범위, 중간식의 타입과 반환 타입을 대조하세요. 명시적 CAST로도 값이나 오류 조건이 달라지면 원본을 보존하고 타입 규칙을 검토하세요.";
            case "FUNCTION_QUALIFIER_REQUIRED": case "QUALIFIED_FUNCTION_MAPPING_REQUIRED":
            case "FUNCTION_SIGNATURE_OR_RULE_REQUIRED":
                return "내장 함수와 사용자 함수를 구분하고 소유 스키마·패키지와 오버로드별 인자 순서를 확인하세요. 양쪽 서명과 반환 계약이 일치하면 대응 함수 매핑을 등록하고 호출부를 재분석하세요.";
            case "FUNCTION_OVERFLOW_CONTRACT": case "FUNCTION_RESULT_NULLABILITY_REQUIRED":
                return "함수의 입력 범위와 반환 타입, NULL 입력 시 호출 여부와 오버플로 예외를 확인하세요. 중간값과 수신부의 NULL 처리까지 대조하세요.";
            case "QUERY_GROUP_DECORATION_REQUIRED":
                return "괄호로 묶인 조회의 정렬·행 제한·별칭이 적용되는 범위를 확인하세요. 집합 연산자의 결합 순서를 바꾸지 말고 대조하세요.";
            case "AST_PROJECTION_INCOMPLETE": case "QUERY_BODY_REQUIRED": case "QUERY_CLAUSE_CONTRACT_REQUIRED":
            case "STATEMENT_CONTRACT_REQUIRED": case "SQL_PARSE_INCOMPLETE": case "SQL_TOKEN_EXPECTED":
                return "원본 방언과 클라이언트 구분자를 확인하고 동적 분기별 SELECT 목록과 절이 완전한지 대조하세요. 유효한 구문이 해석되지 않으면 원본을 유지하고 해당 문법 규칙을 검토하세요.";
            default: break;
        }
        if (code.equals("FORMAT_RULE_REQUIRED"))
            return "쿼리 파일의 SQL 영역과 구분자를 확인하고 source.formats에 경로 패턴과 형식을 지정한 뒤 같은 파일을 재분석하세요.";
        if (code.equals("FORMAT_RULE_CONFLICT"))
            return "source.formats에서 이 파일에 동시에 적용되는 패턴을 분리하고 한 규칙만 일치하는지 확인하세요.";
        if (code.equals("GROUP_CONCAT_LIMIT_INVALID"))
            return "원본과 대상의 group_concat_max_len 값을 확인하고 세션 설정의 group-concat-max-len에 실제 바이트 한도를 지정하세요.";
        if (code.equals("PLAN_ENTRY_MISMATCH")) return "현재 분석에서 처음 달라진 항목입니다. 파일 해시, 쿼리 순서, 변경 범위와 참조·진단을 확인한 뒤 convert로 새 계획을 생성하세요.";
        switch (code) {
            case "PATCH_CONFLICT":
                return "편집 범위가 겹치거나 순서가 맞지 않습니다. 원본과 적용 규칙을 확인하고 같은 경로에서 새 계획을 생성하세요.";
            case "PATCH_UNOWNED_CONTENT":
                return "허용된 편집 범위 밖의 내용 또는 원문이 다릅니다. 원본 파일의 해시와 위치를 확인하고 새 계획을 생성하세요.";
            case "PATCH_CANDIDATE_MISMATCH":
                return "편집 계획과 대상 SQL이 다릅니다. 기존 후보를 적용하지 말고 동일한 원본·설정으로 새 계획을 생성하세요.";
            case "PATCH_ROLE_CHANGED":
            case "PATCH_RULE_SCOPE_MISMATCH":
            case "PATCH_LITERAL_RANGE_REQUIRED":
                return "편집 범위의 구문 역할을 확인할 수 없습니다. 해당 위치의 리터럴·주석·바인딩과 규칙을 대조하고 새 계획을 생성하세요.";
            case "SOURCE_CONTRACT_MISMATCH":
            case "VERIFICATION_CONTRACT_MISMATCH":
                if ("SOURCE_PROFILE".equals(subject) || "TARGET_PROFILE".equals(subject)) {
                    String side="SOURCE_PROFILE".equals(subject)?"원본":"대상";
                    return side+" DB의 버전·세션 설정이 분석 당시와 다릅니다. 파일 및 매퍼 설정을 확인하고 "+
                            "동일 설정으로 계획을 다시 생성하세요. 이전 보고서가 있으면 sourceContext와 targetContext를 대조하세요.";
                }
                if ("SHARED_AST".equals(subject))
                    return "원본과 대상이 같은 구문 트리를 참조합니다. 적용을 중단하고 대상 SQL을 별도로 다시 분석하세요. 반복되면 진단 코드와 위치를 전달하세요.";
                return "원본 SQL·바인딩과 분석 계약의 연결을 확인하세요. 다른 변환 방향이나 이전 실행의 후보를 재사용하지 말고 동일 입력으로 계획을 다시 생성하세요.";
            case "CASE_BRANCH_DOMAIN_REQUIRED":
            case "SET_TYPE_PROMOTION_REQUIRED":
                String branches=code.startsWith("CASE_")?"CASE의 모든 THEN과 ELSE":"집합 연산의 같은 순번에 있는 각 열";
                return branches+"의 타입·길이·정밀도·소수 자릿수와 NULL 허용 여부를 양쪽 스키마에서 대조하세요. "+
                        "모든 값을 손실 없이 표현할 수 있는 공통 타입을 확인한 뒤 명시적 CAST를 검토하세요.";
            case "SET_COLUMN_COUNT_MISMATCH":
                return "집합 연산의 양쪽 SELECT를 펼쳐 열 개수와 위치를 대조하세요. 별표가 있으면 열 선언 순서를 포함한 스키마를 제공하고 재분석하세요.";
            case "ORDER_KEY_EXPRESSION_REQUIRED":
            case "WINDOW_ORDER_KEY_REQUIRED":
                return "정렬식의 입력 열과 평가 횟수를 확인하세요. 조회 결과의 정렬은 동일한 타입·값·정렬 규칙을 갖는 출력 별칭을 검토하고 창 함수는 창 안의 입력 열과 순서를 확인하세요.";
            case "ORDER_TYPE_CONTRACT_REQUIRED":
                return "정렬 열의 선언 타입과 비교 규칙을 확인하세요. 문자열은 양쪽 collation과 후행 공백·빈 문자열 처리 근거를 제공하세요.";
            case "ORDER_KEY_POSITION_REQUIRED":
                return "ORDER BY의 열 번호가 1부터 시작하는 실제 출력 순서와 일치하는지 확인하세요. 별표를 사용하면 스키마의 열 선언 순서도 대조하세요.";
            case "ORDER_NULL_RANK_MISMATCH":
            case "ORDER_CONTRACT_CHANGED":
                return "각 정렬 키의 위치와 ASC·DESC, NULL 우선순위, NULL 판정 대상 열을 비교하세요. 동점 행과 페이지 경계에서 반환 순서를 다시 확인하세요.";
            case "SCHEMA_ORDER_KEY_COLLECTION_INCOMPLETE":
                return "스냅샷의 기본키 또는 고유 인덱스 수집이 불완전합니다. 조회 테이블의 키 목록과 열 순서, NULL 허용 여부를 재수집해 keyContracts와 대조하고 창 또는 페이지의 정렬 기준을 재분석하세요.";
            case "WINDOW_TIE_CONTRACT_REQUIRED":
                return "창의 PARTITION BY와 ORDER BY 열을 합쳐 동점 행을 구분할 수 있는지 확인하고 조인 후에도 유일한 키를 제공하세요.";
            case "ROW_LIMIT_ORDER_PROOF_REQUIRED":
                return "ORDER BY가 페이지를 나누기 전의 행을 유일하게 구분하는지 확인하세요. 기본키·UNIQUE·NOT NULL 선언과 조인 중복, 집합 분기 간 키 범위를 대조하고 업무상 동점 처리 기준을 확인한 후 재분석하세요.";
            case "ROW_LIMIT_CONTRACT_CHANGED":
                return "원본과 대상의 시작 위치·행 수·동점 포함 여부와 바인딩 순서를 대조하세요. 첫 페이지와 중간 페이지의 경계 행을 확인하세요.";
            default: break;
        }
        if (code.equals("BIND_CHARACTER_DOMAIN_REQUIRED") && subject.equals("NVARCHAR"))
            return "NVARCHAR 바인딩의 국가 문자셋과 길이 단위, 보조 문자 처리 및 setNString·TypeHandler 계약을 확인하세요. 일반 VARCHAR 길이를 대신 적용할 수 없습니다.";
        if (code.equals("PROJECTION_TYPE_REQUIRED")) {
            switch (subject) {
                case "INTEGER_LITERAL": case "DECIMAL_LITERAL":
                    return "숫자 리터럴의 DB별 반환 타입, 정밀도와 소수 자릿수를 수신 필드와 대조하세요. 기존 계약이 확인되면 해당 열에 명시적 CAST를 검토하고 다시 분석하세요.";
                case "SQL_NULL":
                    return "NULL을 받는 열의 SQL·JDBC 타입과 NULL 허용 여부를 확인한 뒤 해당 타입으로 CAST할 수 있는지 검토하세요.";
                case "COLUMN":
                    return "조회 열과 별칭의 원본 테이블을 확인하고 양쪽 스키마의 타입과 길이를 제공한 뒤 다시 분석하세요.";
                case "BIND":
                    return "출력 파라미터의 바인딩 순서와 JDBC 타입, NULL 처리 및 수신 타입을 확인하고 다시 분석하세요.";
                case "CHARACTER_EXPRESSION":
                    return "문자열 결과의 길이 단위, 문자셋, 고정 길이 공백과 빈 문자열 처리를 대조한 뒤 다시 분석하세요.";
                default:
                    return "출력 식과 각 분기의 반환 타입을 JDBC 수신 계약과 대조하고 누락된 타입 정보를 제공해 다시 분석하세요.";
            }
        }
        if (code.equals("CAST_RANGE_OR_TYPE_REQUIRED")) {
            if ("SCALE".equals(subject))
                return "정수 변환에서 소수부가 손실됩니다. 원본·대상 타입과 소수부 처리 규칙을 확인하세요.";
            if ("RANGE".equals(subject))
                return "정수 변환 가능 범위를 벗어납니다. 부호, 비트 폭과 실제 입력 범위를 확인하세요.";
            return "정수 타입과 범위 근거를 확인하고 컬럼 DDL 또는 바인딩 정보를 지정한 뒤 다시 분석하세요.";
        }
        if (code.startsWith("LOGICAL_"))
            return "PostgreSQL BOOLEAN의 TRUE·FALSE와 SQL Server BIT의 1·0 및 SQL NULL을 대조하세요. 비트 문자열이나 다른 숫자 입력에는 동일한 규칙을 적용할 수 없습니다.";
        if (code.equals("BOUNDED_NUMBER_CONSUMER_REQUIRED"))
            return "MONEY·SMALLMONEY·BIT 반환 타입과 JDBC 수신 계약을 확인하세요. 명시적인 외부 DECIMAL 변환이 필요합니다.";
        if (code.equals("BOUNDED_NUMBER_EXACT_INPUT_REQUIRED"))
            return "중간값이 금액 범위와 소수 4자리 또는 BIT의 0과 1을 벗어나거나 확정되지 않았습니다. 입력과 반올림 정책을 확인하세요.";
        if (code.equals("FLOAT_NONFINITE_CONTRACT_REQUIRED"))
            return "NaN 또는 무한대 입력입니다. 양쪽 DB와 JDBC의 표현 범위, 비교·정렬, 예외 및 반환 동작을 확인하세요. 유한값이나 NULL로 대체하지 않습니다.";
        if (code.equals("FLOAT_SIGNED_ZERO_REQUIRED"))
            return "음의 0을 양쪽 DB와 수신 타입에서 보존할 수 있는지 확인하세요. 부호를 관찰하는 연산과 출력 형식도 함께 검토하세요.";
        if (code.equals("FLOAT_EXACT_INPUT_REQUIRED"))
            return "입력의 이진 표현과 부호 보존을 확인할 수 없습니다. 원본 리터럴, 컬럼·바인딩의 값 범위와 반올림 허용 여부를 확인하세요.";
        if (code.equals("FLOAT_TARGET_DOMAIN_REQUIRED") || code.equals("FLOAT_PRECISION_REQUIRED"))
            return "원본과 대상의 FLOAT 유효 비트 수와 타입 선언을 대조하세요. 정밀도를 임의로 줄이지 않습니다.";
        if (code.equals("DECIMAL_ROUNDING_REQUIRED"))
            return "소수 자릿수를 줄이면 값이 바뀝니다. 원본 계산과 대상 CAST의 scale, 바인딩 자릿수를 대조하고 반올림 정책을 확인한 뒤 다시 분석하세요.";
        if (code.equals("DECIMAL_PRECISION_OVERFLOW"))
            return "정수부가 대상 범위를 초과합니다. 중간 계산과 최종 CAST의 precision에서 scale을 뺀 자릿수 및 대상 컬럼 용량을 대조하세요.";
        if (code.equals("CAST_VALUE_DOMAIN_REQUIRED"))
            return "입력 범위를 확정할 수 없습니다. 컬럼 DDL, 바인딩 타입 및 정밀도와 소수 자릿수를 지정한 뒤 다시 분석하세요.";
        if (code.equals("COMMENT_SHIELD_LINE_LIMIT"))
            return "주석 구분자 변경에 필요한 줄 경계가 4096개를 초과합니다. 비활성 SQL이 실행되지 않도록 주석 범위를 나눈 후 다시 분석하세요.";
        if (executionChanged(code))
            return "원본과 대상의 주석 구분자, 줄 끝, 실행형 주석 버전을 대조하세요. 실행되는 구문과 비활성 구문의 경계가 동일한지 확인하고 다시 분석하세요.";
        if (code.equals("BLOCK_PARAMETER_CONFLICT"))
            return "블록 시작·종료 표식과 사용자 파라미터 구분자가 겹칩니다. 서로 다른 표식을 설정하고 다시 분석하세요.";
        if (code.equals("XML_XINCLUDE_DISABLED"))
            return "XInclude 문서는 외부 파일과 대체 본문을 펼치지 않습니다. 승인된 로컬 XML을 별도 입력으로 지정하고 매퍼 참조를 다시 확인하세요.";
        if (code.equals("XML_UNCLOSED_CDATA")) return "CDATA 시작 위치를 확인하고 ]]>로 닫은 뒤 XML을 다시 분석하세요.";
        if (code.equals("XML_UNCLOSED_COMMENT")) return "XML 주석을 -->로 닫고 비활성 SQL 범위를 확인한 뒤 다시 분석하세요.";
        if (code.equals("XML_UNCLOSED_INSTRUCTION")) return "XML 처리 지시문의 ?> 종료 기호를 확인한 뒤 다시 분석하세요.";
        if (code.equals("XML_UNCLOSED_ATTRIBUTE")) return "표시된 속성의 시작 따옴표와 같은 따옴표로 값을 닫고 다시 분석하세요.";
        if (code.equals("XML_INTERNAL_SUBSET_DISABLED")) return "내부 DTD 선언과 엔티티 참조를 제거한 독립 XML로 다시 분석하세요.";
        if (code.equals("WINDOW_FRAME_PROFILE_REQUIRED")) return "원본·대상 DB 버전에서 해당 윈도 프레임을 지원하는지 확인하세요. RANGE를 ROWS로 바꾸면 동점 행과 집계 범위가 달라질 수 있습니다.";
        if (code.equals("WINDOW_FRAME_BOUND_REQUIRED")) return "프레임 경계의 방향과 양의 정수 오프셋을 확인하세요. 숫자 RANGE는 단일 정렬 열의 고정소수점 폭과 NOT NULL 근거가 필요합니다.";
        if (code.equals("JAVA_RECEIVER_TYPE_REQUIRED"))
            return "SQL을 전달받는 객체의 실제 타입을 확인하세요. Object 선언, 동명 타입, 와일드카드 import만으로는 JDBC·ORM 호출을 확정할 수 없습니다. 명시적인 import 또는 전체 타입 이름으로 재분석하세요.";
        if (code.equals("XML_ENTITY_INVALID")) return "표시된 & 위치에서 문자 참조의 숫자 범위, XML 버전, 세미콜론을 확인하세요.";
        if (code.equals("XML_ENTITY_UNRESOLVED")) return "외부 엔티티를 사용하지 말고 XML 기본 엔티티 또는 숫자 문자 참조를 사용하세요.";
        if (code.equals("XML_STRUCTURE_OR_POLICY")) return "표시된 위치의 XML 요소 짝, 네임스페이스와 외부 참조를 확인하고 다시 분석하세요.";
        if (code.equals("XML_UNCLOSED_TAG")) return "표시된 XML 태그의 종료 기호를 확인한 뒤 다시 분석하세요.";
        if (code.equals("MAPPER_INCOMPLETE_DOCUMENT"))
            return "선언 종료 위치는 확인했지만 XML 전체를 검증하지 못했습니다. 누락된 태그·CDATA 및 외부 참조 정책을 확인하고 매퍼와 호출부를 다시 분석하세요.";
        if (code.equals("SCRIPT_INCOMPLETE_BOUNDARY"))
            return "변경 후보는 보존했습니다. 뒤따르는 미종결 문자열·주석·구분자를 확인한 뒤 전체 SQL 구간을 재분석하세요.";
        if (code.equals("BLOCK_SQL_BOUNDARY_UNCERTAIN") || code.equals("BLOCK_END_REQUIRED"))
            return "표시 위치의 문자열·주석 종료와 블록 종료 표식을 확인하세요. 경계가 확정될 때까지 파일을 보존합니다.";
        if (code.equals("BLOCK_COMMENT_CONFLICT"))
            return "원본과 대상에서 블록 주석의 위치나 내용이 달라집니다. line-comments 범위와 SQL 인용·줄 경계를 확인하세요.";
        if (code.equals("BLOCK_REFERENCE_CONFLICT"))
            return "include-delimiter 앞부분은 두 DB의 예약어·명령·연산자와 구분되는 단어 뒤에 공백을 두세요. 예: USE_PART {id}";
        if (code.equals("BLOCK_REFERENCE_REQUIRED"))
            return "같은 파일에 선언된 조각 ID와 source.formats의 fragment-ids 및 include-delimiter를 확인한 뒤 재분석하세요.";
        if (code.equals("BLOCK_REFERENCE_CYCLE"))
            return "공통 SQL 조각이 자신을 다시 참조합니다. 해당 줄의 참조부터 순환 경로를 해소한 뒤 재분석하세요.";
        if (code.equals("BLOCK_REFERENCE_EDIT_CONFLICT"))
            return "호출별 변경이 다르거나 변경 범위가 조각 경계를 넘었습니다. SQL 조각을 분리하거나 호출별 타입과 바인딩을 통일한 뒤 재분석하세요.";
        if (code.equals("BLOCK_DEPENDENCY_REQUIRED"))
            return "같은 파일의 미해결 블록과 테이블·함수·바인딩·실행 순서를 공유하는지 확인하고 관련 블록을 함께 재분석하세요.";
        if (code.equals("SQL_PARSER_WORKER_LIMIT"))
            return "앞선 문장의 파서가 아직 종료되지 않아 이 문장을 분석하지 못했습니다. 시간 제한을 넘긴 문장을 확인하고 해당 파일을 다시 분석하세요.";
        if (code.equals("SQL_PARSE_TIME_LIMIT"))
            return "SQL 문장의 분석 또는 검증 시간이 한도를 넘었습니다. 구문 경계와 statement-timeout-seconds 설정을 확인하고 해당 문장을 재분석하세요.";
        if (code.equals("JAVA_PATCH_CROSSES_LITERAL"))
            return "수정할 SQL 토큰이 Java 문자열 여러 개 또는 물리적 개행에 걸쳐 있습니다. 해당 토큰을 한 리터럴 안에 두고 다시 분석하세요.";
        if (code.equals("JAVA_UNICODE_TRANSLATION_REQUIRED"))
            return "Java 소스의 유니코드 이스케이프에서 u 뒤의 16진수 네 자리와 연속 역슬래시 개수를 확인한 뒤 다시 분석하세요.";
        if (code.equals("UNBALANCED_PAREN"))
            return "표시 위치에서 여는 괄호와 닫는 괄호의 순서를 확인하세요. PostgreSQL 배열의 대괄호와 함수 괄호는 안쪽부터 닫고, 동적 분기별로 짝을 맞추세요.";
        if (code.equals("PARSE_DEPTH_LIMIT"))
            return "SQL 표현식·블록과 조건부 명령의 중첩을 확인하세요. 문장을 분리하거나 max-parse-depth를 조정한 뒤 같은 입력을 재분석하세요.";
        if (code.equals("PROJECTION_COLUMN_LIMIT"))
            return "하위 조회와 * 확장을 포함한 결과 열 수가 문장 한도 65,536개를 넘었습니다. 필요한 열을 명시하거나 독립 조회를 분리한 뒤 재분석하세요.";
        if (code.equals("TOKEN_LIMIT"))
            return "입력 토큰 한도를 넘었습니다. 메모리에 보관할 수 있는 토큰 수는 JVM 최대 힙에 따라 달라집니다. 문장과 공통 참조의 경계를 유지해 스크립트를 분리하고 전체 입력을 다시 분석하세요.";
        if (code.equals("XML_PLATFORM_POLICY_REQUIRED"))
            return "JDK 기본 XML 처리기에서 외부 참조 차단 설정을 확인할 수 없습니다. 실행 JDK와 StAX 설정을 점검하고 외부 접근 차단을 유지한 채 재분석하세요.";
        if (code.equals("XML_PLATFORM_FACTORY_REQUIRED"))
            return "JDK 기본 XML 처리기를 생성할 수 없습니다. 실행 JDK와 StAX 설정을 확인한 후 재분석하세요.";
        if (code.equals("XML_PARSE_DEPTH_LIMIT"))
            return "XML 요소의 중첩이 깊습니다. 해당 위치의 태그와 max-parse-depth를 확인하고 128단계를 넘는 구조는 분리한 뒤 참조 파일과 함께 재분석하세요.";
        if (code.equals("XML_CONTENT_LIMIT"))
            return "XML 속성·네임스페이스 선언 합계 또는 텍스트 구간이 파일당 200,000개를 넘었습니다. 문서를 분리해 함께 재분석하세요.";
        if (code.equals("XML_QUALIFIER_LIMIT"))
            return "XML 속성과 매퍼 이름에 반복되는 네임스페이스가 누적 한도를 넘었습니다. 참조 관계를 유지해 문서를 분리하고 함께 재분석하세요.";
        if (code.equals("XML_ELEMENT_LIMIT"))
            return "XML 요소가 파일당 100,000개를 넘었습니다. 매퍼 ID와 참조 관계를 유지해 파일을 분리한 뒤 함께 재분석하세요.";
        if (code.equals("JAVA_PARSE_INCOMPLETE"))
            return "표시 위치와 앞 구문의 괄호·문자열·선언을 확인하세요. Java 21까지의 표준 문법으로 분석합니다. 미리 보기 기능이나 이후 버전 문법을 사용하면 해당 구문과 실제 SQL 소비 코드를 분리해 다시 분석하세요.";
        if (code.equals("JAVA_PARSE_DEPTH_LIMIT"))
            return "Java 구문 중첩이 분석 한도를 넘었습니다. 해당 파일의 중첩 표현식과 max-parse-depth 설정을 확인하고 의존 SQL과 함께 재분석하세요.";
        if (code.equals("JAVA_SHARED_USAGE_REQUIRED"))
            return "같은 지역 문자열을 사용하는 모든 호출을 확인하세요. 재할당·외부 전달·미확정 소비자가 있으면 SQL 용도를 분리한 뒤 재분석하세요.";
        if (code.equals("JAVA_SQL_VARIANT_CONFLICT"))
            return "Java 조건식이 공유하는 문자열의 변경 위치 또는 타입 계약이 분기마다 다릅니다. 공통 구간의 별칭·바인딩과 각 분기의 SQL 문맥을 확인하세요.";
        if (code.equals("JAVA_VALUE_FLOW_LIMIT"))
            return "Java 값의 정의와 사용을 추적하는 한도에 도달했습니다. 표시된 변수의 별칭, 중첩 계산과 분기별 대입을 확인하고 같은 SQL을 사용하는 호출부와 함께 재분석하세요.";
        if (code.equals("JAVA_SQL_VARIANT_LIMIT"))
            return "Java SQL 분석 한도를 넘었습니다. 중첩 조건, 경로 수와 전체 길이, 공유 공급자의 호출자 수와 바인딩 수를 확인하세요.";
        if (code.equals("WINDOW_NULL_ORDER_PROFILE_REQUIRED"))
            return "분석 함수의 OVER 안에 있는 ORDER BY에 NULLS FIRST 또는 NULLS LAST를 명시하거나 실제 원본 DB 버전을 지정하세요. 최종 결과 정렬과 윈도 정렬의 기본값을 따로 확인하세요.";
        if (code.equals("JPA_PARAMETER_PROFILE_REQUIRED"))
            return "Native SQL의 파라미터 표기와 JPA 공급자를 확인하세요. 이름과 순번을 섞지 말고 1부터 연속된 번호 또는 대소문자가 일치하는 이름으로 실행 전 모든 분기의 setParameter 호출을 대조하세요.";
        if (code.equals("SPRING_PARAMETER_CONTRACT_REQUIRED"))
            return "SQL 이름을 Map의 put·putAll 또는 MapSqlParameterSource.addValue의 키와 대조하세요. clear 이후와 모든 분기에서 키를 지정하고 SqlParameterValue의 JDBC 타입 및 소수 자릿수를 실제 값과 확인하세요.";
        if (code.equals("JAVA_SHARED_BIND_CONFLICT"))
            return "공통 SQL을 사용하는 호출별 JDBC 바인드 타입·순서와 JPA 파라미터 방식을 확인하고 서로 다른 계약을 분리하세요.";
        if (code.equals("COLUMN_CIVIL_DOMAIN_REQUIRED"))
            return "시간대 없는 날짜·시간 컬럼의 JDBC 타입, 실제 소수 초 정밀도와 civilRange 범위를 대조하세요. 시간대 변환이나 정밀도 손실이 있으면 별도 검토하세요.";
        if (code.equals("DATE_PARSE_SLICE_REQUIRED"))
            return "날짜 표시의 일부만 추출합니다. 연·월·일과 구분자가 보존되는지 추출 시작점과 길이를 확인하세요.";
        if (code.equals("NUMERIC_TEXT_SLICE_REQUIRED"))
            return "부분 문자열의 시작 위치와 길이를 확인하세요. 날짜 구분자·부호·소수점·공백이 남거나 빈 문자열이 되는 경로와 숫자만 남는 경로를 구분하세요.";
        if (code.equals("NUMERIC_TEXT_ROUNDING_OR_RANGE_REQUIRED"))
            return "문자열을 숫자로 읽었을 때 정수부와 소수부가 CAST의 정밀도·소수 자릿수에 들어가는지 확인하세요. 반올림이나 범위 초과가 발생하는 입력은 따로 검토하세요.";
        if (code.equals("NUMERIC_TEXT_VALUE_REQUIRED"))
            return "숫자로 읽을 문자열의 모든 입력에서 부호·공백·그룹 구분자를 확인하세요. MI의 끝 부호와 PR의 꺾쇠는 음수에서 TRIM 후에도 남습니다. 호출별 값 범위와 포맷을 확인한 뒤 재분석하세요.";
        if (code.equals("NUMERIC_TEXT_LOCALE_REQUIRED"))
            return "표시한 소수점과 숫자로 읽는 세션의 소수점이 일치하는지 확인하세요. Oracle에서는 number-format의 소수점과 그룹 구분자 순서를 대조한 뒤 재분석하세요.";
        if (code.startsWith("NUMERIC_TEXT_"))
            return "문자 입력의 숫자 표기, Oracle 소수점 세션 설정과 양쪽 CAST의 정밀도를 대조하세요. 범위를 넘거나 잡문자를 포함하는 값의 오류 처리는 별도로 확인하세요.";
        if (code.equals("FORMAT_MERIDIEM_PROFILE_REQUIRED"))
            return "오전·오후 표시의 언어, 대소문자와 마침표를 확인하세요. MariaDB의 lc_time_names와 Oracle의 날짜 언어에 따라 출력이 달라질 수 있습니다.";
        if (code.equals("FORMAT_MASK_LENGTH_REQUIRED"))
            return "숫자 마스크는 64자, 날짜·시간 표시는 512자 이내인지 확인하세요. Oracle 날짜·시간 표시는 22자 제한도 확인하세요.";
        if (code.equals("FORMAT_BIND_VALUE_REQUIRED"))
            return "포맷 인자의 모든 호출 경로에서 NULL 여부와 실제 문자열 후보를 확인하세요. 변환식 처리 후에도 유효한 포맷이 남는지 확인하고 다시 분석하세요.";
        if (code.startsWith("FORMAT_BIND_"))
            return "같은 위치에 전달되는 문자 포맷과 양쪽 DB의 해석을 확인하세요. 달력·요일·정밀도가 다르면 애플리케이션에서 제공하는 포맷을 검토하세요.";
        if (code.equals("DDL_SCRIPT_SCOPE_REQUIRED"))
            return "세션·트랜잭션 경계 또는 실패한 구문 이후의 객체 상태를 확인하고 해당 시점의 스키마를 지정해 구간별로 다시 분석하세요.";
        if (code.equals("DDL_DROP_GROUP_REQUIRED"))
            return "중복 대상과 의존성을 확인하고 모든 객체가 독립적인 경우에만 양쪽 dropContracts에 같은 independentGroup을 선언하세요.";
        if (code.equals("DDL_DROP_LIST_VERSION_REQUIRED"))
            return "한 문장에서 여러 객체를 삭제할 수 있는지 원본과 대상 버전을 확인하세요. 문장을 나누면 트랜잭션과 오류 범위가 달라질 수 있습니다.";
        if (code.equals("DDL_DROP_GUARD_VERSION_REQUIRED"))
            return "양쪽 DB의 IF EXISTS 지원 버전을 확인하세요. Oracle 19c는 19.28 이상인지 확인하고 실제 패치 버전을 지정하세요.";
        if (code.equals("DDL_DROP_GUARD_CONTRACT_REQUIRED"))
            return "DROP의 IF EXISTS 조건과 양쪽 dropContracts의 ifAbsent 선언이 일치해야 합니다. 객체 부재 알림을 사용하는지 확인하세요.";
        if (code.startsWith("DDL_DROP_") || code.equals("SCHEMA_DROP_CONTRACT_REQUIRED"))
            return "양쪽 스냅샷의 dropContracts, 외래 키와 의존 객체, 실행·복구 조건을 확인하세요. 각 객체에 스키마를 명시하고 DROP 문장을 독립적으로 검토하세요.";
        if (code.equals("DDL_ADD_COLUMN_EFFECT_REQUIRED"))
            return "기존 행에 들어갈 값을 확인하세요. 기본값 없이 NULL을 허용하거나 NOT NULL과 정확한 숫자 상수를 함께 선언한 경우에 기존 행과 새 행의 계약을 대조합니다.";
        if (code.equals("DDL_DEFAULT_ROUNDING_OR_RANGE_REQUIRED"))
            return "기본값이 컬럼의 정밀도·소수 자릿수 또는 정수 범위를 벗어납니다. 반올림 없이 저장되는지 확인하세요.";
        if (code.equals("DDL_ADD_TABLE_SHAPE_CHANGED"))
            return "컬럼 추가 전의 양쪽 테이블 선언에서 기존 컬럼 순서·타입·NULL·기본값·키를 대조하세요. 같은 시점의 DDL을 제공하고 재분석하세요.";
        if (code.equals("DDL_FOREIGN_ACTION_REQUIRED") || code.equals("DDL_CASCADE_PATH_REQUIRED"))
            return "외래 키의 삭제·갱신 동작과 SET NULL 대상의 NULL 허용 여부, 연쇄 경로를 확인한 뒤 재분석하세요.";
        if (code.startsWith("DDL_FOREIGN_"))
            return "양쪽 부모 테이블의 선언을 제공하고 참조 키 순서와 자식 컬럼의 타입·정밀도·허용 범위를 일치시킨 뒤 재분석하세요.";
        if (code.startsWith("DDL_ADD_"))
            return "원본과 대상의 기존 테이블 DDL을 제공하세요. 컬럼 충돌, NULL·기본값 및 PostgreSQL ONLY 적용 범위를 확인한 뒤 다시 분석하세요.";
        if (code.startsWith("DATABASE_ID_PRODUCT_EVIDENCE_"))
            return "애플리케이션의 양쪽 JDBC 제품명을 로컬 스키마 JSON 또는 migration.from-jdbc-product 및 to-jdbc-product에 일치하게 지정하세요.";
        if (code.equals("COLUMN_CHARACTER_DOMAIN_REQUIRED"))
            return "양쪽 columns의 JDBC VARCHAR·COLUMN_SIZE와 UTF-8 길이 단위를 확인하세요. 공백을 보존하고 빈 값이 없으면 characterDomain에 NONEMPTY_PRESERVE_SPACES를, 빈 값과 NULL을 구분하면 EMPTY_DISTINCT_PRESERVE_SPACES를 지정하세요.";
        if (code.equals("TEXT_EMPTY_STRING_SESSION_REQUIRED"))
            return "MariaDB 버전과 실제 sql_mode 전체 값을 확인해 해당 from-session 또는 to-session의 compatibility-mode에 지정하세요.";
        if (code.equals("OBJECT_MAPPING_TABLE_COLLISION"))
            return "두 테이블이 같은 대상으로 해석됩니다. 원본과 대상의 스키마·테이블 매핑과 MySQL·MariaDB의 lower-case-table-names 설정을 대조하고 서로 다른 실제 대상 이름으로 매핑한 뒤 재분석하세요.";
        if (code.equals("SCHEMA_TABLE_CONFLICT") || code.equals("SCHEMA_COLUMN_CONFLICT"))
            return "표시된 DDL과 앞선 선언에서 같은 이름을 찾으세요. 스키마 한정자, 인용 여부와 대소문자 규칙을 확인한 뒤 중복 선언을 정리하고 재분석하세요.";
        if (code.equals("SCHEMA_TEXT_DOMAIN_CONFLICT"))
            return "확정 문자열과 컬럼의 빈 문자열 금지 또는 인쇄 가능 키 제약이 충돌합니다. 끝 공백과 문자 범위를 대조하고 제약의 근거를 수정한 뒤 다시 분석하세요.";
        if (code.equals("TEXT_EMPTY_STRING_DOMAIN_REQUIRED"))
            return "빈 문자열 리터럴의 NULL 해석이 다릅니다. 양쪽 SQL 모드와 빈 값 처리 조건을 확인하세요.";
        if (code.equals("CHARACTER_EMPTY_NULL_CONFLICT"))
            return "빈 문자열과 NULL의 구분이 사라질 수 있습니다. 양쪽 컬럼과 세션의 실제 값 처리 방식을 확인하고 구분을 유지하는 매핑으로 다시 분석하세요.";
        if (code.equals("DIALECT_IDENTIFIER_REQUIRES_QUOTING"))
            return "서버 버전과 예약어 사용 위치를 확인하세요. 물리 이름과 대소문자를 유지하는 방언별 인용 구분자를 적용한 뒤 다시 분석하세요.";
        if (code.equals("JOIN_USING_KEY_CASE_REQUIRED"))
            return "NATURAL JOIN 또는 USING의 양쪽 열 이름이 대소문자만 다른지 확인하세요. 실제 선언과 별칭을 대조하고 필요한 경우 조인 대상 열을 ON에서 명시한 뒤 다시 분석하세요.";
        if (code.equals("JOIN_USING_KEY_DOMAIN_REQUIRED"))
            return "USING에 지정한 열이 양쪽 입력에 존재하는지 확인하고 각 열의 타입과 정밀도, 스케일을 포함한 스키마를 제공하세요.";
        if (code.equals("COLUMN_SCOPE_AMBIGUOUS"))
            return "열 이름이나 테이블 별칭이 여러 참조와 일치합니다. 상관 서브쿼리의 내부·외부 별칭과 매핑 후 이름을 구분하고 USING 키의 소유 관계를 확인한 뒤 다시 분석하세요.";
        if (code.equals("COLUMN_SCOPE_REQUIRED"))
            return "해당 쿼리의 FROM과 외부 쿼리에서 소유자와 테이블을 확인하세요. 별칭을 선언했다면 컬럼 참조에도 같은 별칭을 사용하세요.";
        if (code.equals("SUBQUERY_SCALAR_COLUMN_REQUIRED"))
            return "스칼라 조회와 단일 값 IN 조건은 하위 SELECT에서 한 열을 반환해야 합니다. 별표가 포함되면 스키마에서 실제 열 개수를 확인하세요.";
        if (code.equals("SUBQUERY_TYPE_EVIDENCE_REQUIRED"))
            return "하위 SELECT의 반환 열 타입을 DDL 또는 스키마 스냅샷에서 확인하세요. 계산식과 NULL의 반환 타입·정밀도를 명확히 한 뒤 다시 분석하세요.";
        if (code.equals("IN_QUERY_TYPE_PROMOTION_REQUIRED"))
            return "IN 왼쪽 값과 하위 SELECT의 반환 타입·길이·정밀도 및 암묵 변환 규칙을 대조하세요. 값 손실 없는 공통 비교 타입이 필요합니다.";
        if (code.equals("TEXT_COMPARISON_COLLATION_REQUIRED"))
            return "양쪽 문자열의 정렬 규칙과 대소문자·악센트·후행 공백 비교가 같은지 확인하세요. 차이가 있으면 비교식을 검토하고 재분석하세요.";
        if (code.equals("COMPARISON_NULL_SESSION_REQUIRED"))
            return "SQL Server 버전과 ANSI_NULLS를 확인하세요. 2017 이전에는 해당 방향의 from-session 또는 to-session에 실제 null-mode 값(ON/OFF)을 지정하고 NULL 입력을 재분석하세요.";
        if (code.equals("COMPARISON_TYPE_OR_NULL_REQUIRED"))
            return "비교하는 값의 타입과 NULL 처리, 날짜·시간의 시간대 및 소수 초 정밀도를 확인하세요. 컬럼의 실제 범위를 스냅샷에 등록하고 재분석하세요.";
        if (code.equals("TEXT_DISTINCT_COLLATION_REQUIRED"))
            return "문자열 중복 제거 시 양쪽의 정렬 규칙, 대소문자·악센트와 후행 공백 비교를 확인하세요.";
        if (code.equals("TARGET_SCHEMA_REQUIRED"))
            return "원본에서 확인한 관계를 대상에서 검증할 수 없습니다. --schema-target에 대상 DDL 또는 메타데이터 스냅샷을 지정한 뒤 같은 명령을 다시 실행하세요.";
        if (code.equals("COLUMN_TYPE_OR_ORIGIN_REQUIRED") || code.equals("TARGET_COLUMN_UNRESOLVED")) {
            String option=code.startsWith("TARGET_")?"--schema-target":"--schema-source";
            if ("COLUMN_EXPRESSION".equals(subject))
                return option+"에서 계산 열·생성 열의 식과 타입, NULL 및 의존 컬럼을 확인해 다시 분석하세요.";
            if ("MAPPED_COLUMN".equals(subject))
                return option+"에 매핑 전후 컬럼의 소유 관계와 선언 타입을 제공하고 같은 범위를 다시 분석하세요.";
            if ("MISSING".equals(subject))
                return option+"에 지정한 스키마에서 해당 관계의 컬럼명과 인용 대소문자, 검색 순서를 대조하세요.";
        }
        if (code.equals("ROW_SOURCE_CHANGED") || code.equals("DML_TARGET_RELATION_REQUIRED") ||
                code.equals("DML_UPDATE_MATCH_SCOPE_REQUIRED")) {
            if ("CARDINALITY".equals(subject) || "KEY_MAPPING".equals(subject))
                return "해당 관계의 복합 키 전체와 NULL 허용 여부, 열 매핑을 양쪽 DDL에서 확인하고 조인 행 수를 대조하세요.";
            if ("COLUMN_ORDER".equals(subject))
                return "표시한 열 순번부터 파생 테이블과 CTE의 반환 열 순서·이름을 확인하고 와일드카드 범위를 대조하세요.";
            if ("CORRELATION".equals(subject) || "SOURCE_QUERY".equals(subject))
                return "해당 하위 쿼리의 외부 스코프 및 LATERAL·APPLY 참조 관계가 같은 행을 읽는지 확인하세요.";
            if ("IDENTITY".equals(subject) || "ALIAS".equals(subject))
                return "스키마·테이블 매핑과 별칭의 유효 범위, 인용 식별자의 대소문자를 확인하고 재분석하세요.";
        }
        if (code.equals("TARGET_RELATION_UNRESOLVED") || code.equals("TARGET_COLUMN_UNRESOLVED"))
            return "대상 스키마에서 테이블과 컬럼의 소유자·검색 순서·인용 이름·객체 매핑 및 타입 정보를 대조하고 --schema-target을 갱신한 뒤 재분석하세요.";
        if (code.equals("RESULT_CONTRACT_CHANGED")) {
            switch (subject) {
                case "SCALAR_CARDINALITY": return "스칼라 하위 조회의 상관 조건, 키와 중복, 행 제한을 대조하세요. 빈 결과의 NULL과 다중 행 오류를 구분하고 임의로 한 행만 선택하지 마세요.";
                case "NULLABILITY": return "표시한 열의 NOT NULL 선언과 외부 조인, CASE 분기, 빈 문자열의 NULL 처리 및 Java 수신 타입을 대조하세요.";
                case "LABEL": return "반환 열 순번과 별칭의 인용·대소문자, resultMap 및 JDBC의 열 이름 참조를 대조하세요.";
                case "NUMERIC_DOMAIN": return "반환 숫자의 범위와 부호, 소수 자릿수 및 중간 연산 정밀도를 양쪽 스키마에서 확인하세요.";
                case "TEMPORAL_DOMAIN": return "반환 날짜·시간의 유효 범위와 시간대, 소수 초 자릿수 및 평가 시점을 확인하세요.";
                case "COLLATION": case "TEXT_DOMAIN": return "문자 길이 단위와 정렬 규칙, 빈 문자열 및 후행 공백 처리 근거를 확인하세요.";
                case "BINARY_DOMAIN": return "반환 바이트 수, 고정 길이 패딩 및 인코딩을 확인하세요.";
                case "TYPE": return "표시한 열의 양쪽 SQL 타입·길이·정밀도와 JDBC·Java 수신 타입을 대조하고 양쪽 DDL을 보완하세요.";
                default: return "원본과 대상의 반환 순서·이름·타입·정밀도·NULL 허용 여부와 표현식의 값 범위를 확인한 뒤 스키마와 매핑을 보완하고 재분석하세요.";
            }
        }
        if (code.startsWith("LATERAL_JOIN_"))
            return "오른쪽 쿼리가 참조하는 왼쪽 행과 외부 조인의 NULL 확장을 대조하세요. 사용 중인 서버 버전과 LATERAL·APPLY 지원 여부, ON 조건의 적용 범위를 확인하세요.";
        if (code.equals("REFERENCE_DEPENDENCY_BLOCKED")) {
            if (subject.equals("IDENTITY_ALLOCATION"))
                return "연결된 INSERT의 누적 할당 건수, 다음 키와 증감 폭, 키 수신 타입을 확인하고 발급 순서대로 함께 재분석하세요.";
            if (subject.equals("SEQUENCE_SESSION"))
                return "같은 연결의 시퀀스 발급과 현재값 조회가 함께 보호됩니다. 선행 발급 실패와 세션 경계를 확인한 후 함께 재분석하세요.";
            if (subject.equals("TRANSACTION_SCOPE"))
                return "같은 트랜잭션 범위에서 실패한 문장의 진단과 커밋·롤백 경계를 확인한 후 스크립트를 다시 분석하세요.";
        }
        if (code.equals("REFERENCE_INPUT_CONFLICT"))
            return "같은 호출의 파라미터에 값 출처가 중복됩니다. 매퍼 인자 별칭과 DTO 속성, Map 키를 확인하고 호출부와 매퍼를 함께 재분석하세요.";
        if (code.equals("REFERENCE_MAPPER_METHOD_REQUIRED"))
            return "getMapper로 만든 프록시 인터페이스의 실제 메서드 선언과 오버로드, 매퍼 namespace 및 @Param 이름을 같은 작업 또는 참조 범위에서 확인하세요.";
        if (code.startsWith("EXECUTABLE_COMMENT_"))
            return "원본과 대상의 서버 제품·버전과 주석 실행 조건을 대조하세요. 본문에 파라미터·구분자가 있으면 클라이언트와 JDBC가 보내는 SQL을 확인한 뒤 재분석하세요.";
        if (code.startsWith("HINT_TARGET_") && "TABLE_HINT".equals(subject))
            return "테이블 힌트의 잠금 범위·격리 수준과 대기 동작을 대상 서버에서 대조하세요. 잠금이나 조회 행이 달라질 수 있으면 원문을 유지하세요.";
        if (code.startsWith("HINT_TARGET_") && "INDEX_HINT".equals(subject))
            return "대상 테이블의 인덱스 구성과 접근 경로를 확인하고 실행계획과 처리 시간을 대조하세요. 인덱스 힌트를 임의로 제거하지 마세요.";
        if (code.startsWith("HINT_TARGET_") && "LINE_HINT".equals(subject))
            return "한 줄 힌트가 적용되는 쿼리 블록과 줄 끝을 확인하세요. 클라이언트 전처리 후에도 뒤의 SQL이 실행되며 대상 실행계획이 같은지 대조하세요.";
        if (code.startsWith("HINT_TARGET_"))
            return "힌트가 적용되는 쿼리 블록과 대상 서버에서 대응되는 실행계획·잠금 동작을 확인하세요. 근거가 없으면 원래 힌트를 보존하세요.";
        if (code.equals("WINDOW_SERVER_PROFILE_REQUIRED"))
            return "원본과 대상 서버 버전을 지정하고 순위·값·집계 함수별 윈도 구문 조건을 확인한 뒤 다시 분석하세요.";
        if (code.equals("WINDOW_RESULT_TYPE_REQUIRED"))
            return "윈도 함수의 반환 타입과 CAST 범위를 확인하세요. 순위는 파티션 최대 행 수, 값 함수는 입력과 기본값의 길이·정밀도를 모두 수용해야 합니다.";
        if (code.equals("WINDOW_PARTITION_KEY_REQUIRED"))
            return "PARTITION BY 열의 타입과 비교 규칙을 확인하세요. 명시적 이진 정렬은 직접 참조한 열의 PRINTABLE_ASCII_KEY 및 문자셋 근거를 양쪽에 제공한 뒤 파티션별 행 수를 대조하세요.";
        if (code.equals("WINDOW_DEFAULT_DOMAIN_REQUIRED"))
            return "LAG·LEAD가 파티션 경계를 넘는 경우와 실제 행의 값이 NULL인 경우를 구분하세요. 기본값과 입력 열의 타입·길이·정밀도를 맞춘 뒤 재분석하세요.";
        if (code.equals("WINDOW_DEFAULT_SYNTAX_UNAVAILABLE"))
            return "대상 버전의 LAG·LEAD 기본값 인자 지원 여부를 확인하세요. COALESCE는 실제 행의 NULL도 바꾸므로 경계 밖 행만 구분하는 대체식을 검토하세요.";
        if (code.equals("WINDOW_OFFSET_REQUIRED"))
            return "이전·다음 행까지의 거리와 인자 타입을 확인하세요. 대상에서 허용하는 상수 범위와 바인딩 제약을 대조한 뒤 재분석하세요.";
        if (code.equals("WINDOW_FUNCTION_IDENTITY_REQUIRED"))
            return "스키마와 함수 이름, 인자 수를 대조해 내장 윈도 함수와 사용자 정의 함수를 구분하세요. 호출 대상이 확정된 뒤 다시 분석하세요.";
        if (code.startsWith("WINDOW_"))
            return "파티션 내 순서를 유일하게 만드는 키와 NULL 정렬을 확인하세요. 오프셋과 기본값, ROWS·RANGE 경계 및 대상 서버의 반환 타입을 대조하고 재분석하세요.";
        if (code.startsWith("JOIN_USING_"))
            return "양쪽 조인의 공통 컬럼과 타입, NULL 확장 및 반환 컬럼 목록을 확인하세요. 공통 컬럼을 사용하거나 별표가 있으면 대상이 같은 열 순서와 값을 반환하는지 확인하세요.";
        if (code.equals("MIXED_JOIN_PRECEDENCE_REQUIRED"))
            return "쉼표 조인과 명시 JOIN이 섞인 범위를 확인하세요. 원래 조인 결합 순서를 확인해 한 방식으로 표현한 뒤 재분석하세요.";
        if (code.equals("NULL_CHOICE_VERSION_REQUIRED"))
            return "GREATEST와 LEAST의 원본 및 대상 DB 버전을 확인하세요. SQL Server에서는 2022 이상이 필요합니다.";
        if (code.equals("FUNCTION_EVALUATION_CONTRACT_CHANGED") || code.equals("NULL_CHOICE_EVALUATION_CHANGED") ||
                code.equals("SEQUENCE_EVALUATION_CONTRACT_CHANGED"))
            return "변환 전후 호출 횟수와 순서, 함수 오버로드, 인자 타입과 값, 시퀀스 참조 대상을 대조한 뒤 재분석하세요.";
        if (code.equals("NULL_CHOICE_FRACTION_REQUIRED"))
            return "COALESCE 각 인자의 소수 초 정밀도와 입력 범위를 대조하세요. 모든 인자를 원래 값이 손실되지 않는 동일한 정밀도로 명시하고 최종 CAST도 확인하세요.";
        if (code.startsWith("NULL_CHOICE_"))
            return "NULL 대체·비교 함수의 인자 순서와 NULL 전파 방식, 반환 CAST 타입, 숫자 폭, SQL NULL을 확인하세요. 동일 인자의 반복 평가가 값이나 부작용을 바꾸는지도 대조하세요.";
        if (code.equals("DDL_INDEX_UNIQUE_EVIDENCE_REQUIRED"))
            return "양쪽 indexContracts.uniqueKeys에 실제 인덱스 이름과 키 컬럼을 선언 순서대로 기록하고 중복 데이터와 NULL 처리 조건을 확인하세요.";
        if (code.equals("DDL_INDEX_FILTER_EVIDENCE_REQUIRED"))
            return "양쪽 indexContracts.notNullFilters와 WHERE의 IS NOT NULL 대상이 동일한 키 컬럼인지 확인하세요. SQL Server의 인덱스 생성 및 유지에 필요한 SET 옵션도 확인하세요.";
        if (code.startsWith("DDL_INDEX_"))
            return "기본 테이블과 인덱스의 스키마, 이름 충돌, 키 순서·정렬 방향과 각 컬럼의 타입을 확인하세요. 오프라인 B-tree 생성 환경은 스키마 스냅샷의 indexContracts에서 등록합니다.";
        if (code.equals("LEGACY_JOIN_SCOPE_REQUIRED") || code.equals("LEGACY_JOIN_TRIVIA_REQUIRED"))
            return "외부 조인 (+) 표시가 가리키는 테이블 별칭과 조건을 확인하세요. 조인 조건과 후속 필터를 구분하고 표시 내부의 주석을 검토하세요.";
        if (code.equals("SCHEMA_CONDITIONAL_TABLE_REQUIRED") && subject.endsWith("_DEPENDENCY"))
            return "선행 IF NOT EXISTS 테이블의 실제 구조가 필요합니다. 확정 DDL로 교체한 뒤 이 선언과 참조 SQL을 함께 다시 분석하세요.";
        if (code.equals("SCHEMA_CONDITIONAL_TABLE_REQUIRED"))
            return "IF NOT EXISTS로 건너뛴 테이블은 선언과 구조가 다를 수 있습니다. 실제 테이블의 확정 DDL 또는 스키마 스냅샷을 제공하고 다시 분석하세요.";
        if (code.equals("SCHEMA_VIEW_DEFINITION_REQUIRED") || code.equals("SCHEMA_SEARCH_PATH_SHADOWED"))
            return "먼저 선택되는 객체의 정의와 출력 컬럼을 확인하세요. 다른 테이블을 의도했다면 스키마를 명시하고 양쪽 검색 경로를 대조한 뒤 재분석하세요.";
        if (code.equals("SCHEMA_SEARCH_PATH_CONFLICT"))
            return "relationSearchPath.schemas의 대소문자·중복과 검색 경로 밖의 명시적 참조까지 포함해 tables의 카탈로그와 스키마를 대조하세요. MySQL·MariaDB 외에는 한 데이터베이스의 자료만 제공하세요.";
        if (code.equals("SCHEMA_SEARCH_PATH_REQUIRED"))
            return "relationSearchPath에 complete=true와 실제 검색 순서의 schemas 배열을 설정하고 각 테이블의 스키마 이름을 확인하세요.";
        if (code.equals("CHARACTER_KEY_TYPE_REQUIRED"))
            return "characterDomain의 문자 키 조건과 실제 VARCHAR 타입, COLUMN_SIZE 및 문자 폭 설정을 대조하세요.";
        if (code.equals("FUNCTION_PACKAGE_OWNERSHIP_REQUIRED"))
            return "스키마·패키지·함수의 실제 소유 관계를 확인한 뒤 routineContracts의 packageName과 FUNCTION_CAT을 대조하세요.";
        if (code.equals("DDL_KEY_COLUMN_REQUIRED"))
            return "키를 구성하는 컬럼이 테이블에 한 번씩 선언되어 있는지 확인하세요. 인용 부호와 대소문자, 누락 및 중복을 확인하고 DDL과 참조 SQL을 재분석하세요.";
        if (code.equals("SCHEMA_REFERENCE_OWNER_REQUIRED"))
            return "외래 키의 소유자를 확정할 수 없습니다. foreignKeys의 FKTABLE_SCHEM·PKTABLE_SCHEM과 테이블의 TABLE_SCHEM 및 카탈로그를 확인하고 다시 분석하세요.";
        if (code.equals("SCHEMA_WRITE_KEY_CONTRACT_REQUIRED"))
            return "테이블의 기본 키 또는 고유 인덱스를 키 계약과 연결하지 못했습니다. 양쪽 스냅샷의 primaryKeys·uniqueIndexes와 keyContracts에서 TABLE_CAT·TABLE_SCHEM·이름·열 순서·즉시 유일성을 대조하고 다시 분석하세요.";
        if (code.equals("SCHEMA_WRITE_KEY_COLLECTION_INCOMPLETE"))
            return "행을 저장할 때 고유성 위반 조건을 확인할 수 없습니다. 양쪽 스냅샷의 incomplete에서 기본 키·고유 인덱스 수집 오류를 해결한 후 다시 분석하세요.";
        if (code.equals("SCHEMA_REFERENCE_COLLECTION_INCOMPLETE"))
            return "스냅샷의 incomplete 항목에서 참조하거나 참조받는 외래 키 수집 오류를 확인하세요. 양쪽 키와 변경 규칙이 확인된 스냅샷을 지정해 다시 분석하세요.";
        if (code.equals("SCHEMA_FUNCTION_COLLECTION_INCOMPLETE") || code.equals("SCHEMA_PROCEDURE_COLLECTION_INCOMPLETE"))
            return "스냅샷의 incomplete 항목을 확인하세요. 함수 또는 프로시저의 전체 오버로드와 인자 계약을 확인할 수 있는 스냅샷으로 다시 분석하세요.";
        if (code.equals("SCHEMA_DEFAULT_EVIDENCE_CONFLICT"))
            return "HAS_COLUMN_DEFAULT의 참·거짓 표시와 COLUMN_DEF가 일치하는지 확인하세요. 기본값을 생략한 스냅샷이라면 수집된 기본값 유무와 열별 기본값 계약을 대조하세요.";
        if (code.equals("SCHEMA_INTEGER_FIELD_INVALID"))
            return "메타데이터의 순번, 길이, 정밀도, 스케일과 JDBC 타입 코드가 허용 범위의 십진 정수인지 확인한 뒤 스냅샷을 다시 생성하세요.";
        if (code.equals("SCHEMA_UNIQUE_KEY_CONTRACT_REQUIRED"))
            return "keyContracts의 INDEX_NAME과 전체 columns 순서를 uniqueIndexes의 ORDINAL_POSITION과 대조하세요. 고유성, 필터 부재 및 NULL 정책을 확인한 뒤 다시 분석하세요.";
        if (code.equals("SCHEMA_TEXT_DEFAULT_RANGE_REQUIRED"))
            return "문자열 기본값의 빈 문자열 처리, 인코딩과 길이 단위를 열의 선언 및 값 범위와 대조하세요.";
        if (code.equals("SCHEMA_ANALYSIS_INTERNAL_FAILURE"))
            return "스키마 분석 중 내부 오류가 발생해 적용을 차단했습니다. 진단 코드와 오류 그룹으로 원인을 확인한 후 같은 스키마와 프로필로 다시 분석하세요.";
        if (code.startsWith("SCHEMA_PRIMARY_KEY_"))
            return "스키마 스냅샷의 기본키 이름, 컬럼 순서, NULL 허용 여부와 현재 세션의 유일성 보장을 확인하세요.";
        if (code.equals("SCHEMA_TYPE_DIMENSION_CONFLICT"))
            return "TYPE_NAME에 포함된 길이·정밀도·소수 자릿수와 열의 COLUMN_SIZE·DECIMAL_DIGITS 또는 함수의 PRECISION·SCALE을 대조하세요. 시간 타입의 표시 폭은 소수 초 정밀도가 아닙니다.";
        if (code.equals("SCHEMA_CIVIL_DOMAIN_CONFLICT"))
            return "civilRange의 열이 시간대 없는 날짜·시간인지 확인하고 TYPE_NAME, DATA_TYPE, DECIMAL_DIGITS를 원본 선언과 대조하세요.";
        if (code.equals("SCHEMA_CHARACTER_DOMAIN_CONFLICT"))
            return "characterDomain의 허용값을 확인하고 JDBC VARCHAR 타입과 COLUMN_SIZE, DB의 빈 문자열 처리 방식을 대조하세요.";
        if (code.equals("SCHEMA_COLUMN_CATALOG_CONFLICT"))
            return "스키마 JSON의 tables와 columns에서 TABLE_CAT, TABLE_SCHEM, TABLE_NAME이 같은 객체를 가리키는지 확인하고 다시 분석하세요.";
        if (code.equals("SCHEMA_IDENTIFIER_REQUIRED"))
            return "스키마 JSON에서 카탈로그·스키마·객체 이름의 문자열 타입과 필수 열 이름을 확인하세요. NUL 문자는 사용할 수 없습니다.";
        if (code.equals("SCHEMA_RELATION_KIND_CONFLICT"))
            return "같은 소유자와 이름에 여러 객체가 등록되어 있습니다. 카탈로그·스키마·객체 종류와 임시 객체 범위를 확인한 뒤 스냅샷을 다시 작성하세요.";
        if (code.equals("SYNONYM_TARGET_CONTRACT_REQUIRED"))
            return "동의어의 소유자, 공개 범위, 실제 참조 객체와 접근 권한을 확인하세요. 대상 환경에서 같은 객체를 가리키도록 매핑한 후 재분석하세요.";
        if (code.equals("PARTITION_SELECTION_CONTRACT_REQUIRED"))
            return "원본과 대상의 파티션 키, 경계값, NULL 배치 및 선택되는 행 범위를 대조하세요. 명시적 파티션 지정을 제거하면 조회·변경 대상이 달라질 수 있습니다.";
        if (code.equals("RELATION_HISTORY_CONTRACT_REQUIRED"))
            return "조회 기준 시각 또는 SCN, 이력 보존 기간, 시점 경계와 대상 이력 테이블을 확인하세요. 현재 데이터 조회로 대체하지 말고 동등한 이력 조회를 지정해 재분석하세요.";
        if (code.equals("SINGLE_ROW_RELATION_PROFILE_REQUIRED"))
            return "단일 행 조회의 원본·대상 버전을 확인하고 --from-version과 --to-version에 실제 버전을 지정해 다시 분석하세요. Tibero의 SYS.DUAL은 지원 프로필을 확인해야 합니다.";
        if (code.equals("SINGLE_ROW_RELATION_CONTRACT_REQUIRED"))
            return "SYS.DUAL에 별칭, 조인 또는 인용이 사용되었습니다. 참조 컬럼과 행 수가 보존되는지 확인하고 실제 관계의 스키마 근거를 제공하세요.";
        if (code.equals("SINGLE_ROW_RELATION_TRIVIA_REQUIRED"))
            return "단일 행 조회의 FROM 구간에 주석이나 개행이 있습니다. 주석의 위치와 실행 범위를 유지해 수동으로 조정한 뒤 다시 분석하세요.";
        if (code.equals("REMOTE_RELATION_CONTRACT_REQUIRED"))
            return "DB 링크나 연결 서버의 실제 대상 객체, 접근 권한과 트랜잭션 범위를 대조하세요. 승인된 대상 객체의 매핑을 확인한 뒤 재분석하세요.";
        if (code.equals("TEMPORARY_RELATION_SCOPE_REQUIRED"))
            return "임시 객체의 생성·참조·삭제 순서와 세션 공유 여부, 커밋 시 행 유지 조건을 확인하고 같은 연결에서 실행되는 SQL을 함께 재분석하세요.";
        if (code.equals("QUERY_OUTPUT_STORAGE_CONTRACT_REQUIRED"))
            return "조회 결과가 저장되는 테이블·변수·파일을 확인하세요. 생성 여부, 덮어쓰기, 반환 행 및 저장 타입을 대조하고 저장 구문을 조정한 뒤 재분석하세요.";
        if (code.equals("RELATION_SAMPLING_CONTRACT_REQUIRED"))
            return "행 또는 블록 단위, 표본 크기와 비율, 난수 시드의 적용 범위를 대조하세요. 대상의 표본 추출 방식을 확인한 뒤 재분석하세요.";
        if (code.equals("DDL_NUMERIC_FINITE_DOMAIN_REQUIRED"))
            return "PostgreSQL 숫자 컬럼의 NaN 허용 여부와 CHECK 제약을 확인하세요. 유한 값만 허용한다는 근거가 있는 DDL을 제공하고 재분석하세요.";
        if (code.equals("DDL_COMMENT_STORAGE_REQUIRED"))
            return "대상 객체 종류와 주석 저장 방식을 확인하세요. SQL Server에서는 확장 속성의 유무를, MySQL과 MariaDB의 컬럼에서는 전체 컬럼 선언을 확인하세요.";
        if (code.equals("DDL_COMMENT_LITERAL_REQUIRED"))
            return "주석 문자열의 문자셋과 길이, 빈 문자열의 삭제 의미, 이스케이프 및 스토리지 엔진 옵션을 확인하세요.";
        if (code.equals("FORMAT_TIMESTAMP_VALUE_REQUIRED"))
            return "날짜 값이 확정되지 않았습니다. 원본 시각과 정밀도, 바인딩 범위를 확인하세요.";
        if (code.equals("TIMESTAMP_PRECISION_LOSS"))
            return "원본 날짜·시간 값의 소수 초 자릿수와 선언 정밀도, 대상 타입의 최대 정밀도를 대조하세요. 정밀도 변경은 호출자 반환 계약과 함께 검토하세요.";
        if (code.startsWith("TIMESTAMP_") || code.startsWith("TEMPORAL_") || code.equals("DATE_TYPE_CONTRACT_REQUIRED") ||
                code.equals("TIME_TYPE_CONTRACT_REQUIRED"))
            return "SQL과 실제 반환 타입에서 시간대 유무, 명시 정밀도, ISO 날짜·시간 값, 주석의 위치를 확인하세요.";
        if (code.equals("POWER_NONZERO_BASE_REQUIRED"))
            return "지수가 0 이하이면 밑이 0인 경우의 오류와 반환값이 달라질 수 있습니다. 각 분기에서 0을 배제하는 범위 또는 제약을 확인하세요.";
        if (code.equals("POWER_RECIPROCAL_REQUIRED"))
            return "음수 지수는 밑과 역수 거듭제곱이 모두 2의 정수 거듭제곱 범위 안에서 정확해야 합니다. 입력별 값과 양쪽 중간 타입의 소수 자릿수를 확인하세요.";
        if (code.startsWith("POWER_"))
            return "거듭제곱의 밑과 지수, 부동소수점 사용 여부, 중간 계산과 최종 CAST의 정밀도 및 소수 자릿수를 대조하세요.";
        if (code.equals("ROUNDING_BIND_SCALE_REQUIRED"))
            return "반올림·절삭 자릿수에는 NULL이 아닌 단일 INTEGER 값(-38~38)이 필요합니다. 모든 호출부의 setInt 값과 바인딩 순서를 확인하고 재분석하세요.";
        if (code.startsWith("ROUNDING_"))
            return "고정소수점 입력 타입, 반올림 자릿수, 음수의 경계값 및 중간 결과의 범위를 확인하세요. 호출자 반환 타입과 양쪽 DB의 오버플로 동작을 대조하세요.";
        if (code.equals("DIVISION_INTEGER_SEMANTICS_REQUIRED"))
            return "정수 몫과 소수 몫 중 의도한 연산을 확인하세요. 양쪽 피연산자의 부호와 폭을 명시하고 / 및 DIV의 의미를 대조하세요.";
        if (code.equals("DIVISOR_NONZERO_REQUIRED")) {
            switch (subject) {
                case "ROW_ZERO": return "분석한 입력 행에 제수가 0인 경우가 있습니다. 해당 행의 연산 조건과 양쪽 DB의 오류·NULL 동작을 확인하세요.";
                case "ZERO_DOMAIN": return "제수의 가능한 분기 중 0으로 평가되는 식이 있습니다. 해당 분기와 원래 오류 처리 계약을 대조하세요.";
                case "RANGE_UNKNOWN": case "NULLABILITY_UNKNOWN":
                    return "제수의 값 범위나 NULL 허용 여부를 확인할 수 없습니다. 열 제약과 호출자별 바인딩 정보를 보완해 재분석하세요.";
                default: return "제수에 0이 포함되는지 확인하세요. 분기별 입력값과 제약 조건, 0으로 나눌 때 오류와 NULL 반환의 차이를 대조하세요.";
            }
        }
        if (code.equals("DIVISION_INTERMEDIATE_DOMAIN_REQUIRED") && subject.equals("MIN_OVER_NEGATIVE_ONE"))
            return "최솟값을 -1로 나누면 외부 CAST 전에 정수 몫이 범위를 벗어날 수 있습니다. 나머지 연산도 중간 몫의 타입과 두 입력이 동시에 가능한지 대조하세요.";
        if (code.startsWith("DIVISION_"))
            return "양쪽 피연산자의 정수 또는 고정소수점 타입과 제수가 0이 아닌 근거를 확인하세요. DB의 나눗셈 중간 정밀도 및 오류 동작을 대조하세요.";
        if (code.equals("ORDER_UNIQUENESS_CHANGED"))
            return "원본과 대상의 정렬 열에 적용되는 UNIQUE 제약, NULL 허용 여부와 조인 후 중복 가능성을 대조하세요. 양쪽 스키마 정보를 보완한 뒤 다시 검증하세요.";
        if (code.equals("QUERY_CARDINALITY_CHANGED") &&
                ("TARGET_KEY_REQUIRED".equals(subject) || "SOURCE_KEY_REQUIRED".equals(subject))) {
            String side="TARGET_KEY_REQUIRED".equals(subject)?"대상":"원본";
            return side+"에서 결과 행의 유일성이 확인되지 않습니다. 양쪽의 키 열, NULL 허용 여부, 조인 중복과 투영 열을 대조하세요. "+
                    "PostgreSQL은 부모 테이블 DDL만으로 상속 행까지 유일하다고 판단하지 않습니다. "+
                    "실제 조회 범위와 즉시 유일성을 확인한 로컬 스냅샷의 keyContracts를 제공하고 다시 분석하세요.";
        }
        if (code.equals("QUERY_CARDINALITY_CHANGED"))
            return "원본과 대상의 빈 집합, 필터, 집계, 중복 처리와 행 제한을 대조하세요. 스칼라 하위 쿼리의 다중 행 오류도 확인하세요.";
        if (code.equals("AGGREGATE_FILTER_PROFILE_REQUIRED"))
            return "원본 PostgreSQL의 FILTER 절은 9.4 이상에서 지원합니다. 실제 서버의 부 버전까지 지정하고 다시 분석하세요.";
        if (code.equals("AGGREGATE_FILTER_INPUT_REQUIRED"))
            return "FILTER 앞 집계 인자의 바인딩 순서와 평가 시점을 확인하세요. 인자와 조건을 분리할 수 있으면 파생 테이블로 옮겨 재분석하세요.";
        if (code.equals("AGGREGATE_AVERAGE_DIVISIBILITY_REQUIRED"))
            return "AVG의 분모는 NULL을 제외한 입력 개수입니다. DISTINCT 적용 후 가능한 각 개수에서 평균의 소수부가 보존되는지 입력 타입과 반환 scale을 대조하세요.";
        if (code.equals("AGGREGATE_COUNT_OVERFLOW_PROFILE_REQUIRED"))
            return "SQL Server에서 COUNT의 정수 범위를 넘을 수 있습니다. 최대 건수와 COUNT_BIG의 반환 타입, Java 수신 타입을 함께 검토하세요.";
        if (code.equals("AGGREGATE_INPUT_BOUND_REQUIRED"))
            return "그룹 또는 윈도에 들어오는 행 수의 상한이 필요합니다. 키 제약과 조인 중복, 프레임 범위 및 DISTINCT 입력 도메인을 확인하세요.";
        if (code.equals("AGGREGATE_INTERMEDIATE_RANGE_REQUIRED"))
            return "최종 CAST 전 누적 합이 중간 타입 범위를 벗어날 수 있습니다. 양쪽 DB의 누적 정밀도와 입력 타입, 그룹별 최대 행 수를 대조하세요.";
        if (code.equals("AGGREGATE_EXPLICIT_RESULT_REQUIRED"))
            return "SUM·AVG의 반환 타입과 소비 코드가 요구하는 정밀도·소수 자릿수를 확인하세요. 반환 계약을 보존하는 명시적 CAST가 가능한지 검토한 뒤 재분석하세요.";
        if (code.equals("AGGREGATE_EXACT_INPUT_REQUIRED"))
            return "집계 인자의 실제 SQL 타입과 JDBC 바인딩을 확인하세요. 부호 있는 정수 또는 고정소수점으로 손실 없이 표현되는지와 집계 전 변환의 반올림 여부를 대조하세요.";
        if (code.equals("AGGREGATE_RESULT_DOMAIN_REQUIRED"))
            return "그룹별 결과의 최솟값·최댓값과 반환 열의 정밀도·소수 자릿수를 대조하세요. 반환 폭을 바꾸기 전 JDBC 수신 타입과 매퍼 선언도 확인하세요.";
        if (code.equals("AGGREGATE_FILTER_TRIVIA_REQUIRED"))
            return "집계 닫는 괄호에서 FILTER 조건까지의 주석과 개행을 확인하세요. CASE로 옮긴 조건과 집계 인자의 실행 범위가 유지되는지 대조하세요.";
        if (code.startsWith("AGGREGATE_"))
            return "그룹에 들어갈 수 있는 최대 행 수, 입력 타입과 NULL, DISTINCT 적용 및 최종 반환 정밀도를 대조하세요.";
        if (code.equals("IN_SUBQUERY_LIMIT_UNAVAILABLE"))
            return "MySQL·MariaDB의 IN 또는 NOT IN 하위 쿼리에서 LIMIT 사용 여부를 확인하세요. 외부 행 참조가 없다면 정렬과 행 제한을 파생 테이블로 분리하고 NULL·중복·정렬 결과를 대조한 뒤 재분석하세요.";
        if (code.equals("AST_EXPRESSION_INCOMPLETE"))
            return "해당 위치의 함수 이름, 스키마 구분자, 인자와 동적 SQL 분기에서 누락된 표현식을 확인하고 재분석하세요.";
        if (code.equals("GROUPING_ORDER_PROFILE_REQUIRED"))
            return "그룹 키의 반환 열과 NULL 위치를 확인하세요. MariaDB의 기본 그룹 순서가 필요하면 키별 정렬을 명시하고, 순서가 불필요하면 지원 버전에서 ORDER BY NULL을 사용하세요. MySQL 5.7은 정렬 여부를 명시해야 합니다.";
        if (code.startsWith("GROUPING_"))
            return "집계 키와 소계의 NULL, 그룹 중복, 명시 정렬, 대상 서버 버전을 확인하세요. 보고서의 위치에서 집계 구문 주변 주석도 대조하세요.";
        if (code.equals("CTE_CASE_RESOLUTION_REQUIRED"))
            return "CTE와 참조 이름이 대소문자로만 구분됩니다. CTE 참조의 철자를 선언과 맞추거나 물리 테이블에 스키마를 명시하고 재분석하세요.";
        if (code.equals("CTE_NAME_CONFLICT"))
            return "같은 WITH 절에서 원본 또는 대상 DB가 구분하지 못하는 이름이 있습니다. 각 CTE에 고유한 이름을 지정하고 참조를 맞춘 뒤 재분석하세요.";
        if (code.equals("CTE_OUTER_RELATION_REQUIRED"))
            return "현재 WITH 정의에서는 같은 이름의 항목이 아직 보이지 않습니다. 외부 테이블의 스키마와 검색 경로를 제공하거나 앞서 정의한 CTE를 참조하는지 확인하고 재분석하세요.";
        if (code.equals("CTE_VERSION_EVIDENCE_REQUIRED"))
            return "WITH 지원 버전을 확인하세요. PostgreSQL은 8.4 이상, MariaDB는 일반 10.2.1 이상·재귀 10.2.2 이상, MySQL은 8 이상이 필요합니다.";
        if (code.equals("DML_VALUES_PROFILE_REQUIRED"))
            return "다중 행 VALUES의 서버 버전과 행 수를 확인하세요. Oracle은 23 이상, PostgreSQL은 8.2 이상에서 지원하며 SQL Server는 INSERT 한 문장에 최대 1,000행입니다. 대체 SELECT의 열 타입과 중복 행 보존도 확인하세요.";
        if (code.equals("DML_UPSERT_VERSION_REQUIRED"))
            return "PostgreSQL ON CONFLICT에는 9.5 이상 버전 근거가 필요합니다. 원본과 대상의 서버 버전을 확인하세요.";
        if (code.equals("DML_RETURNING_TARGET_FORM_REQUIRED"))
            return "변경 행 반환 구문과 DML 종류를 확인하세요. PostgreSQL RETURNING에는 8.2 이상이 필요합니다. MariaDB UPDATE에 INSERT의 근거를 적용할 수 없습니다.";
        if (code.equals("CTE_FORWARD_OR_RECURSIVE_REFERENCE"))
            return "WITH 항목의 선언 순서와 자기 참조 위치를 확인하세요. 재귀 구문이면 기준 행과 반복 쿼리를 구분하고 대상 DB의 재귀 문법을 확인하세요.";
        if (code.equals("HIERARCHY_DIALECT_REQUIRED"))
            return "원본 DB와 버전의 CONNECT BY 지원 범위, 부모 참조 방향과 순환 처리 규칙을 확인하세요. 다른 DB의 계층 규칙을 대신 사용하지 않습니다.";
        if (code.equals("HIERARCHY_NOCYCLE_REQUIRED"))
            return "CONNECT_BY_ISCYCLE과 NOCYCLE 사용 조건을 확인하고 순환 행을 표시할지 오류로 처리할지 결정한 뒤 재분석하세요.";
        if (code.equals("HIERARCHY_RETURN_CONTRACT_REQUIRED"))
            return "루트 값, 말단 행, 경로의 구분자·길이·NULL·초과 오류를 확인하세요. 재귀 항에서 상위 상태를 전달하고 결과 열과 순서를 비교하세요.";
        if (code.equals("HIERARCHY_SIBLING_ORDER_REQUIRED"))
            return "형제 정렬 키의 NULL 순서·동률과 하위 트리 방문 순서를 확인하세요. 전체 결과 정렬로 대체하면 부모와 자식의 위치가 바뀔 수 있습니다.";
        if (code.equals("HIERARCHY_EDGE_CONTRACT_REQUIRED"))
            return "START WITH의 시작 행, PRIOR가 수식하는 부모 열, LEVEL의 시작값과 종료 조건, 순환 시 동작을 확인하세요. 재귀 CTE의 초기 항·재귀 항과 최종 필터를 분리해 검증하세요.";
        if (code.equals("RECURSION_SERVER_LIMIT_REQUIRED"))
            return "실제 세션의 재귀 반복 한도를 확인하세요. MySQL·MariaDB는 --from-recursion-limit 또는 --to-recursion-limit으로 확인된 값을 지정해 재분석하세요.";
        if (code.equals("RECURSION_WHERE_CYCLE"))
            return "Oracle 재귀 WITH의 WHERE에서 참조하는 열 조합이 이전 행과 같습니다. 종료 조건과 누적값 갱신에 쓰인 열을 대조하고 순환 처리 의도를 확인한 후 재분석하세요.";
        if (code.startsWith("RECURSION_"))
            return "재귀 CTE의 시작 행, 자기 참조, 증감 폭과 종료 조건, 숫자 범위 및 WITH 주변 주석을 확인하세요.";
        if (code.equals("QUERY_STRUCTURE_CHANGED") && "SET_OPERATOR".equals(subject))
            return "표시한 순번의 집합 연산자와 ALL·DISTINCT, 피연산자 괄호를 대조하세요. 각 행의 중복 개수와 NULL 처리를 보존한 뒤 다시 검증하세요.";
        if (code.equals("SET_OPERATOR_PRECEDENCE_REQUIRED"))
            return "표시한 두 집합 연산자의 DB별 평가 순서를 확인하고 먼저 계산하는 피연산자를 괄호로 묶어 재분석하세요.";
        if (code.equals("SET_DISTINCT_SYNTAX_REQUIRED"))
            return "원본 DB 버전에서 해당 집합 연산자의 명시적 DISTINCT 허용 여부와 ALL 중복 지정을 확인하세요.";
        if (code.equals("SET_MULTIPLICITY_PROOF_REQUIRED") || code.equals("SET_ALL_VERSION_REQUIRED"))
            return "해당 DB 버전의 EXCEPT ALL 또는 INTERSECT ALL 지원과 각 입력의 중복 행 수를 확인하세요. 중복이 결과에 영향을 주면 이를 보존하는 대상 표현을 사용하고 재분석하세요.";
        if (code.startsWith("DATABASE_ID_PROVIDER_") ||
                code.equals("DATABASE_ID_RESOURCE_REQUIRED"))
            return "원본·대상 JDBC 제품명이 있는 스키마 스냅샷, databaseIdProvider 매핑과 작업 범위의 mapper resource를 확인하세요. 같은 제품명과 리소스가 충돌 없이 각각 하나의 ID를 선택해야 합니다.";
        if (code.equals("DATABASE_ID_TEST_CONTRACT_REQUIRED"))
            return "_databaseId의 문자열 비교식과 따옴표를 확인하세요. OGNL 부등 비교에는 != 또는 neq를 사용하고 한 글자 문자열에는 큰따옴표를 사용하세요.";
        if (code.equals("DATABASE_ID_BRANCH_CONFLICT"))
            return "대상 databaseId와 일치하는 기존 분기를 확인하고 전환 전후 동일한 SQL이 선택되도록 분기 조건을 조정한 뒤 재분석하세요.";
        if (code.equals("DATABASE_ID_SELECTION_REQUIRED"))
            return "매퍼의 namespace와 구문 ID별로 실제 선택되는 원본·대상 databaseId를 지정하고 공급자 설정과 함께 재분석하세요.";
        if (code.startsWith("DATABASE_ID_"))
            return "실제 MyBatis 환경의 databaseId와 매퍼 ID 중복을 확인하세요. 동일한 매퍼를 대상에서 선택해야 하면 source.mapper-database-ids의 원본·대상 ID를 등록하고 재분석하세요.";
        if (code.equals("SELECT_KEY_EXECUTION_CONTRACT_REQUIRED") || code.equals("SELECT_KEY_RETURN_CONTRACT_REQUIRED"))
            return "iBATIS는 insert에서 selectKey의 위치·type(pre/post)·resultClass와 keyProperty를, MyBatis는 order(BEFORE/AFTER)·statementType·resultType과 keyColumn을 확인하세요. 반환 열과 입력 속성의 타입·범위를 대조하고 본문과 함께 재분석하세요.";
        if (code.startsWith("SELECT_KEY_"))
            return "selectKey가 선택되는 조건, BEFORE·AFTER 순서, keyProperty·keyColumn과 조회의 행 수·값·반환 타입을 확인하세요.";
        if (code.equals("SEQUENCE_EXPLICIT_BOUNDS_REQUIRED"))
            return "시작값, 최솟값, 최댓값과 0이 아닌 증분을 명시하세요. 양쪽 DB의 정수 범위와 증분 제한을 대조하고 경계값을 임의로 줄이지 마세요.";
        if (code.equals("SEQUENCE_RETURN_DOMAIN_REQUIRED"))
            return "시퀀스의 전체 발급 범위를 CAST의 정수 자릿수와 JDBC 수신 타입이 모두 표현하는지 확인하세요. 시작값만으로 판단하지 마세요.";
        if (code.equals("SEQUENCE_SESSION_VALUE_REQUIRED"))
            return "현재값 조회는 같은 세션에서 같은 시퀀스의 선행 키 생성이 필요합니다. 실행 순서와 세션 유지, 대상 방언을 확인하고 단일 세션 스크립트라면 transaction-scope 설정과 함께 재분석하세요.";
        if (code.startsWith("SEQUENCE_") || code.startsWith("DDL_SEQUENCE_") || code.equals("SCHEMA_SEQUENCE_CONFLICT"))
            return "양쪽 스키마의 시퀀스 이름, 시작값·증감 폭·한계·순환·캐시, 호출마다 생성되는 키 개수를 대조하세요. 대상에 시퀀스가 없으면 키 생성 방식과 호출 계약을 함께 검토하세요.";
        if (code.startsWith("TEXT_REPLACE_"))
            return "원문·검색어·대체 문자열의 NULL 및 빈 문자열 처리, 정렬 규칙, 치환 후 최대 길이와 반환 타입을 확인하세요.";
        if (code.equals("TEXT_SEARCH_RESULT_OVERFLOW"))
            return "첫 일치의 문자 위치가 반환 CAST의 정수부에 들어가는지 확인하세요. 시작 위치 범위의 중간값도 대조하고 호출별 바인딩과 반환 타입을 확인한 뒤 재분석하세요.";
        if (code.equals("TEXT_SEARCH_SIGNATURE_REQUIRED"))
            return "검색어와 검색 대상의 인자 순서, 시작 위치의 양수 INTEGER 범위, 발생 순번을 확인하세요. NULL이나 0을 전달하는 호출은 별도로 대조하세요.";
        if (code.equals("TEXT_REPEAT_COUNT_REQUIRED"))
            return "반복 횟수의 양수 INTEGER 범위와 원문 길이의 곱을 확인하세요. 모든 입력이 반환 폭 안에 들어가는지 대조하고 해당 호출을 재분석하세요.";
        if (code.equals("TEXT_SEARCH_OCCURRENCE_REQUIRED"))
            return "네 번째 인자는 몇 번째 일치를 찾을지 지정합니다. 첫 번째 일치와 동일한지 확인하세요. 반복 검색은 겹치는 일치와 미일치 반환값을 대조하고 바인딩을 유지한 대체식을 검토한 뒤 재분석하세요.";
        if (code.startsWith("TEXT_SEARCH_"))
            return "검색 문자열과 검색어의 순서, 문자 단위, 비교 규칙과 반환 길이를 확인하세요. 시작 위치·검색 횟수나 인자 이동이 필요하면 바인딩과 주석의 적용 위치도 대조하세요.";
        if (code.equals("TEXT_BRANCH_LIMIT"))
            return "문자열 입력의 분기 조합이 정적 분석 한도를 초과했습니다. 호출 경로별로 확인된 입력 범위를 구분하고 해당 SQL을 재분석하세요.";
        if (code.startsWith("TEXT_CONCAT_") || code.startsWith("TEXT_JOIN_") || code.startsWith("TEXT_REPEAT_") || code.startsWith("TEXT_EMPTY_STRING_"))
            return "피연산자의 문자 타입·길이와 SQL NULL·빈 문자열을 대조하세요. DB 및 세션 설정의 연결 연산 규칙을 확인하세요.";
        if (code.startsWith("TEXT_PADDING_"))
            return "채움 방향, 양수인 표시 폭과 채움 문자열을 확인하세요. 대상 DB의 길이 단위, 초과 폭 처리와 NULL 결과를 대조하세요.";
        if (code.startsWith("TEXT_TRIM_"))
            return "제거 문자와 방향, 양쪽 DB의 collation과 TRIM 문법을 확인하세요. SQL Server에는 호환성 수준별 구문 차이가 있습니다.";
        if (code.equals("DML_IDENTITY_RANGE_REQUIRED"))
            return "다음 값과 증감 폭으로 계산한 마지막 생성 키가 열 범위를 벗어납니다. 양쪽 스냅샷의 열 타입과 할당 범위를 확인하고 재분석하세요.";
        if (code.startsWith("DML_IDENTITY_"))
            return "양쪽 스냅샷의 자동 생성 열, 다음 값과 증감 폭을 대조하세요. 생성 열을 생략하고 여러 행이면 양쪽의 VALUES 순서별 할당 근거와 반환 요구를 확인한 뒤 재분석하세요.";
        if (code.equals("DML_FOREIGN_KEY_EFFECTS_REQUIRED"))
            return "양쪽 foreignKeys에서 참조 열과 갱신·삭제 규칙을 확인하세요. 자식 키에 할당하는 모든 행의 값, 생략한 열의 기본값, 부모 행의 연쇄 변경 여부를 확인한 뒤 관련 테이블을 함께 재분석하세요.";
        if (code.equals("DML_WRITE_EFFECTS_REQUIRED") || code.equals("DML_WRITE_EFFECTS_CHANGED"))
            return "원본·대상의 제약, 기본값, 생성 컬럼, 트리거와 세션 쓰기 동작을 대조하세요. 순수 행 변경 계약이 확인되면 두 스냅샷의 writeContracts에 같은 계약을 등록하고 재분석하세요.";
        if (code.equals("DML_ASSIGNMENT_CONTRACT_CHANGED"))
            return "진단에 표시된 행과 열의 대입 순서, 바인딩, NULL 여부와 저장 타입·정밀도를 양쪽에서 대조하고 다시 검증하세요.";
        if (code.equals("DML_ROW_CONTRACT_CHANGED"))
            return "대상 테이블, 쓰기 열 순서와 행 수, WHERE 조건 및 MERGE 분기의 순서·조건·동작을 대조한 뒤 다시 검증하세요.";
        if (code.equals("DML_ASSIGNMENT_CIVIL_RANGE_REQUIRED"))
            return "대입할 날짜는 대상 열의 civilRange, 시각은 timeRange와 소수 초 정밀도를 확인하세요. 날짜 이동과 분기별 최솟값·최댓값도 확인하세요.";
        if (code.equals("DML_ASSIGNMENT_CHARACTER_CAPACITY_REQUIRED"))
            return "입력의 후행 공백을 포함한 최대 길이를 컬럼 크기와 대조하세요. from-text-width와 to-text-width의 UTF-8 바이트 또는 코드 포인트 단위를 확인한 뒤 재분석하세요.";
        if (code.equals("DML_ASSIGNMENT_BINARY_CAPACITY_REQUIRED"))
            return "디코딩 후의 최대 바이트 수와 양쪽 RAW 또는 VARBINARY 컬럼의 COLUMN_SIZE를 대조하고 재분석하세요.";
        if (code.equals("BINARY_COLUMN_DOMAIN_REQUIRED") || code.equals("BINARY_COMPARISON_DOMAIN_REQUIRED"))
            return "가변 바이너리 컬럼의 JDBC 타입, 최대 바이트 수, 빈 값과 NULL의 구분, 집합의 중복 비교 방식을 확인하세요.";
        if (code.equals("EVALUATION_SCOPE_CHANGED"))
            return "함수가 같은 반환 열과 SQL 절에서 같은 행을 대상으로 평가되는지 확인한 뒤 재분석하세요.";
        if (code.equals("DML_ASSIGNMENT_CHARACTER_DOMAIN_REQUIRED"))
            return "대입식의 비NULL 결과에 빈 문자열이 가능한지 확인하고 대상 컬럼의 characterDomain과 대조하세요.";
        if (code.equals("DML_ASSIGNMENT_EVALUATION_REQUIRED"))
            return "대입문이 앞에서 변경한 컬럼을 읽는지 확인하고 원본과 대상의 대입 순서 및 변경 행을 대조하세요.";
        if (code.equals("SCHEMA_COLUMN_DOMAIN_EVIDENCE_REQUIRED"))
            return "columnDomainDdl에 실제로 설치된 유한 수치 제약을 포함하고 메타데이터의 테이블·컬럼·타입·NULL 여부와 대조한 뒤 재분석하세요.";
        if (code.equals("VERIFICATION_EVIDENCE_INVALID"))
            return "계획과 같은 실행 폴더의 검증 보고서 식별자와 체크섬을 확인한 뒤 해당 계획을 다시 검증하세요.";
        if (code.startsWith("DML_DEFAULT_VALUE_") || code.startsWith("SCHEMA_NUMERIC_DEFAULT_"))
            return "양쪽 열의 DEFAULT와 NULL 허용 여부를 대조하세요. 스냅샷의 writeContracts.numericDefaults에 검증한 숫자 상수를 지정하세요. NULL을 허용하고 COLUMN_DEF가 NULL 리터럴인 경우에만 JSON null을 지정해 재분석하세요.";
        if (code.equals("DML_UPDATE_COUNT_CONTRACT_REQUIRED"))
            return "갱신 건수의 소비 여부와 양쪽 JDBC 세션의 일치 행 건수 반환을 확인하세요. 스냅샷에 같은 updatedRows 계약을 등록하고 재분석하세요.";
        if (code.equals("DML_UPDATE_MATCH_ASSIGNMENT_REQUIRED"))
            return "대입식이 읽는 컬럼의 테이블을 명시하세요. 조인 테이블의 값을 대입하면 여러 일치 행 중 어떤 값이 사용되는지 검토하세요.";
        if (code.equals("DML_RETURNING_CONTRACT_CHANGED"))
            return "RETURNING·OUTPUT의 변경 전후 행 선택, 반환 열 순서, 원본 열, 별칭과 타입을 대조한 뒤 다시 검증하세요.";
        if (code.equals("DML_UPSERT_CONTRACT_CHANGED"))
            return "충돌 키와 갱신 열 순서, 기존 행·신규 행의 값 참조와 대입 타입을 대조하고 다시 검증하세요.";
        if (code.equals("DML_RETURNING_SUCCESSFUL_RESULT_REQUIRED"))
            return "오류가 났을 때 반환 행이 소비되지 않는지 실제 호출에서 확인하세요. 검증된 양쪽 쓰기 계약에 returnedRows를 SUCCESSFUL_STATEMENT로 등록하고 재분석하세요.";
        if (code.equals("COMMENT_EXECUTION_SCOPE_CHANGED"))
            return "버전 조건부 SQL의 실행 본문, 바인딩 위치 또는 괄호·CASE 적용 범위가 달라졌습니다. 양쪽 버전과 주석 안팎의 표현식 경계를 확인하고 재분석하세요.";
        if (code.equals("SESSION_PROFILE_CHANGE") && subject.equals("SESSION_DEPENDENT"))
            return "앞선 세션 변경의 영향을 받는 SQL입니다. 같은 의존 그룹의 변경 명령부터 확인하고 변경 후의 세션 설정으로 이 구간을 다시 분석하세요.";
        if (code.equals("SESSION_PROFILE_CHANGE") && subject.equals("SESSION_CANDIDATE"))
            return "변환 후보에서 세션 변경 여부가 달라졌습니다. 원문과 후보의 명령 경계 및 실행 조건을 확인하세요.";
        if (code.equals("SESSION_PROFILE_CHANGE"))
            return "스크립트에서 세션 설정이 바뀝니다. 변경 전후 SQL을 나누고 각 구간의 시간대, 문자셋, 이름 해석 및 연산 설정을 확인해 다시 분석하세요.";
        if (code.equals("SQL_MODE_SESSION_CHANGE"))
            return "세션 변경 뒤의 SQL 경계를 확정할 수 없습니다. 변경 전후 구문을 분리하고 각 구간의 실제 세션 설정을 지정해 재분석하세요.";
        if (code.equals("UNICODE_ESCAPE_CLAUSE_REQUIRED"))
            return "PostgreSQL UESCAPE에 지정한 문자와 실제 리터럴 값을 확인한 뒤 기본 이스케이프 표기로 바꾸고 재분석하세요.";
        if (code.equals("UNICODE_IDENTIFIER_CONTRACT_REQUIRED"))
            return "PostgreSQL U& 인용 식별자의 UESCAPE와 실제 이름을 확인하고 대상 DB의 인용 규칙과 대조한 뒤 재분석하세요.";
        if (code.equals("IDENTIFIER_PROFILE_REQUIRED"))
            return "식별자 길이와 인용 구분자를 대조하세요. Oracle은 실제 COMPATIBLE 값을 해당 세션의 compatibility-mode에 지정하고 다국어 이름은 문자 집합도 확인하세요. SQL Server의 큰따옴표는 해당 세션의 quoted-identifier에 실제 ON 또는 OFF 값을 지정하세요. MySQL·MariaDB의 큰따옴표는 실제 sql_mode 전체를 해당 방향의 compatibility-mode에 지정하고 재분석하세요.";
        if (code.equals("DML_UPSERT_KEY_PROOF_LIMIT"))
            return "겹치는 키 후보가 많아 입력 행의 유일성 검사를 끝내지 못했습니다. 각 호출의 실제 키 범위와 가능한 값 목록을 확인한 뒤 재분석하세요.";
        if (code.equals("DML_UPSERT_SINGLE_ROW_REQUIRED") || code.equals("DML_MERGE_SOURCE_REQUIRED"))
            return "입력 행별로 복합 충돌 키 전체를 대조하세요. 중복 키와 값이 불명확한 바인딩을 확인하고 한 대상 행이 여러 번 변경될 가능성을 검토하세요.";
        if (code.startsWith("DML_UPSERT_"))
            return "양쪽 스키마의 즉시 적용되는 유일한 충돌 키, 직렬화된 쓰기 및 변경 건수의 소비 여부를 확인하세요. 조건에 맞으면 쓰기 계약의 upsert 항목을 등록하고 재분석하세요.";
        if (code.startsWith("DML_"))
            return "원본·대상 변경 테이블, 열 타입·NULL, 조건, 반환 키 및 실행 구문을 대조하고 동일 경로를 재분석하세요.";
        if (code.equals("MYBATIS_FOREACH_BOUND_REQUIRED") || code.equals("IBATIS_ITERATE_BOUND_REQUIRED"))
            return "실제 호출에서 보장하는 컬렉션 최대 크기를 확인하고 source.mapper-collection-bounds에 매퍼 ID와 컬렉션 경로를 지정해 재분석하세요.";
        if (code.equals("SHARED_FRAGMENT_REFERENCES_REQUIRED") || code.equals("SHARED_FRAGMENT_EDIT_REQUIRED"))
            return "공통 SQL 조각의 소유 파일과 모든 include 호출자를 함께 분석하세요. 소유 파일과 호출자가 모두 작업 대상인지, 호출별 원본 DB와 변경 구간 및 대상 ID가 일치하는지 확인하세요.";
        if (code.equals("FRAGMENT_PROPERTY_REQUIRED"))
            return "include의 property 이름과 값, 중복 선언, 상위 조각에서 전달한 속성의 범위를 확인한 뒤 참조 문장을 함께 재분석하세요.";
        if (code.equals("TEMPLATE_GENERATED_TEXT_EDIT_REQUIRED"))
            return "동적으로 생성된 SQL의 원본 선언과 각 호출부의 치환 값을 대조하고 해당 선언을 수정한 뒤 재분석하세요.";
        if (code.equals("CDATA_BOUNDARY_CHANGED"))
            return "SQL 변경 구간 또는 인접 문자와 합쳐진 ]]>가 CDATA를 닫습니다. 해당 XML 위치를 일반 텍스트와 문자 참조로 안전하게 표현한 후 다시 분석하세요.";
        if (code.equals("TEMPLATE_PATCH_CROSSES_NODE"))
            return "변경할 SQL 토큰이 여러 XML 노드에 걸쳐 있습니다. CDATA와 동적 태그 경계를 확인하고 한 텍스트 노드에 토큰을 배치한 뒤 재분석하세요.";
        if (code.equals("MYBATIS_OGNL_BIND_SCOPE_REQUIRED"))
            return "bind의 선언 순서와 별칭, 원본 입력 속성을 확인하세요. 조건부 선언이나 계산식은 각 실행 경로의 실제 값과 타입을 대조하세요.";
        if (code.equals("COMMENT_EXECUTION_BOUNDARY_CHANGED"))
            return "원본과 대상의 주석 종료 위치, 줄바꿈과 문장 구분자를 확인하세요. 비활성 SQL이 실행되지 않도록 경계를 확인한 뒤 재분석하세요.";
        if (code.equals("MYBATIS_FOREACH_SHAPE_REQUIRED") || code.equals("MYBATIS_FOREACH_BIND_REQUIRED"))
            return "foreach의 item·index 이름 충돌, 구분자와 각 바인딩의 JDBC 타입 및 TypeHandler를 확인하세요. 보고서의 매퍼 ID로 실제 생성 SQL과 바인딩을 대조하세요.";
        if (code.equals("MAPPER_PARAMETER_MAP_REQUIRED"))
            return "매퍼 namespace와 parameterMap ID를 확인하세요. 정적 SQL의 각 ?와 IN 선언의 순서·개수, property·javaType·jdbcType·typeHandler를 대조하고 참조 파일을 포함해 재분석하세요.";
        if (code.equals("IBATIS_ITERATE_BIND_REQUIRED"))
            return "iterate의 property와 본문의 컬렉션 경로를 맞추고, 각 항목의 javaType·jdbcType·handler를 확인하세요. 객체 속성은 ids[].code, 중첩 항목은 groups[].ids[] 형식으로 지정합니다. 각 단계의 인덱스와 실제 생성 바인딩을 대조하세요.";
        if (code.equals("IBATIS_TEXT_NORMALIZATION_REQUIRED"))
            return "iBATIS가 CR·LF·탭을 공백으로 변환한 후 실행하는 SQL을 확인하세요. 한 줄 주석의 종료 위치, 힌트, 실행형 주석, 인용부 및 바인딩의 값을 대조하고 같은 경로를 재분석하세요.";
        if (code.startsWith("IBATIS_"))
            return "iBATIS가 선택하는 태그와 공통 SQL, 런타임 치환, 반복 순서 및 JDBC 바인딩을 확인하세요. 보고서의 매퍼 ID로 분기별 SQL을 대조하세요.";
        if (code.startsWith("MYBATIS_DTD_"))
            return "MyBatis 라이브러리가 사용하는 표준 DTD의 공개 ID와 시스템 URL을 확인하세요. source.mybatis-dtd: https는 표준 DTD의 HTTP 주소를 전환합니다.";
        if (code.startsWith("FUNCTION_NUMERIC_INPUT_") || code.equals("FUNCTION_NUMERIC_ARGUMENT_INVALID"))
            return "양쪽 routineContracts.numericArguments에서 인자 순번별 허용 범위와 개별 값 목록을 비교하세요. 호출 경로별 숫자 범위와 생략한 인자의 numericArgumentDefaults를 확인하고 같은 함수를 사용하는 SQL을 재분석하세요.";
        if (code.equals("FUNCTION_DEFAULT_NULLABILITY_REQUIRED") || code.equals("FUNCTION_DEFAULT_CONTRACT_CHANGED"))
            return "생략한 후행 인자의 실제 기본값과 NULL 가능성을 양쪽에서 대조하세요. trailingDefaultContracts와 trailingDefaultNullability를 같은 순서로 지정한 후 호출을 재분석하세요.";
        if (code.startsWith("FUNCTION_DEFAULT_"))
            return "생략된 후행 인자의 타입·기본값·평가 시점을 대조하세요. 양쪽에서 같은 상수임을 확인한 경우 routineContracts.trailingDefaultContracts를 순서대로 등록하고 동일 범위를 재분석하세요.";
        if (code.equals("FUNCTION_RESULT_SHAPE_CONFLICT"))
            return "같은 SPECIFIC_NAME의 함수 반환 행과 결과 집합 열이 섞였거나 반환 순번이 0이 아닙니다. 양쪽 스냅샷의 FUNCTION_TYPE, COLUMN_TYPE, ORDINAL_POSITION을 확인하고 의존 SQL을 재분석하세요.";
        if (code.equals("FUNCTION_QUALIFIER_TRIVIA_REQUIRED"))
            return "함수의 소유자·패키지 구분자에 주석 또는 공백이 있습니다. 매핑 후에도 주석이 같은 대상을 설명하는지 확인하고 해당 호출을 수동 조정한 뒤 재분석하세요.";
        if (code.equals("FUNCTION_NULL_EVALUATION_CHANGED"))
            return "같은 contractId의 함수가 NULL 인자를 받았을 때 호출되는지 양쪽 정의에서 확인하세요. 실제 동작에 맞는 routineContracts.evaluation을 등록한 뒤 전체 호출을 재분석하세요.";
        if (code.equals("FUNCTION_PARAMETER_CONTRACT_REQUIRED") || code.equals("FUNCTION_TARGET_RETURN_CONTRACT_CHANGED"))
            return "양쪽 함수의 SPECIFIC_NAME과 arguments의 순번·모드·DATA_TYPE·길이·정밀도·NULL 허용 여부를 대조한 후 스냅샷을 갱신해 재분석하세요.";
        if (code.equals("SQL_SIZE_LIMIT")) return "SQL 입력 크기가 한도를 초과했습니다. 문장 경계에서 분리하거나 maxFileBytes와 JVM 최대 힙을 확인하세요.";
        if (code.equals("SQL_UNICODE_BOUNDARY_INVALID")) return "SQL 문자 경계에 잘못된 UTF-16 코드가 있습니다. 원본 인코딩과 Java·XML 이스케이프를 확인한 뒤 다시 분석하세요.";
        if (code.equals("DDL_BINARY_STORAGE_REQUIRED"))
            return "양쪽 VARBINARY 바이트 한도 및 후행 0 보존 여부와 서버 버전을 확인하세요. RAW와 고정 BINARY의 저장 계약은 별도로 확인해야 합니다.";
        if (code.equals("DDL_BINARY_KEY_REQUIRED"))
            return "이진 열의 고유 키·외래 키 비교와 인덱스 바이트 한도를 확인하고 해당 제약을 수동으로 검토하세요.";
        if (code.equals("SQL_INPUT_REQUIRED")) return "SQL 원문과 원본·대상 방언을 모두 지정해 다시 분석하세요.";
        if (code.equals("BIND_COUNT_CONFLICT") || code.equals("BIND_TYPE_AND_NULLABILITY_REQUIRED")) {
            if ("MISSING".equals(subject))
                return "표시된 순번의 입력이 누락되었습니다. 동적 분기와 주석 안의 파라미터까지 대조한 뒤 호출부의 JDBC 타입과 NULL 허용 여부를 지정하세요.";
            if ("EXTRA".equals(subject))
                return "실행 SQL의 마지막 파라미터 뒤에 사용되지 않는 인자가 있습니다. 호출 순서와 분기별 인자 개수를 대조한 뒤 다시 분석하세요.";
        }
        if (code.equals("BIND_COUNT_CONFLICT"))
            return "실제 실행 SQL의 바인딩 수와 호출부의 인자 수를 대조하세요. 주석과 문자열, 연산자, 동적 분기별 입력 위치를 확인하세요.";
        if (code.equals("BIND_OPTIONS_CONFLICT"))
            return "한 바인딩에 중복되거나 지원 범위를 넘는 옵션이 있습니다. jdbcType, javaType, mode, numericScale과 프레임워크의 핸들러 선언을 확인한 뒤 재분석하세요.";
        if (code.equals("FRAMEWORK_BIND_CONTRACT_REQUIRED"))
            return "매퍼에서 바인딩의 시작·끝과 SQL 주석 안의 표기를 확인하세요. 호출부의 Java 타입, jdbcType, MyBatis의 typeHandler 또는 iBATIS의 handler가 일치하도록 선언하고 함께 재분석하세요.";
        if (code.equals("BIND_CIVIL_RANGE_REQUIRED"))
            return "JDBC DATE, TIME 또는 TIMESTAMP 선언, 시간대 없는 입력 범위와 SQL CAST의 소수 초 자릿수를 모든 분기에서 확인한 뒤 재분석하세요.";
        if (code.equals("BIND_VALUE_DOMAIN_REQUIRED"))
            return "호출부의 JDBC 타입과 값 범위, SQL의 입력 타입과 정밀도를 확인하세요. 타입을 추정해 바인딩을 바꾸지 마세요.";
        if (code.equals("ROW_LIMIT_TOP_CONTRACT_REQUIRED"))
            return "TOP의 괄호, PERCENT, WITH TIES와 바인딩 위치를 확인하세요. 개수 인자를 이동해야 하면 원문을 유지하고 호출부와 대상 SQL의 인자 계약을 함께 검토하세요.";
        if (code.equals("ROW_LIMIT_TRIVIA_REWRITE_REQUIRED"))
            return "페이지 구문 안의 주석과 개행이 어느 인자에 붙는지 확인하세요. 주석 본문과 실행 범위를 유지할 수 있는 구문으로 정리한 뒤 재분석하세요.";
        if (code.equals("ROW_LIMIT_TIES_TARGET_REQUIRED"))
            return "대상 버전의 WITH TIES 지원과 정렬 키의 고유성을 확인하세요. 경계의 동점 행이 추가될 수 있으면 고정 건수로 대체하지 마세요.";
        if (code.equals("ROW_LIMIT_BIND_DOMAIN_REQUIRED"))
            return "페이징 인자의 JDBC 정수 타입과 NULL이 아닌 값 범위를 확인하세요. 시작 위치는 0 이상, 행 수는 1 이상이어야 합니다. 모든 호출자의 바인딩 근거를 제공한 뒤 재분석하세요.";
        if (code.equals("RESULT_MULTISET_CHANGED"))
            return "원본과 후보의 중복 행 수, 집합 연산, 정렬 키와 페이지 경계의 동률 행을 대조하세요. 차이가 해소된 뒤 다시 분석하세요.";
        if (code.equals("BIND_CONTRACT_CHANGED")) {
            String check;
            switch (subject) {
                case "ARGUMENT_ROLE": check="표시된 순번이 전달되는 함수의 인자 위치와 데이터·포맷·검색 패턴 역할을 대조하세요."; break;
                case "EVALUATION_SITE": check="표시된 순번이 속한 조회 열, 조건, 대입 대상 및 실행 분기를 대조하세요."; break;
                case "COUNT": check="표시된 순번은 두 목록의 공통 길이를 벗어난 첫 위치입니다. 원본·후보의 파라미터 개수와 분기별 표현식을 처음부터 대조하세요."; break;
                case "MODE": check="원본과 후보에서 준비된 문장 여부와 바인딩 타입 추론 방식을 일치시키세요."; break;
                case "EXPRESSION": check="표시된 순번의 파라미터 표기와 이름, 인덱스 및 반복 횟수를 대조하세요."; break;
                case "DATE_RANGE": case "TIME_RANGE": case "TIME_PRECISION":
                    check="표시된 순번의 날짜·시각 범위와 소수 초 정밀도를 Java 전달 값 및 대상 선언과 대조하세요."; break;
                case "BINARY_WIDTH": check="표시된 순번의 바이트 배열 최소·최대 길이와 대상 열 용량을 대조하세요."; break;
                case "NUMERIC_RANGE": check="표시된 순번의 숫자 범위, 부호, 정밀도와 소수 자릿수를 대조하세요."; break;
                case "EMPTY_TEXT": case "TEXT_WIDTH": case "TEXT_PADDING": case "TEXT_ALPHABET":
                case "TEXT_VALUES": case "TRIM_DOMAIN":
                    check="표시된 순번의 문자열 후보, 빈 값, 공백 및 문자·바이트 길이를 대조하세요."; break;
                default: check="표시된 순번의 파라미터 표현식, JDBC 타입, NULL 허용 여부와 값 범위를 원본과 후보에서 대조하세요.";
            }
            return check+" 계약이 달라지는 변경을 제외하고 같은 입력으로 재분석하세요.";
        }
        if (code.equals("STRING_ESCAPE_SESSION_CHANGE") || code.equals("ESCAPE_SESSION_REQUIRED"))
            return "실행 세션별로 입력을 분리하고 작은따옴표 안의 역슬래시 처리를 확인하세요. migration의 from-string-backslash 및 to-string-backslash에 해당 세션에서 확인한 규칙을 지정하고 재분석하세요.";
        if (code.equals("CLIENT_COPY_BOUNDARY_REQUIRED"))
            return "COPY FROM STDIN의 명령 끝과 데이터 첫 행을 분리하고 데이터 종료 표시(\\.)가 단독 행인지 확인한 뒤 다시 분석하세요.";
        if (code.equals("CLIENT_CONDITIONAL_BOUNDARY_REQUIRED"))
            return "psql 조건 블록의 시작·종료, 분기 순서와 SQL 종결자를 확인한 뒤 파일을 다시 분석하세요.";
        if (code.equals("CLIENT_TERMINATION_PATH_REQUIRED"))
            return "클라이언트 종료 명령 뒤의 SQL은 실행 여부를 확정할 수 없습니다. 호출 스크립트와 분기별 종료 위치를 확인하고 실제 실행 범위만 분리해 재분석하세요.";
        if (code.equals("CLIENT_CONDITIONAL_PATH_REQUIRED"))
            return "psql 조건식과 변수에 따라 실행 여부가 달라집니다. 실제 분기별 SQL과 세션 설정을 확인하고 각 경로를 분리하여 분석하세요.";
        if (code.equals("CLIENT_VARIABLE_CONTEXT_REQUIRED"))
            return "sqlcmd 변수 치환이 SQL 경계를 바꿀 수 있습니다. 변수 정의와 사용 위치를 확인하고 실제 값 대신 구조가 확정된 비식별 SQL을 별도 입력으로 재분석하세요.";
        if (code.equals("CLIENT_CONTEXT_REQUIRED"))
            return "클라이언트 명령과 데이터 구간은 실행하지 않습니다. 배치·변수·세션 의존성을 확인하고 독립 SQL만 분리해 재분석하세요.";
        if (code.startsWith("CLIENT_BATCH_") || code.startsWith("CLIENT_DELIMITER_"))
            return "클라이언트 종류와 배치 종료 위치를 확인하세요. GO의 반복 횟수와 DELIMITER의 인용·주석 충돌을 점검한 뒤 같은 파일을 다시 분석하세요.";
        if (code.equals("PROCEDURE_CHARACTER_INPUT_REQUIRED"))
            return "문자 IN 인자의 모든 분기에서 길이 단위와 최대 길이, 빈 문자열 및 후행 공백을 확인하세요. 양쪽 procedureContracts와 직접 호출의 문자열 리터럴 또는 setString 입력을 대조한 뒤 재분석하세요.";
        if (code.equals("PROCEDURE_NUMERIC_INPUT_RANGE_REQUIRED") || code.equals("PROCEDURE_NUMERIC_CONTRACT_CHANGED") ||
                code.equals("PROCEDURE_NUMERIC_ARGUMENT_INVALID"))
            return "양쪽 procedureContracts의 numericArguments에서 IN·INOUT 인자 번호와 허용 범위를 비교하세요. 호출별 값과 numericArgumentDefaults의 기본값, 소수 자릿수를 확인한 뒤 재분석하세요.";
        if (code.equals("PROCEDURE_INTEGER_INPUT_REQUIRED"))
            return "정수 IN·INOUT 인자의 부호와 실제 저장 범위를 확인하세요. 호출부의 모든 분기에서 전달할 최솟값과 최댓값을 양쪽 프로시저 선언과 대조한 뒤 재분석하세요.";
        if (code.equals("PROCEDURE_DECIMAL_INPUT_REQUIRED"))
            return "호출별 BigDecimal 입력의 정수부 길이와 소수 자릿수를 확인하세요. 양쪽 프로시저 인자 선언과 호출부를 함께 제공하고 재분석하세요.";
        if (code.equals("MAPPER_OUTPUT_PATH_CONFLICT"))
            return "OUT·INOUT과 생성 키의 기록 위치가 겹치거나 출력 속성이 반복·별칭 범위에 있습니다. 각 값을 독립적으로 기록할 수 있는 객체 속성으로 지정하고 호출부와 매퍼를 함께 재분석하세요.";
        if (code.equals("MAPPER_OUTPUT_TYPE_CONFLICT"))
            return "OUT·INOUT 또는 selectKey의 반환 타입과 Java 수신 속성 타입이 다릅니다. 매퍼의 jdbcType·TypeHandler와 @Param 또는 paramN이 가리키는 DTO 필드 및 setter를 확인하고 매퍼와 Java 선언을 함께 재분석하세요.";
        if (code.equals("MAPPER_OUTPUT_READ_ONLY"))
            return "출력 인자나 생성 키가 불변 Map 또는 Java 레코드 구성 요소를 가리킵니다. 출력 속성에 값을 기록할 수 있는지 확인하고 호출부와 매퍼를 함께 재분석하세요.";
        if (code.equals("JPA_RESULT_CONTRACT_REQUIRED"))
            return "네이티브 조회의 resultClass 또는 결과 매핑 선언을 확인하세요. 반환 라벨과 필드·생성자 인자 타입을 대조하고 매핑 선언이 있는 파일과 함께 재분석하세요.";
        if (code.equals("MAPPER_DML_EXECUTION_CONTRACT_REQUIRED"))
            return "RETURNING·OUTPUT으로 행을 받는 MyBatis 3.5.12 이상 매퍼는 select 또는 @Select의 affectData=true와 반환 매핑을 확인하세요. 생성 키 요청과 혼용하지 말고 캐시 무효화와 트랜잭션 범위를 점검한 뒤 재분석하세요.";
        if (code.equals("MAPPER_RESULT_CONTRACT_REQUIRED"))
            return "resultMap의 namespace·상속·중첩 참조와 columnPrefix를 확인하세요. 각 분기에서 반환 라벨, 열 번호, Java 타입 및 사용자 TypeHandler 설정을 대조하고 재분석하세요.";
        if (code.equals("JAVA_QUERY_EXECUTION_CONTRACT_REQUIRED"))
            return "조회 SQL을 갱신 또는 배치 실행으로 호출하는 경로가 있습니다. 모든 분기에서 조회 결과를 받는 메서드와 SQL을 함께 확인한 뒤 재분석하세요.";
        if (code.equals("JAVA_DML_EXECUTION_CONTRACT_REQUIRED"))
            return "RETURNING·OUTPUT의 반환 행과 자동 생성 키를 구분하세요. 호출부가 결과 행 또는 갱신 건수 중 무엇을 받는지 확인하고 JDBC·Spring·JPA 실행 메서드와 매핑을 대조한 뒤 재분석하세요.";
        if (code.equals("JDBC_RESULT_READ_CONTRACT_REQUIRED"))
            return "executeQuery 결과의 next() 경계, 1부터 시작하는 열 번호 또는 고유 라벨, getter의 범위를 확인하세요. NULL이 가능한 기본형은 같은 열을 읽은 직후 wasNull()을 확인하고 재분석하세요.";
        if (code.equals("GENERATED_KEY_DRIVER_CONTRACT_REQUIRED"))
            return "useGeneratedKeys의 원본·대상 드라이버 반환 열, 타입, 순서와 keyProperty를 대조하세요. 명시적 selectKey로 대체할 때는 키 생성 시점과 트랜잭션을 검토한 뒤 재분석하세요.";
        if (code.equals("PROCEDURE_OUTPUT_SCALE_REQUIRED"))
            return "DECIMAL 출력 인자의 소수 자릿수를 양쪽 선언과 대조하세요. Java에서는 registerOutParameter의 세 번째 인자와 getBigDecimal을, MyBatis에서는 numericScale과 BigDecimalTypeHandler를 확인한 뒤 재분석하세요.";
        if (code.equals("PROCEDURE_TEMPORAL_INPUT_REQUIRED"))
            return "procedureContracts의 TIME 인자는 timeRange, 날짜와 타임스탬프는 civilRange를 확인하세요. 표시된 인자 순번의 입력 범위와 소수 초 정밀도를 대조하세요.";
        if (code.equals("PROCEDURE_NULL_INPUT_REQUIRED"))
            return "호출에서 직접 전달한 NULL은 기본값으로 대체되지 않습니다. 표시된 순번의 IN 인자가 양쪽 선언에서 NULL을 허용하는지 확인하세요.";
        if (code.equals("PROCEDURE_CALL_CONTRACT_REQUIRED")) {
            switch (subject) {
                case "MODE": return "해당 순번의 IN·OUT·INOUT 선언과 setter 및 registerOutParameter 호출 여부를 대조하세요.";
                case "INPUT_TYPE": return "해당 입력의 JDBC setter, setNull 또는 setObject의 명시 타입과 프로시저 메타데이터를 대조하세요.";
                case "INPUT_CONTRACT": return "반복 실행마다 같은 인자의 길이·정밀도·NULL 가능성과 바인딩 범위를 확인하세요. 각 execute 전에 필요한 입력을 다시 지정한 뒤 재분석하세요.";
                case "OUTPUT_TYPE": return "해당 출력의 registerOutParameter 타입 및 수신 getter를 양쪽 선언과 대조하세요.";
                case "NULLABILITY": return "NULL이 전달될 수 있는 호출 분기를 확인하고 해당 인자의 NULL 허용 계약을 양쪽에서 확인하세요.";
                case "NUMERIC_DOMAIN": return "인자 선언의 범위·정밀도·소수 자릿수와 전달값을 확인하세요. 절삭이나 반올림 없이 표현할 수 있어야 합니다.";
                case "MARKER": return "호출문의 물음표 위치와 메타데이터의 물리적 인자 순번을 대조하세요.";
                default: return "양쪽 procedureContracts의 contractId와 호출 방식(서버 직접 NATIVE_CALL, 드라이버 JDBC_CALL)을 확인하세요. 소유자와 오버로드, 인자 모드·범위, 반환 결과 및 부작용을 대조하세요. DEFAULT로 표시된 순번은 trailingDefaultContracts와 기본값을 확인한 뒤 재분석하세요.";
            }
        }
        if (code.equals("DYNAMIC_EXECUTION_CONTRACT_REQUIRED"))
            return "실행 시점의 SQL 생성 경로와 동적 객체명, 파라미터 순서, 세션 및 권한을 확인하고 확정된 SQL을 별도로 분석하세요.";
        if (code.startsWith("ROUTINE_") && code.endsWith("_CONTRACT_REQUIRED"))
            return "루틴 선언과 본문의 의존 함수·테이블, 예외 및 트랜잭션 경계를 확인하세요. 대상 함수가 일치하지 않으면 양쪽 스냅샷의 SPECIFIC_NAME, 인자·반환 타입, 생략한 기본값과 routineContracts를 대조하세요. 대상 구현을 준비한 뒤 루틴과 호출 SQL을 함께 재분석하세요.";
        if (code.equals("FUNCTION_OVERLOAD_EVIDENCE_REQUIRED"))
            return "동명 함수 전체의 SPECIFIC_NAME과 순서별 입력 타입을 확인하세요. 기본·가변 인자가 없는 고정 시그니처에는 routines의 fixedArity를 true로 지정하고 해당 오버로드의 계약을 대조하세요.";
        if (code.equals("FUNCTION_TARGET_MAPPING_AND_EFFECTS_REQUIRED"))
            return "원본·대상 메타데이터에서 해당 함수와 인자·반환 계약을 확인하세요. 동등성이 확인되면 양쪽 routineContracts에 같은 contractId를 등록하고 동일 경로로 재분석하세요.";
        if (code.startsWith("FUNCTION_CHARACTER_"))
            return "함수의 VARCHAR 길이와 양쪽 UTF-8 길이 단위, NULL·빈 문자열과 공백 처리 근거를 확인하세요. 비어 있지 않은 값과 공백 보존을 확인한 경우에만 routineContracts의 characterDomain을 지정하세요.";
        if (code.startsWith("FUNCTION_TEMPORAL_"))
            return "시간대 없는 날짜·시간의 입력과 반환 범위를 양쪽에서 확인하세요. 양쪽 routineContracts에 TIME은 timeRange, 날짜와 타임스탬프는 civilRange를 등록하고 범위 밖 호출을 검토하세요.";
        if (code.startsWith("ROW_LIMIT_") || code.startsWith("ROW_FETCH_"))
            return "정렬 키의 고유성, NULL 순서, 원본·대상 버전 및 행 범위를 확인하고 재분석하세요.";
        if (code.startsWith("NULL_COMPARISON_"))
            return "비교하는 두 값의 타입·NULL 근거와 대상 서버 버전을 대조하세요. 연산자 내부 주석이 있으면 원문을 유지하고 대체식을 검토하세요.";
        if (code.equals("ARITHMETIC_INTERMEDIATE_RANGE_REQUIRED"))
            return "컬럼과 바인딩의 정수 범위를 대조하고 중간 연산의 타입·오버플로 조건을 확인하세요.";
        if (code.equals("REFERENCE_JPA_EXECUTION_CONFLICT"))
            return "같은 영속성 단위의 네이티브 쿼리 반환 열과 호출 메서드를 대조하세요. 조회는 getResultList 등으로, 행 개수를 반환하는 변경은 executeUpdate로 호출하는지 확인한 후 재분석하세요.";
        if (code.equals("REFERENCE_JPA_PARAMETER_CONFLICT"))
            return "영속성 단위와 쿼리 이름으로 선언을 찾아 JDBC 파라미터 개수와 실행 전 setParameter 위치를 대조하고 호출부와 매핑 파일을 함께 재분석하세요.";
        if (code.equals("JPA_NAMED_QUERY_SCOPE_REQUIRED")) return "호출에서 결정되는 쿼리 이름과 영속성 단위별 선언을 확인하세요. 이름을 확정할 수 없으면 해당 단위에서 접근 가능한 선언을 보호합니다. 호출부와 persistence.xml, 매핑 파일을 함께 재분석하세요.";
        if (code.equals("REFERENCE_JPA_UNIT_REQUIRED") || code.equals("REFERENCE_JPA_QUERY_CONFLICT"))
            return "호출이 사용하는 persistence unit, META-INF/persistence.xml, 관리 클래스와 ORM 매핑 파일을 같은 분석 범위에 제공하고 named query의 유일성을 확인하세요.";
        if (code.equals("JPA_SQL_BODY_REQUIRED")) return "ORM 매핑의 named-native-query에 SQL이 있는 단일 query 요소를 지정하고 다시 분석하세요.";
        if (code.equals("SOURCE_PROFILE_CONFLICT") || code.equals("REFERENCE_SOURCE_PROFILE_CONFLICT"))
            return "작업 경로와 매퍼 namespace·쿼리 ID별 원본 프로필을 확인하세요. 겹치는 규칙과 공통 조각의 DB·스키마 근거를 일치시킨 뒤 재분석하세요.";
        if (code.equals("SOURCE_PROFILE_SCHEMA_INVALID"))
            return "해당 source.profiles 항목의 스키마 경로, DB 종류 및 버전과 실제 DDL 또는 JDBC 스냅샷을 대조하세요.";
        if (code.equals("ORM_REPOSITORY_COUNT_REQUIRED"))
            return "페이지 조회의 실제 count SQL을 확인하고 @Query 또는 @NativeQuery의 countQuery 선언을 함께 검토하세요.";
        if (code.equals("ORM_DIALECT_PROFILE_REQUIRED"))
            return "persistence.xml의 ORM 공급자 방언 설정을 대상 DB와 실제 실행 버전에 맞춰 검토하세요.";
        if (code.equals("ORM_HINT_CONTRACT_REQUIRED"))
            return "JPA 쿼리 힌트 이름·값의 단위와 적용 대상, 대상 공급자의 처리 여부를 확인하세요. 실행 제한 시간과 잠금 동작을 대조한 뒤 재분석하세요.";
        if (code.equals("ORM_COLUMN_DEFINITION_REVIEW") || code.equals("ORM_KEY_GENERATOR_REVIEW") ||
                code.equals("ORM_CUSTOM_TYPE_REVIEW") || code.equals("ORM_LOCK_CONTRACT_REQUIRED"))
            return "대상 DB와 ORM 공급자의 컬럼 선언, 키 생성, 타입 매핑 또는 잠금 계약을 확인하고 해당 Java 설정을 검토하세요.";
        if (code.equals("ORM_COLUMN_TRANSFORM_REQUIRED"))
            return "컬럼의 읽기식과 쓰기식을 함께 확인하세요. 대상 DB의 반환 타입, 쓰기 파라미터 위치와 저장 후 다시 읽은 값이 일치해야 합니다.";
        if (code.equals("ORM_CUSTOM_STATEMENT_REQUIRED"))
            return "Hibernate 사용자 SQL의 열 순서, 키·버전 조건, JDBC 인자 순서와 영향 행 수 검사를 대조하세요. 생성 SQL과 함께 재분석하세요.";
        if (code.equals("ORM_NATIVE_FRAGMENT_REQUIRED"))
            return "매핑의 SQL 조각을 포함하는 실제 조회를 확인하세요. 대상 방언의 별칭, 조인·필터 조건과 반환 타입을 대조한 뒤 재분석하세요.";
        if (code.equals("ORM_QUERY_EXPRESSION_REQUIRED"))
            return "동적 객체 쿼리의 문자열 조합을 확인하세요. 분기별 JPQL 또는 HQL과 실제 생성 SQL을 구분해 재분석하세요.";
        if (code.equals("ORM_FUNCTION_CONTRACT_REQUIRED"))
            return "ORM 함수 또는 네이티브 표현식의 인자·반환 타입과 NULL 처리를 확인하세요. 대상 방언의 함수 등록 및 생성 SQL을 대조한 뒤 다시 분석하세요.";
        if (code.startsWith("ORM_"))
            return "실제 ORM 공급자와 대상 DB 설정에서 생성되는 SQL과 바인딩을 확인하세요. 확인된 native SQL을 작업 경로에 추가해 재분석할 수 있습니다.";
        if (code.equals("SET_OPERATOR_VERSION_REQUIRED")) return "집합 연산자를 지원하는 원본과 대상의 실제 서버 버전을 지정하세요.";
        if (code.equals("WILDCARD_COLUMN_ORDER_REQUIRED")) return "양쪽 스키마의 전체 컬럼 선언과 순서를 제공하거나 조회 컬럼을 명시하세요.";
        if (code.equals("ROUTINE_IS_PROCEDURE_REVIEW")) return "해당 이름의 메타데이터는 프로시저입니다. 실제 호출 구문, IN/OUT 인자, 반환 결과와 대상 프로시저의 부작용을 확인하세요.";
        if (code.equals("SOURCE_OUTPUT_SCOPE_CONFLICT")) return "작업 입력을 보고서 출력 폴더 밖에 지정하고 다시 분석하세요.";
        if (code.equals("REFERENCE_INDEX_LIMIT")) return "참조 색인의 기호 수 또는 누적 문자열 한도를 초과했습니다. 매퍼와 호출자, 공통 조각, ORM 설정을 같은 범위에 유지하고 독립 모듈별로 나눠 재분석하세요. 참조가 필요한 파일의 변경은 보류됩니다.";
        if (code.equals("REFERENCE_FLOW_LIMIT")) return "호출·바인딩 조합의 기호 수 또는 누적 문자열 한도에 도달했습니다. 연결된 선언과 호출을 함께 유지하며 독립 모듈별로 나눠 재분석하세요.";
        if (code.equals("TEMPLATE_RENDER_CHANGED")) return "후보 XML에서 생성한 SQL이 검증한 경로와 다릅니다. 해당 매퍼의 trim·분기·공통 조각과 생성 SQL을 대조하세요.";
        if (code.startsWith("ORDER_LABEL_") || code.equals("ORDER_KEY_DUPLICATE"))
            return "정렬 키와 반환 컬럼의 대응 및 중복을 대조하세요. 이름이 충돌하면 고유한 별칭 또는 반환 순번을 지정하세요.";
        if (code.equals("ORDER_NULL_REWRITE_REQUIRED")) return "대상 기본 정렬에서 NULL의 위치가 달라집니다. 정렬식의 타입·평가 횟수와 NULL 우선순위를 확인하고 같은 키로 결과 순서를 대조하세요.";
        if (code.equals("MAPPER_ARGUMENT_NAME_REQUIRED"))
            return "매퍼의 @Param 이름과 SQL 바인딩 이름을 대소문자까지 확인하세요. 공급자 메서드의 지역 변수명은 매퍼 인자 이름을 대신할 수 없습니다.";
        if (code.equals("BIND_HANDLER_TYPE_CONFLICT") && subject.equals("SHARED_PROVIDER"))
            return "같은 SQL 공급자를 사용하는 다른 매퍼에서 타입 충돌이 발생했습니다. 해당 매퍼의 인자와 TypeHandler 설정을 확인하고 모든 호출자를 함께 재분석하세요.";
        if (code.equals("BIND_HANDLER_TYPE_CONFLICT")) return "호출자가 실제 전달하는 Java 타입과 매퍼 TypeHandler의 입력 타입이 다릅니다. 연결된 Java와 매퍼 위치를 확인하고 두 입력을 같은 범위로 재분석하세요.";
        if (code.equals("SCHEMA_PARSING_PROFILE_MISMATCH"))
            return "스키마를 읽을 때 사용한 DB·버전·세션 조건이 현재 요청과 다릅니다. 원본과 대상 각각의 실행 프로필로 DDL 또는 스냅샷을 다시 읽고 재분석하세요.";
        if (code.equals("SCHEMA_SNAPSHOT_CHANGED")) return "분석 중 동일 스키마 파일의 내용이 변경되었습니다. 스키마 파일을 고정한 뒤 전체 범위를 다시 분석하세요.";
        if (code.equals("SCHEMA_SNAPSHOT_HASH_MISMATCH")) return "수집 구조가 해시와 다릅니다. metadata로 다시 수집하고 사용자 계약만 별도로 추가하세요.";
        if (code.startsWith("SCHEMA_SNAPSHOT_")) return "수집 시각, 시스템 시계와 validUntil을 확인하고 만료된 스냅샷은 다시 수집하세요.";
        if (code.equals("SCHEMA_FOREIGN_KEY_CONTRACT_REQUIRED"))
            return "외래 키의 양쪽 테이블·열, 제약 이름, KEY_SEQ 순서와 갱신·삭제 동작을 확인하세요. 같은 시점에 수집한 스냅샷으로 다시 분석하세요.";
        if (code.equals("SCHEMA_JDBC_SESSION_ATTRIBUTE_MISMATCH"))
            return "스냅샷 environment의 session.* 값을 문자열로 제공하고 해당 파일의 원본·대상 세션 설정과 대조하세요. 확인할 수 없는 선택 항목은 null 대신 생략하고 다시 분석하세요.";
        if (code.equals("SCHEMA_JDBC_PROFILE_MISMATCH"))
            return "environment.version의 서버 버전, major·minor, SQL Server의 제품 연도와 빌드를 프로필과 대조하세요. 같은 서버에서 수집한 스냅샷으로 다시 분석하세요.";
        if (code.equals("SCHEMA_JDBC_PATCH_VERSION_UNCONFIRMED") || code.equals("SCHEMA_JDBC_VERSION_UNCONFIRMED"))
            return "environment.version에 서버 버전을 문자열로 제공하세요. 패치까지 지정한 프로필은 서버 패치 번호도 필요합니다. 드라이버 버전은 사용할 수 없습니다.";
        if (code.equals("SCHEMA_JDBC_PRODUCT_UNCONFIRMED"))
            return "스냅샷 environment.product에 수집한 실제 JDBC 제품명을 문자열로 제공하고 다시 분석하세요.";
        if (code.startsWith("SCHEMA_JDBC_")) return "스냅샷의 실제 서버 제품·버전을 요청한 방언 및 버전과 대조하세요. 올바른 연결로 metadata를 다시 수집한 뒤 같은 입력을 재분석하세요.";
        if (code.equals("MAPPER_INDEX_LIMIT")) return "매퍼 원문 또는 XML 노드가 색인 한도에 도달했습니다. 공통 조각과 소비 매퍼를 같은 범위에 유지하면서 독립 모듈별로 재분석하세요.";
        if (code.startsWith("PROGRESS_")) return "진행 리스너의 예외·지연 및 동일 세션 재진입 여부를 확인하세요. 분석 항목의 상태는 계획에서 확인하고 리스너 수정 후 재실행하세요.";
        if (code.equals("FORMAT_YEAR_BASIS_REVIEW")) return "Java와 SQL 포맷이 달력 연도와 주 기준 연도를 다르게 사용합니다. 연말·연초 값, locale과 calendar, TypeHandler의 실제 전달값을 비교한 뒤 같은 호출을 재분석하세요.";
        if (code.equals("LOCAL_PATH_REQUIRED")) return "기본 파일시스템의 로컬 경로를 사용하세요. 네트워크 공유 파일은 승인된 로컬 사본으로 지정하세요.";
        if (code.equals("SOURCE_ATTRIBUTES_UNCONFIRMED")) return "파일 속성과 하드링크 수를 확인할 수 없습니다. 파일시스템과 읽기 권한을 확인하고 재분석하세요.";
        if (code.equals("SOURCE_FILE_IDENTITY_CONFLICT")) return "여러 경로가 같은 실제 파일을 가리킵니다. 하드링크와 작업·참조 권한을 확인하고 독립된 파일 경로로 다시 분석하세요.";
        if (code.equals("SCHEMA_INPUT_INVALID") || code.equals("SCHEMA_READ_FAILED"))
            return "지정한 원본·대상 DDL 또는 메타데이터 파일의 경로, 읽기 권한 및 문법을 확인한 뒤 같은 옵션으로 재분석하세요.";
        if (code.equals("REFERENCE_DYNAMIC_ID_REQUIRED"))
            return "동적으로 결정하는 쿼리 ID의 가능한 값을 확인하세요. 호출부와 공통 접두사가 일치하는 매퍼 선언을 함께 분석하고, ID를 결정하는 상수 또는 분기 소스를 포함하세요.";
        if (code.equals("REFERENCE_INPUT_INTERNAL_FAILURE") || code.equals("REFERENCE_RESOLUTION_INTERNAL_FAILURE"))
            return "참조 분석 중 내부 오류가 발생해 관련 변경과 파일 적용을 차단했습니다. 원본을 보존하고 진단 코드와 오류 그룹을 확인한 뒤 수정된 엔진에서 같은 경로를 다시 분석하세요.";
        if (code.startsWith("REFERENCE_")) return "호출 또는 include가 사용하는 namespace·ID와 모듈 설정을 확인하세요. 대응 선언이 있는 파일을 -s 또는 -r에 포함해 다시 분석하세요.";
        if (code.equals("SOURCE_AUTHORITY_CONFLICT")) return "작업 경로와 참조 전용 경로가 겹칩니다. 두 범위를 분리한 뒤 같은 명령으로 재분석하세요.";
        if (code.equals("SOURCE_EXCLUDED_BY_RULE")) return "명시 입력과 겹치는 제외·포함 규칙, 확장자 필터를 확인하고 작업 범위를 다시 지정하세요.";
        if (code.equals("SOURCE_PROTECTED_PATH")) return "지정 경로가 Git 관리 영역이나 JSM 작업 자료에 속합니다. 실제 소스 파일 또는 폴더를 지정하세요.";
        if (code.equals("SOURCE_CHANGED")) return "탐색과 읽기 사이에 파일이 변경되었습니다. 저장·동기화가 끝난 뒤 같은 경로를 다시 분석하세요.";
        if (code.equals("INPUT_MEMORY_LIMIT") || code.equals("PATCH_MEMORY_LIMIT"))
            return "해당 파일을 작은 단위로 나누거나 JVM 최대 힙(-Xmx)을 늘린 뒤 다시 분석하세요. 단일 버퍼 한도는 최대 힙의 1/8입니다.";
        if (code.equals("DISCOVERY_FILE_LIMIT")) return "모든 작업·참조 경로에 필요한 limits.max-files를 지정하고 전체 범위를 다시 분석하세요.";
        if (code.equals("DISCOVERY_DIRECTORY_LIMIT")) return "탐색할 디렉터리 수를 확인하고 불필요한 하위 폴더를 제외하거나 limits.max-files를 늘려 다시 분석하세요.";
        if (code.equals("SOURCE_PATH_UNREPRESENTABLE")) return "운영체제에서 파일 이름을 원래 경로로 복원할 수 없습니다. 경로 인코딩과 파일 이름을 확인한 뒤 전체 범위를 다시 분석하세요.";
        if (code.equals("SOURCE_IDENTITY_UNAVAILABLE")) return "일반 파일인지 확인하고 파일 정보를 조회할 수 있는 경로에서 다시 분석하세요.";
        if (code.equals("SOURCE_READ_DENIED")) return "읽기 접근이 거부되었습니다. 실행 계정의 파일 읽기와 상위 폴더 접근 권한을 확인한 뒤 같은 경로로 다시 분석하세요.";
        if (code.equals("SOURCE_NOT_FOUND")) return "작업 디렉터리 기준의 경로와 파일 존재 여부를 확인하고 -s 또는 source.path를 수정해 다시 실행하세요.";
        if (code.equals("TEMPLATE_EXPANSION_LIMIT")) return "한 SQL에서 공통 조각·동적 태그·속성의 누적 처리 한도를 넘었습니다. 빈 조각을 포함해 반복 참조되는 include 경로를 확인하세요.";
        if (code.equals("TEMPLATE_DEPTH_LIMIT")) return "공통 SQL include와 동적 태그의 합산 중첩 깊이가 한도를 넘습니다. 참조 단계와 파싱 깊이 설정을 확인하세요.";
        if (code.equals("TEMPLATE_VARIANT_LIMIT")) return "동적 SQL 경로 수 또는 전체 길이가 한도를 넘습니다. 분기·반복 범위와 파일 크기 설정을 확인하세요.";
        if (code.equals("PATCH_BYTE_MISMATCH") || code.equals("PATCH_COORDINATE_MISMATCH") ||
                code.equals("PATCH_EVIDENCE_MISMATCH") || code.equals("PATCH_SOURCE_CONFLICT"))
            return "원본 바이트와 편집 구간의 증거가 일치하지 않습니다. 원본 파일과 인코딩 설정을 확인하고 새 계획을 생성하세요.";
        if (code.equals("PATCH_ENCODING_REQUIRED"))
            return "변경 내용을 원본 인코딩으로 정확히 저장할 수 없습니다. 대상 이름과 문자 표현을 확인하고 같은 파일의 변경안을 함께 재검증하세요.";
        if (code.equals("PATCH_SIZE_LIMIT")) return "변환 결과가 파일 크기 또는 JVM 힙에 따른 편집 버퍼 한도를 초과합니다. 독립된 SQL 단위로 파일을 나눈 후 재분석하세요.";
        if (code.equals("ENCODING_BOM_CHANGED")) return "변경 후 첫 바이트가 다른 인코딩 표식으로 인식됩니다. 원본의 첫 문자와 BOM, 첫 번째 변경 범위를 확인하고 다시 분석하세요.";
        if (code.equals("ENCODING_RULE_CONFLICT")) return "같은 파일에 다른 문자셋을 지정한 source.encodings 항목이 있습니다. 루트 기준 glob을 분리하거나 같은 문자셋을 지정해 다시 분석하세요.";
        if (code.endsWith("INTERNAL_FAILURE")) return "원본을 보존하고 파일·쿼리 ID와 진단 코드를 확인하세요. 재현 가능한 내부 결함은 엔진 수정 후 같은 입력으로 재분석하세요.";
        if (code.equals("TEXT_SUBSTRING_INDEX_CONTRACT_REQUIRED"))
            return "SUBSTR 시작점과 길이의 정수 범위 및 문자 단위를 확인하세요. 음수 시작점을 양수로 바꾸려면 모든 호출에서 TRIM 등 적용 후 문자 수와 시작점이 같아야 합니다.";
        if (code.equals("FORMAT_RUNTIME_MASK_DOMAIN_REQUIRED"))
            return "두 번째 인자의 생성 코드·TypeHandler와 가능한 DB 포맷 값을 확인하세요. 각 마스크의 대상 표현과 바인딩 순서를 대조한 뒤 다시 분석하세요.";
        if (code.equals("FORMAT_APPLICATION_INPUT_REQUIRED") || code.equals("FORMAT_INPUT_CALENDAR_AND_ERROR_REQUIRED"))
            return "첫 번째 인자의 Java 포맷·실제 전달 타입, 유효 날짜·시간대·오류 처리를 확인하세요. 기존 입력값을 유지하는 대상 SQL 표현을 검증하세요.";
        if (code.equals("XML_NAMESPACE_CONFLICT"))
            return "선택한 XML 경로에서 같은 접두사 또는 기본 네임스페이스가 여러 URI에 연결됩니다. key-paths를 구체화해 하나의 바인딩만 선택하세요.";
        if (code.equals("XML_SQL_NODE_BOUNDARY_REQUIRED"))
            return "선택한 XML 요소에 자식 태그나 분리된 텍스트가 있습니다. 단일 SQL 텍스트 또는 CDATA를 포함하는 요소나 @속성을 key-paths로 지정하세요.";
        if (code.equals("STRUCTURED_PATH_NOT_FOUND") || code.equals("STRUCTURED_PATH_REQUIRED"))
            return "source.formats에서 파일 glob과 key-paths를 지정하세요. 배열 인덱스 또는 한 단계 와일드카드 *를 사용한 뒤 다시 분석하세요.";
        if (code.equals("STRUCTURED_DUPLICATE_KEY") || code.equals("STRUCTURED_SHARED_VALUE"))
            return "중복 키 또는 YAML 앵커와 별칭이 가리키는 원본 값과 모든 참조 위치를 확인하세요.";
        if (code.equals("STRUCTURED_PROPERTY_ESCAPE")) return "표시된 properties 키 또는 값의 유니코드 이스케이프에 16진수 네 자리가 있는지 확인한 뒤 재분석하세요.";
        if (code.equals("JAVA_CONFIGURATION_AMBIGUOUS"))
            return "Java 선언과 설정 파일 확장자가 겹칩니다. Java 소스라면 실제 확장자를 확인하고 설정 파일이라면 source.formats에 형식과 key-paths를 지정해 재분석하세요.";
        if (code.equals("STRUCTURED_SQL_CONTAINER_AMBIGUOUS")) return "파일 사용처를 확인하세요. 파일 전체가 SQL이면 source.formats에 glob과 format: sql을 지정하고, 설정 값에 포함된 SQL이면 해당 key-paths를 지정해 재분석하세요.";
        if (code.equals("STRUCTURED_CONTINUATION_REVIEW")) return "SQL 변경 범위에서 properties 또는 YAML의 줄 연결 위치를 유지할 수 없습니다. 변경 전후의 문자 수와 들여쓰기를 확인하고 연결 경계를 SQL 토큰 밖으로 옮긴 뒤 재분석하세요.";
        if (code.startsWith("STRUCTURED_"))
            return "표시된 위치에서 설정 파일의 키와 값, 인용·줄 연결·이스케이프 및 선언한 경로를 확인하세요.";
        if (code.equals("EMBEDDED_SQL_CONTEXT_REQUIRED")) return "이 위치의 SQL 후보를 사용하는 코드와 경계를 확인하세요. 독립 SQL은 source.formats의 sql, 블록은 시작·종료 구분자를 지정해 다시 분석하세요.";
        if (code.equals("JAVA_PROVIDER_METHOD_REQUIRED")) return "공급자 type/value, method, 접근 범위, 오버로드와 인자를 확인하세요. 같은 파일의 public static String 메서드를 사용하세요. 인자가 여러 개라면 매퍼와 공급자에 중복 없는 @Param 이름과 일치하는 스칼라 타입을 지정하세요. 외부 공급자는 반환 SQL과 호출부를 함께 검토하세요.";
        if (code.equals("JAVA_PROVIDER_REFLECTION_REQUIRED"))
            return "공급자 클래스의 리플렉션 조회가 같은 메서드를 참조할 수 있습니다. 조회 이름과 호출처를 확인하고 매퍼 전용 메서드로 분리한 뒤 재분석하세요.";
        if (code.equals("JAVA_PROVIDER_RUNTIME_REQUIRED")) return "공급자가 반환하는 SQL을 분기별로 확인하세요. 런타임 조립 값과 바인딩을 확인한 뒤 해당 SQL을 별도 입력으로 분석하세요.";
        if (code.equals("FUNCTION_NAME_SESSION_REQUIRED") || code.endsWith("_FUNCTION_SESSION_REQUIRED"))
            return "함수명과 여는 괄호 사이의 공백·주석을 확인하세요. MySQL·MariaDB에서 실제 서버 버전과 IGNORE_SPACE를 포함한 세션 compatibility-mode를 확인하고 재분석하세요.";
        if (code.equals("JAVA_SQL_CONSUMER_REQUIRED")) return "문자열을 사용하는 JDBC·매퍼·Native SQL 호출 또는 다른 용도를 확인하고 호출 위치와 함께 검토하세요.";
        if (code.equals("PREDICATE_CONTRACT_CHANGED")) return "표시된 조건 순번과 피연산자 역할을 확인하세요. 입력·패턴·ESCAPE, 범위 경계, 바인딩 순서와 NULL 처리 차이를 확인한 뒤 다시 분석하세요.";
        if (code.equals("REGEXP_INPUT_DOMAIN_REQUIRED")) return "입력별 숫자 문자열 범위, NULL과 개행 포함 가능성을 확인하세요. 범위가 확인되지 않으면 원래 정규식을 유지합니다.";
        if (code.equals("REGEXP_PATTERN_DOMAIN_REQUIRED")) return "ASCII 숫자와 앵커, 반복 횟수를 확인하세요. 가변 반복은 [0-9] 뒤에 *, +, ?, {m,}, {m,n} 중 하나를 한 곳에만 사용하세요. 상한이 있으면 모든 입력 후보의 길이와 형식을 확인하세요.";
        if (code.startsWith("LIKE_CONCAT")) return "문자열 바인딩의 NULL·빈 값, 문자셋·collation, %·_·ESCAPE를 대조하세요. NULL을 빈 문자열로 보완하는 CONCAT 후보는 같은 조건과 바인딩 순서로 검증한 뒤 적용하세요.";
        if (code.startsWith("LIKE_") || code.startsWith("TEXT_CASE_") || code.startsWith("TEXT_COLLATION_"))
            return "양쪽 문자셋·collation, 대소문자 변환과 끝 공백, 검색 패턴의 ESCAPE 및 대괄호 규칙을 대조하세요.";
        if (code.equals("BIND_BINARY_DOMAIN_REQUIRED"))
            return "setBytes 또는 VARBINARY 타입으로 전달하는 배열의 최소·최대 바이트 수와 NULL 경로를 확인하고 호출부를 포함해 재분석하세요.";
        if (code.equals("BIND_BINARY_EMPTY_REQUIRED"))
            return "빈 바이트 배열이 SQL NULL과 구별되는지 양쪽 드라이버에서 확인하고 빈 배열을 전달하는 분기를 검토하세요.";
        if (code.equals("BINARY_BIND_DOMAIN_REQUIRED"))
            return "각 호출의 VARCHAR 바인딩에 동일한 바이트 길이의 짝수 자리 16진수 값이 전달되는지 확인하세요. NULL만으로는 반환 폭을 확정할 수 없습니다.";
        if (code.startsWith("BIND_TYPE")) return "해당 바인딩의 JDBC 타입·NULL 허용 여부와 실제 호출 지점을 확인한 뒤 다시 분석하세요.";
        if (code.equals("CUSTOM_PARAMETER_NAME_REQUIRED"))
            return "점으로 구분한 속성명과 숫자 첨자를 확인하세요. 이름은 128자 이내이며 실행식·음수·빈 첨자는 허용하지 않습니다.";
        if (code.equals("CUSTOM_PARAMETER_BOUNDARY_REQUIRED"))
            return "선언한 닫는 기호가 같은 줄에서 이름 바로 뒤에 오는지 확인하세요. 단일·이중 중괄호를 섞지 마세요.";
        if (code.equals("CUSTOM_PARAMETER_TYPE_REQUIRED"))
            return "source.parameter-styles의 types에 대소문자와 첨자가 일치하는 이름 및 INTEGER 같은 JDBCType을 지정하세요. 치환 형식에는 types를 지정할 수 없습니다.";
        if (code.equals("CUSTOM_PARAMETER_OPERATOR_CONFLICT"))
            return "DB 연산자나 시스템 변수와 사용자 파라미터의 시작 위치가 겹칩니다. 원래 구문과 접두사를 확인하고 구분 위치 또는 parameter-style을 조정한 뒤 다시 분석하세요.";
        if (code.equals("CUSTOM_PARAMETER_CLIENT_CONFLICT"))
            return "클라이언트 명령과 사용자 정의 표식이 같은 위치에서 시작합니다. 실제 실행 도구와 명령 위치를 확인하고 parameter-style의 접두사 또는 escape를 구분한 뒤 재분석하세요.";
        if (code.equals("CUSTOM_PARAMETER_DELIMITER_CONFLICT"))
            return "사용자 정의 파라미터의 중괄호 쌍과 접두사를 확인하고 클라이언트 DELIMITER가 구분자나 이름과 겹치지 않도록 하세요. 파일 형식의 parameter-style과 실제 스크립트 구분자를 대조하고 서로 겹치지 않는 설정으로 재분석하세요.";
        if (code.equals("CUSTOM_PARAMETER_MIXED_BINDING_REQUIRED"))
            return "사용자 정의 바인딩과 다른 표식이 섞였습니다. Java API에서 반복 이름과 ?를 포함한 전체 JDBC 바인딩 순서를 제공하거나 형식을 분리하세요.";
        if (code.equals("CUSTOM_PARAMETER_REPEAT_CONFLICT"))
            return "같은 명명 바인딩의 반복 위치에서 값 범위 또는 NULL 계약이 다릅니다. 호출부의 슬롯 순서와 각 위치의 근거를 확인하세요.";
        if (code.equals("CUSTOM_PARAMETER_TYPE_CONFLICT"))
            return "표식 위치의 JDBC 타입이 parameter-style의 선언과 다릅니다. 이름과 대소문자, 반복 순서, 호출부 setter를 대조하세요.";
        if (code.startsWith("CUSTOM_PARAMETER_"))
            return "해당 파일 형식의 parameter-style과 실제 프레임워크의 경계 문자를 확인하세요. 명명 바인딩의 JDBC 타입과 SQL CAST를 제공한 뒤 같은 경로를 재분석하세요.";
        if (code.startsWith("VARIABLE_DEFINITION")) return "이 변수에 도달하는 대입과 분기별 타입·범위를 확인하고 해당 SQL을 다시 분석하세요.";
        if (code.startsWith("OBJECT_MAPPING"))
            return "양쪽 스키마 정의와 실제 식별자를 확인하세요. 테이블·컬럼 매핑은 스키마까지 한정하고 충돌을 없애세요. 별표 조회의 반환명은 명시 컬럼으로 확인하세요.";
        if (code.startsWith("DATE_PARSE_"))
            return "4자리 연도와 월·일의 입력 폭, 명시 포맷 및 실제 유효 날짜를 확인하세요. 잘못된 날짜를 오류·NULL 중 어떻게 처리하는지도 대조하세요.";
        if (code.equals("JSON_NUMBER_FORMAT_REQUIRED") || code.equals("JSON_NUMBER_DOMAIN_REQUIRED"))
            return "JSON 숫자의 부호, 음의 0, 지수 표기, 소수 자릿수와 후행 0을 확인하세요. 양쪽 DB의 추출 문자열과 반환 폭을 대조하고 명시적 출력 형식을 검토하세요.";
        if (code.equals("JSON_BOOLEAN_FORMAT_REQUIRED"))
            return "JSON 불리언과 문자열을 구분하고 양쪽 DB에서 true·false의 반환 타입과 문자열 표기를 확인하세요.";
        if (code.equals("JSON_DOCUMENT_BIND_REQUIRED"))
            return "호출 지점마다 JSON 문서 인자의 문자열 후보와 SQL NULL 가능성을 확인하세요. 문서와 경로 바인딩을 분리하고 모든 후보를 함께 재분석하세요.";
        if (code.equals("JSON_PATH_CONTRACT_REQUIRED"))
            return "경로 조각과 바인딩별 키 후보, NULL 가능성, 대상 DB의 동적 경로 지원을 확인하세요. 음수 첨자는 모든 문서에서 배열 끝을 기준으로 같은 위치를 가리켜야 합니다. 다중 키 조건은 최상위 객체와 하나 이상 또는 전체 일치 여부를 확인하세요.";
        if (code.equals("JSON_PATH_CONTAINER_REQUIRED") || code.equals("JSON_PATH_CONTRACT_CHANGED"))
            return "각 문서에서 경로 단계별 객체 키와 배열 인덱스를 확인하세요. 구조가 다른 호출은 분리하고 동일 경로와 반환값을 대조하세요.";
        if (code.equals("JSON_UNICODE_REQUIRED"))
            return "JSON 키와 문자열의 유니코드 이스케이프를 확인하세요. 상위·하위 서로게이트를 올바른 순서로 짝지어야 합니다.";
        if (code.equals("JSON_DOCUMENT_VALUE_LIMIT"))
            return "JSON 값과 컨테이너 수가 JVM 최대 힙에 따른 문서 한도를 초과했습니다. 참조 관계를 보존한 작은 입력으로 나누어 다시 분석하세요.";
        if (code.equals("JSON_DOCUMENT_DEPTH_LIMIT"))
            return "JSON 객체와 배열의 중첩 깊이가 허용 범위를 넘었습니다. 중첩 구조와 입력 파일 형식을 확인하세요.";
        if (code.equals("JSON_DUPLICATE_KEY_REQUIRED"))
            return "같은 JSON 객체 안에서 이스케이프 해석 후 이름이 같은 키를 하나로 정리하고 다시 분석하세요.";
        if (code.startsWith("JSON_"))
            return "JSON 문서의 유효성, 중복 키, 배열 인덱스와 실제 반환 타입을 확인하세요. 누락·JSON null·SQL NULL에 대한 양쪽 DB의 반환 규칙도 대조하세요.";
        if (code.equals("STRING_AGGREGATE_PROFILE_REQUIRED") || code.equals("TEMPORAL_DIFFERENCE_PROFILE_REQUIRED"))
            return "원본과 대상의 DB 제품 및 실제 서버 버전을 지정하고 해당 함수의 버전별 지원 조건을 확인하세요.";
        if (code.equals("STRING_AGGREGATE_DISTINCT_DOMAIN_REQUIRED"))
            return "DISTINCT 집계의 입력과 ORDER BY에 동일한 이진 정렬 컬럼을 사용했는지 확인하세요. 문자셋과 PRINTABLE_ASCII_KEY 근거가 없으면 중복 제거 결과를 수동 대조하세요.";
        if (code.equals("STRING_AGGREGATE_SEPARATOR_REQUIRED"))
            return "구분자의 VARCHAR 바인딩과 모든 호출 경로의 길이·NULL·빈 문자열을 확인하세요. GROUP_CONCAT의 SEPARATOR에는 바인딩을 옮기지 않습니다.";
        if (code.equals("STRING_AGGREGATE_LIMIT_REQUIRED"))
            return "Oracle LISTAGG와 SQL Server STRING_AGG는 외부 CAST 전의 바이트 한도를 확인하세요. MySQL 또는 MariaDB의 group_concat_max_len 실제 바이트 한도를 해당 세션의 group-concat-max-len에 지정하세요. 구분자를 포함한 최대 길이가 한도를 초과하면 행 수나 입력 길이의 근거를 확인하세요.";
        if (code.startsWith("STRING_AGGREGATE_"))
            return "문자열 집계의 그룹별 행 수 상한, 정렬 키의 유일성 및 NULL 허용 여부, 구분자와 반환 길이를 확인하세요. 입력 열의 문자 폭과 빈 문자열 처리 근거를 보완한 뒤 재분석하세요.";
        if (code.startsWith("TEMPORAL_TRUNCATION_"))
            return "시간대 없는 TIMESTAMP와 DATETIME2의 자릿수 및 대상 버전을 확인하세요. 주 단위는 월요일 시작 ISO_WEEK에만 대응합니다. SQL Server 입력에는 밀리초 3자리, 마이크로초 6자리 이상이 필요하며 반환 타입은 절삭 후 남는 값을 보존해야 합니다.";
        if (code.startsWith("TEMPORAL_DIFFERENCE_"))
            return "시작·종료 값과 단위를 확인하세요. 자정 등 단위 경계를 지난 횟수와 온전히 경과한 단위 수가 일치하는지, 정수 및 반환 타입 범위를 넘지 않는지 확인한 뒤 재분석하세요.";
        if (code.equals("TEMPORAL_SHIFT_OFFSET_REQUIRED"))
            return "간격의 정수 타입과 최솟값·최댓값을 확인하세요. 단위 변환 후 절댓값은 999,999,999 이하여야 하며 대상의 리터럴 자릿수 제한과 바인딩 지원도 확인해야 합니다.";
        if (code.equals("TEMPORAL_SHIFT_RANGE_REQUIRED"))
            return "입력 날짜와 간격의 양쪽 끝값을 함께 확인하세요. 이동 후 연도가 1583~9998 범위인지 대조하고 실제 컬럼·바인딩 범위를 제공한 뒤 재분석하세요.";
        if (code.startsWith("TEMPORAL_SHIFT_") || code.startsWith("TEMPORAL_FIELD_"))
            return "입력의 날짜·시간 타입과 소수 초, 추출 단위 또는 정수 간격, 월말 처리와 대상 DB 버전을 확인하세요.";
        if (code.equals("XML_FUNCTION_CONTRACT_REQUIRED"))
            return "문서와 조각의 구분, 경로 언어와 네임스페이스, 다중 노드·빈 결과·잘못된 XML 처리 및 반환 타입을 대조하세요.";
        if (code.equals("SESSION_FUNCTION_CONTRACT_REQUIRED")) {
            if (subject.equals("GENERATED_KEY_STATE"))
                return "동일 연결의 선행 INSERT, 키 발급 순서, 인자에 의한 상태 변경과 오류 후 반환값을 확인하세요.";
            if (subject.equals("SESSION_WRITE"))
                return "설정 변경이 현재 트랜잭션과 연결 중 어디까지 유지되는지 확인하고 이후 조회와 함께 검증하세요.";
            return "연결 풀 재사용, 세션 초기화, 호출 권한, 설정 누락 시 NULL·오류와 반환 타입을 대조하세요.";
        }
        if (code.equals("RANDOM_STATE_CONTRACT_REQUIRED") && subject.equals("RANDOM_SEED"))
            return "난수 상태를 변경하는 호출과 후속 난수 생성의 순서, 연결 재사용 및 초기화 시점을 확인하세요.";
        if (code.equals("RANDOM_STATE_CONTRACT_REQUIRED") && (subject.startsWith("UUID_") ||
                subject.equals("GUID_RAW") || subject.equals("UNIQUEIDENTIFIER")))
            return "식별자 생성 횟수와 고유성 범위, 반환 타입·길이·바이트 순서 및 수신 필드를 확인하세요. 비교용 식별자는 독립 시험에서 고정하세요.";
        if (code.equals("RANDOM_STATE_CONTRACT_REQUIRED"))
            return "난수·식별자 생성기의 시드, 세션 상태, 행별 호출 횟수와 정렬 영향을 확인하세요. 재현 가능한 입력을 별도로 전달한 뒤 다시 분석하세요.";
        if (code.equals("CLOCK_ZONE_REQUIRED"))
            return "세션 시각의 timezone을 확인하세요. UTC 변환에는 UTC 설정이 필요합니다. MySQL·MariaDB 사이에서 현지 시각을 유지하려면 양쪽의 실제 고정 시차가 일치해야 합니다.";
        if (code.equals("CIVIL_ROUTINE_RANGE_INVALID"))
            return "함수와 프로시저의 civilRange에서 시작일과 종료일의 실제 날짜, 순서, 선언된 반환 타입의 범위를 대조한 뒤 스키마를 다시 분석하세요.";
        if (code.equals("CLOCK_TIME_RANGE_INVALID"))
            return "TIME 열과 함수·프로시저의 timeRange에 하루 안의 min·max 시각을 HH:mm:ss 또는 소수 초 포함 형식으로 지정하세요. JDBC TIME 타입과 소수 초 정밀도를 대조하세요.";
        if (code.startsWith("CLOCK_"))
            return "문장 제출 단위, 서버 시각 재정의 여부, 호출·문장·트랜잭션의 평가 시점과 UTC 및 소수 초 정밀도를 확인하세요.";
        if (code.equals("TRANSACTION_ROW_LOCK_CONTRACT_REQUIRED")) {
            String advice=subject.contains("SKIP_LOCKED")?"다른 세션이 잠근 행을 건너뛸 때 누락·재선택되는 행을 확인하세요.":
                    subject.contains("NOWAIT")?"잠금 충돌 시 즉시 반환되는 오류와 재시도 처리를 확인하세요.":
                    subject.contains("TIMED_WAIT")?"잠금 대기 시간의 단위와 만료 시 오류 처리를 확인하세요.":
                    "동시 세션의 잠금 충돌과 대기·오류 처리를 확인하세요.";
            return advice+" 원본과 대상의 잠금 강도, 대상 테이블 및 해제 시점을 대조하세요."+
                    (subject.endsWith("_PAGED")?" 정렬·행 제한 전후에 잠그는 행도 확인하세요.":"");
        }
        if (code.equals("TRANSACTION_SESSION_CONTRACT_REQUIRED")) {
            StringBuilder action=new StringBuilder();
            if (subject.contains("AUTOCOMMIT") || subject.contains("IMPLICIT_START"))
                action.append("연결의 자동 커밋과 암묵적 시작 여부를 확인하세요. ");
            if (subject.contains("ISOLATION") || subject.contains("ACCESS_MODE") || subject.contains("DEFERRABLE"))
                action.append("격리 수준, 읽기 전용 여부와 적용 시점이 일치하는지 확인하세요. ");
            if (subject.contains("LOCK"))
                action.append("잠금 범위, 대기 단위, 만료와 해제 조건을 대조하세요. ");
            if (subject.contains("ERROR_HANDLING"))
                action.append("오류 후 문장과 트랜잭션의 롤백 범위를 대조하세요. ");
            if (subject.contains("COMPLETION"))
                action.append("종료 후 자동 체인과 연결 해제 여부를 확인하세요. ");
            return action.append("세션 설정과 후속 SQL을 같은 연결 범위에서 다시 분석하세요.").toString();
        }
        if (code.equals("TRANSACTION_BEGIN_REQUIRED") && subject.equals("DDL_IMPLICIT_COMMIT"))
            return "앞선 DDL의 암묵적 커밋으로 트랜잭션과 저장점이 종료됐습니다. DDL 전후의 작업 경계를 나누고 새 트랜잭션과 저장점이 필요한 위치를 확인하세요.";
        if (code.equals("TRANSACTION_BODY_CONTRACT_REQUIRED")) {
            if (subject.equals("DDL_COMMIT_BOUNDARY"))
                return "DDL 전후에 암묵적 커밋이 발생하는지, 저장점과 스키마 변경을 롤백할 수 있는지 양쪽에서 확인하세요.";
            if (subject.equals("WRITE_ROLLBACK"))
                return "변경 행, 트리거, 잠금과 오류 발생 시 문장 및 전체 트랜잭션의 롤백 범위를 대조하세요.";
            if (subject.equals("ROUTINE_SIDE_EFFECTS"))
                return "호출 대상의 내부 커밋, 별도 트랜잭션, 예외 전파 및 쓰기 효과를 확인하세요.";
            return "본문의 조회 대상, 격리 수준 및 오류가 종료 시점까지 미치는 영향을 확인하세요.";
        }
        if (code.equals("TRANSACTION_SAVEPOINT_REUSE_REQUIRED"))
            return "같은 이름의 저장점을 다시 선언하면 이전 저장점의 수명이 달라질 수 있습니다. 양쪽 버전과 해제·롤백 순서를 확인하고 별도 이름을 사용하세요.";
        if (code.equals("TRANSACTION_ACCESS_MODE_REQUIRED"))
            return "시작문의 READ ONLY 또는 READ WRITE 모드를 대상에서 유지할 수 있는지 확인하세요. 세션이나 애플리케이션이 접근 모드를 관리한다면 해당 실행 경계를 함께 검토하세요.";
        if (code.equals("TRANSACTION_CONTEXT_UNCERTAIN"))
            return "앞선 명령이나 실패한 SQL 이후 세션과 저장점 상태를 확인할 수 없습니다. 배치 반복, 연결 전환 및 오류 처리 방식을 확인하고 독립 실행 범위를 다시 분석하세요.";
        if (code.startsWith("TRANSACTION_"))
            return "기존 트랜잭션 유무, 시작·종료 범위, 중첩 및 세이브포인트를 확인하세요. 스크립트가 전체 경계를 소유하면 migration.transaction-scope에 script를 지정해 다시 분석하세요.";
        if (code.startsWith("TEXT_UNICODE_") || code.equals("TEXT_FUNCTION_CHARACTER_UNIT_REQUIRED"))
            return "양쪽 DB의 연결·저장·반환 문자셋과 CHAR·VARCHAR의 길이 단위를 확인하세요. 확인된 값은 migration.from-text-width와 to-text-width에 지정하세요. 함수가 결합 문자와 보조 문자를 세는 방식도 대조하세요.";
        if (code.startsWith("TEXT_FIXED_WIDTH_"))
            return "원본과 대상이 같은 CHAR 타입을 반환하고 선언 폭까지 공백을 채우는지 확인하세요. 초과 입력의 절삭·오류 동작도 대조하세요.";
        if (code.startsWith("TEXT_LENGTH_UNIT") || code.startsWith("TRIM_CHARACTER"))
            return "내부 함수의 출력 길이, 문자·바이트 단위, 빈 문자열·후행 공백 처리와 대상 문자셋을 대조하세요.";
        if (code.startsWith("NUMERIC_FORMAT_LOCALE")) return "원본 숫자 포맷의 소수점·그룹 구분자와 두 DB의 숫자 표시 세션을 확인하세요.";
        if (category(code).equals("ENGINE_COVERAGE"))
            return "이 구간의 엔진 규칙이 부족합니다. 원본을 보존하고 표시된 구문을 수동 대조한 뒤 규칙 보완 후 재분석하세요.";
        if (code.equals("FORMAT_WEEKDAY_SESSION_REQUIRED") || code.equals("FORMAT_WEEKDAY_NUMBERING_REQUIRED"))
            return "실제 DB 세션에서 한 주의 첫 요일과 요일 번호의 시작값을 확인하세요. 날짜 포맷의 D·ID·%w는 같은 요일에도 다른 값을 낼 수 있습니다.";
        if (code.equals("CANCELLED"))
            return "취소된 작업의 적용 상태를 확인하세요. 복구가 필요한 파일을 먼저 복구한 뒤 같은 입력으로 다시 분석하세요.";
        if (code.equals("SCRIPT_BOUNDARIES_CHANGED") || code.equals("CLIENT_CONTINUATION_REQUIRED"))
            return "문장 끝의 개행, 한 줄 주석, GO·DELIMITER·슬래시 명령과 배치 경계를 대조하고 원본 클라이언트 설정으로 다시 분석하세요.";
        if (code.equals("TOKEN_ATTACHMENT_CHANGED") || code.equals("TOKEN_BOUNDARY_CHANGED") || code.equals("TRIVIA_OR_BIND_CHANGED"))
            return "주석 바로 앞뒤의 토큰, 공백과 개행, 힌트 적용 대상, 바인드 순번을 원문과 대조하세요. 해당 구간의 변경을 보류하세요.";
        if (code.startsWith("PATCH_") || code.equals("QUERY_RANGE_OVERLAP") || code.endsWith("_SOURCE_MISMATCH"))
            return "적용을 보류하고 원본 파일의 변경 여부, 겹치는 편집 범위와 규칙별 허용 범위를 대조하세요. 원본에서 계획을 다시 생성하세요.";
        if (code.startsWith("UNCLOSED") || code.equals("INVALID_Q_QUOTE"))
            return "문자열·식별자·블록 주석의 닫는 기호와 원본 방언의 인용 규칙을 확인하세요. 개행을 유지한 채 문장 경계를 다시 확인하세요.";
        if (parseFailure(code) && !code.endsWith("_LIMIT"))
            return "표시 지점 직전의 괄호, 쉼표와 구문 끝을 확인하세요. 동적 분기에서 빠진 인자, 원본 DB 버전과 클라이언트 명령을 확인한 뒤 다시 분석하세요.";
        if (code.startsWith("CTE_") || code.startsWith("NESTED_CTE_"))
            return "WITH 선언 순서, 중첩 범위, 이름 충돌, 컬럼 목록과 각 SELECT의 열 수를 대조하세요. 두 DB 버전에서 참조 가능한 위치를 확인하세요.";
        if (code.startsWith("SET_") || code.equals("PROJECTION_COUNT_CHANGED"))
            return "각 SELECT의 반환 열 수·순서·타입과 첫 조회의 별칭을 맞추고 집합 연산 순서, 괄호와 ALL의 중복 처리 차이를 확인하세요.";
        if (code.startsWith("GROUP_") || code.startsWith("HAVING_"))
            return "그룹 키와 SELECT·HAVING의 비집계 식을 대조하세요. 별칭이 같은 원본 컬럼을 가리는지 확인하고 필요하면 원본 식을 명시하세요.";
        if (code.startsWith("JOIN_"))
            return "조인 종류와 좌우 키를 확인하세요. 외부 조인의 ON 조건을 WHERE로 이동하면 NULL 보존 행이 달라질 수 있습니다.";
        if (code.startsWith("BITWISE_"))
            return "양쪽 정수의 폭과 부호, 음수의 상위 비트 확장 및 연산자 우선순위를 확인하세요. 필요한 괄호와 정수 타입을 명시하세요.";
        if (code.startsWith("BINARY_"))
            return "원본 바이트 수와 16진수 자릿수, 접두사, 변환 스타일 및 고정 길이 패딩을 대조하세요. JDBC 수신 바이트도 비교하세요.";
        if (code.startsWith("NUMERIC_"))
            return "숫자 포맷의 0·9 자리 수와 부호, 소수점, 천 단위, FM을 확인하세요. 최대값과 음수에서 반올림·공백·표시 폭이 유지되는지 대조하세요.";
        if (code.startsWith("ARITHMETIC_") || code.startsWith("SIGNED_") || code.startsWith("DECIMAL_") ||
                code.equals("INTEGER_OVERFLOW") || code.equals("EXPLICIT_DECIMAL_DOMAIN_REQUIRED"))
            return "각 피연산자의 부호, precision과 scale 및 중간값의 범위를 확인하세요. 최종 CAST 이전에 발생하는 오버플로도 대조하세요.";
        if (code.startsWith("BIND_"))
            return "호출부의 바인드 순번, JDBC 타입, NULL 전달 방식과 SQL 인자의 타입을 확인하세요. 형식이 불명확하면 해당 위치의 CAST를 검토하세요.";
        if (code.startsWith("DDL_") || code.startsWith("SCHEMA_"))
            return "양쪽의 스키마 소유자, 컬럼 순서와 타입, NULL 허용 여부와 제약 조건을 대조하세요. 최신 DDL이나 메타데이터를 제공하고 의존 SQL을 함께 재분석하세요.";
        if (code.startsWith("TEXT_"))
            return "문자열의 선언 길이와 실제 문자·바이트 수, 빈 문자열과 후행 공백, JDBC 반환 타입을 대조하세요.";
        if (code.startsWith("FORMAT_")) return "입력 타입, 원본 출력 형식과 소수 초 자릿수, 세션 설정을 확인하고 같은 값으로 비교하세요.";
        if (code.contains("FUNCTION")) return "원본·대상 함수의 스키마, 인자와 반환 타입, NULL·예외·부작용 계약을 대조하세요.";
        if (code.contains("MAPPER") || code.contains("TEMPLATE") || code.contains("FRAMEWORK") || code.contains("FRAGMENT") || code.contains("DATABASE_ID"))
            return "매퍼 ID와 참조 선언, 프레임워크 버전, 각 분기의 실제 SQL·바인딩 목록을 대조하세요.";
        if (code.contains("HINT") || code.contains("COMMENT") || code.contains("SESSION"))
            return "원본과 대상 버전·세션에서 주석의 활성 조건, 적용 대상과 실행되는 SQL을 확인하세요.";
        if (code.equals("ENCODING_INVALID"))
            return "표시 위치의 원본 바이트와 BOM·인코딩 선언을 확인하세요. 저장 도구에서 실제 문자셋을 확인한 뒤 source.encodings에 파일별로 지정하세요. EUC-KR·MS949는 후보이며 자동 재시도하지 않습니다.";
        if (code.equals("XML_ENCODING_REQUIRED")) return "BOM과 인코딩 선언이 없습니다. 실제 바이트 순서를 확인하고 source.encodings에 UTF-16LE 또는 UTF-16BE를 지정하세요.";
        if (code.equals("ENCODING_NUL_CHARACTER"))
            return "디코딩한 본문에 NUL 문자가 있습니다. 바이너리 여부와 BOM을 확인하고 UTF-16 파일에 BOM이 없으면 실제 바이트 순서를 source.encodings에 지정하세요.";
        if (code.contains("ENCODING")) return "BOM 및 선언과 일치하는 입력 인코딩을 지정하세요.";
        if (code.endsWith("_LIMIT")) return "입력 크기와 범위를 확인하고 독립된 파일 또는 SQL 단위로 다시 분석하세요.";
        if (code.startsWith("SOURCE_LINK") || inputRead(code)) return "루트 내부의 일반 파일과 읽기 권한을 확인하세요.";
        if (code.contains("RELATION")) return "조회 대상의 스키마, 컬럼 타입과 정렬·행 수 계약을 확인하세요.";
        if (code.contains("FORMAT_RULE") || code.contains("EXTRACTOR")) return "파일 형식과 SQL 경로를 확인하세요. 해당 추출 경로의 구현이 필요합니다.";
        return resolution(code);
    }

    // Keep a concrete recovery path even for a new diagnostic in an existing
    // family. Never include exception text, input values or generated SQL.
    private static String resolution(String code) {
        String category=category(code);
        if ("INTERNAL_DEFECT".equals(category) || "ENGINE_COVERAGE".equals(category))
            return "원문을 유지하고 진단 코드·발생 단계·위치와 비식별 재현 입력을 전달하세요. 엔진 보완 후 동일한 입력과 참조 범위로 재분석하세요.";
        if (code.startsWith("SOURCE_PROFILE_") || code.startsWith("JDBC_") ||
                code.startsWith("DIALECT_") || code.startsWith("ANSI_") || code.startsWith("QUOTED_"))
            return "해당 파일에 적용되는 migration.profiles와 실제 DB 종류·버전·세션 설정을 대조하세요. 로컬 스키마의 제품과 버전을 확인하고 충돌하는 프로필을 분리하세요.";
        if (code.startsWith("BLOCK_") || code.startsWith("INCLUDE_") || code.equals("SOURCE_FORMAT_REQUIRED"))
            return "파일 형식의 시작·종료 구분자, 쿼리 ID와 공통 조각 참조를 대조하세요. 중복 선언을 구분하고 참조 파일을 분석 범위에 포함하세요.";
        if (code.startsWith("XML_"))
            return "원본 XML의 선언 인코딩, 태그 짝, CDATA와 엔티티 경계를 확인하세요. 원문 좌표와 일치하지 않는 변경은 제외하고 매퍼와 참조 조각을 함께 재분석하세요.";
        if (code.startsWith("JAVA_") || code.startsWith("BRANCH_"))
            return "해당 Java 문장의 문자열 생성 위치와 SQL 호출을 연결하고 분기별 타입·이스케이프·바인딩을 확인하세요. 동적 대입을 확정할 수 없으면 해당 호출을 수동 검토하세요.";
        if (code.startsWith("YAML_") || code.startsWith("CONFIGURATION_") || code.startsWith("REQUEST_"))
            return "init-config로 별도 예제를 만들고 키 이름·자료형·필수 경로와 CLI 중복 지정을 대조하세요. 실제 입력에는 기존 설정을 보완해 사용하세요.";
        if (code.startsWith("JOURNAL_") || code.startsWith("RECOVERY_") || code.startsWith("COMMIT_") ||
                code.startsWith("STAGED_") || code.startsWith("WRITE_") || code.equals("SOURCE_OR_BACKUP_HASH_MISMATCH"))
            return "추가 적용을 중지하고 저널·백업과 현재 파일을 보존하세요. 원래 작업 루트와 파일 해시를 대조하고 일치할 때만 해당 저널로 recover를 실행하세요.";
        if (code.startsWith("GIT_"))
            return "해당 저장소의 작업 트리·인덱스·HEAD와 Git 속성을 대조하세요. 기존 변경을 보존하고 겹치는 구간을 정리한 뒤 새 계획을 만드세요.";
        if (code.startsWith("REPORT_") || code.startsWith("OUTPUT_") || code.startsWith("EXPORT") ||
                code.startsWith("PRIVATE_") || code.startsWith("ATOMIC_") || code.endsWith("SYNC_UNAVAILABLE"))
            return "출력 부모 경로의 쓰기 권한·소유자·남은 공간과 파일시스템 지원을 확인하세요. 기존 결과를 덮어쓰지 말고 작업 루트 밖의 새 로컬 경로를 사용하세요.";
        if (code.startsWith("PLAN_") || code.startsWith("APPLY_") || code.startsWith("EVIDENCE_") ||
                code.startsWith("VERIFICATION_") || code.startsWith("PREVIEW_"))
            return "저장 계획과 현재 입력·설정·스키마·참조 파일을 대조하세요. 달라진 계획은 적용하지 말고 같은 범위로 convert --dry-run을 실행한 뒤 새 결과를 검토하세요.";
        if (code.startsWith("SOURCE_") || code.startsWith("FILE_") || code.startsWith("INPUT_") ||
                code.startsWith("EXCLUDE_") || code.startsWith("MODULE_"))
            return "지정한 작업·참조 경로와 실제 파일의 경계, 읽기 권한, 제외 규칙 및 변경 여부를 확인하세요. 입력을 고정한 뒤 같은 경로를 다시 분석하세요.";
        if (code.startsWith("PRIMARY_") || code.startsWith("FOREIGN_") || code.startsWith("UNIQUE_") ||
                code.startsWith("TABLE_") || code.startsWith("DERIVED_"))
            return "양쪽 로컬 DDL에서 테이블 소유자, 키 열의 순서와 NULL 제약, 참조 방향을 대조하세요. --schema-source와 --schema-target에 해당 정의를 지정해 의존 SQL을 함께 분석하세요.";
        switch (category) {
            case "CONTRACT_CONFLICT": case "CONTRACT_MISMATCH":
                return "변경을 적용하지 말고 원본과 후보의 바인딩 순서·반환 타입·NULL 및 오류 조건을 대조하세요. 차이가 있는 식은 수동으로 수정하고 같은 입력으로 검증하세요.";
            case "SYNTAX_DIAGNOSTIC":
                return "해당 문장의 인용 부호·괄호·구분자와 원본 방언 버전을 확인하세요. 클라이언트 지시문을 구분하고 문장 경계를 복원한 뒤 다시 분석하세요.";
            case "RESOURCE_LIMIT":
                return "해당 입력의 크기와 동적 경로 수를 설정 한도와 대조하세요. 공통 참조를 유지하면서 독립된 입력 단위로 나눠 재분석하세요.";
            default:
                return "표시된 위치에서 입력 타입·값 범위와 대상 반환 계약을 대조하세요. 로컬 스키마와 호출자 근거를 보완하거나 해당 SQL을 원문으로 유지하고 수동 이전하세요.";
        }
    }
}
