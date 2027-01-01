package io.utililabs.jsm.sql;

import java.util.*;

/** The planner and catalog commands refer to the same rule metadata. */
public enum Rule {
    TRANSACTION_CONTROL("script.transaction-control","스크립트 트랜잭션 제어","스크립트가 트랜잭션을 소유하며 시작·종료와 세이브포인트 범위가 확인되어야 합니다.",
            "TRANSACTION SAVEPOINT?","TRANSACTION","BOUNDARY SAVEPOINT_SCOPE LOCKS",
            "대상 제어 구문의 실행 순서와 주석·문장 경계를 대조합니다.", "DialectVerifierTest.scriptTransactionControlPreservesSavepointScope",
            "DialectVerifierTest.redeclaredSavepointsUseTheSameLifetimeOnBothSides",
            "DialectVerifierTest.persistentDdlEndsOnlyMatchingTransactionScopes",
            "DialectVerifierTest.observedSavepointPolicyRequiresALivePriorDeclaration"),
    MAPPED_OBJECT("name.mapped-schema-object","스키마 객체 매핑","설정한 대상 이름과 컬럼 타입 및 참조 범위가 확인되어야 합니다.",
            "IDENTIFIER SCOPE","QUALIFIED_NAME","CASE_FOLDING NAME_COLLISION RESOLUTION",
            "대상 관계의 스키마·테이블·컬럼과 표현식 소유 범위를 대조합니다.","DialectVerifierTest.objectMappingsPreserveScopeAndResultLabels"),
    MAPPED_WILDCARD("name.mapped-wildcard","별표 조회의 반환명","대상 SELECT 목록 문법과 각 열의 소유 관계, 원본 컬럼 순서 및 컬럼 매핑을 확인합니다.",
            "QUALIFIER? WILDCARD","PROJECTION","COLUMN_ORDER LABEL TYPE NULLABILITY",
            "대상 컬럼별 원본 반환명과 순서·타입·NULL 가능성을 확인합니다.","DialectVerifierTest.qualifiedWildcardPreservesMappedLabelsAndTrivia"),
    PROJECTION_LABEL("name.mapping-result-label","매핑된 컬럼의 반환명","원본 반환명의 대소문자·순서와 대상 컬럼 타입이 확인되어야 합니다.",
            "EXPRESSION ALIAS?","COLUMN_LABEL","CASE_FOLDING COLUMN_ORDER",
            "대상 컬럼의 이름과 원래 반환 레이블을 대조합니다.","DialectVerifierTest.objectMappingsPreserveScopeAndResultLabels"),
    DDL_TYPE("ddl.column-type","테이블 컬럼 타입","양쪽이 같은 숫자 범위와 정밀도를 표현해야 합니다.",
            "NUMERIC PRECISION SCALE","COLUMN_TYPE","RANGE ROUNDING",
            "대상 테이블의 컬럼 순서, 타입과 제약을 다시 확인합니다.","DialectVerifierTest.tableDefinitionsPreserveFiniteNumberDomainsAndKeys"),
    DDL_FINITE("ddl.finite-numeric-domain","유한 숫자 도메인","정밀도가 정해진 숫자 컬럼의 NULL과 유한 값 범위가 유지되어야 합니다.",
            "DECIMAL CHECK","FINITE_DECIMAL","NON_FINITE RANGE",
            "정확한 컬럼과 상한에 연결된 제약을 대상 방언에서 다시 확인합니다.","DialectVerifierTest.tableDefinitionsPreserveFiniteNumberDomainsAndKeys"),
    DDL_ADD_COLUMN("ddl.add-column-syntax","컬럼 추가 구문","기존 테이블 선언과 새 숫자 컬럼의 NULL 및 저장 범위가 확인되어야 합니다.",
            "TABLE COLUMN","APPENDED_COLUMN","INHERITANCE COLUMN_ORDER DEFAULT",
            "대상 테이블 범위와 새 컬럼의 타입·NULL·순서를 대조합니다.","DialectVerifierTest.alterAddsOnlyTheDeclaredNullableColumn"),
    DDL_NULLABILITY("ddl.explicit-nullability","컬럼 NULL 허용","암묵적 NULL 허용 컬럼을 세션 설정에 따른 대상에 옮길 때 적용합니다.",
            "COLUMN CONSTRAINT","NULLABILITY","SESSION_DEFAULT NULL",
            "NULL 지정과 기본키 위치를 대조합니다.","DialectVerifierTest.numericDefaultsAndNullabilityStayIndependent"),
    DDL_COMMENT("ddl.object-comment","객체 설명 DDL","같은 테이블에 같은 문자열을 설정하는 DDL이며 주변 SQL 주석은 원본 위치에 유지해야 합니다.",
            "OBJECT STRING","COMMENT","ENCODING LENGTH OBJECT_IDENTITY",
            "대상 DDL의 객체 종류·이름·문자열과 수정 범위 밖 원문을 대조합니다.","DialectVerifierTest.objectCommentsKeepTheirTargetAndText"),
    DDL_SEQUENCE("ddl.sequence-allocation","시퀀스 범위와 할당","시작값, 증감 폭, 한계, 순환과 캐시 동작이 확인되어야 합니다.",
            "SEQUENCE_OPTIONS","SEQUENCE","RANGE CYCLE CACHE",
            "대상 시퀀스 선언의 이름과 생성 값 계약을 대조합니다.","DialectVerifierTest.sequenceDefinitionsPreserveAllocationAndBounds",
            "DialectVerifierTest.sequenceBoundsUseTheSignedDomainWithoutOverflow",
            "DialectVerifierTest.scriptSequenceDeclarationsFeedOnlyLaterVerifiedCalls"),
    DDL_INDEX("ddl.ordered-secondary-index","정렬 인덱스","테이블·키 타입과 정렬 순서, 인덱스 이름의 범위와 생성 환경이 확인되어야 합니다.",
            "RELATION COLUMN+","INDEX","COLLATION ORDER UNIQUENESS",
            "대상에서 동일한 테이블, 키 순서, NULL 중복 처리와 생성 구문을 대조합니다.","DialectVerifierTest.secondaryIndexPreservesKeyOrderAndNamespace",
            "DialectVerifierTest.scriptIndexChangesAreScopedAndPublishedAfterVerification","DialectVerifierTest.localIndexDdlProvesOnlyInstalledUnfilteredKeys",
            "DialectVerifierTest.nullableUniqueKeysCompareTheWholeNullPolicy",
            "DialectVerifierTest.uniqueIndexContractsRequireUnfilteredCompleteKeys"),
    JOIN_USING("join.named-equality","공통 열 조인","양쪽 조인 키의 타입, 키 비교 및 원본 컬럼 바인딩이 확인되어야 합니다.",
            "RELATION RELATION JOIN_KEY+","JOINED_ROWS","OUTER_ROWS NULL COLUMN_ORDER KEY_OWNERSHIP",
            "대상 조인의 키 순서, 관계, ON 조건 및 반환 열을 대조합니다.","DialectVerifierTest.usingJoinKeepsSharedKeysAndOuterRows",
            "DialectVerifierTest.namedJoinKeysAndWildcardStayInsideTheirCommaGroup"),
    JOIN_KEY_QUALIFIER("join.shared-key-qualifier","공통 열의 관계 이름","공통 열을 읽는 쪽이 조인 유형에 의해 결정되어야 합니다.",
            "RELATION RELATION JOIN_KEY+","JOINED_ROWS","OUTER_ROWS NULL COLUMN_ORDER KEY_OWNERSHIP",
            "대상에서 원본 공통 열과 동일한 값 및 NULL 계약을 확인합니다.","DialectVerifierTest.usingJoinKeepsSharedKeysAndOuterRows",
            "DialectVerifierTest.namedJoinKeysAndWildcardStayInsideTheirCommaGroup"),
    JOIN_MERGED_KEY("join.full-merged-key","완전 외부 조인의 공통 열","양쪽 관계에 같은 숫자 타입의 키가 있고 공통 열의 이름이 확인되어야 합니다.",
            "RELATION RELATION JOIN_KEY+","JOINED_ROWS","OUTER_ROWS NULL COLUMN_ORDER KEY_OWNERSHIP",
            "대상에서 양쪽에만 존재하는 행의 키와 결과 타입·레이블을 대조합니다.","DialectVerifierTest.usingJoinKeepsSharedKeysAndOuterRows"),
    JOIN_EXPANDED_WILDCARD("join.expanded-wildcard","공통 열 조인의 별표","원본 DB의 병합 열 순서와 양쪽 테이블의 전체 컬럼 정의가 확인되어야 합니다.",
            "RELATION RELATION JOIN_KEY+","JOINED_ROWS","OUTER_ROWS NULL COLUMN_ORDER KEY_OWNERSHIP",
            "대상에서 반환 컬럼 수, 순서, 레이블, 타입 및 NULL 확장을 다시 확인합니다.","DialectVerifierTest.usingJoinKeepsSharedKeysAndOuterRows",
            "DialectVerifierTest.namedJoinKeysAndWildcardStayInsideTheirCommaGroup"),
    SEQUENCE_CURRENT("sequence.current-value","세션의 시퀀스 현재값","동일한 단일 세션 스크립트에서 앞선 키 생성이 확인된 시퀀스만 조회합니다.",
            "SEQUENCE SESSION","SEQUENCE_VALUE","SESSION_STATE UNINITIALIZED NULL RANGE EVALUATION_COUNT",
            "대상 구문에서 키를 새로 생성하지 않고 같은 시퀀스의 현재값을 읽는지 확인합니다.","DialectVerifierTest.sequenceSessionKeepsAllocationSeparateFromCurrentValue",
            "DialectVerifierTest.sequenceEvidenceIsScopedByOwnerAndSuccessfulStatement"),
    SEQUENCE_NEXT("sequence.next-value","시퀀스 키 조회","양쪽 시퀀스 정의, 한 행당 한 번의 호출과 키 반환 타입이 확인되어야 합니다.",
            "SEQUENCE","SEQUENCE_VALUE","RANGE CYCLE CACHE EVALUATION_COUNT",
            "대상 시퀀스 이름과 반환 범위, 증감 폭, 순환 및 호출 횟수를 대조합니다.","DialectVerifierTest.sequenceDefinitionsPreserveAllocationAndBounds",
            "DialectVerifierTest.sequenceBoundsUseTheSignedDomainWithoutOverflow",
            "DialectVerifierTest.externalKeyPairsRequireExactCommentAndPatchOwnership",
            "DialectVerifierTest.generatedKeyRequiresAnExactRowNotOnlyAnUpperBound",
            "VerificationResultTest.allocationDependenciesReachOnlyTheirScriptConsumers",
            "VerificationResultTest.workersKeepAllocationEvidenceLocalToEachPhysicalScript"),
    TIMESTAMP_CAST("cast.civil-timestamp","시간대 없는 날짜·시간 타입","원본과 대상에서 같은 날짜·시간 값 및 초 이하 정밀도를 표현해야 합니다.",
            "TIMESTAMP FRACTION_DIGITS","TIMESTAMP","TIME_ZONE FRACTION_DIGITS RANGE",
            "대상 CAST의 날짜·시간 타입과 정밀도를 대조합니다.","DialectVerifierTest.temporalProjectionPreservesObjectAndPrecision"),
    TEMPORAL_INPUT("literal.civil-temporal","날짜·시간 리터럴","대상에서 세션에 의존하지 않는 리터럴로 같은 날짜·시간 값을 전달해야 합니다.",
            "TEMPORAL_LITERAL","TEMPORAL","CALENDAR FRACTION_DIGITS SESSION_FORMAT",
            "입력의 날짜·시간 값과 문자 지시어, CAST 반환 타입을 대조합니다.","DialectVerifierTest.temporalProjectionPreservesObjectAndPrecision"),
    TEMPORAL_FIELD("function.civil-temporal-field","날짜·시간 필드 추출","입력 타입, 추출 단위, 소수 초 및 결과 폭이 확인되어야 합니다.",
            "TEMPORAL FIELD","INTEGER","CALENDAR WEEK_START TIME_ZONE",
            "대상 함수가 추출하는 값과 반환 타입·정밀도를 대조합니다.","DialectVerifierTest.calendarFieldsPreserveFractionSemantics"),
    STRING_AGGREGATE("aggregate.ordered-string","순서가 있는 문자열 집계","그룹 안에서 순서가 유일하고 구분자를 포함한 길이가 반환 폭 안에 있어야 합니다.",
            "CHARACTER SEPARATOR ORDER","CHARACTER","ORDER NULL EMPTY OVERFLOW",
            "입력 컬럼, 구분자, 정렬 방향, 행 수 상한 및 결과 길이를 대조합니다.","DialectVerifierTest.orderedStringAggregationPreservesGroupBoundaries",
            "DialectVerifierTest.aggregateSeparatorBindingsRetainAllAlternativesAndPhysicalSlots", "DialectVerifierTest.aggregateSeparatorsPreserveEscapedQuotesAndUtf8Width", "DialectVerifierTest.distinctListaggNeedsIndependentContributorBounds"),
    TEMPORAL_DIFFERENCE("function.civil-difference","날짜·시간 차이","단위 경계 수와 경과 시간, 반환 정수 범위를 확인합니다.",
            "TEMPORAL TEMPORAL","DECIMAL","BOUNDARY OVERFLOW FRACTION_DIGITS",
            "두 입력의 정밀도와 차이의 최솟값·최댓값을 확인합니다.","DialectVerifierTest.civilDifferenceChecksBoundariesAndOverflow",
            "DialectVerifierTest.calendarDifferenceRequiresCompleteAnniversariesInEitherDirection",
            "DialectVerifierTest.reachableMonthOffsetsExcludeOnlyProvenGaps"),
    TEMPORAL_TRUNCATION("function.civil-truncation","날짜·시간 절삭","시간대 없는 입력, 절삭 단위와 절삭 후 값을 손실 없이 담는 반환 정밀도가 필요합니다.",
            "TIMESTAMP UNIT","TIMESTAMP","CALENDAR WEEK_START FRACTION_DIGITS",
            "대상 구문에서 날짜 경계, 입력 값과 반환 정밀도를 다시 확인합니다.","DialectVerifierTest.civilTruncationKeepsCalendarPrecisionAndTrivia"),
    TEMPORAL_SHIFT("function.civil-temporal-shift","시간대 없는 날짜·시간 연산","입력의 시간 정밀도, 달력 단위와 월말·윤년 처리가 확인되어야 합니다.",
            "TEMPORAL INTERVAL","TEMPORAL","MONTH_END OVERFLOW FRACTION_DIGITS",
            "대상 연산의 시간 값, 반환 타입 및 범위 오류를 대조합니다.","DialectVerifierTest.civilIntervalsKeepMonthEndAndFractions",
            "DialectVerifierTest.parameterizedShiftsKeepScaleNullAndCalendarMultipliers",
            "DialectVerifierTest.reachableMonthOffsetsExcludeOnlyProvenGaps"),
    DATE_INPUT("function.exact-date-input","엄격한 날짜 입력","연·월·일의 너비와 유효 날짜, 명시 마스크와 DATE 반환 타입이 확인되어야 합니다.",
            "CHARACTER DATE_FORMAT","DATE","INVALID_INPUT CALENDAR FIELD_WIDTH",
            "대상 함수가 같은 날짜를 해석하며 입력 문자열과 결과 타입을 유지하는지 대조합니다.","DialectVerifierTest.dateInputKeepsFormatAndRejectsInvalidDates"),
    JSON_PRESENCE("predicate.json-member","JSON 경로 존재 여부","문서의 객체·배열 구조와 접근 경로가 확인되어야 합니다. PostgreSQL은 최상위 객체 키에 ?를 사용하며 명시적 중첩 경로와 배열 인덱스에는 12 이상에서 @?를 사용합니다.",
            "JSON OBJECT MEMBER ARRAY PATH","PREDICATE","ARRAY_KEY SQL_NULL MISSING JSON_NULL",
            "누락된 경로, JSON null, SQL NULL과 배열 위치를 대조합니다.","DialectVerifierTest.jsonPresenceSeparatesDriverMarkersAndNullMembers",
            "DialectVerifierTest.jsonPresenceKeepsBoundMemberAndDocumentPositions",
            "DialectVerifierTest.simpleJsonPathQuestionUsesObjectPresenceAndRealVersion",
            "DialectVerifierTest.nestedJsonPresencePreservesNullContainerAndAbsentStates",
            "DialectVerifierTest.pathPresenceRetainsArrayRootAndJsonNull",
            "DialectVerifierTest.jsonPresenceNormalizesOneKeyAndChecksEveryNestedPath",
            "DialectVerifierTest.quotedJsonFieldsRemainSingleStepsEvenWhenNestedValuesMatch",
            "DialectVerifierTest.postgresNativeFamiliesRespectVersionBoundaries"),
    JSON_SCALAR("function.json-scalar-path","JSON 스칼라 경로","입력 문서, 배열 인덱스, 경로와 SQL NULL 계약이 확인되어야 합니다.",
            "JSON PATH","SCALAR","MISSING_PATH JSON_NULL SQL_NULL TRUNCATION",
            "대상에서 같은 멤버에 접근하는지, 값의 종류와 반환 폭이 같은지 확인합니다.","DialectVerifierTest.jsonScalarKeepsMissingNullAndArrayIndices",
            "DialectVerifierTest.jsonAlternativesPreserveNullOriginsAndRejectOneInvalidBranch",
            "DialectVerifierTest.nestedTextOperationsDoNotMutateJsonBranchEvidence",
            "DialectVerifierTest.jsonDocumentBindStaysPhysicalAndDoesNotLeakIntoEdits",
            "DialectVerifierTest.nestedJsonMembersRetainEveryBindAndLiteralSegment",
            "DialectVerifierTest.numericJsonMembersRetainTheirContainerRole",
            "DialectVerifierTest.mixedJsonSelectorsProveNumericRolesAcrossBoundDocuments",
            "DialectVerifierTest.jsonReverseIndexesRequireOneAbsolutePathAcrossAllDocuments",
            "DialectVerifierTest.closedJsonWidthEvidenceIsLocalAndRequiresEveryAlternative",
            "DialectVerifierTest.quotedJsonFieldsRemainSingleStepsEvenWhenNestedValuesMatch",
            "DialectVerifierTest.postgresNativeFamiliesRespectVersionBoundaries"),
    BINARY_HEX("function.exact-hex-bytes","16진수 바이너리 입력","16진수 문자열의 짝수 길이와 정확한 바이트 폭이 확인되어야 합니다.",
            "HEX_STRING","BINARY","BYTE_ORDER LENGTH PADDING",
            "대상 값의 바이트 순서와 반환 타입을 대조합니다.","DialectVerifierTest.hexBinaryPreservesBytesAndRejectsTruncation"),
    CLOCK_UTC("function.statement-utc-clock","문장 시점의 UTC 및 고정 시차","문장 제출 경계, 서버 시각의 사용 여부, UTC 또는 고정 시차 및 반환 정밀도가 확인되어야 합니다.",
            "STATEMENT_CLOCK","UTC_OR_FIXED_OFFSET_TIMESTAMP","TIME_ZONE EVALUATION_TIME FRACTION_DIGITS",
            "대상 시각 함수의 평가 시점과 시간대·정밀도를 대조합니다.","DialectVerifierTest.statementClockDoesNotBecomeTransactionClock",
            "DialectVerifierTest.fixedWallClockRetainsItsOffsetAndCannotBecomeUtc",
            "DialectVerifierTest.statementIntervalsRequireExactMinutesAcrossClockSpellings",
            "DialectVerifierTest.fixedStatementOffsetsRetainMinuteSignAndScaleInBothDirections",
            "DialectVerifierTest.nativeStatementClocksKeepDeclaredAndImplicitPrecision"),
    NUMERIC_ROUNDING("function.fixed-point-rounding","고정소수점 반올림과 절삭","입력과 반환 타입, 자릿수, 반올림 규칙 및 중간 오버플로를 확인합니다.",
            "EXACT_NUMERIC INTEGER?","EXACT_NUMERIC","ROUNDING_TIE SCALE OVERFLOW",
            "대상 함수에서 방향·자릿수·값과 정밀도를 대조합니다.","DialectVerifierTest.fixedPointRoundingKeepsRangeAndIntermediateResults"),
    BITWISE("function.integer-bitwise","정수 비트 연산","부호 있는 32비트 입력과 명시적인 결과 타입이 필요합니다.",
            "INTEGER INTEGER","EXACT_NUMERIC","BIT_WIDTH SIGN PRECEDENCE",
            "피연산자와 연산 순서, 결과 범위 및 NULL 전파를 대조합니다.","DialectVerifierTest.bitMasksKeepSignedWidthAndGrouping",
            "DialectVerifierTest.bitwiseIntervalBoundsIncludeEverySignedOutcome","DialectVerifierTest.integerXorPreservesTokenAndNumericContracts"),
    NUMERIC_POWER("function.numeric-power","고정소수점 거듭제곱","정수 지수와 입력 범위에서 결과가 정확해야 합니다. 0 이하의 지수는 밑이 0이 아님을 확인하고 음수 지수는 역수까지 검증합니다.",
            "EXACT_NUMERIC INTEGER","EXACT_NUMERIC","SIGN SCALE OVERFLOW",
            "양쪽 DB의 중간 타입과 최종 CAST 범위를 대조합니다.", "DialectVerifierTest.powerChecksIntermediateScaleAndEvenExtrema",
            "DialectVerifierTest.nonPositivePowersPreserveIntermediateAndBindingContracts"),
    INTEGER_QUOTIENT("operator.integer-quotient","정수 몫","양쪽 정수 연산의 부호와 폭이 확인되고 제수가 0이 아니어야 합니다.",
            "SIGNED_INTEGER SIGNED_INTEGER","SIGNED_INTEGER","ZERO_DIVISOR SIGN OVERFLOW",
            "정수 연산 뒤 반환 타입을 적용하며 음수의 소수 부분은 0 방향으로 버립니다.","DialectVerifierTest.integerQuotientOperatorsKeepOperandAndResultDomains"),
    NUMERIC_REMAINDER("function.fixed-point-remainder","정확한 수치 나머지","제수가 0이 아니며 정수 또는 고정소수점 값의 나머지를 정확히 표현할 수 있어야 합니다.",
            "EXACT_NUMERIC EXACT_NUMERIC","EXACT_NUMERIC","ZERO_DIVISOR SIGN SCALE",
            "두 피연산자의 순서와 타입 및 나머지의 부호를 대조합니다.","DialectVerifierTest.exactDecimalQuotientAndRemainderKeepTheirValues"),
    GROUPING_ORDER("aggregate.group-key-order","그룹 기본 정렬 보존","모든 그룹 키와 NULL 위치를 확인한 반환 열 순번으로 옮깁니다.",
            "GROUP_KEY+","ORDERED_GROUPS","NULL_ORDER GROUP_KEY ROLLUP",
            "대상 정렬 열의 순번과 방향 및 실제 NULL 위치를 독립 대조합니다.",
            "DialectVerifierTest.implicitGroupOrderUsesProjectedKeyOrder"),
    GROUPING_UNORDERED("aggregate.unordered-groups","그룹 기본 정렬 억제","일반 그룹 집계의 명시적 정렬과 MariaDB 기본 정렬을 구분합니다.",
            "GROUP_KEY+","GROUPED_ROWS","IMPLICIT_ORDER ROLLUP",
            "대상 그룹의 기본 정렬 억제 구문과 원본의 정렬 미지정 계약을 대조합니다.",
            "DialectVerifierTest.unorderedGroupingPreservesMariaDbOrderingContract"),
    GROUPING_FLATTEN("aggregate.grouping-flatten","중첩 집계 집합","바깥 집합과 안쪽 집합의 소계 순서와 중복을 유지합니다.",
            "GROUPING SETS","GROUPED_ROWS","SUBTOTAL NULL DUPLICATES",
            "각 집합의 열과 생략된 열의 NULL 및 소계 개수를 대조합니다.", "DialectVerifierTest.nestedGroupingPreservesPhysicalTriviaAndMultiplicity",
            "DialectVerifierTest.groupingProductsPreserveRepeatedSubtotalsAndConstantKeys"),
    GROUPING_ROLLUP("aggregate.rollup-syntax","소계 집계 구문","집계 키 순서와 소계의 NULL 및 정렬 계약을 유지해야 합니다.",
            "GROUP_KEY+","GROUPED_ROWS","SUBTOTAL NULL DUPLICATES",
            "대상 집계 집합의 행 의미와 주변 원문을 대조합니다.","DialectVerifierTest.groupingSetsPreserveNullsAndDuplicateTotals",
            "DialectVerifierTest.postgresNativeFamiliesRespectVersionBoundaries"),
    RECURSIVE_KEYWORD("cte.recursive-keyword","재귀 CTE 선언","시작 상태, 종료 조건, 증감 폭과 허용 반복 횟수가 확인되어야 합니다.",
            "ANCHOR RECURSIVE_TERM","ROWS","CYCLE RECURSION_LIMIT COLUMN_TYPE",
            "대상 CTE의 재귀 참조, 값 범위와 행 수를 독립 대조합니다.","DialectVerifierTest.recursiveCteHasAProvedStateAndTermination",
            "DialectVerifierTest.recursiveColumnCastsKeepPriorRowAndGuardDomain",
            "DialectVerifierTest.recursiveGuardsCompareTwoValuesFromTheSameRow",
            "DialectVerifierTest.recursiveGuardTracksDriversWithoutUnrelatedCounters"),
    MAPPER_DATABASE_ID("mapper.database-id","MyBatis 매퍼 선택 ID","원본·대상 런타임 선택 ID와 각 ID에서 선택하는 선언이 확인되어야 합니다.",
            "DATABASE_PRODUCT DATABASE_ID","MAPPER_STATEMENT","SELECTION COLLISION INCLUDE_SCOPE",
            "대상 XML의 매퍼 ID 선택과 생성 SQL을 확인합니다.","ContainerContractTest.explicitDatabaseIdsPreserveMapperSelection"),
    MAPPER_DTD("mapper.dtd-system-id","MyBatis DTD HTTPS 주소","명시 선택한 MyBatis 3의 표준 public ID와 시스템 URL을 확인해야 합니다.",
            "PUBLIC_ID SYSTEM_ID","SYSTEM_ID","EXTERNAL_ENTITY DOCUMENT_TYPE",
            "대상 XML 및 동일한 로컬 DTD가 해석되는지 확인합니다.","ContainerContractTest.standardDtdUsesTheSameOfflineMapperResource"),
    MAPPER_PROVIDER("mapper.provider-alias","MyBatis 대상 제품명 매핑","원본 ID와 대상 JDBC 제품명, 연결된 매퍼가 유일하게 확인되어야 합니다.",
            "DATABASE_PRODUCT DATABASE_ID","MAPPER_STATEMENT","SELECTION COLLISION INCLUDE_SCOPE",
            "원본·대상 ID 선택과 영향받는 매퍼를 함께 검증합니다.","ScopeProgressTest.providerRoutesUseJdbcNamesAndOnlyTheirDeclaredMapperResource"),
    TEXT_CONCAT("function.character-concatenation","문자열 연결","입력 문자열의 타입·공백·NULL과 연결 순서가 확인되어야 합니다.",
            "SEPARATOR? CHARACTER+ REPEAT_COUNT?","CHARACTER","NULL EMPTY_STRING TRUNCATION IMPLICIT_CAST SEPARATOR REPEAT_COUNT",
            "대상 문자열의 값·NULL·선언 길이와 각 피연산자를 비교합니다.","DialectVerifierTest.concatenationDistinguishesEmptyStringsAndNullValues",
            "DialectVerifierTest.postgresNativeFamiliesRespectVersionBoundaries",
            "DialectVerifierTest.nestedConcatenationsPreservePhysicalInputPaths",
            "DialectVerifierTest.javaConcatenationCapacityKeepsNullRenderingAndTailEvidence",
            "DialectVerifierTest.unicodeTrimEvidenceFlowsAcrossJavaConcatenation"),
    INSERT_ROWS("dml.insert-constant-rows","다중 행 삽입","행별 상수·바인딩 타입과 대상 테이블의 쓰기 효과가 확인되어야 합니다.",
            "RELATION ROW+","INSERTED_ROWS","COLUMN_ORDER DEFAULT_VALUE GENERATED_KEY",
            "대상에서 단일 INSERT의 행 목록, 중복, 대입 및 바인딩 순서를 다시 대조합니다.","DialectVerifierTest.multipleInsertRowsRemainAtomicAndKeepDuplicates",
            "DialectVerifierTest.nativeCteAndMutationVersionsAreProvedIndependently"),
    INSERT_DEFAULTS("dml.insert-default-row","기본값 행 삽입","양쪽 컬럼 순서와 각 컬럼의 정확한 기본값이 확인되어야 합니다.",
            "RELATION ROW+","INSERTED_ROWS","COLUMN_ORDER DEFAULT_VALUE GENERATED_KEY",
            "대상 단일 INSERT가 같은 열마다 같은 기본값을 사용했는지 확인합니다.","DialectVerifierTest.insertDefaultsArePartOfTheIndependentlyReadRowContract"),
    DML_MATCHING_ROWS("dml.matching-rows","조인 조건의 단일 테이블 변경","변경 대상과 읽을 테이블, 한정된 비교 조건과 쓰기 효과가 확인되어야 합니다.",
            "RELATION PREDICATE","AFFECTED_ROWS","MULTIPLICITY WRITE_COUNT TRIGGER",
            "대상 상관 질의의 스코프, NULL 비교 및 변경 조건을 다시 대조합니다.","DialectVerifierTest.deleteUsingMatchesExistenceWithoutCountingJoinedRows"),
    DML_RETURN_ROWS("dml.return-changed-rows","변경 행 반환","반환할 변경 전후 행, 컬럼의 순서·이름·타입 및 오류 처리 근거가 확인되어야 합니다.",
            "MUTATION COLUMN+","RETURNED_ROWS","OLD_NEW_VALUES COLUMN_ORDER TRIGGER",
            "대상 DML의 반환 행과 대입·조건·바인딩을 다시 확인합니다.","DialectVerifierTest.dmlReturnedRowsPreserveImageAndOrder"),
    DML_UPSERT("dml.single-key-upsert","단일 충돌 키 업서트","유일한 충돌 키, 직렬 쓰기, 갱신 대입 및 변경 건수의 사용 여부가 확인되어야 합니다.",
            "ROW+ UNIQUE_KEY ASSIGNMENT+","AFFECTED_ROWS","CONFLICT_TARGET CONCURRENCY WRITE_COUNT",
            "대상 UPSERT의 삽입 값·충돌 키·갱신 대입을 대조합니다.","DialectVerifierTest.upsertPreservesTheConfirmedConflictKey",
            "DialectVerifierTest.upsertChecksForeignKeysOnBothBranchesAndEveryProposedRow",
            "DialectVerifierTest.keyProofSeparatesMixedRangesAndLongOverlapChains"),
    NUMERIC_DISPLAY("format.fixed-numeric","고정 폭 숫자 표시","입력값이 반올림 없이 고정 자리수와 소수점으로 표현되어야 합니다.",
            "EXACT_NUMERIC NUMBER_FORMAT LOCALE?","CHARACTER","SIGN SCALE LEADING_ZERO PADDING DECIMAL_SEPARATOR",
            "대상 함수의 숫자 타입, 마스크, 기호·0·공백을 대조합니다.","DialectVerifierTest.numericDisplayFlowsThroughCharacterOperations"),
    NUMERIC_LOCALE("format.explicit-numeric-locale","명시 숫자 소수점","고정 폭과 명시 소수점 기호를 확인해야 합니다.",
            "EXACT_NUMERIC NUMBER_FORMAT LOCALE?","CHARACTER","SIGN SCALE LEADING_ZERO PADDING DECIMAL_SEPARATOR",
            "소수점·선행 0·후행 자릿수와 내부 문자열 연산의 결과를 대조합니다.","DialectVerifierTest.explicitDecimalModelSurvivesNestedCharacterOperations"),
    NUMERIC_DECIMAL_WRAPPER("format.numeric-decimal-character","숫자 표시의 소수점 기호","고정 폭 숫자 표시의 소수점과 그룹 기호를 구분해야 합니다.",
            "EXACT_NUMERIC NUMBER_FORMAT LOCALE?","CHARACTER","SIGN SCALE LEADING_ZERO PADDING DECIMAL_SEPARATOR",
            "숫자, 부호, 패딩 및 두 구분자의 위치를 대조합니다.","DialectVerifierTest.explicitDecimalModelSurvivesNestedCharacterOperations"),
    STRING_PAD("function.character-padding","문자열 채우기","방향과 표시 폭, 채움 문자열 및 NULL 의미를 확인합니다.",
            "CHARACTER INTEGER CHARACTER?","CHARACTER","TRUNCATION CHARACTER_UNIT EMPTY_STRING",
            "대상 식의 입력, 채움 순서, 길이와 결과를 다시 계산합니다.", "DialectVerifierTest.paddingPreservesArgumentsAndDirection",
            "DialectVerifierTest.omittedPaddingOwnsOnlyTheDefaultSpaceAtItsArgumentBoundary",
            "DialectVerifierTest.paddingUsesBothBoundedAxesWithoutExpandingAllCallerPairs",
            "DialectVerifierTest.paddingNeverSplitsScalarValuesOrLosesTrimEvidence",
            "DialectVerifierTest.paddingAndSlicesUseMeasuredLengthsWithoutAssumingWholeFillCycles"),
    STRING_SLICE("function.character-substring","문자열 범위 추출","문자 단위, 시작·길이, 빈 문자열과 NULL 조건이 확인되어야 합니다.",
            "CHARACTER INTEGER INTEGER?","CHARACTER","INDEX_BASE NEGATIVE_LENGTH CHARACTER_UNIT",
            "대상 문자열 식을 다시 분석하여 원래 피연산자, 경계와 출력값을 대조합니다.","DialectVerifierTest.textFlowPreservesTheWidthAndDisplayValues",
            "DialectVerifierTest.endRelativeSliceRewritesOnlyTheProvedPosition",
            "DialectVerifierTest.endRelativeSliceMustAgreeAcrossEveryBoundCaller",
            "DialectVerifierTest.independentSliceVerificationRejectsChangedSlotRoleEvenWithIdenticalResults",
            "DialectVerifierTest.javaSlicesMeasureOnlyReachableCharactersBeforeRedaction"),
    STRING_TRIM("function.character-trim","문자열 양끝 문자 제거","제거할 문자, 방향 및 입력 문자열의 비교 의미가 확인되어야 합니다.",
            "CHARACTER CHARACTER?","CHARACTER","DIRECTION EMPTY_STRING TRAILING_SPACES",
            "대상 표현을 다시 읽어 제거 방향과 값·NULL·출력 길이를 대조합니다.","DialectVerifierTest.directionalTrimKeepsFormattedValuesAndSubstringBounds",
            "DialectVerifierTest.sqlTrimCountsSeparatorsOnlyForParticipatingArguments",
            "DialectVerifierTest.sqlSpaceTrimKeepsRedactedBranchLengthsAcrossSlices",
            "DialectVerifierTest.trimmingJoinsAndRepeatsPreservesInteriorSpaces",
            "DialectVerifierTest.repeatedDtoTrimRetainsInteriorRunsAndEmptyAlternatives"),
    STRING_CASE("function.character-case","문자 대소문자","문자열의 대소문자 대응과 명시 collation의 범위가 확인되어야 합니다.",
            "CHARACTER","CHARACTER","COLLATION LOCALE LENGTH",
            "대상 함수의 문자 결과, NULL 및 길이를 대조합니다.","DialectVerifierTest.caseAndLikePreserveCharacterSemantics"),
    BINARY_COLLATION("expression.binary-collation","이진 문자 비교","문자 범위와 양쪽 비교 방식이 확인되어야 합니다.",
            "CHARACTER COLLATION","COLLATED_TEXT","CASE_FOLDING ACCENT PADDING",
            "양쪽 collation을 다시 해석하고 검색 패턴 및 ASCII 비교 결과를 대조합니다.","DialectVerifierTest.caseAndLikePreserveCharacterSemantics",
            "DialectVerifierTest.binaryOrderSurvivesDirectProjectionAndCteRenaming",
            "DialectVerifierTest.binaryOrderNeedsCompatibleEvidenceOnEverySetOperand",
            "DialectVerifierTest.binaryOrderingUsesUnicodeScalarsAcrossPlanes"),
    STRING_REPLACE("function.character-replace","문자열 치환","검색 규칙, 반복 치환 후 길이와 NULL 처리가 일치해야 합니다.",
            "TEXT SEARCH REPLACEMENT","CHARACTER","COLLATION RESULT_WIDTH NULL",
            "문자열의 비교 방식과 치환 후 최대 길이를 확인합니다.","DialectVerifierTest.replacementPropagatesCapacityAndNumericInput",
            "DialectVerifierTest.nestedTextSlotsKeepTheirConsumerRolesEvenForIdenticalValues",
            "DialectVerifierTest.replacementBoundsKeepCharacterAndByteUnitsIndependent",
            "DialectVerifierTest.replacementExpansionUsesBothWidthLimitsWithoutInferringPayload"),
    TEXT_SEARCH("function.character-search","문자열 위치 검색","검색 대상·검색어와 비교 규칙, 첫 일치 위치와 반환 타입을 확인합니다.",
            "TEXT NEEDLE START? FIRST_OCCURRENCE?","INTEGER","COLLATION ARGUMENT_ORDER NULL",
            "검색 인자 순서, 문자 단위, NULL과 일치하지 않는 경우의 결과를 대조합니다.","DialectVerifierTest.searchRolesAndReturnWidthsSurviveNativeSyntax",
            "DialectVerifierTest.searchDefaultCanRetainAnchoredOperandsWithoutReordering",
            "DialectVerifierTest.searchProofSeparatesNativeAritiesFromTargetAlternatives",
            "DialectVerifierTest.searchOccurrenceElisionPreservesTheIndependentStartSlot",
            "DialectVerifierTest.searchStartIsAnIndependentOperandEvenWhenResultMatches",
            "DialectVerifierTest.searchBoundsUseReachableTextAfterWidening"),
    DIGIT_PATTERN("predicate.digit-pattern","숫자 정규식 검색","입력이 숫자 문자열 또는 NULL이고 패턴이 숫자 한 개 또는 전체와 동등한 클래스, 고정된 숫자, 한 자리, 고정 횟수 반복, 최대 한 개의 숫자 클래스 가변 반복 및 시작·끝 조건으로 구성되어야 합니다.",
            "DIGIT_TEXT REGEXP_LITERAL","PREDICATE","ANCHOR CHARACTER_UNIT COLLATION NULLABILITY",
            "입력 후보와 비교 방향, 패턴의 시작·끝 및 자리 수를 대조합니다.","DialectVerifierTest.digitRegexPreservesAnchorsAndComments",
            "DialectVerifierTest.digitClassRunKeepsBothFixedEdgesAndItsMinimumWidth"),
    TEXT_LENGTH("function.character-length","문자열 길이","문자·바이트 단위, 끝 공백과 NULL을 포함한 길이 및 반환 타입이 확인되어야 합니다.",
            "CHARACTER","INTEGER","CHARACTER_UNIT TRAILING_SPACES NULL",
            "대상 함수의 길이 계산 방식과 실제 반환값·정밀도를 대조합니다.","DialectVerifierTest.textLengthKeepsUnitsAndTrailingSpaces",
            "DialectVerifierTest.lengthEvidenceKeepsBothUnitsWithoutCallerText",
            "DialectVerifierTest.nestedLengthsSeparateNullableSeparatorsFromRepeatedData",
            "DialectVerifierTest.filteredLengthConstrainsOnlyEmittedTextAndPreservesByteUnits"),
    CHARACTER_CAST("cast.variable-character","가변 길이 문자열 반환","결과의 길이와 문자 범위가 원본과 대상의 명시 CAST에 들어야 합니다.",
            "EXPRESSION LENGTH","VARCHAR","TRUNCATION LENGTH_UNIT ENCODING",
            "대상 CAST의 문자열 타입과 선언 길이, 실제 결과의 공백을 대조합니다.","DialectVerifierTest.textFlowPreservesTheWidthAndDisplayValues",
            "DialectVerifierTest.characterDomainsSeparateNationalTextAndWideResults",
            "DialectVerifierTest.unicodeBoundTextKeepsCharacterAndByteUnitsAcrossAlternatives"),
    FIXED_CHARACTER_CAST("cast.fixed-character","고정 길이 문자열 반환","양쪽의 CHAR 타입과 길이 단위가 확인되고 입력을 절삭 없이 수용해야 합니다.",
            "EXPRESSION LENGTH","CHAR","PADDING LENGTH_UNIT TRUNCATION",
            "대상 CAST의 고정 타입, 선언 길이와 공백 패딩을 대조합니다.","DialectVerifierTest.fixedCharacterCastPreservesPaddingAndType"),
    SINGLETON_SOURCE("query.singleton-source","단일 행 입력","시스템 SYS.DUAL의 컬럼을 참조하지 않는 단일 행 조회에 적용합니다.",
            "PROJECTION","SINGLE_ROW","CARDINALITY NAME_RESOLUTION",
            "대상의 단일 행 입력과 관련 FROM 좌표를 다시 확인합니다.","DialectVerifierTest.singletonSourceKeepsClosedProjectionOnNativeProfiles"),
    NULL_COMPARISON("predicate.null-safe-equality","NULL 포함 동등 비교","같은 숫자 타입의 피연산자와 양쪽 방언의 NULL 비교 문법이 확인되어야 합니다.",
            "EXPRESSION EXPRESSION","PREDICATE","SQL_NULL THREE_VALUED_LOGIC EVALUATION_COUNT",
            "대상 비교를 다시 읽어 두 피연산자와 NULL 비교 결과를 대조합니다.","DialectVerifierTest.nullSafeComparisonKeepsItsTruthAndOperands",
            "DialectVerifierTest.comparisonOutcomesInEveryDirection","DialectVerifierTest.branchMarkersPreservePolarityAndDoNotConsumeComments",
            "DialectVerifierTest.nullSessionEvidenceIsDirectionalAndVersionBound"),
    PROCEDURE_CALL("jdbc.procedure-call","프로시저 호출","양쪽의 한정 이름과 인자 순서·타입을 확인하고 네이티브 호출에서 생략한 후행 인자는 기본값 계약을 대조합니다.",
            "PROCEDURE IN OUT INOUT","NO_RESULT_SET JDBC_OUTPUTS","OVERLOAD NULL SIDE_EFFECT PARAMETER_MODE",
            "대상 호출을 다시 읽고 리터럴, 입력값 설정과 출력 등록 위치 및 타입을 대조합니다.","ContainerContractTest.callableStatementsKeepInputAndOutputContracts",
            "DialectVerifierTest.nativeDefaultsMatchOnlyTheOmittedSuffix",
            "DialectVerifierTest.nativeArgumentProjectionNeverRequiresOrEmitsDual"),
    MAPPED_FUNCTION("function.approved-mapping","사용자 승인 함수 매핑","원본·대상 스냅샷에 동일한 계약이 등록되어 있고 인자·반환·평가 계약이 일치해야 합니다.",
            "ROUTINE ARGUMENT*","DECLARED_RETURN_TYPE","OVERLOAD DEFAULT_VALUE PRECISION NULL SIDE_EFFECT",
            "대상 함수 호출을 다시 읽어 동일 계약과 실제 인자 위치·타입·NULL을 대조합니다.","DialectVerifierTest.approvedFunctionContractsAreResolvedOnBothSides",
            "DialectVerifierTest.numericDefaultProofOnlyAppliesToOmittedFunctionArguments",
            "DialectVerifierTest.bareNullNeedsUniqueRoutineAndRetainsStrictResult",
            "DialectVerifierTest.equivalentRoutineIntervalsPreserveNestedCalls"),
    SET_DIFFERENCE("set.difference-keyword","집합 차집합 구문","명시된 숫자 도메인과 집합 우선순위, 대상 방언의 지원 버전을 확인합니다.",
            "ROWS ROWS","ROWS","DUPLICATES NULL COLUMN_TYPE",
            "대상에서 다시 읽은 차집합 연산과 피연산자의 순서, 중복 계약을 비교합니다.","DialectVerifierTest.sharedQueryGraphKeepsSetAndCteSemantics"),
    HIERARCHY_ROOT("query.hierarchy-root","계층 시작 행 필터","LEVEL 조건이 자식 행을 배제하고 루트 필터만 결과를 결정할 때 적용합니다.",
            "ROWS","ROWS","ROOT_FILTER LEVEL",
            "대상 필터의 열·조건·바인딩 및 반환 계약을 대조합니다.","DialectVerifierTest.rootOnlyHierarchyPreservesTheSeedAndRejectsDescendants",
            "DialectVerifierTest.hierarchyEvidenceSeparatesParentSideCycleFlagsAndSiblingOrder"),
    SET_MULTIPLICITY("set.multiset-quantifier","집합 행의 중복 계약","대상이 명시적 DISTINCT를 지원하지 않으면 기본 중복 제거를 확인합니다. ALL 생략에는 교집합 한쪽 또는 차집합 왼쪽의 유일성 근거가 필요합니다.",
            "ROWS ROWS","ROWS","DUPLICATES NULL COLUMN_TYPE",
            "양쪽 집합 구조를 다시 읽어 각 입력의 중복과 결과 행 계약을 대조합니다.","DialectVerifierTest.setAllKeepsDuplicateCardinality","DialectVerifierTest.closedBagsRequireExactPerTupleMultiplicity","DialectVerifierTest.explicitDistinctPreservesSetSemantics","DialectVerifierTest.independentSetQuantifiersInEveryDirection",
            "DialectVerifierTest.distinctBranchPairsProtectEverySetKeyPosition","DialectVerifierTest.mixedSetPrecedenceKeepsTheLeftFoldOnlyWhenProven",
            "DialectVerifierTest.groupingMaskSeparatesNullableDetailFromSubtotalAcrossSetOperations"),
    AGGREGATE("function.numeric-aggregate","숫자·날짜·시각 집계 및 값 개수","입력 타입과 그룹 키, NULL·중복, MIN·MAX의 날짜·시각 범위와 소수 초 정밀도를 확인합니다.",
            "ROWS EXPRESSION?","AGGREGATE_VALUE","EMPTY_SET NULL DISTINCT OVERFLOW",
            "대상 함수, 그룹, HAVING 및 반환 계약을 다시 분석합니다.","DialectVerifierTest.groupUsesSeparateRowAndAggregateEvaluation",
            "DialectVerifierTest.aggregateContractsInEveryDirection","DialectVerifierTest.nullableAverageChecksOnlyContributingRows",
            "DialectVerifierTest.distinctAggregatesExcludeNullAndBoundPartialSums",
            "DialectVerifierTest.nativeTimestampExtremaInEveryDirection","DialectVerifierTest.civilAggregatesKeepTypeGroupsAndEmptyResults",
            "DialectVerifierTest.timePredicatesRestrictOnlyTheEmittedRows",
            "DialectVerifierTest.countTextPreservesNullableInputsWithoutAssumingCollation",
            "DialectVerifierTest.filteredAggregateMovesOnlyProvedBindFreeOperands",
            "DialectVerifierTest.filterMovesOnlyOwnedCastTokensIntoTheCaseArm",
            "DialectVerifierTest.integerMeansRequireEveryDivisorAndWindowAccumulatorToFit",
            "DialectVerifierTest.signedSumChecksNativeAccumulatorsBeforeTheOuterCast",
            "DialectVerifierTest.filteredAggregatesPreserveAllFourDelimiterGaps",
            "DialectVerifierTest.filterProductionRequiresSourceVersionIndependentlyOfCaseTarget"),
    LEGACY_OUTER_JOIN("relation.marked-outer-join","열 표시 외부 조인","두 테이블의 표시 열이 동일한 선택 테이블에 속하고 조건 경계를 유지해야 합니다.",
            "RELATION MARKED_COLUMN PREDICATE","JOINED_ROWS","NULL_EXTENSION FILTER_ORDER CARDINALITY",
            "양쪽 열 소유자, 조인 방향, 필터 위치와 바인딩을 검증합니다.","DialectVerifierTest.markedJoinPreservesOptionalFiltersAndNullExtension"),
    LATERAL_JOIN("relation.lateral-join","상관 파생 테이블 조인","왼쪽 행의 가시 범위와 외부 조인에서의 NULL 확장을 확인합니다.",
            "RELATION CORRELATED_QUERY","JOINED_ROWS","CORRELATION OUTER_ROWS CARDINALITY",
            "상관 참조, 왼쪽 행 보존 여부 및 조인 조건을 양쪽에서 다시 검증합니다.","DialectVerifierTest.lateralJoinsKeepCorrelationAndOuterRows",
            "DialectVerifierTest.commaLateralPreservesOuterScopeAndTokenBoundaries",
            "DialectVerifierTest.liftedRangesKeepOperandOrderAndOuterRows"),
    WINDOW_AGGREGATE("function.window-aggregate","윈도 집계 및 값 개수","파티션과 프레임에서 가능한 입력 행 수 및 계산 정밀도를 확인합니다.",
            "EXPRESSION WINDOW","AGGREGATE_VALUE","FRAME PEERS NULL OVERFLOW",
            "집계 연산, 정렬 동점, 프레임 양 끝과 결과 타입을 독립 대조합니다.","DialectVerifierTest.windowAggregatesUseFrameBoundsAndPeerSemantics",
            "DialectVerifierTest.logicalOffsetsUseOrderValuesNotPhysicalDistances",
            "DialectVerifierTest.wholePartitionAggregatesInEveryDirection",
            "DialectVerifierTest.timePredicatesRestrictOnlyTheEmittedRows",
            "DialectVerifierTest.countTextPreservesNullableInputsWithoutAssumingCollation"),
    WINDOW_VALUE("function.window-value","윈도 행의 값 선택","파티션 내 유일한 순서와 정확한 반환 범위를 확인합니다.",
            "EXPRESSION OFFSET? DEFAULT? WINDOW","EXPRESSION_TYPE","ORDER DEFAULT_VALUE NULL",
            "대상에서 같은 행 범위·오프셋·기본값·NULL을 선택하는지 대조합니다.","DialectVerifierTest.windowValuesKeepTheirRowOffsetAndFrame"),
    WINDOW_CAST_RANK("function.window-cast-rank","고정소수점 순위 변환","파티션 크기와 순위 반환 타입의 정수부 용량을 확인합니다.",
            "WINDOW DECIMAL","DECIMAL","TIES PARTITION RESULT_WIDTH SCALE",
            "순위 함수 종류, 정렬, 동점, 파티션 행 수 상한과 변환 정밀도를 대조합니다.","DialectVerifierTest.boundedRankingInEveryDirection",
            "DialectVerifierTest.windowPartitionsKeepExplicitBinaryKeyPositions"),
    WINDOW_RANK("function.window-rank","동순위가 있는 순위 함수","반환 타입, 파티션, 정렬 키 및 NULL 위치가 확인되어야 합니다.",
            "WINDOW","INTEGER","TIES PARTITION RESULT_WIDTH",
            "대상 파티션과 정렬 키 및 순위 함수의 동률 처리를 대조합니다.","DialectVerifierTest.windowAndResultOrderShareNullPlacementWithoutSharingTheirKeys",
            "DialectVerifierTest.windowNullDiscriminatorsPreservePeersAndSourceComments"),
    ROW_LIMIT("query.row-limit","정렬 후 결과 행 범위","유일한 정렬 키 또는 경계 동점 행의 보존, 정수 offset·count 및 대상 서버의 문법을 확인합니다.",
            "ORDERED_ROWS OFFSET? COUNT","ROWS","ROW_ORDER TIES OFF_BY_ONE",
            "대상에서 다시 읽은 offset·count와 순서를 대조하고 수정 구간 밖의 원문을 보존합니다.","DialectVerifierTest.pagingRequiresTheSameDeterministicRowSlice",
            "DialectVerifierTest.mixedFiltersFixOnlyRepresentableCompositeKeyValues",
            "DialectVerifierTest.oracleOuterRownumPreservesOrderedInputOnly",
            "DialectVerifierTest.topAndWithTiesKeepTheirBoundaryRows",
            "DialectVerifierTest.distinctKeysOmitOnlyFixedAndRepeatedOutputs",
            "DialectVerifierTest.setKeysUseTheWholeOutputDomain",
            "DialectVerifierTest.sameRowUniquenessDoesNotProveTheSameSortPeers",
            "DialectVerifierTest.postgresNativeFamiliesRespectVersionBoundaries"),
    CLIENT_SUBMISSION("script.client-submission","조회 제출 명령","현재 조회를 한 번 제출하는 명령을 대상 문장 구분자로 옮깁니다.",
            "CLOSED_READ","TERMINATED_READ","BATCH EXECUTION_COUNT RESULT_MODE COMMENT_ATTACHMENT",
            "버퍼 재실행·출력 변경 여부와 대상 문장 경계를 확인합니다.",
            "DialectVerifierTest.singleExecutionReadBatchesKeepStatementBoundaries",
            "DialectVerifierTest.clientSubmissionsRequireAPendingReadAndDefaultOutput"),
    STATEMENT_TERMINATOR("script.statement-terminator","스크립트 문장 구분자","SQL Server 연속 문장의 구분자를 조정하고 SQL Server로 옮기는 마지막 MERGE의 종료를 확인합니다.",
            "SELECT_LIST_OR_MERGE","TERMINATED_STATEMENT","BATCH SET_OPERATION COMMENT_ATTACHMENT",
            "각 문장의 의미와 대상 스크립트의 문장 수 및 경계를 대조합니다.","DialectVerifierTest.adjacentReadsPreserveSetOperationsAndTrailingComments",
            "DialectVerifierTest.implicitBatchesSeparateCteConsumersAndKeepInsertSourcesTogether",
            "DialectVerifierTest.closedServerBlocksReleaseOnlyIndependentFollowingStatements",
            "DialectVerifierTest.implicitSessionCommandsRetainSeparateDownstreamDiagnostics",
            "DialectVerifierTest.mergeAccountsForOneSourceRowAndBothBranches"),
    COMMENT_DELIMITER("comment.line-delimiter","행 주석 구분자","일반 주석의 본문과 행 끝을 보존하며 대상의 실행형 주석·힌트로 바뀌지 않아야 합니다.",
            "COMMENT DIALECT","COMMENT","EXECUTION_BOUNDARY LINE_ENDING HINT",
            "주석 본문·순서·부착 위치와 주변 실행 토큰을 대조합니다.","CoreContractTest.commentBodyAndExecutionBoundary",
            "DialectVerifierTest.disabledVersionGuardsRetainPayloadAndAdjacentLiveExpressions",
            "DialectVerifierTest.bareCarriageReturnKeepsServerCommentPayloadInactive",
            "DialectVerifierTest.delimiterChangesNeverCreateMapperParameters",
            "DialectVerifierTest.legacyHashReservationIsLocalToTheMapper",
            "DialectVerifierTest.nestedCommentEdgesAreChangedOnlyAtClosedLineBoundaries",
            "DialectVerifierTest.commentEvidenceFollowsEachDirectedProfile"),
    LOGICAL_CAST("cast.logical","논리값 CAST","명시적인 참·거짓·NULL과 JDBC BIT 수신 계약을 보존합니다.",
            "LOGICAL","LOGICAL","NULL BOOLEAN",
            "값과 타입 토큰의 역할 및 NULL 관측을 확인합니다.","DialectVerifierTest.logicalCastsKeepTruthAndNullInBothDirections"),
    BOUNDED_NUMBER_CAST("cast.bounded-number","고정 범위 중간 CAST","외부 DECIMAL 변환 전 중간값과 소수 자릿수를 보존합니다.",
            "NUMERIC","EXACT_DECIMAL","OVERFLOW ROUNDING SIGN",
            "금액 범위와 BIT의 0·1 입력 및 외부 반환 계약을 대조합니다.","DialectVerifierTest.boundedIntermediateRequiresExactInputAndConsumer"),
    BINARY_FLOAT_CAST("cast.binary-float","이진 부동소수점 CAST","리터럴·컬럼·바인딩의 전체 값 범위와 유효 비트 수를 대조합니다.",
            "NUMERIC","APPROXIMATE","PRECISION ROUNDING SIGN",
            "양쪽 유효 비트 수와 이진 표현 가능성을 대조합니다.","DialectVerifierTest.binaryFloatCastsRequireExactValueAndSignificand",
            "DialectVerifierTest.exceptionalFloatInputsKeepTheirOwnFailureAndNoReplacement",
            "DialectVerifierTest.sparseBinaryChoicesRetainOnlyProvenReceiverWidths"),
    SIGNED_CAST("cast.signed-integer","부호 있는 정수 CAST","입력값과 반환 타입이 양쪽의 signed 범위에 들어야 합니다.",
            "NUMERIC","SIGNED_INTEGER","OVERFLOW ROUNDING SIGN",
            "값·NULL·비트 폭 및 오류 조건을 다시 계산합니다.","CoreContractTest.targetFunctionSignatureIsRecomputed"),
    ABSOLUTE("function.absolute-resolution","정수 절댓값","내장 오버로드, 인자 타입·범위와 NULL 계약이 확인되어야 합니다.",
            "SIGNED_INTEGER","SIGNED_INTEGER","MINIMUM_VALUE OVERLOAD NULL",
            "대상 이름 해석과 반환 타입 및 최솟값 overflow를 대조합니다.","CoreContractTest.targetFunctionSignatureIsRecomputed"),
    POSTFIX_CAST("cast.postfix","후위 타입 변환","피연산자와 대상 타입, 값 범위가 확인된 PostgreSQL 후위 형변환을 CAST로 표현합니다.",
            "EXPRESSION TYPE","TYPED_VALUE","NULL PRECISION SCALE BIND_ORDER",
            "중첩 형변환의 순서와 반환 타입, 주석 및 바인딩 위치를 대조합니다.","DialectVerifierTest.postfixCastsPreserveOperandBoundaries",
            "DialectVerifierTest.sameCoordinateCyclesAndBranchesCannotReachTheCandidate"),
    DROP_IDENTITY_CAST("cast.identity-predicate","조건의 동일 타입 CAST","컬럼의 숫자 타입과 CAST 타입이 같고 대상에 별도 구문 변경이 필요할 때 적용합니다.",
            "NUMERIC_COLUMN","SAME_NUMERIC_COLUMN","DOMAIN NULL INDEX_ACCESS",
            "대상 비교 구문이 같은 컬럼·값·타입·NULL을 유지하는지 확인합니다.","DialectVerifierTest.predicateCastKeepsIndexColumnIdentity"),
    BOOLEAN_TEST("predicate.boolean-test","참과 거짓 판정","비교 조건의 참·거짓과 SQL UNKNOWN을 구별해야 합니다.",
            "PREDICATE","PREDICATE","SQL_UNKNOWN EVALUATION_COUNT",
            "대상 CASE가 원본 조건을 한 번 평가하고 같은 판정을 만드는지 대조합니다.","DialectVerifierTest.truthTestsKeepUnknownAndEvaluateTheConditionOnce"),
    STRING_QUOTE("literal.string-delimiters","문자열 인용 구분자","대체 인용 문자열의 값과 실행 경계를 보존해야 합니다.",
            "STRING","SAME_STRING","QUOTE SQL_NULL TOKEN_SCOPE BACKSLASH_MODE",
            "원본과 일반 작은따옴표 문자열의 실제 값과 토큰 경계를 대조합니다.","DialectVerifierTest.alternateQuotesKeepInactiveSqlInsideTheLiteral",
            "DialectVerifierTest.plainBackslashesRequireStableValueAndCommentBoundaries",
            "DialectVerifierTest.unicodeEscapesPreserveLiteralValueAndSqlBoundaries"),
    EXACT_DECIMAL("cast.exact-decimal","고정소수점 CAST","원본과 대상이 명시된 정밀도·scale을 지원하고 상수가 정확하게 표현되어야 합니다.",
            "NUMERIC PRECISION SCALE","DECIMAL","PRECISION SCALE OVERFLOW",
            "타입명 토큰만 바꾸고 대상에서 값·정밀도·scale·NULL을 다시 계산합니다.","DirectionContractTest.exactNumericProjection",
            "DialectVerifierTest.independentReturnMutationsAcrossAllDirections",
            "DialectVerifierTest.mixedNumericBoundsRetainTypedSlotsAndNulls",
            "DialectVerifierTest.independentCastLossReasonsAcrossAllDirections",
            "DialectVerifierTest.nestedExactBoundsInEveryDirection",
            "DialectVerifierTest.nestedNumericChoicesPreserveEvaluationAndDomain",
            "DialectVerifierTest.decimalModifiersPreserveSpellingAndProveOmittedZeroScale"),
    DERIVED_COLUMNS("relation.derived-columns","파생 테이블 열 목록 보완","생략된 열 이름과 대상의 명시적 열 목록을 확인합니다.",
            "DERIVED RELATION","RELATION","COLUMN_ORDER NAME_COLLISION",
            "대상 선언의 각 이름과 참조 위치를 원래 출력 순서와 대조합니다.","DialectVerifierTest.partialDerivedListsAppendOnlyInheritedNames"),
    TABLE_ALIAS("relation.alias-keyword","테이블 별칭 AS","대상 서버가 테이블 별칭 앞의 AS를 금지하고 별칭 이름과 참조가 유지되어야 합니다.",
            "RELATION ALIAS","RELATION","NAME_COLLISION SCOPE",
            "재파싱한 FROM 구문과 관계 이름, 컬럼 참조를 대조합니다.","DialectVerifierTest.tableAliasKeywordBelongsOnlyToTheRelation"),
    TIMESTAMP_FORMAT("format.civil-timestamp","날짜·시간 표시 형식","시각·필드 순서·자릿수와 12시간제의 오전·오후 표시 언어 및 대소문자를 확인합니다.",
            "TEMPORAL DATETIME_FORMAT","CHARACTER","FIELD_WIDTH FRACTION_DIGITS LOCALE",
            "대상에서 날짜 값과 마스크를 다시 읽어 필드·폭·구분자와 NULL 판정을 비교합니다.","DialectVerifierTest.timestampMaskOwnsOnlyItsFormatArgument"),
    NULL_ORDER("order.null-placement","결과 및 윈도 정렬의 NULL 위치","정렬 키의 타입·참조 대상과 각 방언의 기본 NULL 정렬 순서가 확인되어야 합니다.",
            "SORT_KEY DIRECTION","ORDERED_ROWS","NULL_POSITION TIES",
            "정렬 키의 순번·방향·유효 NULL 위치와 주변 원문을 독립 대조합니다.","DialectVerifierTest.nullPlacementUsesOnlyTheOwnedSortKey",
            "DialectVerifierTest.nullPlacementEvidenceSeparatesAnalyticAndFinalOrder",
            "DialectVerifierTest.strictSortExpressionsRequireEveryNullableOwner",
            "DialectVerifierTest.firstNonNullOrderingRequiresAllInputsToBeNull",
            "DialectVerifierTest.temporalKeyPagingKeepsNullOrderingAndUniqueness",
            "DialectVerifierTest.windowAndResultOrderShareNullPlacementWithoutSharingTheirKeys",
            "DialectVerifierTest.windowNullDiscriminatorsPreservePeersAndSourceComments"),
    FIRST_NON_NULL("function.first-non-null","첫 번째 NULL 이외의 값","명시 반환 타입 또는 정수 조건식에서 인자의 값 영역과 평가 안전성을 확인합니다.",
            "EXPRESSION EXPRESSION+","COMMON_TYPE","EVALUATION_ORDER NULL IMPLICIT_CAST",
            "대상 함수의 인자 순서, 타입, 반환 값과 SQL NULL을 대조합니다.","DialectVerifierTest.numericFallbackPreservesInputsAndResultType"),
    IDENTIFIER("projection.label","식별자 및 반환 label","원본의 실제 이름과 대상의 folding·인용 규칙을 확인해야 합니다.",
            "IDENTIFIER SCOPE","QUALIFIED_NAME","CASE_FOLDING NAME_COLLISION RESOLUTION",
            "대상 scope와 반환 label이 원본과 같아야 합니다.","CoreContractTest.columnUsesSourceAndDestinationSchema",
            "DialectVerifierTest.functionSpacingIsScopedToDialectVersionAndSession",
            "DialectVerifierTest.tiberoObjectWidthsUseDecodedNamesAcrossSchemaInputs");

