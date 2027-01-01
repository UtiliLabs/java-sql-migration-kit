package io.utililabs.jsm;

import io.utililabs.jsm.sql.*;
import java.util.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import static org.junit.Assert.*;

/** Each direction starts from a handwritten source and target contract, including the reverse direction. */
@RunWith(Parameterized.class)
public class DirectionContractTest {
    enum Fixture {
        ORACLE("19c","NUMBER",'"','"', "NUMBER","NUMERIC","DECIMAL"),
        POSTGRESQL("16","NUMERIC",'"','"', "NUMERIC","DECIMAL"),
        MYSQL("8.0","DECIMAL",(char)96,(char)96, "DECIMAL"),
        MARIADB("10.11","DECIMAL",(char)96,(char)96, "DECIMAL"),
        SQLSERVER("2022","NUMERIC",'[',']', "NUMERIC","DECIMAL"),
        TIBERO("7","NUMBER",'"','"', "NUMBER");

        final DialectProfile profile;
        final String preferred;
        final char open, close;
        final List<String> legalCasts;
        Fixture(String version,String preferred,char open,char close,String... legalCasts) {
            this.profile=new DialectProfile(Dialect.valueOf(name()),version);
            this.preferred=preferred;
            this.open=open;
            this.close=close;
            this.legalCasts=Arrays.asList(legalCasts);
        }
        String quote(String name) { return open+name+close; }
        String ddl() { return "CREATE TABLE "+quote("ledger")+" ("+quote("amount")+" "+preferred+"(9,2))"; }
        String joinSchema() {
            String sql=ddl();
            return this==POSTGRESQL?sql.substring(0,sql.length()-1)+" CHECK ("+quote("amount")+" <= 9999999.99))":sql;
        }
        String mixedJoin(String owner) {
            String table=quote("ledger"),n=quote("amount");
            return "SELECT "+quote("a")+"."+n+" AS "+quote("first_rate")+", "+quote("c")+"."+n+
                    " AS "+quote("matched_rate")+" FROM "+table+" "+quote("a")+", "+table+" "+quote("b")+
                    " LEFT JOIN "+table+" "+quote("c")+" ON /* key */ "+quote(owner)+"."+n+"="+quote("c")+"."+n;
        }
        String query(String type,String value) {
            return "-- 이력 NVL(?)\r\nSELECT CAST("+value+" AS "+type+"(9, /* scale */ 2)) AS "+
                    quote("InvoiceRate")+" FROM "+quote("ledger")+" /* end */";
        }
        String groupedRead(String order) {
            String amount=quote("amount");
            return "SELECT "+amount+" AS "+quote("Rate")+" FROM "+quote("ledger")+
                    " GROUP BY "+amount+order+" /* 정산 */";
        }
        String composedRead(String type) {
            String q=quote("q"), account=quote("account"), ledger=quote("ledger"), derived=quote("d");
            return "WITH "+q+" AS (SELECT CAST(2.00 AS "+type+"(9,2)) AS "+account+" FROM "+ledger+
                    " UNION ALL SELECT CAST(NULL AS "+type+"(9,2)) AS "+account+" FROM "+ledger+") "+
                    "SELECT "+derived+".* FROM (SELECT "+q+"."+account+" FROM "+q+") "+derived+" WHERE EXISTS "+
                    "(SELECT 1 FROM "+ledger+" WHERE 2=2)";
        }
        String nullComparison(String type,boolean differing) {
            String a="CAST(NULL AS "+type+"(9,2))",b="CAST(7 AS "+type+"(9,2))";
            String test;
            switch (this) {
                case MYSQL: case MARIADB: test=a+" <=> "+b; if (differing) test="NOT ("+test+")"; break;
                case ORACLE: case TIBERO: test="DECODE("+a+" , "+b+", 1, 0) = "+(differing?"0":"1"); break;
                default: test=a+(differing?" IS DISTINCT FROM ":" IS NOT DISTINCT FROM ")+b;
            }
            return query(type,"2.00")+" WHERE "+test;
        }
    }

    @Parameterized.Parameters(name="{0} to {1}")
    public static Collection<Object[]> directions() {
        List<Object[]> result=new ArrayList<>();
        for (Fixture source:Fixture.values()) for (Fixture target:Fixture.values())
            if (source!=target) result.add(new Object[]{source,target});
        return result;
    }
    private final Fixture from, to;
    public DirectionContractTest(Fixture from,Fixture to) { this.from=from; this.to=to; }

