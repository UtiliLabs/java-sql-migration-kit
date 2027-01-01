package io.utililabs.jsm.db;

import io.utililabs.jsm.sql.*;
import java.io.*;
import java.math.*;
import java.sql.*;
import java.time.LocalDate;
import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.TemporalAccessor;
import java.util.*;

/** Compares admitted query results without discarding value, duplicate or order evidence. */
public final class ResultComparison implements AutoCloseable {
    /** Structural differences only. Result values and column labels stay in the comparison. */
    public static final class Difference {
        static final Difference NONE=new Difference("",null,null,null,null);
        public final String code;
        public final Integer resultColumn,orderedGroup,sourceRows,targetRows;
        public final String toleranceStatus,absoluteTolerance;
        public final String mismatch;
        public final Integer toleranceColumn;

        Difference(String code,Integer column,Integer group,Integer sourceRows,Integer targetRows) {
            this(code,column,group,sourceRows,targetRows,null,null,null);
        }
        private Difference(String code,Integer column,Integer group,Integer sourceRows,Integer targetRows,String toleranceStatus,Tolerance rule,String mismatch) {
            this.mismatch=mismatch;
            this.toleranceColumn=rule==null?null:rule.column;
            this.absoluteTolerance=rule==null?null:rule.absolute.toPlainString();
            this.toleranceStatus=toleranceStatus;
            this.code=code; this.resultColumn=column; this.orderedGroup=group;
            this.sourceRows=sourceRows; this.targetRows=targetRows;
        }
    }

    /** JDBC elapsed time excludes preparation, metadata comparison and result matching. */
    public static final class Sample {
        public final long sourceExecuteNanos,targetExecuteNanos,sourceReadNanos,targetReadNanos;
        public final long sourceTextUnits,targetTextUnits;
        public final int rows;
        private Sample(Timing t) {
            sourceExecuteNanos=t.a; targetExecuteNanos=t.b;
            sourceReadNanos=t.readA; targetReadNanos=t.readB;
            sourceTextUnits=t.unitsA; targetTextUnits=t.unitsB;
            rows=t.rows;
        }
    }
    private static final class Timing {
        long a,b,readA,readB,unitsA,unitsB;
        int rows;
    }

    private final ReadConnection source, target;
    public final Map<String,String> environment;
    private final int timeout,byteLimit,rowLimit;
    public ResultComparison(ConnectionSettings a, ConnectionSettings b) throws IOException {
        timeout=Math.min(a.limits.timeoutSeconds,b.limits.timeoutSeconds);
        byteLimit=Math.min(a.limits.bytes,b.limits.bytes);
        rowLimit=Math.min(a.limits.rows,b.limits.rows);
        try (ReadConnection.Pending pending=new ReadConnection.Pending()) {
            source=pending.first(ReadConnection.open(a));
            target=pending.second(ReadConnection.open(b));
            Map<String,String> env=new TreeMap<>();
            try {
                describe(env,"source",source.db.getMetaData(),a.dialect);
                describe(env,"target",target.db.getMetaData(),b.dialect);
            } catch (SQLException ex) { throw ReadConnection.failure(ex,"JDBC_METADATA_FAILED"); }
            environment=Collections.unmodifiableMap(env);
            pending.release();
        }
    }

    private static void describe(Map<String,String> env,String side,DatabaseMetaData db,Dialect dialect) throws SQLException,IOException {
        JdbcMetadata.environment(db,dialect).forEach((key,value)->
                env.put(side+Character.toUpperCase(key.charAt(0))+key.substring(1),value));
    }

    /** Both endpoints must be dedicated to the same disposable fixture before either can write. */
    public Difference compareDefinition(VerifiedDefinition pair,VerifiedDefinition.Insert insert,String scope,
                                        java.util.function.BooleanSupplier cancelled)
            throws IOException {
        checkCancelled(cancelled);
        checkVersion("source",pair.from);
        checkVersion("target",pair.to);
        requireBackslash(source.db,pair.from);
        requireBackslash(target.db,pair.to);
        requireBuiltInOperators(source.db,pair.from.dialect);
        requireBuiltInOperators(target.db,pair.to.dialect);
        try {
            FixtureScope a=FixtureScope.inspect(source.db,pair.from.dialect,scope,pair.table);
            FixtureScope b=FixtureScope.inspect(target.db,pair.to.dialect,scope,pair.table);
            checkCancelled(cancelled);
            if (insert!=null && (insert.definition()!=pair || !source.db.getMetaData().supportsTransactions() ||
                    !target.db.getMetaData().supportsTransactions()))
                throw new IOException("JDBC_FIXTURE_TRANSACTION_REQUIRED");
            if (!a.create(pair,true,timeout)) return new Difference("SOURCE_DDL_CONTRACT",null,null,null,null);
            checkCancelled(cancelled);
            if (!b.create(pair,false,timeout)) return new Difference("TARGET_DDL_CONTRACT",null,null,null,null);
            if (insert!=null) {
                String problem;
                try {
                    a.requireTransactionalTable(pair.from.dialect,pair.table,timeout);
                    b.requireTransactionalTable(pair.to.dialect,pair.table,timeout);
                    problem=a.verifyInsert(insert,true,timeout,cancelled);
                    if (problem.isEmpty()) problem=b.verifyInsert(insert,false,timeout,cancelled);
                } catch (SQLException failure) {
                    checkCancelled(cancelled);
                    throw ReadConnection.failure(failure,"JDBC_FIXTURE_DML_FAILED");
                }
                if (!problem.isEmpty()) return new Difference(problem,null,null,null,null);
            }
            return Difference.NONE;
        } catch (SQLException failure) { throw ReadConnection.failure(failure,"JDBC_FIXTURE_DDL_FAILED"); }
    }

    static final class FixtureScope {
        final Connection db;
        final String catalog,schema;
        private FixtureScope(Connection db,String catalog,String schema) {
            this.db=db; this.catalog=catalog; this.schema=schema;
        }

        static FixtureScope inspect(Connection db,Dialect dialect,String scope,String table) throws SQLException,IOException {
            if (scope==null || !scope.matches("jsmfx[0-9a-f]{16}") || !db.getAutoCommit())
                throw new IOException("JDBC_FIXTURE_ISOLATION_REQUIRED");
            DatabaseMetaData metadata=db.getMetaData();
            String catalog=db.getCatalog();
            boolean database=dialect==Dialect.MYSQL || dialect==Dialect.MARIADB;
            String schema=database?null:db.getSchema();
            String user=metadata.getUserName(),namespace=database?catalog:schema;
            if (database && user!=null && user.indexOf('@')>0) user=user.substring(0,user.indexOf('@'));
            if (!(scope.equals(namespace) || scope.toUpperCase(Locale.ROOT).equals(namespace)) ||
                    !namespace.equals(user)) throw new IOException("JDBC_FIXTURE_ISOLATION_REQUIRED");
            try (ResultSet existing=metadata.getTables(catalog,JdbcMetadata.pattern(metadata,schema),
                    JdbcMetadata.pattern(metadata,table),null)) {
                if (existing.next()) throw new IOException("JDBC_FIXTURE_TABLE_EXISTS");
            }
            return new FixtureScope(db,catalog,schema);
        }

