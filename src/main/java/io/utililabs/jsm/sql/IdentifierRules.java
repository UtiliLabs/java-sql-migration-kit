package io.utililabs.jsm.sql;

import java.util.*;

/** Identifier contexts in parsed SQL. Keyword status does not apply to quoted names or literals. */
final class IdentifierRules {
    enum Position { NAME, AFTER_DOT, TABLE_ALIAS, LABEL, AS_LABEL }

    private IdentifierRules() {}

    static boolean unicodeNameEquals(String sql,Token token,char escape,String name) throws SqlProblem {
        return LiteralQuotes.decodeUnicode(sql,token.span,escape,name,null,"UNICODE_IDENTIFIER_CONTRACT_REQUIRED");
    }

    // MySQL 8.0 SYM_FN and MariaDB 10.11 sql_functions are distinct lexer lists.
    private static final Set<String> MYSQL_CALL_NAMES=words(
            "ADDDATE BIT_AND BIT_OR BIT_XOR CAST COUNT CURDATE CURTIME DATE_ADD DATE_SUB EXTRACT GROUP_CONCAT "+
            "MAX MID MIN NOW POSITION SESSION_USER STD STDDEV STDDEV_POP STDDEV_SAMP SUBDATE SUBSTR SUBSTRING "+
            "SUM SYSDATE SYSTEM_USER TRIM VARIANCE VAR_POP VAR_SAMP");
    private static final Set<String> MARIA_CALL_NAMES=words(
            "ADDDATE BIT_AND BIT_OR BIT_XOR CAST COUNT CUME_DIST CURDATE CURTIME DATE_ADD DATE_SUB DENSE_RANK "+
            "EXTRACT FIRST_VALUE GROUP_CONCAT JSON_ARRAYAGG JSON_OBJECTAGG LAG LEAD MAX MEDIAN MID MIN NOW "+
            "NTH_VALUE NTILE POSITION PERCENT_RANK PERCENTILE_CONT PERCENTILE_DISC RANK SESSION_USER STD STDDEV "+
            "STDDEV_POP STDDEV_SAMP SUBDATE SUBSTR SUBSTRING SUM SYSTEM_USER TRIM TRIM_ORACLE VARIANCE VAR_POP VAR_SAMP");

    static boolean spacingSensitive(String raw,Dialect db) {
        return (db==Dialect.MYSQL?MYSQL_CALL_NAMES:MARIA_CALL_NAMES).contains(Token.keyword(raw));
    }

    private static Set<String> words(String names) {
        return new HashSet<>(Arrays.asList(names.split(" ")));
    }

    // PostgreSQL 16 Appendix C, MySQL 8.0 Keywords and Reserved Words,
    // MariaDB 10.11 Reserved Words (standard mode), SQL Server 2022 T-SQL (not ODBC), Oracle 19c.
    private static final Set<String> POSTGRESQL=words(
            "ALL ANALYSE ANALYZE AND ANY ARRAY AS ASC ASYMMETRIC AUTHORIZATION BINARY BOTH CASE CAST CHECK "+
            "COLLATE COLLATION COLUMN CONCURRENTLY CONSTRAINT CREATE CROSS CURRENT_CATALOG CURRENT_DATE "+
            "CURRENT_ROLE CURRENT_SCHEMA CURRENT_TIME CURRENT_TIMESTAMP CURRENT_USER DEFAULT DEFERRABLE DESC "+
            "DISTINCT DO ELSE END EXCEPT FALSE FETCH FOR FOREIGN FREEZE FROM FULL GRANT GROUP HAVING ILIKE IN "+
            "INITIALLY INNER INTERSECT INTO IS ISNULL JOIN LATERAL LEADING LEFT LIKE LIMIT LOCALTIME "+
            "LOCALTIMESTAMP NATURAL NOT NOTNULL NULL OFFSET ON ONLY OR ORDER OUTER OVERLAPS PLACING PRIMARY "+
            "REFERENCES RETURNING RIGHT SELECT SESSION_USER SIMILAR SOME SYMMETRIC SYSTEM_USER TABLE "+
            "TABLESAMPLE THEN TO TRAILING TRUE UNION UNIQUE USER USING VARIADIC VERBOSE WHEN WHERE WINDOW WITH");