    public final String id,title,precondition,verification,testId;
    public final List<String> inputDomains,lossRisks,testIds;
    public final String resultDomain;
    Rule(String id,String title,String precondition,String inputs,String result,String losses,String verification,String testId,String... relatedTests) {
        List<String> evidence=new ArrayList<>(relatedTests.length+1);
        evidence.add(testId);
        Collections.addAll(evidence,relatedTests);
        testIds=Collections.unmodifiableList(evidence);
        inputDomains=Collections.unmodifiableList(Arrays.asList(inputs.split(" ")));
        resultDomain=result;
        lossRisks=Collections.unmodifiableList(Arrays.asList(losses.split(" ")));
        this.id=id; this.title=title; this.precondition=precondition; this.verification=verification; this.testId=testId;
    }

    private static final Map<String,Rule> BY_ID=new LinkedHashMap<>();
    static {
        for (Rule rule:values()) if (BY_ID.put(rule.id,rule)!=null)
            throw new IllegalStateException("Duplicate rule identifier");
    }
    /** Stable inventory revision, independent of test evidence and display text. */
    public static String catalogVersion() { return Revision.HASH; }

    private static final class Revision {
        static final String HASH=io.utililabs.jsm.source.ContentHash.hashUtf8(out->{
            try {
                out.write("nativeChecks/10\nclientExit/2\nsnapshotEvidence/5\noutputDomains/4\nconsumerExecution/13\nstaticFragmentGuard/2\nboundedDigitSearch/4\nsignedMagnitude/2\nexactReciprocal/1\nscriptDeclarationLifetime/6\nforeignNullMatch/1\nlegacyIteration/2\nmapperStatementIds/2\nmapperCallSignatures/4\ntextIntegerChoices/6\nnumericTrimLayout/3\nruntimeContext/1\nclockIntervals/1\ncalendarOffsets/2\norderKeywordStyle/1\nwriteKeyCoverage/3\nscriptIdentity/3\nindependentParse/3\njoinedTableScope/6\nmixedGrouping/3\nnumericFrame/2\nxmlLineEnds/1\nrecursiveDrivers/3\n");
                // Include native syntax that has no rewriting rule. Capture
                // missing dialects explicitly and use stable dialect order.
                for (DialectGrammar.Production production:DialectGrammar.Production.values()) {
                    out.write(production.name());
                    for (Dialect dialect:Dialect.values()) {
                        out.write(' ');
                        out.write(dialect.id());
                        out.write('=');
                        out.write(production.versions.getOrDefault(dialect.id(),"FORBIDDEN"));
                    }
                    out.write('\n');
                }
                // The native syntax evidence is part of replay identity, even
                // when a production never owns an edit of its own.
                for (SqlPlan.Feature feature:SqlPlan.Feature.values()) {
                    out.write(feature.name());
                    if (feature.production!=null) {
                        out.write('=');
                        out.write(feature.production.name());
                        out.write(feature.production.versions.toString());
                    }
                    out.write('\n');
                }
                for (Rule rule:values()) {
                    out.write(rule.id);
                    out.write('\n');
                    out.write(rule.precondition);
                    out.write('\n');
                    out.write(rule.inputDomains.toString());
                    out.write('\n');
                    out.write(rule.lossRisks.toString());
                    out.write('\n');
                    out.write(rule.verification);
                    out.write('\n');
                    out.write(rule.resultDomain);
                    out.write('\n');
                    out.write(rule.versionCondition(rule.productionVersions()));
                    out.write('\n');
                    for (Direction direction:directions(null,null,rule)) {
                        out.write(direction.from+"@"+direction.fromBaseline+">"+direction.to+"@"+direction.toBaseline);
                        out.write('\n');
                    }
                }
            } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
        });
    }