        private void requireTransactionalTable(Dialect dialect,String table,int timeout) throws IOException,SQLException {
            String checks;
            switch (dialect) {
                case MYSQL: case MARIADB:
                    String engine="SELECT e.TRANSACTIONS FROM information_schema.TABLES t "+
                            "JOIN information_schema.ENGINES e ON e.ENGINE=t.ENGINE "+
                            "WHERE t.TABLE_SCHEMA=? AND t.TABLE_NAME=? AND t.TABLE_TYPE='BASE TABLE'";
                    try (PreparedStatement query=db.prepareStatement(engine)) {
                        query.setQueryTimeout(timeout);
                        query.setMaxRows(2);
                        query.setString(1,catalog);
                        query.setString(2,table);
                        try (ResultSet result=query.executeQuery()) {
                            if (!result.next() || !"YES".equalsIgnoreCase(result.getString(1)) || result.next())
                                throw new IOException("JDBC_FIXTURE_TRANSACTION_REQUIRED");
                        }
                    }
                    checks="SELECT COUNT(*) FROM information_schema.TRIGGERS WHERE EVENT_OBJECT_SCHEMA=?";
                    break;
                case POSTGRESQL:
                    checks="SELECT COUNT(*) FROM pg_catalog.pg_trigger t JOIN pg_catalog.pg_class c ON t.tgrelid=c.oid "+
                            "JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname=?";
                    break;
                case SQLSERVER:
                    checks="SELECT COUNT(*) FROM sys.triggers t JOIN sys.tables r ON t.parent_id=r.object_id "+
                            "JOIN sys.schemas s ON r.schema_id=s.schema_id WHERE s.name=?";
                    break;
                case ORACLE: case TIBERO:
                    checks="SELECT COUNT(*) FROM SYS.USER_TRIGGERS";
                    break;
                default: throw new IOException("JDBC_FIXTURE_ISOLATION_REQUIRED");
            }
            try (PreparedStatement query=db.prepareStatement(checks)) {
                query.setQueryTimeout(timeout);
                query.setMaxRows(2);
                if (checks.indexOf('?')>=0) query.setString(1,schema==null?catalog:schema);
                try (ResultSet result=query.executeQuery()) {
                    if (!result.next() || result.getLong(1)!=0 || result.wasNull() || result.next())
                        throw new IOException("JDBC_FIXTURE_TRIGGER_SCOPE_REQUIRED");
                }
            }
        }

        String verifyInsert(VerifiedDefinition.Insert insert,boolean source,int timeout,
                            java.util.function.BooleanSupplier cancelled) throws SQLException,IOException {
            checkCancelled(cancelled);
            String select=insert.select(source);
            String side=source?"SOURCE_":"TARGET_";
            String failure="";
            db.setReadOnly(false);
            db.setAutoCommit(false);
            try (Statement statement=db.createStatement()) {
                if (db.getAutoCommit() || db.isReadOnly()) throw new IOException("JDBC_FIXTURE_TRANSACTION_REQUIRED");
                statement.setQueryTimeout(timeout);
                statement.setMaxRows(insert.count==Integer.MAX_VALUE?insert.count:insert.count+1);
                if (!empty(statement,select)) failure=side+"FIXTURE_NOT_EMPTY";
                else {
                    checkCancelled(cancelled);
                    int changed=statement.executeUpdate(source?insert.original:insert.candidate);
                    if (changed!=insert.count) failure=side+"AFFECTED_ROWS_CHANGED";
                    else try (ResultSet rows=statement.executeQuery(select)) {
                        if (!insert.matches(rows,cancelled)) failure=side+"INSERT_VALUES_CHANGED";
                    }
                }
            } finally {
                // Never switch to auto-commit if rollback fails. Closing the connection is mandatory.
                try { db.rollback(); }
                catch (SQLException failed) { throw new IOException("JDBC_FIXTURE_ROLLBACK_FAILED"); }
            }
            db.setAutoCommit(true);
            db.setReadOnly(true);
            try (Statement probe=db.createStatement()) {
                probe.setQueryTimeout(timeout);
                probe.setMaxRows(1);
                if (!empty(probe,select)) return side+"ROLLBACK_ROWS_REMAIN";
            }
            return failure;
        }
        private static boolean empty(Statement statement,String select) throws SQLException {
            try (ResultSet rows=statement.executeQuery(select)) { return !rows.next(); }
        }

        private boolean create(VerifiedDefinition pair,boolean source,int timeout) throws SQLException {
            db.setReadOnly(false);
            try {
                try (Statement statement=db.createStatement()) {
                    statement.setQueryTimeout(timeout);
                    statement.executeUpdate(source?pair.original:pair.candidate);
                }
                DatabaseMetaData metadata=db.getMetaData();
                try (ResultSet columns=metadata.getColumns(catalog,JdbcMetadata.pattern(metadata,schema),
                             JdbcMetadata.pattern(metadata,pair.table),"%");
                     ResultSet keys=metadata.getPrimaryKeys(catalog,schema,pair.table)) {
                    return pair.matches(source,columns,keys);
                }
            } finally { db.setReadOnly(true); }
        }
    }

    public String compare(VerifiedRead pair) throws IOException {
        return compareDetailed(pair).code;
    }

    public Difference compareDetailed(VerifiedRead pair) throws IOException {
        return compareDetailed(pair,0,0,()->false,sample->{});
    }

    public Difference compareDetailed(VerifiedRead pair,int warmup,int iterations,
                                      java.util.function.BooleanSupplier cancelled,
                                      java.util.function.Consumer<Sample> measurements) throws IOException {
        return compareDetailed(pair,warmup,iterations,cancelled,measurements,null);
    }

    public Difference compareDetailed(VerifiedRead pair,int warmup,int iterations,
                                      java.util.function.BooleanSupplier cancelled,
                                      java.util.function.Consumer<Sample> measurements,Tolerance tolerance) throws IOException {
        if (warmup<0 || warmup>10 || iterations<0 || iterations>50 || warmup!=0 && iterations==0)
            throw new IllegalArgumentException("Invalid JDBC measurement count");
        Objects.requireNonNull(cancelled);
        Objects.requireNonNull(measurements);
        checkCancelled(cancelled);
        checkVersion("source",pair.from); checkVersion("target",pair.to);
        if (pair.maxRows>rowLimit) throw new IOException("JDBC_RESULT_LIMIT");
        requireBuiltInOperators(source.db,pair.from.dialect);
        requireBuiltInOperators(target.db,pair.to.dialect);
        requireBackslash(source.db,pair.from);
        requireBackslash(target.db,pair.to);
        requireGregorianWeekStart(source.db,pair.from.gregorianWeekStart);
        requireGregorianWeekStart(target.db,pair.to.gregorianWeekStart);
        requireRecursionLimit(source.db,pair.from.dialect,pair.maxRecursionRows);
        requireRecursionLimit(target.db,pair.to.dialect,pair.maxRecursionRows);
        try (PreparedStatement a=source.db.prepareStatement(pair.sourceSql);
             PreparedStatement b=target.db.prepareStatement(pair.targetSql)) {
            int probeRows=pair.maxRows<Integer.MAX_VALUE?pair.maxRows+1:Integer.MAX_VALUE;
            for (Statement statement:Arrays.asList(a,b)) { statement.setQueryTimeout(timeout); statement.setMaxRows(probeRows); }
            return comparePrepared(a,b,pair,byteLimit,warmup,iterations,cancelled,measurements,tolerance);
        } catch (SQLFeatureNotSupportedException unsupported) { throw new IOException("JDBC_RESULT_GETTER_REQUIRED"); }
        catch (SQLException ex) { throw ReadConnection.failure(ex,"JDBC_QUERY_COMPARISON_FAILED"); }
    }