    private static final Set<String> PG_AS=words(
            "ARRAY AS CHAR CHARACTER CREATE DAY EXCEPT FETCH FILTER FOR FROM GRANT GROUP HAVING HOUR INTERSECT "+
            "INTO ISNULL LIMIT MINUTE MONTH NOTNULL OFFSET ON ORDER OVER OVERLAPS PRECISION RETURNING SECOND TO "+
            "UNION VARYING WHERE WINDOW WITH WITHIN WITHOUT YEAR");

    // MySQL 8.4 Reference Manual §11.3, added and removed reserved words.
    // The union is used only when release evidence is insufficient.
    private static final Set<String> MYSQL=words(
            "ACCESSIBLE ADD ALL ALTER ANALYZE AND AS ASC ASENSITIVE BEFORE BETWEEN BIGINT BINARY BLOB BOTH BY "+
            "CALL CASCADE CASE CHANGE CHAR CHARACTER CHECK COLLATE COLUMN CONDITION CONSTRAINT CONTINUE CONVERT "+
            "CREATE CROSS CUBE CUME_DIST CURRENT_DATE CURRENT_TIME CURRENT_TIMESTAMP CURRENT_USER CURSOR "+
            "DATABASE DATABASES DAY_HOUR DAY_MICROSECOND DAY_MINUTE DAY_SECOND DEC DECIMAL DECLARE DEFAULT "+
            "DELAYED DELETE DENSE_RANK DESC DESCRIBE DETERMINISTIC DISTINCT DISTINCTROW DIV DOUBLE DROP DUAL "+
            "EACH ELSE ELSEIF EMPTY ENCLOSED ESCAPED EXCEPT EXISTS EXIT EXPLAIN FALSE FETCH FIRST_VALUE FLOAT "+
            "FLOAT4 FLOAT8 FOR FORCE FOREIGN FROM FULLTEXT FUNCTION GENERATED GET GRANT GROUP GROUPING GROUPS "+
            "HAVING HIGH_PRIORITY HOUR_MICROSECOND HOUR_MINUTE HOUR_SECOND IF IGNORE IN INDEX INFILE INNER "+
            "INOUT INSENSITIVE INSERT INT INT1 INT2 INT3 INT4 INT8 INTEGER INTERSECT INTERVAL INTO "+
            "IO_AFTER_GTIDS IO_BEFORE_GTIDS IS ITERATE JOIN JSON_TABLE KEY KEYS KILL LAG LAST_VALUE LATERAL "+
            "LEAD LEADING LEAVE LEFT LIKE LIMIT LINEAR LINES LOAD LOCALTIME LOCALTIMESTAMP LOCK LONG LONGBLOB "+
            "LONGTEXT LOOP LOW_PRIORITY MASTER_BIND MASTER_SSL_VERIFY_SERVER_CERT MATCH MAXVALUE MEDIUMBLOB "+
            "MEDIUMINT MEDIUMTEXT MIDDLEINT MINUTE_MICROSECOND MINUTE_SECOND MOD MODIFIES NATURAL NOT "+
            "NO_WRITE_TO_BINLOG NTH_VALUE NTILE NULL NUMERIC OF ON OPTIMIZE OPTIMIZER_COSTS OPTION OPTIONALLY "+
            "OR ORDER OUT OUTER OUTFILE OVER PARTITION PERCENT_RANK PRECISION PRIMARY PROCEDURE PURGE QUALIFY RANGE "+
            "RANK READ READS READ_WRITE REAL RECURSIVE REFERENCES REGEXP RELEASE RENAME REPEAT REPLACE REQUIRE "+
            "RESIGNAL RESTRICT RETURN REVOKE RIGHT RLIKE ROW ROWS ROW_NUMBER SCHEMA SCHEMAS SECOND_MICROSECOND "+
            "SELECT SENSITIVE SEPARATOR SET SHOW SIGNAL SMALLINT SPATIAL SPECIFIC SQL SQLEXCEPTION SQLSTATE "+
            "SQLWARNING SQL_BIG_RESULT SQL_CALC_FOUND_ROWS SQL_SMALL_RESULT SSL STARTING STORED STRAIGHT_JOIN "+
            "SYSTEM TABLE TABLESAMPLE TERMINATED THEN TINYBLOB TINYINT TINYTEXT TO TRAILING TRIGGER TRUE UNDO UNION UNIQUE "+
            "UNLOCK UNSIGNED UPDATE USAGE USE USING UTC_DATE UTC_TIME UTC_TIMESTAMP VALUES VARBINARY VARCHAR "+
            "VARCHARACTER VARYING VIRTUAL WHEN WHERE WHILE WINDOW WITH WRITE XOR YEAR_MONTH ZEROFILL");