    static boolean registered(String id) { return BY_ID.containsKey(id); }

    public static Rule find(String id) {
        Rule rule=BY_ID.get(id);
        if (rule==null) throw new IllegalArgumentException("Unknown rule. Use explain -h");
        return rule;
    }

    /** Baseline edge where the rule may apply after its source and target contracts are verified. */
    public static final class Direction {
        public final String from,to,fromBaseline,toBaseline;
        private Direction(Dialect from,Dialect to) {
            this.from=from.id(); this.to=to.id(); fromBaseline=from.baseline; toBaseline=to.baseline;
        }
    }

    public Map<String,Object> describe(Dialect from,Dialect to) {
        return describe(from,to,true);
    }

    /** Per-production status is evidence, not a blanket decision on a direction. */
    public Map<String,Object> describeProfiles(DialectProfile from,DialectProfile to) {
        DialectProfile.requireProfiles(from,to);
        Map<String,Object> result=new LinkedHashMap<>(describe(from.dialect,to.dialect));
        result.putAll(directionEvidence(from,to));
        return Collections.unmodifiableMap(result);
    }

    /** Version and grammar evidence for one directed edge, without SQL or session values. */
    public Map<String,Object> directionEvidence(DialectProfile from,DialectProfile to) {
        return directionEvidence(from,to,Collections.emptySet());
    }

