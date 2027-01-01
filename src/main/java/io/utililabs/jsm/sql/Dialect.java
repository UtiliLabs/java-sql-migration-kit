package io.utililabs.jsm.sql;

import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;

import java.util.Locale;

public enum Dialect {
    ORACLE("19c","NUMBER",38,38,'"',Fold.UPPER,"TIMESTAMP",9,
            java.util.EnumSet.of(Feature.ZERO_SLICE_FIRST,Feature.END_RELATIVE_SLICE,Feature.Q_LITERAL,Feature.LINE_HINT,Feature.BLOCK_HINT,Feature.HASH_IN_NAME,
                    Feature.PACKAGES,Feature.DATE_WITH_TIME,Feature.EMPTY_IS_NULL,Feature.CHECK_INTERVAL_END,
                    Feature.RECURSIVE_WHERE_CYCLE, Feature.SYSTEM_CLOCK_COLUMN, Feature.NUMBER_INTEGER, Feature.OWNER_QUALIFIED_INDEX,
                    Feature.SINGLE_VALUES_ROW, Feature.BYTE_CHARACTER_WIDTH, Feature.TERRITORY_WEEKDAY,
                    Feature.MOD_FUNCTION_ONLY, Feature.DECODE, Feature.NVL,
                    Feature.VARCHAR2_TYPE, Feature.MERGE_ON_PARENTHESES, Feature.USING_KEY_UNQUALIFIED,
                    Feature.IMPLICIT_TRANSACTION, Feature.DUAL_REQUIRED, Feature.DATABASE_LINK,
                    Feature.SQLPLUS_COMMANDS, Feature.PL_BLOCK, Feature.SLASH_COMMAND, Feature.SEQUENCE_PSEUDOCOLUMN,
                    Feature.FF_FRACTION, Feature.BINARY_CONCAT),"DECIMAL","NUMERIC"),
    POSTGRESQL("16","NUMERIC",1000,1000,'"',Fold.LOWER,"TIMESTAMP",6,
            java.util.EnumSet.of(Feature.PSQL_COMMANDS,Feature.PG_ROUTINE_BODY,Feature.SET_CONFIG_CALL,Feature.UNICODE_QUOTE,
                    Feature.CATALOG_ROUNDING,Feature.NESTED_WITH,Feature.NESTED_COMMENT,Feature.NON_ASCII_IDENTIFIERS,Feature.DOLLAR_STRING,Feature.ESCAPE_STRING,Feature.INTEGER_QUOTIENT,
                    Feature.JSON_QUESTION_OPERATOR, Feature.MIXED_WILDCARD, Feature.RECURSIVE_KEYWORD, Feature.LIMIT_OFFSET,
                    Feature.SQL_LENGTH_NAMES, Feature.MULTIPLE_ADD, Feature.SET_ALL_PROFILE),"DECIMAL"),
    MYSQL("8.0","DECIMAL",65,30,(char)96,Fold.PRESERVE,"DATETIME",6,
            java.util.EnumSet.of(Feature.NESTED_WITH,Feature.HASH_COMMENT,Feature.LF_LINE_COMMENT,Feature.DASH_REQUIRES_SPACE,Feature.BLOCK_HINT,
                    Feature.VERSION_COMMENT,Feature.DATABASE_CONTEXT,Feature.AT_VARIABLE,Feature.QUOTED_USER_VARIABLE,Feature.BACKSLASH_MODE,Feature.FUNCTION_SPACING,
                    Feature.NULL_SAFE_EQUAL,Feature.LOCAL_TIMESTAMP,
                    Feature.UTC_TIMESTAMP, Feature.ALTER_TABLE_COMMENT, Feature.SESSION_RECURSION_LIMIT,
                    Feature.TRUNCATE_SCALE, Feature.VARIABLE_CHAR_CAST, Feature.EMPTY_CAST_REVIEW,
                    Feature.TRIM_DIRECTION, Feature.PERCENT_DATE_FORMAT, Feature.IFNULL,
                    Feature.END_RELATIVE_SLICE, Feature.SUBSTRING_ALIAS, Feature.CEILING_ALIAS, Feature.ROLLUP_SUFFIX,
                    Feature.EMPTY_VALUES, Feature.DIV_OPERATOR, Feature.SIGNED_CAST, Feature.CATALOG_AS_SCHEMA,
                    Feature.COLUMN_CASE_REVIEW, Feature.SESSION_DIVISION_SCALE, Feature.ROUNDING_INTEGER_LIMIT,
                    Feature.RECURSIVE_KEYWORD, Feature.LIMIT_OFFSET, Feature.DUPLICATE_KEY_UPDATE,
                    Feature.SHORT_DELIMITER, Feature.QUOTED_DELIMITER, Feature.CLIENT_BACKSLASH_SEND,
                    Feature.SET_ALL_PROFILE, Feature.DELIMITER_COMMAND, Feature.NUMERIC_ALIAS,
                    Feature.SQL_MODE, Feature.BIGINT_ARITHMETIC, Feature.PIPES_MODE, Feature.STRICT_CONCAT, Feature.SQL_LENGTH_NAMES, Feature.MULTIPLE_ADD,
                    Feature.RELEASE_NAMED_ONLY, Feature.START_TRANSACTION, Feature.DDL_COMMIT)),
    MARIADB("10.11","DECIMAL",65,38,(char)96,Fold.PRESERVE,"DATETIME",6,
            java.util.EnumSet.of(Feature.HASH_COMMENT,Feature.LF_LINE_COMMENT,Feature.DASH_REQUIRES_SPACE,Feature.BLOCK_HINT,
                    Feature.CLIENT_BACKSLASH_SEND,Feature.VERSION_COMMENT,Feature.MARIA_COMMENT,Feature.DATABASE_CONTEXT,Feature.AT_VARIABLE,Feature.QUOTED_USER_VARIABLE,Feature.BACKSLASH_MODE,
                    Feature.FUNCTION_SPACING,Feature.NULL_SAFE_EQUAL,Feature.LOCAL_TIMESTAMP,
                    Feature.UTC_TIMESTAMP, Feature.ALTER_TABLE_COMMENT, Feature.SESSION_RECURSION_LIMIT,
                    Feature.TRUNCATE_SCALE, Feature.VARIABLE_CHAR_CAST, Feature.EMPTY_CAST_REVIEW,
                    Feature.TRIM_DIRECTION, Feature.PERCENT_DATE_FORMAT, Feature.IFNULL,
                    Feature.END_RELATIVE_SLICE, Feature.SUBSTRING_ALIAS, Feature.CEILING_ALIAS, Feature.ROLLUP_SUFFIX,
                    Feature.EMPTY_VALUES, Feature.DIV_OPERATOR, Feature.SIGNED_CAST, Feature.CATALOG_AS_SCHEMA,
                    Feature.COLUMN_CASE_REVIEW, Feature.SESSION_DIVISION_SCALE, Feature.ROUNDING_INTEGER_LIMIT,
                    Feature.RECURSIVE_KEYWORD, Feature.LIMIT_OFFSET, Feature.DUPLICATE_KEY_UPDATE,
                    Feature.SET_ALL_PROFILE, Feature.DELIMITER_COMMAND, Feature.NUMERIC_ALIAS,
                    Feature.SQL_MODE, Feature.BIGINT_ARITHMETIC, Feature.PIPES_MODE, Feature.STRICT_CONCAT, Feature.SQL_LENGTH_NAMES, Feature.MULTIPLE_ADD,
                    Feature.RELEASE_NAMED_ONLY, Feature.START_TRANSACTION, Feature.DDL_COMMIT)),
    SQLSERVER("2022","DECIMAL",38,38,'[',Fold.PRESERVE,"DATETIME2",7,
            java.util.EnumSet.of(Feature.SQLCMD_BATCH,Feature.TSQL_BATCH_BODY,
                    Feature.ROUND_MODE_ARGUMENT,Feature.NESTED_COMMENT,Feature.MIXED_WILDCARD,Feature.DATABASE_CONTEXT,Feature.AT_VARIABLE,Feature.BYTE_CHARACTER_WIDTH,Feature.INTEGER_QUOTIENT),"NUMERIC"),
    TIBERO("7","NUMBER",38,38,'"',Fold.UPPER,"TIMESTAMP",9,
            java.util.EnumSet.of(Feature.NEGATIVE_TIE_REVIEW,Feature.ZERO_SLICE_FIRST,Feature.END_RELATIVE_SLICE,Feature.Q_LITERAL_REVIEW,Feature.LINE_HINT,Feature.BLOCK_HINT,Feature.HASH_IN_NAME,
                    Feature.PACKAGES,Feature.DATE_WITH_TIME,Feature.EMPTY_IS_NULL,Feature.CHECK_INTERVAL_END,
                    Feature.SYSTEM_CLOCK_COLUMN, Feature.NUMBER_INTEGER, Feature.OWNER_QUALIFIED_INDEX,
                    Feature.SINGLE_VALUES_ROW, Feature.BYTE_CHARACTER_WIDTH, Feature.TERRITORY_WEEKDAY,
                    Feature.MOD_FUNCTION_ONLY, Feature.DECODE, Feature.NVL,
                    Feature.VARCHAR2_TYPE, Feature.MERGE_ON_PARENTHESES, Feature.USING_KEY_UNQUALIFIED,
                    Feature.IMPLICIT_TRANSACTION, Feature.DUAL_REQUIRED, Feature.DATABASE_LINK,
                    Feature.PL_BLOCK, Feature.SLASH_COMMAND, Feature.SEQUENCE_PSEUDOCOLUMN,
                    Feature.FF_FRACTION, Feature.BINARY_CONCAT));