    private static final Set<String> MARIADB=words(
            "ACCESSIBLE ADD ALL ALTER ANALYZE AND AS ASC ASENSITIVE BEFORE BETWEEN BIGINT BINARY BLOB BOTH BY "+
            "CALL CASCADE CASE CHANGE CHAR CHARACTER CHECK COLLATE COLUMN CONDITION CONSTRAINT CONTINUE CONVERT "+
            "CREATE CROSS CURRENT_DATE CURRENT_ROLE CURRENT_TIME CURRENT_TIMESTAMP CURRENT_USER CURSOR "+
            "DATABASES DAY_HOUR DAY_MICROSECOND DAY_MINUTE DAY_SECOND DEC DECIMAL DECLARE DEFAULT DELAYED "+
            "DELETE DELETE_DOMAIN_ID DESC DESCRIBE DETERMINISTIC DISTINCT DISTINCTROW DIV DOUBLE DO_DOMAIN_IDS "+
            "DROP DUAL EACH ELSE ELSEIF ENCLOSED ESCAPED EXCEPT EXISTS EXIT EXPLAIN FALSE FETCH FLOAT FLOAT4 "+
            "FLOAT8 FOR FORCE FOREIGN FROM FULLTEXT GRANT GROUP HAVING HIGH_PRIORITY HOUR_MICROSECOND "+
            "HOUR_MINUTE HOUR_SECOND IF IGNORE IGNORE_DOMAIN_IDS IN INDEX INFILE INNER INOUT INSENSITIVE INSERT "+
            "INT INT1 INT2 INT3 INT4 INT8 INTEGER INTERSECT INTERVAL INTO IS ITERATE JOIN KEY KEYS KILL LEADING "+
            "LEAVE LEFT LIKE LIMIT LINEAR LINES LOAD LOCALTIME LOCALTIMESTAMP LOCK LONG LONGBLOB LONGTEXT LOOP "+
            "LOW_PRIORITY MASTER_DEMOTE_TO_REPLICA MASTER_DEMOTE_TO_SLAVE MASTER_SSL_VERIFY_SERVER_CERT MATCH "+
            "MAXVALUE MEDIUMBLOB MEDIUMINT MEDIUMTEXT MIDDLEINT MINUTE_MICROSECOND MINUTE_SECOND MOD MODIFIES "+
            "NATURAL NOT NO_WRITE_TO_BINLOG NULL NUMERIC OFFSET ON OPTIMIZE OPTIONALLY OR ORDER OUT OUTER "+
            "OUTFILE OVER PAGE_CHECKSUM PARSE_VCOL_EXPR PARTITION PORTION PRECISION PRIMARY PROCEDURE PURGE "+
            "RANGE READ READS READ_WRITE REAL RECURSIVE REFERENCES REF_SYSTEM_ID REGEXP RELEASE RENAME REPEAT "+
            "REPLACE REQUIRE RESIGNAL RESTRICT RETURN RETURNING REVOKE RIGHT RLIKE ROWS ROW_NUMBER SCHEMAS "+
            "SECOND_MICROSECOND SELECT SENSITIVE SEPARATOR SET SHOW SIGNAL SMALLINT SPATIAL SPECIFIC SQL "+
            "SQLEXCEPTION SQLSTATE SQLWARNING SQL_BIG_RESULT SQL_CALC_FOUND_ROWS SQL_SMALL_RESULT SSL STARTING "+
            "STATS_AUTO_RECALC STATS_PERSISTENT STATS_SAMPLE_PAGES STRAIGHT_JOIN TABLE TERMINATED THEN TINYBLOB "+
            "TINYINT TINYTEXT TO TRAILING TRIGGER TRUE UNDO UNION UNIQUE UNLOCK UNSIGNED UPDATE USAGE USE USING "+
            "UTC_DATE UTC_TIME UTC_TIMESTAMP VALUES VARBINARY VARCHAR VARCHARACTER VARYING WHEN WHERE WHILE "+
            "WITH WRITE XOR YEAR_MONTH ZEROFILL");