    @Test public void quantifiedSetExpressionsKeepCommentsAndOriginalCastSpelling() throws Exception {
        SqlEngine engine=new SqlEngine(SchemaCatalog.ddl(from.ddl(),from.profile),SchemaCatalog.ddl(to.ddl(),to.profile));
        String type=to.legalCasts.contains(from.preferred)?from.preferred:
                to==Fixture.SQLSERVER?"DECIMAL":to.preferred;
        boolean explicit=from==Fixture.POSTGRESQL || from==Fixture.MYSQL || from==Fixture.MARIADB;
        boolean accepts=to==Fixture.POSTGRESQL || to==Fixture.MYSQL || to==Fixture.MARIADB;
        for (String modifier:explicit?Arrays.asList("ALL","DiStInCt"):Arrays.asList("ALL","")) {
            String operator="\r\nUNION /* DISTINCT */ "+modifier+"\r\n";
            String targetOperator=modifier.equals("DiStInCt") && !accepts?operator.replace("DiStInCt",""):operator;
            String sql=from.query(from.preferred,"NULL")+operator+from.query(from.preferred,"NULL");
            String expected=to.query(type,"NULL")+targetOperator+to.query(type,"NULL");
            SqlPlan plan=engine.plan(sql,from.profile,to.profile);
            assertEquals(plan.diagnostic,expected,plan.candidate);
            assertEquals("",plan.diagnostic);
        }
    }

    @Test public void exactNumericProjection() throws Exception {
        SqlEngine engine=new SqlEngine(SchemaCatalog.ddl(from.ddl(),from.profile),SchemaCatalog.ddl(to.ddl(),to.profile));
        // The target spelling for a required rename comes from the target fixture.
        String type=to.legalCasts.contains(from.preferred)?from.preferred:
                to==Fixture.SQLSERVER?"DECIMAL":to.preferred;
        for (String value:Arrays.asList("-120.50","NULL","9999999.99")) {
            String sql=from.query(from.preferred,value);
            SqlPlan plan=engine.plan(sql,from.profile,to.profile);
            assertEquals(plan.diagnostic,"",plan.diagnostic);
            assertEquals(to.query(type,value),plan.candidate);
        }
        for (String invalid:Arrays.asList("12.345","10000000.00")) {
            String sql=from.query(from.preferred,invalid);
            SqlPlan rejected=engine.plan(sql,from.profile,to.profile);
            assertEquals(SqlPlan.Status.REVIEW_REQUIRED,rejected.status);
            assertEquals(sql,rejected.candidate);
            assertTrue(rejected.edits.isEmpty());
        }
    }

    @Test public void integerArithmeticChecksEachIntermediateBeforeTheFinalCast() throws Exception {
        SqlEngine engine=new SqlEngine(SchemaCatalog.ddl(from.ddl(),from.profile),SchemaCatalog.ddl(to.ddl(),to.profile));
        String expression="(12 /* 업무 */ + 3) * -4 - 1";
        String type=to.legalCasts.contains(from.preferred)?from.preferred:to==Fixture.SQLSERVER?"DECIMAL":to.preferred;
        SqlPlan plan=engine.plan(from.query(from.preferred,expression),from.profile,to.profile);
        assertEquals(plan.diagnostic,to.query(type,expression),plan.candidate);
        String boundary="(2147483647 + 1) - 2147483647";
        // MySQL 8 and MariaDB 10.11 both evaluate integer sums in BIGINT.
        // Keep the original boundary and test a true intermediate overflow
        // independently of the engine's capability flags.
        if (from==Fixture.MYSQL && to==Fixture.MARIADB || from==Fixture.MARIADB && to==Fixture.MYSQL) {
            SqlPlan wide=engine.plan(from.query(from.preferred,boundary),from.profile,to.profile);
            assertEquals("",wide.diagnostic);
            assertEquals(to.query(type,boundary),wide.candidate);
            boundary="((2147483647 * 2147483647) * 3) * 0";
        }
        String overflow=from.query(from.preferred,boundary);
        SqlPlan blocked=engine.plan(overflow,from.profile,to.profile);
        assertEquals("ARITHMETIC_INTERMEDIATE_RANGE_REQUIRED",blocked.diagnostic);
        assertEquals(overflow,blocked.candidate);
    }

    @Test public void mixedJoinsKeepOnScopeAndOuterProjectionAcrossProfiles() throws Exception {
        SqlEngine engine=new SqlEngine(SchemaCatalog.ddl(from.joinSchema(),from.profile),
                SchemaCatalog.ddl(to.joinSchema(),to.profile));
        SqlPlan valid=engine.plan(from.mixedJoin("b"),from.profile,to.profile);
        assertEquals(valid.diagnostic,"",valid.diagnostic);
        assertEquals(to.mixedJoin("b"),valid.candidate);
        String invalid=from.mixedJoin("a");
        SqlPlan rejected=engine.plan(invalid,from.profile,to.profile);
        assertEquals("COLUMN_SCOPE_REQUIRED",rejected.diagnostic);
        assertTrue(rejected.edits.isEmpty());
        assertEquals(invalid,rejected.candidate);
    }