    /** Include only surrounding productions observed on this directed edge. */
    public Map<String,Object> directionEvidence(DialectProfile from,DialectProfile to,Set<SqlPlan.Feature> features) {
        DialectProfile.requireProfiles(from,to);
        features=SqlPlan.Feature.snapshot(features);
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("source",from.dialect.id()+"@"+from.version);
        result.put("target",to.dialect.id()+"@"+to.version);
        result.put("sourceContext",from.contextId());
        result.put("targetContext",to.contextId());
        if (this==COMMENT_DELIMITER) {
            result.put("sourceComments",from.commentEvidence());
            result.put("targetComments",to.commentEvidence());
        }
        if (this==NULL_ORDER) {
            result.put("sourceNullPlacement",OrderKey.placementEvidence(from));
            result.put("targetNullPlacement",OrderKey.placementEvidence(to));
        }
        Map<String,Map<String,String>> checks=new LinkedHashMap<>();
        Set<String> names=new LinkedHashSet<>(productionVersions().keySet());
        if (features.contains(SqlPlan.Feature.DDL_DROP_GUARD)) {
            result.put("dropGuardTests",grammarTests(DialectGrammar.Production.DROP_IF_EXISTS));
        }
        // Direction-level evidence is the union of statement features on
        // this edge. A catalog alternative alone is not a source observation.
        Set<String> observed=new LinkedHashSet<>();
        for (SqlPlan.Feature feature:features) {
            if (feature.production!=null) observed.add(feature.production.name());
        }
        names.addAll(observed);
        result.put("observedProductions",Collections.unmodifiableList(new ArrayList<>(observed)));
        for (String name:names) {
            DialectGrammar.Production production=DialectGrammar.Production.valueOf(name);
            Map<String,String> pair=new LinkedHashMap<>();
            pair.put("from",production.support(from).name());
            pair.put("to",production.support(to).name());
            checks.put(name,Collections.unmodifiableMap(pair));
        }
        if (!checks.isEmpty()) result.put("profileChecks",Collections.unmodifiableMap(checks));
        return Collections.unmodifiableMap(result);
    }