    private static final Set<String> SQLSERVER=words(
            "ADD ALL ALTER AND ANY AS ASC AUTHORIZATION BACKUP BEGIN BETWEEN BREAK BROWSE BULK BY CASCADE CASE "+
            "CHECK CHECKPOINT CLOSE CLUSTERED COALESCE COLLATE COLUMN COMMIT COMPUTE CONSTRAINT CONTAINS "+
            "CONTAINSTABLE CONTINUE CONVERT CREATE CROSS CURRENT CURRENT_DATE CURRENT_TIME CURRENT_TIMESTAMP "+
            "CURRENT_USER CURSOR DATABASE DBCC DEALLOCATE DECLARE DEFAULT DELETE DENY DESC DISK DISTINCT "+
            "DISTRIBUTED DOUBLE DROP DUMP ELSE END ERRLVL ESCAPE EXCEPT EXEC EXECUTE EXISTS EXIT EXTERNAL FETCH "+
            "FILE FILLFACTOR FOR FOREIGN FREETEXT FREETEXTTABLE FROM FULL FUNCTION GOTO GRANT GROUP HAVING "+
            "HOLDLOCK IDENTITY IDENTITYCOL IDENTITY_INSERT IF IN INDEX INNER INSERT INTERSECT INTO IS JOIN KEY "+
            "KILL LEFT LIKE LINENO LOAD MERGE NATIONAL NOCHECK NONCLUSTERED NOT NULL NULLIF OF OFF OFFSETS ON "+
            "OPEN OPENDATASOURCE OPENQUERY OPENROWSET OPENXML OPTION OR ORDER OUTER OVER PERCENT PIVOT PLAN "+
            "PRECISION PRIMARY PRINT PROC PROCEDURE PUBLIC RAISERROR READ READTEXT RECONFIGURE REFERENCES "+
            "REPLICATION RESTORE RESTRICT RETURN REVERT REVOKE RIGHT ROLLBACK ROWCOUNT ROWGUIDCOL RULE SAVE "+
            "SCHEMA SECURITYAUDIT SELECT SEMANTICKEYPHRASETABLE SEMANTICSIMILARITYDETAILSTABLE "+
            "SEMANTICSIMILARITYTABLE SESSION_USER SET SETUSER SHUTDOWN SOME STATISTICS SYSTEM_USER TABLE "+
            "TABLESAMPLE TEXTSIZE THEN TO TOP TRAN TRANSACTION TRIGGER TRUNCATE TRY_CONVERT TSEQUAL UNION "+
            "UNIQUE UNPIVOT UPDATE UPDATETEXT USE USER VALUES VARYING VIEW WAITFOR WHEN WHERE WHILE WITH "+
            "WRITETEXT");

    private static final Set<String> ORACLE=words(
            "ACCESS ADD ALL ALTER AND ANY AS ASC AUDIT BETWEEN BY CHAR CHECK CLUSTER COLUMN COMMENT COMPRESS "+
            "CONNECT CREATE CURRENT DATE DECIMAL DEFAULT DELETE DESC DISTINCT DROP ELSE EXCLUSIVE EXISTS FILE "+
            "FLOAT FOR FROM GRANT GROUP HAVING IDENTIFIED IMMEDIATE IN INCREMENT INDEX INITIAL INSERT INTEGER "+
            "INTERSECT INTO IS LEVEL LIKE LOCK LONG MAXEXTENTS MINUS MLSLABEL MODE MODIFY NOAUDIT NOCOMPRESS "+
            "NOT NOWAIT NULL NUMBER OF OFFLINE ON ONLINE OPTION OR ORDER PCTFREE PRIOR PUBLIC RAW RENAME "+
            "RESOURCE REVOKE ROW ROWID ROWNUM ROWS SELECT SESSION SET SHARE SIZE SMALLINT START SUCCESSFUL "+
            "SYNONYM SYSDATE TABLE THEN TO TRIGGER UID UNION UNIQUE UPDATE USER VALIDATE VALUES VARCHAR "+
            "VARCHAR2 VIEW WHENEVER WHERE WITH");

