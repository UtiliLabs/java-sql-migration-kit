package io.utililabs.jsm;

import io.utililabs.jsm.api.*;
import io.utililabs.jsm.extract.*;
import io.utililabs.jsm.sql.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class EmbeddedQueryTest {
    @Test public void rowConstructorsInUnknownContainersAreReviewOnly() {
        org.junit.Assert.assertEquals(1,EmbeddedQueries.candidates("payload: VALUES (1), (2)").size());
        org.junit.Assert.assertTrue(EmbeddedQueries.candidates("map.values()").isEmpty());
    }

    @Test public void spacedHeadersPreserveLocationsAndClauseBoundaries() {
        String padding=String.join("",Collections.nCopies(8192," \t"));
        String first="prefix: oRdEr"+padding+"BY value;";
        String text=first+"\r\nGROUP"+padding+"BY owner";
        List<UnitPlan> candidates=EmbeddedQueries.candidates(text);
        assertEquals(2,candidates.size());
        assertEquals(text.indexOf("oRdEr"),candidates.get(0).offset);
        assertEquals(first.length()+2,candidates.get(1).offset);
        assertEquals("json",EmbeddedQueries.structuredKind("{"+padding+"\"id\":1}"));
        assertEquals("yaml",EmbeddedQueries.structuredKind("---"+padding+"\nkey: value"));
    }

    @Test public void ormBranchesShareTheSameBooleanFactsAsJdbc() throws Exception {
        String source="class Test { void run(jakarta.persistence.EntityManager em,boolean a){ "+
                "em.createQuery((a?\"select function\":\"select count\")+(!a?\"(e)\":\"Name\")+\" from Entity e\");"+
                "em.createQuery((a?\"select FUn\":\"select e.id\")+(a?\"ction('vendor',e.id)\":\"\")+\" from Entity e\"); }}";
        SqlEngine engine=new SqlEngine();
        FileExtractors files=new FileExtractors(new DialectProfile(Dialect.MYSQL,"8.0"),
                new DialectProfile(Dialect.POSTGRESQL,"16"),engine,new ScriptPlanner(engine));
        List<UnitPlan> queries=files.plan("java",source,"java",Collections.emptyList(),null,null,ignored->{});
        assertEquals(1,queries.size());
        assertEquals("ORM_FUNCTION_CONTRACT_REQUIRED",queries.get(0).diagnostic);
        assertEquals(source.indexOf("FUn"),queries.get(0).offset);
        assertEquals(2,queries.get(0).javaPaths);
        assertTrue(queries.get(0).edits.isEmpty());
    }

    @Test public void vendorNamedNativeUsesVerifiedSqlButHqlIsReadOnly() throws Exception {
        String source="@org.hibernate.annotations.NamedNativeQuery(name=\"find\",query=\"SELECT CAST(7 AS INT) AS [Item]\") "+
                "@org.hibernate.annotations.NamedQuery(name=\"all\",query=\"select b.id from Book b\") "+
                "class Book { void fetch(org.hibernate.Session s){ "+
                "s.createSelectionQuery(\"select function('vendor',b.id) from Book b\",Integer.class); }}";
        SqlEngine engine=new SqlEngine();
        FileExtractors files=new FileExtractors(new DialectProfile(Dialect.SQLSERVER,"2022"),
                new DialectProfile(Dialect.POSTGRESQL,"16"),engine,new ScriptPlanner(engine));
        List<UnitPlan> units=files.plan("java",source,"java",Collections.emptyList(),null,null,ignored->{});
        assertEquals(2,units.size());
        assertTrue(units.stream().anyMatch(u->u.diagnostic.equals("ORM_FUNCTION_CONTRACT_REQUIRED") &&
                u.offset==source.indexOf("function(") && u.edits.isEmpty()));
        assertTrue(units.stream().anyMatch(u->u.diagnostic.isEmpty() && u.edits.size()==1 &&
                u.edits.get(0).range.in(source).equals("[Item]")));
    }

    @Test public void hibernateFragmentsAreLocatedEvenWithoutStatementKeywords() throws Exception {
        String source="@org.hibernate.annotations.SQLRestriction(\"deleted=0\") "+
                "@org.hibernate.annotations.SQLDelete(sql=\"delete from t where id=?\") "+
                "class Bill { @org.hibernate.annotations.ColumnTransformer(read=\"f(v)\",write=\"g(?)\") "+
                "String value; @org.hibernate.annotations.Formula(\"price*qty\") int total; "+
                "@other.Formula(\"f(v)\") int unrelated; }";
        SqlEngine engine=new SqlEngine();
        FileExtractors files=new FileExtractors(new DialectProfile(Dialect.MYSQL,"8.0"),
                new DialectProfile(Dialect.POSTGRESQL,"16"),engine,new ScriptPlanner(engine));
        List<UnitPlan> units=files.plan("java",source,"java",Collections.emptyList(),null,null,ignored->{});
        assertEquals(5,units.size());
        Map<Integer,String> reasons=new HashMap<>();
        for (UnitPlan unit:units) {
            assertTrue(unit.edits.isEmpty());
            reasons.put(unit.offset,unit.diagnostic);
        }
        for (String input:Arrays.asList("f(v)","g(?)"))
            assertEquals("ORM_COLUMN_TRANSFORM_REQUIRED",reasons.get(source.indexOf(input)-1));
        for (String input:Arrays.asList("deleted=0","price*qty"))
            assertEquals("ORM_NATIVE_FRAGMENT_REQUIRED",reasons.get(source.indexOf(input)-1));
        assertEquals("ORM_CUSTOM_STATEMENT_REQUIRED",reasons.get(source.indexOf("delete from")-1));
    }

    @Test public void ormCallsKeepHostCoordinatesWithoutRewritingObjectQueries() throws Exception {
        SqlEngine engine=new SqlEngine();
        FileExtractors files=new FileExtractors(new DialectProfile(Dialect.POSTGRESQL,"16"),
                new DialectProfile(Dialect.SQLSERVER,"2022"),engine,new ScriptPlanner(engine));
        Map<String,String> cases=new LinkedHashMap<>();
        cases.put("jpql","select 'FUNCTION(' /* sql('x') */ , FuNcTiOn ('foo',e.id) from Entity e");
        cases.put("hql","select e.column, sql /* keep */ ('?::int',e.id) from Entity e");
        cases.put("java","class Test { void run(jakarta.persistence.EntityManager em){ "+
                "em.createQuery(\"select \\n FUN\"+\"CTION('foo',e.id) from Entity e\"); }}");
        cases.put("xml","<entity-mappings xmlns='https://jakarta.ee/xml/ns/persistence/orm'>"+
                "<named-query name='a'><query>select 'x' , FUN<![CDATA[CTION('foo',e.id)]]> from Entity e"+
                "</query></named-query></entity-mappings>");
        for (Map.Entry<String,String> item:cases.entrySet()) {
            String kind=item.getKey(),text=item.getValue();
            List<UnitPlan> plans=files.plan(kind,text,kind,Collections.emptyList(),null,null,ignored->{});
            assertEquals(kind,1,plans.size());
            UnitPlan unit=plans.get(0);
            assertEquals("ORM_FUNCTION_CONTRACT_REQUIRED",unit.diagnostic);
            assertEquals(kind,text.indexOf(kind.equals("hql")?"sql /*":kind.equals("jpql")?"FuNc":"FUN"),unit.offset);
            assertTrue(unit.edits.isEmpty());
            assertEquals(0,unit.sqlUnits);
        }
        assertTrue(files.plan("hql","select 'sql(' /* FUNCTION() */ from Book b","hql",
                Collections.emptyList(),null,null,ignored->{}).isEmpty());
    }

    @Test public void declarationAndContainerBoundariesSurviveMisleadingSuffixes() throws Exception {
        SqlEngine engine=new SqlEngine();
        FileExtractors files=new FileExtractors(new DialectProfile(Dialect.POSTGRESQL,"16"),
                new DialectProfile(Dialect.SQLSERVER,"2022"),engine,new ScriptPlanner(engine));
        String java="package orders; class Reader { String sql=\"SELECT 1\"; }";
        for (String extension:Arrays.asList("sql","yaml","properties","json","notes",""))
            assertEquals("java",files.detect(extension,java,false));
        List<UnitPlan> ambiguous=files.plan("java",java,"properties",Collections.emptyList(),null,null,
                symbol->fail("ambiguous source cannot publish symbols"));
        assertEquals("JAVA_CONFIGURATION_AMBIGUOUS",ambiguous.get(0).diagnostic);
        assertTrue(ambiguous.stream().allMatch(unit->unit.edits.isEmpty()));
        String json="{\"query\":\"SELECT 1\",\"help\":\"class Reader {}\"}";
        for (String extension:Arrays.asList("sql","java","xml","unknown")) {
            assertEquals("json",files.detect(extension,json,false));
            assertEquals("yaml",files.detect(extension,"query: |\n  SELECT 1\n",false));
        }
        assertEquals("sql",files.detect("sql","---\nSELECT 'class Reader {}';",false));
        assertEquals("properties",files.detect("properties","class=Reader\nquery=SELECT 1",false));
        for (String key:Arrays.asList("query\\:id","query\\=id","query\\ name","\\u0071uery","업무\\ 키")) {
            String text=key+"=SELECT CAST(1 AS INT) AS n";
            assertEquals(key,"properties",files.detect("legacy",text,false));
        }
        assertNotEquals("properties",files.detect("legacy","q\\=SELECT 1",false));
        assertEquals("sql",files.detect("legacy","\\set code 7\nSELECT :code",false));
        assertEquals("sql",files.detect("sql","\\u0071uery=SELECT 1",false));
        assertNotEquals("properties",files.detect("legacy","q\\=a=SELECT 1\nSELECT 2",false));
    }

    @Test public void xmlReadersAndReportsDoNotConsultHostFrameworkServices() throws Exception {
        Thread thread=Thread.currentThread();
        ClassLoader previous=thread.getContextClassLoader();
        ClassLoader application=new ClassLoader(previous) {
            @Override public java.util.Enumeration<java.net.URL> getResources(String name) throws java.io.IOException {
                if (name.startsWith("META-INF/services/javax.xml.stream."))
                    throw new AssertionError("application provider lookup");
                return super.getResources(name);
            }
        };
        thread.setContextClassLoader(application);
        try {
            assertNotNull(io.utililabs.jsm.source.XmlFactories.input());
            assertSame(application,thread.getContextClassLoader());
            assertNotNull(io.utililabs.jsm.source.XmlFactories.output());
            assertSame(application,thread.getContextClassLoader());
        } finally { thread.setContextClassLoader(previous); }
    }

    @Test public void annotationsAndCommentsDoNotHideExtensionlessJava() {
        assertTrue(EmbeddedQueries.javaSource("@Sql(value=\"select ')';\", other=@A(')'))\npublic /* marker */ final\nclass 구매 {}"));
        assertTrue(EmbeddedQueries.javaSource("public @Deprecated\ninterface /* mapper */ Mapper {}"));
        assertTrue(EmbeddedQueries.javaSource("import static /* note */ x.Tools.*;"));
        assertTrue(EmbeddedQueries.javaSource("@interface Query {}"));
        assertTrue(EmbeddedQueries.javaSource("@Text(\"\"\"\nselect 1; /* ) */\n\"\"\") record R(int n) {}"));
        assertFalse(EmbeddedQueries.javaSource("@setup.sql;\nclass Example {}"));
        assertFalse(EmbeddedQueries.javaSource("@setup.sql -- class Example {}"));
        assertFalse(EmbeddedQueries.javaSource("@Hints(\"class Example {}\") SELECT 1"));
        assertFalse(EmbeddedQueries.javaSource("@A(/* unterminated class X {}"));
    }

    @Test public void multilineCandidatesRetainPhysicalPositionsAndStayReadOnly() {
        String text="read: SELECT price\r\n  FROM ledger;\nwrite: UPDATE ledger\n SET price=?;\n"+
                "fragment: JOIN accounts\r\n ON accounts.id=ledger.id";
        List<UnitPlan> units=EmbeddedQueries.candidates(text);
        assertEquals(3,units.size());
        assertEquals(text.indexOf("SELECT"),units.get(0).offset);
        assertEquals(text.indexOf("UPDATE"),units.get(1).offset);
        assertEquals(text.indexOf("JOIN"),units.get(2).offset);
        assertTrue(units.stream().allMatch(unit->unit.edits.isEmpty()));
        StringBuilder modifiers=new StringBuilder();
        for (int i=0;i<20000;i++) modifiers.append("public ");
        assertFalse(EmbeddedQueries.javaSource("SELECT $$\nclass Example {}\n$$ AS txt"));
        assertFalse(EmbeddedQueries.javaSource("@setup.sql;\nclass Example {}"));
        assertTrue(EmbeddedQueries.javaSource("/* note */ @Deprecated final class 조회 {}"));
        assertFalse(EmbeddedQueries.javaSource(modifiers.toString()));
    }

    @Rule public TemporaryFolder files=new TemporaryFolder();
    private final DialectProfile from=new DialectProfile(Dialect.SQLSERVER,"2022");
    private final DialectProfile to=new DialectProfile(Dialect.POSTGRESQL,"16");

    @Test public void javaAliasPreservesUnchangedUnicodeAndOctalEscapes() throws Exception {
        String spelling="\\u0041\\102";
        String code="class X { void run(java.sql.Connection c) throws Exception { "+
                "c.prepareStatement(\"SELECT CAST(7 AS INT) AS ["+spelling+"]\"); } }";
        List<UnitPlan> plans=new JdbcSource(code).plan(from,to,new SqlEngine());
        assertEquals(1,plans.size());
        UnitPlan plan=plans.get(0);
        assertEquals("",plan.diagnostic);
        assertEquals(1,plan.edits.size());
        assertEquals("["+spelling+"]",plan.edits.get(0).original);
        assertEquals("\\\""+spelling+"\\\"",plan.edits.get(0).replacement);
    }

    @Test public void javaUnicodeTranslationRetainsPhysicalEditBoundaries() throws Exception {
        String slash="\\",escape=slash+"u";
        String alias=escape+"005bA"+slash+"uuu005d";
        String code="class X { String path=\"C:"+slash+slash+"users\"; // note"+escape+"000a"+
                " void run(java.sql.Connection c) throws Exception { c.prepareStatement(\""+
                escape+"0053ELECT CAST(7 AS INT) AS "+alias+"\"); } }";
        List<UnitPlan> plans=new JdbcSource(code).plan(from,to,new SqlEngine());
        assertEquals(1,plans.size());
        assertEquals("",plans.get(0).diagnostic);
        assertEquals(1,plans.get(0).edits.size());
        io.utililabs.jsm.source.TextEdit edit=plans.get(0).edits.get(0);
        assertEquals(code.indexOf(alias),edit.range.start);
        assertEquals(alias,edit.range.in(code));
        assertEquals("\\\"A\\\"",edit.replacement);
        String invalid=code.replace(alias,escape+"0X00");
        SqlEngine engine=new SqlEngine();
        List<UnitPlan> rejected=new FileExtractors(from,to,engine,new ScriptPlanner(engine))
                .plan("java",invalid,"java",Collections.emptyList(),"","",symbol->{});
        assertEquals(1,rejected.size());
        assertEquals(invalid.indexOf(escape+"0X00"),rejected.get(0).offset);
        assertEquals(-1,rejected.get(0).sqlUnits);
        assertTrue(rejected.get(0).edits.isEmpty());
        assertEquals("JAVA_UNICODE_TRANSLATION_REQUIRED",
                assertThrows(IllegalArgumentException.class,()->new JdbcSource(invalid)).getMessage());
    }

    @Test public void xmlCandidateSpansAdjacentTextButNeverOtherElements() throws Exception {
        String xml="<doc><q>SE<![CDATA[LE]]>CT 1; &#83;<![CDATA[ELECT 2;]]></q>"+
                "<q>SEL</q><q>ECT 3;</q><q>SEL<!--SELECT 4;-->ECT 5;</q></doc>";
        List<UnitPlan> plans=new MapperXml(xml).embedded();
        assertEquals(2,plans.size());
        assertEquals(xml.indexOf("SE<"),plans.get(0).offset);
        assertEquals(xml.indexOf("&#83;"),plans.get(1).offset);
        assertTrue(plans.stream().allMatch(item->item.edits.isEmpty()));
    }

    @Test public void unconsumedJavaConcatenationsKeepSqlLexicalStateAndOffsets() throws Exception {
        String code="class X { String value=(\"SEL\" + \"ECT 1; \") + /* source */ "+
                "\"-- \" + \"SELECT 2;\" + \"\\nSEL\" + \"ECT 3;\"; }";
        List<UnitPlan> plans=new JdbcSource(code).plan(from,to,new SqlEngine());
        assertEquals(2,plans.size());
        assertEquals(code.indexOf("SEL"),plans.get(0).offset);
        assertEquals(code.lastIndexOf("SEL"),plans.get(1).offset);
        for (UnitPlan plan:plans) {
            assertEquals("JAVA_SQL_CONSUMER_REQUIRED",plan.diagnostic);
            assertTrue(plan.edits.isEmpty());
        }
    }

    @Test public void decodedNamesAndMultipleExpressionsRetainHostOffsets() throws Exception {
        String body=":select 1 FROM hidden; @select 2 FROM hidden; pkg.select(3); SELECT :arg; SELECT 4 FROM t";
        String code="class X { String text=\""+body+"\"; }";
        List<UnitPlan> plans=new JdbcSource(code).plan(from,to,new SqlEngine());
        assertEquals(2,plans.size());
        assertEquals(code.indexOf("SELECT :arg"),plans.get(0).offset);
        assertEquals(code.indexOf("SELECT 4"),plans.get(1).offset);
        for (UnitPlan plan:plans) {
            assertEquals("JAVA_SQL_CONSUMER_REQUIRED",plan.diagnostic);
            assertTrue(plan.edits.isEmpty());
        }
    }

    @Test public void discoveryBudgetSpansAllXmlValues() throws Exception {
        SqlEngine engine=new SqlEngine();
        FileExtractors files=new FileExtractors(from,to,engine,new ScriptPlanner(engine));
        StringBuilder xml=new StringBuilder("<cfg>");
        for (int i=0;i<3;i++) {
            xml.append("<value>");
            for (int j=0;j<3000;j++) xml.append("SELECT 1;");
            xml.append("</value>");
        }
        String text=xml.append("</cfg>").toString();
        List<UnitPlan> plans=files.plan("xml",text,"xml",Collections.emptyList(),"","",symbol->{});
        assertEquals(8193,plans.size());
        UnitPlan limit=plans.get(8192);
        assertEquals("EMBEDDED_CANDIDATE_LIMIT",limit.diagnostic);
        assertTrue(text.startsWith("SELECT 1",limit.offset));
        assertTrue(limit.edits.isEmpty());
    }

    @Test public void malformedSuffixDoesNotReactivateCommentsOrShiftMultilineCandidates() throws Exception {
        SqlEngine engine=new SqlEngine();
        FileExtractors files=new FileExtractors(from,to,engine,new ScriptPlanner(engine));
        for (String fragment:Arrays.asList("WHERE\r\n 고객번호 = :id","HAVING\n 합계 > 0","ORDER\n BY\n 고객번호",
                "SELECT\n 고객번호 FROM 고객","JOIN 고객\tON 고객.id = t.id")) {
            String source="/* SELECT 7 FROM hidden */\r\nfragment = "+fragment+"; /* SELECT 8 FROM hidden";
            List<UnitPlan> plans=files.plan("custom",source,"any",Collections.emptyList(),"","",symbol->{});
            assertEquals(fragment,1,plans.size());
            assertEquals(source.indexOf(fragment),plans.get(0).offset);
            assertTrue(plans.get(0).edits.isEmpty());
            assertThrows(SqlProblem.class,()->SqlLexer.discoveryView(source,from,true));
        }
        String broken="/* SELECT 1 FROM hidden */ 'SELECT 2 FROM hidden' ; SELECT 3 FROM live; 'SELECT 4 FROM hidden";
        String view=SqlLexer.discoveryView(broken,from,true,true);
        assertEquals(broken.length(),view.length());
        assertEquals(broken.indexOf("SELECT 3"),view.indexOf("SELECT"));
        assertFalse(view.contains("hidden"));
    }

    @Test public void clauseDiscoveryUsesDialectTriviaBeforeRequiringBy() throws Exception {
        SqlEngine engine=new SqlEngine();
        FileExtractors files=new FileExtractors(from,to,engine,new ScriptPlanner(engine));
        for (String fragment:Arrays.asList("ORDER/* 정렬 */BY id","GROUP -- 집계\r\n BY dept")) {
            String source="설정 = "+fragment;
            List<UnitPlan> plans=files.plan("custom",source,"any",Collections.emptyList(),"","",symbol->{});
            assertEquals(1,plans.size());
            assertEquals(source.indexOf(fragment),plans.get(0).offset);
            assertEquals("EMBEDDED_SQL_CONTEXT_REQUIRED",plans.get(0).diagnostic);
            assertTrue(plans.get(0).edits.isEmpty());
        }
        for (String text:Arrays.asList("order byline","group /* BY */ value","/* group by hidden */"))
            assertTrue(files.plan("custom",text,"any",Collections.emptyList(),"","",symbol->{}).isEmpty());
    }

    @Test public void decodedCandidatesExcludeProtectedSqlWithoutMovingCoordinates() throws Exception {
        SqlEngine engine=new SqlEngine();
        FileExtractors files=new FileExtractors(from,to,engine,new ScriptPlanner(engine));
        String body="/* SELECT 3 FROM hidden */ 'SELECT 4 FROM hidden' ; SELECT 7 FROM live";
        Map<String,String> fixtures=new LinkedHashMap<>();
        fixtures.put("java","class C { String report=\""+body+"\"; }");
        fixtures.put("xml","<cfg><text>"+body+"</text></cfg>");
        fixtures.put("json","{\"sql\":\""+body+"\"}");
        fixtures.put("properties","sql="+body);
        fixtures.put("yaml","sql: \""+body+"\"");
        for (Map.Entry<String,String> file:fixtures.entrySet()) {
            List<UnitPlan> plans=files.plan(file.getKey(),file.getValue(),file.getKey(),Collections.emptyList(),"","",symbol->{});
            assertEquals(file.getKey(),1,plans.size());
            assertEquals(file.getKey(),file.getValue().indexOf("SELECT 7"),plans.get(0).offset);
            assertTrue(plans.get(0).edits.isEmpty());
        }
        String conditional="/*!50712 SELECT 1 FROM t */";
        assertEquals(conditional,SqlLexer.discoveryView(conditional,new DialectProfile(Dialect.MYSQL,"8.0.36"),true));
        assertTrue(SqlLexer.discoveryView(conditional,new DialectProfile(Dialect.MARIADB,"10.11"),true).trim().isEmpty());
    }

    @Test public void uncertainCommentIsNotACountedStatementOrAFileWideFailure() throws Exception {
        SqlEngine engine=new SqlEngine();
        FileExtractors files=new FileExtractors(new DialectProfile(Dialect.MYSQL,"8.0"),
                new DialectProfile(Dialect.POSTGRESQL,"16"),engine,new ScriptPlanner(engine));
        String body="/*!80015 SELECT 3 FROM uncertain */; SELECT 7 FROM live";
        Map<String,String> fixtures=new LinkedHashMap<>();
        fixtures.put("java","class C { String report=\""+body+"\"; }");
        fixtures.put("xml","<cfg><text>"+body+"</text></cfg>");
        fixtures.put("json","{\"sql\":\""+body+"\"}");
        fixtures.put("properties","sql="+body);
        fixtures.put("yaml","sql: \""+body+"\"");
        for (Map.Entry<String,String> file:fixtures.entrySet()) {
            List<UnitPlan> plans=files.plan(file.getKey(),file.getValue(),file.getKey(),Collections.emptyList(),"","",symbol->{});
            assertEquals(file.getKey(),2,plans.size());
            assertEquals("EXECUTABLE_COMMENT_PROFILE_REQUIRED",plans.get(0).diagnostic);
            assertEquals(file.getValue().indexOf("/*!"),plans.get(0).offset);
            assertEquals(file.getValue().indexOf("SELECT 7"),plans.get(1).offset);
            for (UnitPlan plan:plans) {
                assertEquals(-1,plan.sqlUnits);
                assertTrue(plan.edits.isEmpty());
            }
        }
    }

    @Test public void numberedBindingsFollowExecutableCommentsAndPhysicalOffsets() throws Exception {
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0.36");
        String prefix="SELECT ':inside', ? /* ?2 */ ";
        for (String bind:new String[]{"?1",":id"}) {
            String sql=prefix+"/*!50712 , "+bind+" */";
            assertEquals(sql.lastIndexOf(bind),SqlLexer.firstExplicitBind(sql,mysql));
            assertEquals(-1,SqlLexer.firstExplicitBind(sql.replace("50712","90000"),mysql));
            assertEquals(prefix.length(),assertThrows(SqlProblem.class,()->SqlLexer.firstExplicitBind(
                    sql.replace("50712","80015"),new DialectProfile(Dialect.MYSQL,"8.0"))).offset);
        }
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        String query="SELECT $$ :name ?1 $$, x::text, $1";
        assertEquals(query.indexOf("$1"),SqlLexer.firstExplicitBind(query,pg));
        SqlLexer stream=new SqlLexer(query,pg,SqlLexer.Templates.NONE);
        StringBuilder copy=new StringBuilder();
        while (stream.hasNextToken()) copy.append(stream.nextToken().span.in(query));
        assertEquals(query,copy.toString());
        assertEquals(query.length(),assertThrows(SqlProblem.class,stream::nextToken).offset);
    }

    @Test public void activeCommentDiscoverySharesLiteralAndMarkerBoundaries() throws Exception {
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0.36");
        String input="/*!50712 SELECT 'SELECT ? FROM hidden', `SELECT name FROM t`, ? FROM live */ SELECT 2";
        String view=SqlLexer.discoveryView(input,mysql,true);
        assertEquals(input.length(),view.length());
        assertFalse(view.contains("hidden"));
        assertFalse(view.contains("name"));
        assertEquals(input.indexOf("? FROM live"),SqlLexer.firstJdbcMarker(input,mysql));
        assertEquals(input.indexOf("SELECT 2"),view.indexOf("SELECT 2"));
        String uncertain=input.replace("50712","80015");
        java.util.List<SqlProblem> issues=new java.util.ArrayList<>();
        String visible=SqlLexer.discoveryView(uncertain,new DialectProfile(Dialect.MYSQL,"8.0"),true,true,issues::add);
        assertEquals(1,issues.size());
        assertEquals("EXECUTABLE_COMMENT_PROFILE_REQUIRED",issues.get(0).getMessage());
        assertEquals(0,issues.get(0).offset);
        assertEquals("SELECT 2",visible.trim());
        String inactive=input.replace("50712","90000");
        assertEquals(-1,SqlLexer.firstJdbcMarker(inactive,mysql));
        assertEquals("SELECT 2",SqlLexer.discoveryView(inactive,mysql,true).trim());
    }

    @Test public void discoverNestedContentWithNoExtensionContract() throws Exception {
        Path root=files.newFolder("project").toPath(), nested=Files.createDirectories(root.resolve("module/src"));
        String sql="SELECT CAST(7 AS INT) AS [OrderId]";
        write(nested,"no-extension",sql);
        write(nested,"statements.unknown","[query]\nbody=\""+sql+"\"\nend");
        write(nested,"custom.xml","<settings><!-- SELECT x FROM hidden --><config sql=\""+sql+"\"/></settings>");
        write(nested,"jdbc-template","/* source */ @Deprecated final class 조회 {"+
                "void run(java.sql.Connection c) throws Exception { c.prepareStatement(\""+sql+"\"); }}");
        write(nested,"Account.src","import java.sql.Connection;\nclass Account {void load(Connection c) throws Exception {"+
                "String s=\""+sql+"\"; c.prepareStatement(s); } }");
        write(nested,"mapper-a.any","<mapper namespace='x'><select id='a'>"+sql+"</select></mapper>");
        write(nested,"mapper-b.any","<sqlMap namespace='x'><select id='b'>SELECT\n CAST(7 AS INT) AS [OrderId]</select></sqlMap>");
        write(nested,"notes.any","ordinary text without a query");
        try (JsmSession session=Jsm.open()) {
            MigrationRequest.Builder builder=MigrationRequest.builder().source(root).from("sqlserver").to("postgresql");
            MigrationResult result=session.convert(builder.build());
            Map<String,String> states=new HashMap<>();
            for (MigrationResult.Entry item:result.getPlan()) states.put(Paths.get(item.path).getFileName().toString(),item.status);
            for (String name:Arrays.asList("no-extension","Account.src","jdbc-template","mapper-a.any","mapper-b.any"))
                assertEquals(name,"READY_STATIC",states.get(name));
            assertEquals("NO_SQL",states.get("notes.any"));
            assertEquals(2,result.getDiagnostics().size());
            for (Diagnostic d:result.getDiagnostics()) {
                assertEquals("EMBEDDED_SQL_CONTEXT_REQUIRED",d.code);
                if (d.path.endsWith("statements.unknown")) { assertEquals(2,d.line); assertEquals(7,d.column); }
            }
            for (MigrationResult.Assessment assessment:result.getAssessments()) assertEquals("work-1",assessment.root);
            assertEquals(1,session.convert(builder.extensions(Collections.singleton("XML")).build()).getPlan().size());
            assertThrows(IllegalArgumentException.class,()->builder.extensions(Collections.emptyList()));
            MigrationResult expanded=session.convert(builder.addExtensions(Arrays.asList("aNy","ANY")).build());
            assertEquals(4,expanded.getPlan().size());
            assertEquals(2,expanded.sqlCoverage.ready);
            assertFalse(expanded.getFileTypes().containsKey("module/src/Account.src"));
        }
    }
    @Test public void nativeCallAndUnknownLiteralHaveDistinctEvidence() {
        String s="SELECT CAST(7 AS INT) AS [OrderId]";
        for (String[] call:new String[][]{{"jakarta.persistence.EntityManager","createNativeQuery"},
                {"org.springframework.jdbc.core.JdbcTemplate","queryForList"}}) {
            String java="class X { void read("+call[0]+" db){ db."+call[1]+"(\""+s+"\"); } }";
            List<UnitPlan> units=new JdbcSource(java).plan(from,to,new SqlEngine());
            assertEquals(1,units.size()); assertEquals("",units.get(0).diagnostic); assertEquals(1,units.get(0).edits.size());
        }
        String unknown="class X { String report=\""+s+"\"; /* SELECT id FROM comment */ }";
        List<UnitPlan> candidates=new JdbcSource(unknown).plan(from,to,new SqlEngine());
        assertEquals(1,candidates.size()); assertEquals("JAVA_SQL_CONSUMER_REQUIRED",candidates.get(0).diagnostic);
        assertEquals(unknown.indexOf("SELECT"),candidates.get(0).offset);
    }

    @Test public void absentSchemaOnlyBlocksStatementsNeedingPhysicalOwners() throws Exception {
        String pair="(SELECT CAST(1 AS INT) AS n) b JOIN (SELECT CAST(2 AS INT) AS n) c USING (n)";
        String first="SELECT a.code AS id FROM items a, "+pair;
        String blocked="SELECT n AS id FROM items a, "+pair;
        String last="SELECT u.code AS id FROM "+pair+", other_table u";
        String text=first+";\r\n/* SELECT ignored; */ "+blocked+"; -- preserved ;\r\n"+last+";";
        Path file=files.getRoot().toPath().resolve("owners.sql");
        byte[] source=text.getBytes(StandardCharsets.UTF_8);
        Files.write(file,source);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(file)
                    .from("postgresql").to("sqlserver").build());
            assertEquals(3,result.exitCode());
            assertEquals(3,result.getPlan().size());
            assertEquals("sql-2",result.getDiagnostics().get(0).queryId);
            assertTrue(result.getPlan().get(0).changes>0);
            assertEquals(0,result.getPlan().get(1).changes);
            assertTrue(result.getPlan().get(2).changes>0);
            assertEquals(2,result.getIndependentReadySql());
            assertArrayEquals(source,Files.readAllBytes(file));
        }
    }

    @Test public void unresolvedOwnersCannotHideExecutionInTheRemainingTokens() throws Exception {
        String pair="(SELECT CAST(1 AS INT) AS n) b JOIN (SELECT CAST(2 AS INT) AS n) c USING (n)";
        String head="SELECT a.code AS id FROM items a, "+pair+";\r\n";
        String middle="SELECT n AS id FROM items a, "+pair;
        Path file=files.getRoot().toPath().resolve("dependent.sql");
        try (JsmSession session=Jsm.open()) {
            for (String problem:new String[]{middle+" WHERE external_check()=1",
                    middle.replace("n AS id","n AS id, nextval('seq') AS generated_id"),
                    middle+" FOR UPDATE",middle.replace("n AS id","n AS id, $$; -- $$ AS label")}) {
                byte[] source=(head+problem+";\r\n"+head).getBytes(StandardCharsets.UTF_8);
                Files.write(file,source);
                MigrationResult result=session.convert(MigrationRequest.builder().source(file)
                        .from("postgresql").to("sqlserver").build());
                assertEquals(3,result.exitCode());
                assertEquals(0,result.getIndependentReadySql());
                for (MigrationResult.Entry entry:result.getPlan()) assertEquals(0,entry.changes);
                assertArrayEquals(source,Files.readAllBytes(file));
            }
        }
    }

    @Test public void independentScriptUnitsRetainOnlyVerifiedChanges() throws Exception {
        String first="SELECT CAST(pg_catalog.substr('abcd', 1, 3) AS VARCHAR(3)) AS first_value";
        String unresolved="SELECT CAST(7 AS NUMERIC(40,0)) AS precise_value";
        String last="SELECT CAST(pg_catalog.substr('wxyz', 1, 3) AS VARCHAR(3)) AS final_value";
        String text=first+";\r\n"+unresolved+";\r\n"+last+";\r\n";
        Path file=files.getRoot().toPath().resolve("closed.sql");
        Files.write(file,text.getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(file).from("postgresql").to("sqlserver").build());
            assertEquals(3,result.exitCode());
            assertEquals(3,result.getPlan().size());
            assertEquals("TARGET_DECIMAL_DOMAIN_LOSS",result.getDiagnostics().get(0).code);
            assertEquals("sql-2",result.getDiagnostics().get(0).queryId);
            assertTrue(result.getPlan().get(0).changes>0);
            assertEquals(0,result.getPlan().get(1).changes);
            assertTrue(result.getPlan().get(2).changes>0);
            assertArrayEquals(text.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(file));
        }
        ScriptPlanner.Analysis unsafe=new ScriptPlanner().inspect(first+";\n"+
                "SELECT CAST(7 AS NUMERIC(70,0)) AS precise_value --hidden\n;\n"+last+";",
                to,new DialectProfile(Dialect.MYSQL,"8.0.37"));
        assertFalse(unsafe.aggregate.diagnostic.isEmpty());
        assertTrue(unsafe.verifiedEdits.isEmpty());
    }

    @Test public void generatedOrmFollowsResolvedFactoriesAndLockFamilies() {
        SqlEngine engine=new SqlEngine();
        for (String api:Arrays.asList("javax.persistence","jakarta.persistence")) {
            String other=api.startsWith("javax")?"jakarta.persistence":"javax.persistence";
            String source="class X { void run("+api+".EntityManagerFactory factory, Builder local){"+
                    "var em=factory.createEntityManager(); var builder=em.getCriteriaBuilder(); "+
                    "em.createQuery(builder.createQuery(X.class)).setLockMode("+api+".LockModeType.NONE);"+
                    "em.createQuery(builder.createQuery(X.class)).setLockMode("+other+".LockModeType.NONE);"+
                    "var q=new com.querydsl.jpa.impl.JPAQueryFactory(em); q.selectFrom(x).fetch();"+
                    "q.delete(x).where(test).execute(); local.createEntityManager().createQuery(builder.createQuery(X.class));"+
                    "new demo.JPAQueryFactory(em).selectFrom(x).fetch(); }}";
            Map<String,Integer> observed=new HashMap<>();
            for (UnitPlan item:new JdbcSource(source).plan(from,to,engine)) {
                assertTrue(item.edits.isEmpty());
                observed.merge(item.diagnostic,1,Integer::sum);
            }
            assertEquals(observed.toString(),3,observed.size());
            assertEquals(Integer.valueOf(2),observed.get("ORM_CRITERIA_SQL_REQUIRED"));
            assertEquals(Integer.valueOf(2),observed.get("ORM_QUERYDSL_SQL_REQUIRED"));
            assertEquals(Integer.valueOf(1),observed.get("ORM_LOCK_CONTRACT_REQUIRED"));
        }
    }

    @Test public void queryDslSqlReadersRetainTheirDeclaredOwnerAcrossAliases() throws Exception {
        String code="class X { void run(com.querydsl.jpa.sql.JPASQLQuery<String> q,"+
                "com.querydsl.sql.ProjectableSQLQuery<?,?> sql,com.querydsl.jpa.impl.AbstractJPAQuery<?,?> jpa,"+
                "com.querydsl.core.Fetchable<String> unknown,demo.JPASQLQuery local) {"+
                "var rows=q; rows.where(predicate).fetchFirst(); sql.fetch(); jpa.fetchOne();"+
                "new com.querydsl.jpa.sql.JPASQLQuery(em,templates).select(id).from(table).fetch();"+
                "unknown.fetch(); local.where(p).fetch(); q.execute(); sql.fetch(1); }}";
        List<UnitPlan> units=new JdbcSource(code).plan(from,to,new SqlEngine());
        assertEquals(4,units.size());
        for (UnitPlan unit:units) {
            assertEquals("ORM_QUERYDSL_SQL_REQUIRED",unit.diagnostic);
            assertEquals(-1,unit.sqlUnits);
            assertTrue(unit.edits.isEmpty());
        }
    }

    @Test public void queryDslWritesRequireACompatibleReceiverAndClause() throws Exception {
        SqlEngine engine=new SqlEngine();
        String java="class X { void run(com.querydsl.sql.SQLQueryFactory f, com.querydsl.jpa.impl.JPAQueryFactory j,"+
                "com.querydsl.sql.dml.SQLInsertClause insert, Builder local) {"+
                "f.insert(q).columns(id).values(1).addBatch().execute();"+
                "insert.set(id,2).executeWithKey(id);"+
                "f.merge(q).keys(id).set(id,3).execute();"+
                "f.delete(q).where(p).addBatch().execute();"+
                "f.update(q).setNull(id).where(p).execute();"+
                "f.update().set(id,2).execute(); f.delete(q).addBatch(1).execute();"+
                "f.insert(q).executeWithKey(); f.merge(q).setNull().execute();"+
                "local.insert(q).values(1).execute(); f.delete(q).set(id,2).execute();"+
                "j.merge(q).execute(); f.update(q).executeWithKeys(); local.run(f.insert(q)).execute(); }}";
        int count=0;
        for (UnitPlan unit:new JdbcSource(java).plan(from,to,engine)) {
            assertEquals("ORM_QUERYDSL_SQL_REQUIRED",unit.diagnostic);
            assertTrue(unit.edits.isEmpty());
            assertEquals(-1,unit.sqlUnits);
            count++;
        }
        assertEquals(5,count);
    }

    @Test public void fluentCriteriaRetainsBuilderFamilyAndOperation() throws Exception {
        DialectProfile from=new DialectProfile(Dialect.SQLSERVER,"2022"),to=new DialectProfile(Dialect.POSTGRESQL,"16");
        for (String api:Arrays.asList("javax.persistence","jakarta.persistence")) {
            String java="class X { void run("+api+".EntityManager em, "+api+".EntityManagerFactory factory, "+
                    api+".criteria.CriteriaDelete<X> deletion, "+api+".criteria.CriteriaBuilder cb) {"+
                    "var manager=em; var rows=cb.createQuery(X.class); var ordered=rows.select(null).where(null).orderBy(null);"+
                    "manager.createQuery(ordered); em.createQuery(deletion.where(null));"+
                    "em.createQuery(factory.getCriteriaBuilder().createTupleQuery().multiselect(null).distinct(true));"+
                    "em.createQuery(cb.createCriteriaUpdate(X.class).set(null,null).where(null));"+
                    "em.createQuery(cb.createCriteriaDelete(X.class).where(null));"+
                    "em.createQuery(cb.createQuery(X.class).from(X.class));"+
                    "em.createQuery(deletion.select(null)); em.createQuery(unknown().where(rows)); }}";
            List<String> reasons=new ArrayList<>();
            for (UnitPlan unit:new JdbcSource(java).plan(from,to,new SqlEngine())) reasons.add(unit.diagnostic);
            assertEquals(api,5,Collections.frequency(reasons,"ORM_CRITERIA_SQL_REQUIRED"));
        }
    }

    @Test public void inferredOrmLocalsRetainOnlyUnambiguousOrigins() throws Exception {
        SqlEngine engine=new SqlEngine();
        DialectProfile from=new DialectProfile(Dialect.SQLSERVER,"2022"),to=new DialectProfile(Dialect.POSTGRESQL,"16");
        String java="class X { void run(com.querydsl.jpa.impl.JPAQueryFactory f, jakarta.persistence.EntityManager em) {"+
                "var builder=(em.getCriteriaBuilder()); var criteria=builder.createQuery(X.class);"+
                "var query=(em.createQuery((criteria))); (query).setHint(\"key\",1);"+
                "var rows=f.selectFrom(null); var alias=(rows); (alias).where(null).fetch();"+
                "var changed=f.selectFrom(null); changed=other(); changed.fetch(); }}";
        List<String> reasons=new ArrayList<>();
        for (UnitPlan unit:new JdbcSource(java).plan(from,to,engine)) reasons.add(unit.diagnostic);
        assertEquals(1,Collections.frequency(reasons,"ORM_QUERYDSL_SQL_REQUIRED"));
        assertTrue(reasons.contains("ORM_CRITERIA_SQL_REQUIRED"));
        assertTrue(reasons.contains("ORM_HINT_CONTRACT_REQUIRED"));
    }

    @Test public void generatedOrmRequiresResolvedOwnersAndKeepsDeclarationsSeparate() throws Exception {
        DialectProfile from=new DialectProfile(Dialect.SQLSERVER,"2022"),to=new DialectProfile(Dialect.POSTGRESQL,"16");
        SqlEngine engine=new SqlEngine();
        String java="import org.springframework.data.jpa.repository.JpaRepository; "+
                "interface Root<T> extends JpaRepository<T,Long> {} interface Mid extends Root<X> {} "+
                "interface Rows extends Mid { X findByCode(int id); } "+
                "interface A extends B { X findByOther(int id); } interface B extends A {} "+
                "class X { void run(com.querydsl.jpa.impl.JPAQueryFactory f, Builder local, jakarta.persistence.EntityManager em){"+
                "f.select(null).from(null).where(null).orderBy(null).fetch();"+
                "f.update(null).set(null,null).where(null).execute();"+
                "local.select(null).from(null).fetch(); f.unsupported().fetch();"+
                "em.createQuery(em.getCriteriaBuilder().createQuery(X.class)).setHint(\"provider.option\",1); }}";
        Map<String,Integer> diagnostics=new HashMap<>();
        for (UnitPlan unit:new JdbcSource(java).plan(from,to,engine)) {
            assertTrue(unit.edits.isEmpty());
            assertEquals(unit.diagnostic,unit.diagnostic.equals("ORM_HINT_CONTRACT_REQUIRED")?0:-1,unit.sqlUnits);
            diagnostics.merge(unit.diagnostic,1,Integer::sum);
        }
        assertEquals(diagnostics.toString(),4,diagnostics.size());
        assertEquals(Integer.valueOf(2),diagnostics.get("ORM_QUERYDSL_SQL_REQUIRED"));
        for (String reason:Arrays.asList("ORM_CRITERIA_SQL_REQUIRED","ORM_HINT_CONTRACT_REQUIRED","ORM_REPOSITORY_SQL_REQUIRED"))
            assertEquals(reason,Integer.valueOf(1),diagnostics.get(reason));
        String orm="<entity-mappings xmlns='https://jakarta.ee/xml/ns/persistence/orm'>"+
                "<named-query name='a'><query>from X</query><lock-mode>READ</lock-mode><hint name='h' value='1'/></named-query>"+
                "<entity class='X'><attributes><id name='id'><generated-value strategy='IDENTITY'/></id></attributes></entity>"+
                "<converter class='XConverter'/></entity-mappings>";
        FileExtractors extractors=new FileExtractors(from,to,engine,new ScriptPlanner(engine));
        Set<String> reasons=new HashSet<>();
        for (UnitPlan declaration:extractors.plan("xml",orm,"xml",Collections.emptyList(),null,null,ignored->{})) {
            assertEquals(0,declaration.sqlUnits);
            assertTrue(declaration.edits.isEmpty());
            reasons.add(declaration.diagnostic);
        }
        assertEquals(new HashSet<>(Arrays.asList("ORM_LOCK_CONTRACT_REQUIRED","ORM_HINT_CONTRACT_REQUIRED",
                "ORM_KEY_GENERATOR_REVIEW","ORM_CUSTOM_TYPE_REVIEW")),reasons);
    }

    @Test public void jpaReceiversAndRepositoriesUseTheNativeSqlPipeline() throws Exception {
        String java="import jakarta.persistence.EntityManager;\n"+
                "import org.springframework.data.jpa.repository.Query;\n"+
                "import org.springframework.data.jpa.repository.JpaRepository;\n"+
                "import org.springframework.data.domain.Page;\n"+
                "@jakarta.persistence.SequenceGenerator(name=\"s\",sequenceName=\"business_seq\") class X {\n"+
                " @jakarta.persistence.PersistenceContext EntityManager em;\n"+
                " @jakarta.persistence.Column(columnDefinition=\"nvarchar(30)\") String name;\n"+
                " void read(jakarta.persistence.criteria.CriteriaBuilder cb, jakarta.persistence.criteria.CriteriaQuery<Integer> query,"+
                " com.querydsl.jpa.impl.JPAQueryFactory qf) {\n"+
                "   this.em.createNativeQuery(\"SELECT CAST(7 AS INT) AS [FieldSql]\");\n"+
                "   EntityManager local=this.em; local.createNativeQuery(\"SELECT CAST(7 AS INT) AS [LocalSql]\");\n"+
                "   em.createQuery(query); cb.function(\"business_function\",Integer.class); qf.selectFrom(null).fetch();\n"+
                " } }\n"+
                "interface Repository extends JpaRepository<X,Long> {\n"+
                " @Query(value=\"SELECT CAST(7 AS INT) AS [Rows]\",countQuery=\"SELECT CAST(7 AS INT) AS [Total]\",nativeQuery=true) Page<Integer> nativePage();\n"+
                " @Query(value=\"SELECT CAST(7 AS INT) AS [Blocked]\",countQuery=\"SELECT\",nativeQuery=true) Page<Integer> blocked();\n"+
                " @Query(value=\"SELECT CAST(7 AS INT) AS [ImplicitCount]\",nativeQuery=true) Page<Integer> noCount();\n"+
                " @Query(\"SELECT e.id FROM Entity e\") List<Long> jpql();\n"+
                " List<X> findByName(String name); }";
        List<UnitPlan> units=new JdbcSource(java).plan(from,to,new SqlEngine());
        List<String> edits=new ArrayList<>(),problems=new ArrayList<>();
        for (UnitPlan unit:units) {
            if (unit.diagnostic.isEmpty()) {
                unit.edits.forEach(edit->edits.add(edit.range.in(java)));
                if (unit.id.startsWith("jpa-repository")) assertEquals(2,unit.sqlUnits);
            } else {
                assertTrue(unit.edits.isEmpty());
                problems.add(unit.diagnostic);
            }
        }
        assertEquals(Arrays.asList("[FieldSql]","[LocalSql]","[Rows]","[Total]"),edits);
        assertTrue(problems.toString(),problems.containsAll(Arrays.asList("ORM_COLUMN_DEFINITION_REVIEW","ORM_KEY_GENERATOR_REVIEW",
                "ORM_CRITERIA_SQL_REQUIRED","ORM_FUNCTION_CONTRACT_REQUIRED","ORM_QUERYDSL_SQL_REQUIRED",
                "ORM_REPOSITORY_SQL_REQUIRED","ORM_REPOSITORY_COUNT_REQUIRED","SQL_PARSE_INCOMPLETE")));
        assertFalse(problems.toString(),problems.contains("JAVA_SQL_CONSUMER_REQUIRED"));

        SqlEngine engine=new SqlEngine();
        FileExtractors extractors=new FileExtractors(from,to,engine,new ScriptPlanner(engine));
        String config="<p:persistence xmlns:p='https://jakarta.ee/xml/ns/persistence'><p:persistence-unit name='unit'>"+
                "<p:properties><p:property name='hibernate.dialect' value='org.hibernate.dialect.SQLServerDialect'/>"+
                "<p:property name='jakarta.persistence.jdbc.password' value='fixture-example'/>"+
                "</p:properties></p:persistence-unit></p:persistence>";
        List<UnitPlan> declarations=extractors.plan("xml",config,"xml",Collections.emptyList(),null,null,ignored->{});
        assertEquals(1,declarations.size());
        assertEquals("ORM_DIALECT_PROFILE_REQUIRED",declarations.get(0).diagnostic);
        assertEquals(0,declarations.get(0).sqlUnits);
        assertTrue(declarations.get(0).edits.isEmpty());
        Path source=files.getRoot().toPath().resolve("Repositories.java");
        Files.write(source,java.getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(source).from("sqlserver").to("postgresql").build());
            assertEquals(3,result.exitCode());
            assertEquals(4,result.getPlan().stream().mapToInt(entry->entry.changes).sum());
            assertTrue(result.getPlan().stream().anyMatch(entry->entry.queryId.startsWith("jpa-repository") &&
                    entry.status.equals("READY_STATIC") && entry.changes==2));
            assertArrayEquals(java.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
        }
    }

    @Test public void nativeResultClassRequiresEvidenceWithoutJavaSourcesOrMapperAliases() throws Exception {
        String sql="SELECT CAST(7 AS INT) AS [OrderId]";
        SqlEngine engine=new SqlEngine();
        FileExtractors extractors=new FileExtractors(from,to,engine,new ScriptPlanner(engine));
        for (String receiver:Arrays.asList("java.lang.Integer","_int","demo.Unknown","java.time.LocalDate")) {
            String xml="<entity-mappings xmlns='https://jakarta.ee/xml/ns/persistence/orm'>"+
                    "<named-native-query name='read' result-class='"+receiver+"'><query>"+sql+
                    "</query></named-native-query></entity-mappings>";
            UnitPlan read=extractors.plan("xml",xml,"xml",Collections.emptyList(),null,null,ignored->{}).get(0);
            boolean supported=receiver.equals("java.lang.Integer");
            assertEquals(receiver,supported?"":"JPA_RESULT_CONTRACT_REQUIRED",read.diagnostic);
            assertEquals(receiver,!supported,read.edits.isEmpty());
        }
        String mapped="<entity-mappings xmlns='https://jakarta.ee/xml/ns/persistence/orm'>"+
                "<named-native-query name='read' result-set-mapping='ids'><query>"+sql+
                "</query></named-native-query><sql-result-set-mapping name='ids'>"+
                "<column-result name='OrderId' class='java.lang.Integer'/>"+
                "</sql-result-set-mapping></entity-mappings>";
        String constructor=mapped.replace("<column-result","<constructor-result target-class='missing.Dto'><column-result")
                .replace("/></sql-result-set-mapping>","/></constructor-result></sql-result-set-mapping>");
        for (String unknown:Arrays.asList(mapped.replace("java.lang.Integer","_int"),constructor)) {
            UnitPlan unit=extractors.plan("xml",unknown,"xml",Collections.emptyList(),null,null,ignored->{}).get(0);
            assertEquals("JPA_RESULT_CONTRACT_REQUIRED",unit.diagnostic);
            assertTrue(unit.edits.isEmpty());
        }
        String source="class X {void read(jakarta.persistence.EntityManager em) {"+
                "var manager=em; Class<Integer> type=Integer.class; manager.createNativeQuery(\""+sql+"\",type);}}";
        UnitPlan valid=new JdbcSource(source).plan(from,to,engine).get(0);
        assertEquals("",valid.diagnostic);
        assertFalse(valid.edits.isEmpty());
        UnitPlan unknown=new JdbcSource(source.replace("Integer.class","demo.Unknown.class").replace("Class<Integer>","Class<?>"))
                .plan(from,to,engine).get(0);
        assertEquals("JPA_RESULT_CONTRACT_REQUIRED",unknown.diagnostic);
        assertTrue(unknown.edits.isEmpty());
    }

    @Test public void oneQueryGraphServesJdbcJpaAndBothMapperFormats() throws Exception {
        String sql="SELECT q.* FROM (SELECT CAST(7 AS INT) AS [OrderId]) q";
        String java="@jakarta.persistence.NamedNativeQuery(name=\"read\",query=\""+sql+"\")\n"+
                "@jakarta.persistence.NamedQuery(name=\"jpql\",query=\"SELECT e.id FROM Entity e\")\n"+
                "class X {void read(java.sql.Connection connection, jakarta.persistence.EntityManager em) throws Exception {"+
                "connection.prepareStatement(\""+sql+"\");em.createQuery(\"SELECT e.id FROM Entity e\");}}";
        String orm="<o:entity-mappings xmlns:o='https://jakarta.ee/xml/ns/persistence/orm'>"+
                "<o:named-query name='jpql'><o:query>SELECT e.id FROM Entity e</o:query></o:named-query>"+
                "<o:named-native-query name='read'><o:query><![CDATA["+sql+"]]></o:query></o:named-native-query></o:entity-mappings>";
        String mybatis="<mapper namespace='m'><select id='read'>"+sql+"</select></mapper>";
        String ibatis="<sqlMap namespace='i'><select id='read'>"+sql+"</select></sqlMap>";
        SqlEngine engine=new SqlEngine();
        FileExtractors extractors=new FileExtractors(from,to,engine,new ScriptPlanner(engine));
        List<UnitPlan> javaUnits=new JdbcSource(java).plan(from,to,engine);
        assertEquals(2,javaUnits.size());
        for (UnitPlan item:javaUnits) {
            assertEquals("",item.diagnostic);
            assertEquals("[OrderId]",item.edits.get(0).range.in(java));
            assertEquals("\\\"OrderId\\\"",item.edits.get(0).replacement);
        }
        for (String xml:Arrays.asList(orm,mybatis,ibatis)) {
            List<UnitPlan> edits=extractors.plan("xml",xml,"xml",Collections.emptyList(),null,null,ignored->{});
            assertEquals(1,edits.size());
            assertEquals(edits.get(0).diagnostic,1,edits.get(0).edits.size());
            assertEquals("[OrderId]",edits.get(0).edits.get(0).range.in(xml));
            assertEquals("\"OrderId\"",edits.get(0).edits.get(0).replacement);
        }
    }
    @Test public void bindingsMustAgreeAtEachExecutionAndAlongFluentCalls() {
        String sql="SELECT CAST(? AS INT) AS [number]";
        String java="class Reader {Object read(java.sql.Connection c,int id) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\""+sql+"\");"+
                "p.setInt(1,id);p.executeQuery();p.clearParameters();p.setInt(1,7);return p.executeQuery();}}";
        assertEquals("",new JdbcSource(java).plan(from,to,new SqlEngine()).get(0).diagnostic);
        for (String broken:Arrays.asList(java.replace("p.setInt(1,7);",""),java.replace("p.setInt(1,7)","p.setLong(1,7)"),
                java.replace("p.setInt(1,7)","if(id>0) p.setInt(1,7)"))) {
            UnitPlan plan=new JdbcSource(broken).plan(from,to,new SqlEngine()).get(0);
            assertFalse(plan.diagnostic.isEmpty());
            assertTrue(plan.edits.isEmpty());
        }
        String jpa="class Reader {Object read(jakarta.persistence.EntityManager em,int id) {"+
                "return em.createNativeQuery(\""+sql+"\").setParameter(1,id).getSingleResult();}}";
        assertEquals("",new JdbcSource(jpa).plan(from,to,new SqlEngine()).get(0).diagnostic);
        assertEquals("CAST_RANGE_OR_TYPE_REQUIRED",new JdbcSource(jpa.replace("int id","long id"))
                .plan(from,to,new SqlEngine()).get(0).diagnostic);
    }

    @Test public void typedSettersFeedValueRangeWithoutExecutingJava() {
        String java="import java.sql.Connection; class X {void read(Connection c, int value) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DECIMAL(10,0)) AS [OrderId]\");"+
                "p.setInt(1,value); p.executeQuery(); }}";
        UnitPlan ok=new JdbcSource(java).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",ok.diagnostic); assertEquals(1,ok.edits.size());
        String widened=java.replace("setInt(","setLong(");
        assertEquals("",new JdbcSource(widened).plan(from,to,new SqlEngine()).get(0).diagnostic);
        UnitPlan loss=new JdbcSource(widened.replace("int value","long value")).plan(from,to,new SqlEngine()).get(0);
        assertEquals("CAST_VALUE_DOMAIN_REQUIRED",loss.diagnostic); assertTrue(loss.edits.isEmpty());
        UnitPlan branch=new JdbcSource(java.replace("p.setInt","if(value>0) p.setInt")).plan(from,to,new SqlEngine()).get(0);
        assertEquals("BIND_TYPE_AND_NULLABILITY_REQUIRED",branch.diagnostic);
    }
    @Test public void nestedFormatAndMapperPatternExposeTheirInputDependency() throws Exception {
        String select="SELECT SUBSTR(TRIM(TO_CHAR(CAST(:amount AS NUMBER(9,2)), 'FM000D00')),1,4) AS label FROM src";
        SqlPlan unresolved=new SqlEngine().plan(select,Dialect.ORACLE,Dialect.MYSQL);
        assertEquals("BIND_TYPE_AND_NULLABILITY_REQUIRED",unresolved.diagnostic);
        assertEquals(select.indexOf(":amount"),unresolved.offset);
        assertEquals("BIND → CAST → TO_CHAR → TRIM → SUBSTR",unresolved.valueFlow);
        String xml="<mapper namespace='m'><select id='find'>SELECT id FROM customers WHERE name LIKE '%' || #{name} || '%'</select></mapper>";
        UnitPlan pattern=new MapperXml(xml).plan(Dialect.ORACLE,Dialect.MYSQL).get(0);
        assertEquals("LIKE_CONCAT_NULL_AND_ESCAPE_REQUIRED",pattern.diagnostic);
        assertEquals(xml.indexOf("#{name}"),pattern.offset);
        assertTrue(pattern.valueFlow.endsWith("LIKE")); assertTrue(pattern.edits.isEmpty());
        String branches=xml.replace("'%' || #{name} || '%'",
                "CASE WHEN id=1 THEN 'X' || '%' ELSE '%' || #{name} END");
        UnitPlan nested=new MapperXml(branches).plan(Dialect.ORACLE,Dialect.MYSQL).get(0);
        assertEquals("LIKE_CONCAT_NULL_AND_ESCAPE_REQUIRED",nested.diagnostic);
        assertEquals(branches.indexOf("#{name}"),nested.offset);
        assertTrue(nested.valueFlow.contains("CONCAT_OPERATOR"));
        assertTrue(nested.valueFlow.endsWith("CASE → LIKE"));
        assertTrue(nested.edits.isEmpty());
        String bind=xml.replace("SELECT id","<bind name='p' value=\"'%' + name + '%'\"/>SELECT id");
        assertEquals("MYBATIS_OGNL_BIND_SCOPE_REQUIRED",new MapperXml(bind).plan(Dialect.ORACLE,Dialect.MYSQL).get(0).diagnostic);
        String ibatis="<sqlMap><select id='q'>select 1 -- old\n, 2</select></sqlMap>";
        assertEquals("IBATIS_TEXT_NORMALIZATION_REQUIRED",new MapperXml(ibatis).plan(Dialect.SQLSERVER,Dialect.MYSQL).get(0).diagnostic);
    }
    private static void write(Path folder,String name,String text) throws Exception {
        Files.write(folder.resolve(name),text.getBytes(StandardCharsets.UTF_8));
    }

    @Test public void predicateInputsRetainNestedFormatRoles() throws Exception {
        String data="TO_DATE(SUBSTR(TRIM(?),1,8),'YYYYMMDD')";
        String[] conditions={"dt BETWEEN NULL AND "+data,"dt IN (NULL,"+data+")",data+" IS NOT NULL"};
        for (String predicate:conditions) {
            String sql="SELECT id FROM t WHERE "+predicate;
            SqlPlan plan=new SqlEngine().plan(sql,Dialect.ORACLE,Dialect.POSTGRESQL);
            assertEquals(plan.valueFlow,"FORMAT_APPLICATION_INPUT_REQUIRED",plan.diagnostic);
            assertEquals(sql.indexOf('?'),plan.offset);
            assertTrue(plan.valueFlow,plan.valueFlow.contains("BIND → TRIM → SUBSTR → FORMATTED_DATA_ARGUMENT"));
            assertEquals("UNKNOWN",plan.inputYear.name());
            assertEquals(sql,plan.candidate);
            String masked=sql.replace("'YYYYMMDD'","?");
            SqlPlan mask=new SqlEngine().plan(masked,Dialect.ORACLE,Dialect.POSTGRESQL);
            assertEquals("FORMAT_RUNTIME_MASK_DOMAIN_REQUIRED",mask.diagnostic);
            assertEquals(masked.lastIndexOf('?'),mask.offset);
        }
    }

    @Test public void runtimeFormatIsADifferentArgumentFromTheDataOnAllProfiles() throws Exception {
        String[] functions={"TO_DATE","TO_DATE","STR_TO_DATE","STR_TO_DATE","FORMAT","TO_DATE"};
        for (Dialect db:Dialect.values()) {
            String sql="SELECT "+functions[db.ordinal()]+"(?, ?) AS result";
            SqlPlan plan=new SqlEngine().plan(sql,db,db==Dialect.POSTGRESQL?Dialect.MYSQL:Dialect.POSTGRESQL);
            assertEquals(db.name(),"FORMAT_RUNTIME_MASK_DOMAIN_REQUIRED",plan.diagnostic);
            assertEquals(sql,plan.candidate);
            assertEquals(sql.lastIndexOf('?'),plan.offset);
            assertTrue(plan.valueFlow.contains("BIND → DB_FORMAT_ARGUMENT"));
        }
        String xml="<mapper namespace='m'><select id='find'>SELECT id FROM T WHERE DT >= TO_DATE(#{data}, 'YYYYMMDD')</select></mapper>";
        UnitPlan plan=new MapperXml(xml).plan(Dialect.ORACLE,Dialect.MYSQL).get(0);
        assertEquals("FORMAT_APPLICATION_INPUT_REQUIRED",plan.diagnostic);
        assertEquals(xml.indexOf("#{data}"),plan.offset);
        assertTrue(plan.edits.isEmpty());
    }
}