    enum UniqueNulls { REQUIRED, DISTINCT, NOT_DISTINCT, ALL_NULL_EXEMPT, UNKNOWN }

    UniqueNulls uniqueNulls(int columns,boolean nullable) {
        if (!nullable) return UniqueNulls.REQUIRED;
        switch (this) {
            case POSTGRESQL: case MYSQL: case MARIADB: return UniqueNulls.DISTINCT;
            case SQLSERVER: return UniqueNulls.NOT_DISTINCT;
            case ORACLE: return columns==1?UniqueNulls.DISTINCT:UniqueNulls.ALL_NULL_EXEMPT;
            default: return UniqueNulls.UNKNOWN;
        }
    }

    enum Feature {
        NESTED_WITH, NON_ASCII_IDENTIFIERS,
        INTEGER_QUOTIENT, DIV_OPERATOR,
        HASH_COMMENT, LF_LINE_COMMENT, DASH_REQUIRES_SPACE, NESTED_COMMENT, LINE_HINT, BLOCK_HINT, VERSION_COMMENT,
        MARIA_COMMENT, Q_LITERAL, Q_LITERAL_REVIEW, DOLLAR_STRING, ESCAPE_STRING, HASH_IN_NAME,
        DATABASE_CONTEXT, MIXED_WILDCARD, JSON_QUESTION_OPERATOR, AT_VARIABLE, QUOTED_USER_VARIABLE, BACKSLASH_MODE, FUNCTION_SPACING, NULL_SAFE_EQUAL,
        PACKAGES, DATE_WITH_TIME, LOCAL_TIMESTAMP, EMPTY_IS_NULL, CHECK_INTERVAL_END,
        RECURSIVE_WHERE_CYCLE, SYSTEM_CLOCK_COLUMN, NUMBER_INTEGER, OWNER_QUALIFIED_INDEX,
        SINGLE_VALUES_ROW, BYTE_CHARACTER_WIDTH, TERRITORY_WEEKDAY,
        MOD_FUNCTION_ONLY, DECODE, NVL,
        VARCHAR2_TYPE, MERGE_ON_PARENTHESES, USING_KEY_UNQUALIFIED,
        IMPLICIT_TRANSACTION, DUAL_REQUIRED, DATABASE_LINK,
        PL_BLOCK, SLASH_COMMAND, SEQUENCE_PSEUDOCOLUMN,
        FF_FRACTION, BINARY_CONCAT, UTC_TIMESTAMP,
        ALTER_TABLE_COMMENT, SESSION_RECURSION_LIMIT, TRUNCATE_SCALE,
        ROUND_MODE_ARGUMENT, CATALOG_ROUNDING, NEGATIVE_TIE_REVIEW,
        VARIABLE_CHAR_CAST, EMPTY_CAST_REVIEW, TRIM_DIRECTION,
        PERCENT_DATE_FORMAT, IFNULL, SUBSTRING_ALIAS, ZERO_SLICE_FIRST, END_RELATIVE_SLICE,
        CEILING_ALIAS, ROLLUP_SUFFIX, EMPTY_VALUES,
        SIGNED_CAST, CATALOG_AS_SCHEMA, COLUMN_CASE_REVIEW,
        SESSION_DIVISION_SCALE, ROUNDING_INTEGER_LIMIT, RECURSIVE_KEYWORD,
        LIMIT_OFFSET, DUPLICATE_KEY_UPDATE, SET_ALL_PROFILE,
        SQLPLUS_COMMANDS, SQLCMD_BATCH, PSQL_COMMANDS, CLIENT_BACKSLASH_SEND,
        SHORT_DELIMITER, QUOTED_DELIMITER, TSQL_BATCH_BODY, PG_ROUTINE_BODY, SET_CONFIG_CALL,
        DELIMITER_COMMAND, NUMERIC_ALIAS, SQL_MODE, BIGINT_ARITHMETIC, PIPES_MODE,
        STRICT_CONCAT, SQL_LENGTH_NAMES, MULTIPLE_ADD, RELEASE_NAMED_ONLY,
        START_TRANSACTION, DDL_COMMIT, UNICODE_QUOTE
    }
    private enum Fold { UPPER, LOWER, PRESERVE }
    private final Fold fold;
    final char identifierOpen,identifierClose;
    private final String timestampCast;
    private final int timestampPrecision;
    private final java.util.EnumSet<Feature> features;