    // Tibero 7.2.2 SQL Reference Guide, Appendix A.
    private static final Set<String> TIBERO=words(
            "ACCESS ADD ALL ALTER AND ANY AS ASC AUDIT BETWEEN BY CHAR CHECK CLUSTER COLUMN COMMENT COMPRESS "+
            "CREATE CURRENT DATE DECIMAL DEFAULT DELETE DESC DISTINCT DROP ELSE EXCEPT EXCLUSIVE EXISTS FILE "+
            "FLOAT FOR FOREIGN FROM GRANT GROUP HAVING IDENTIFIED IMMEDIATE IN INDEX INDEXES INITIAL INSERT "+
            "INTEGER INTERSECT INTO INVALIDATE IS LEVEL LESS LIKE LOCK LONG MAXEXTENTS MINUS MODE MODIFY "+
            "NOAUDIT NOCOMPRESS NOT NOWAIT NULL NUMBER OF OFFLINE ON ONLINE OPTION OR ORDER PRIMARY PRIOR "+
            "PRIVILEGES PUBLIC RAW RENAME REVOKE ROW ROWID ROWNUM ROWS SELECT SESSION SET SHARE SIZE SMALLINT "+
            "START SUCCESSFUL SYNONYM SYSDATE TABLE THAN THEN TO TRIGGER UID UNION UNIQUE UPDATE USER VALIDATE "+
            "VALUES VARCHAR VARCHAR2 VIEW WHENEVER WHERE WITH");

    private static int introduced(Dialect db,String word) {
        if (db==Dialect.MYSQL) {
            switch (word) {
                case "CUBE": case "FUNCTION": case "GROUPING": case "OF": case "RECURSIVE": return 80001;
                case "CUME_DIST": case "DENSE_RANK": case "FIRST_VALUE": case "GROUPS": case "LAG":
                case "LAST_VALUE": case "LEAD": case "NTH_VALUE": case "NTILE": case "OVER":
                case "PERCENT_RANK": case "RANK": case "ROW": case "ROWS": case "ROW_NUMBER":
                case "WINDOW": return 80002;
                case "SYSTEM": return 80003;
                case "EMPTY": case "JSON_TABLE": return 80004;
                case "LATERAL": return 80014;
                case "INTERSECT": return 80031;
                case "QUALIFY": case "TABLESAMPLE": return 80400;
                default: return 0;
            }
        }
        if (db==Dialect.MARIADB) {
            switch (word) {
                case "OFFSET": return 100600;
                case "ROW_NUMBER": return 100700;
                case "MASTER_DEMOTE_TO_SLAVE": return 101000;
                case "MASTER_DEMOTE_TO_REPLICA": return 101108;
                default: return 0;
            }
        }
        return 0;
    }

    // Run before an external parser can fold an unquoted word into a
    // grammar token. Quoted names and string/bind payloads never enter here.
    static void requireStableWord(String text,int start,int end) throws SqlProblem {
        for (int i=start;i<end;) {
            int cp=text.codePointAt(i);
            if (cp>=128 && (Character.isUpperCase(cp) || Character.isLowerCase(cp) || Character.isTitleCase(cp)))
                throw new SqlProblem("IDENTIFIER_PROFILE_REQUIRED",i);
            i+=Character.charCount(cp);
        }
    }

