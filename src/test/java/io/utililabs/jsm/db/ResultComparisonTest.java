package io.utililabs.jsm.db;

import io.utililabs.jsm.api.Limits;
import io.utililabs.jsm.sql.*;
import java.io.IOException;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Types;
import java.util.*;
import javax.sql.rowset.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class ResultComparisonTest {
    @Test public void standardStringsEvidenceRequiresAnActualServerBoolean() {
        for (String on:java.util.Arrays.asList("ON","true","1")) {
            assertTrue(ResultComparison.samePgEscape(on,"on"));
            assertFalse(ResultComparison.samePgEscape(on,"off"));
        }
        for (String off:java.util.Arrays.asList("off","FALSE","0")) {
            assertTrue(ResultComparison.samePgEscape(off,"off"));
            assertFalse(ResultComparison.samePgEscape(off,"on"));
        }
        assertFalse(ResultComparison.samePgEscape("unknown","unknown"));
        assertFalse(ResultComparison.samePgEscape("ON",null));
    }

    @Test public void sessionModesRequireEveryFlag() {
        assertTrue(ResultComparison.sameSqlModes("",""));
        assertFalse(ResultComparison.sameSqlModes("",null));
        assertFalse(ResultComparison.sameSqlModes(""," "));
        assertFalse(ResultComparison.sameSqlModes("","ANSI"));
        String expected="ignore_space, NO_UNSIGNED_SUBTRACTION";
        assertTrue(ResultComparison.sameSqlModes(expected,"NO_UNSIGNED_SUBTRACTION,IGNORE_SPACE"));
        for (String actual:java.util.Arrays.asList("IGNORE_SPACE","IGNORE_SPACE,IGNORE_SPACE",
                "NO_UNSIGNED_SUBTRACTION,IGNORE_SPACE,ANSI",",IGNORE_SPACE","ANSI,NO_UNSIGNED_SUBTRACTION"))
            assertFalse(ResultComparison.sameSqlModes(expected,actual));
    }

    @Test public void connectionSetupRetainsFailureAndCleansUpBothResources() throws Exception {
        List<String> closed=new ArrayList<>();
        IOException original=new IOException("JDBC_METADATA_FAILED");
        IOException failure=assertThrows(IOException.class,()->{
            try (ReadConnection.Pending resources=new ReadConnection.Pending()) {
                resources.first((AutoCloseable)()->{ closed.add("source"); throw new IOException("private payload"); });
                resources.second((AutoCloseable)()->{ closed.add("target"); throw new java.sql.SQLException("private payload"); });
                throw original;
            }
        });
        assertSame(original,failure);
        assertEquals(Arrays.asList("target","source"),closed);
        assertEquals(1,failure.getSuppressed().length);
        assertEquals("JDBC_CLOSE_FAILED",failure.getSuppressed()[0].getMessage());
        assertNull(failure.getSuppressed()[0].getCause());
        try (ReadConnection.Pending resources=new ReadConnection.Pending()) {
            resources.first((AutoCloseable)()->closed.add("transferred"));
            resources.release();
        }
        assertEquals(2,closed.size());
    }

    @Test public void fixtureDdlRejectsDifferentScopeAndForgedDefinitionsBeforeWriting() throws Exception {
        DialectProfile server=new DialectProfile(Dialect.SQLSERVER,"2022");
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        String sql="CREATE TABLE t (id INT NOT NULL, n INT NOT NULL, PRIMARY KEY(id))";
        SqlPlan plan=new SqlEngine().plan(sql,server,pg);
        assertTrue(plan.diagnostic,plan.diagnostic.isEmpty());
        Limits limits=Limits.builder().build();
        VerifiedDefinition ddl=VerifiedDefinition.admit(sql,plan.candidate,plan.edits,server,pg,limits);
        assertEquals("t",ddl.table);
        assertThrows(SqlProblem.class,()->VerifiedDefinition.admit(sql,plan.candidate.replace("PRIMARY KEY(id)","PRIMARY KEY(n)"),
                plan.edits,server,pg,limits));
        for (String invalid:Arrays.asList("CREATE TABLE t AS SELECT 7 AS n","DROP TABLE t",
                "CREATE TABLE other.t (id INT NOT NULL)","CREATE TABLE t (id INT DEFAULT 1 NOT NULL)"))
            assertThrows(SqlProblem.class,()->VerifiedDefinition.admit(invalid,invalid,Collections.emptyList(),server,pg,limits));
        String scope="jsmfx1234567890abcdef";
        for (String[] fixture:Arrays.asList(new String[]{"shared",scope},new String[]{scope,"public"},
                new String[]{"shared","public"},new String[]{scope,scope})) {
            java.sql.DatabaseMetaData meta=stub(java.sql.DatabaseMetaData.class,(proxy,method,args)->{
                switch (method.getName()) {
                    case "getUserName": return fixture[0];
                    case "getSearchStringEscape": return "\\";
                    case "getTables": return rows("1:1.00");
                    default: throw new AssertionError(method.getName());
                }
            });
            java.sql.Connection db=stub(java.sql.Connection.class,(proxy,method,args)->{
                switch (method.getName()) {
                    case "getMetaData": return meta;
                    case "getAutoCommit": return true;
                    case "getCatalog": return "fixture";
                    case "getSchema": return fixture[1];
                    default: throw new AssertionError(method.getName());
                }
            });
            IOException error=assertThrows(IOException.class,()->ResultComparison.FixtureScope.inspect(db,Dialect.POSTGRESQL,scope,"t"));
            assertEquals(fixture[0].equals(scope) && fixture[1].equals(scope)?"JDBC_FIXTURE_TABLE_EXISTS":
                    "JDBC_FIXTURE_ISOLATION_REQUIRED",error.getMessage());
        }
    }

    @Test public void insertFixtureMustRollbackOnMismatchAndNeverCommitOnRollbackFailure() throws Exception {
        DialectProfile server=new DialectProfile(Dialect.SQLSERVER,"2022");
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        String sql="CREATE TABLE t (id INT NOT NULL, n INT NOT NULL, PRIMARY KEY(id))";
        SqlPlan plan=new SqlEngine().plan(sql,server,pg);
        Limits limits=Limits.builder().build();
        VerifiedDefinition ddl=VerifiedDefinition.admit(sql,plan.candidate,plan.edits,server,pg,limits);
        String insert="INSERT INTO t (id,n) VALUES (CAST(7 AS INT),CAST(8 AS INT))";
        VerifiedDefinition.Insert probe=ddl.admitInsert(insert,insert,Collections.emptyList(),limits);
        assertThrows(SqlProblem.class,()->ddl.admitInsert(insert,insert.replace("8 AS","9 AS"),Collections.emptyList(),limits));
        String scope="jsmfx1234567890abcdef";
        for (String mode:Arrays.asList("match","wrong-value","rollback-failure","cancel","remaining","auto-commit")) {
            List<String> calls=new ArrayList<>();
            java.sql.DatabaseMetaData meta=stub(java.sql.DatabaseMetaData.class,(proxy,method,args)->{
                switch (method.getName()) {
                    case "getUserName": return scope;
                    case "getSearchStringEscape": return "\\";
                    case "getTables": return rows("");
                    default: throw new AssertionError(method.getName());
                }
            });
            java.sql.Statement stmt=stub(java.sql.Statement.class,(proxy,method,args)->{
                switch (method.getName()) {
                    case "executeUpdate": assertEquals(insert,args[0]); calls.add("insert"); return 1;
                    case "executeQuery":
                        if (!calls.contains("insert")) return rows("");
                        if (calls.contains("rollback")) return rows(mode.equals("remaining")?"7:8":"");
                        return rows(mode.equals("wrong-value")?"7:9":"7:8");
                    case "setQueryTimeout": case "setMaxRows": case "close": return null;
                    default: throw new AssertionError(method.getName());
                }
            });
            java.sql.Connection db=stub(java.sql.Connection.class,(proxy,method,args)->{
                switch (method.getName()) {
                    case "getMetaData": return meta;
                    case "getAutoCommit": return mode.equals("auto-commit") || !calls.contains("auto-false") || calls.contains("auto-true");
                    case "isReadOnly": return false;
                    case "setAutoCommit": calls.add("auto-"+args[0]); return null;
                    case "setReadOnly": return null;
                    case "getCatalog": return "fixture";
                    case "getSchema": return scope;
                    case "createStatement": return stmt;
                    case "rollback":
                        calls.add("rollback");
                        if (mode.equals("rollback-failure")) throw new java.sql.SQLException();
                        return null;
                    default: throw new AssertionError(method.getName());
                }
            });
            ResultComparison.FixtureScope fixture=ResultComparison.FixtureScope.inspect(db,Dialect.SQLSERVER,scope,"t");
            if (mode.equals("rollback-failure")) {
                IOException ex=assertThrows(IOException.class,()->fixture.verifyInsert(probe,true,2,()->false));
                assertEquals("JDBC_FIXTURE_ROLLBACK_FAILED",ex.getMessage());
                assertFalse(calls.contains("auto-true"));
            } else if (mode.equals("auto-commit")) {
                IOException ex=assertThrows(IOException.class,()->fixture.verifyInsert(probe,true,2,()->false));
                assertEquals("JDBC_FIXTURE_TRANSACTION_REQUIRED",ex.getMessage());
                assertFalse(calls.contains("insert"));
            } else if (mode.equals("cancel")) {
                assertThrows(java.sql.SQLException.class,()->fixture.verifyInsert(probe,true,2,()->calls.contains("insert")));
            } else {
                String expected=mode.equals("match")?"":mode.equals("remaining")?"SOURCE_ROLLBACK_ROWS_REMAIN":"SOURCE_INSERT_VALUES_CHANGED";
                assertEquals(expected,fixture.verifyInsert(probe,true,2,()->false));
                assertEquals(Arrays.asList("auto-false","insert","rollback","auto-true"),calls);
            }
            assertEquals(1,Collections.frequency(calls,"rollback"));
        }
    }

    private static <T> T stub(Class<T> type,java.lang.reflect.InvocationHandler calls) {
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},calls));
    }

    @Test public void sessionConstraintsRequireLiveEvidenceAndNeverBecomeSql() throws Exception {
        List<String> queries=new ArrayList<>();
        java.sql.Connection connection=stub(java.sql.Connection.class,(db,method,args)->{
            assertEquals("createStatement",method.getName());
            return stub(java.sql.Statement.class,(statement,call,input)->{
                if (!call.getName().equals("executeQuery")) return null;
                queries.add((String)input[0]);
                Iterator<String> rows=Collections.singletonList("UTC").iterator();
                return stub(ResultSet.class,(rs,get,fields)->{
                    switch (get.getName()) {
                        case "next": return rows.hasNext();
                        case "getString": return rows.next();
                        case "wasNull": return false;
                        default: return null;
                    }
                });
            });
        });
        Map<String,String> session=new HashMap<>();
        session.put("timezone","UTC");
        DialectProfile pg=profile(Dialect.POSTGRESQL,session);
        session.put("timezone","private payload");
        ResultComparison.requireSession(connection,pg,1);
        DialectProfile changed=profile(Dialect.POSTGRESQL,session);
        assertNotEquals(pg.sessionHash,changed.sessionHash);
        assertFalse(new com.google.gson.Gson().toJson(changed).contains("private payload"));
        assertEquals("JDBC_SESSION_ATTRIBUTE_MISMATCH",assertThrows(IOException.class,()->
                ResultComparison.requireSession(connection,changed,1)).getMessage());
        assertEquals("JDBC_SESSION_ATTRIBUTE_UNCONFIRMED",assertThrows(IOException.class,()->
                ResultComparison.requireSession(connection,profile(Dialect.TIBERO,session),1)).getMessage());
        assertEquals(Arrays.asList("SHOW TimeZone","SHOW TimeZone"),queries);
        assertThrows(IllegalArgumentException.class,()->profile(Dialect.POSTGRESQL,Collections.singletonMap("password","secret")));
    }

    private static DialectProfile profile(Dialect db,Map<String,String> session) {
        return new DialectProfile(db,null,null,false,DialectProfile.TextWidth.UNCONFIRMED,null,
                DialectProfile.Backslash.UNKNOWN,session);
    }

    @Test public void sessionModeNeedsExactEvidence() {
        for (Dialect db:java.util.Arrays.asList(Dialect.MYSQL,Dialect.MARIADB,Dialect.POSTGRESQL)) {
            DialectProfile p=new DialectProfile(db,null,null,false,DialectProfile.TextWidth.UNCONFIRMED,null,
                    DialectProfile.Backslash.LITERAL);
            assertTrue(ResultComparison.matchesBackslash(p,db==Dialect.POSTGRESQL?"on":"ANSI_QUOTES,NO_BACKSLASH_ESCAPES"));
            assertFalse(ResultComparison.matchesBackslash(p,db==Dialect.POSTGRESQL?"off":"NOT_NO_BACKSLASH_ESCAPES"));
            assertFalse(ResultComparison.matchesBackslash(p,"NO_BACKSLASH_ESCAPES,"));
        }
    }
    @Test public void comparesBinaryBytesWithoutDiscardingGetterText() throws Exception {
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        DialectProfile server=new DialectProfile(Dialect.SQLSERVER,"2022");
        VerifiedRead input=VerifiedRead.prepare("SELECT pg_catalog.decode('00abff', 'hex') AS payload",pg,server);
        byte[] data={0,(byte)0xab,(byte)0xff};
        try (ResultSet source=binary(data,"00abff"); ResultSet same=binary(data,"00abff");
             ResultSet truncated=binary(new byte[]{0,(byte)0xab},"00ab");
             ResultSet differentGetter=binary(data,"0x00abff")) {
            assertEquals("",ResultComparison.compareRows(source,same,input.orderColumns,1,16384,input.temporals,input.binaries));
            source.beforeFirst();
            assertEquals("BINARY_VALUE_CONTRACT",ResultComparison.compareRows(
                    source,truncated,input.orderColumns,1,16384,input.temporals,input.binaries));
            source.beforeFirst();
            assertEquals("VALUE_CONTRACT",ResultComparison.compareRows(
                    source,differentGetter,input.orderColumns,1,16384,input.temporals,input.binaries));
        }
    }

    private static ResultSet binary(byte[] value,String text) throws Exception {
        CachedRowSet rows=RowSetProvider.newFactory().createCachedRowSet();
        RowSetMetaDataImpl metadata=new RowSetMetaDataImpl();
        metadata.setColumnCount(1);
        metadata.setColumnName(1,"payload");
        metadata.setColumnLabel(1,"payload");
        metadata.setColumnType(1,Types.VARBINARY);
        metadata.setPrecision(1,3);
        rows.setMetaData(metadata);
        rows.moveToInsertRow();
        rows.updateBytes(1,value);
        rows.insertRow();
        rows.moveToCurrentRow();
        rows.beforeFirst();
        return (ResultSet)java.lang.reflect.Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},(proxy,method,args)->{
                    if (method.getName().equals("getString")) return text;
                    try { return method.invoke(rows,args); }
                    catch (java.lang.reflect.InvocationTargetException ex) { throw ex.getCause(); }
                });
    }

    @Test public void temporalOrderAndCopiesRejectIdenticalDriverDrift() throws Exception {
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        DialectProfile server=new DialectProfile(Dialect.SQLSERVER,"2022");
        String before="1969-12-31 23:59:59.999999",after="1970-01-01 00:00:00.000001";
        String first="SELECT CAST(TIMESTAMP '"+before+"' AS TIMESTAMP(6)) AS seen";
        String second=first.replace(before,after);
        VerifiedRead pair=VerifiedRead.prepare(second+" UNION ALL "+first+" UNION ALL "+first+" ORDER BY 1",pg,server);
        for (String[] values:Arrays.asList(new String[]{"",before,before,after},
                new String[]{"ORDER_CONTRACT",after,before,before},new String[]{"SET_VALUE_CONTRACT",before,after,after})) {
            try (CachedRowSet left=timestamp(6,values[1]); CachedRowSet right=timestamp(6,values[1])) {
                for (CachedRowSet rows:Arrays.asList(left,right)) {
                    for (int i=2;i<values.length;i++) {
                        rows.last();
                        rows.moveToInsertRow();
                        rows.updateTimestamp(1,Timestamp.valueOf(values[i]));
                        rows.insertRow();
                        rows.moveToCurrentRow();
                    }
                    rows.beforeFirst();
                }
                assertEquals(values[0],ResultComparison.compareDetailed(left,right,pair,65536).code);
            }
        }
    }

    @Test public void derivedTimeEvidenceKeepsPrecisionAndSetMembershipSeparate() throws Exception {
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        DialectProfile server=new DialectProfile(Dialect.SQLSERVER,"2022");
        String row="SELECT CAST(TIME '01:02:03.004' AS TIME(3)) AS t";
        String query="SELECT d.t AS t FROM ("+row+" UNION ALL "+row.replace(".004",".007")+") d";
        VerifiedRead read=VerifiedRead.prepare(query,pg,server);
        VerifiedRead.TemporalColumn column=read.temporals.get(1);
        assertFalse(read.hasExactTemporalSet());
        java.time.LocalTime first=java.time.LocalTime.parse("01:02:03.004");
        assertTrue(column.matches(first,false));
        VerifiedRead.ExpectedRows expected=read.expectedRows().get();
        assertFalse(expected.consume(Collections.singletonList(VerifiedRead.civilKey(first.plusNanos(1000000))),1));
        assertTrue(expected.consume(Collections.singletonList(VerifiedRead.civilKey(first)),1));
        assertFalse(expected.consume(Collections.singletonList(VerifiedRead.civilKey(first)),1));
        assertTrue(expected.consume(Collections.singletonList(VerifiedRead.civilKey(first.plusNanos(3000000))),1));
        assertTrue(expected.complete());
        assertTrue(column.matches(first.plusNanos(3000000),false));
        assertFalse(column.matches(first.plusNanos(1),false));
        assertFalse(column.matches(first.minusNanos(1000000),false));
        assertFalse(column.matches(null,false));
        VerifiedRead set=VerifiedRead.prepare(row+" UNION ALL "+row.replace(".004",".007"),pg,server);
        assertTrue(set.hasExactTemporalSet());
        assertFalse(set.temporals.get(1).matches(first.plusNanos(1),true));
    }

    @Test public void comparesTimestampValuesAndDeclaredScale() throws Exception {
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        DialectProfile sqlserver=new DialectProfile(Dialect.SQLSERVER,"2022");
        VerifiedRead verified=VerifiedRead.prepare(
                "SELECT CAST(TIMESTAMP '2024-02-29 07:08:09.120001' AS TIMESTAMP(6)) AS seen",pg,sqlserver);
        assertEquals(6,verified.temporals.get(1).scale);
        try (CachedRowSet original=timestamp(6,"2024-02-29 07:08:09.120001");
             CachedRowSet same=timestamp(6,"2024-02-29 07:08:09.120001");
             CachedRowSet rounded=timestamp(6,"2024-02-29 07:08:09.120000");
             CachedRowSet wrongScale=timestamp(5,"2024-02-29 07:08:09.120001")) {
            assertEquals("",ResultComparison.compareRows(original,same,verified.orderColumns,1,16384,verified.temporals));
            original.beforeFirst();
            assertEquals("TEMPORAL_VALUE_CONTRACT",
                    ResultComparison.compareRows(original,rounded,verified.orderColumns,1,16384,verified.temporals));
            original.beforeFirst();
            assertEquals("TEMPORAL_COLUMN_CONTRACT",
                    ResultComparison.compareRows(original,wrongScale,verified.orderColumns,1,16384,verified.temporals));
        }
    }

    private static CachedRowSet timestamp(int precision,String value) throws Exception {
        CachedRowSet result=RowSetProvider.newFactory().createCachedRowSet();
        RowSetMetaDataImpl metadata=new RowSetMetaDataImpl();
        metadata.setColumnCount(1);
        metadata.setColumnName(1,"seen");
        metadata.setColumnLabel(1,"seen");
        metadata.setColumnType(1,Types.TIMESTAMP);
        metadata.setScale(1,precision);
        result.setMetaData(metadata);
        result.moveToInsertRow();
        if (value==null) result.updateNull(1);
        else result.updateTimestamp(1,Timestamp.valueOf(value));
        result.insertRow();
        result.moveToCurrentRow();
        result.beforeFirst();
        return result;
    }

    @Test public void getterNullFlagsMustAgreeEvenForNullTimestamps() throws Exception {
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16"),server=new DialectProfile(Dialect.SQLSERVER,"2022");
        VerifiedRead pair=VerifiedRead.prepare("SELECT CAST(NULL AS TIMESTAMP(6)) AS seen",pg,server);
        for (String getter:Arrays.asList("getTimestamp","getString")) {
            try (CachedRowSet original=timestamp(6,null); CachedRowSet other=timestamp(6,null)) {
                boolean[] wrong={false};
                ResultSet driver=(ResultSet)java.lang.reflect.Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                        new Class<?>[]{ResultSet.class},(proxy,method,args)->{
                            if (method.getName().equals("wasNull") && wrong[0]) return false;
                            wrong[0]=method.getName().equals(getter);
                            try { return method.invoke(original,args); }
                            catch (java.lang.reflect.InvocationTargetException ex) { throw ex.getCause(); }
                        });
                IOException issue=assertThrows(IOException.class,()->ResultComparison.compareDetailed(driver,other,pair,16384));
                assertEquals(getter.equals("getTimestamp")?"JDBC_TEMPORAL_GETTER_REQUIRED":"JDBC_RESULT_TYPE_REQUIRED",issue.getMessage());
            }
        }
    }

    @Test public void literalTextSetsPreserveDistinctSpellingsNullsAndCopies() throws Exception {
        DialectProfile.TextWidth width=DialectProfile.TextWidth.UTF8_CODE_POINTS;
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0",null,false,width);
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16",null,false,width);
        String arm="SELECT CAST('007 ' AS CHAR(4)) AS display";
        String sql=arm+" UNION ALL "+arm.replace("'007 '","NULL")+" UNION ALL "+arm.replace("'007 '","'007'");
        VerifiedRead pair=VerifiedRead.prepare(sql,mysql,pg);
        for (String[] values:Arrays.asList(new String[]{"","007","007 ",null},
                new String[]{"SET_VALUE_CONTRACT","007","007",null},
                new String[]{"CHARACTER_VALUE_CONTRACT","7","007 ",null})) {
            try (CachedRowSet left=character(values[1]); CachedRowSet right=character(values[1])) {
                for (CachedRowSet rows:Arrays.asList(left,right)) {
                    for (int i=2;i<values.length;i++) {
                        rows.moveToInsertRow();
                        if (values[i]==null) rows.updateNull(1); else rows.updateString(1,values[i]);
                        rows.insertRow(); rows.moveToCurrentRow();
                    }
                    rows.beforeFirst();
                }
                assertEquals(values[0],ResultComparison.compareDetailed(left,right,pair,65536).code);
            }
        }
    }

    @Test public void identicalDriverTrimmingCannotConcealLostPadding() throws Exception {
        try (CachedRowSet original=character("007 "); CachedRowSet revised=character("007 ")) {
            ResultSet altered=stub(ResultSet.class,(proxy,method,args)->{
                Object actual=method.invoke(original,args);
                return method.getName().equals("getString")?((String)actual).trim():actual;
            });
            assertEquals("JDBC_CHARACTER_GETTER_REQUIRED",assertThrows(java.io.IOException.class,
                    ()->ResultComparison.compareRows(altered,revised,Collections.emptyList(),1,16384)).getMessage());
        }
    }

    @Test public void preservesCharacterGetterSpaces() throws Exception {
        try (CachedRowSet original=character("007 "); CachedRowSet same=character("007 ");
             CachedRowSet shortened=character("007")) {
            assertEquals("",ResultComparison.compareRows(original,same,Collections.emptyList(),1,16384));
            original.beforeFirst();
            assertEquals("VALUE_CONTRACT",ResultComparison.compareRows(original,shortened,Collections.emptyList(),1,16384));
        }
    }

    private static CachedRowSet character(String value) throws Exception {
        return character(value,Types.VARCHAR,4);
    }

    @Test public void comparesFixedWidthAndPaddingAgainstTheSourceContract() throws Exception {
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        DialectProfile server=new DialectProfile(Dialect.SQLSERVER,"2022");
        VerifiedRead input=VerifiedRead.prepare("SELECT CAST('007 ' AS CHARACTER(6)) AS display",pg,server);
        try (CachedRowSet correct=character("007   ",Types.CHAR,6); CachedRowSet same=character("007   ",Types.CHAR,6);
             CachedRowSet shortSource=character("007",Types.CHAR,6); CachedRowSet shortTarget=character("007",Types.CHAR,6);
             CachedRowSet wrongType=character("007   ",Types.VARCHAR,6)) {
            assertEquals("",ResultComparison.compareRows(correct,same,input.orderColumns,1,16384,input.temporals,input.binaries,input.characters));
            assertEquals("CHARACTER_VALUE_CONTRACT",ResultComparison.compareRows(shortSource,shortTarget,
                    input.orderColumns,1,16384,input.temporals,input.binaries,input.characters));
            correct.beforeFirst();
            assertEquals("COLUMN_CONTRACT",ResultComparison.compareRows(correct,wrongType,
                    input.orderColumns,1,16384,input.temporals,input.binaries,input.characters));
        }
    }

    private static CachedRowSet character(String value,int jdbcType,int precision) throws Exception {
        CachedRowSet result=RowSetProvider.newFactory().createCachedRowSet();
        RowSetMetaDataImpl metadata=new RowSetMetaDataImpl();
        metadata.setColumnCount(1);
        metadata.setColumnName(1,"display");
        metadata.setColumnLabel(1,"display");
        metadata.setColumnType(1,jdbcType);
        metadata.setPrecision(1,precision);
        result.setMetaData(metadata);
        result.moveToInsertRow();
        result.updateString(1,value);
        result.insertRow();
        result.moveToCurrentRow();
        result.beforeFirst();
        return result;
    }

    @Test public void closedQueriesAndJdbcRowsKeepDuplicateAndOrderContracts() throws Exception {
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        DialectProfile sqlserver=new DialectProfile(Dialect.SQLSERVER,"2022");
        String sql="WITH q AS (SELECT CAST(1 AS NUMERIC(3,0)) AS n UNION ALL SELECT CAST(1 AS NUMERIC(3,0)) AS n) "+
                "SELECT q.n FROM q ORDER BY 1";
        VerifiedRead verified=VerifiedRead.prepare(sql,pg,sqlserver);
        assertEquals(2,verified.maxRows);
        assertEquals(Collections.singletonList(1),verified.orderColumns);
        assertEquals("JDBC_RESULT_LIMIT",assertThrows(SqlProblem.class,()->VerifiedRead.prepare(
                sql,pg,sqlserver,Limits.builder().build(),1)).getMessage());
        assertThrows(SqlProblem.class,()->VerifiedRead.prepare("SELECT pg_catalog.pg_sleep(1) AS x",pg,sqlserver));

        List<Integer> ordered=verified.orderColumns;
        assertEquals("",compare(ordered,4,"1:2.00 1:3.00 1:2.00 2:4.00","1:3.00 1:2.00 1:2.00 2:4.00"));
        assertEquals("ORDER_CONTRACT",compare(ordered,4,"1:2.00 2:4.00","2:4.00 1:2.00"));
        assertEquals("",compare(Collections.emptyList(),4,"1:2.00 2:4.00","2:4.00 1:2.00"));
        assertEquals("VALUE_CONTRACT",compare(ordered,4,"1:2.00 1:3.00 1:2.00","1:3.00 1:3.00 1:2.00"));
        assertEquals("VALUE_CONTRACT",compare(ordered,4,"1:2.00","1:2.0"));
        assertEquals("ROW_COUNT",compare(ordered,4,"","1:NULL"));
        assertEquals("",compare(ordered,4,"1:NULL","1:NULL"));
        assertEquals("",compare(ordered,4,"",""));
        assertEquals("JDBC_RESULT_LIMIT",assertThrows(IOException.class,
                ()->compare(ordered,1,"1:2.00 1:2.00","1:2.00 1:2.00")).getMessage());
    }

    @Test public void pinnedSessionTimeCrossesMidnightAndRetainsFraction() throws Exception {
        Map<String,String> zone=Collections.singletonMap("timezone","+05:45");
        DialectProfile a=new DialectProfile(Dialect.MYSQL,"8.0.36",null,true,DialectProfile.TextWidth.UNCONFIRMED,
                null,DialectProfile.Backslash.UNKNOWN,zone);
        DialectProfile b=new DialectProfile(Dialect.MARIADB,"10.11",null,true,DialectProfile.TextWidth.UNCONFIRMED,
                null,DialectProfile.Backslash.UNKNOWN,zone);
        String sql="SELECT NOW(6) AS seen";
        java.time.LocalDateTime fixed=java.time.LocalDateTime.parse("2024-02-29T23:45:01.120001");
        VerifiedRead pair=VerifiedRead.admitAt(sql,sql,Collections.emptyList(),a,b,Limits.builder().build(),fixed);
        for (String time:Arrays.asList("2024-03-01 05:30:01.120001","2024-02-29 23:45:01.120001")) {
            try (CachedRowSet left=timestamp(6,time); CachedRowSet right=timestamp(6,time)) {
                assertEquals(time.startsWith("2024-03")?"":"TEMPORAL_VALUE_CONTRACT",
                        ResultComparison.compareDetailed(left,right,pair,16384).code);
            }
        }
    }

    @Test public void externallyPinnedClockRejectsIdenticalDriftAndRounding() throws Exception {
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0.36",null,true);
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16",null,true);
        String sql="SELECT CAST(UTC_TIMESTAMP(6) AS DATETIME(6)) AS seen";
        SqlPlan plan=new SqlEngine().plan(sql,mysql,pg);
        assertEquals("",plan.diagnostic);
        java.time.LocalDateTime fixed=java.time.LocalDateTime.parse("2024-02-29T07:08:09.120001");
        Limits limits=Limits.builder().build();
        VerifiedRead pair=VerifiedRead.admitAt(sql,plan.candidate,plan.edits,mysql,pg,limits,fixed);
        assertEquals("CLOCK_PRECISION_REQUIRED",assertThrows(SqlProblem.class,()->
                VerifiedRead.admitAt(sql,plan.candidate,plan.edits,mysql,pg,limits,fixed.plusNanos(1))).getMessage());
        for (String time:Arrays.asList("2024-02-29 07:08:09.120001","2024-02-29 07:08:09.120002")) {
            try (CachedRowSet a=timestamp(6,time); CachedRowSet b=timestamp(6,time)) {
                assertEquals(time.endsWith("1")?"":"TEMPORAL_VALUE_CONTRACT",ResultComparison.compareDetailed(a,b,pair,16384).code);
            }
        }
    }

    @Test public void runtimeEvidenceExcludesUncontrolledClocksAndDriverMessages() throws Exception {
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0.36",null,true);
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16",null,true);
        String sql="SELECT CAST(UTC_TIMESTAMP(6) AS DATETIME(6)) AS observed";
        SqlProblem clock=assertThrows(SqlProblem.class,()->VerifiedRead.prepare(sql,mysql,pg));
        assertEquals("JDBC_CONTROLLED_CLOCK_REQUIRED",clock.getMessage());
        assertEquals(sql.indexOf("UTC_TIMESTAMP"),clock.offset);
        String[] states={"HYT00","28000","42501","08006",null};
        String[] codes={"JDBC_TIMEOUT","JDBC_AUTHORIZATION_FAILED","JDBC_PERMISSION_DENIED","JDBC_CONNECTION_FAILED","JDBC_QUERY_COMPARISON_FAILED"};
        for (int i=0;i<states.length;i++) {
            IOException error=ReadConnection.failure(new java.sql.SQLException("private payload",states[i]),"JDBC_QUERY_COMPARISON_FAILED");
            assertEquals(codes[i],error.getMessage());
            assertNull(error.getCause());
        }
    }

    @Test public void verifiedColumnMismatchDoesNotPairUnorderedRows() throws Exception {
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0");
        String row="SELECT CAST(1 AS DECIMAL(8,0)) AS c1, CAST(7.20 AS DECIMAL(8,2)) AS c2";
        VerifiedRead pair=VerifiedRead.prepare(row+" UNION ALL "+row.replace("(1 AS","(2 AS").replace("7.20","8.20"),pg,mysql);
        for (String candidate:Arrays.asList("2:7.20 1:7.20","2:7.20 1:8.20")) {
            try (CachedRowSet a=rows("1:7.20 2:8.20"); CachedRowSet b=rows(candidate)) {
                ResultComparison.Difference diff=ResultComparison.compareDetailed(a,b,pair,16384);
                assertEquals("VALUE_CONTRACT",diff.code);
                assertEquals(candidate.endsWith("7.20")?Integer.valueOf(2):null,diff.resultColumn);
            }
        }
    }

    @Test public void toleranceCannotQualifyRowsWithAnInvalidSharedOrder() throws Exception {
        String row="SELECT CAST(1 AS DECIMAL(8,0)) AS c1, CAST(7.20 AS DECIMAL(8,2)) AS c2";
        String sql=row+" UNION ALL "+row.replace("(1 AS","(2 AS").replace("7.20","8.21")+" ORDER BY 1 DESC";
        VerifiedRead pair=VerifiedRead.prepare(sql,new DialectProfile(Dialect.POSTGRESQL,"16"),
                new DialectProfile(Dialect.MYSQL,"8.0"));
        try (CachedRowSet a=rows("1:7.20 2:8.21"); CachedRowSet b=rows("1:7.21 2:8.21")) {
            ResultComparison.Difference diff=ResultComparison.compareDetailed(a,b,pair.orderColumns,pair.maxRows,
                    16384,pair.temporals,pair.binaries,pair.characters,pair,null,()->false,
                    new ResultComparison.Tolerance(2,"0.01"));
            assertEquals("ORDER_CONTRACT",diff.code);
            assertEquals(Integer.valueOf(1),diff.resultColumn);
            assertEquals(Integer.valueOf(2),diff.orderedGroup);
            assertNull(diff.toleranceStatus);
        }
    }

    @Test public void orderedCopiesAreVerifiedEvenWhenBothDriversAgree() throws Exception {
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0");
        String row="SELECT CAST(1 AS DECIMAL(8,0)) AS c1, CAST(7.20 AS DECIMAL(8,2)) AS c2";
        String sql=row+" UNION ALL "+row+" UNION ALL "+row.replace("(1 AS","(2 AS")+" ORDER BY 1 DESC";
        VerifiedRead pair=VerifiedRead.prepare(sql,pg,mysql);
        String[] fixtures={"2:7.20 1:7.20 1:7.20","1:7.20 2:7.20 1:7.20","2:7.20 2:7.20 1:7.20"};
        String[] expected={"","ORDER_CONTRACT","SET_VALUE_CONTRACT"};
        for (int i=0;i<fixtures.length;i++) {
            try (CachedRowSet a=rows(fixtures[i]); CachedRowSet b=rows(fixtures[i])) {
                assertEquals(expected[i],ResultComparison.compareDetailed(a,b,pair,16384).code);
            }
        }
    }

    private static java.sql.PreparedStatement fixtureStatement(int[] calls,int side,int drift) {
        Class<java.sql.PreparedStatement> type=java.sql.PreparedStatement.class;
        java.util.concurrent.atomic.AtomicBoolean closed=new java.util.concurrent.atomic.AtomicBoolean();
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},(proxy,method,args)->{
            if (method.getName().equals("close")) { closed.set(true); return null; }
            if (method.getName().equals("isClosed")) return closed.get();
            if (closed.get()) throw new AssertionError("Reused closed statement");
            if (method.getName().equals("executeQuery")) return rows(++calls[side]==drift?"1:7.21":"1:7.20");
            throw new AssertionError(method.getName());
        }));
    }

    @Test public void jdbcEnvironmentRejectsAbsentOrSensitiveEvidence() throws Exception {
        Map<String,Object> fields=new HashMap<>();
        fields.put("getDatabaseProductName","PostgreSQL");
        fields.put("getDatabaseProductVersion","16.2");
        fields.put("getDatabaseMajorVersion",16);
        fields.put("getDatabaseMinorVersion",2);
        fields.put("getDriverName","PostgreSQL JDBC Driver");
        fields.put("getDriverVersion","42.7");
        Class<java.sql.DatabaseMetaData> type=java.sql.DatabaseMetaData.class;
        java.sql.DatabaseMetaData meta=type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
                new Class<?>[]{type},(proxy,method,args)->fields.get(method.getName())));
        assertEquals("16",JdbcMetadata.environment(meta,Dialect.POSTGRESQL).get("major"));
        assertEquals("JDBC_PRODUCT_MISMATCH",assertThrows(IOException.class,()->
                JdbcMetadata.environment(meta,Dialect.ORACLE)).getMessage());
        for (String unsafe:Arrays.asList(null,"","jdbc:private","password=hidden")) {
            fields.put("getDriverVersion",unsafe);
            assertEquals("JDBC_DRIVER_UNCONFIRMED",assertThrows(IOException.class,()->
                    JdbcMetadata.environment(meta,Dialect.POSTGRESQL)).getMessage());
        }
    }

    @Test public void boundComparisonUsesTheSameImmutableFixtureBeforeEitherExecution() throws Exception {
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16"),mysql=new DialectProfile(Dialect.MYSQL,"8.0");
        String sql="SELECT CAST(? AS DECIMAL(8,0)) AS c1, CAST(? AS DECIMAL(8,2)) AS c2";
        Limits limits=Limits.builder().build();
        List<BindContract> fixture=new ArrayList<>(Arrays.asList(BindContract.integer(java.sql.JDBCType.SMALLINT,BigDecimal.ONE),
                BindContract.decimal(new BigDecimal("7.20"))));
        VerifiedRead pair=VerifiedRead.prepareBound(sql,pg,mysql,limits,fixture);
        fixture.clear();
        List<String> events=new ArrayList<>();
        Class<java.sql.PreparedStatement> type=java.sql.PreparedStatement.class;
        java.util.function.Function<String,java.sql.PreparedStatement> stub=side->type.cast(java.lang.reflect.Proxy.newProxyInstance(
                type.getClassLoader(),new Class<?>[]{type},(proxy,method,args)->{
                    events.add(side+method.getName()+Arrays.toString(args));
                    if (method.getName().equals("executeQuery")) return rows("1:7.20");
                    return null;
                }));
        try (PreparedStatement left=stub.apply("A"); PreparedStatement right=stub.apply("B")) {
            assertEquals("",ResultComparison.comparePrepared(left,right,pair,16384,0,0,()->false,s->{}).code);
            assertEquals(Arrays.asList("AsetShort[1, 1]","AsetBigDecimal[2, 7.20]","BsetShort[1, 1]",
                    "BsetBigDecimal[2, 7.20]","AexecuteQuerynull","BexecuteQuerynull"),events);
        }
        assertThrows(SqlProblem.class,()->VerifiedRead.prepareBound(sql,pg,mysql,limits,
                Collections.singletonList(BindContract.integer(java.sql.JDBCType.INTEGER,BigDecimal.ONE))));
        assertEquals("JDBC_BIND_VALUE_REQUIRED",assertThrows(SqlProblem.class,()->VerifiedRead.prepareBound(sql,pg,mysql,limits,
                Collections.singletonList(BindContract.typed(java.sql.JDBCType.INTEGER)))).getMessage());
        events.clear();
        VerifiedRead nulls=VerifiedRead.prepareBound("SELECT CAST(? AS DECIMAL(8,0)) AS c1",pg,mysql,limits,
                Collections.singletonList(BindContract.sqlNull(java.sql.JDBCType.SMALLINT)));
        try (PreparedStatement statement=stub.apply("A")) {
            nulls.bind(statement);
            assertEquals(Collections.singletonList("AsetNull[1, "+Types.SMALLINT+"]"),events);
        }
    }

    @Test public void profilingKeepsComparisonLimitsAndCancellation() throws Exception {
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16"),mysql=new DialectProfile(Dialect.MYSQL,"8.0");
        VerifiedRead pair=VerifiedRead.prepare("SELECT CAST(1 AS DECIMAL(8,0)) AS c1, CAST(7.20 AS DECIMAL(8,2)) AS c2",pg,mysql);
        int[] calls={0,0};
        List<ResultComparison.Sample> samples=new ArrayList<>();
        try (PreparedStatement left=fixtureStatement(calls,0,0); PreparedStatement right=fixtureStatement(calls,1,0)) {
            assertEquals("",ResultComparison.comparePrepared(left,right,pair,16384,1,2,()->false,samples::add).code);
        }
        assertArrayEquals(new int[]{4,4},calls);
        assertEquals(2,samples.size());
        for (ResultComparison.Sample sample:samples) {
            assertEquals(1,sample.rows);
            assertEquals(5,sample.sourceTextUnits);
            assertEquals(5,sample.targetTextUnits);
            assertTrue(sample.sourceExecuteNanos>=0 && sample.targetReadNanos>=0);
        }
        samples.clear();
        Arrays.fill(calls,0);
        try (PreparedStatement left=fixtureStatement(calls,0,0); PreparedStatement right=fixtureStatement(calls,1,2)) {
            assertEquals("PROJECTION_VALUE_CONTRACT",ResultComparison.comparePrepared(left,right,pair,16384,1,2,
                    ()->false,samples::add).code);
        }
        assertArrayEquals(new int[]{2,2},calls);
        assertTrue(samples.isEmpty());
        try (PreparedStatement left=fixtureStatement(calls,0,0); PreparedStatement right=fixtureStatement(calls,1,0)) {
            IOException cancelled=assertThrows(IOException.class,()->ResultComparison.comparePrepared(
                    left,right,pair,16384,1,2,()->calls[0]>2,samples::add));
            assertEquals("JDBC_COMPARISON_CANCELLED",cancelled.getMessage());
        }
        assertArrayEquals(new int[]{3,2},calls);
    }

    @Test public void manualAnswerChecksDisplayAndMultiplicityEvenWhenDriversAgree() throws Exception {
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16"),mysql=new DialectProfile(Dialect.MYSQL,"8.0");
        String q="SELECT CAST(1 AS DECIMAL(8,0)) AS c1, CAST(7.20 AS DECIMAL(8,2)) AS c2";
        VerifiedRead pair=VerifiedRead.prepare(q+" UNION ALL "+q,pg,mysql);
        List<String> one=Arrays.asList("1","7.20");
        for (String value:Arrays.asList("7.20","7.2","7.21",null)) {
            List<List<String>> expected=Arrays.asList(one,Arrays.asList("1",value));
            VerifiedRead tested=pair.withExpectedRows(expected,16384);
            try (CachedRowSet a=rows("1:7.20 1:7.20"); CachedRowSet b=rows("1:7.20 1:7.20")) {
                ResultComparison.Difference diff=ResultComparison.compareDetailed(a,b,tested,16384);
                assertEquals("7.20".equals(value)?"":"FIXTURE_VALUE_CONTRACT",diff.code);
                if (!diff.code.isEmpty()) {
                    assertEquals(Integer.valueOf(2),diff.resultColumn);
                    assertNull(diff.orderedGroup);
                    assertEquals(value==null?"NULL_COUNT":"DISPLAY",diff.mismatch);
                    assertFalse(new com.google.gson.Gson().toJson(diff).contains("7.2"));
                }
            }
        }
        assertThrows(SqlProblem.class,()->pair.withExpectedRows(Collections.singletonList(one),16384));
    }

    @Test public void agreeingDriversMustStillMeetTheSourceProjection() throws Exception {
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0");
        String query="SELECT CAST(1 AS DECIMAL(8,0)) AS c1, CAST(7.20 AS DECIMAL(8,2)) AS c2";
        VerifiedRead pair=VerifiedRead.prepare(query,pg,mysql);
        String[] fixtures={"1:7.20","","1:7.21","1:NULL","1:7.2","1:7.200"};
        String[] expected={"","ROW_COUNT_CONTRACT","PROJECTION_VALUE_CONTRACT","PROJECTION_VALUE_CONTRACT",
                "PROJECTION_VALUE_CONTRACT","PROJECTION_VALUE_CONTRACT"};
        for (int i=0;i<fixtures.length;i++) {
            try (CachedRowSet a=rows(fixtures[i]); CachedRowSet b=rows(fixtures[i])) {
                assertEquals(expected[i],ResultComparison.compareDetailed(a,b,pair,16384).code);
            }
        }
        try (CachedRowSet a=rows("1:7.20"); CachedRowSet b=rows("1:7.20")) {
            VerifiedRead different=VerifiedRead.prepare(query.replace("c2","total"),pg,mysql);
            assertEquals("SOURCE_COLUMN_CONTRACT",ResultComparison.compareDetailed(a,b,different,16384).code);
        }
    }

    @Test public void mismatchReasonsKeepScaleNullAndRowAssociationDistinct() throws Exception {
        for (String[] sample:new String[][]{
                {"NULL_COUNT","1:NULL 2:2.00"},{"DECIMAL_SCALE","1:1.0 2:2.00"},
                {"NUMERIC_VALUE","1:3.00 2:2.00"},{"ROW_ASSOCIATION","1:2.00 2:1.00"}}) {
            try (CachedRowSet a=rows("1:1.00 2:2.00");CachedRowSet b=rows(sample[1])) {
                ResultComparison.Difference diff=ResultComparison.compareDetailed(a,b,Collections.emptyList(),2,16384,
                        Collections.emptyMap(),Collections.emptyMap(),Collections.emptyMap());
                assertEquals("VALUE_CONTRACT",diff.code);
                assertEquals(sample[0],diff.mismatch);
            }
        }
    }

    @Test public void mismatchDetailsReportCountsAndPositionsWithoutResultData() throws Exception {
        try (CachedRowSet a=rows("1:71823.00 2:64321.00"); CachedRowSet b=rows("1:71823.00 2:64322.00")) {
            ResultComparison.Difference difference=ResultComparison.compareDetailed(a,b,Collections.singletonList(1),2,16384,
                    Collections.emptyMap(),Collections.emptyMap(),Collections.emptyMap());
            assertEquals("VALUE_CONTRACT",difference.code);
            assertEquals(Integer.valueOf(2),difference.orderedGroup);
            assertEquals(Integer.valueOf(2),difference.sourceRows);
            assertEquals(Integer.valueOf(2),difference.targetRows);
            assertNull(difference.resultColumn);
            String encoded=new com.google.gson.Gson().toJson(difference);
            assertFalse(encoded.contains("71823"));
            assertFalse(encoded.contains("64321"));
            assertFalse(encoded.contains("64322"));
        }
        try (CachedRowSet a=rows("1:71823.00"); CachedRowSet b=rows("")) {
            ResultComparison.Difference difference=ResultComparison.compareDetailed(a,b,Collections.emptyList(),2,16384,
                    Collections.emptyMap(),Collections.emptyMap(),Collections.emptyMap());
            assertEquals("ROW_COUNT",difference.code);
            assertEquals(Integer.valueOf(1),difference.sourceRows);
            assertEquals(Integer.valueOf(0),difference.targetRows);
            assertNull(difference.orderedGroup);
        }
    }

    private static String compare(List<Integer> order,int maxRows,String left,String right) throws Exception {
        try (CachedRowSet a=rows(left); CachedRowSet b=rows(right)) {
            return ResultComparison.compareRows(a,b,order,maxRows,16384);
        }
    }

    @Test public void sameValuesCannotHideJdbcNullabilityDrift() throws Exception {
        try (CachedRowSet a=rows("1:7.00"); CachedRowSet b=rows("1:7.00")) {
            ((RowSetMetaDataImpl)a.getMetaData()).setNullable(2,java.sql.ResultSetMetaData.columnNoNulls);
            ((RowSetMetaDataImpl)b.getMetaData()).setNullable(2,java.sql.ResultSetMetaData.columnNullable);
            assertEquals("COLUMN_CONTRACT",ResultComparison.compareRows(a,b,Collections.emptyList(),1,16384));
        }
    }

    @Test public void laterNullOrScaleMismatchDisqualifiesEarlierToleranceEvidence() throws Exception {
        ResultComparison.Tolerance rule=new ResultComparison.Tolerance(2,"0.010");
        for (String tail:Arrays.asList("2:NULL","2:8.0")) {
            try (CachedRowSet a=rows("1:7.00 2:8.00"); CachedRowSet b=rows("1:9.00 "+tail)) {
                ResultComparison.Difference diff=ResultComparison.compareDetailed(a,b,Collections.singletonList(1),2,16384,
                        Collections.emptyMap(),Collections.emptyMap(),Collections.emptyMap(),null,null,()->false,rule);
                assertEquals("VALUE_CONTRACT",diff.code);
                assertEquals("TOLERANCE_NOT_APPLICABLE",diff.toleranceStatus);
                assertEquals(Integer.valueOf(2),diff.toleranceColumn);
                assertEquals("0.010",diff.absoluteTolerance);
            }
        }
    }

    @Test public void missingOrderPositionFailsBeforeReadingRows() throws Exception {
        try (CachedRowSet a=rows("1:7.00"); CachedRowSet b=rows("1:7.00")) {
            assertEquals("JDBC_ORDER_COLUMN_REQUIRED",assertThrows(java.io.IOException.class,()->
                    ResultComparison.compareRows(a,b,Collections.singletonList(null),4,65536,
                            Collections.emptyMap())).getMessage());
            assertTrue(a.isBeforeFirst());
        }
    }

    @Test public void toleranceNeverOverridesStrictGroupsScaleOrNulls() throws Exception {
        ResultComparison.Tolerance rule=new ResultComparison.Tolerance(2,"0.01");
        String left="1:7.00 1:7.00 1:8.00 2:NULL";
        String[] right={"1:8.01 1:6.99 1:7.00 2:NULL","1:8.02 1:6.99 1:7.00 2:NULL",
                "1:7.0 1:7.00 1:8.00 2:NULL","1:7.00 1:7.00 1:8.00 2:0.00","1:7.00 1:8.00 1:8.00 2:NULL"};
        String[] expected={"WITHIN_TOLERANCE","OUTSIDE_TOLERANCE","TOLERANCE_NOT_APPLICABLE",
                "TOLERANCE_NOT_APPLICABLE","OUTSIDE_TOLERANCE"};
        for (int i=0;i<right.length;i++) try (CachedRowSet a=rows(left); CachedRowSet b=rows(right[i])) {
            ResultComparison.Difference diff=ResultComparison.compareDetailed(a,b,Collections.singletonList(1),4,65536,
                    Collections.emptyMap(),Collections.emptyMap(),Collections.emptyMap(),null,null,()->false,rule);
            assertEquals("VALUE_CONTRACT",diff.code);
            assertEquals(expected[i],diff.toleranceStatus);
        }
        for (String invalid:Arrays.asList("-1","1e99999999","0","NaN"))
            assertThrows(IllegalArgumentException.class,()->new ResultComparison.Tolerance(2,invalid));
    }

    private static CachedRowSet rows(String input) throws Exception {
        CachedRowSet result=RowSetProvider.newFactory().createCachedRowSet();
        RowSetMetaDataImpl metadata=new RowSetMetaDataImpl();
        metadata.setColumnCount(2);
        for (int i=1;i<=2;i++) {
            metadata.setColumnType(i,Types.NUMERIC);
            metadata.setColumnName(i,"c"+i);
            metadata.setColumnLabel(i,"c"+i);
            metadata.setSigned(i,true);
            metadata.setPrecision(i,8);
            metadata.setScale(i,i==1?0:2);
        }
        result.setMetaData(metadata);
        if (!input.isEmpty()) {
            String[] values=input.split(" ");
            for (int i=values.length-1;i>=0;i--) {
                String[] parts=values[i].split(":");
                result.moveToInsertRow();
                result.updateBigDecimal(1,new BigDecimal(parts[0]));
                if (parts[1].equals("NULL")) result.updateNull(2);
                else result.updateBigDecimal(2,new BigDecimal(parts[1]));
                result.insertRow();
                result.moveToCurrentRow();
            }
        }
        result.beforeFirst();
        return result;
    }
}