    public final String baseline;

    final String decimalCast;
    private final int maxPrecision, maxFraction;
    // Resource ceiling for exact calculations, not a per-dialect type approval.
    static final int MAX_EXACT_PRECISION=java.util.Arrays.stream(values())
            .mapToInt(d->d.maxPrecision).max().getAsInt();
    private final java.util.Set<String> decimalCastNames;

    Dialect(String baseline,String decimalCast,int maxPrecision,int maxFraction,char open,Fold fold,
            String timestampCast,int timestampPrecision,java.util.EnumSet<Feature> features,String... aliases) {
        this.identifierOpen=open;
        this.identifierClose=open=='['?']':open;
        this.fold=fold;
        this.features=features;
        this.timestampCast=timestampCast;
        this.timestampPrecision=timestampPrecision;
        this.baseline=baseline;
        this.decimalCast=decimalCast;
        this.maxPrecision=maxPrecision;
        this.maxFraction=maxFraction;
        decimalCastNames=new java.util.HashSet<>(java.util.Arrays.asList(aliases));
        decimalCastNames.add(decimalCast);
    }

    boolean decimalCast(String name) { return name!=null && decimalCastNames.contains(Token.keyword(name)); }

    boolean exactDecimal(int precision,int scale) {
        return precision>0 && precision<=maxPrecision && scale>=0 && scale<=precision && scale<=maxFraction;
    }