    public Map<String,Object> explainEvidence() {
        return describe(null,null,false);
    }

    private Map<String,Object> describe(Dialect from,Dialect to,boolean includeDirections) {
        Map<String,Object> detail=new LinkedHashMap<>();
        detail.put("id",id); detail.put("title",title); detail.put("feature",id.substring(0,id.indexOf('.')));
        detail.put("inputDomains",inputDomains); detail.put("resultDomain",resultDomain); detail.put("lossRisks",lossRisks);
        detail.put("precondition",precondition); detail.put("verification",verification);
        detail.put("testId",testId); detail.put("testIds",testIds);
        detail.put("references",Collections.unmodifiableList(references()));
        Map<String,Map<String,String>> versions=productionVersions();
        if (!versions.isEmpty()) detail.put("productionVersions",versions);
        detail.put("versionCondition",versionCondition(versions));
        if (includeDirections) detail.put("candidateDirections",directions(from,to,this));
        return Collections.unmodifiableMap(detail);
    }

    public static List<Direction> directions(Dialect from,Dialect to) { return directions(from,to,null); }

    private static List<Direction> directions(Dialect from,Dialect to,Rule rule) {
        List<Direction> directions=new ArrayList<>();
        for (Dialect origin:Dialect.values()) if (from==null || from==origin)
            for (Dialect destination:Dialect.values()) if (origin!=destination && (to==null || to==destination) &&
                    (rule==null || rule.applicable(origin,destination)))
                directions.add(new Direction(origin,destination));
        return Collections.unmodifiableList(directions);
    }

    // Invert the catalog once. A matching alternative links to the rule's
    // references but never means an edit was made or the grammar was accepted.
    private static final class GrammarLinks {
        static final Map<String,List<String>> RULES=build();
        private static Map<String,List<String>> build() {
            Map<String,List<String>> links=new LinkedHashMap<>();
            for (Rule rule:values()) for (String production:rule.productionVersions().keySet())
                links.computeIfAbsent(production,key->new ArrayList<>()).add(rule.id);
            links.replaceAll((name,ids)->Collections.unmodifiableList(ids));
            return Collections.unmodifiableMap(links);
        }
    }

    static List<String> grammarRules(DialectGrammar.Production production) {
        return GrammarLinks.RULES.getOrDefault(production.name(),Collections.emptyList());
    }

    static List<String> grammarTests(DialectGrammar.Production production) {
        switch (production) {
            case DROP_IF_EXISTS:
                return Collections.unmodifiableList(Arrays.asList(
                        "DialectVerifierTest.dropRequiresIndependentOwnershipAndDependencyEvidence",
                        "DialectVerifierTest.sequenceRemovalRequiresBothAllocationAndIsolationEvidence"));
            case QUERY_CTE: case MYSQL_CTE:
                return Collections.singletonList("DialectVerifierTest.nativeCteAndMutationVersionsAreProvedIndependently");
            default: return Collections.emptyList();
        }
    }

    private Map<String,Map<String,String>> productionVersions() {
        switch (this) {
            case JOIN_MERGED_KEY: return versions(DialectGrammar.Production.FULL_OUTER_JOIN);
            case EXACT_DECIMAL: return versions(DialectGrammar.Production.NUMERIC_EXTREME,
                    DialectGrammar.Production.NUMERIC_NULLIF);
            case DDL_TYPE: case DDL_NULLABILITY: return versions(DialectGrammar.Production.UNPADDED_VARBINARY,
                    DialectGrammar.Production.FOREIGN_SET_DEFAULT);
            case BOOLEAN_TEST: return versions(DialectGrammar.Production.NATIVE_TRUTH_TEST);
            case RECURSIVE_KEYWORD: return versions(DialectGrammar.Production.QUERY_CTE,
                    DialectGrammar.Production.EXPLICIT_RECURSIVE_CTE);
            case TEMPORAL_TRUNCATION: return versions(DialectGrammar.Production.CIVIL_TRUNCATION);
            case TEMPORAL_FIELD: return versions(DialectGrammar.Production.PG_EXACT_EXTRACT);
            case TRANSACTION_CONTROL: return versions(DialectGrammar.Production.SAVEPOINT_REPLACE,
                    DialectGrammar.Production.SAVEPOINT_SHADOW);
            case AGGREGATE: return versions(DialectGrammar.Production.AGGREGATE_FILTER);
            case STRING_TRIM: return versions(DialectGrammar.Production.SPACE_TRIM);
            case TEXT_SEARCH: return versions(DialectGrammar.Production.SEARCH_INSTR,
                    DialectGrammar.Production.SEARCH_INSTR_START,
                    DialectGrammar.Production.SEARCH_INSTR_OCCURRENCE,
                    DialectGrammar.Production.SEARCH_STRPOS,
                    DialectGrammar.Production.SEARCH_LOCATE,
                    DialectGrammar.Production.SEARCH_POSITION,
                    DialectGrammar.Production.SEARCH_CHARINDEX);
            case TEXT_CONCAT: return versions(DialectGrammar.Production.CONCAT_FUNCTION,DialectGrammar.Production.CONCAT_WS);
            case GROUPING_FLATTEN: return versions(DialectGrammar.Production.STANDARD_GROUPING);
            case GROUPING_ROLLUP: return versions(DialectGrammar.Production.STANDARD_GROUPING,DialectGrammar.Production.GROUPING_INDICATOR,
                    DialectGrammar.Production.ORDERED_SUFFIX_ROLLUP);
            case NUMERIC_ROUNDING: return versions(DialectGrammar.Production.EXACT_ROUND_TRUNC);
            case NULL_COMPARISON: return versions(DialectGrammar.Production.DISTINCT_PREDICATE);
            case MAPPED_FUNCTION: return versions(DialectGrammar.Production.FUNCTION_DEFAULTS);
            case PROCEDURE_CALL: return versions(DialectGrammar.Production.PROCEDURE_DEFAULTS,
                    DialectGrammar.Production.PROCEDURE_IN_EXPRESSION);
            case WINDOW_RANK: return versions(DialectGrammar.Production.WINDOW_RANK);
            case WINDOW_CAST_RANK: return versions(DialectGrammar.Production.WINDOW_CAST_RANK,DialectGrammar.Production.WINDOW_RANK,DialectGrammar.Production.WINDOW_VALUE);
            case WINDOW_AGGREGATE: case WINDOW_VALUE: return versions(DialectGrammar.Production.WINDOW_VALUE,
                    DialectGrammar.Production.WINDOW_NUMERIC_RANGE);
            case CLOCK_UTC: return versions(DialectGrammar.Production.STATEMENT_UTC);
            case STRING_AGGREGATE: return versions(DialectGrammar.Production.STRING_AGGREGATE);
            case TEMPORAL_DIFFERENCE: return versions(DialectGrammar.Production.TEMPORAL_DIFFERENCE,DialectGrammar.Production.TEMPORAL_DIFFERENCE_BIG);
            case JSON_PRESENCE: return versions(DialectGrammar.Production.JSON_PRESENCE,
                    DialectGrammar.Production.JSON_PATH_QUESTION,DialectGrammar.Production.QUOTED_JSON_MEMBER);
            case JSON_SCALAR: return versions(DialectGrammar.Production.JSON_SCALAR,DialectGrammar.Production.DYNAMIC_JSON_PATH,
                    DialectGrammar.Production.QUOTED_JSON_MEMBER);
            case SEQUENCE_CURRENT: case SEQUENCE_NEXT: case DDL_SEQUENCE: return versions(DialectGrammar.Production.SEQUENCE);
            case INSERT_ROWS: return versions(DialectGrammar.Production.MULTI_ROW_VALUES);
            case DML_RETURN_ROWS: return versions(DialectGrammar.Production.RETURNING,DialectGrammar.Production.OUTPUT);
            case DML_UPSERT: return versions(DialectGrammar.Production.ON_CONFLICT,DialectGrammar.Production.DUPLICATE_UPDATE);
            case DDL_INDEX: return versions(DialectGrammar.Production.DESC_INDEX);
            case SET_DIFFERENCE: return versions(DialectGrammar.Production.SET_DISTINCT,
                    DialectGrammar.Production.MINUS_KEYWORD,DialectGrammar.Production.EXCEPT_KEYWORD);
            case SINGLETON_SOURCE: return versions(DialectGrammar.Production.SYSTEM_DUAL,DialectGrammar.Production.SELECT_WITHOUT_FROM);
            case DERIVED_COLUMNS: return versions(DialectGrammar.Production.DERIVED_COLUMN_LIST);
            case TABLE_ALIAS: return versions(DialectGrammar.Production.TABLE_ALIAS_AS);
            case DML_MATCHING_ROWS: return versions(DialectGrammar.Production.UPDATE_TARGET_ALIAS,
                    DialectGrammar.Production.DELETE_TARGET_ALIAS);
            case SET_MULTIPLICITY: return versions(DialectGrammar.Production.SET_ALL,
                    DialectGrammar.Production.EXPLICIT_UNION_DISTINCT,DialectGrammar.Production.EXPLICIT_SET_DISTINCT);
            case LEGACY_OUTER_JOIN: return versions(DialectGrammar.Production.MARKED_OUTER_JOIN);
            case LATERAL_JOIN: return versions(DialectGrammar.Production.APPLY,DialectGrammar.Production.LATERAL);
            case STATEMENT_TERMINATOR: return versions(DialectGrammar.Production.MERGE);
            case ROW_LIMIT: return versions(DialectGrammar.Production.LIMITED_IN_DERIVED_TABLE,DialectGrammar.Production.FETCH,DialectGrammar.Production.FETCH_TIES);
            default: return Collections.emptyMap();
        }
    }