    @Test public void groupingPreservesPresentationOrderAndTrailingComment() throws Exception {
        SchemaCatalog target=SchemaCatalog.ddl(to.ddl(),to.profile);
        String ddl=from.ddl();
        if (from==Fixture.POSTGRESQL) {
            SqlPlan unproved=new SqlEngine(SchemaCatalog.ddl(ddl,from.profile),target).plan(from.groupedRead(""),from.profile,to.profile);
            assertEquals("NUMERIC_FINITE_DOMAIN_REQUIRED",unproved.diagnostic);
            assertTrue(unproved.edits.isEmpty());
            ddl=ddl.substring(0,ddl.length()-1)+" CHECK (\"amount\" <= 9999999.99))";
        }
        SqlEngine engine=new SqlEngine(SchemaCatalog.ddl(ddl,from.profile),target);
        String order="";
        if (from==Fixture.MARIADB) {
            switch (to) {
                case MYSQL: case SQLSERVER: order=" ORDER BY 1"; break;
                default: order=" ORDER BY 1 NULLS FIRST";
            }
        } else if (to==Fixture.MARIADB) order=" ORDER BY NULL";
        SqlPlan plan=engine.plan(from.groupedRead(""),from.profile,to.profile);
        assertEquals(from+" -> "+to+": "+plan.diagnostic,to.groupedRead(order),plan.candidate);
        assertEquals("",plan.diagnostic);
    }

    @Test public void composedReadRetainsDuplicatesAndProjectionAcrossScopes() throws Exception {
        SqlEngine engine=new SqlEngine(SchemaCatalog.ddl(from.ddl(),from.profile),SchemaCatalog.ddl(to.ddl(),to.profile));
        String type=to.legalCasts.contains(from.preferred)?from.preferred:to==Fixture.SQLSERVER?"DECIMAL":to.preferred;
        SqlPlan plan=engine.plan(from.composedRead(from.preferred),from.profile,to.profile);
        assertEquals(plan.diagnostic,to.composedRead(type),plan.candidate);
        assertTrue(plan.diagnostic.isEmpty());
    }

    @Test public void nullSafeComparisonAcrossProfiles() throws Exception {
        SqlEngine engine=new SqlEngine(SchemaCatalog.ddl(from.ddl(),from.profile),SchemaCatalog.ddl(to.ddl(),to.profile));
        String type=to.legalCasts.contains(from.preferred)?from.preferred:to==Fixture.SQLSERVER?"DECIMAL":to.preferred;
        for (boolean differing:new boolean[]{false,true}) {
            SqlPlan plan=engine.plan(from.nullComparison(from.preferred,differing),from.profile,to.profile);
            assertEquals(plan.diagnostic,to.nullComparison(type,differing),plan.candidate);
        }
    }

    @Test public void closedProjectionSuppliesAReadOnlyFixtureAcrossProfiles() throws Exception {
        String source="SELECT CAST(7 AS "+from.preferred+"(3,0)) AS "+from.quote("x")+
                (from==Fixture.ORACLE || from==Fixture.TIBERO?" FROM SYS.DUAL":"");
        String type=to.legalCasts.contains(from.preferred)?from.preferred:to==Fixture.SQLSERVER?"DECIMAL":to.preferred;
        String target="SELECT CAST(7 AS "+type+"(3,0)) AS "+to.quote("x")+
                (to==Fixture.ORACLE || to==Fixture.TIBERO?" FROM SYS.DUAL":"");
        VerifiedRead read=VerifiedRead.prepare(source,from.profile,to.profile);
        assertEquals(target,read.targetSql);
        assertEquals(1,read.maxRows);
    }

    @Test public void characterFlowAcrossProfiles() throws Exception {
        String sourceSlice=characterSlice(from),targetSlice=characterSlice(to);
        if (from==Fixture.SQLSERVER && (to==Fixture.MYSQL || to==Fixture.MARIADB)) targetSlice="SUBSTRING";
        if (from==Fixture.POSTGRESQL) targetSlice=targetSlice.toLowerCase(Locale.ROOT);
        String original=characterType(from);
        String input=characterQuery(from,sourceSlice,original);
        VerifiedRead read=VerifiedRead.prepare(input,from.profile,to.profile);
        // Tibero 7 SQL Reference Guide v7.2.2, character data types. The
        // target's default rendering is only needed for an incompatible type.
        String expected=to==Fixture.TIBERO && original.equals("VARCHAR2")?original:characterType(to);
        assertEquals(characterQuery(to,targetSlice,expected),read.targetSql);
        if (to==Fixture.TIBERO && original.equals("VARCHAR2")) assertEquals(input,read.targetSql);
    }