    /** Observed spelling and native syntax only. Candidates never select the planner dialect. */
    public static java.util.List<String> candidates(java.util.Set<SqlPlan.Feature> observed) {
        java.util.EnumSet<Dialect> possible=java.util.EnumSet.allOf(Dialect.class);
        for (SqlPlan.Feature feature:SqlPlan.Feature.snapshot(observed)) {
            switch (feature) {
                case BACKTICK_IDENTIFIER: possible.removeIf(db->db.identifierOpen!=96); break;
                case BRACKET_IDENTIFIER: possible.removeIf(db->db.identifierOpen!='['); break;
                case HASH_COMMENT: possible.removeIf(db->!db.has(Feature.HASH_COMMENT)); break;
                case VERSION_COMMENT: possible.removeIf(db->!db.has(Feature.VERSION_COMMENT)); break;
                case MARIA_COMMENT: possible.removeIf(db->!db.has(Feature.MARIA_COMMENT)); break;
                case DOLLAR_STRING: possible.removeIf(db->!db.has(Feature.DOLLAR_STRING)); break;
                case JDBC_OPERATOR: possible.removeIf(db->!db.has(Feature.JSON_QUESTION_OPERATOR)); break;
                // Only actual source productions distinguish dialects. A
                // semantic rewrite or a required result type cannot do so.
                case JSON_PATH_QUESTION: case APPLY: case LATERAL:
                case ON_CONFLICT: case DUPLICATE_UPDATE: case OUTPUT:
                case MINUS_KEYWORD: case EXCEPT_KEYWORD:
                case EXPLICIT_UNION_DISTINCT: case EXPLICIT_SET_DISTINCT:
                case AGGREGATE_FILTER:
                    possible.removeIf(db->!feature.production.versions.containsKey(db.id()));
                    break;
                case Q_STRING: possible.removeIf(db->!db.has(Feature.Q_LITERAL) && !db.has(Feature.Q_LITERAL_REVIEW)); break;
                default: break;
            }
        }
        if (possible.size()==values().length) return java.util.Collections.emptyList();
        java.util.List<String> ids=new java.util.ArrayList<>();
        for (Dialect candidate:possible) ids.add(candidate.id());
        return java.util.Collections.unmodifiableList(ids);
    }