    private static Map<String,Map<String,String>> versions(DialectGrammar.Production... productions) {
        Map<String,Map<String,String>> versions=new LinkedHashMap<>();
        for (DialectGrammar.Production production:productions) versions.put(production.name(),production.versions);
        return Collections.unmodifiableMap(versions);
    }

    private String versionCondition(Map<String,Map<String,String>> versions) {
        if (!versions.isEmpty()) {
            StringJoiner message=new StringJoiner(" / ");
            versions.forEach((production,criteria)->{
                StringJoiner conditions=new StringJoiner(", ");
                criteria.forEach((db,version)->conditions.add(db+" "+version));
                message.add(production+" ("+conditions+")");
            });
            if (this==NULL_COMPARISON) message.add("SQL Server 2022 이전은 비교 컬럼과 상대 값의 비NULL 근거 필요");
            if (this==CLOCK_UTC) message.add("원본과 대상의 문장 시각 설정 확인");
            if (this==EXACT_DECIMAL) message.add("각 조건은 CAST 내부에서 해당 비교 함수를 사용한 경우에만 적용");
            return message.toString();
        }
        return "방언 프로필과 각 규칙의 적용 전제 확인";
    }

    private List<String> references() {
        switch (this) {
            case NULL_ORDER:
                return Arrays.asList("https://www.postgresql.org/docs/16/queries-order.html",
                        "https://dev.mysql.com/doc/refman/8.4/en/working-with-null.html",
                        "https://mariadb.com/docs/server/reference/data-types/null-values",
                        "https://tmaxtibero.blog/wp-content/uploads/2025/01/Tibero_7_SQL-%EC%B0%B8%EC%A1%B0-%EC%95%88%EB%82%B4%EC%84%9C-SQL-Reference-Guide_v7.2.2.pdf#page=145",
                        "https://tmaxtibero.blog/wp-content/uploads/2025/01/Tibero_7_SQL-%EC%B0%B8%EC%A1%B0-%EC%95%88%EB%82%B4%EC%84%9C-SQL-Reference-Guide_v7.2.2.pdf#page=392",
                        "https://learn.microsoft.com/en-us/sql/t-sql/queries/select-order-by-clause-transact-sql?view=sql-server-ver16",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/SELECT.html");
            case DERIVED_COLUMNS:
                return Arrays.asList("https://www.postgresql.org/docs/16/queries-table-expressions.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/derived-tables.html",
                        "https://mariadb.com/docs/server/reference/sql-statements/data-manipulation/selecting-data/subqueries/subqueries-in-a-from-clause-derived-tables",
                        "https://learn.microsoft.com/en-us/sql/t-sql/queries/from-transact-sql?view=sql-server-ver16");
            case MAPPED_OBJECT: case MAPPED_WILDCARD: case TABLE_ALIAS: case PROJECTION_LABEL: case SINGLETON_SOURCE:
                return Arrays.asList("https://www.postgresql.org/docs/16/queries-table-expressions.html",
                        "https://www.postgresql.org/docs/16/sql-select.html",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/SELECT.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/queries/from-transact-sql?view=sql-server-ver16");
            case IDENTIFIER:
                return Arrays.asList("https://technet.tmax.co.kr/upload/download/online/tibero/pver-20240502-000002/tibero_admin/chapter_04.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/statements/set-quoted-identifier-transact-sql?view=sql-server-ver16",
                        "https://dev.mysql.com/doc/refman/8.0/en/function-resolution.html",
                        "https://mariadb.com/docs/server/server-management/variables-and-modes/sql_mode#ignore_space",
                        "https://github.com/MariaDB/server/blob/10.11/sql/lex.h#L744-L791",
                        "https://www.postgresql.org/docs/16/sql-syntax-lexical.html",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/SELECT.html");
            case DDL_TYPE: case DDL_NULLABILITY:
                return Arrays.asList("https://www.postgresql.org/docs/16/ddl-constraints.html#DDL-CONSTRAINTS-FK",
                        "https://learn.microsoft.com/en-us/sql/t-sql/statements/create-table-transact-sql?view=sql-server-ver16",
                        "https://learn.microsoft.com/en-us/sql/t-sql/statements/set-ansi-padding-transact-sql?view=sql-server-ver16",
                        "https://dev.mysql.com/doc/refman/8.0/en/binary-varbinary.html",
                        "https://mariadb.com/docs/server/reference/data-types/string-data-types/varbinary",
                        "https://www.postgresql.org/docs/16/sql-altertable.html",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/ALTER-TABLE.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/statements/alter-table-column-definition-transact-sql?view=sql-server-ver16",
                        "https://mariadb.com/docs/server/reference/sql-statements/data-definition/alter/alter-table",
                        "https://dev.mysql.com/doc/refman/8.0/en/alter-table.html");
            case DDL_FINITE: case EXACT_DECIMAL:
                return Arrays.asList("https://www.postgresql.org/docs/16/datatype-numeric.html",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Data-Types.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/data-types/decimal-and-numeric-transact-sql?view=sql-server-ver16",
                        "https://dev.mysql.com/doc/refman/8.0/en/fixed-point-types.html",
                        "https://mariadb.com/docs/server/reference/data-types/numeric-data-types/decimal");
            case DDL_COMMENT:
                return Arrays.asList("https://www.postgresql.org/docs/16/sql-comment.html",
                        "https://learn.microsoft.com/en-us/sql/relational-databases/system-stored-procedures/sp-addextendedproperty-transact-sql?view=sql-server-ver16");
            case SEQUENCE_CURRENT:
                return Arrays.asList("https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Sequence-Pseudocolumns.html",
                        "https://www.postgresql.org/docs/16/functions-sequence.html",
                        "https://mariadb.com/docs/server/reference/sql-structure/sequences/sequence-functions/previous-value-for-sequence_name");
            case DDL_SEQUENCE: case SEQUENCE_NEXT:
                return Arrays.asList("https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/CREATE-SEQUENCE.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/statements/create-sequence-transact-sql?view=sql-server-ver16",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Sequence-Pseudocolumns.html",
                        "https://www.postgresql.org/docs/16/sql-createsequence.html",
                        "https://mariadb.com/docs/server/reference/sql-structure/sequences/create-sequence");
            case TIMESTAMP_CAST: case TEMPORAL_INPUT: case DATE_INPUT:
                return Arrays.asList("https://www.postgresql.org/docs/16/datatype-datetime.html",
                        "https://www.postgresql.org/docs/16/functions-formatting.html",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Format-Models.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/data-types/datetime2-transact-sql?view=sql-server-ver16",
                        "https://mariadb.com/docs/server/reference/sql-functions/date-time-functions/str_to_date",
                        "https://dev.mysql.com/doc/refman/8.0/en/date-and-time-functions.html");
            case STRING_AGGREGATE:
                return Arrays.asList("https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/LISTAGG.html",
                        "https://www.postgresql.org/docs/16/functions-aggregate.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/aggregate-functions.html",
                        "https://mariadb.com/docs/server/reference/sql-functions/aggregate-functions/group_concat",
                        "https://learn.microsoft.com/en-us/sql/t-sql/functions/string-agg-transact-sql?view=sql-server-ver16");
            case TEMPORAL_TRUNCATION:
                return Arrays.asList("https://www.postgresql.org/docs/16/functions-datetime.html#FUNCTIONS-DATETIME-TRUNC",
                        "https://learn.microsoft.com/en-us/sql/t-sql/functions/datetrunc-transact-sql?view=sql-server-ver16");
            case TEMPORAL_DIFFERENCE:
                return Arrays.asList("https://learn.microsoft.com/en-us/sql/t-sql/functions/datediff-transact-sql?view=sql-server-ver16",
                        "https://dev.mysql.com/doc/refman/8.0/en/date-and-time-functions.html",
                        "https://mariadb.com/docs/server/reference/sql-functions/date-time-functions/timestampdiff");
            case TEMPORAL_FIELD: case TEMPORAL_SHIFT:
                return Arrays.asList("https://www.postgresql.org/docs/16/functions-datetime.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/date-and-time-functions.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/functions/datepart-transact-sql?view=sql-server-ver16",
                        "https://mariadb.com/docs/server/reference/sql-functions/date-time-functions/timestampadd");
            case JSON_PRESENCE:
                return Arrays.asList("https://www.postgresql.org/docs/9.4/functions-json.html",
                        "https://www.postgresql.org/docs/12/functions-json.html",
                        "https://www.postgresql.org/docs/16/functions-json.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/json.html",
                        "https://mariadb.com/docs/server/reference/sql-functions/special-functions/json-functions/jsonpath-expressions",
                        "https://learn.microsoft.com/en-us/sql/relational-databases/json/json-path-expressions-sql-server?view=sql-server-ver16",
                        "https://dev.mysql.com/doc/refman/8.0/en/json-search-functions.html",
                        "https://mariadb.com/docs/server/reference/sql-functions/special-functions/json-functions/json_contains_path",
                        "https://learn.microsoft.com/en-us/sql/t-sql/functions/json-path-exists-transact-sql");
            case JSON_SCALAR:
                return Arrays.asList("https://www.postgresql.org/docs/9.4/functions-json.html",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/adjsn/json-path-expressions.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/functions/json-value-transact-sql?view=sql-server-ver16",
                        "https://mariadb.com/docs/server/reference/sql-functions/special-functions/json-functions/json_value",
                        "https://www.postgresql.org/docs/16/functions-json.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/json.html",
                        "https://mariadb.com/docs/server/reference/sql-functions/special-functions/json-functions/jsonpath-expressions",
                        "https://learn.microsoft.com/en-us/sql/relational-databases/json/json-path-expressions-sql-server?view=sql-server-ver16",
                        "https://dev.mysql.com/doc/refman/8.0/en/json-search-functions.html");
            case BINARY_HEX:
                return Arrays.asList("https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/HEXTORAW.html",
                        "https://www.postgresql.org/docs/16/functions-binarystring.html");
            case NUMERIC_ROUNDING:
                return Arrays.asList("https://www.postgresql.org/docs/16/functions-math.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/mathematical-functions.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/functions/round-transact-sql?view=sql-server-ver16");
            case NUMERIC_POWER:
                return Arrays.asList("https://www.postgresql.org/docs/16/functions-math.html",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/POWER.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/functions/power-transact-sql",
                        "https://dev.mysql.com/doc/refman/8.0/en/mathematical-functions.html",
                        "https://mariadb.com/docs/server/reference/sql-functions/numeric-functions/power",
                        "https://tmaxtibero.blog/wp-content/uploads/2025/01/Tibero_7_SQL-%EC%B0%B8%EC%A1%B0-%EC%95%88%EB%82%B4%EC%84%9C-SQL-Reference-Guide_v7.2.2.pdf");
            case INTEGER_QUOTIENT:
                return Arrays.asList("https://www.postgresql.org/docs/16/functions-math.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/language-elements/divide-transact-sql",
                        "https://dev.mysql.com/doc/refman/8.0/en/arithmetic-functions.html",
                        "https://mariadb.com/docs/server/reference/sql-functions/numeric-functions/div");
            case NUMERIC_REMAINDER: case ABSOLUTE:
                return Arrays.asList("https://www.postgresql.org/docs/16/functions-math.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/mathematical-functions.html");
            case GROUPING_ORDER: case GROUPING_UNORDERED:
                return Arrays.asList("https://mariadb.com/docs/server/reference/sql-statements/data-manipulation/selecting-data/group-by",
                        "https://dev.mysql.com/doc/refman/8.0/en/order-by-optimization.html");
            case GROUPING_FLATTEN:
                return Arrays.asList("https://www.postgresql.org/docs/16/queries-table-expressions.html#QUERIES-GROUPING-SETS",
                        "https://learn.microsoft.com/en-us/sql/t-sql/queries/select-group-by-transact-sql");
            case GROUPING_ROLLUP: case AGGREGATE:
                return Arrays.asList("https://www.postgresql.org/docs/9.5/functions-aggregate.html",
                        "https://www.postgresql.org/docs/9.4/release-9-4.html",
                        "https://www.postgresql.org/docs/16/queries-table-expressions.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/queries/select-group-by-transact-sql?view=sql-server-ver16",
                        "https://www.postgresql.org/docs/16/sql-select.html");
            case RECURSIVE_KEYWORD:
                return Arrays.asList("https://www.postgresql.org/docs/release/8.4.0/",
                        "https://mariadb.com/docs/release-notes/community-server/old-releases/10.2/10.2.1",
                        "https://mariadb.com/docs/release-notes/community-server/old-releases/10.2/10.2.2",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/SELECT.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/queries/with-common-table-expression-transact-sql?view=sql-server-ver16",
                        "https://www.postgresql.org/docs/16/queries-with.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/with.html",
                        "https://mariadb.com/docs/server/reference/sql-statements/data-manipulation/selecting-data/common-table-expressions/recursive-common-table-expressions-overview");
            case MAPPER_DATABASE_ID:
                return Arrays.asList("https://mybatis.org/mybatis-3/configuration.html#databaseIdProvider",
                        "https://mybatis.org/mybatis-3/dynamic-sql.html");
            case TEXT_CONCAT:
                return Arrays.asList("https://www.postgresql.org/docs/9.1/release-9-1.html",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Concatenation-Operator.html",
                        "https://www.postgresql.org/docs/16/functions-string.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/string-functions.html");
            case INSERT_ROWS: case INSERT_DEFAULTS:
                return Arrays.asList("https://docs.oracle.com/en/learn/db23ai-sql-features/index.html",
                        "https://www.postgresql.org/docs/release/8.2.0/",
                        "https://www.postgresql.org/docs/16/sql-insert.html",
                        "https://www.postgresql.org/docs/16/ddl-default.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/queries/table-value-constructor-transact-sql?view=sql-server-ver16",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/INSERT.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/insert.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/statements/insert-transact-sql?view=sql-server-ver16");
            case DML_MATCHING_ROWS:
                return Arrays.asList("https://www.postgresql.org/docs/16/sql-update.html",
                        "https://www.postgresql.org/docs/16/sql-delete.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/statements/merge-transact-sql?view=sql-server-ver16",
                        "https://www.postgresql.org/docs/16/sql-merge.html",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/MERGE.html");
            case DML_RETURN_ROWS:
                return Arrays.asList("https://www.postgresql.org/docs/release/8.2.0/",
                        "https://www.postgresql.org/docs/16/dml-returning.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/queries/output-clause-transact-sql?view=sql-server-ver16",
                        "https://mariadb.com/docs/server/reference/sql-statements/data-manipulation/inserting-loading-data/insertreturning");
            case DML_UPSERT:
                return Arrays.asList("https://www.postgresql.org/docs/release/9.5.0/",
                        "https://www.postgresql.org/docs/16/sql-insert.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/insert-on-duplicate.html",
                        "https://mariadb.com/docs/server/reference/sql-statements/data-manipulation/inserting-loading-data/insert-on-duplicate-key-update",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/MERGE.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/statements/merge-transact-sql?view=sql-server-ver16");
            case NUMERIC_DISPLAY: case NUMERIC_LOCALE: case NUMERIC_DECIMAL_WRAPPER:
                return Arrays.asList("https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/TO_CHAR-number.html",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Format-Models.html",
                        "https://www.postgresql.org/docs/16/functions-formatting.html",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/refrn/NLS_SESSION_PARAMETERS.html");
            case STRING_PAD: case STRING_SLICE: case STRING_CASE:
                return Arrays.asList("https://www.postgresql.org/docs/16/functions-string.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/string-functions.html");
            case STRING_TRIM:
                return Arrays.asList("https://www.postgresql.org/docs/16/functions-string.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/string-functions.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/functions/trim-transact-sql");
            case BINARY_COLLATION:
                return Arrays.asList("https://mariadb.com/docs/server/reference/data-types/string-data-types/character-sets/unicode",
                        "https://learn.microsoft.com/en-gb/sql/t-sql/data-types/char-and-varchar-transact-sql",
                        "https://www.postgresql.org/docs/16/datatype-character.html");
            case DIGIT_PATTERN:
                return Arrays.asList("https://dev.mysql.com/doc/refman/8.0/en/regexp.html",
                        "https://mariadb.com/docs/server/reference/sql-functions/string-functions/regular-expressions-functions/regexp");
            case TEXT_LENGTH:
                return Arrays.asList("https://www.postgresql.org/docs/16/functions-string.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/string-functions.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/functions/len-transact-sql?view=sql-server-ver16",
                        "https://mariadb.com/docs/server/reference/sql-functions/string-functions/length");
            case MAPPED_FUNCTION:
                return Arrays.asList("https://www.postgresql.org/docs/16/sql-syntax-calling-funcs.html",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/lnpls/subprogram-parameters.html",
                        "https://docs.oracle.com/javase/8/docs/api/java/sql/DatabaseMetaData.html#getFunctions-java.lang.String-java.lang.String-java.lang.String-");
            case HIERARCHY_ROOT:
                return Arrays.asList("https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Hierarchical-Queries.html",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Hierarchical-Query-Pseudocolumns.html");
            case SET_DIFFERENCE: case SET_MULTIPLICITY:
                return Arrays.asList("https://docs.oracle.com/en/database/oracle/oracle-database/21/sqlrf/The-UNION-ALL-INTERSECT-MINUS-Operators.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/set-operations.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/language-elements/set-operators-union-transact-sql",
                        "https://learn.microsoft.com/en-us/sql/t-sql/language-elements/set-operators-except-and-intersect-transact-sql",
                        "https://mariadb.com/docs/server/reference/sql-statements/data-manipulation/selecting-data/set-operations/intersect",
                        "https://www.postgresql.org/docs/16/sql-select.html");
            case WINDOW_CAST_RANK:
                List<String> ranking=new ArrayList<>(WINDOW_RANK.references());
                Collections.addAll(ranking,"https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/RANK.html",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/DENSE_RANK.html",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/ROW_NUMBER.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/window-function-descriptions.html",
                        "https://mariadb.com/docs/server/reference/sql-functions/special-functions/window-functions/rank",
                        "https://mariadb.com/docs/server/reference/sql-functions/special-functions/window-functions/dense_rank",
                        "https://mariadb.com/docs/server/reference/sql-functions/special-functions/window-functions/row_number",
                        "https://support.tibero.com/hc/ko/articles/13732537991183");
                return ranking;
            case WINDOW_RANK:
                return Arrays.asList("https://www.postgresql.org/docs/8.4/functions-window.html",
                        "https://www.postgresql.org/docs/16/functions-window.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/functions/rank-transact-sql",
                        "https://learn.microsoft.com/en-us/sql/t-sql/functions/dense-rank-transact-sql",
                        "https://learn.microsoft.com/en-us/sql/t-sql/functions/row-number-transact-sql");
            case CLIENT_SUBMISSION:
                return Arrays.asList("https://learn.microsoft.com/en-us/sql/t-sql/language-elements/sql-server-utilities-statements-go?view=sql-server-ver16",
                        "https://www.postgresql.org/docs/16/app-psql.html",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqpug/slash.html",
                        "https://tmaxtibero.blog/wp-content/uploads/2025/01/Tibero_7_%EC%9C%A0%ED%8B%B8%EB%A6%AC%ED%8B%B0-%EC%95%88%EB%82%B4%EC%84%9C-Utility-Guide_v7.2.2.pdf",
                        "https://dev.mysql.com/doc/refman/8.4/en/mysql-commands.html",
                        "https://mariadb.com/docs/server/clients-and-utilities/mariadb-client/mariadb-command-line-client");
            case STATEMENT_TERMINATOR:
                return Arrays.asList("https://learn.microsoft.com/en-us/sql/t-sql/language-elements/transact-sql-syntax-conventions-transact-sql",
                        "https://learn.microsoft.com/en-us/sql/t-sql/language-elements/begin-end-transact-sql?view=sql-server-ver16",
                        "https://learn.microsoft.com/en-us/sql/t-sql/language-elements/try-catch-transact-sql?view=sql-server-ver16",
                        "https://learn.microsoft.com/en-us/sql/t-sql/statements/merge-transact-sql?view=sql-server-ver16");
            case COMMENT_DELIMITER:
                return Arrays.asList("https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Comments.html",
                        "https://www.postgresql.org/docs/16/sql-syntax-lexical.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/comments.html",
                        "https://mariadb.com/docs/server/reference/sql-statements/comment-syntax",
                        "https://learn.microsoft.com/en-us/sql/t-sql/language-elements/slash-star-comment-transact-sql");
            case POSTFIX_CAST: return Collections.singletonList("https://www.postgresql.org/docs/16/sql-expressions.html#SQL-SYNTAX-TYPE-CASTS");
            case LOGICAL_CAST:
                return Arrays.asList("https://www.postgresql.org/docs/16/datatype-boolean.html",
                        "https://github.com/pgjdbc/pgjdbc/blob/REL42.7.4/pgjdbc/src/main/java/org/postgresql/jdbc/TypeInfoCache.java",
                        "https://learn.microsoft.com/en-us/sql/connect/jdbc/using-basic-data-types?view=sql-server-ver16",
                        "https://learn.microsoft.com/en-us/sql/t-sql/data-types/bit-transact-sql?view=sql-server-ver16");
            case BOUNDED_NUMBER_CAST:
                return Arrays.asList("https://learn.microsoft.com/en-us/sql/t-sql/data-types/money-and-smallmoney-transact-sql?view=sql-server-ver16",
                        "https://learn.microsoft.com/en-us/sql/t-sql/data-types/bit-transact-sql?view=sql-server-ver16");
            case BINARY_FLOAT_CAST:
                return Arrays.asList("https://www.postgresql.org/docs/16/datatype-numeric.html",
                        "https://www.postgresql.org/docs/16/datatype.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/data-types/float-and-real-transact-sql?view=sql-server-ver16");
            case SIGNED_CAST: case DROP_IDENTITY_CAST:
                return Arrays.asList("https://dev.mysql.com/doc/refman/8.0/en/cast-functions.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/functions/cast-and-convert-transact-sql?view=sql-server-ver16",
                        "https://www.postgresql.org/docs/16/datatype-numeric.html");
            case BOOLEAN_TEST:
                return Arrays.asList("https://www.postgresql.org/docs/16/functions-comparison.html",
                        "https://mariadb.com/docs/server/reference/sql-structure/operators/comparison-operators/is",
                        "https://learn.microsoft.com/en-us/sql/t-sql/language-elements/case-transact-sql");
            case STRING_QUOTE:
                return Arrays.asList("https://learn.microsoft.com/en-us/sql/t-sql/statements/set-quoted-identifier-transact-sql?view=sql-server-ver16",
                        "https://dev.mysql.com/doc/refman/8.0/en/string-literals.html",
                        "https://mariadb.com/docs/server/reference/sql-structure/sql-language-structure/string-literals",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Literals.html",
                        "https://www.postgresql.org/docs/16/sql-syntax-lexical.html");
            case DDL_ADD_COLUMN:
                return Arrays.asList("https://www.postgresql.org/docs/16/sql-altertable.html",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/ALTER-TABLE.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/statements/alter-table-transact-sql",
                        "https://dev.mysql.com/doc/refman/8.0/en/alter-table.html",
                        "https://mariadb.com/docs/server/reference/sql-statements/data-definition/alter/alter-table",
                        "https://tmaxtibero.blog/wp-content/uploads/2025/01/Tibero_7_SQL-%EC%B0%B8%EC%A1%B0-%EC%95%88%EB%82%B4%EC%84%9C-SQL-Reference-Guide_v7.2.2.pdf");
            case BITWISE:
                return Arrays.asList("https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/BITAND.html",
                        "https://www.postgresql.org/docs/16/functions-math.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/bit-functions.html",
                        "https://mariadb.com/docs/server/reference/sql-functions/secondary-functions/bit-functions-and-operators/bitwise_and",
                        "https://mariadb.com/docs/server/reference/sql-functions/secondary-functions/bit-functions-and-operators/bitwise-xor",
                        "https://learn.microsoft.com/en-us/sql/t-sql/language-elements/bitwise-exclusive-or-transact-sql?view=sql-server-ver16",
                        "https://learn.microsoft.com/en-us/sql/t-sql/language-elements/bitwise-operators-transact-sql");
            case PROCEDURE_CALL:
                return Arrays.asList("https://docs.oracle.com/javase/8/docs/api/java/sql/CallableStatement.html",
                        "https://www.postgresql.org/docs/16/sql-call.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/call.html",
                        "https://mariadb.com/docs/server/reference/sql-statements/stored-routine-statements/call",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/CALL.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/language-elements/execute-transact-sql",
                        "https://docs.oracle.com/javase/8/docs/api/java/sql/DatabaseMetaData.html");
            case TRANSACTION_CONTROL:
                return Arrays.asList("https://dev.mysql.com/doc/refman/8.0/en/implicit-commit.html",
                        "https://mariadb.com/docs/server/reference/sql-statements/transactions/sql-statements-that-cause-an-implicit-commit",
                        "https://www.postgresql.org/docs/16/sql-release-savepoint.html",
                        "https://www.postgresql.org/docs/16/sql-savepoint.html",
                        "https://github.com/MariaDB/server/blob/10.11/sql/transaction.cc",
                        "https://dev.mysql.com/doc/refman/8.0/en/savepoint.html",
                        "https://mariadb.com/docs/server/reference/sql-statements/transactions/savepoint",
                        "https://learn.microsoft.com/en-us/sql/t-sql/language-elements/save-transaction-transact-sql");
            case JOIN_USING: case JOIN_KEY_QUALIFIER: case JOIN_MERGED_KEY: case JOIN_EXPANDED_WILDCARD:
                return Arrays.asList("https://www.postgresql.org/docs/16/queries-table-expressions.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/join.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/queries/from-transact-sql?view=sql-server-ver16");
            case NULL_COMPARISON:
                return Arrays.asList("https://learn.microsoft.com/en-us/sql/t-sql/statements/set-ansi-nulls-transact-sql?view=sql-server-ver17",
                        "https://learn.microsoft.com/en-us/sql/t-sql/queries/is-distinct-from-transact-sql?view=sql-server-ver16",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/DECODE.html");
            case FIRST_NON_NULL:
                return Arrays.asList("https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/NVL.html",
                        "https://www.postgresql.org/docs/16/functions-conditional.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/flow-control-functions.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/language-elements/coalesce-transact-sql?view=sql-server-ver16");
            case CHARACTER_CAST: case FIXED_CHARACTER_CAST:
                return Arrays.asList("https://www.postgresql.org/docs/16/datatype-character.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/cast-functions.html",
                        "https://learn.microsoft.com/en-gb/sql/t-sql/data-types/char-and-varchar-transact-sql");
            case DDL_INDEX:
                return Arrays.asList("https://www.postgresql.org/docs/16/sql-createindex.html",
                        "https://www.postgresql.org/docs/16/ddl-constraints.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/create-index.html",
                        "https://mariadb.com/docs/server/reference/data-types/null-values",
                        "https://learn.microsoft.com/en-us/sql/relational-databases/indexes/create-unique-indexes?view=sql-server-ver16",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/constraint.html",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/CREATE-INDEX.html",
                        "https://mariadb.com/docs/release-notes/community-server/10.11/what-is-mariadb-1011");
            case WINDOW_AGGREGATE:
            case WINDOW_VALUE:
                return Arrays.asList("https://www.postgresql.org/docs/16/functions-window.html",
                        "https://www.postgresql.org/docs/14/sql-expressions.html#SYNTAX-WINDOW-FUNCTIONS",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/dwhsg/sql-analysis-reporting-data-warehouses.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/window-functions-frames.html",
                        "https://mariadb.com/docs/server/reference/sql-functions/special-functions/window-functions/window-functions-overview",
                        "https://learn.microsoft.com/en-us/sql/t-sql/queries/select-over-clause-transact-sql?view=sql-server-ver16",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Analytic-Functions.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/window-function-descriptions.html",
                        "https://mariadb.com/docs/server/reference/sql-functions/special-functions/window-functions/lag",
                        "https://mariadb.com/docs/server/reference/sql-functions/special-functions/window-functions/lead",
                        "https://learn.microsoft.com/en-us/sql/t-sql/functions/lag-transact-sql?view=sql-server-ver16",
                        "https://support.tibero.com/hc/ko/articles/13732537991183");
            case LEGACY_OUTER_JOIN:
                return Collections.singletonList("https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Joins.html");
            case LATERAL_JOIN:
                return Arrays.asList("https://www.postgresql.org/docs/16/queries-table-expressions.html#QUERIES-LATERAL",
                        "https://learn.microsoft.com/en-us/sql/t-sql/queries/from-transact-sql?view=sql-server-ver16",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/SELECT.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/lateral-derived-tables.html");
            case ROW_LIMIT:
                return Arrays.asList("https://www.postgresql.org/docs/8.4/sql-select.html",
                        "https://learn.microsoft.com/en-us/sql/t-sql/queries/top-transact-sql?view=sql-server-ver16",
                        "https://www.postgresql.org/docs/16/sql-select.html",
                        "https://mariadb.com/docs/server/reference/sql-statements/data-manipulation/selecting-data/select-offset-fetch",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/SELECT.html");
            case TIMESTAMP_FORMAT:
                return Arrays.asList("https://www.postgresql.org/docs/16/functions-formatting.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/date-and-time-functions.html#function_date-format",
                        "https://mariadb.com/docs/server/reference/sql-functions/date-time-functions/date_format",
                        "https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Format-Models.html");
            case CLOCK_UTC:
                return Arrays.asList("https://www.postgresql.org/docs/16/functions-datetime.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/time-zone-support.html",
                        "https://mariadb.com/docs/server/reference/data-types/string-data-types/character-sets/internationalization-and-localization/time-zones",
                        "https://dev.mysql.com/doc/refman/8.0/en/date-and-time-functions.html",
                        "https://mariadb.com/docs/server/reference/sql-functions/date-time-functions/now",
                        "https://mariadb.com/docs/server/reference/sql-functions/date-time-functions/utc_timestamp");
            case STRING_REPLACE:
                return Arrays.asList("https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/REPLACE.html",
                        "https://www.postgresql.org/docs/16/functions-string.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/string-functions.html",
                        "https://mariadb.com/docs/server/reference/sql-functions/string-functions/replace-function",
                        "https://learn.microsoft.com/en-us/sql/t-sql/functions/replace-transact-sql?view=sql-server-ver16",
                        "https://tmaxtibero.blog/wp-content/uploads/2025/01/Tibero_7_SQL-%EC%B0%B8%EC%A1%B0-%EC%95%88%EB%82%B4%EC%84%9C-SQL-Reference-Guide_v7.2.2.pdf#page=291");
            case TEXT_SEARCH:
                return Arrays.asList("https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/INSTR.html",
                        "https://www.postgresql.org/docs/16/functions-string.html",
                        "https://dev.mysql.com/doc/refman/8.0/en/string-functions.html",
                        "https://mariadb.com/docs/server/reference/sql-functions/string-functions/instr",
                        "https://mariadb.com/docs/server/reference/sql-functions/string-functions/locate",
                        "https://learn.microsoft.com/en-us/sql/t-sql/functions/charindex-transact-sql?view=sql-server-ver16",
                        "https://tmaxtibero.blog/wp-content/uploads/2025/01/Tibero_7_SQL-%EC%B0%B8%EC%A1%B0-%EC%95%88%EB%82%B4%EC%84%9C-SQL-Reference-Guide_v7.2.2.pdf#page=207");
            case MAPPER_DTD: return Collections.singletonList("https://mybatis.org/mybatis-3/xref/org/apache/ibatis/builder/xml/XMLMapperEntityResolver.html");
            case MAPPER_PROVIDER: return Collections.singletonList("https://mybatis.org/mybatis-3/configuration.html#databaseIdProvider");
            default: return Collections.emptyList();
        }
    }

    static boolean currentSequence(Dialect db) {
        return db==Dialect.ORACLE || db==Dialect.POSTGRESQL || db==Dialect.MARIADB;
    }

    static boolean bitDialect(Dialect db) {
        return db==Dialect.ORACLE || db==Dialect.POSTGRESQL || db==Dialect.SQLSERVER ||
                db==Dialect.MYSQL || db==Dialect.MARIADB;
    }

    public boolean applicable(Dialect from,Dialect to) {
        if (from==null || to==null || from==to) return false;
        switch (this) {
            case HIERARCHY_ROOT: return from==Dialect.ORACLE;
            case BITWISE: return bitDialect(from) && bitDialect(to);
            case TRANSACTION_CONTROL: return !from.has(Dialect.Feature.IMPLICIT_TRANSACTION) && !to.has(Dialect.Feature.IMPLICIT_TRANSACTION);
            case JOIN_USING: case JOIN_KEY_QUALIFIER: case JOIN_MERGED_KEY: return from!=Dialect.SQLSERVER && to==Dialect.SQLSERVER;
            case JOIN_EXPANDED_WILDCARD: return (from==Dialect.POSTGRESQL || from==Dialect.MYSQL) && to==Dialect.SQLSERVER;
            case DDL_FINITE: return (from==Dialect.POSTGRESQL)!=(to==Dialect.POSTGRESQL);
            case DDL_NULLABILITY: return from!=Dialect.SQLSERVER && to==Dialect.SQLSERVER;
            case DDL_ADD_COLUMN: return true;
            case DDL_COMMENT: return from!=Dialect.SQLSERVER && to!=Dialect.SQLSERVER && from.has(Dialect.Feature.ALTER_TABLE_COMMENT)!=to.has(Dialect.Feature.ALTER_TABLE_COMMENT);
            case SEQUENCE_CURRENT: return currentSequence(from) && currentSequence(to);
            case DDL_SEQUENCE: case SEQUENCE_NEXT: return from!=Dialect.MYSQL && to!=Dialect.MYSQL;
            case DDL_INDEX: return from.has(Dialect.Feature.OWNER_QUALIFIED_INDEX)!=to.has(Dialect.Feature.OWNER_QUALIFIED_INDEX) || from==Dialect.SQLSERVER;
            case TIMESTAMP_CAST: return from!=to && (!from.civilTimestampCast().equals(to.civilTimestampCast()) ||
                    !Objects.equals(from.implicitFraction(from.civilTimestampCast()),to.implicitFraction(to.civilTimestampCast())));
            case TEMPORAL_INPUT: return !from.civilTimestampCast().equals(to.civilTimestampCast());
            case STRING_AGGREGATE: return StringAggregate.name(from)!=null && StringAggregate.name(to)!=null;
            case TEMPORAL_DIFFERENCE: return TemporalDifference.name(from)!=null && TemporalDifference.name(to)!=null;
            case TEMPORAL_TRUNCATION: return TemporalTruncation.name(from)!=null && TemporalTruncation.name(to)!=null;
            case TEMPORAL_FIELD: return from==Dialect.SQLSERVER || to==Dialect.SQLSERVER;
            case DATE_INPUT: return !from.has(Dialect.Feature.DATE_WITH_TIME) && !to.has(Dialect.Feature.DATE_WITH_TIME);
            case JSON_PRESENCE: return JsonPresence.supported(from) && JsonPresence.supported(to) &&
                    !JsonPresence.function(from).equals(JsonPresence.function(to));
            case JSON_SCALAR: return (from==Dialect.POSTGRESQL)!=(to==Dialect.POSTGRESQL);
            case CLOCK_UTC: return from==Dialect.POSTGRESQL && to.has(Dialect.Feature.UTC_TIMESTAMP) ||
                    from.has(Dialect.Feature.UTC_TIMESTAMP) && (to==Dialect.POSTGRESQL || to.has(Dialect.Feature.UTC_TIMESTAMP));
            case GROUPING_ORDER: return from==Dialect.MARIADB && to!=from;
            case GROUPING_UNORDERED: return from==Dialect.MARIADB || to==Dialect.MARIADB ||
                    from==Dialect.MYSQL || to==Dialect.MYSQL;
            case GROUPING_FLATTEN: return from==Dialect.POSTGRESQL && to!=from && !to.has(Dialect.Feature.ROLLUP_SUFFIX);
            case GROUPING_ROLLUP: return from.has(Dialect.Feature.ROLLUP_SUFFIX)!=to.has(Dialect.Feature.ROLLUP_SUFFIX);
            case RECURSIVE_KEYWORD: return RecursiveWalk.explicit(from)!=RecursiveWalk.explicit(to);
            case INSERT_ROWS: return DialectGrammar.insertRowsCandidate(from,to);
            case INSERT_DEFAULTS: return (InsertRows.standardDefaults(from) && !InsertRows.standardDefaults(to)) ||
                    (from.has(Dialect.Feature.EMPTY_VALUES) && !to.has(Dialect.Feature.EMPTY_VALUES));
            case DML_MATCHING_ROWS: return from==Dialect.POSTGRESQL;
            case DML_RETURN_ROWS:
                return changedRowDialect(from) && changedRowDialect(to) && (from==Dialect.SQLSERVER || to==Dialect.SQLSERVER);
            case DML_UPSERT: return (from==Dialect.POSTGRESQL && to.has(Dialect.Feature.DUPLICATE_KEY_UPDATE)) || (to==Dialect.POSTGRESQL && from.has(Dialect.Feature.DUPLICATE_KEY_UPDATE));
            case NUMERIC_LOCALE: return from==Dialect.ORACLE && to==Dialect.POSTGRESQL;
            case NUMERIC_DECIMAL_WRAPPER: return from==Dialect.POSTGRESQL && to==Dialect.ORACLE;
            case NUMERIC_DISPLAY: return FunctionContracts.characterRewrite(from,to,TextValue.Op.NUMERIC_DISPLAY);
            case STRING_REPLACE: return FunctionContracts.characterRewrite(from,to,TextValue.Op.REPLACE);
            case STRING_SLICE: return FunctionContracts.characterRewrite(from,to,TextValue.Op.SUBSTRING);
            case STRING_PAD: return (from==Dialect.ORACLE || from==Dialect.POSTGRESQL || from==Dialect.MARIADB) &&
                    (to==Dialect.MYSQL || to==Dialect.TIBERO || to==Dialect.MARIADB) ||
                    FunctionContracts.characterRewrite(from,to,TextValue.Op.LPAD) ||
                    FunctionContracts.characterRewrite(from,to,TextValue.Op.RPAD);
            case STRING_CASE: return FunctionContracts.characterRewrite(from,to,TextValue.Op.LOWER) ||
                    FunctionContracts.characterRewrite(from,to,TextValue.Op.UPPER);
            case CHARACTER_CAST: return from==Dialect.TIBERO || !SqlType.variableCharacterCast(to,SqlType.characterCastName(from));
            case FIXED_CHARACTER_CAST: return from==Dialect.POSTGRESQL && !to.has(Dialect.Feature.VARIABLE_CHAR_CAST);
            case SINGLETON_SOURCE: return from.has(Dialect.Feature.DUAL_REQUIRED)!=to.has(Dialect.Feature.DUAL_REQUIRED);
            case SET_DIFFERENCE: return DialectGrammar.usesMinus(from)!=DialectGrammar.usesMinus(to);
            case SET_MULTIPLICITY: return from==Dialect.ORACLE || from.has(Dialect.Feature.SET_ALL_PROFILE);
            case AGGREGATE: return (from==Dialect.ORACLE && to==Dialect.MYSQL || to==Dialect.ORACLE && from==Dialect.MYSQL ||
                    from==Dialect.POSTGRESQL || to==Dialect.POSTGRESQL ||
                    from==Dialect.SQLSERVER || to==Dialect.SQLSERVER);
            case WINDOW_RANK: return WindowValue.signedBigint(from) && WindowValue.signedBigint(to);
            case LEGACY_OUTER_JOIN: return from==Dialect.ORACLE && to!=Dialect.ORACLE;
            case LATERAL_JOIN: return from!=Dialect.MARIADB && from!=Dialect.TIBERO;
            case WINDOW_AGGREGATE:
            case WINDOW_CAST_RANK:
            case WINDOW_VALUE: return WindowValue.supportsValue(new DialectProfile(from,from.baseline)) &&
                    WindowValue.supportsValue(new DialectProfile(to,to.baseline));
            case NULL_ORDER: return OrderKey.explicitNulls(from)!=OrderKey.explicitNulls(to) ||
                    from==Dialect.TIBERO || to==Dialect.TIBERO;
            case TIMESTAMP_FORMAT: return FormattedTimestamp.functionName(from)!=null && FormattedTimestamp.functionName(to)!=null;
            case DERIVED_COLUMNS: return from==Dialect.POSTGRESQL &&
                    (to==Dialect.SQLSERVER || to==Dialect.MYSQL || to==Dialect.MARIADB);
            case TABLE_ALIAS: return DialectGrammar.tableAliasAs(new DialectProfile(from,from.baseline))==DialectGrammar.Support.ALLOWED &&
                    DialectGrammar.tableAliasAs(new DialectProfile(to,to.baseline))==DialectGrammar.Support.FORBIDDEN;
            case ABSOLUTE: return from==Dialect.POSTGRESQL && to==Dialect.SQLSERVER || from==Dialect.SQLSERVER && to==Dialect.POSTGRESQL;
            case NUMERIC_POWER: return (from==Dialect.POSTGRESQL)!=(to==Dialect.POSTGRESQL);
            case INTEGER_QUOTIENT: return from.has(Dialect.Feature.INTEGER_QUOTIENT) && to.has(Dialect.Feature.DIV_OPERATOR) ||
                    from.has(Dialect.Feature.DIV_OPERATOR) && to.has(Dialect.Feature.INTEGER_QUOTIENT);
            case LOGICAL_CAST: return from!=to && SqlType.logicalResult(from)!=null && SqlType.logicalResult(to)!=null;
            case BOUNDED_NUMBER_CAST: return from==Dialect.SQLSERVER && to!=from;
            case BINARY_FLOAT_CAST: return from==Dialect.POSTGRESQL && to==Dialect.SQLSERVER;
            case SIGNED_CAST: return !from.has(Dialect.Feature.NUMBER_INTEGER) && !to.has(Dialect.Feature.NUMBER_INTEGER);
            case CLIENT_SUBMISSION: return from!=to && (from==Dialect.SQLSERVER || from==Dialect.POSTGRESQL ||
                    from.has(Dialect.Feature.SLASH_COMMAND) || from==Dialect.MYSQL || from==Dialect.MARIADB);
            case STATEMENT_TERMINATOR: return from==Dialect.SQLSERVER && to!=Dialect.SQLSERVER ||
                    DialectGrammar.requiresMergeTerminator(from,to);
            case COMMENT_DELIMITER: return from.has(Dialect.Feature.LINE_HINT)!=to.has(Dialect.Feature.LINE_HINT) ||
                    from.nestedComments()!=to.nestedComments() || from.hashComments()!=to.hashComments() ||
                    from.has(Dialect.Feature.VERSION_COMMENT)!=to.has(Dialect.Feature.VERSION_COMMENT) ||
                    from.has(Dialect.Feature.MARIA_COMMENT)!=to.has(Dialect.Feature.MARIA_COMMENT) ||
                    from.has(Dialect.Feature.LF_LINE_COMMENT)!=to.has(Dialect.Feature.LF_LINE_COMMENT) ||
                    from.has(Dialect.Feature.BLOCK_HINT)!=to.has(Dialect.Feature.BLOCK_HINT) ||
                    from.has(Dialect.Feature.DASH_REQUIRES_SPACE)!=to.has(Dialect.Feature.DASH_REQUIRES_SPACE);
            case BINARY_COLLATION: return (FunctionContracts.binaryCollation(from)!=null || FunctionContracts.utf8PatternDialect(from)) &&
                    (FunctionContracts.binaryCollation(to)!=null || FunctionContracts.utf8PatternDialect(to));
            case STRING_TRIM: return from==Dialect.POSTGRESQL || to==Dialect.POSTGRESQL || to==Dialect.SQLSERVER;
            case FIRST_NON_NULL: case MAPPED_OBJECT: case PROJECTION_LABEL: case MAPPED_WILDCARD: case DDL_TYPE: case TEMPORAL_SHIFT:
            case BINARY_HEX: case NUMERIC_ROUNDING: case NUMERIC_REMAINDER: case MAPPER_DATABASE_ID: case MAPPER_DTD: case TEXT_CONCAT:
            case MAPPER_PROVIDER:
            case TEXT_SEARCH: case TEXT_LENGTH: case NULL_COMPARISON: case PROCEDURE_CALL: case MAPPED_FUNCTION: case ROW_LIMIT:
                return true;
            case DIGIT_PATTERN: return (from==Dialect.MYSQL || from==Dialect.MARIADB) &&
                    to!=Dialect.MYSQL && to!=Dialect.MARIADB;
            case POSTFIX_CAST: return from==Dialect.POSTGRESQL && to!=from;
            case EXACT_DECIMAL: case DROP_IDENTITY_CAST: case IDENTIFIER: return true;
            case STRING_QUOTE: return from==Dialect.SQLSERVER || from==Dialect.ORACLE || from==Dialect.POSTGRESQL ||
                    from==Dialect.MYSQL || from==Dialect.MARIADB;
            case BOOLEAN_TEST: return DialectGrammar.nativeTruthTest(from) && !DialectGrammar.nativeTruthTest(to);
            default: return false;
        }
    }

    private static boolean changedRowDialect(Dialect dialect) {
        return dialect==Dialect.POSTGRESQL || dialect==Dialect.MARIADB || dialect==Dialect.SQLSERVER;
    }
}