    // Lexical acceptance alone does not prove case folding. Retain uncased letters
    // (including Hangul and Han) and reject locale-dependent mappings.
    static boolean simpleName(String name,Dialect dialect) {
        if (name.isEmpty()) return false;
        for (int i=0;i<name.length();) {
            int cp=name.codePointAt(i);
            if (!(cp=='_' || cp>='a' && cp<='z' || cp>='A' && cp<='Z' ||
                    i>0 && cp>='0' && cp<='9' ||
                    dialect.has(Dialect.Feature.NON_ASCII_IDENTIFIERS) &&
                    (i>0 && cp=='$' || cp>=128 && Character.isLetter(cp) &&
                            !Character.isUpperCase(cp) && !Character.isLowerCase(cp) && !Character.isTitleCase(cp))))
                return false;
            i+=Character.charCount(cp);
        }
        return true;
    }

    static String validate(String raw,DialectProfile profile,Position position,int at) throws SqlProblem {
        Dialect db=profile.dialect;
        if (raw==null || raw.isEmpty()) throw new SqlProblem("IDENTIFIER_PROFILE_REQUIRED",at);
        if (raw.charAt(0)=='"' && !quoted(raw,db,profile))
            throw new SqlProblem("IDENTIFIER_PROFILE_REQUIRED",at);
        if (requiresQuotes(raw,db,profile,position))
            throw new SqlProblem("DIALECT_IDENTIFIER_REQUIRES_QUOTING",at);
        String physical;
        try { physical=SchemaCatalog.identifier(raw,db); }
        catch (SqlProblem malformed) { throw malformed.atOffset(at); }
        requireLength(physical,db,profile,position,at);
        return physical;
    }

    // For collision discovery in a CASE_INSENSITIVE_ORDER map only. A
    // successful lookup still requires the original physical spelling.
    // Keep ASCII lookups allocation free and account for both simple
    // Java case pairs and upper-case expansions such as sharp s.
    static String collisionKey(String name) {
        for (int i=0;i<name.length();i++) {
            if (name.charAt(i)<128) continue;
            StringBuilder simple=new StringBuilder(name.length()).append(name,0,i);
            while (i<name.length()) {
                int cp=name.codePointAt(i);
                simple.appendCodePoint(Character.toLowerCase(Character.toUpperCase(cp)));
                i+=Character.charCount(cp);
            }
            return simple.toString().toUpperCase(Locale.ROOT);
        }
        return name;
    }

    static void requireLabel(String label,DialectProfile profile,int at) throws SqlProblem {
        if (label==null || label.isEmpty() || label.chars().anyMatch(Character::isISOControl))
            throw new SqlProblem("LABEL_RANGE_REQUIRED",at);
        // Keep the conservative label bound for profiles without a wider proven domain.
        if (profile.dialect==Dialect.TIBERO && identifierBytes(label,63,at)>63)
            throw new SqlProblem("LABEL_RANGE_REQUIRED",at);
        requireLength(label,profile.dialect,profile,Position.AS_LABEL,at);
    }

    // Count decoded scalars directly. UTF-8 encoding would allocate a copy
    // and silently replace an isolated surrogate in a programmatic mapping.
    private static int identifierBytes(String name,int limit,int at) throws SqlProblem {
        int bytes=0;
        for (int i=0;i<name.length();) {
            if (i!=0 && (i&4095)==0) SqlEngine.checkAnalysisCancellation();
            int cp=name.codePointAt(i);
            if (cp==0 || cp>=Character.MIN_SURROGATE && cp<=Character.MAX_SURROGATE)
                throw new SqlProblem("IDENTIFIER_PROFILE_REQUIRED",at);
            int width=cp<128?1:cp<2048?2:cp<65536?3:4;
            if (bytes>limit-width) return limit+1;
            bytes+=width;
            i+=Character.charCount(cp);
        }
        return bytes;
    }

    // Mapping configuration precedes session selection. Enforce physical
    // limits now and check the selected Oracle compatibility level on use.
    static void requirePath(java.util.List<String> parts,DialectProfile profile,int at) throws SqlProblem {
        for (String part:parts) requireLength(part,profile.dialect,profile,Position.NAME,at);
    }

    static void requireMappedName(String name,Dialect db,int at) throws SqlProblem {
        if (name==null || name.isEmpty() || name.indexOf(0)>=0)
            throw new SqlProblem("IDENTIFIER_PROFILE_REQUIRED",at);
        if (db!=Dialect.ORACLE) requireLength(name,db,Position.NAME,at);
        else if (name.equals("ROWID") || identifierBytes(name,128,at)>128)
            throw new SqlProblem("IDENTIFIER_PROFILE_REQUIRED",at);
    }