    static Difference comparePrepared(PreparedStatement a,PreparedStatement b,VerifiedRead pair,int byteLimit,
                                      int warmup,int iterations,java.util.function.BooleanSupplier cancelled,
                                      java.util.function.Consumer<Sample> measurements) throws SQLException,IOException {
        return comparePrepared(a,b,pair,byteLimit,warmup,iterations,cancelled,measurements,null);
    }

    private static Difference comparePrepared(PreparedStatement a,PreparedStatement b,VerifiedRead pair,int byteLimit,
                                      int warmup,int iterations,java.util.function.BooleanSupplier cancelled,
                                      java.util.function.Consumer<Sample> measurements,Tolerance tolerance) throws SQLException,IOException {
        checkCancelled(cancelled);
        pair.bind(a);
        pair.bind(b);
        // The ordinary comparison always runs first. Failed comparisons cannot authorize more executions.
        for (int i=-warmup-1;i<iterations;i++) {
            checkCancelled(cancelled);
            Timing timing=i<0?null:new Timing();
            long start=timing==null?0:System.nanoTime();
            try (ResultSet original=a.executeQuery()) {
                if (timing!=null) timing.a=System.nanoTime()-start;
                checkCancelled(cancelled);
                if (timing!=null) start=System.nanoTime();
                try (ResultSet revised=b.executeQuery()) {
                    if (timing!=null) timing.b=System.nanoTime()-start;
                    Difference result=compareDetailed(original,revised,pair.orderColumns,pair.maxRows,byteLimit,
                            pair.temporals,pair.binaries,pair.characters,pair,timing,cancelled,tolerance);
                    if (!result.code.isEmpty()) return result;
                }
            }
            if (timing!=null) measurements.accept(new Sample(timing));
        }
        return Difference.NONE;
    }