    @Test public void finiteTableDefinitionsAcrossProfiles() throws Exception {
        String type=to.legalCasts.contains(from.preferred)?from.preferred:to==Fixture.SQLSERVER?"DECIMAL":to.preferred;
        SqlPlan plan=new SqlEngine().plan(tableDefinition(from,from.preferred),from.profile,to.profile);
        assertEquals(plan.diagnostic,tableDefinition(to,type),plan.candidate);
    }

    @Test public void civilTimestampProjectionAcrossProfiles() {
        SqlPlan plan=new SqlEngine().plan(civilTimestampProjection(from),from.profile,to.profile);
        assertEquals(plan.diagnostic,civilTimestampProjection(to),plan.candidate);
    }

    @Test public void civilIntervalsAcrossProfiles() {
        SqlPlan plan=new SqlEngine().plan(civilInterval(from),from.profile,to.profile);
        assertEquals(plan.diagnostic,civilInterval(to),plan.candidate);
    }

    private static String civilInterval(Fixture profile) {
        String time=civilTimestampInput(profile);
        String operation;
        switch (profile) {
            case SQLSERVER: operation="DATEADD(DAY, -1, "+time+")"; break;
            case MARIADB: case MYSQL: operation="TIMESTAMPADD(DAY, -1, "+time+")"; break;
            default: operation=time+" + INTERVAL '-1' DAY";
        }
        return "SELECT CAST("+operation+" AS "+timestampType(profile)+"(6)) AS "+profile.quote("observed")+
                singletonFrom(profile);
    }

    @Test public void trailingSpacesCountAcrossProfiles() {
        String type=to.legalCasts.contains(from.preferred)?from.preferred:to==Fixture.SQLSERVER?"DECIMAL":to.preferred;
        SqlPlan plan=new SqlEngine().plan(characterLength(from,from.preferred),from.profile,to.profile);
        assertEquals(plan.diagnostic,characterLength(to,type),plan.candidate);
    }

    private static String characterLength(Fixture profile,String type) {
        String function="LENGTH",from="";
        switch (profile) {
            case ORACLE: case TIBERO: from=" FROM SYS.DUAL"; break;
            case POSTGRESQL: function="pg_catalog.length"; break;
            case MYSQL: case MARIADB: function="CHAR_LENGTH"; break;
            case SQLSERVER: function="DATALENGTH"; break;
            default: break;
        }
        if (profile!=Fixture.POSTGRESQL) function=function.toLowerCase(java.util.Locale.ROOT);
        return "SELECT CAST("+function+"('007 ' /* keep */) AS "+type+"(4,2)) AS "+profile.quote("width")+from;
    }

    private static String civilTimestampProjection(Fixture profile) {
        return "SELECT "+civilTimestampInput(profile)+" AS "+profile.quote("observed")+singletonFrom(profile);
    }

    private static String civilTimestampInput(Fixture profile) {
        String input="TIMESTAMP '2024-02-29 07:08:09.123456'";
        switch (profile) {
            case MYSQL: case MARIADB: input="'2024-02-29 07:08:09.123456'"; break;
            case SQLSERVER: input="'2024-02-29T07:08:09.123456'"; break;
            default: break;
        }
        return "CAST("+input+" AS "+timestampType(profile)+"(6))";
    }

    private static String timestampType(Fixture profile) {
        switch (profile) {
            case MYSQL: case MARIADB: return "DATETIME";
            case SQLSERVER: return "DATETIME2";
            default: return "TIMESTAMP";
        }
    }

    private static String singletonFrom(Fixture profile) {
        return profile==Fixture.ORACLE || profile==Fixture.TIBERO?" FROM SYS.DUAL":"";
    }

    private static String tableDefinition(Fixture profile,String type) {
        String field=profile.quote("amount");
        return "CREATE TABLE "+profile.quote("ledger")+" ("+field+" "+type+"(9,2)"+
                (profile==Fixture.POSTGRESQL?" CHECK ("+field+" <= 9999999.99)":"")+", PRIMARY KEY ("+field+"))";
    }

    private static String characterSlice(Fixture profile) {
        return profile==Fixture.POSTGRESQL?"pg_catalog.substr":profile==Fixture.SQLSERVER?"SUBSTRING":"SUBSTR";
    }
    private static String characterType(Fixture profile) {
        return profile==Fixture.ORACLE?"VARCHAR2":profile==Fixture.MYSQL || profile==Fixture.MARIADB?"CHAR":"VARCHAR";
    }
    private static String characterQuery(Fixture profile,String slice,String type) {
        return "SELECT CAST("+slice+"(TRIM('  007 X  '), 1, 4) AS "+type+"(4)) AS "+profile.quote("text")+
                (profile==Fixture.ORACLE || profile==Fixture.TIBERO?" FROM SYS.DUAL":"");
    }
}