    static void requireLength(String physical,Dialect db,Position position,int at) throws SqlProblem {
        requireLength(physical,db,null,position,at);
    }

    static void requireLength(String physical,Dialect db,DialectProfile profile,Position position,int at) throws SqlProblem {
        if (physical==null || physical.isEmpty() || physical.indexOf(0)>=0)
            throw new SqlProblem("IDENTIFIER_PROFILE_REQUIRED",at);
        boolean label=position==Position.AS_LABEL || position==Position.LABEL || position==Position.TABLE_ALIAS;
        boolean invalid;
        switch (db) {
            case POSTGRESQL:
                invalid=identifierBytes(physical,63,at)>63;
                break;
            case ORACLE:
                int bytes=identifierBytes(physical,128,at);
                int maximum=profile!=null && profile.dialect==db?profile.oracleNameBytes:30;
                // Extended non-ASCII names require a confirmed UTF-8 storage width.
                if (bytes>30 && bytes!=physical.length() && maximum>30 && profile!=null &&
                        profile.textWidth==DialectProfile.TextWidth.UNCONFIRMED &&
                        !Token.sameWord(profile.session.get("charset"),"AL32UTF8")) maximum=30;
                invalid=physical.equals("ROWID") || bytes>maximum;
                break;
            case MYSQL: case MARIADB:
                int limit=label?(db==Dialect.MYSQL?256:255):64;
                invalid=physical.length()>limit || physical.chars().anyMatch(c->Character.isSurrogate((char)c));
                break;
            case SQLSERVER:
                invalid=physical.length()>128;
                if (!invalid) identifierBytes(physical,Integer.MAX_VALUE-1,at);
                break;
            case TIBERO:
                // Schema objects use decoded characters. Result labels and
                // routine names have separate portability checks.
                if (!label && physical.codePointCount(0,physical.length())>128)
                    throw new SqlProblem("IDENTIFIER_PROFILE_REQUIRED",at);
                identifierBytes(physical,Integer.MAX_VALUE-1,at);
                return;
            default: return;
        }
        if (invalid) throw new SqlProblem("IDENTIFIER_PROFILE_REQUIRED",at);
    }

    static boolean quoted(String raw,Dialect db,DialectProfile profile) {
        return raw.charAt(0)==db.identifierOpen || raw.charAt(0)=='"' && profile!=null &&
                profile.dialect==db && profile.doubleQuote==DialectProfile.DoubleQuote.IDENTIFIER;
    }

    static boolean requiresQuotes(String raw,Dialect db,DialectProfile profile,Position position) {
        if (raw.isEmpty() || quoted(raw,db,profile)) return false;
        String word=Token.keyword(raw);
        switch (db) {
            case POSTGRESQL:
                if (position==Position.AS_LABEL || position==Position.AFTER_DOT) return false;
                if (position==Position.LABEL) return PG_AS.contains(word);
                // PostgreSQL Appendix C (14–18), release 16 added SYSTEM_USER.
                return POSTGRESQL.contains(word) && !("SYSTEM_USER".equals(word) && profile!=null &&
                        profile.beforeVersion(160000));
            case MYSQL: case MARIADB:
                if (position==Position.AFTER_DOT) return false;
                if (profile!=null && profile.reservesFunctionNames() && spacingSensitive(word,db)) return true;
                if (!(db==Dialect.MYSQL?MYSQL:MARIADB).contains(word)) return false;
                if (profile==null) return true;
                if (db==Dialect.MYSQL && profile.atLeast(8,4,0) &&
                        ("MASTER_BIND".equals(word) || "MASTER_SSL_VERIFY_SERVER_CERT".equals(word))) return false;
                return !profile.beforeVersion(introduced(db,word));
            case SQLSERVER: return SQLSERVER.contains(word);
            case ORACLE: return raw.charAt(0)=='_' || ORACLE.contains(word);
            case TIBERO: return TIBERO.contains(word);
            default: throw new IllegalArgumentException("Unknown dialect");
        }
    }
}