    private static void checkCancelled(java.util.function.BooleanSupplier cancelled) throws IOException {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())
            throw new IOException("JDBC_COMPARISON_CANCELLED");
    }

    private void requireBackslash(Connection connection,DialectProfile profile) throws IOException {
        requireSession(connection,profile,timeout);
        if (profile.backslash==DialectProfile.Backslash.UNKNOWN) return;
        boolean pg=profile.dialect==Dialect.POSTGRESQL;
        if (profile.session.containsKey(pg?"escape-mode":"compatibility-mode")) return;
        String mode=sessionValue(connection,pg?"SHOW standard_conforming_strings":"SELECT @@session.sql_mode",timeout);
        if (!matchesBackslash(profile,mode)) throw new IOException("JDBC_STRING_ESCAPE_PROFILE_MISMATCH");
    }

    static void requireSession(Connection connection,DialectProfile profile,int timeout) throws IOException {
        for (Map.Entry<String,String> fact:profile.session.entrySet()) {
            String probe=sessionProbe(profile.dialect,fact.getKey());
            if (probe==null) throw new IOException("JDBC_SESSION_ATTRIBUTE_UNCONFIRMED");
            String actual=sessionValue(connection,probe,timeout);
            String key=fact.getKey();
            boolean modes=key.equals("compatibility-mode"),escape=key.equals("escape-mode");
            boolean same=modes?sameSqlModes(fact.getValue(),actual):
                    escape?samePgEscape(fact.getValue(),actual):fact.getValue().equals(actual);
            if (!same) throw new IOException("JDBC_SESSION_ATTRIBUTE_MISMATCH");
            if ((modes || escape) && profile.backslash!=DialectProfile.Backslash.UNKNOWN && !matchesBackslash(profile,actual))
                throw new IOException("JDBC_STRING_ESCAPE_PROFILE_MISMATCH");
        }
    }

    static boolean samePgEscape(String declared,String actual) {
        if (declared==null || actual==null) return false;
        switch (declared.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "1": case "true": case "on": return actual.equalsIgnoreCase("on");
            case "0": case "false": case "off": return actual.equalsIgnoreCase("off");
            default: return false;
        }
    }

    static boolean sameSqlModes(String declared,String actual) {
        // Compare the complete multiset. Never expand aliases or drop unknown entries.
        if (declared==null || actual==null || declared.length()>4096 || actual.length()>4096) return false;
        if (declared.isEmpty() || actual.isEmpty()) return declared.equals(actual);
        String[] left=declared.split(",",-1),right=actual.split(",",-1);
        if (left.length!=right.length) return false;
        for (String[] flags:new String[][]{left,right}) {
            for (int i=0;i<flags.length;i++) {
                String flag=flags[i].trim();
                if (!flag.matches("[A-Za-z0-9_]+")) return false;
                flags[i]=flag.toUpperCase(java.util.Locale.ROOT);
            }
            java.util.Arrays.sort(flags);
        }
        return java.util.Arrays.equals(left,right);
    }

    private static String sessionValue(Connection connection,String probe,int timeout) throws IOException {
        try (Statement query=connection.createStatement()) {
            query.setQueryTimeout(timeout);
            query.setMaxRows(2);
            try (ResultSet result=query.executeQuery(probe)) {
                String value=result.next()?result.getString(1):null;
                if (value==null || result.wasNull() || result.next())
                    throw new IOException("JDBC_SESSION_ATTRIBUTE_UNCONFIRMED");
                return value;
            }
        } catch (SQLException ex) { throw ReadConnection.failure(ex,"JDBC_SESSION_PROFILE_FAILED"); }
    }

    // Only fixed read-only statements. A configured value never becomes part of SQL.
    private static String sessionProbe(Dialect dialect,String key) {
        switch (dialect) {
            case POSTGRESQL:
                switch (key) {
                    case "timezone": return "SHOW TimeZone";
                    case "locale": return "SHOW lc_time";
                    case "charset": return "SHOW client_encoding";
                    case "date-format": return "SHOW DateStyle";
                    case "number-format": return "SHOW lc_numeric";
                    case "escape-mode": return "SHOW standard_conforming_strings";
                    default: return null;
                }
            case MYSQL: case MARIADB:
                switch (key) {
                    case "timezone": return "SELECT @@session.time_zone";
                    case "locale": return "SELECT @@session.lc_time_names";
                    case "charset": return "SELECT @@session.character_set_connection";
                    case "collation": return "SELECT @@session.collation_connection";
                    case "compatibility-mode": return "SELECT @@session.sql_mode";
                    case "group-concat-max-len": return "SELECT @@session.group_concat_max_len";
                    default: return null;
                }
            case SQLSERVER:
                if (key.equals("null-mode"))
                    return "SELECT CASE CONVERT(int,SESSIONPROPERTY('ANSI_NULLS')) WHEN 1 THEN 'ON' WHEN 0 THEN 'OFF' END";
                if (key.equals("quoted-identifier"))
                    return "SELECT CASE CONVERT(int,SESSIONPROPERTY('QUOTED_IDENTIFIER')) WHEN 1 THEN 'ON' WHEN 0 THEN 'OFF' END";
                return key.equals("locale")?"SELECT @@LANGUAGE":null;
            case ORACLE:
                switch (key) {
                    case "date-format": return "SELECT value FROM SYS.NLS_SESSION_PARAMETERS WHERE parameter = 'NLS_DATE_FORMAT'";
                    case "number-format": return "SELECT value FROM SYS.NLS_SESSION_PARAMETERS WHERE parameter = 'NLS_NUMERIC_CHARACTERS'";
                    case "locale": return "SELECT value FROM SYS.NLS_SESSION_PARAMETERS WHERE parameter = 'NLS_DATE_LANGUAGE'";
                    case "collation": return "SELECT value FROM SYS.NLS_SESSION_PARAMETERS WHERE parameter = 'NLS_SORT'";
                    default: return null;
                }
            case TIBERO: return null;
            default: return null;
        }
    }

    static boolean matchesBackslash(DialectProfile profile,String mode) {
        boolean literal=profile.backslash==DialectProfile.Backslash.LITERAL;
        if (profile.dialect==Dialect.POSTGRESQL) return (literal?"on":"off").equalsIgnoreCase(mode);
        if (mode.length()>4096) return false;
        boolean disabled=false;
        if (!mode.isEmpty()) for (String flag:mode.split(",",-1)) {
            if (!flag.matches("[A-Za-z0-9_]+")) return false;
            disabled|=flag.equalsIgnoreCase("NO_BACKSLASH_ESCAPES");
        }
        return literal==disabled;
    }

    private void requireGregorianWeekStart(Connection connection,DayOfWeek first) throws IOException {
        if (first==null) return;
        String expected="2024-01-01/"+(Math.floorMod(DayOfWeek.MONDAY.getValue()-first.getValue(),7)+1);
        String probe="SELECT value, TO_CHAR(DATE '2024-01-01', 'YYYY-MM-DD/D') "+
                "FROM SYS.NLS_SESSION_PARAMETERS WHERE parameter = 'NLS_CALENDAR'";
        try (Statement query=connection.createStatement()) {
            query.setQueryTimeout(timeout);
            query.setMaxRows(2);
            try (ResultSet result=query.executeQuery(probe)) {
                if (!result.next() || !"GREGORIAN".equalsIgnoreCase(result.getString(1)) ||
                        !expected.equals(result.getString(2)) || result.next())
                    throw new IOException("JDBC_GREGORIAN_WEEK_START_MISMATCH");
            }
        } catch (SQLException ex) { throw ReadConnection.failure(ex,"JDBC_SESSION_PROFILE_FAILED"); }
    }

    private void requireBuiltInOperators(Connection connection,Dialect dialect) throws IOException {
        if (dialect!=Dialect.POSTGRESQL) return;
        try (Statement query=connection.createStatement()) {
            query.setQueryTimeout(timeout);
            try (ResultSet path=query.executeQuery("SELECT (pg_catalog.current_schemas(true))[1]")) {
                if (!path.next() || !"pg_catalog".equals(path.getString(1))) throw new IOException("JDBC_OPERATOR_SCHEMA_REQUIRED");
            }
        } catch (SQLException ex) { throw ReadConnection.failure(ex,"JDBC_SESSION_PROFILE_FAILED"); }
    }

    private void requireRecursionLimit(Connection connection,Dialect dialect,int rows) throws IOException {
        if (rows==0 || dialect!=Dialect.MYSQL && dialect!=Dialect.MARIADB) return;
        String session=dialect==Dialect.MYSQL?"SELECT @@session.cte_max_recursion_depth":
                "SELECT @@session.max_recursive_iterations";
        try (Statement query=connection.createStatement()) {
            query.setQueryTimeout(timeout);
            try (ResultSet result=query.executeQuery(session)) {
                if (!result.next() || result.getLong(1)<rows) throw new IOException("JDBC_RECURSION_LIMIT_REQUIRED");
            }
        } catch (SQLException ex) { throw ReadConnection.failure(ex,"JDBC_SESSION_PROFILE_FAILED"); }
    }

    static String compareRows(ResultSet original,ResultSet revised,List<Integer> order,int rowLimit,int byteLimit)
            throws IOException,SQLException {
        return compareRows(original,revised,order,rowLimit,byteLimit,Collections.emptyMap());
    }

    static String compareRows(ResultSet original,ResultSet revised,List<Integer> order,int rowLimit,int byteLimit,
                              Map<Integer,VerifiedRead.TemporalColumn> temporals) throws IOException,SQLException {
        return compareRows(original,revised,order,rowLimit,byteLimit,temporals,Collections.emptyMap());
    }

    static String compareRows(ResultSet original,ResultSet revised,List<Integer> order,int rowLimit,int byteLimit,
                              Map<Integer,VerifiedRead.TemporalColumn> temporals,
                              Map<Integer,VerifiedRead.BinaryColumn> binaries) throws IOException,SQLException {
        return compareRows(original,revised,order,rowLimit,byteLimit,temporals,binaries,Collections.emptyMap());
    }

    static String compareRows(ResultSet original,ResultSet revised,List<Integer> order,int rowLimit,int byteLimit,
                              Map<Integer,VerifiedRead.TemporalColumn> temporals,Map<Integer,VerifiedRead.BinaryColumn> binaries,
                              Map<Integer,VerifiedRead.CharacterColumn> characters) throws IOException,SQLException {
        return compareDetailed(original,revised,order,rowLimit,byteLimit,temporals,binaries,characters).code;
    }

    static Difference compareDetailed(ResultSet original,ResultSet revised,List<Integer> order,int rowLimit,int byteLimit,
                                      Map<Integer,VerifiedRead.TemporalColumn> temporals,Map<Integer,VerifiedRead.BinaryColumn> binaries,
                                      Map<Integer,VerifiedRead.CharacterColumn> characters) throws IOException,SQLException {
        return compareDetailed(original,revised,order,rowLimit,byteLimit,temporals,binaries,characters,null,null,()->false,null);
    }

    static Difference compareDetailed(ResultSet original,ResultSet revised,VerifiedRead pair,int byteLimit)
            throws IOException,SQLException {
        return compareDetailed(original,revised,pair.orderColumns,pair.maxRows,byteLimit,pair.temporals,pair.binaries,
                pair.characters,pair,null,()->false,null);
    }

    static Difference compareDetailed(ResultSet original,ResultSet revised,List<Integer> order,int rowLimit,int byteLimit,
                                      Map<Integer,VerifiedRead.TemporalColumn> temporals,Map<Integer,VerifiedRead.BinaryColumn> binaries,
                                      Map<Integer,VerifiedRead.CharacterColumn> characters,VerifiedRead pair,Timing timing,
                                      java.util.function.BooleanSupplier cancelled,Tolerance tolerance) throws IOException,SQLException {
        checkCancelled(cancelled);
        if (original==null || revised==null) throw new IOException("JDBC_RESULT_REQUIRED");
        ResultSetMetaData a=original.getMetaData(),b=revised.getMetaData();
        if (a==null || b==null) throw new IOException("JDBC_RESULT_METADATA_REQUIRED");
        int columns=a.getColumnCount(),targetColumns=b.getColumnCount();
        if (columns<1 || targetColumns<1) throw new IOException("JDBC_RESULT_TYPE_REQUIRED");
        if (128+192L*columns>byteLimit) throw new IOException("JDBC_RESULT_LIMIT");
        if (columns!=targetColumns || pair!=null && columns!=pair.columns.size())
            return new Difference("COLUMN_COUNT",null,null,null,null);
        Cell.Kind[] kinds=new Cell.Kind[columns];
        for (int i=1;i<=columns;i++) {
            int type=a.getColumnType(i);
            if (pair!=null && !pair.columns.get(i-1).matchesMetadata(a.getColumnLabel(i),type,a.getPrecision(i),a.getScale(i)))
                return column("SOURCE_COLUMN_CONTRACT",i);
            VerifiedRead.TemporalColumn temporal=temporals.get(i);
            if (temporal!=null && (type!=temporal.jdbcType.getVendorTypeNumber() ||
                    a.getScale(i)!=temporal.scale || b.getScale(i)!=temporal.scale)) return column("TEMPORAL_COLUMN_CONTRACT",i);
            if (type!=b.getColumnType(i) || !Objects.equals(a.getColumnLabel(i),b.getColumnLabel(i)) ||
                    a.getPrecision(i)!=b.getPrecision(i) || a.getScale(i)!=b.getScale(i) ||
                    a.isNullable(i)!=b.isNullable(i) || a.isSigned(i)!=b.isSigned(i) ||
                    !Objects.equals(a.getColumnClassName(i),b.getColumnClassName(i)))
                return column("COLUMN_CONTRACT",i);
            if (binaries.containsKey(i) && type!=Types.BINARY && type!=Types.VARBINARY && type!=Types.LONGVARBINARY)
                return column("BINARY_COLUMN_CONTRACT",i);
            VerifiedRead.CharacterColumn character=characters.get(i);
            if (character!=null && (type!=character.jdbcType.getVendorTypeNumber() ||
                    type==Types.CHAR && a.getPrecision(i)!=character.length)) return column("CHARACTER_COLUMN_CONTRACT",i);
            switch (type) {
                case Types.SMALLINT: case Types.INTEGER: case Types.BIGINT: case Types.DECIMAL: case Types.NUMERIC:
                    kinds[i-1]=Cell.Kind.NUMERIC; break;
                case Types.VARCHAR: kinds[i-1]=Cell.Kind.TEXT; break;
                case Types.CHAR:
                    if (character==null) throw new IOException("JDBC_RESULT_TYPE_REQUIRED");
                    kinds[i-1]=Cell.Kind.TEXT; break;
                case Types.DATE: case Types.TIME: case Types.TIMESTAMP:
                    if (temporal==null) throw new IOException("JDBC_RESULT_TYPE_REQUIRED");
                    kinds[i-1]=Cell.Kind.TEMPORAL; break;
                case Types.BINARY: case Types.VARBINARY: case Types.LONGVARBINARY:
                    if (!binaries.containsKey(i)) throw new IOException("JDBC_RESULT_TYPE_REQUIRED");
                    kinds[i-1]=Cell.Kind.BINARY; break;
                default: throw new IOException("JDBC_RESULT_TYPE_REQUIRED");
            }
        }
        if (order==null) throw new IOException("JDBC_ORDER_COLUMN_REQUIRED");
        order=new ArrayList<>(order);
        for (Integer index:order) if (index==null || index<1 || index>columns ||
                kinds[index-1]!=Cell.Kind.NUMERIC && kinds[index-1]!=Cell.Kind.TEMPORAL)
            throw new IOException("JDBC_ORDER_COLUMN_REQUIRED");
        Budget budget=new Budget(byteLimit,cancelled);
        long start=timing==null?0:System.nanoTime();
        Rows left=readRows(original,kinds,order,rowLimit,budget,temporals,binaries,characters,pair);
        if (timing!=null) {
            timing.readA=System.nanoTime()-start;
            timing.unitsA=budget.textUnits;
            timing.rows=left.count;
            start=System.nanoTime();
        }
        Rows right=readRows(revised,kinds,order,rowLimit,budget,temporals,binaries,characters,pair);
        if (timing!=null) {
            timing.readB=System.nanoTime()-start;
            timing.unitsB=budget.textUnits-timing.unitsA;
        }
        if (left.count!=right.count) return new Difference("ROW_COUNT",null,null,left.count,right.count);
        if (pair!=null && left.count<pair.minRows)
            return new Difference("ROW_COUNT_CONTRACT",null,null,left.count,right.count);
        int projection=firstColumn(left.projectionColumn,right.projectionColumn);
        if (projection!=0) return column("PROJECTION_VALUE_CONTRACT",projection);
        int temporal=firstColumn(left.temporalColumn,right.temporalColumn);
        if (temporal!=0) return column("TEMPORAL_VALUE_CONTRACT",temporal);
        int binary=firstColumn(left.binaryColumn,right.binaryColumn);
        if (binary!=0) return column("BINARY_VALUE_CONTRACT",binary);
        int character=firstColumn(left.characterColumn,right.characterColumn);
        if (character!=0) return column("CHARACTER_VALUE_CONTRACT",character);
        int group=left.firstOrderDifference(right,cancelled);
        // Agreement between the two drivers does not establish that either
        // obeyed the declared order. Check it before computing any tolerance.
        boolean sharedOrder=group==0;
        if (sharedOrder && pair!=null) group=pair.firstOrderViolation(left.keys);
        if (group!=0) {
            Integer ordinal=null;
            if (pair!=null && group<=left.keys.size() && group<=right.keys.size()) {
                List<BigDecimal> before=left.keys.get(sharedOrder?group-2:group-1);
                List<BigDecimal> after=right.keys.get(group-1);
                for (int i=0;i<order.size();i++) if (!Objects.equals(before.get(i),after.get(i))) {
                    ordinal=order.get(i);
                    break;
                }
            }
            return new Difference("ORDER_CONTRACT",ordinal,group,left.count,right.count);
        }
        group=left.firstValueDifference(right,cancelled);
        if (group!=0) {
            String status=null;
            if (tolerance!=null)
                status=tolerance.compare(left,right,kinds,order,group-1,cancelled);
            int position=left.changedColumn(right,group,columns,cancelled);
            Integer column=pair==null || position<1?null:Integer.valueOf(position);
            String mismatch=position<0?"GROUP_SIZE":position==0?"ROW_ASSOCIATION":
                    left.reason(right,group,position,kinds[position-1],cancelled);
            if ("WITHIN_TOLERANCE".equals(status)) column=tolerance.column;
            return new Difference("VALUE_CONTRACT",column,
                    order.isEmpty()?null:group,left.count,right.count,status,tolerance,mismatch);
        }
        if (pair!=null) {
            // Equal driver streams need only one independent check against the source contract.
            Optional<List<List<String>>> fixture=pair.fixtureRows();
            if (fixture.isPresent()) {
                Difference mismatch=left.fixtureDifference(fixture.get(),!order.isEmpty(),cancelled);
                if (mismatch!=Difference.NONE) return mismatch;
            }
            Optional<VerifiedRead.ExpectedRows> expected=pair.expectedRows();
            if (expected.isPresent() && !left.matches(expected.get(),pair,cancelled))
                return new Difference("SET_VALUE_CONTRACT",null,null,left.count,right.count);
        }
        return Difference.NONE;
    }

    private static Difference column(String code,int index) { return new Difference(code,index,null,null,null); }

    private static int firstColumn(int left,int right) { return left==0?right:right==0?left:Math.min(left,right); }

    private static Rows readRows(ResultSet result,Cell.Kind[] kinds,List<Integer> order,int rowLimit,Budget budget,
                                 Map<Integer,VerifiedRead.TemporalColumn> temporals,
                                 Map<Integer,VerifiedRead.BinaryColumn> binaries,
                                 Map<Integer,VerifiedRead.CharacterColumn> characters,VerifiedRead pair) throws IOException,SQLException {
        int columns=kinds.length;
        Rows rows=new Rows();
        for (;;) {
            checkCancelled(budget.cancelled);
            if (!result.next()) break;
            if (rows.count>=rowLimit) throw new IOException("JDBC_RESULT_LIMIT");
            budget.consume(128+192L*columns);
            List<Cell> values=new ArrayList<>(columns);
            for (int i=1;i<=columns;i++) {
                // Snapshot mutable driver objects before another getter or next()
                // can overwrite a key already retained in the row multiset.
                Object value=snapshot(result.getObject(i),budget);
                boolean sqlNull=result.wasNull();
                String text=result.getString(i);
                if (result.wasNull()!=sqlNull || (value==null)!=sqlNull || (text==null)!=sqlNull)
                    throw new IOException("JDBC_RESULT_TYPE_REQUIRED");
                budget.consume(text==null?0:2L*text.length());
                if (text!=null) budget.textUnits+=text.length();
                VerifiedRead.TemporalColumn expected=temporals.get(i);
                Cell cell=readCell(result,i,kinds[i-1],value,text,sqlNull,budget,expected);
                if (pair!=null && !pair.columns.get(i-1).matchesValue(sqlNull,cell.decimal))
                    rows.projectionColumn=firstColumn(rows.projectionColumn,i);
                if (expected!=null && !expected.matches(cell.civil,pair!=null && pair.hasExactTemporalSet()))
                    rows.temporalColumn=firstColumn(rows.temporalColumn,i);
                VerifiedRead.BinaryColumn binary=binaries.get(i);
                if (binary!=null && !binary.matches((byte[])value)) rows.binaryColumn=firstColumn(rows.binaryColumn,i);
                VerifiedRead.CharacterColumn character=characters.get(i);
                if (character!=null && !character.matches(value,text)) rows.characterColumn=firstColumn(rows.characterColumn,i);
                values.add(cell);
            }
            rows.add(values,order);
        }
        return rows;
    }

    private static Object snapshot(Object value,Budget budget) throws IOException {
        if (value instanceof byte[]) {
            byte[] bytes=(byte[])value;
            budget.consume(bytes.length);
            return bytes.clone();
        }
        if (value instanceof java.util.Date) return ((java.util.Date)value).clone();
        return value;
    }

    private static Cell readCell(ResultSet result,int index,Cell.Kind kind,Object value,String text,boolean sqlNull,
                                 Budget budget,VerifiedRead.TemporalColumn expected) throws SQLException,IOException {
        switch (kind) {
            case TEXT:
                if (value!=null && !(value instanceof String)) throw new IOException("JDBC_RESULT_TYPE_REQUIRED");
                if (!Objects.equals(value,text)) throw new IOException("JDBC_CHARACTER_GETTER_REQUIRED");
                if (value!=null) budget.consume(2L*((String)value).length());
                return new Cell(value,text,null);
            case NUMERIC:
                BigDecimal decimal=result.getBigDecimal(index);
                if ((decimal==null)!=sqlNull || result.wasNull()!=sqlNull ||
                        decimal!=null && (decimal.precision()>1000 || Math.abs((long)decimal.scale())>1000))
                    throw new IOException("JDBC_RESULT_TYPE_REQUIRED");
                if (!sqlNull && !exactGetter(value,decimal)) throw new IOException("JDBC_NUMERIC_GETTER_REQUIRED");
                return new Cell(value,text,decimal);
            case TEMPORAL:
                return new Cell(value,text,null,readTemporal(result,index,value,expected.jdbcType));
            case BINARY:
                byte[] bytes=result.getBytes(index);
                if (result.wasNull()!=sqlNull || (bytes==null)!=sqlNull || value!=null && (!(value instanceof byte[]) || !Arrays.equals((byte[])value,bytes)))
                    throw new IOException("JDBC_BINARY_GETTER_REQUIRED");
                return new Cell(value==null?null:java.nio.ByteBuffer.wrap((byte[])value).asReadOnlyBuffer(),text,null);
            default: throw new IOException("JDBC_RESULT_TYPE_REQUIRED");
        }
    }

    private static TemporalAccessor readTemporal(ResultSet result,int index,Object value,JDBCType type)
            throws SQLException,IOException {
        switch (type) {
            case DATE:
                java.sql.Date date=result.getDate(index);
                if (nullTemporal(result,value,date)) return null;
                LocalDate objectDate=value instanceof java.sql.Date?((java.sql.Date)value).toLocalDate():
                        value instanceof LocalDate?(LocalDate)value:null;
                if (date!=null && date.toLocalDate().equals(objectDate)) return objectDate;
                break;
            case TIME:
                LocalTime exact=result.getObject(index,LocalTime.class);
                if (nullTemporal(result,value,exact)) return null;
                if (exact!=null && (exact.equals(value) || value instanceof Time &&
                        exact.withNano(0).equals(((Time)value).toLocalTime()))) return exact;
                break;
            case TIMESTAMP:
                Timestamp time=result.getTimestamp(index);
                if (nullTemporal(result,value,time)) return null;
                LocalDateTime objectTime=value instanceof Timestamp?((Timestamp)value).toLocalDateTime():
                        value instanceof LocalDateTime?(LocalDateTime)value:null;
                if (time!=null && time.toLocalDateTime().equals(objectTime)) return objectTime;
                break;
            default: break;
        }
        throw new IOException("JDBC_TEMPORAL_GETTER_REQUIRED");
    }

    private static boolean nullTemporal(ResultSet result,Object original,Object typed) throws SQLException,IOException {
        boolean sqlNull=result.wasNull();
        if (sqlNull!=(original==null) || sqlNull!=(typed==null)) throw new IOException("JDBC_TEMPORAL_GETTER_REQUIRED");
        return sqlNull;
    }

    private static final class Budget {
        private long remaining,textUnits;
        final java.util.function.BooleanSupplier cancelled;
        Budget(long remaining,java.util.function.BooleanSupplier cancelled) {
            this.remaining=remaining;
            this.cancelled=cancelled;
        }
        void consume(long bytes) throws IOException {
            remaining-=bytes;
            if (remaining<0) throw new IOException("JDBC_RESULT_LIMIT");
        }
    }
    private static boolean exactGetter(Object value,BigDecimal decimal) {
        if (value instanceof BigDecimal) return decimal.equals(value);
        if (value instanceof BigInteger) return decimal.compareTo(new BigDecimal((BigInteger)value))==0;
        if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte)
            return decimal.compareTo(BigDecimal.valueOf(((Number)value).longValue()))==0;
        return false;
    }

    /** Secondary evidence only. A tolerance can never turn a strict mismatch into a pass. */
    public static final class Tolerance {
        final int column;
        private final BigDecimal absolute;
        public Tolerance(int column,String absolute) {
            if (column<1 || absolute==null || absolute.length()>128 || !absolute.matches("[0-9]+(?:[.][0-9]+)?"))
                throw new IllegalArgumentException("INVALID_NUMERIC_TOLERANCE");
            this.column=column;
            this.absolute=new BigDecimal(absolute);
            if (this.absolute.signum()<=0) throw new IllegalArgumentException("INVALID_NUMERIC_TOLERANCE");
        }

        private String compare(Rows left,Rows right,Cell.Kind[] kinds,List<Integer> order,
                               int first,java.util.function.BooleanSupplier cancelled) throws IOException {
            if (column>kinds.length || kinds[column-1]!=Cell.Kind.NUMERIC || order.contains(column))
                return "TOLERANCE_NOT_APPLICABLE";
            boolean outside=false;
            for (int g=first;g<left.groups.size();g++) {
                checkCancelled(cancelled);
                if (g!=first && left.sameGroup(right,g,cancelled)) continue;
                Map<List<Object>,Histogram> a=partition(left.groups.get(g),cancelled);
                Map<List<Object>,Histogram> b=partition(right.groups.get(g),cancelled);
                if (a.size()!=b.size()) return "TOLERANCE_NOT_APPLICABLE";
                for (Map.Entry<List<Object>,Histogram> entry:a.entrySet()) {
                    checkCancelled(cancelled);
                    Histogram x=entry.getValue(),y=b.get(entry.getKey());
                    if (y==null || x.count!=y.count) return "TOLERANCE_NOT_APPLICABLE";
                    // A later scale, NULL or unrelated column change disqualifies the
                    // comparison even when an earlier numeric difference was too large.
                    if (!outside && !x.within(y,absolute,cancelled)) outside=true;
                }
            }
            return outside?"OUTSIDE_TOLERANCE":"WITHIN_TOLERANCE";
        }

        // Sorted pairing minimizes the largest absolute difference. Consume runs
        // directly so duplicate rows do not require one allocation per copy.
        private static final class Histogram {
            final NavigableMap<BigDecimal,Integer> runs=new TreeMap<>();
            int count;
            void add(BigDecimal value,int copies) {
                runs.merge(value,copies,Integer::sum);
                count+=copies;
            }
            boolean within(Histogram other,BigDecimal limit,java.util.function.BooleanSupplier cancelled) throws IOException {
                Iterator<Map.Entry<BigDecimal,Integer>> right=other.runs.entrySet().iterator();
                int available=0;
                BigDecimal paired=BigDecimal.ZERO;
                for (Map.Entry<BigDecimal,Integer> run:runs.entrySet()) {
                    int needed=run.getValue();
                    while (needed>0) {
                        checkCancelled(cancelled);
                        if (available==0) {
                            if (!right.hasNext()) return false;
                            Map.Entry<BigDecimal,Integer> next=right.next();
                            paired=next.getKey();
                            available=next.getValue();
                        }
                        if (run.getKey().subtract(paired).abs().compareTo(limit)>0) return false;
                        int matched=Math.min(needed,available);
                        available-=matched;
                        needed-=matched;
                    }
                }
                return available==0 && !right.hasNext();
            }
        }

        private Map<List<Object>,Histogram> partition(Map<List<Cell>,Integer> rows,
                                                       java.util.function.BooleanSupplier cancelled) throws IOException {
            Map<List<Object>,Histogram> groups=new HashMap<>();
            for (Map.Entry<List<Cell>,Integer> row:rows.entrySet()) {
                checkCancelled(cancelled);
                List<Object> key=new ArrayList<>(row.getKey());
                Cell cell=row.getKey().get(column-1);
                // Only canonical decimal representations participate. NULL and alternate display forms stay exact.
                BigDecimal value=cell.decimal;
                if (value!=null && value.toPlainString().equals(cell.text)) {
                    key.set(column-1,cell.value.getClass());
                    key.add(value.scale());
                } else value=BigDecimal.ZERO;
                groups.computeIfAbsent(key,k->new Histogram()).add(value,row.getValue());
            }
            return groups;
        }
    }

    private static final class Rows {
        int count;
        int temporalColumn,binaryColumn,characterColumn,projectionColumn;
        final List<List<BigDecimal>> keys=new ArrayList<>();
        final List<Map<List<Cell>,Integer>> groups=new ArrayList<>();
        // A tie group has no row pairing. Attribute a mismatch to a verified output
        // ordinal only when that column's own bag differs, including multiplicity.
        // Compare distributions within one tie group. Row pairing by iteration
        // order would invent causes when duplicates have been reordered.
        String reason(Rows other,int group,int column,Cell.Kind kind,
                      java.util.function.BooleanSupplier cancelled) throws IOException {
            Map<Integer,Integer> scales=new HashMap<>();
            int nullDelta=0;
            for (int side=0;side<2;side++) {
                int sign=side==0?1:-1;
                Map<List<Cell>,Integer> rows=(side==0?this:other).groups.get(group-1);
                for (Map.Entry<List<Cell>,Integer> entry:rows.entrySet()) {
                    checkCancelled(cancelled);
                    Cell cell=entry.getKey().get(column-1);
                    if (cell.value==null) nullDelta+=sign*entry.getValue();
                    else if (cell.decimal!=null) scales.merge(cell.decimal.scale(),sign*entry.getValue(),Integer::sum);
                }
            }
            if (nullDelta!=0) return "NULL_COUNT";
            for (int n:scales.values()) if (n!=0) return "DECIMAL_SCALE";
            return kind.name()+"_VALUE";
        }

        int changedColumn(Rows other,int group,int width,java.util.function.BooleanSupplier cancelled) throws IOException {
            if (group<1 || group>groups.size() || group>other.groups.size()) return -1;
            Map<List<Cell>,Integer> a=groups.get(group-1),b=other.groups.get(group-1);
            if (a.values().stream().mapToInt(Integer::intValue).sum()!=b.values().stream().mapToInt(Integer::intValue).sum())
                return -1;
            return changedColumn(a,b,width,new HashMap<>(),cancelled);
        }

        private static <T> int changedColumn(Map<List<T>,Integer> a,Map<List<T>,Integer> b,int width,
                                              Map<T,Integer> delta,java.util.function.BooleanSupplier cancelled)
                throws IOException {
            for (int i=0;i<width;i++) {
                checkCancelled(cancelled);
                for (int side=0;side<2;side++) {
                    int visited=0;
                    for (Map.Entry<List<T>,Integer> entry:(side==0?a:b).entrySet()) {
                        if ((++visited&255)==0) checkCancelled(cancelled);
                        T value=entry.getKey().get(i);
                        int count=entry.getValue();
                        if (delta.merge(value,side==0?count:-count,Integer::sum)==0) delta.remove(value);
                    }
                }
                if (!delta.isEmpty()) return i+1;
            }
            return 0;
        }

        Difference fixtureDifference(List<List<String>> expected,boolean ordered,
                                     java.util.function.BooleanSupplier cancelled) throws IOException {
            if (expected.size()!=count) return new Difference("FIXTURE_VALUE_CONTRACT",null,null,count,count);
            int at=0;
            for (int index=0;index<groups.size();index++) {
                checkCancelled(cancelled);
                Map<List<String>,Integer> delta=new HashMap<>();
                int size=0;
                for (Map.Entry<List<Cell>,Integer> entry:groups.get(index).entrySet()) {
                    checkCancelled(cancelled);
                    List<String> text=new ArrayList<>(entry.getKey().size());
                    for (Cell cell:entry.getKey()) text.add(cell.text);
                    delta.merge(text,entry.getValue(),Integer::sum);
                    size+=entry.getValue();
                }
                for (int i=0;i<size;i++) {
                    if ((i&255)==0) checkCancelled(cancelled);
                    List<String> row=expected.get(at++);
                    if (delta.merge(row,-1,Integer::sum)==0) delta.remove(row);
                }
                if (delta.isEmpty()) continue;
                // Only unmatched copies contribute. Never pair rows within a tie by fetch order.
                int width=delta.keySet().iterator().next().size();
                Map<String,Integer> values=new HashMap<>();
                int position=changedColumn(delta,Collections.emptyMap(),width,values,cancelled);
                if (position!=0) return new Difference("FIXTURE_VALUE_CONTRACT",position,
                        ordered?index+1:null,count,count,null,null,values.containsKey(null)?"NULL_COUNT":"DISPLAY");
                return new Difference("FIXTURE_VALUE_CONTRACT",null,ordered?index+1:null,
                        count,count,null,null,"ROW_ASSOCIATION");
            }
            return Difference.NONE;
        }

        int firstOrderDifference(Rows right,java.util.function.BooleanSupplier cancelled) throws IOException {
            int common=Math.min(keys.size(),right.keys.size());
            for (int i=0;i<common;i++) {
                if ((i&255)==0) checkCancelled(cancelled);
                if (!keys.get(i).equals(right.keys.get(i))) return i+1;
            }
            return keys.size()==right.keys.size()?0:common+1;
        }

        int firstValueDifference(Rows right,java.util.function.BooleanSupplier cancelled) throws IOException {
            for (int i=0;i<groups.size();i++) if (!sameGroup(right,i,cancelled)) return i+1;
            return 0;
        }

        // An unordered result is one potentially large group. Avoid a single
        // uninterruptible Map.equals traversal and retain exact multiplicities.
        boolean sameGroup(Rows right,int index,java.util.function.BooleanSupplier cancelled) throws IOException {
            Map<List<Cell>,Integer> a=groups.get(index),b=right.groups.get(index);
            if (a.size()!=b.size()) return false;
            int visited=0;
            for (Map.Entry<List<Cell>,Integer> row:a.entrySet()) {
                if ((visited++&255)==0) checkCancelled(cancelled);
                if (!row.getValue().equals(b.get(row.getKey()))) return false;
            }
            return true;
        }

        boolean matches(VerifiedRead.ExpectedRows expected,VerifiedRead pair,
                        java.util.function.BooleanSupplier cancelled) throws IOException {
            for (Map<List<Cell>,Integer> group:groups) {
                for (Map.Entry<List<Cell>,Integer> row:group.entrySet()) {
                    checkCancelled(cancelled);
                    List<BigDecimal> values=new ArrayList<>(row.getKey().size());
                    for (Cell cell:row.getKey()) {
                        int ordinal=values.size()+1;
                        VerifiedRead.CharacterColumn character=pair.characters.get(ordinal);
                        VerifiedRead.BinaryColumn binary=pair.binaries.get(ordinal);
                        if (binary!=null) {
                            if (cell.value!=null && !(cell.value instanceof java.nio.ByteBuffer)) return false;
                            values.add(binary.identity((java.nio.ByteBuffer)cell.value));
                        } else values.add(character==null?cell.orderValue():character.identity(cell.text));
                    }
                    if (!expected.consume(values,row.getValue())) return false;
                }
            }
            return expected.complete();
        }
        void add(List<Cell> values,List<Integer> order) {
            List<BigDecimal> key=new ArrayList<>(order.size());
            // Comparison keys identify ties only. Rows retain the original objects, scale and getter text.
            for (int i:order) {
                BigDecimal number=values.get(i-1).orderValue();
                key.add(number==null?null:number.stripTrailingZeros());
            }
            if (keys.isEmpty() || !keys.get(keys.size()-1).equals(key)) {
                keys.add(key); groups.add(new HashMap<>());
            }
            groups.get(groups.size()-1).merge(values,1,Integer::sum);
            count++;
        }
    }
    private static final class Cell {
        enum Kind { NUMERIC, TEXT, TEMPORAL, BINARY }
        final Object value;
        final String text;
        final BigDecimal decimal;
        final TemporalAccessor civil;
        BigDecimal orderValue() { return civil==null?decimal:VerifiedRead.civilKey(civil); }
        Cell(Object value,String text,BigDecimal decimal) { this(value,text,decimal,null); }
        Cell(Object value,String text,BigDecimal decimal,TemporalAccessor civil) {
            this.value=value; this.text=text; this.decimal=decimal; this.civil=civil;
        }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Cell)) return false;
            Cell cell=(Cell)other;
            return Objects.equals(value,cell.value) && Objects.equals(text,cell.text) &&
                    Objects.equals(decimal,cell.decimal) && Objects.equals(civil,cell.civil);
        }
        @Override public int hashCode() { return Objects.hash(value,text,decimal,civil); }
    }
    private void checkVersion(String side,DialectProfile required) throws IOException {
        String issue=required.environmentIssue(environment.get(side+"Product"),environment.get(side+"Version"),
                Integer.valueOf(environment.get(side+"Major")),Integer.valueOf(environment.get(side+"Minor")));
        if (!issue.isEmpty()) throw new IOException(issue);
    }

    public void close() throws IOException {
        try (ReadConnection first=source; ReadConnection second=target) {
            // Close in reverse acquisition order and retain both failures.
        }
    }
}