    public String id() { return name().toLowerCase(Locale.ROOT); }

    public static Dialect parse(String id) {
        String key=id==null?"":Token.keyword(id);
        for (Dialect dialect : values()) {
            if (dialect.name().equals(key)) return dialect;
        }
        throw new InvalidInput("UNKNOWN_DIALECT · ls에서 원본·대상 DB의 허용값을 확인하세요.");
    }

    boolean has(Feature feature) { return features.contains(feature); }
    // The lexer deliberately keeps comparison punctuation as individual
    // tokens. A configured marker must not consume a suffix of an operator.
    boolean operatorBoundary(char left,char right) {
        if (right=='=' && (left=='<' || left=='>' || left=='!')) return true;
        switch (this) {
            case POSTGRESQL:
                return right=='@' && (left=='<' || left=='@') ||
                        right=='&' && left=='&' || right=='~' && left=='!' ||
                        right=='=' && left==':';
            case MYSQL: case MARIADB:
                return right=='=' && left==':' || right=='&' && left=='&';
            case SQLSERVER:
                return right=='=' && "+-*/%&^|".indexOf(left)>=0;
            case ORACLE: case TIBERO:
                return right=='=' && (left==':' || left=='^');
            default: return false;
        }
    }
    boolean hashComments() { return has(Feature.HASH_COMMENT); }
    boolean qQuotes() { return has(Feature.Q_LITERAL) || has(Feature.Q_LITERAL_REVIEW); }
    boolean nestedComments() { return has(Feature.NESTED_COMMENT); }
    boolean dashComment(String sql,int afterDashes) {
        return !has(Feature.DASH_REQUIRES_SPACE) || afterDashes==sql.length() ||
                sql.charAt(afterDashes)<=' ' || sql.charAt(afterDashes)==127;
    }
    String foldIdentifier(String name) {
        switch (fold) {
            case UPPER: return name.toUpperCase(Locale.ROOT);
            case LOWER: return name.toLowerCase(Locale.ROOT);
            default: return name;
        }
    }
    String civilTimestampCast() { return timestampCast; }
    Integer implicitFraction(String name) {
        switch (this) {
            case SQLSERVER:
                if ("DATETIME2".equals(name) || "TIME".equals(name)) return 7;
                break;
            case MYSQL: case MARIADB:
                if ("DATETIME".equals(name) || "TIME".equals(name)) return 0;
                break;
            case TIBERO:
                if ("TIME".equals(name) || "TIMESTAMP".equals(name)) return 6;
                break;
            case ORACLE:
                if ("TIMESTAMP".equals(name)) return 6;
                break;
            default: break;
        }
        return null;
    }
    int civilTimestampPrecision() { return timestampPrecision; }
}
