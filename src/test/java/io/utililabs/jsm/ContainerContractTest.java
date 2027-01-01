package io.utililabs.jsm;

import io.utililabs.jsm.extract.*;
import io.utililabs.jsm.sql.*;
import io.utililabs.jsm.source.*;
import io.utililabs.jsm.api.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;
import java.io.ByteArrayInputStream;
import java.io.StringReader;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.*;
import org.apache.ibatis.scripting.xmltags.XMLLanguageDriver;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.type.IntegerTypeHandler;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class ContainerContractTest {
    @Test public void oneShotCancellationDuringJavaLexingSurvivesParserRecovery() {
        String source="class Sample { /*"+String.join("",Collections.nCopies(20000,"a"))+"*/ }";
        java.util.concurrent.atomic.AtomicBoolean fired=new java.util.concurrent.atomic.AtomicBoolean();
        Runnable parse=SqlEngine.analysisWorker(()->new JdbcSource(source),()->{
            for (StackTraceElement frame:Thread.currentThread().getStackTrace())
                if (frame.getClassName().equals("com.github.javaparser.JavaParser"))
                    return fired.compareAndSet(false,true);
            return false;
        });
        assertThrows(java.util.concurrent.CancellationException.class,parse::run);
        assertTrue(fired.get());
        new JdbcSource("class Next {}");
    }

    @Test public void trimExpansionRejectsOversizedIntermediateBeforeMaterialization() throws Exception {
        String padding=String.join("",Collections.nCopies(16384," "));
        String include="<include refid='pad'/>";
        String sql="SELECT CAST(7 AS INT) AS [v]";
        String xml="<mapper namespace='m'><sql id='pad'>"+padding+"</sql><select id='expanded'><trim>"+
                String.join("",Collections.nCopies(256,include))+sql+"</trim></select>"+
                "<select id='independent'>"+sql+"</select></mapper>";
        Path file=Files.write(files.getRoot().toPath().resolve("trim.xml"),xml.getBytes(StandardCharsets.UTF_8));
        int maximum=Runtime.getRuntime().maxMemory()/32L<4194304?8388608:4194304;
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(file).from("sqlserver").to("postgresql")
                    .limits(Limits.builder().maxFileBytes(maximum).build()).build());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("TEMPLATE_VARIANT_LIMIT")));
            assertTrue(result.getPlan().stream().anyMatch(e->e.queryId.equals("independent") && e.changes>0));
        }
    }

    @Test public void repeatedIncludesChargeOnlyActualAppendBoundaries() throws Exception {
        String part="/*"+String.join("",Collections.nCopies(320,"x"))+"*/";
        String query="SELECT CAST(7 AS INT) AS [v]";
        String include="<include refid=\"padding\"/>";
        String xml="<mapper namespace=\"m\"><sql id=\"padding\">"+part+"</sql>"+
                "<select id=\"expanded\">"+query+include+include+include+"</select>"+
                "<select id=\"independent\">"+query+"</select></mapper>";
        int actual=query.length()+3*(1+part.length());
        assertTrue(xml.length()<actual-1);
        Path file=Files.write(files.getRoot().toPath().resolve("reuse.xml"),xml.getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            MigrationRequest.Builder input=MigrationRequest.builder().source(file).from("sqlserver").to("postgresql");
            MigrationResult boundary=session.convert(input.limits(Limits.builder().maxFileBytes(actual).build()).build());
            assertFalse(boundary.getDiagnostics().stream().anyMatch(d->d.code.equals("TEMPLATE_VARIANT_LIMIT")));
            MigrationResult over=session.convert(input.limits(Limits.builder().maxFileBytes(actual-1).build()).build());
            assertTrue(over.getDiagnostics().stream().anyMatch(d->d.code.equals("TEMPLATE_VARIANT_LIMIT")));
            assertTrue(over.getPlan().stream().anyMatch(e->e.queryId.equals("independent") && e.changes>0));
        }
    }

    @Test public void java21PatternSwitchRetainsSourceAndRejectsIncompleteArms() {
        String source="import java.sql.Connection; record Query(Object key) {"+
                "void read(Connection c) throws Exception {c.prepareStatement(switch(key) {"+
                "case String s when s.isEmpty() -> \"SELECT CAST(1 AS INT) AS [X]\";"+
                "case null, default -> \"SELECT CAST(2 AS INT) AS [Y]\";});}}";
        UnitPlan valid=new JdbcSource(source).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",valid.diagnostic);
        assertEquals(2,valid.javaPaths);
        assertEquals(2,valid.edits.size());
        assertEquals("[Y]",valid.edits.get(1).range.in(source));
        String broken=source.replace("default ->","default -> ->");
        assertEquals("JAVA_PARSE_INCOMPLETE",assertThrows(IllegalArgumentException.class,
                ()->new JdbcSource(broken)).getMessage());
    }

    @Test public void brokenHostsKeepBothFailureAndCandidateWithoutEdits() throws Exception {
        Path root=files.getRoot().toPath();
        String sql="SELECT CAST(7 AS INT) AS [tag]";
        Files.write(root.resolve("broken.json"),("{\"sql\":\""+sql+"\"").getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("broken.java"),("class A { String query=\""+sql+"\";").getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("later.sql"),sql.getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("plain.properties"),sql.getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(root).from("sqlserver").to("postgresql").build());
            assertEquals(1,result.progress.ready);
            assertFalse(result.sqlCoverage.complete);
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("JAVA_PARSE_INCOMPLETE")));
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("STRUCTURED_SYNTAX")));
            assertEquals(3,result.getDiagnostics().stream().filter(d->d.code.equals("EMBEDDED_SQL_CONTEXT_REQUIRED")).count());
            assertTrue(result.getPlan().stream().filter(e->e.path.startsWith("broken")).allMatch(e->e.changes==0));
        }
    }

    @Test public void headerlessStructuredValuesAreLocatedButNotRewritten() throws Exception {
        Path root=files.getRoot().toPath();
        String yaml="# settings\r\nqueries:\r\n  list: \"\\u0053ELECT CAST(7 AS INT) AS [x]\"\r\n";
        String plain="job: CREATE SEQUENCE ticket; job: EXEC dbo.run @id";
        Files.write(root.resolve("unknown"),yaml.getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("notes"),plain.getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(root).from("sqlserver").to("postgresql").build());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.path.endsWith("unknown") &&
                    d.code.equals("STRUCTURED_PATH_REQUIRED") && d.line==3 && d.column==10));
            assertEquals(2,result.getDiagnostics().stream().filter(d->d.code.equals("EMBEDDED_SQL_CONTEXT_REQUIRED")).count());
            assertTrue(result.getPlan().stream().allMatch(e->e.changes==0));
        }
    }

    @Test public void inferStructuredValuesWithoutAuthorizingEdits() throws Exception {
        Path root=files.getRoot().toPath();
        String json="{\r\n  \"query\":\"\\u0053ELECT 1 AS n\"\r\n}";
        String yaml="---\nquery: |\n  CALL billing.run(?)\n";
        Files.write(root.resolve("config.data"),json.getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("service.custom"),yaml.getBytes(StandardCharsets.UTF_8));
        String properties="# 업무\r\nquery.value=\\u0053EL\\\r\n   ECT 1 AS n\r\n";
        Files.write(root.resolve("query.settings"),properties.getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("batch.note"),"job: CREATE SEQUENCE ticket; job: EXEC dbo.run @id".getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(root).from("sqlserver").to("postgresql").build());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("STRUCTURED_PATH_REQUIRED") &&
                    d.line==2 && d.column==12));
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("STRUCTURED_PATH_REQUIRED") &&
                    d.line==3 && d.column==3));
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("STRUCTURED_PATH_REQUIRED") &&
                    d.path.endsWith("query.settings") && d.line==2 && d.column==13));
            assertEquals(2,result.getDiagnostics().stream().filter(d->d.code.equals("EMBEDDED_SQL_CONTEXT_REQUIRED")).count());
            assertTrue(result.getPlan().stream().allMatch(entry->entry.changes==0));
        }
    }

    @Test public void repeatedSharedEditsRequireEveryRenderedOccurrence() throws Exception {
        String ref="<include refid='projection'/>";
        String xml="<mapper namespace='m'><sql id='projection'>CAST(1 AS INT) AS [K]</sql>"+
                "<select id='rows'>SELECT "+ref+" UNION ALL SELECT "+ref+
                "<if test='extra'> UNION ALL SELECT "+ref+"</if></select></mapper>";
        List<UnitPlan> plans=new MapperXml(xml).plan(from,to,new SqlEngine());
        assertEquals(2,plans.size());
        for (UnitPlan part:plans) assertEquals(part.id+" @"+part.offset,"",part.diagnostic);
        assertEquals(1,plans.get(0).edits.size());
        assertEquals(xml.indexOf("[K]"),plans.get(0).edits.get(0).range.start);
        assertTrue(plans.get(1).edits.isEmpty());
        assertEquals(2,plans.get(1).mapperPaths);
    }

    @Test public void repeatedEmptyIncludesConsumeWorkWithoutBlockingIndependentStatements() throws Exception {
        StringBuilder xml=new StringBuilder("<mapper namespace='m'><sql id='q0'></sql>");
        for (int i=1;i<=20;i++) {
            String ref="<include refid='q"+(i-1)+"'/>";
            xml.append("<sql id='q").append(i).append("'>").append(ref).append(ref).append("</sql>");
        }
        xml.append("<select id='expanded'>SELECT <include refid='q20'/> CAST(7 AS INT) AS n</select>")
                .append("<select id='same'>SELECT CAST(7 AS INT) AS n</select><select id='plain'>SELECT CAST(7 AS INT) AS [N]</select></mapper>");
        Path mapper=Files.write(files.getRoot().toPath().resolve("includes.xml"),xml.toString().getBytes(StandardCharsets.UTF_8));
        MigrationRequest request=MigrationRequest.builder().source(mapper).from("sqlserver").to("postgresql").build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request);
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("TEMPLATE_EXPANSION_LIMIT")));
            String entries=result.getPlan().stream().map(e->e.queryId+"="+e.status+"("+e.changes+")")
                    .collect(java.util.stream.Collectors.joining(","));
            assertTrue(entries,result.getPlan().stream().anyMatch(e->e.queryId.equals("plain") && e.changes>0));
            assertTrue(entries,result.getPlan().stream().anyMatch(e->e.queryId.equals("same") && "UNCHANGED".equals(e.status)));
            assertArrayEquals(xml.toString().getBytes(StandardCharsets.UTF_8),Files.readAllBytes(mapper));
        }
    }

    @Test public void expandedIncludeDepthIsLocalToOneConsumer() throws Exception {
        String xml="<mapper namespace='m'><sql id='leaf'>CAST(7 AS INT)</sql>"+
                "<sql id='middle'><include refid='leaf'/></sql>"+
                "<sql id='outer'><include refid='middle'/></sql>"+
                "<select id='deep'>SELECT <include refid='outer'/> AS n</select>"+
                "<select id='same'>SELECT CAST(7 AS INT) AS n</select><select id='plain'>SELECT CAST(7 AS INT) AS [N]</select></mapper>";
        Path mapper=Files.write(files.getRoot().toPath().resolve("depth.xml"),xml.getBytes(StandardCharsets.UTF_8));
        MigrationRequest request=MigrationRequest.builder().source(mapper).from("sqlserver").to("postgresql")
                .limits(Limits.builder().maxParseDepth(3).build()).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request);
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("TEMPLATE_DEPTH_LIMIT")));
            String entries=result.getPlan().stream().map(e->e.queryId+"="+e.status+"("+e.changes+")")
                    .collect(java.util.stream.Collectors.joining(","));
            assertTrue(entries,result.getPlan().stream().anyMatch(e->e.queryId.equals("plain") && e.changes>0));
            assertTrue(entries,result.getPlan().stream().anyMatch(e->e.queryId.equals("same") && "UNCHANGED".equals(e.status)));
        }
    }

    @Rule public TemporaryFolder files=new TemporaryFolder();
    private final DialectProfile from=new DialectProfile(Dialect.SQLSERVER,"2022");
    private final DialectProfile to=new DialectProfile(Dialect.POSTGRESQL,"16");

    @Test public void dynamicIncludesKeepCommentBoundariesAndRuntimeBindings() throws Exception {
        String marker="#{amount,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String xml="<!DOCTYPE mapper PUBLIC '-//mybatis.org//DTD Mapper 3.0//EN' 'https://mybatis.org/dtd/mybatis-3-mapper.dtd'>\r\n"+
                "<mapper namespace='m'><!-- [Keep] -->\r\n"+
                "<sql id='guard'>-- 쿼리 ID 17 SELECT [Inactive]\r\n AND CAST("+marker+" AS INT) = 1</sql>\r\n"+
                "<select id='read' resultType='int'>SELECT CAST("+marker+" AS INT) /* [Inactive] */ AS [Value]\r\n"+
                "WHERE 1=1 <if test='enabled'><include refid='guard'/></if>\r\n"+
                "<choose><when test='extra'>AND CAST("+marker+" AS INT)=2</when>"+
                "<otherwise>AND 1=1 /* 다음 단계 */</otherwise></choose></select></mapper>";
        String patched=patchCommentedMapper(xml);
        Configuration before=mapperConfiguration(xml,null),after=mapperConfiguration(patched,null);
        for (int flags=0;flags<4;flags++) {
            Map<String,Object> params=new HashMap<>();
            params.put("amount",1);
            params.put("enabled",(flags&1)!=0);
            params.put("extra",(flags&2)!=0);
            BoundSql original=before.getMappedStatement("m.read").getBoundSql(params);
            BoundSql candidate=after.getMappedStatement("m.read").getBoundSql(params);
            assertEquals(original.getSql().replace("[Value]","\"Value\""),candidate.getSql());
            assertEquals(1+Integer.bitCount(flags),candidate.getParameterMappings().size());
            for (ParameterMapping binding:candidate.getParameterMappings()) {
                assertEquals("amount",binding.getProperty());
                assertEquals(IntegerTypeHandler.class,binding.getTypeHandler().getClass());
            }
        }
    }

    private String patchCommentedMapper(String xml) throws Exception {
        StringBuilder patched=new StringBuilder(xml);
        List<TextEdit> edits=new ArrayList<>();
        for (UnitPlan unit:new MapperXml(xml).plan(from,to,new SqlEngine())) {
            assertEquals(unit.id,"",unit.diagnostic);
            edits.addAll(unit.edits);
        }
        edits.sort(Comparator.comparingInt((TextEdit edit)->edit.range.start).reversed());
        for (TextEdit edit:edits) {
            assertTrue(edit.matchesSource(xml));
            patched.replace(edit.range.start,edit.range.end,edit.replacement);
        }
        assertEquals(xml.replace("[Value]","\"Value\""),patched.toString());
        return patched.toString();
    }

    @Test public void legacyDynamicCommentsGuardNormalizedBoundariesAndHandlerBindings() throws Exception {
        String marker="#amount,javaType=java.lang.Integer,jdbcType=INTEGER,handler=com.ibatis.sqlmap.engine.type.IntegerTypeHandler#";
        String xml="<!DOCTYPE sqlMap PUBLIC '-//ibatis.apache.org//DTD SQL Map 2.0//EN' 'http://ibatis.apache.org/dtd/sql-map-2.dtd'>\r\n"+
                "<sqlMap namespace='example'><!-- [Keep] -->\r\n<select id='find' parameterClass='map' resultClass='int'>"+
                "SELECT CAST(7 AS INT) /* [Inactive] */ AS [Value] WHERE 1=1\r\n"+
                "<isNotNull property='amount'>-- 쿼리 ID 17 SELECT [Inactive]\r\n AND 7="+marker+"</isNotNull></select></sqlMap>";
        com.ibatis.sqlmap.engine.mapping.statement.MappedStatement unsafe=legacyStatement(xml);
        Map<String,Object> present=Collections.singletonMap("amount",7);
        com.ibatis.sqlmap.engine.scope.StatementScope unsafeScope=legacyScope(unsafe);
        String generated=unsafe.getSql().getSql(unsafeScope,present);
        int comment=generated.indexOf("-- 쿼리 ID"),parameter=generated.indexOf('?',comment);
        assertTrue(generated,comment>=0 && parameter>comment);
        assertFalse(generated.substring(comment,parameter).contains("\n"));
        assertEquals(Collections.singletonList("amount"),legacyBindings(unsafe,unsafeScope,present));
        UnitPlan denied=new MapperXml(xml).plan(from,to,new SqlEngine()).get(0);
        assertEquals("IBATIS_TEXT_NORMALIZATION_REQUIRED",denied.diagnostic);
        assertTrue(denied.edits.isEmpty());

        String guarded=xml.replace("-- 쿼리 ID 17 SELECT [Inactive]","/* 쿼리 ID 17\r\n SELECT [Inactive] */");
        String patched=patchCommentedMapper(guarded);
        com.ibatis.sqlmap.engine.mapping.statement.MappedStatement before=legacyStatement(guarded),after=legacyStatement(patched);
        for (Integer amount:Arrays.asList(null,7)) {
            Map<String,Object> params=Collections.singletonMap("amount",amount);
            com.ibatis.sqlmap.engine.scope.StatementScope a=legacyScope(before),b=legacyScope(after);
            String sql=before.getSql().getSql(a,params);
            assertEquals(sql.replace("[Value]","\"Value\""),after.getSql().getSql(b,params));
            assertEquals(amount==null?Collections.emptyList():Collections.singletonList("amount"),legacyBindings(before,a,params));
            assertEquals(legacyBindings(before,a,params),legacyBindings(after,b,params));
        }
    }

    @Test public void commentEditsCannotCreateAMapperParameter() throws Exception {
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0");
        String sql="SELECT CAST(1 AS DECIMAL(3,0)) AS n --{item}";
        String xml="<mapper namespace='m'><select id='read'>"+sql+"</select></mapper>";
        String java="import org.apache.ibatis.annotations.Select; interface M { @Select(\""+sql+"\") int read(int item); }";
        SqlEngine engine=new SqlEngine();
        SqlPlan raw=engine.plan(sql,to,mysql);
        assertEquals(raw.diagnostic,sql.replace("--","-- "),raw.candidate);
        XMLLanguageDriver driver=new XMLLanguageDriver();
        assertEquals(0,driver.createSqlSource(new Configuration(),sql,Map.class)
                .getBoundSql(Collections.singletonMap("item",1)).getParameterMappings().size());
        assertEquals(1,driver.createSqlSource(new Configuration(),sql.replace("--","#"),Map.class)
                .getBoundSql(Collections.singletonMap("item",1)).getParameterMappings().size());
        assertEquals(0,driver.createSqlSource(new Configuration(),raw.candidate,Map.class)
                .getBoundSql(Collections.singletonMap("item",1)).getParameterMappings().size());
        for (UnitPlan converted:Arrays.asList(new MapperXml(xml).plan(to,mysql,engine).get(0),
                new JdbcSource(java).plan(to,mysql,engine).get(0))) {
            assertEquals("",converted.diagnostic);
            assertEquals(1,converted.edits.size());
        }
        UnitPlan safe=new MapperXml(xml.replace("{item}","item")).plan(to,mysql,engine).get(0);
        assertEquals("",safe.diagnostic);
        assertEquals(1,safe.edits.size());
    }

    @Test public void emptyAlternativeDoesNotDiscardEvidenceFromASibling() throws Exception {
        String xml="<mapper namespace='M'><select id='read'><if test='flag'>"+
                "SELECT CAST(1 AS INT) AS [A]</if></select></mapper>";
        UnitPlan statement=new MapperXml(xml).plan(from,to,new SqlEngine()).get(0);
        assertEquals("EMPTY_TEMPLATE_STATEMENT",statement.diagnostic);
        assertTrue(statement.features.contains(SqlPlan.Feature.CAST));
        assertEquals(2,statement.mapperPaths);
        assertTrue(statement.edits.isEmpty());
    }

    private static String providerAlternatives(String a,String b) {
        return "import org.apache.ibatis.annotations.SelectProvider; public interface M {"+
                "@SelectProvider(Queries.class) int query(boolean flag);"+
                "class Queries { public static String provideSql(boolean flag){return flag?\""+a+"\":\""+b+"\";} }}";
    }

    @Test public void providerCoverageCountsConsumersOnceAcrossFilesAndPaths() throws Exception {
        Path java=files.newFile("M.java").toPath(),sql=files.newFile("other.sql").toPath();
        String a="<script>SELECT CAST(1 AS INT) AS [A] <if test='flag'> WHERE 1=1</if></script>";
        String b="<script>SELECT CAST(2 AS INT) AS [B] <if test='flag'> WHERE 2=2</if></script>";
        Files.write(sql,"SELECT CAST(5 AS INT) AS [Independent]".getBytes(StandardCharsets.UTF_8));
        MigrationRequest request=MigrationRequest.builder().sources(Arrays.asList(java,sql))
                .from("sqlserver").to("postgresql").build();
        try (JsmSession session=Jsm.open()) {
            for (boolean broken:new boolean[]{false,true}) {
                Files.write(java,providerAlternatives(broken?"SELECT FROM":a,b).getBytes(StandardCharsets.UTF_8));
                MigrationResult result=session.convert(request);
                MigrationResult.SqlCoverage counts=result.sqlCoverage;
                assertEquals(2,counts.identified);
                assertEquals(2,counts.javaPaths);
                assertEquals(broken?2:4,counts.mapperPaths);
                assertEquals(broken?2:3,counts.extraPaths);
                assertEquals(counts.extraPaths,result.getAssessments().stream().mapToLong(item->item.extraPaths).sum());
                assertEquals(counts.extraPaths,result.getPlan().stream().mapToLong(MigrationResult.Entry::extraPaths).sum());
                assertEquals(broken?1:2,result.getIndependentReadySql());
                assertEquals(result.getIndependentReadySql(),result.assessmentFields().get("independentReady"));
                for (MigrationResult.Dimension dimension:Arrays.asList(MigrationResult.Dimension.FILE,MigrationResult.Dimension.DIRECTION)) {
                    List<MigrationResult.Total> totals=MigrationResult.summarize(result.getAssessments(),dimension);
                    assertEquals(counts.identified,totals.stream().mapToLong(row->row.sqlUnits).sum());
                    assertEquals(counts.extraPaths,totals.stream().mapToLong(row->row.extraPaths).sum());
                    assertEquals(result.getIndependentReadySql(),totals.stream().mapToLong(row->row.independentReady).sum());
                }
            }
        }
    }

    @Test public void mixedProvidersChargeOneLeafForPlainJavaSql() throws Exception {
        String plain="SELECT CAST(1 AS INT) AS [A]";
        String script="<script>SELECT CAST(2 AS INT) AS [B] <if test='flag'> WHERE 2=2</if></script>";
        Path java=files.newFile("M.java").toPath();
        try (JsmSession session=Jsm.open()) {
            for (boolean first:new boolean[]{true,false}) {
                Files.write(java,providerAlternatives(first?plain:script,first?script:plain).getBytes(StandardCharsets.UTF_8));
                MigrationRequest.Builder request=MigrationRequest.builder().source(java).from("sqlserver").to("postgresql");
                MigrationResult accepted=session.convert(request.limits(Limits.builder().maxVariants(3).build()).build());
                assertEquals(1,accepted.sqlCoverage.ready);
                assertEquals(2,accepted.sqlCoverage.extraPaths);
                MigrationResult rejected=session.convert(request.limits(Limits.builder().maxVariants(2).build()).build());
                assertEquals(0,rejected.sqlCoverage.ready);
                assertTrue(rejected.getDiagnostics().stream().anyMatch(d->d.code.equals("TEMPLATE_VARIANT_LIMIT")));
            }
        }
    }

    @Test public void providerBranchesShareTheJavaAndXmlPathBudget() {
        String a="<script>SELECT CAST(1 AS INT) AS [A] <if test='flag'> WHERE 1=1</if></script>";
        String b="<script>SELECT CAST(2 AS INT) AS [B] <if test='flag'> WHERE 2=2</if></script>";
        String source=providerAlternatives(a,b);
        UnitPlan plan=new JdbcSource(source).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",plan.diagnostic);
        assertEquals(2,plan.javaPaths);
        assertEquals(4,plan.mapperPaths);
        assertEquals(2,plan.edits.size());
        UnitPlan rejected=new JdbcSource(source.replace(a,"SELECT FROM")).plan(from,to,new SqlEngine()).get(0);
        assertFalse(rejected.diagnostic.isEmpty());
        assertTrue(rejected.edits.isEmpty());
        assertEquals(2,rejected.javaPaths);
        assertEquals(2,rejected.mapperPaths);
        assertTrue(rejected.features.contains(SqlPlan.Feature.CAST));
        for (String bad:Arrays.asList(source.replace(b,"SELECT FROM"),source.replace("query(boolean","query(long"))) {
            List<UnitPlan> blocked=new JdbcSource(bad).plan(from,to,new SqlEngine());
            assertTrue(blocked.stream().anyMatch(item->!item.diagnostic.isEmpty()));
            assertTrue(blocked.stream().allMatch(item->item.edits.isEmpty()));
        }
    }

    @Test public void providerEarlyExitConstrainsOnlyItsOwnParameter() {
        String sql="import org.apache.ibatis.annotations.SelectProvider; public interface M {"+
                "@SelectProvider(Queries.class) int query(boolean mode);"+
                "class Queries { public static String provideSql(boolean mode){"+
                "if(mode)return \"SELECT CAST(1 AS INT) AS [A]\";"+
                "return mode?\"invalid\":\"SELECT CAST(2 AS INT) AS [B]\";} }}";
        UnitPlan plan=new JdbcSource(sql).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",plan.diagnostic);
        assertEquals(2,plan.javaPaths);
        assertEquals(2,plan.edits.size());
        assertFalse(new JdbcSource(sql.replace("if(mode)","if(!mode)")).plan(from,to,new SqlEngine())
                .get(0).diagnostic.isEmpty());
    }

    public interface NamedProviderMapper {
        @org.apache.ibatis.annotations.SelectProvider(NamedProvider.class)
        int read(@org.apache.ibatis.annotations.Param("k") String id,
                 @org.apache.ibatis.annotations.Param("f") boolean mode);
    }

    public static class NamedProvider {
        public static String provideSql(@org.apache.ibatis.annotations.Param("f") boolean flag,
                                        @org.apache.ibatis.annotations.Param("k") String key) {
            return flag && key!=null?"SELECT 1 AS A":"SELECT 2 AS B";
        }
    }

    @Test public void installedProviderResolvesNamedArgumentsWithoutCompilerParameterNames() throws Exception {
        Configuration configuration=new Configuration();
        configuration.setUseActualParamName(false);
        configuration.addMapper(NamedProviderMapper.class);
        MappedStatement query=configuration.getMappedStatement(NamedProviderMapper.class.getName()+".read");
        org.apache.ibatis.reflection.ParamNameResolver resolver=new org.apache.ibatis.reflection.ParamNameResolver(
                configuration,NamedProviderMapper.class.getMethod("read",String.class,boolean.class));
        for (boolean enabled:new boolean[]{true,false}) for (String id:new String[]{"x",null}) {
            Object params=resolver.getNamedParams(new Object[]{id,enabled});
            assertEquals(enabled && id!=null?"SELECT 1 AS A":"SELECT 2 AS B",query.getBoundSql(params).getSql());
        }
    }

    @Test public void incompatibleProviderArgumentsCannotDetachFromSharedEdits() {
        String first="@SelectProvider(Queries.class) int first(String key);";
        String second="@SelectProvider(Queries.class) int second(long key);";
        for (String sites:Arrays.asList(first+second,second+first)) {
            String source="import org.apache.ibatis.annotations.SelectProvider; public interface M {"+sites+
                    "class Queries { public static String provideSql(String key){return \"SELECT CAST(2 AS INT) AS [B]\";} }}";
            List<UnitPlan> plans=new JdbcSource(source).plan(from,to,new SqlEngine());
            assertEquals(2,plans.size());
            assertFalse(plans.get(0).sharedGroup.isEmpty());
            assertEquals(plans.get(0).sharedGroup,plans.get(1).sharedGroup);
            assertTrue(plans.stream().allMatch(item->item.edits.isEmpty() &&
                    "JAVA_PROVIDER_METHOD_REQUIRED".equals(item.diagnostic)));
            assertEquals(1,plans.stream().filter(item->"SHARED_PROVIDER".equals(item.subject)).count());
        }
    }

    @Test public void compoundProviderPathsPropagateFactsInBothEvaluationOrders() {
        String prefix="import org.apache.ibatis.annotations.SelectProvider; import org.apache.ibatis.annotations.Param; public interface M {"+
                "@SelectProvider(Queries.class) int query(@Param(\"k\") String id,@Param(\"f\") boolean mode);"+
                "class Queries { public static String provideSql(@Param(\"f\") boolean flag,@Param(\"k\") String key){return ";
        String first="\"SELECT CAST(1 AS INT) AS [A]\"";
        String second="\"SELECT CAST(2 AS INT) AS [B]\"";
        String tail=";} }}";
        for (String expr:Arrays.asList("(flag && key!=null)?(key==null?\"invalid\":"+first+"):"+second,
                "!(key==null || !flag)?(flag?"+first+":\"invalid\"):"+second,
                "flag?"+first+":((flag && key!=null)?\"invalid\":"+second+")")) {
            UnitPlan plan=new JdbcSource(prefix+expr+tail).plan(from,to,new SqlEngine()).get(0);
            assertEquals(expr,"",plan.diagnostic);
            assertEquals(2,plan.javaPaths);
            assertEquals(2,plan.edits.size());
        }
        for (String missing:Arrays.asList(prefix.replace("@Param(\"f\") boolean flag","boolean flag"),
                prefix.replace("@Param(\"k\") String key","@Param(\"f\") String key"),
                prefix.replace("boolean mode","long mode"),prefix.replace("@Param(\"k\") String id","String id"))) {
            UnitPlan blocked=new JdbcSource(missing+first+tail).plan(from,to,new SqlEngine()).get(0);
            assertEquals("JAVA_PROVIDER_METHOD_REQUIRED",blocked.diagnostic);
            assertTrue(blocked.edits.isEmpty());
        }
        String either="(flag || key!=null)?(key==null?\"invalid\":"+first+"):"+second;
        UnitPlan unsafe=new JdbcSource(prefix+either+tail).plan(from,to,new SqlEngine()).get(0);
        assertFalse(unsafe.diagnostic.isEmpty());
        assertTrue(unsafe.edits.isEmpty());
    }

    @Test public void providerCompoundTestsKeepOnlyStableReachableChoices() {
        String sql="import org.apache.ibatis.annotations.SelectProvider; public interface M {"+
                "@SelectProvider(Queries.class) int query(String key);"+
                "class Queries { public static String provideSql(String key){"+
                "if(key==null)return \"SELECT CAST(1 AS INT) AS [A]\";"+
                "return !(key!=null && java.util.Objects.nonNull(key))?\"invalid\":\"SELECT CAST(2 AS INT) AS [B]\";} }}";
        for (String test:Arrays.asList("!(key!=null && java.util.Objects.nonNull(key))",
                "key==null || !(key!=null)","key==null && key!=null")) {
            UnitPlan plan=new JdbcSource(sql.replace("!(key!=null && java.util.Objects.nonNull(key))",test))
                    .plan(from,to,new SqlEngine()).get(0);
            assertEquals(test,"",plan.diagnostic);
            assertEquals(2,plan.javaPaths);
            assertEquals(2,plan.edits.size());
        }
        for (String unsafe:Arrays.asList("key=null;return !","return "))
            assertFalse(new JdbcSource(sql.replace("return !",unsafe)).plan(from,to,new SqlEngine())
                    .get(0).diagnostic.isEmpty());
    }

    @Test public void providerAliasesPreservePolarityAndUseSiteDominance() {
        String sql="import org.apache.ibatis.annotations.SelectProvider; public interface M {"+
                "@SelectProvider(Queries.class) int query(String key);"+
                "class Queries { public static String provideSql(String key){"+
                "boolean missing=key==null; final boolean present=!missing;"+
                "if(missing)return \"SELECT CAST(1 AS INT) AS [A]\";"+
                "return present?\"SELECT CAST(2 AS INT) AS [B]\":\"invalid\";} }}";
        UnitPlan plan=new JdbcSource(sql).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",plan.diagnostic);
        assertEquals(2,plan.javaPaths);
        assertEquals(2,plan.edits.size());
        for (String condition:new String[]{"if(present)", "key=null;if(missing)", "missing=false;if(missing)"})
            assertFalse(new JdbcSource(sql.replace("if(missing)",condition)).plan(from,to,new SqlEngine())
                    .get(0).diagnostic.isEmpty());
    }

    @Test public void providerSwitchValuesKeepEverySharedSourceAndExit() {
        String header="import org.apache.ibatis.annotations.SelectProvider; public interface M {"+
                "@SelectProvider(Queries.class) int query(int mode);"+
                "class Queries { public static String provideSql(int mode){"+
                "String base=\"SELECT CAST(1 AS INT) AS [A]\";";
        String expression=header+"return switch(mode){case 0,1 -> base; default -> {yield base+\" WHERE 2=2\";}};} }}";
        String statement=header+"switch(mode){case 0: case 1: return base; default: return base+\" WHERE 2=2\";}} }}";
        String guarded=header+"switch(mode){case 0:throw new IllegalArgumentException();"+
                "case 1:return base; default:break;} return base+\" WHERE 2=2\";} }}";
        String rules=header+"switch(mode){case 0 -> {return base;} case 1 -> throw new IllegalArgumentException();"+
                "default -> {}} return base+\" WHERE 2=2\";} }}";
        for (String source:Arrays.asList(expression,statement,guarded,rules)) {
            List<UnitPlan> items=new JdbcSource(source).plan(from,to,new SqlEngine());
            assertEquals(1,items.size());
            UnitPlan item=items.get(0);
            assertEquals("",item.diagnostic);
            assertEquals(2,item.javaPaths);
            assertEquals(1,item.edits.size());
            assertEquals("[A]",item.edits.get(0).range.in(source));
        }
        for (String bad:Arrays.asList(expression.replace("yield base","yield runtime()"),
                guarded.replace("return base+","return runtime()+"),rules.replace(" WHERE 2=2"," WHERE ("),
                statement.replace("case 1: return base;","case 1: log(base);"),
                expression.replace(" WHERE 2=2"," WHERE ("))) {
            List<UnitPlan> items=new JdbcSource(bad).plan(from,to,new SqlEngine());
            assertTrue(items.stream().anyMatch(item->!item.diagnostic.isEmpty()));
            assertTrue(items.stream().allMatch(item->item.edits.isEmpty()));
        }
    }

    @Test public void jdbcSwitchExpandsOnlyReturnedFragments() {
        String source="import java.sql.Connection; class T { void f(Connection c,int n) throws Exception {"+
                "c.prepareStatement(\"SELECT CAST(7 AS INT) AS \"+switch(n){"+
                "case 0 -> \"[A]\"; default -> n>1?\"[B]\":\"[C]\";}); }}";
        UnitPlan plan=new JdbcSource(source).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",plan.diagnostic);
        assertEquals(3,plan.javaPaths);
        assertEquals(3,plan.edits.size());
        for (TextEdit edit:plan.edits) assertTrue(Arrays.asList("[A]","[B]","[C]").contains(edit.range.in(source)));
        UnitPlan invalid=new JdbcSource(source.replace("\"[C]\"","runtime()")).plan(from,to,new SqlEngine()).get(0);
        assertFalse(invalid.diagnostic.isEmpty());
        assertTrue(invalid.edits.isEmpty());
    }

    @Test public void switchThrowsAndSharedLabelsDoNotInventResultPaths() {
        String template="class T { void f(java.sql.Connection c,int k) throws Exception {"+
                "c.prepareStatement(\"SELECT CAST(1 AS INT) AS \"+switch(k){BODY}); }}";
        for (String body:Arrays.asList("case 1:case 2:yield \"[A]\";default:throw new IllegalArgumentException();",
                "case 1,2 -> \"[A]\";default -> {throw new IllegalArgumentException();}")) {
            UnitPlan plan=new JdbcSource(template.replace("BODY",body)).plan(from,to,new SqlEngine()).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(1,plan.javaPaths);
            assertEquals(1,plan.edits.size());
        }
    }

    @Test public void providerEarlyReturnsKeepEveryJavaAndMapperPath() {
        String source="import org.apache.ibatis.annotations.SelectProvider; public interface M {"+
                "@SelectProvider(Queries.class) int query(int mode);"+
                "class Queries { public static String provideSql(int mode){"+
                "if(mode<0){String s=\"SELECT CAST(1 AS INT) AS [A]\";return s;}"+
                "if(mode==0)return \"SELECT CAST(2 AS INT) AS [B]\";"+
                "else return mode==1?\"SELECT CAST(3 AS INT) AS [C]\":\"SELECT CAST(4 AS INT) AS [D]\";} }}";
        List<UnitPlan> plans=new JdbcSource(source).plan(from,to,new SqlEngine());
        assertEquals(1,plans.size());
        UnitPlan plan=plans.get(0);
        assertEquals("",plan.diagnostic);
        assertEquals(4,plan.javaPaths);
        assertEquals(4,plan.edits.size());
        for (int i=0;i<4;i++) assertEquals("["+("ABCD".charAt(i))+"]",plan.edits.get(i).range.in(source));
        for (String invalid:Arrays.asList(source.replace("return s;","return System.getenv(\"sql\");"),
                source.replace("SELECT CAST(3 AS INT) AS [C]","SELECT FROM"),source.replace("else return","else if(mode>1) return"))) {
            List<UnitPlan> blocked=new JdbcSource(invalid).plan(from,to,new SqlEngine());
            assertTrue(blocked.stream().anyMatch(item->!item.diagnostic.isEmpty()));
            assertTrue(blocked.stream().allMatch(item->item.edits.isEmpty()));
        }
    }

    @Test public void providerSharedPrefixesNeedEveryUseToBeSql() {
        String source="import org.apache.ibatis.annotations.SelectProvider; public interface M {"+
                "@SelectProvider(Queries.class) int query(boolean flag);"+
                "class Queries { public static String provideSql(boolean flag){"+
                "final String base=\"SELECT CAST(1 AS INT) AS [A]\";"+
                "if(flag){return base+\" WHERE 1=1\";}return base+\" WHERE 2=2\";} }}";
        UnitPlan plan=new JdbcSource(source).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",plan.diagnostic);
        assertEquals(2,plan.javaPaths);
        assertEquals(1,plan.edits.size());
        assertEquals("[A]",plan.edits.get(0).range.in(source));
        String unsafe=source.replace("if(flag)","if(flag && base.length()>2)");
        List<UnitPlan> blocked=new JdbcSource(unsafe).plan(from,to,new SqlEngine());
        assertTrue(blocked.stream().anyMatch(item->item.diagnostic.equals("JAVA_SHARED_USAGE_REQUIRED")));
        assertTrue(blocked.stream().allMatch(item->item.edits.isEmpty()));
    }

    @Test public void reflectiveConsumersProtectOnlyMatchingProviderMethods() {
        String source="import org.apache.ibatis.annotations.SelectProvider; public interface M {"+
                "@SelectProvider(Queries.class) int query();"+
                "class Queries { public static String provideSql(){return \"SELECT CAST(1 AS INT) AS [A]\";}"+
                "public static String label(){return \"label\";}}"+
                "default Object lookup(String name) throws Exception {return Queries.class.getMethod(name);} }";
        for (String lookup:Arrays.asList("getMethod(name)","getDeclaredMethods()","getDeclaredMethod(\"provideSql\")")) {
            List<UnitPlan> plans=new JdbcSource(source.replace("getMethod(name)",lookup)).plan(from,to,new SqlEngine());
            assertTrue(plans.stream().allMatch(item->item.edits.isEmpty()));
            assertTrue(plans.stream().anyMatch(item->item.diagnostic.equals("JAVA_PROVIDER_REFLECTION_REQUIRED")));
        }
        String independent=source.replace("getMethod(name)","getMethod(\"label\")");
        assertEquals(1,new JdbcSource(independent).plan(from,to,new SqlEngine()).get(0).edits.size());
    }

    @Test public void mapperProvidersShareOneVerifiedJavaPatch() {
        String source="import org.apache.ibatis.annotations.SelectProvider; public interface M {"+
                "@SelectProvider(type=Queries.class,method=\"readSql\") int first();"+
                "@SelectProvider(value=Queries.class,method=\"readSql\") int second();"+
                "class Queries { public static String readSql(){return \"SELECT \" + \"CAST(7 AS INT) AS [X]\";} }}";
        SqlEngine engine=new SqlEngine();
        List<UnitPlan> plans=new JdbcSource(source).plan(from,to,engine);
        assertEquals(2,plans.size());
        assertTrue(plans.stream().allMatch(plan->plan.diagnostic.isEmpty()));
        assertEquals(1,plans.stream().mapToInt(plan->plan.edits.size()).sum());
        assertEquals(source.indexOf("[X]"),plans.get(0).edits.get(0).range.start);
        assertFalse(plans.get(0).sharedGroup.isEmpty());
        assertEquals(plans.get(0).sharedGroup,plans.get(1).sharedGroup);
        String reordered=source.replace("return \"SELECT \" + \"CAST(7 AS INT) AS [X]\";",
                "String tail=\", CAST(2 AS INT) AS [B]\"; final String head=\"SELECT CAST(1 AS INT) AS [A]\"; return head+tail;");
        // Two projected columns cannot prove the declared scalar contract.
        UnitPlan incompatible=new JdbcSource(reordered).plan(from,to,engine).get(0);
        assertEquals("MAPPER_RESULT_CONTRACT_REQUIRED",incompatible.diagnostic);
        assertTrue(incompatible.edits.isEmpty());
        reordered=reordered.replace(", CAST(2 AS INT) AS [B]"," FROM (SELECT CAST(2 AS INT) AS [B]) AS t");
        UnitPlan first=new JdbcSource(reordered).plan(from,to,engine).get(0);
        assertEquals("",first.diagnostic);
        assertEquals(2,first.edits.size());
        assertEquals("[B]",first.edits.get(0).range.in(reordered));
        assertEquals("[A]",first.edits.get(1).range.in(reordered));
        for (String invalid:Arrays.asList(source.replace("return \"SELECT \"","return System.getenv(\"query\")"),
                source.replace("static String readSql()","static String readSql(int arg)"),
                source.replace("class Queries","default String outside(){return Queries.readSql();} class Queries"))) {
            List<UnitPlan> blocked=new JdbcSource(invalid).plan(from,to,engine);
            assertTrue(blocked.stream().anyMatch(plan->!plan.diagnostic.isEmpty()));
            assertTrue(blocked.stream().allMatch(plan->plan.edits.isEmpty()));
        }
    }

    @Test public void annotationAndProviderSelectsValidateTheActualScalarReceiver() {
        String sql="SELECT CAST(7 AS INT) AS [n]";
        String owner="import org.apache.ibatis.annotations.Select; import org.apache.ibatis.annotations.SelectProvider; "+
                "public interface M { ";
        String provider=" @SelectProvider(Q.class) Integer read(); class Q {public static String provideSql(){return \""+sql+"\";}}";
        SqlEngine engine=new SqlEngine();
        for (String declaration:Arrays.asList("@Select(\""+sql+"\") Integer read();",
                "@Select(\"<script>"+sql+"</script>\") Integer read();",provider)) {
            String source=owner+declaration+"}";
            assertEquals("",new JdbcSource(source).plan(from,to,engine).get(0).diagnostic);
            for (String bad:Arrays.asList(source.replace("Integer read","java.sql.Date read"),
                    source.replace(sql,sql+", CAST(9 AS INT) AS [other]"))) {
                UnitPlan plan=new JdbcSource(bad).plan(from,to,engine).get(0);
                assertFalse(plan.diagnostic.isEmpty());
                assertTrue(plan.edits.isEmpty());
            }
        }
    }

    @Test public void annotationScriptBindingsPointToJavaAcrossBothBranches() throws Exception {
        String marker="#{amount,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String sql="<script>SELECT CAST("+marker+" AS INT) AS [X] "+
                "<if test='enabled'> WHERE CAST("+marker+" AS INT) = 1</if></script>";
        String java="import org.apache.ibatis.annotations.Select; interface M { @Select(\""+sql+
                "\") int read(java.util.Map params); }";
        List<MapperSymbol> facts=new ArrayList<>();
        SqlEngine engine=new SqlEngine();
        UnitPlan plan=new FileExtractors(from,to,engine,new ScriptPlanner(engine))
                .plan("java",java,"java",Collections.emptyList(),null,null,facts::add).get(0);
        assertEquals("",plan.diagnostic);
        Set<Integer> offsets=new HashSet<>();
        for (MapperSymbol fact:facts) if (fact.kind==MapperSymbol.Kind.BIND_USE) {
            assertEquals(plan.id,fact.owner);
            assertEquals("amount",fact.parameter);
            offsets.add(fact.offset);
        }
        assertEquals(new HashSet<>(Arrays.asList(java.indexOf(marker),java.lastIndexOf(marker))),offsets);
        assertEquals(1,plan.edits.size());
        assertEquals("\\\"X\\\"",plan.edits.get(0).replacement);
        XMLLanguageDriver driver=new XMLLanguageDriver();
        Configuration config=new Configuration();
        SqlSource before=driver.createSqlSource(config,sql,Map.class);
        SqlSource after=driver.createSqlSource(config,sql.replace("[X]","\"X\""),Map.class);
        for (boolean enabled:new boolean[]{false,true}) {
            Map<String,Object> params=new HashMap<>();
            params.put("enabled",enabled);
            params.put("amount",1);
            BoundSql a=before.getBoundSql(params),b=after.getBoundSql(params);
            assertEquals(a.getSql().replace("[X]","\"X\""),b.getSql());
            assertEquals(enabled?2:1,a.getParameterMappings().size());
            assertEquals(a.getParameterMappings().size(),b.getParameterMappings().size());
            for (int i=0;i<a.getParameterMappings().size();i++) {
                ParameterMapping x=a.getParameterMappings().get(i),y=b.getParameterMappings().get(i);
                assertEquals(x.getProperty(),y.getProperty());
                assertEquals(x.getJdbcType(),y.getJdbcType());
                assertEquals(x.getTypeHandler().getClass(),y.getTypeHandler().getClass());
            }
        }
    }

    @Test public void annotationScriptsKeepXmlPathsAndJavaLiteralOwnership() throws Exception {
        String body="SELECT CAST(7 AS INT) AS [UserID] <if test='enabled'>WHERE 1=1</if>";
        String source="import org.apache.ibatis.annotations.Select; interface M { "+
                "@Select({\"<script>\", \""+body+"\", \"</script>\"}) int read(boolean enabled); }";
        UnitPlan plan=new JdbcSource(source).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",plan.diagnostic);
        assertEquals(2,plan.mapperPaths);
        assertEquals(1,plan.edits.size());
        assertEquals(source.indexOf("[UserID]"),plan.edits.get(0).range.start);
        assertEquals("\\\"UserID\\\"",plan.edits.get(0).replacement);
        XMLLanguageDriver driver=new XMLLanguageDriver();
        for (boolean enabled:new boolean[]{false,true}) {
            Map<String,Boolean> args=Collections.singletonMap("enabled",enabled);
            String sql=driver.createSqlSource(new Configuration(),"<script> "+body+" </script>",Map.class)
                    .getBoundSql(args).getSql();
            assertEquals(enabled,sql.contains("WHERE"));
        }
        for (String bad:Arrays.asList("<include refid='missing'/>","<if test='x'>","<selectKey>SELECT 1</selectKey>")) {
            UnitPlan blocked=new JdbcSource(source.replace("</script>",bad+"</script>")).plan(from,to,new SqlEngine()).get(0);
            assertFalse(blocked.diagnostic.isEmpty());
            assertTrue(blocked.edits.isEmpty());
        }
    }

    @Test public void annotationJoinsOnlyArrayBoundariesAndKeepsSourceOffsets() {
        String source="import org.apache.ibatis.annotations.Select; interface M { "+
                "@Select({\"  SEL\" + \"ECT\", \"CAST(7 AS INT)\", \"AS [UserID]  \"}) int read(); }";
        UnitPlan result=new JdbcSource(source).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",result.diagnostic);
        assertEquals(1,result.edits.size());
        assertEquals("[UserID]",result.edits.get(0).range.in(source));
        String split=source.replace("[UserID]","[User\" + \"ID]");
        UnitPlan unsafe=new JdbcSource(split).plan(from,to,new SqlEngine()).get(0);
        assertEquals("JAVA_PATCH_CROSSES_LITERAL",unsafe.diagnostic);
        assertEquals(split.indexOf("[User"),unsafe.offset);
        assertTrue(unsafe.edits.isEmpty());
        assertTrue(unsafe.edits.isEmpty());
    }

    @Test public void privateSqlConstantsRequireClosedConsumersAcrossMethods() {
        String source="import java.sql.Connection; class Test {"+
                "private static final String SQL=\"SELECT CAST(7 AS INT) AS [UserID]\";"+
                "void first(Connection c)throws Exception{c.prepareStatement(SQL);}"+
                "void second(Connection c)throws Exception{c.prepareStatement(Test.SQL);} }";
        List<UnitPlan> plans=new JdbcSource(source).plan(from,to,new SqlEngine());
        assertEquals(2,plans.stream().filter(item->item.sqlUnits==1).count());
        assertEquals(1,plans.stream().mapToInt(item->item.edits.size()).sum());
        assertTrue(plans.stream().allMatch(item->item.diagnostic.isEmpty() && !item.sharedGroup.isEmpty()));
        String grouped=source.replace("c.prepareStatement(SQL);","final String q=((SQL)); c.prepareStatement((q));")
                .replace("(Test.SQL)","((Test.SQL))");
        List<UnitPlan> groupedPlans=new JdbcSource(grouped).plan(from,to,new SqlEngine());
        assertEquals(1,groupedPlans.stream().mapToInt(item->item.edits.size()).sum());
        assertEquals(2,groupedPlans.stream().filter(item->item.sqlUnits==1 && !item.sharedGroup.isEmpty()).count());
        assertEquals(1,groupedPlans.stream().filter(item->item.sqlUnits==0 && !item.sharedGroup.isEmpty()).count());
        assertEquals(1,groupedPlans.stream().map(item->item.sharedGroup).distinct().count());
        String leaked=grouped.replace("((SQL));","((SQL)); log(q);");
        assertTrue(new JdbcSource(leaked).plan(from,to,new SqlEngine()).stream().allMatch(item->item.edits.isEmpty()));
        String lookup=source+" class Other { Object field() throws Exception { return Test.class.getDeclaredField(\"SQL\"); } }";
        assertTrue(new JdbcSource(lookup).plan(from,to,new SqlEngine()).stream().allMatch(item->item.edits.isEmpty()));
        String unrelated=lookup.replace("\"SQL\"","\"OTHER\"");
        assertEquals(1,new JdbcSource(unrelated).plan(from,to,new SqlEngine()).stream().mapToInt(item->item.edits.size()).sum());
        for (String invalid:Arrays.asList(source.replace("private static","public static"),
                source.replace("c.prepareStatement(Test.SQL)","System.out.print(Test.SQL)"),
                source.replace("void first","class Inner { String leak(){return SQL;} } void first"),
                source.replace("void first","Object fields(){return Test.class.getDeclaredFields();} void first"))) {
            List<UnitPlan> protectedPlans=new JdbcSource(invalid).plan(from,to,new SqlEngine());
            assertTrue(protectedPlans.stream().anyMatch(item->!item.diagnostic.isEmpty()));
            assertTrue(protectedPlans.stream().allMatch(item->item.edits.isEmpty()));
        }
    }

    @Test public void sharedJavaConditionalNeedsAllConsumers() {
        String source="import java.sql.Connection; class Test { void read(Connection c,boolean flag) throws Exception { "+
                "String sql=\"SELECT CAST(\" + (flag ? \"7\" : \"8\") + \" AS INT) AS [UserID]\"; "+
                "c.prepareStatement(sql); c.prepareStatement(sql); } }";
        List<UnitPlan> calls=new JdbcSource(source).plan(from,to,new SqlEngine());
        assertEquals(1,calls.stream().mapToInt(item->item.edits.size()).sum());
        assertEquals(2,calls.stream().filter(item->item.javaPaths==2).count());
        String leaked=source.replace("c.prepareStatement(sql); }","System.out.print(sql); }");
        assertTrue(new JdbcSource(leaked).plan(from,to,new SqlEngine()).stream().allMatch(item->item.edits.isEmpty()));
    }

    @Test public void repeatedJavaTestsShareOnlyStableDeclarationFacts() {
        String source="import java.sql.Connection; class Test { void read(Connection c,boolean flag) throws Exception { "+
                "c.prepareStatement(\"SELECT CAST(\" + (flag ? \"7\" : \"8\") + (!flag ? \"1\" : \"2\") + \" AS INT) AS [UserID]\"); } }";
        String nullable=source.replace("boolean flag","String flag").replace("flag ?","flag == null ?")
                .replace("!flag == null","null != flag");
        for (String sql:Arrays.asList(source,nullable)) {
            UnitPlan plan=new JdbcSource(sql).plan(from,to,new SqlEngine()).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(2,plan.javaPaths);
            assertEquals(1,plan.edits.size());
        }
        for (String sql:Arrays.asList(source.replace("c.prepareStatement","flag=!flag; c.prepareStatement"),
                source.replace("boolean flag","boolean flag,boolean other").replace("!flag","!other"))) {
            UnitPlan plan=new JdbcSource(sql).plan(from,to,new SqlEngine()).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(4,plan.javaPaths);
        }
    }

    @Test public void equivalentGuardFormsShareFactsOnlyForStableResolvedSlots() {
        String source="import java.sql.Connection; import java.util.Objects; class Test { "+
                "void read(Connection c,String key,boolean flag) throws Exception { "+
                "c.prepareStatement(\"SELECT CAST(\" + (Objects.isNull(key) ? \"7\" : \"8\") + "+
                "(false == Objects.nonNull(key) ? \"1\" : \"2\") + \" AS INT) AS [UserID]\"); } }";
        String flags=source.replace("Objects.isNull(key)","flag != false")
                .replace("false == Objects.nonNull(key)","false == !flag");
        for (String sql:Arrays.asList(source,flags)) {
            UnitPlan plan=new JdbcSource(sql).plan(from,to,new SqlEngine()).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(2,plan.javaPaths);
            assertEquals(1,plan.edits.size());
        }
        for (String sql:Arrays.asList(source.replace("java.util.Objects","demo.Objects"),
                source.replace("c.prepareStatement","key=key.trim(); c.prepareStatement"))) {
            UnitPlan plan=new JdbcSource(sql).plan(from,to,new SqlEngine()).get(0);
            assertEquals(4,plan.javaPaths);
        }
        String dominated=source.replace("c.prepareStatement","if (Objects.nonNull(key) == false) return; c.prepareStatement");
        UnitPlan single=new JdbcSource(dominated).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",single.diagnostic);
        assertEquals(1,single.javaPaths);
    }

    @Test public void conditionalSqlRequiresEveryLiteralPath() {
        String source="import java.sql.Connection; class Test { void read(Connection c,boolean flag) throws Exception { "+
                "c.prepareStatement(\"SELECT CAST(\" + (flag ? \"7\" : \"8\") + \" AS INT) AS [UserID]\"); } }";
        UnitPlan safe=new JdbcSource(source).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",safe.diagnostic);
        assertEquals(2,safe.javaPaths);
        assertEquals(1,safe.edits.size());
        assertEquals("[UserID]",safe.edits.get(0).range.in(source));
        UnitPlan failed=new JdbcSource(source.replace("\"8\"","\"?\"")).plan(from,to,new SqlEngine()).get(0);
        assertFalse(failed.diagnostic.isEmpty());
        assertTrue(failed.edits.isEmpty());
    }

    @Test public void textBlockTypeTokensKeepInternalPhysicalBreaks() {
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16"),mysql=new DialectProfile(Dialect.MYSQL,"8.0.36");
        for (String newline:Arrays.asList("\n","\r\n")) {
            String gap="\\"+newline+"    ";
            String raw="NU"+gap+"MER"+gap+"IC";
            String source=String.join(newline,"class X { void run(java.sql.Connection c) throws Exception {",
                    "c.prepareStatement(\"\"\"","    SELECT CAST(7 AS "+raw+"(5,0)) AS n","    \"\"\");","}}");
            UnitPlan plan=new JdbcSource(source).plan(pg,mysql,new SqlEngine()).get(0);
            assertEquals("",plan.diagnostic);
            assertTrue(plan.edits.stream().anyMatch(edit->edit.range.in(source).equals(raw) &&
                    edit.replacement.equals("DE"+gap+"CIM"+gap+"AL")));
        }
    }

    @Test public void textBlockContinuationHasDistinctPhysicalStartAndEndBoundaries() {
        for (String newline:Arrays.asList("\n","\r\n")) {
            String source=String.join(newline,"import java.sql.Connection; class Test {",
                    "void read(Connection c) throws Exception {","c.prepareStatement(\"\"\"",
                    "    SELECT CAST(7 AS INT) AS \\","    [UserID]\\","     /* keep */","    \"\"\");","} }");
            UnitPlan plan=new JdbcSource(source).plan(from,to,new SqlEngine()).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(1,plan.edits.size());
            assertEquals("[UserID]",plan.edits.get(0).range.in(source));
            assertEquals(source.indexOf("]\\")+1,plan.edits.get(0).range.end);
        }
    }

    @Test public void suffixInsertionOnEscapedJavaTokenStaysBeforeContinuation() {
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0");
        DialectProfile server=new DialectProfile(Dialect.SQLSERVER,"2022");
        for (String newline:Arrays.asList("\n","\r\n")) {
            String source=String.join(newline,"import java.sql.Connection; class Test {",
                    "void read(Connection c) throws Exception {","c.prepareStatement(\"\"\"",
                    "    SELECT CAST(\\123UBSTR\\","    (TRIM('  007 X  '), 1, 4) AS CHAR(4)) AS label",
                    "    \"\"\");","} }");
            UnitPlan plan=new JdbcSource(source).plan(mysql,server,new SqlEngine()).get(0);
            assertEquals("",plan.diagnostic);
            assertTrue(plan.edits.stream().anyMatch(e->e.range.in(source).equals("\\123UBSTR") &&
                    e.replacement.equals("\\123UBSTRING") && e.range.end==source.indexOf("R\\")+1));
        }
    }

    @Test public void textBlockMapsPhysicalIndentationAndEscapes() {
        for (String newline:Arrays.asList("\n","\r\n")) {
            String source=String.join(newline,"import java.sql.Connection; class Test {",
                    "void read(Connection c) throws Exception {","c.prepareStatement(\"\"\"",
                    "    SELECT CAST(7 AS INT)\\s","      AS [UserID] /* 한글 */","    \"\"\");","} }");
            UnitPlan plan=new JdbcSource(source).plan(from,to,new SqlEngine()).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(1,plan.edits.size());
            assertEquals(source.indexOf("[UserID]"),plan.edits.get(0).range.start);
            assertEquals("[UserID]",plan.edits.get(0).range.in(source));
        }
    }

    @Test public void javaJdbcReceiverAndLiteralEscapeCoordinates() {
        String java="import java.sql.Connection;\r\nclass Test {\r\n\tvoid read(Connection c) throws Exception { "+
                "c.prepareStatement(\"SELECT CAST(7 AS INT)\" + \" AS [UserID] /* 한글 */\"); } }";
        List<UnitPlan> plans=new JdbcSource(java).plan(from,to,new SqlEngine());
        assertEquals(1,plans.size());
        assertEquals("",plans.get(0).diagnostic);
        TextEdit edit=plans.get(0).edits.get(0);
        assertEquals("[UserID]",edit.range.in(java));
        assertEquals("\\\"UserID\\\"",edit.replacement);
        String ambiguous=java.replace("Connection c","Object c");
        assertEquals("JAVA_RECEIVER_TYPE_REQUIRED",new JdbcSource(ambiguous).plan(from,to,new SqlEngine()).get(0).diagnostic);
    }

    @Test public void jdbcPackageSpellingCannotOverrideLocalAndImportedOwners() {
        String body="class Test { void read(java.sql.Connection c) throws Exception { "+
                "c.prepareStatement(\"SELECT CAST(7 AS INT) AS [n]\"); }}";
        assertEquals("",new JdbcSource(body).plan(from,to,new SqlEngine()).get(0).diagnostic);
        for (String prefix:Arrays.asList("import app.java; ",
                "class java { static class sql { interface Connection { void prepareStatement(String s); }}} ")) {
            List<UnitPlan> plans=new JdbcSource(prefix+body).plan(from,to,new SqlEngine());
            assertEquals("JAVA_RECEIVER_TYPE_REQUIRED",plans.get(0).diagnostic);
            assertTrue(plans.get(0).edits.isEmpty());
        }
    }

    @Test public void blockMarkersDisambiguateClosingTagsAndRejectParameterCollisions() {
        String source="[업무.A]\nSELECT 1;\n[/]\n[업무.B]\nSELECT 2;\n[/]";
        assertEquals(2,QueryBlocks.read(source,"[{id}]","[/]",Dialect.POSTGRESQL).size());
        assertThrows(IllegalArgumentException.class,()->SourceFormat.blocks("*.qry","[{id}]","[END]"));
        assertThrows(IllegalArgumentException.class,()->SourceFormat.blocks("*.qry","[{id} {id}]","[/]"));
        ParameterStyle style=new ParameterStyle("@{","}","named-bind",null,Collections.emptyMap());
        assertEquals("BLOCK_PARAMETER_CONFLICT",assertThrows(IllegalArgumentException.class,()->
                SourceFormat.blocks("*.qry","BEGIN {id}","@{end}").withParameterStyle(style)).getMessage());
        SourceFormat.blocks("*.qry","BEGIN {id}","END").withParameterStyle(style);
        SourceFormat.blocks("*.qry","@{id}","END").withParameterStyle(style);
        assertThrows(IllegalArgumentException.class,()->SourceFormat.blocks("*.qry","@{{id}}","END").withParameterStyle(style));
    }

    @Test public void blockCommentPolicyPreservesCoordinatesAndRejectsOperatorPrefixes() throws Exception {
        SourceFormat blocks=SourceFormat.blocks("*.qry","BEGIN_QUERY {id}","END_QUERY");
        for (String conflict:Arrays.asList("/*","--","//","/*!","@{","||",";;SQL"))
            assertThrows(IllegalArgumentException.class,()->blocks.withLineComments(Collections.singletonMap("*",conflict)));
        Map<String,String> rules=new HashMap<>();
        rules.put("*","//note");
        rules.put("two","%%memo");
        String text="BEGIN_QUERY one\r\n//note 비활성 SELECT ' /* ?\r\nSELECT CAST(7 AS INT) AS [First]\r\nEND_QUERY\r\n"+
                "BEGIN_QUERY two\n%%memo 이력 [Second] ' --\nSELECT CAST(8 AS INT) AS [Second]\nEND_QUERY\n";
        Path file=Files.write(files.getRoot().toPath().resolve("notes.qry"),text.getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(file).from("sqlserver").to("postgresql")
                    .format(blocks.withLineComments(rules)).build());
            assertEquals(0,result.exitCode());
            assertEquals(2,result.getPlan().stream().mapToInt(e->e.changes).sum());
            assertTrue(result.getPlan().stream().anyMatch(e->e.queryId.equals("two") &&
                    e.ranges.get(0).start==text.lastIndexOf("[Second]")));
            assertArrayEquals(text.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(file));
        }
    }

    @Test public void repeatedFragmentDiagnosticsRetainEachStatementAndOriginalLocation() throws Exception {
        String text="BEGIN_QUERY invalid\nSELECT missing_function(2) AS n;\nEND_QUERY\n"+
                "BEGIN_QUERY both\nUSE_PART invalid\nUSE_PART invalid\nEND_QUERY\n"+
                "BEGIN_QUERY good\nSELECT CAST(3 AS INT) AS [Amount]\nEND_QUERY\n";
        Path file=Files.write(files.getRoot().toPath().resolve("diagnostics.qry"),text.getBytes(StandardCharsets.UTF_8));
        SourceFormat format=SourceFormat.blocks("*.qry","BEGIN_QUERY {id}","END_QUERY")
                .withFragments("USE_PART {id}",Collections.singletonList("invalid"));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(file).format(format)
                    .from("sqlserver").to("postgresql").build());
            assertEquals(2,result.getDiagnostics().stream().filter(d->d.queryId.startsWith("both") && d.line==2).count());
            assertEquals(2,result.getPlan().stream().filter(e->e.queryId.startsWith("both")).mapToInt(e->e.sqlUnits).sum());
            assertTrue(result.getPlan().stream().anyMatch(e->e.queryId.equals("good") && e.changes==1));
        }
    }

    @Test public void missingNestedReferenceCannotDrainIndependentExpansionBudget() throws Exception {
        StringBuilder text=new StringBuilder("BEGIN_QUERY f0\n \nEND_QUERY\n");
        List<String> ids=new ArrayList<>(Arrays.asList("f0","broken","gap","field"));
        for (int i=1;i<=14;i++) {
            ids.add("f"+i);
            String use="USE_PART f"+(i-1)+"\n";
            text.append("BEGIN_QUERY f").append(i).append('\n').append(use).append(use).append("END_QUERY\n");
        }
        text.append("BEGIN_QUERY broken\nUSE_PART absent\nEND_QUERY\nBEGIN_QUERY bad\nSELECT\n");
        for (int i=14;i>=0;i-=2) text.append("USE_PART f").append(i).append('\n');
        text.append("USE_PART broken\nEND_QUERY\nBEGIN_QUERY gap\n \nEND_QUERY\n")
                .append("BEGIN_QUERY field\nCAST(1 AS INT) AS [Amount]\nEND_QUERY\nBEGIN_QUERY good\nSELECT\n");
        for (int i=0;i<32;i++) text.append("USE_PART gap\n");
        text.append("USE_PART field\nEND_QUERY\n");
        Path file=Files.write(files.getRoot().toPath().resolve("preflight.qry"),text.toString().getBytes(StandardCharsets.UTF_8));
        SourceFormat format=SourceFormat.blocks("*.qry","BEGIN_QUERY {id}","END_QUERY").withFragments("USE_PART {id}",ids);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(file).format(format)
                    .from("sqlserver").to("postgresql").build());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("BLOCK_REFERENCE_REQUIRED")));
            assertFalse(result.getDiagnostics().stream().anyMatch(d->d.code.equals("TEMPLATE_EXPANSION_LIMIT")));
            assertTrue(result.getPlan().stream().anyMatch(entry->entry.queryId.equals("field") && entry.changes==1));
        }
    }

    @Test public void preflightIncludesBeforeSpendingExpansionBudget() throws Exception {
        StringBuilder file=new StringBuilder("BEGIN_QUERY f0\nCAST(7 AS INT) AS [v]\nEND_QUERY\n");
        List<String> ids=new ArrayList<>();
        ids.add("f0");
        for (int i=1;i<=60;i++) {
            String ref="  USE_PART f"+(i-1)+"\n";
            file.append("BEGIN_QUERY f").append(i).append('\n').append(ref).append(ref).append("END_QUERY\n");
            ids.add("f"+i);
        }
        ids.add("safe");
        ids.add("unused");
        file.append("BEGIN_QUERY unused\n  USE_PART unused\nEND_QUERY\n")
                .append("BEGIN_QUERY big\nSELECT\nUSE_PART f60\nEND_QUERY\n")
                .append("BEGIN_QUERY safe\nCAST(9 AS INT) AS [small]\nEND_QUERY\n")
                .append("BEGIN_QUERY smallRead\nSELECT\n  USE_PART safe\nEND_QUERY\n");
        Path input=Files.write(files.getRoot().toPath().resolve("graph.qry"),file.toString().getBytes(StandardCharsets.UTF_8));
        SourceFormat format=SourceFormat.blocks("*.qry","BEGIN_QUERY {id}","END_QUERY").withFragments("USE_PART {id}",ids);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(input).format(format)
                    .from("sqlserver").to("postgresql").build());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("BLOCK_REFERENCE_CYCLE") && d.column==3));
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("TEMPLATE_EXPANSION_LIMIT")));
            assertTrue(result.getPlan().stream().anyMatch(entry->entry.queryId.equals("safe") && entry.changes>0));
        }
    }

    @Test public void incompleteReferenceFileKeepsEarlierDiagnosticsAndProtectsEveryEdit() throws Exception {
        String text="BEGIN_QUERY fields\nCAST(1 AS INT) AS [Amount]\nEND_QUERY\n"+
                "BEGIN_QUERY find\nSELECT\nUSE_PART fields\nEND_QUERY\n"+
                "BEGIN_QUERY missing\nSELECT\nUSE_PART absent\nEND_QUERY\n"+
                "BEGIN_QUERY tail\nSELECT 2";
        Path input=Files.write(files.getRoot().toPath().resolve("partial.qry"),text.getBytes(StandardCharsets.UTF_8));
        SourceFormat format=SourceFormat.blocks("*.qry","BEGIN_QUERY {id}","END_QUERY")
                .withFragments("USE_PART {id}",Collections.singletonList("fields"));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(input).format(format)
                    .from("sqlserver").to("postgresql").build());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("BLOCK_REFERENCE_REQUIRED")));
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("BLOCK_END_REQUIRED") && d.queryId.equals("tail")));
            assertTrue(result.getPlan().stream().anyMatch(entry->entry.queryId.equals("find")));
            assertTrue(result.getPlan().stream().allMatch(entry->entry.changes==0));
        }
        assertArrayEquals(text.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(input));
    }

    @Test public void namedBlocksShareOnlyAgreedEditsAndIsolateCycles() throws Exception {
        for (Dialect dialect:Dialect.values()) {
            DialectProfile profile=new DialectProfile(dialect,dialect.baseline);
            assertTrue(QueryBlocks.referenceDirective("USE_PART {id}",profile));
            for (String unsafe:Arrays.asList("SELECT {id}","DELETE {id}","/*!{id}*/","@@{id}","|| {id}"))
                assertFalse(QueryBlocks.referenceDirective(unsafe,profile));
        }
        SourceFormat format=SourceFormat.blocks("*.qry","BEGIN_QUERY {id}","END_QUERY")
                .withFragments("USE_PART {id}",Arrays.asList("base","expr","loop"));
        String text="BEGIN_QUERY base\r\nCAST(7 AS INT) AS [Value]\r\nEND_QUERY\r\n"+
                "BEGIN_QUERY expr\nUSE_PART base\nEND_QUERY\n"+
                "BEGIN_QUERY a\nSELECT\nUSE_PART expr\nEND_QUERY\n"+
                "BEGIN_QUERY b\nSELECT\nUSE_PART base\nEND_QUERY\n"+
                "BEGIN_QUERY loop\nUSE_PART loop\nEND_QUERY\n"+
                "BEGIN_QUERY c\nSELECT\nUSE_PART loop\nEND_QUERY\n"+
                "BEGIN_QUERY d\nSELECT\nUSE_PART missing\nEND_QUERY\n"+
                "BEGIN_QUERY standalone\nSELECT CAST(7 AS INT) AS [A]; SELECT CAST(9 AS INT) AS [B];\nEND_QUERY\n";
        Path file=Files.write(files.getRoot().toPath().resolve("named.qry"),text.getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(file).format(format)
                    .from("sqlserver").to("postgresql").build());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("BLOCK_REFERENCE_CYCLE")));
            assertTrue(result.getReferences().stream().anyMatch(link->link.queryId.equals("a") &&
                    link.targetId.equals("expr") && link.status.equals("DECLARATION_MATCH") && link.line==9));
            assertTrue(result.getReferences().stream().anyMatch(link->link.queryId.equals("d") &&
                    link.status.equals("UNRESOLVED")));
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("BLOCK_REFERENCE_REQUIRED")));
            assertEquals(3,result.getPlan().stream().mapToInt(e->e.changes).sum());
            assertEquals(2,result.getPlan().stream().filter(e->e.queryId.startsWith("standalone/") && e.changes==1).count());
            assertTrue(result.getPlan().stream().anyMatch(e->e.queryId.equals("base") &&
                    e.changes==1 && e.ranges.get(0).start==text.indexOf("[Value]")));
            assertArrayEquals(text.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(file));
        }
    }

    @Test public void blockMarkersMustBeOutsideProtectedTokens() {
        String source="BEGIN_QUERY 업무.A\r\nSELECT $tag$\r\nEND_QUERY\r\n$tag$ AS x /*\r\n"+
                "BEGIN_QUERY ignored\r\nEND_QUERY\r\n*/\r\n  END_QUERY\r\n"+
                "BEGIN_QUERY 업무.B\nSELECT 2;\nEND_QUERY";
        List<QueryBlocks.Block> blocks=QueryBlocks.read(source,"BEGIN_QUERY {id}","END_QUERY",Dialect.POSTGRESQL);
        assertEquals(2,blocks.size());
        assertTrue(blocks.get(0).sql.in(source).contains("BEGIN_QUERY ignored"));
        assertEquals("SELECT 2;\n",blocks.get(1).sql.in(source));
        assertThrows(IllegalArgumentException.class,()->QueryBlocks.read(source.replace("$tag$ AS","$other$ AS"),
                "BEGIN_QUERY {id}","END_QUERY",Dialect.POSTGRESQL));
    }

    @Test public void malformedMapperReportsOnlyClosedDeclarationsAndPublishesNoSymbols() throws Exception {
        SqlEngine engine=new SqlEngine();
        FileExtractors extractors=new FileExtractors(from,to,engine,new ScriptPlanner(engine));
        for (String root:Arrays.asList("mapper","sqlMap")) {
            String before="<"+root+" namespace='app'>\r\n<sql id='columns'>[A]</sql>"+
                    "<select id='ready'>SELECT CAST(7 AS INT) AS [A]</select><select id='bad'>";
            for (String suffix:Arrays.asList("<![CDATA[ SELECT 2","<!-- broken","</update>")) {
                List<MapperSymbol> symbols=new ArrayList<>();
                List<UnitPlan> items=extractors.plan("xml",before+suffix,"xml",Collections.emptyList(),null,null,symbols::add);
                assertTrue(symbols.isEmpty());
                assertEquals(3,items.size());
                assertEquals(0,items.get(0).sqlUnits);
                assertEquals("ready",items.get(1).id);
                assertEquals(1,items.get(1).sqlUnits);
                assertEquals(-1,items.get(2).sqlUnits);
                assertEquals(before.length(),items.get(2).offset);
                for (UnitPlan item:items) assertTrue(item.edits.isEmpty());
            }
        }
    }

    @Test public void incompleteBlockKeepsKnownSqlButNeverOffersEdits() {
        String prefix="BEGIN_QUERY first\r\nSELECT CAST(1 AS INT) AS [A]\r\nEND_QUERY\r\n";
        for (String tail:java.util.Arrays.asList("BEGIN_QUERY next\nSELECT 2",
                "BEGIN_QUERY next\nSELECT 'unfinished\nEND_QUERY","BEGIN_QUERY first\nSELECT 2\nEND_QUERY")) {
            List<UnitPlan> units=QueryBlocks.plan(prefix+tail,"BEGIN_QUERY {id}","END_QUERY",from,to,new ScriptPlanner());
            assertEquals(2,units.size());
            assertEquals("first",units.get(0).id);
            assertEquals(1,units.get(0).sqlUnits);
            assertEquals("BLOCK_DEPENDENCY_REQUIRED",units.get(0).diagnostic);
            assertEquals(-1,units.get(1).sqlUnits);
            assertTrue(units.get(1).offset>=prefix.length());
            for (UnitPlan unit:units) assertTrue(unit.edits.isEmpty());
        }
    }

    @Test public void blockBudgetIncludesAllSurroundingText() {
        String sql="BEGIN_QUERY a\nSELECT 1::INT AS n\nEND_QUERY\nBEGIN_QUERY b\nSELECT 2::INT AS n\nEND_QUERY";
        Limits limits=Limits.builder().maxFileBytes(sql.length()+1).build();
        ScriptPlanner planner=new ScriptPlanner(new SqlEngine(SchemaCatalog.empty(),SchemaCatalog.empty(),limits));
        List<UnitPlan> protectedBlocks=QueryBlocks.plan(sql,"BEGIN_QUERY {id}","END_QUERY",
                new DialectProfile(Dialect.POSTGRESQL,"16"),new DialectProfile(Dialect.SQLSERVER,"2022"),planner);
        assertEquals(2,protectedBlocks.size());
        for (UnitPlan block:protectedBlocks) {
            assertEquals("PATCH_SIZE_LIMIT",block.diagnostic);
            assertTrue(block.edits.isEmpty());
        }
    }

    @Test public void declaredBlockScopeAndPortableGlob() {
        String raw="-- unrelated\nBEGIN_QUERY 업무.A\r\nSELECT CAST(1 AS INT) AS [A]\r\nEND_QUERY\r\n# 끝";
        List<UnitPlan> blocks=QueryBlocks.plan(raw,"BEGIN_QUERY {id}","END_QUERY",from,to,new ScriptPlanner());
        assertEquals("업무.A",blocks.get(0).id);
        assertEquals("[A]",blocks.get(0).edits.get(0).range.in(raw));
        assertTrue(new RelativeGlob("**/*.qry").matches("a.qry"));
        assertTrue(new RelativeGlob("**/vendor/**").matches("p/vendor"));
        assertTrue(new RelativeGlob("**/**/업무/?/*.sql").matches("소스/업무/𠀀/한글.sql"));
        assertFalse(new RelativeGlob("업무/??.sql").matches("업무/𠀀.sql"));
        assertTrue(new RelativeGlob("*/**/*?a.sql").matches("x/𠀀ab𠀀a.sql"));
        assertTrue(new RelativeGlob("a/**/b/**/c").matches("a/b/c"));
        assertFalse(new RelativeGlob("a/**/b/**/c").matches("a/c"));
        assertFalse(new RelativeGlob("dir/*.sql").matches("dir/sub/a.sql"));
    }

    @Test public void mapperRecognitionSkipsOnlyTerminatedLeadingInstructions() {
        String prefix="<?build 한글 ? data?>\r\n<?tool?>\t";
        for (Charset encoding:Arrays.asList(StandardCharsets.UTF_8,StandardCharsets.UTF_16BE,StandardCharsets.UTF_16LE)) {
            assertTrue(SourceDocument.xmlOpening((prefix+"<mapper/>").getBytes(encoding),null));
            for (String other:Arrays.asList(prefix,prefix+"SELECT 1","<?build <mapper/>","<?build \0?><mapper/>"))
                assertFalse(SourceDocument.xmlOpening(other.getBytes(encoding),null));
        }
    }

    @Test public void xmlOpeningIgnoresLongPaddingButNeverBinaryNulBytes() throws Exception {
        String xml=String.join("",Collections.nCopies(5000," "))+"<mapper/>";
        for (Charset encoding:Arrays.asList(StandardCharsets.UTF_8,StandardCharsets.UTF_16BE,StandardCharsets.UTF_16LE)) {
            assertTrue(SourceDocument.xmlOpening(xml.getBytes(encoding),encoding));
            assertTrue(SourceDocument.xmlOpening(xml.getBytes(encoding),null));
            if (!encoding.equals(StandardCharsets.UTF_8)) {
                byte[] padded=xml.getBytes(encoding);
                assertEquals("XML_ENCODING_REQUIRED",assertThrows(IllegalArgumentException.class,
                        ()->SourceDocument.decodeXml(padded,null)).getMessage());
                assertEquals(xml,SourceDocument.decodeXml(padded,encoding).text);
            }
            assertTrue(SourceDocument.xmlOpening(("\ufeff"+xml).getBytes(encoding),null));
        }
        assertFalse(SourceDocument.xmlOpening(new byte[]{0,1,60,97,62},null));
        assertSame(StandardCharsets.UTF_8,SourceDocument.encoding("utf8"));
        assertEquals(Charset.forName("MS949"),SourceDocument.encoding("ms949"));
        assertThrows(IllegalArgumentException.class,()->SourceDocument.encoding("UTF-32"));
    }

    @Test public void xmlSignatureIsEvidenceOfLayoutOnly() throws Exception {
        for (Charset order:new Charset[]{StandardCharsets.UTF_16LE,StandardCharsets.UTF_16BE}) {
            String root="<mapper><!-- 한글 --></mapper>";
            byte[] bare=root.getBytes(order);
            assertTrue(SourceDocument.xmlOpening(bare,null));
            assertEquals(root,SourceDocument.decodeXml(bare,order).text);
            try { SourceDocument.decodeXml(bare,null); fail(); }
            catch (IllegalArgumentException ex) { assertEquals("XML_ENCODING_REQUIRED",ex.getMessage()); }
            String xml="<?xml version='1.0' encoding='"+order.name()+"'?>"+root;
            assertEquals(xml,SourceDocument.decodeXml(xml.getBytes(order),null).text);
            try { SourceDocument.decodeXml(xml.getBytes(StandardCharsets.UTF_8),null); fail(); }
            catch (IllegalArgumentException ex) { assertEquals("XML_ENCODING_CONFLICT",ex.getMessage()); }
            String marked="\ufeff<?xml version='1.0' encoding='UTF-16'?>"+root;
            assertEquals(marked.substring(1),SourceDocument.decodeXml(marked.getBytes(order),null).text);
        }
        for (byte[] bytes:new byte[][]{{-1,-2,0,0,60,0,0,0},{0,0,-2,-1,0,0,0,60}}) {
            try { SourceDocument.decode(bytes,null); fail(); }
            catch (IllegalArgumentException ex) { assertEquals("ENCODING_UNSUPPORTED",ex.getMessage()); }
            try { SourceDocument.decodeXml(bytes,null); fail(); }
            catch (IllegalArgumentException ex) { assertEquals("ENCODING_UNSUPPORTED",ex.getMessage()); }
        }
    }

    @Test public void xmlEncodingDeclarationMustMatchTheBytes() throws Exception {
        Charset kr=Charset.forName("MS949");
        String value="<?xml version='1.0' encoding='MS949'?><mapper><!-- 한글 --></mapper>";
        assertEquals(value,SourceDocument.decodeXml(value.getBytes(kr),null).text);
        try { SourceDocument.decodeXml(value.getBytes(kr),StandardCharsets.UTF_8); fail("conflicting declaration"); }
        catch (IllegalArgumentException expected) { assertEquals("XML_ENCODING_CONFLICT",expected.getMessage()); }
    }

    @Test public void standardDtdUsesTheSameOfflineMapperResource() throws Exception {
        String identity="-//mybatis.org//DTD Mapper 3.0//EN";
        String oldUri="http://mybatis.org/dtd/mybatis-3-mapper.dtd";
        String xml="<?xml version='1.0' encoding='MS949'?>\r\n<!DOCTYPE mapper PUBLIC '"+identity+"'\r\n  '"+oldUri+"'>\r\n"+
                "<mapper namespace='demo.Keep'><!-- 원문 -->"+
                "<select id='value' resultType='int'>SELECT CAST(7 AS INT) AS n</select></mapper>";
        UnitPlan change=new MapperXml(xml).httpsDtd();
        assertEquals("",change.diagnostic);
        assertEquals(1,change.edits.size());
        TextEdit edit=change.edits.get(0);
        assertEquals(oldUri,edit.range.in(xml));
        String revised=xml.substring(0,edit.range.start)+edit.replacement+xml.substring(edit.range.end);
        assertEquals(xml.replace(oldUri,"https://mybatis.org/dtd/mybatis-3-mapper.dtd"),revised);
        org.apache.ibatis.builder.xml.XMLMapperEntityResolver resolver=new org.apache.ibatis.builder.xml.XMLMapperEntityResolver();
        try (java.io.InputStream before=resolver.resolveEntity(identity,oldUri).getByteStream();
             java.io.InputStream after=resolver.resolveEntity(identity,edit.replacement).getByteStream()) {
            assertArrayEquals(FileInput.read(before),FileInput.read(after));
        }
        Configuration before=new Configuration(),after=new Configuration();
        new XMLMapperBuilder(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)),before,"old.xml",before.getSqlFragments()).parse();
        new XMLMapperBuilder(new ByteArrayInputStream(revised.getBytes(StandardCharsets.UTF_8)),after,"new.xml",after.getSqlFragments()).parse();
        assertEquals(before.getMappedStatement("demo.Keep.value").getBoundSql(null).getSql(),
                after.getMappedStatement("demo.Keep.value").getBoundSql(null).getSql());
        assertEquals("MYBATIS_DTD_IDENTITY_REQUIRED",new MapperXml(xml.replace(oldUri,"https://example.invalid/mybatis-3-mapper.dtd")).httpsDtd().diagnostic);

        Path path=files.newFile("mapper.xml").toPath();
        byte[] original=xml.getBytes(Charset.forName("MS949"));
        Files.write(path,original);
        MigrationRequest.Builder request=MigrationRequest.builder().source(path).from("sqlserver").to("postgresql");
        try (JsmSession session=Jsm.open()) {
            assertTrue(session.convert(request.build()).getPlan().stream().noneMatch(entry->entry.queryId.equals("doctype")));
            assertTrue(session.convert(request.myBatisDtdHttps(true).build()).getPlan().stream().anyMatch(entry->
                    entry.queryId.equals("doctype") && entry.changes==1 && entry.ranges.get(0).rule.equals("mapper.dtd-system-id")));
        }
        assertArrayEquals(original,Files.readAllBytes(path));
    }

    @Test public void mybatisPreparedSqlMapsTypedMarkersBackToOriginalXml() throws Exception {
        String marker="#{item.id, jdbcType=INTEGER, typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String xml="<mapper namespace='m'><select id='one'>\r\n SELECT CAST("+marker+" AS INT) AS [First], "+
                "CAST("+marker+" AS INT) AS [Second] /* 한글 */\r\n </select></mapper>";
        UnitPlan plan=new MapperXml(xml).plan(from,to,new SqlEngine()).get(0);
        assertEquals(plan.diagnostic,"",plan.diagnostic);
        assertEquals(2,plan.edits.size());
        assertEquals(xml.indexOf("[First]"),plan.edits.get(0).range.start);
        assertEquals(xml.indexOf("[Second]"),plan.edits.get(1).range.start);
        assertEquals("\"First\"",plan.edits.get(0).replacement);
        StringBuilder candidate=new StringBuilder(xml);
        for (int i=plan.edits.size()-1;i>=0;i--) {
            TextEdit edit=plan.edits.get(i);
            candidate.replace(edit.range.start,edit.range.end,edit.replacement);
        }
        String expected="SELECT CAST(? AS INT) AS [First], CAST(? AS INT) AS [Second] /* 한글 */";
        for (String document:Arrays.asList(xml,candidate.toString())) {
            BoundSql bound=bound(document,Collections.singletonMap("item",Collections.singletonMap("id",7)));
            assertEquals(document.equals(xml)?expected:expected.replace("[First]","\"First\"").replace("[Second]","\"Second\""),bound.getSql());
            assertEquals(2,bound.getParameterMappings().size());
            for (ParameterMapping mapping:bound.getParameterMappings()) {
                assertEquals("item.id",mapping.getProperty());
                assertEquals(IntegerTypeHandler.class,mapping.getTypeHandler().getClass());
                assertEquals("INTEGER",mapping.getJdbcType().name());
                assertEquals(ParameterMode.IN,mapping.getMode());
            }
        }
        for (String changed:Arrays.asList(xml.replace("IntegerTypeHandler","CustomHandler"),
                xml.replace("/* 한글 */","/* #{inactive} */"),xml.replace("jdbcType=INTEGER","jdbcType=BIGINT"))) {
            UnitPlan unknown=new MapperXml(changed).plan(from,to,new SqlEngine()).get(0);
            assertFalse(unknown.diagnostic.isEmpty());
            assertTrue(unknown.edits.isEmpty());
        }
    }

    @Test public void ibatisKeyOrderAndReturnMatchTheInstalledRuntime() throws Exception {
        String open="<!DOCTYPE sqlMap PUBLIC '-//ibatis.apache.org//DTD SQL Map 2.0//EN' 'http://ibatis.apache.org/dtd/sql-map-2.dtd'>"+
                "<sqlMap namespace='example'><insert id='find' parameterClass='map'>";
        String value="#id,javaType=java.lang.Integer,jdbcType=INTEGER,handler=com.ibatis.sqlmap.engine.type.IntegerTypeHandler#";
        SqlEngine engine=new SqlEngine(plainWriteCatalog(from,"Microsoft SQL Server","16.0"),
                plainWriteCatalog(to,"PostgreSQL","16.0"));
        for (String type:Arrays.asList("","pre","post")) for (boolean first:Arrays.asList(true,false)) {
            boolean after=type.isEmpty()?!first:type.equals("post");
            String key="<selectKey keyProperty='id' resultClass='int'"+(type.isEmpty()?"":" type='"+type+"'")+">"+
                    "SELECT CAST(7 AS INT) AS [Key]</selectKey>";
            String sql="INSERT INTO [t](n) VALUES (CAST("+(after?"7":value)+" AS INT))";
            String xml=open+(first?key+sql:sql+key)+"</insert></sqlMap>";
            UnitPlan plan=new MapperXml(xml).plan(from,to,engine).get(0);
            assertEquals(type+" "+first,"",plan.diagnostic);
            assertEquals(2,plan.sqlUnits);
            assertEquals(2,plan.mapperPaths);
            StringBuilder target=new StringBuilder(xml);
            List<TextEdit> edits=new ArrayList<>(plan.edits);
            edits.sort(Comparator.comparingInt((TextEdit e)->e.range.start).reversed());
            for (TextEdit edit:edits) target.replace(edit.range.start,edit.range.end,edit.replacement);
            assertTrue(target.toString().contains("AS \"Key\""));
            for (String text:Arrays.asList(xml,target.toString())) {
                com.ibatis.sqlmap.engine.mapping.statement.InsertStatement insert=
                        (com.ibatis.sqlmap.engine.mapping.statement.InsertStatement)legacyStatement(text);
                assertEquals(after,insert.getSelectKeyStatement().isRunAfterSQL());
                assertEquals("id",insert.getSelectKeyStatement().getKeyProperty());
                String rendered=insert.getSql().getSql(legacyScope(insert),Collections.emptyMap());
                assertFalse(rendered.contains("SELECT"));
                assertEquals(!after,rendered.contains("?"));
            }
        }
    }

    @Test public void ibatisKeyQueryProtectsTheOwnerWhenLineNormalizationConsumesSql() throws Exception {
        String xml="<sqlMap namespace='m'><insert id='save'><selectKey keyProperty='id' resultClass='int'>"+
                "SELECT 1 -- disabled\r\n + 2</selectKey>INSERT INTO t VALUES (#id#)</insert>"+
                "<select id='other'>SELECT CAST(7 AS INT) AS [v]</select></sqlMap>";
        List<UnitPlan> result=new MapperXml(xml).plan(new DialectProfile(Dialect.SQLSERVER,"2022"),
                new DialectProfile(Dialect.POSTGRESQL,"16"),new SqlEngine());
        assertEquals("IBATIS_TEXT_NORMALIZATION_REQUIRED",result.get(0).diagnostic);
        assertEquals(2,result.get(0).sqlUnits);
        assertTrue(result.get(0).edits.isEmpty());
        assertFalse(result.get(1).edits.isEmpty());
    }

    @Test public void failedKeyAndFailedBodyKeepOneJointDecisionForTwoStatements() throws Exception {
        String xml="<mapper namespace='m'><insert id='save'><selectKey keyProperty='id' resultType='int'>"+
                "SELECT CAST(7 AS INT) AS [k]</selectKey>INSERT INTO missing(n) VALUES (1)</insert></mapper>";
        for (String source:Arrays.asList(xml,xml.replace("resultType='int'","resultType='string'"))) {
            UnitPlan decision=new MapperXml(source).plan(from,to,new SqlEngine()).get(0);
            assertEquals(2,decision.sqlUnits);
            assertFalse(decision.diagnostic.isEmpty());
            assertTrue(decision.edits.isEmpty());
        }
    }

    @Test public void ibatisRootPresenceSurvivesIncludesAndNestedConditions() throws Exception {
        String xml="<sqlMap namespace='example'><sql id='filter'>"+
                "<isParameterPresent> AND 4=4 </isParameterPresent></sql>"+
                "<select id='find' resultClass='int'>SELECT CAST(7 AS INT) AS [Amount] "+
                "<dynamic prepend=' WHERE '><isParameterPresent prepend=' AND '>2=2 "+
                "<isNotParameterPresent>AND (</isNotParameterPresent></isParameterPresent>"+
                "<isNotParameterPresent prepend=' AND '>3=3</isNotParameterPresent></dynamic>"+
                "<include refid='filter'/><include refid='filter'/></select></sqlMap>";
        MapperXml mapper=new MapperXml(xml);
        MapperXml.Fragments fragments=new MapperXml.Fragments();
        fragments.add(mapper);
        UnitPlan plan=mapper.plan(from,to,new SqlEngine(),ignored->{},fragments,(statement,property,expected)->false).get(1);
        assertEquals("",plan.diagnostic);
        assertEquals(2,plan.mapperPaths);
        assertEquals(1,plan.edits.size());
        assertEquals("[Amount]",plan.edits.get(0).range.in(xml));
    }

    @Test public void ibatisDynamicIncludesShareFirstPrependAcrossFragmentBoundaries() throws Exception {
        String xml="<sqlMap namespace='example'><sql id='term'>"+
                "<isParameterPresent prepend=' AND '>4=4</isParameterPresent>"+
                "<isNotParameterPresent prepend=' OR '>5=5</isNotParameterPresent></sql>"+
                "<sql id='filter'><include refid='term'/></sql>"+
                "<select id='find' resultClass='int'>SELECT CAST(7 AS INT) AS [Amount] "+
                "<dynamic prepend=' WHERE '><include refid='filter'/><include refid='term'/></dynamic>"+
                "</select></sqlMap>";
        MapperXml mapper=new MapperXml(xml);
        MapperXml.Fragments fragments=new MapperXml.Fragments();
        fragments.add(mapper);
        UnitPlan plan=mapper.plan(from,to,new SqlEngine(),ignored->{},fragments,(statement,property,expected)->false).get(2);
        assertEquals("",plan.diagnostic);
        assertEquals(2,plan.mapperPaths);
        assertEquals(1,plan.edits.size());
        assertEquals("[Amount]",plan.edits.get(0).range.in(xml));
    }

    @Test public void declaredParameterMapsBindOnlyPhysicalSlotsInDeclarationOrder() throws Exception {
        for (boolean legacy:new boolean[]{true,false}) {
            String header=legacy?
                    "<!DOCTYPE sqlMap PUBLIC '-//ibatis.apache.org//DTD SQL Map 2.0//EN' 'http://ibatis.apache.org/dtd/sql-map-2.dtd'><sqlMap":
                    "<!DOCTYPE mapper PUBLIC '-//mybatis.org//DTD Mapper 3.0//EN' 'http://mybatis.org/dtd/mybatis-3-mapper.dtd'><mapper";
            String handler=legacy?"com.ibatis.sqlmap.engine.type.IntegerTypeHandler":"org.apache.ibatis.type.IntegerTypeHandler";
            String parameter="<parameter property='upper' javaType='java.lang.Integer' jdbcType='INTEGER' typeHandler='"+handler+"'/>";
            String xml=header+" namespace='example'><parameterMap id='bounds' "+(legacy?"class":"type")+"='java.util.Map'>"+
                    parameter+parameter.replace("upper","lower")+"</parameterMap>"+
                    "<select id='find' parameterMap='bounds' "+(legacy?"resultClass":"resultType")+"='int'>"+
                    "SELECT CAST(7 AS INT) AS [Amount] WHERE 7 &lt; ? /* ? */ AND 7 &gt; ?</select>"+
                    (legacy?"</sqlMap>":"</mapper>");
            UnitPlan plan=new MapperXml(xml).plan(from,to,new SqlEngine()).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(1,plan.edits.size());
            TextEdit edit=plan.edits.get(0);
            assertEquals("[Amount]",edit.range.in(xml));
            String revised=xml.substring(0,edit.range.start)+edit.replacement+xml.substring(edit.range.end);
            for (String candidate:Arrays.asList(xml,revised)) {
                List<String> names=new ArrayList<>();
                if (legacy) {
                    com.ibatis.sqlmap.engine.mapping.statement.MappedStatement statement=legacyStatement(candidate);
                    names.addAll(legacyBindings(statement,legacyScope(statement),new HashMap<>()));
                } else {
                    Configuration config=new Configuration();
                    new XMLMapperBuilder(new ByteArrayInputStream(candidate.getBytes(StandardCharsets.UTF_8)),
                            config,"bounds.xml",config.getSqlFragments()).parse();
                    config.getMappedStatement("example.find").getBoundSql(new HashMap<>()).getParameterMappings()
                            .forEach(slot->names.add(slot.getProperty()));
                }
                assertEquals(Arrays.asList("upper","lower"),names);
            }
            String predicate="7 &lt; ? /* ? */ AND 7 &gt; ?";
            String included=xml.replace(predicate,"<include refid='filter'/>")
                    .replace("<select id='find'","<sql id='filter'>"+predicate+"</sql><select id='find'");
            UnitPlan shared=new MapperXml(included).plan(from,to,new SqlEngine()).get(1);
            assertEquals("",shared.diagnostic);
            assertEquals("[Amount]",shared.edits.get(0).range.in(included));
            String branch=legacy?"<isNotNull property='upper'>"+predicate+"</isNotNull>":
                    "<if test='upper != null'>"+predicate+"</if>";
            assertFalse(new MapperXml(included.replace(predicate,branch)).plan(from,to,new SqlEngine())
                    .get(1).diagnostic.isEmpty());
            for (String invalid:Arrays.asList(xml.replace("7 &gt; ?","7 &gt; 1"),
                    xml.replace("property='upper'","property='upper' mode='OUT'"),
                    xml.replace("parameterMap='bounds'","parameterMap='missing'"),
                    xml.replace(handler,"example.Handler"))) {
                UnitPlan rejected=new MapperXml(invalid).plan(from,to,new SqlEngine()).get(0);
                assertFalse(rejected.diagnostic.isEmpty());
                assertTrue(rejected.edits.isEmpty());
            }
        }
    }

    private static MapperXml.Inputs legacyIdBounds() {
        return new MapperXml.Inputs() {
            @Override public boolean conflicts(String statement,String property,MapperSymbol.ValueType type) { return false; }
            @Override public Integer legacyCollectionBound(String statement,String collection) {
                return statement.equals("example.find") && collection.equals("ids")?2:null;
            }
        };
    }

    @Test public void ibatisBareIterationUsesOnlyExplicitSeparators() throws Exception {
        for (boolean separator:new boolean[]{true,false}) {
            String xml="<!DOCTYPE sqlMap PUBLIC '-//ibatis.apache.org//DTD SQL Map 2.0//EN' 'http://ibatis.apache.org/dtd/sql-map-2.dtd'>\n"+
                    "<sqlMap namespace='example'><select id='find' parameterClass='map' resultClass='int'>"+
                    "SELECT CAST(7 AS INT) AS [Amount] WHERE 1=1 "+
                    "<iterate property='ids'"+(separator?" prepend=' AND ' conjunction=' AND '":"")+">"+
                    "<isNotNull property='ids[]'>"+(separator?"":" AND ")+
                    "7=#ids[],javaType=java.lang.Integer,jdbcType=INTEGER,handler=com.ibatis.sqlmap.engine.type.IntegerTypeHandler#"+
                    "</isNotNull></iterate></select></sqlMap>";
            MapperXml mapper=new MapperXml(xml);
            MapperXml.Fragments fragments=new MapperXml.Fragments();
            fragments.add(mapper);
            UnitPlan plan=mapper.plan(from,to,new SqlEngine(),ignored->{},fragments,legacyIdBounds()).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(1,plan.edits.size());
            String updated=xml.replace(plan.edits.get(0).range.in(xml),plan.edits.get(0).replacement);
            com.ibatis.sqlmap.engine.mapping.statement.MappedStatement original=legacyStatement(xml),target=legacyStatement(updated);
            for (int mask=0;mask<4;mask++) {
                Map<String,Object> args=new HashMap<>();
                args.put("ids",Arrays.asList((mask&1)==0?null:7,(mask&2)==0?null:8));
                com.ibatis.sqlmap.engine.scope.StatementScope a=legacyScope(original),b=legacyScope(target);
                String sql=original.getSql().getSql(a,args);
                assertEquals(sql.replace("[Amount]","\"Amount\""),target.getSql().getSql(b,args));
                List<String> slots=new ArrayList<>();
                for (int i=0;i<2;i++) if ((mask&(1<<i))!=0) slots.add("ids["+i+"]");
                assertEquals(slots,legacyBindings(original,a,args));
                assertEquals(slots,legacyBindings(target,b,args));
                assertEquals("SELECTCAST(7ASINT)AS[Amount]WHERE1=1"+
                        String.join("",Collections.nCopies(slots.size(),"AND7=?")),sql.replaceAll("\\s+",""));
            }
        }
    }

    @Test public void ibatisConditionalItemsKeepPhysicalIndicesAndOnlySeparateVisibleItems() throws Exception {
        String xml="<!DOCTYPE sqlMap PUBLIC '-//ibatis.apache.org//DTD SQL Map 2.0//EN' 'http://ibatis.apache.org/dtd/sql-map-2.dtd'>\n"+
                "<sqlMap namespace='example'><sql id='item'><isNotNull property='ids[]'>"+
                "#ids[],javaType=java.lang.Integer,jdbcType=INTEGER,handler=com.ibatis.sqlmap.engine.type.IntegerTypeHandler#</isNotNull></sql>"+
                "<sql id='body'><include refid='item'/></sql>"+
                "<select id='find' parameterClass='map' resultClass='int'>SELECT CAST(7 AS INT) AS [Amount] "+
                "<iterate property='ids' prepend=' WHERE ' open='7 IN (' close=')' conjunction=','>"+
                "<include refid='body'/></iterate></select></sqlMap>";
        MapperXml.Inputs inputs=legacyIdBounds();
        MapperXml mapper=new MapperXml(xml);
        MapperXml.Fragments fragments=new MapperXml.Fragments();
        fragments.add(mapper);
        UnitPlan plan=mapper.plan(from,to,new SqlEngine(),ignored->{},fragments,inputs).get(2);
        assertEquals("",plan.diagnostic);
        assertEquals(1,plan.edits.size());
        assertEquals("[Amount]",plan.edits.get(0).range.in(xml));
        String converted=xml.replace("[Amount]","\"Amount\"");
        com.ibatis.sqlmap.engine.mapping.statement.MappedStatement original=legacyStatement(xml),revised=legacyStatement(converted);
        for (int mask=0;mask<4;mask++) {
            Map<String,Object> parameters=new HashMap<>();
            parameters.put("ids",Arrays.asList((mask&1)==0?null:7,(mask&2)==0?null:8));
            List<String> keys=new ArrayList<>();
            for (int i=0;i<2;i++) if ((mask&(1<<i))!=0) keys.add("ids["+i+"]");
            com.ibatis.sqlmap.engine.scope.StatementScope a=legacyScope(original),b=legacyScope(revised);
            String sql=original.getSql().getSql(a,parameters);
            assertEquals(sql.replace("[Amount]","\"Amount\""),revised.getSql().getSql(b,parameters));
            assertEquals("SELECTCAST(7ASINT)AS[Amount]"+(mask==0?"":mask==3?"WHERE7IN(?,?)":"WHERE7IN(?)"),
                    sql.replaceAll("\\s+",""));
            assertEquals(keys,legacyBindings(original,a,parameters));
            assertEquals(keys,legacyBindings(revised,b,parameters));
        }
    }

    @Test public void ibatisIncludesInIterationsUseTheCurrentCollectionScope() throws Exception {
        String xml="<!DOCTYPE sqlMap PUBLIC '-//ibatis.apache.org//DTD SQL Map 2.0//EN' 'http://ibatis.apache.org/dtd/sql-map-2.dtd'>\n"+
                "<sqlMap namespace='example'><sql id='item'>"+
                "#ids[],javaType=java.lang.Integer,jdbcType=INTEGER,handler=com.ibatis.sqlmap.engine.type.IntegerTypeHandler#</sql>"+
                "<sql id='body'><include refid='item'/></sql>"+
                "<select id='find' parameterClass='map' resultClass='int'>SELECT CAST(7 AS INT) AS [Amount] "+
                "<iterate property='ids' prepend=' WHERE ' open='7 IN (' close=')' conjunction=','>"+
                "<include refid='body'/></iterate></select></sqlMap>";
        MapperXml.Inputs inputs=legacyIdBounds();
        MapperXml direct=new MapperXml(xml);
        MapperXml.Fragments raw=new MapperXml.Fragments();
        raw.add(direct);
        UnitPlan unindexed=direct.plan(from,to,new SqlEngine(),ignored->{},raw,inputs).get(2);
        assertEquals("IBATIS_ITERATE_BIND_REQUIRED",unindexed.diagnostic);
        assertTrue(unindexed.edits.isEmpty());
        com.ibatis.sqlmap.engine.mapping.statement.MappedStatement staticFragment=legacyStatement(xml);
        com.ibatis.sqlmap.engine.scope.StatementScope context=legacyScope(staticFragment);
        Map<String,Object> one=Collections.singletonMap("ids",Collections.singletonList(7));
        staticFragment.getSql().getSql(context,one);
        assertEquals(Collections.singletonList("ids[]"),legacyBindings(staticFragment,context,one));
        xml=xml.replace("<sql id='item'>","<sql id='item'><isNotNull property='ids'>")
                .replace("#</sql>","#</isNotNull></sql>");
        MapperXml mapper=new MapperXml(xml);
        MapperXml.Fragments fragments=new MapperXml.Fragments();
        fragments.add(mapper);
        UnitPlan plan=mapper.plan(from,to,new SqlEngine(),ignored->{},fragments,inputs).get(2);
        assertEquals("",plan.diagnostic);
        assertEquals(1,plan.edits.size());
        assertEquals("[Amount]",plan.edits.get(0).range.in(xml));
        String converted=xml.replace("[Amount]","\"Amount\"");
        com.ibatis.sqlmap.engine.mapping.statement.MappedStatement original=legacyStatement(xml),revised=legacyStatement(converted);
        for (int n=0;n<=2;n++) {
            Map<String,Object> parameters=new HashMap<>();
            parameters.put("ids",new ArrayList<>(Arrays.asList(7,8).subList(0,n)));
            com.ibatis.sqlmap.engine.scope.StatementScope a=legacyScope(original),b=legacyScope(revised);
            String sql=original.getSql().getSql(a,parameters);
            assertEquals(sql.replace("[Amount]","\"Amount\""),revised.getSql().getSql(b,parameters));
            assertEquals(Arrays.asList("ids[0]","ids[1]").subList(0,n),legacyBindings(original,a,parameters));
            assertEquals(legacyBindings(original,a,parameters),legacyBindings(revised,b,parameters));
        }
        MapperXml wrong=new MapperXml(xml.replace("#ids[]","#others[]"));
        MapperXml.Fragments invalid=new MapperXml.Fragments();
        invalid.add(wrong);
        UnitPlan rejected=wrong.plan(from,to,new SqlEngine(),ignored->{},invalid,inputs).get(2);
        assertEquals("IBATIS_ITERATE_BIND_REQUIRED",rejected.diagnostic);
        assertTrue(rejected.edits.isEmpty());
    }

    @Test public void ibatisPathsMatchRuntimePrependAndIterateBindings() throws Exception {
        String type=",javaType=java.lang.Integer,jdbcType=INTEGER,handler=com.ibatis.sqlmap.engine.type.IntegerTypeHandler#";
        String xml="<!DOCTYPE sqlMap PUBLIC '-//ibatis.apache.org//DTD SQL Map 2.0//EN' 'http://ibatis.apache.org/dtd/sql-map-2.dtd'>\r\n"+
                "<sqlMap namespace='example'><sql id='amount'>CAST(7 AS INT)</sql>"+
                "<select id='find' parameterClass='map' resultClass='int'>\r\n"+
                "  SELECT <include refid='amount'/> AS [Amount]\r\n"+
                "  <dynamic prepend=' WHERE '>\r\n"+
                "    <isNotNull property='lower' prepend=' AND '>CAST(#lower"+type+" AS INT) &gt; 0</isNotNull>\r\n"+
                "    <isNotNull property='upper' prepend=' AND '>CAST(#upper"+type+" AS INT) &gt; 0</isNotNull>\r\n"+
                "    <iterate property='ids' prepend=' AND ' open='7 IN (' close=')' conjunction=','>#ids[]"+type+"</iterate>\r\n"+
                "  </dynamic>\r\n</select></sqlMap>";
        MapperXml mapper=new MapperXml(xml);
        MapperXml.Fragments fragments=new MapperXml.Fragments();
        fragments.add(mapper);
        MapperXml.Inputs inputs=new MapperXml.Inputs() {
            @Override public boolean conflicts(String statement,String property,MapperSymbol.ValueType expected) { return false; }
            @Override public Integer legacyCollectionBound(String statement,String collection) {
                return statement.equals("example.find") && collection.equals("ids")?2:null;
            }
        };
        UnitPlan plan=mapper.plan(from,to,new SqlEngine(),ignored->{},fragments,inputs).get(1);
        assertEquals(plan.diagnostic,"",plan.diagnostic);
        assertEquals(1,plan.edits.size());
        TextEdit edit=plan.edits.get(0);
        assertEquals("[Amount]",edit.range.in(xml));
        String candidate=xml.substring(0,edit.range.start)+edit.replacement+xml.substring(edit.range.end);
        assertEquals(xml.replace("[Amount]","\"Amount\""),candidate);
        String nested=xml.replace("CAST(#lower"+type+" AS INT) &gt; 0",
                "<isNotNull property='enabled'>CAST(#lower"+type+" AS INT) &gt; 0</isNotNull>");
        MapperXml nestedMapper=new MapperXml(nested);
        MapperXml.Fragments nestedFragments=new MapperXml.Fragments();
        nestedFragments.add(nestedMapper);
        UnitPlan nestedPlan=nestedMapper.plan(from,to,new SqlEngine(),ignored->{},nestedFragments,inputs).get(1);
        assertEquals(nestedPlan.diagnostic,1,nestedPlan.edits.size());
        com.ibatis.sqlmap.engine.mapping.statement.MappedStatement nestedStatement=legacyStatement(nested);
        for (int mask=0;mask<4;mask++) {
            Map<String,Object> params=new HashMap<>();
            if ((mask&1)!=0) params.put("lower",3);
            if ((mask&2)!=0) params.put("enabled",1);
            params.put("ids",Collections.emptyList());
            com.ibatis.sqlmap.engine.scope.StatementScope state=legacyScope(nestedStatement);
            String rendered=nestedStatement.getSql().getSql(state,params);
            assertEquals(mask==3,rendered.contains(" WHERE "));
            assertEquals(mask==3?Collections.singletonList("lower"):Collections.emptyList(),
                    legacyBindings(nestedStatement,state,params));
        }
        String objectXml=xml.replace("#ids[]","#ids[].code");
        MapperXml objectMapper=new MapperXml(objectXml);
        MapperXml.Fragments objectFragments=new MapperXml.Fragments();
        objectFragments.add(objectMapper);
        UnitPlan objectPlan=objectMapper.plan(from,to,new SqlEngine(),ignored->{},objectFragments,inputs).get(1);
        assertEquals("",objectPlan.diagnostic);
        TextEdit objectEdit=objectPlan.edits.get(0);
        String objectCandidate=objectXml.substring(0,objectEdit.range.start)+objectEdit.replacement+
                objectXml.substring(objectEdit.range.end);
        Map<String,Object> objects=new HashMap<>();
        objects.put("ids",Arrays.asList(Collections.singletonMap("code",1),Collections.singletonMap("code",2)));
        for (String document:Arrays.asList(objectXml,objectCandidate)) {
            com.ibatis.sqlmap.engine.mapping.statement.MappedStatement statement=legacyStatement(document);
            com.ibatis.sqlmap.engine.scope.StatementScope scope=legacyScope(statement);
            statement.getSql().getSql(scope,objects);
            assertEquals(Arrays.asList("ids[0].code","ids[1].code"),legacyBindings(statement,scope,objects));
        }
        com.ibatis.sqlmap.engine.mapping.statement.MappedStatement original=legacyStatement(xml),revised=legacyStatement(candidate);
        for (int mask=0;mask<4;mask++) for (int size=0;size<=2;size++) {
            Map<String,Object> parameters=new HashMap<>();
            List<String> expected=new ArrayList<>();
            if ((mask&1)!=0) { parameters.put("lower",2); expected.add("lower"); }
            if ((mask&2)!=0) { parameters.put("upper",8); expected.add("upper"); }
            List<Integer> values=new ArrayList<>();
            for (int i=0;i<size;i++) { values.add(i+4); expected.add("ids["+i+"]"); }
            parameters.put("ids",values);
            com.ibatis.sqlmap.engine.scope.StatementScope source=legacyScope(original),target=legacyScope(revised);
            String sql=original.getSql().getSql(source,parameters);
            assertEquals(sql.replace("[Amount]","\"Amount\""),revised.getSql().getSql(target,parameters));
            assertEquals(!expected.isEmpty(),sql.contains(" WHERE "));
            assertEquals(expected,legacyBindings(original,source,parameters));
            assertEquals(expected,legacyBindings(revised,target,parameters));
        }

        Path file=files.newFile("ibatis.xml").toPath();
        Files.write(file,xml.getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            MigrationRequest.Builder builder=MigrationRequest.builder().source(file).from("sqlserver").to("postgresql");
            assertTrue(session.convert(builder.mapperCollectionBound("example.find","ids",2).build()).getPlan().stream()
                    .anyMatch(entry->"find".equals(entry.queryId) && entry.changes==1));
        }
        String comment="<sqlMap><select id='one'>SELECT CAST(7 AS INT) AS [Amount] -- inactive\r\n WHERE 1=1</select></sqlMap>";
        assertEquals("IBATIS_TEXT_NORMALIZATION_REQUIRED",new MapperXml(comment).plan(from,to,new SqlEngine()).get(0).diagnostic);
        assertEquals("FRAMEWORK_BIND_CONTRACT_REQUIRED",new MapperXml(comment.replace("-- inactive\r\n WHERE 1=1","/* #lower"+type+" */"))
                .plan(from,to,new SqlEngine()).get(0).diagnostic);
        try {
            new MapperXml(comment.replace("inactive","&#x2000000000000000;"));
            fail("invalid XML character reference");
        } catch (IllegalArgumentException expected) { assertEquals("XML_ENTITY_INVALID",expected.getMessage()); }
    }

    @Test public void nestedIbatisLoopsKeepParentIndicesAndSkipEmptyGroups() throws Exception {
        String xml="<!DOCTYPE sqlMap PUBLIC '-//ibatis.apache.org//DTD SQL Map 2.0//EN' 'http://ibatis.apache.org/dtd/sql-map-2.dtd'>"+
                "<sqlMap namespace='example'><select id='find' parameterClass='map' resultClass='int'>"+
                "SELECT CAST(7 AS INT) AS [Amount] <dynamic prepend=' WHERE '>"+
                "<iterate property='groups' prepend=' AND ' open='(' close=')' conjunction=' OR '>"+
                "<iterate property='groups[].ids' open='7 IN (' close=')' conjunction=','>"+
                "#groups[].ids[],javaType=java.lang.Integer,jdbcType=INTEGER,handler=com.ibatis.sqlmap.engine.type.IntegerTypeHandler#"+
                "</iterate></iterate></dynamic></select></sqlMap>";
        MapperXml.Inputs limits=new MapperXml.Inputs() {
            @Override public boolean conflicts(String statement,String property,MapperSymbol.ValueType type) { return false; }
            @Override public BindContract inputCapacity(boolean legacy,String statement,String property,java.sql.JDBCType handler) {
                return handler==java.sql.JDBCType.INTEGER?BindContract.integerRange(handler,0,100):null;
            }
            @Override public Integer legacyCollectionBound(String statement,String path) {
                return "groups".equals(path) || "groups.ids".equals(path)?2:null;
            }
        };
        UnitPlan plan=new MapperXml(xml).plan(from,to,new SqlEngine(),ignored->{},new MapperXml.Fragments(),limits).get(0);
        assertEquals("",plan.diagnostic);
        assertEquals(1,plan.edits.size());
        TextEdit edit=plan.edits.get(0);
        String candidate=xml.substring(0,edit.range.start)+edit.replacement+xml.substring(edit.range.end);
        com.ibatis.sqlmap.engine.mapping.statement.MappedStatement original=legacyStatement(xml),target=legacyStatement(candidate);
        for (int first=0;first<=2;first++) for (int second=0;second<=2;second++) {
            List<Map<String,List<Integer>>> groups=new ArrayList<>();
            List<String> names=new ArrayList<>();
            for (int length:new int[]{first,second}) {
                List<Integer> values=new ArrayList<>();
                for (int i=0;i<length;i++) {
                    names.add("groups["+groups.size()+"].ids["+i+"]");
                    values.add(i);
                }
                groups.add(Collections.singletonMap("ids",values));
            }
            Map<String,Object> input=Collections.singletonMap("groups",groups);
            com.ibatis.sqlmap.engine.scope.StatementScope a=legacyScope(original),b=legacyScope(target);
            String sql=original.getSql().getSql(a,input);
            assertEquals(sql.replace("[Amount]","\"Amount\""),target.getSql().getSql(b,input));
            assertEquals(!names.isEmpty(),sql.contains(" WHERE "));
            assertEquals(names,legacyBindings(original,a,input));
            assertEquals(names,legacyBindings(target,b,input));
        }
        String marker=",javaType=java.lang.Integer,jdbcType=INTEGER,handler=com.ibatis.sqlmap.engine.type.IntegerTypeHandler#";
        String mixed=xml.replace("#groups[].ids[]"+marker,
                "CAST(#groups[].base"+marker+" AS BIGINT) + CAST(#groups[].ids[]"+marker+" AS BIGINT) + CAST(#offset"+marker+" AS BIGINT)");
        UnitPlan combined=new MapperXml(mixed).plan(from,to,new SqlEngine(),ignored->{},new MapperXml.Fragments(),limits).get(0);
        assertEquals(combined.offset+" "+combined.subject+" "+combined.valueFlow,"",combined.diagnostic);
        Map<String,Object> parameters=new HashMap<>(),group=new HashMap<>();
        group.put("base",2);
        group.put("ids",Arrays.asList(1,2));
        parameters.put("offset",3);
        parameters.put("groups",Arrays.asList(Collections.singletonMap("ids",Collections.emptyList()),group));
        com.ibatis.sqlmap.engine.mapping.statement.MappedStatement statement=legacyStatement(mixed);
        com.ibatis.sqlmap.engine.scope.StatementScope scope=legacyScope(statement);
        statement.getSql().getSql(scope,parameters);
        assertEquals(Arrays.asList("groups[1].base","groups[1].ids[0]","offset",
                "groups[1].base","groups[1].ids[1]","offset"),legacyBindings(statement,scope,parameters));
        String split=mixed.replace(" + ","<![CDATA[ + ]]><!-- 합산 -->");
        UnitPlan splitPlan=new MapperXml(split).plan(from,to,new SqlEngine(),
                ignored->{},new MapperXml.Fragments(),limits).get(0);
        assertEquals("",splitPlan.diagnostic);
        TextEdit change=splitPlan.edits.get(0);
        String changed=split.substring(0,change.range.start)+change.replacement+split.substring(change.range.end);
        for (String document:Arrays.asList(split,changed)) {
            assertTrue(document.contains("<![CDATA[ + ]]><!-- 합산 -->"));
            com.ibatis.sqlmap.engine.mapping.statement.MappedStatement mapped=legacyStatement(document);
            com.ibatis.sqlmap.engine.scope.StatementScope run=legacyScope(mapped);
            mapped.getSql().getSql(run,parameters);
            assertEquals(Arrays.asList("groups[1].base","groups[1].ids[0]","offset",
                    "groups[1].base","groups[1].ids[1]","offset"),legacyBindings(mapped,run,parameters));
        }
        String wrong=xml.replace("#groups[].ids[]","#ids[]");
        assertEquals("IBATIS_ITERATE_BIND_REQUIRED",new MapperXml(wrong).plan(from,to,new SqlEngine(),
                ignored->{},new MapperXml.Fragments(),limits).get(0).diagnostic);
    }

    private static com.ibatis.sqlmap.engine.mapping.statement.MappedStatement legacyStatement(String xml) throws Exception {
        com.ibatis.sqlmap.engine.builder.xml.XmlParserState state=new com.ibatis.sqlmap.engine.builder.xml.XmlParserState();
        state.setUseStatementNamespaces(true);
        new com.ibatis.sqlmap.engine.builder.xml.SqlMapParser(state).parse(new StringReader(xml));
        return state.getConfig().getClient().getDelegate().getMappedStatement("example.find");
    }

    private static com.ibatis.sqlmap.engine.scope.StatementScope legacyScope(com.ibatis.sqlmap.engine.mapping.statement.MappedStatement statement) {
        com.ibatis.sqlmap.engine.scope.StatementScope scope=new com.ibatis.sqlmap.engine.scope.StatementScope(new com.ibatis.sqlmap.engine.scope.SessionScope());
        statement.initRequest(scope);
        return scope;
    }

    private static List<String> legacyBindings(com.ibatis.sqlmap.engine.mapping.statement.MappedStatement statement,
                                               com.ibatis.sqlmap.engine.scope.StatementScope scope,Map<String,Object> parameters) {
        List<String> names=new ArrayList<>();
        for (com.ibatis.sqlmap.engine.mapping.parameter.ParameterMapping binding:statement.getSql().getParameterMap(scope,parameters).getParameterMappings()) {
            assertEquals("INTEGER",binding.getJdbcTypeName());
            assertEquals("com.ibatis.sqlmap.engine.type.IntegerTypeHandler",binding.getTypeHandler().getClass().getName());
            names.add(binding.getPropertyName());
        }
        return names;
    }

    @Test public void trimRerendersEachBranchAndProtectsGeneratedSql() throws Exception {
        String expr="ISNULL(CAST(NULL AS INT), CAST(1 AS INT)) IS NOT NULL";
        for (String wrapper:Arrays.asList("<where>@</where>","<trim prefix='WHERE' prefixOverrides='AND '>@</trim>")) {
            String xml="<mapper namespace='m'><select id='one'>SELECT CAST(1 AS INT) AS [X]"+
                    wrapper.replace("@","<if test='show'> AND <trim>"+expr+"</trim> </if>")+"</select></mapper>";
            UnitPlan plan=new MapperXml(xml).plan(from,to,new SqlEngine()).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(2,plan.edits.size());
            StringBuilder revised=new StringBuilder(xml);
            for (int i=plan.edits.size()-1;i>=0;i--) {
                TextEdit e=plan.edits.get(i);
                revised.replace(e.range.start,e.range.end,e.replacement);
            }
            for (boolean show:new boolean[]{false,true}) {
                Map<String,Boolean> params=Collections.singletonMap("show",show);
                String sql=bound(xml,params).getSql();
                assertEquals(show,sql.contains("WHERE"));
                assertEquals(sql.replace("[X]","\"X\"").replace("ISNULL","COALESCE"),bound(revised.toString(),params).getSql());
            }
        }
        String trim="<mapper namespace='m'><select id='q'><trim suffixOverrides='&quot;X&quot;'>"+
                "SELECT CAST(1 AS INT) AS [X]</trim></select></mapper>";
        UnitPlan conflict=new MapperXml(trim).plan(from,to,new SqlEngine()).get(0);
        assertEquals("TEMPLATE_RENDER_CHANGED",conflict.diagnostic);
        assertTrue(conflict.edits.isEmpty());
    }

    @Test public void optionalLoopSeparatorsFollowFirstEmittedItem() throws Exception {
        String xml="<mapper namespace='m'><select id='q'>SELECT CAST(7 AS INT) AS [X]<where>"+
                "<foreach collection='ids' item='v' separator=' OR '><if test='v != null'>"+
                "CAST(7 AS INT) IN (#{v,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler})"+
                "</if></foreach></where></select></mapper>";
        Path mapper=Files.write(files.getRoot().toPath().resolve("optional.xml"),xml.getBytes(StandardCharsets.UTF_8));
        MigrationRequest request=MigrationRequest.builder().source(mapper).from("sqlserver").to("postgresql")
                .mapperCollectionBound("m.q","ids",3).limits(Limits.builder().maxVariants(15).build()).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request);
            assertTrue(result.getDiagnostics().isEmpty()?"":result.getDiagnostics().get(0).code,result.getDiagnostics().isEmpty());
            assertEquals(1,result.getPlan().get(0).changes);
        }
        for (List<Integer> ids:Arrays.asList(Arrays.asList(null,7,8),Arrays.asList(7,null,8),Arrays.<Integer>asList(null,null))) {
            Map<String,?> params=Collections.singletonMap("ids",ids);
            BoundSql a=bound(xml,params),b=bound(xml.replace("[X]","\"X\""),params);
            String predicate="CAST(7 AS INT) IN (?)";
            assertEquals("SELECT CAST(7 AS INT) AS [X]"+(ids.contains(7)?" WHERE "+predicate+" OR "+predicate:""),a.getSql());
            assertEquals(a.getSql().replace("[X]","\"X\""),b.getSql());
            assertEquals(ids.contains(7)?2:0,b.getParameterMappings().size());
        }
    }

    @Test public void mapperInputDefectKeepsSiblingAnalysisAndDiscardsPartialFacts() throws Exception {
        String marker="#{amount,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String xml="<mapper namespace='m'><select id='first'>SELECT CAST(1 AS INT) AS [A]</select>"+
                "<select id='failure'>SELECT CAST("+marker+" AS INT) AS [B]</select>"+
                "<select id='profile'>SELECT CAST(2 AS INT) AS [C]</select>"+
                "<select id='last'>SELECT CAST("+marker+" AS INT) AS [D]</select></mapper>";
        MapperXml mapper=new MapperXml(xml);
        MapperXml.Fragments fragments=new MapperXml.Fragments();
        fragments.add(mapper);
        List<MapperSymbol> facts=new ArrayList<>();
        List<UnitPlan> units=mapper.plan(from,to,new SqlEngine(),facts::add,fragments,(statement,key,type)->{
            if (statement.equals("m.failure")) throw new IllegalStateException("private data");
            return false;
        },(namespace,id)->id.equals("profile")?new MapperXml.StatementOrigin(null,null,""):null);
        assertEquals(4,units.size());
        assertEquals(1,units.get(0).edits.size());
        assertEquals("MAPPER_INTERNAL_FAILURE",units.get(1).diagnostic);
        assertEquals(64,units.get(1).subject.length());
        assertEquals("SOURCE_PROFILE_CONFLICT",units.get(2).diagnostic);
        assertEquals(1,units.get(3).edits.size());
        assertTrue(facts.stream().noneMatch(s->s.owner.equals("failure")));
        assertTrue(facts.stream().anyMatch(s->s.owner.equals("last")));
        assertThrows(LinkageError.class,()->mapper.plan(from,to,new SqlEngine(),ignored->{},fragments,
                (statement,key,type)->{throw new LinkageError();}));
    }

    @Test public void invalidMapperPathsStayLocalToTheirStatements() throws Exception {
        String longPath=String.join(".",Collections.nCopies(20000,"a"));
        assertTrue(ParameterStyle.propertyPath(longPath));
        for (String path:Arrays.asList(null,"","a..b","a.0","a.","_1.0b",longPath+"."))
            assertFalse(ParameterStyle.propertyPath(path));
        String valid="SELECT CAST(7 AS INT) AS [X]";
        String xml="<mapper namespace='m'><select id='first'>"+valid+"</select>"+
                "<select id='   '>"+valid+"</select><select>"+valid+"</select>"+
                "<select id='missing'><bind name='a'/>"+valid+"</select>"+
                "<select id='deep'><bind name='a' value='"+longPath+"'/>"+valid+"</select>"+
                "<select id='last'>"+valid+"</select></mapper>";
        List<UnitPlan> plans=new MapperXml(xml).plan(from,to,new SqlEngine());
        assertEquals(6,plans.size());
        assertEquals(1,plans.get(0).edits.size());
        for (int i=1;i<=4;i++) {
            assertEquals(i<=2?"MAPPER_ID_CONFLICT":"MYBATIS_OGNL_BIND_SCOPE_REQUIRED",plans.get(i).diagnostic);
            assertTrue(plans.get(i).edits.isEmpty());
        }
        assertEquals(1,plans.get(5).edits.size());
    }

    @Test public void nationalStringHandlerIsDistinctFromOrdinaryString() throws Exception {
        String marker="#{v,javaType=java.lang.String,jdbcType=NVARCHAR,typeHandler=org.apache.ibatis.type.NStringTypeHandler}";
        String query="SELECT CAST("+marker+" AS VARCHAR(8)) AS [x]";
        SqlSource runtime=new XMLLanguageDriver().createSqlSource(new Configuration(),query,Map.class);
        org.apache.ibatis.mapping.ParameterMapping parameter=runtime.getBoundSql(Collections.singletonMap("v","한"))
                .getParameterMappings().get(0);
        assertEquals(org.apache.ibatis.type.JdbcType.NVARCHAR,parameter.getJdbcType());
        assertTrue(parameter.getTypeHandler() instanceof org.apache.ibatis.type.NStringTypeHandler);
        String xml="<mapper namespace='m'><select id='read'>"+query+"</select></mapper>";
        for (String candidate:Arrays.asList(xml,xml.replace("NStringTypeHandler","StringTypeHandler"),
                xml.replace("jdbcType=NVARCHAR","jdbcType=VARCHAR"))) {
            MapperXml mapper=new MapperXml(candidate);
            MapperXml.Fragments fragments=new MapperXml.Fragments();
            fragments.add(mapper);
            List<MapperSymbol> symbols=new ArrayList<>();
            UnitPlan plan=mapper.plan(from,to,new SqlEngine(),symbols::add,fragments,
                    (statement,property,type)->true,(namespace,id)->null).get(0);
            assertTrue(plan.edits.isEmpty());
            if (candidate.equals(xml)) {
                assertEquals("BIND_HANDLER_TYPE_CONFLICT",plan.diagnostic);
                assertTrue(symbols.stream().anyMatch(fact->fact.kind==MapperSymbol.Kind.BIND_USE &&
                        fact.valueType==MapperSymbol.ValueType.STRING && fact.flow.endsWith("JDBC_NVARCHAR")));
            } else assertFalse(plan.diagnostic.isEmpty());
        }
        String legacy="<sqlMap namespace='m'><select id='read'>"+query.replace(marker,
                "#v,javaType=java.lang.String,jdbcType=NVARCHAR,handler=org.apache.ibatis.type.NStringTypeHandler#")+
                "</select></sqlMap>";
        MapperXml mapper=new MapperXml(legacy);
        MapperXml.Fragments fragments=new MapperXml.Fragments();
        fragments.add(mapper);
        UnitPlan rejected=mapper.plan(from,to,new SqlEngine(),ignored->{},fragments,
                (statement,property,type)->false,(namespace,id)->null).get(0);
        assertFalse(rejected.diagnostic.isEmpty());
        assertTrue(rejected.edits.isEmpty());
    }

    @Test public void staticIncludesPreserveCapturedDecisionsAcrossCachedAndTrimmedUses() throws Exception {
        String prefix="<mapper namespace='m'><sql id='fixed'> AND 2=2 </sql>"+
                "<sql id='nested'><trim><include refid='fixed'/></trim></sql>"+
                "<select id='read'><bind name='a' value='input'/><bind name='b' value='a'/>"+
                "SELECT CAST(7 AS INT) AS [X] WHERE 1=1 ";
        String pair="<if test='a == null'> AND 3=3 </if><include refid='nested'/>"+
                "<if test='b != null'> AND 4=4 </if>";
        String suffix="</select></mapper>";
        for (String body:Arrays.asList(pair,pair+pair+pair+pair+pair+pair+pair+pair)) {
            UnitPlan plan=new MapperXml(prefix+body+suffix).plan(from,to,new SqlEngine()).get(2);
            assertEquals("",plan.diagnostic);
            assertEquals(2,plan.mapperPaths);
            assertEquals(1,plan.edits.size());
        }
        String impossible="<if test='a == null and b != null'> AND ( </if>";
        String fixedChoice="<choose><when test='a == null and b != null'> AND ( </when>"+
                "<otherwise> AND 5=5 </otherwise></choose>";
        for (String neutral:Arrays.asList(impossible,fixedChoice)) {
            String fixed=pair.replace("<include refid='nested'/>",neutral);
            UnitPlan resolved=new MapperXml(prefix+fixed+suffix).plan(from,to,new SqlEngine()).get(2);
            assertEquals("",resolved.diagnostic);
            assertEquals(2,resolved.mapperPaths);
        }
        String independent=pair.replace("b != null","b.field != null");
        UnitPlan separate=new MapperXml(prefix+independent+suffix).plan(from,to,new SqlEngine()).get(2);
        assertEquals(4,separate.mapperPaths);
    }

    @Test public void shortCircuitRowsSurviveRepeatedFragmentsWithoutFixingUnreadInputs() throws Exception {
        String fragment="<sql id='filters'><if test='a != null'> AND 1=1 "+
                "<if test='b != null'> AND 2=2 </if></if></sql>";
        String include="<include refid='filters'/>";
        String repeated=String.join("",Collections.nCopies(10,include));
        String xml="<mapper namespace='m'>"+fragment+"<select id='read'>"+
                "<bind name='a' value='left'/><bind name='b' value='right'/>"+
                "SELECT CAST(7 AS INT) AS [X] WHERE 1=1 "+repeated+"</select></mapper>";
        UnitPlan nested=new MapperXml(xml).plan(from,to,new SqlEngine()).get(1);
        assertEquals("",nested.diagnostic);
        assertEquals(3,nested.mapperPaths);
        String independent="<if test='b == null'> AND 3=3 </if>";
        for (String paths:Arrays.asList(independent+repeated,repeated+independent)) {
            UnitPlan combined=new MapperXml(xml.replace(repeated,paths)).plan(from,to,new SqlEngine()).get(1);
            assertEquals("",combined.diagnostic);
            assertEquals(4,combined.mapperPaths);
            assertEquals(1,combined.edits.size());
        }
    }

    @Test public void chooseRejectionsConstrainOnlyLaterArmsAndTheirIncludes() throws Exception {
        String xml="<mapper namespace='m'><sql id='fragment'>"+
                "<if test='a == null or b == null'> AND ( </if></sql>"+
                "<select id='read'><bind name='a' value='input'/><bind name='b' value='other'/>"+
                "SELECT CAST(7 AS INT) AS [X] WHERE 1=1 "+
                "<choose><when test='a == null'> AND 1=1 </when>"+
                "<when test='a != null and b == null'><if test='a == null'> AND ( </if> AND 2=2 </when>"+
                "<otherwise><include refid='fragment'/> AND 3=3 </otherwise></choose>"+
                "<if test='a == null'> AND 4=4 </if></select></mapper>";
        UnitPlan plan=new MapperXml(xml).plan(from,to,new SqlEngine()).get(1);
        assertEquals("",plan.diagnostic);
        assertEquals(3,plan.mapperPaths);
        assertEquals(1,plan.edits.size());
        UnitPlan reachable=new MapperXml(xml.replace("a == null or b == null","a != null or b == null"))
                .plan(from,to,new SqlEngine()).get(1);
        assertFalse(reachable.diagnostic.isEmpty());
        assertTrue(reachable.edits.isEmpty());
    }

    @Test public void repeatedBoundNullTestsRetainOnlyConsistentMapperPaths() throws Exception {
        String prefix="<mapper namespace='m'><select id='read'><bind name='a' value='first'/>"+
                "<bind name='b' value='second'/>SELECT CAST(7 AS INT) AS [X] WHERE 1=1 ";
        String suffix="</select></mapper>";
        String conditions="<if test='a == null'> AND 2=2 </if><if test='b != null'> AND 3=3 </if>"+
                "<if test='a != null'> AND 4=4 </if><if test='b == null'> AND 5=5 </if>";
        String choice="<choose><when test='b == null'> AND 6=6 </when><otherwise> AND 7=7 </otherwise></choose>";
        String xml=prefix+conditions+choice+conditions+conditions+suffix;
        UnitPlan result=new MapperXml(xml).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",result.diagnostic);
        assertEquals(4,result.mapperPaths);
        assertFalse(result.edits.isEmpty());
        String copied=prefix.replace("value='second'","value='a'");
        String reversed=choice.replace("b == null","null == b");
        assertEquals(2,new MapperXml(copied+conditions+reversed+suffix).plan(from,to,new SqlEngine()).get(0).mapperPaths);
        String chain="<choose><when test='a == null'> AND 2=2 </when>"+
                "<when test='b == null'> AND 3=3 </when><when test='a != null'> AND 4=4 </when>"+
                "<otherwise> AND 5=5 </otherwise></choose>";
        assertEquals(2,new MapperXml(copied+chain+suffix).plan(from,to,new SqlEngine()).get(0).mapperPaths);
        for (String negated:Arrays.asList("!(null == b)","not ((b == null))","((b != null))")) {
            String nested="<if test='(a == null)'> AND 7=7 <if test='"+negated+"'> AND 8=8 </if></if>";
            UnitPlan repeated=new MapperXml(copied+chain+nested+conditions+suffix).plan(from,to,new SqlEngine()).get(0);
            assertEquals("",repeated.diagnostic);
            assertEquals(2,repeated.mapperPaths);
        }
        String paired="<sql id='pair'><if test='b != null'> AND 3=3 </if></sql>";
        String withInclude=copied.replace("<select",paired+"<select")+
                "<if test='a == null'> AND 1=1 <include refid='pair'/></if>"+chain+suffix;
        UnitPlan joined=new MapperXml(withInclude).plan(from,to,new SqlEngine()).get(1);
        assertEquals("",joined.diagnostic);
        assertEquals(2,joined.mapperPaths);
        String repeated="<if test='(a == null and null == b) or !(b != null)'> AND 6=6 </if>"+
                "<if test='not (a == null or null == b)'> AND 7=7 </if>";
        UnitPlan agreed=new MapperXml(copied+repeated+conditions+suffix).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",agreed.diagnostic);
        assertEquals(2,agreed.mapperPaths);
        String fixed="<if test='a == null and b != null'> AND 8=8 </if>"+
                "<if test='a != null or b == null'> AND 9=9 </if>";
        UnitPlan certain=new MapperXml(copied+fixed+suffix).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",certain.diagnostic);
        assertEquals(1,certain.mapperPaths);
        UnitPlan independentInputs=new MapperXml(prefix+fixed+suffix).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",independentInputs.diagnostic);
        assertEquals(4,independentInputs.mapperPaths);
        String opaque="<if test='a == null and a.id != null'> AND 8=8 </if>";
        assertEquals(4,new MapperXml(copied+opaque+opaque+suffix).plan(from,to,new SqlEngine()).get(0).mapperPaths);
        String nestedChoice="<choose><when test='a == null'><if test='b == null'> AND 2=2 </if>"+
                "<if test='a != null'> AND ( </if></when>"+
                "<otherwise><if test='b != null'> AND 3=3 </if><if test='a == null'> AND ) </if></otherwise></choose>";
        UnitPlan nestedPlan=new MapperXml(copied+nestedChoice+conditions+suffix).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",nestedPlan.diagnostic);
        assertEquals(2,nestedPlan.mapperPaths);
        String guardedInclude="<sql id='inner'><if test='a == null'> AND 2=2 </if>"+
                "<if test='b != null'> AND 3=3 </if></sql>";
        String repeatedInclude=copied.replace("<select",guardedInclude+"<select")+
                "<choose><when test='a == null'><include refid='inner'/></when>"+
                "<otherwise><include refid='inner'/></otherwise></choose>"+suffix;
        UnitPlan selected=new MapperXml(repeatedInclude).plan(from,to,new SqlEngine()).get(1);
        assertEquals("",selected.diagnostic);
        assertEquals(2,selected.mapperPaths);
        String reread=prefix.replace("value='second'","value='first'");
        assertEquals(4,new MapperXml(reread+conditions+reversed+suffix).plan(from,to,new SqlEngine()).get(0).mapperPaths);
        String fragment="<sql id='guard'><if test='a != null'> AND 8=8 </if></sql>";
        String include="<include refid='guard'/>";
        String shared=prefix.replace("<select",fragment+"<select")+include+include+
                "<trim><if test='null == a'> AND 9=9 </if></trim>"+suffix;
        UnitPlan linked=new MapperXml(shared).plan(from,to,new SqlEngine()).get(1);
        assertEquals("",linked.diagnostic);
        assertEquals(2,linked.mapperPaths);
        String compound="<sql id='guard'><if test='b == null'> AND 3=3 </if>"+
                "<if test='a != null'> AND 4=4 </if></sql>";
        String mixed=prefix.replace("<select",compound+"<select")+
                "<if test='a == null'> AND 2=2 </if>"+include+include+conditions+suffix;
        UnitPlan combined=new MapperXml(mixed).plan(from,to,new SqlEngine()).get(1);
        assertEquals("",combined.diagnostic);
        assertEquals(4,combined.mapperPaths);
        String getters=prefix+"<if test='a.id == null'> AND 2=2 </if>"+
                "<if test='a.id != null'> AND 3=3 </if>"+suffix;
        UnitPlan independent=new MapperXml(getters).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",independent.diagnostic);
        assertEquals(4,independent.mapperPaths);
    }

    @Test public void dynamicRootAccessDoesNotResolveThroughAShadowingAlias() throws Exception {
        String marker=",jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String xml="<mapper namespace='m'><select id='read'><bind name='v' value='_parameter.other'/>"+
                "SELECT CAST(#{v"+marker+" AS INT) AS [A], CAST(#{_parameter.v"+marker+" AS INT) AS [B]</select></mapper>";
        MapperXml mapper=new MapperXml(xml);
        MapperXml.Fragments fragments=new MapperXml.Fragments();
        fragments.add(mapper);
        List<String> properties=new ArrayList<>();
        List<UnitPlan> plans=mapper.plan(from,to,new SqlEngine(),ignored->{},fragments,(statement,key,type)->{
            properties.add(key);
            return key.equals("v");
        },(namespace,id)->null);
        assertTrue(properties.contains("other"));
        assertTrue(properties.contains("v"));
        assertEquals("BIND_HANDLER_TYPE_CONFLICT",plans.get(0).diagnostic);
        assertTrue(plans.get(0).edits.isEmpty());
    }

    @Test public void malformedGeneratedKeyListsStayLocal() throws Exception {
        String commas=String.join("",Collections.nCopies(4096,","));
        for (String attributes:Arrays.asList("keyProperty='id"+commas+"'",
                "keyProperty='id,n' keyColumn='id,n"+commas+"'")) {
            String xml="<mapper namespace='m'><insert id='broken'><selectKey "+attributes+
                    " order='BEFORE' resultType='map'>SELECT 1 AS id,2 AS n</selectKey>"+
                    "INSERT INTO t VALUES(1)</insert><select id='ok'>SELECT CAST(1 AS INT) AS [b]</select></mapper>";
            List<UnitPlan> plans=new MapperXml(xml).plan(from,to,new SqlEngine());
            assertEquals(2,plans.size());
            assertTrue(plans.get(0).diagnostic.startsWith("SELECT_KEY_"));
            assertTrue(plans.get(0).edits.isEmpty());
            assertEquals("",plans.get(1).diagnostic);
        }
    }

    @Test public void malformedOptionsCannotBorrowAnUnknownTypeOrBlockSiblingQueries() throws Exception {
        for (boolean legacy:new boolean[]{false,true}) {
            String root=legacy?"sqlMap":"mapper";
            for (String bad:Arrays.asList("jdbcType=INTEGER,jdbcType=BIGINT","javaType= ","mode==IN","typeHandler","=INTEGER")) {
                String marker=legacy?"#id,"+bad+"#":"#{id,"+bad+"}";
                String xml="<"+root+" namespace='m'><select id='ok1'>SELECT CAST(1 AS INT) AS [A]</select>"+
                        "<select id='invalid'>SELECT CAST("+marker+" AS INT) AS [K]</select>"+
                        "<select id='ok2'>SELECT CAST(2 AS INT) AS [B]</select></"+root+">";
                List<UnitPlan> plans=new MapperXml(xml).plan(from,to,new SqlEngine());
                assertEquals(3,plans.size());
                assertEquals(marker,"BIND_OPTIONS_CONFLICT",plans.get(1).diagnostic);
                assertTrue(plans.get(1).edits.isEmpty());
                for (int i:new int[]{0,2}) {
                    assertEquals("",plans.get(i).diagnostic);
                    assertEquals(1,plans.get(i).edits.size());
                }
            }
        }
    }

    @Test public void excessiveBindingOptionsProtectOnlyTheirStatement() throws Exception {
        String commas=String.join("",Collections.nCopies(4096,","));
        String xml="<mapper namespace='m'><select id='broken'>SELECT CAST(#{id"+commas+"} AS INT) AS [a]</select>"+
                "<select id='ok'>SELECT CAST(1 AS INT) AS [b]</select></mapper>";
        List<UnitPlan> plans=new MapperXml(xml).plan(from,to,new SqlEngine());
        assertEquals(2,plans.size());
        assertEquals("BIND_OPTIONS_CONFLICT",plans.get(0).diagnostic);
        assertTrue(plans.get(0).edits.isEmpty());
        assertEquals("",plans.get(1).diagnostic);
    }

    @Test public void invalidMapperEnumsNeverDegradeIntoUnknownBindEvidence() throws Exception {
        for (String bad:Arrays.asList("mode=IN_OUT","mode=OUT","jdbcType=integer","jdbcType=REF_CURSOR",
                "numericScale=-1","jdbcType=DECIMAL,numericScale=2")) {
            String marker="#{id,"+bad+"}";
            String xml="<mapper namespace='m'><select id='bad'>SELECT CAST("+marker+
                    " AS INT) AS [K]</select><select id='ok'>SELECT CAST(2 AS INT) AS [B]</select></mapper>";
            List<UnitPlan> plans=new MapperXml(xml).plan(from,to,new SqlEngine());
            assertEquals(bad,"BIND_OPTIONS_CONFLICT",plans.get(0).diagnostic);
            assertTrue(plans.get(0).edits.isEmpty());
            assertEquals("",plans.get(1).diagnostic);
        }
        for (org.apache.ibatis.type.JdbcType jdbc:org.apache.ibatis.type.JdbcType.values()) {
            String xml="<mapper namespace='m'><select id='ok'>SELECT CAST(#{id,jdbcType="+jdbc.name()+
                    "} AS INT) AS [K]</select></mapper>";
            assertNotEquals(jdbc.name(),"BIND_OPTIONS_CONFLICT",new MapperXml(xml).plan(from,to,new SqlEngine()).get(0).diagnostic);
        }
    }

    @Test public void unresolvedHandlerRetainsItsMarkerWithoutInventingAType() throws Exception {
        String xml="<mapper namespace='m'><select id='read'>SELECT CAST(#{id} AS INT) AS [x]</select></mapper>";
        MapperXml source=new MapperXml(xml);
        MapperXml.Fragments fragments=new MapperXml.Fragments();
        fragments.add(source);
        List<MapperSymbol> symbols=new ArrayList<>();
        source.plan(from,to,new SqlEngine(),symbols::add,fragments);
        MapperSymbol marker=symbols.stream().filter(fact->fact.kind==MapperSymbol.Kind.BIND_USE)
                .findFirst().orElseThrow(AssertionError::new);
        assertEquals("id",marker.parameter);
        assertEquals(xml.indexOf("#{id}"),marker.offset);
        assertEquals(MapperSymbol.ValueType.UNKNOWN,marker.valueType);
        assertEquals("MYBATIS_BIND_UNRESOLVED",marker.flow);
    }

    @Test public void namedProviderBindsUseTheMapperOrdinalEvenForReorderedArguments() {
        String sql="SELECT CAST(#{v,javaType=java.lang.Byte,jdbcType=TINYINT,typeHandler=org.apache.ibatis.type.ByteTypeHandler} AS INT) AS [n]";
        String source="import org.apache.ibatis.annotations.SelectProvider; import org.apache.ibatis.annotations.Param; public interface M {"+
                "@SelectProvider(Queries.class) int read(@Param(\"k\") String key,@Param(\"v\") byte input);"+
                "class Queries { public static String provideSql(@Param(\"v\") byte value,@Param(\"k\") String id){return \""+sql+"\";} }}";
        for (String missing:Arrays.asList("value","input","V","param3")) {
            UnitPlan absent=new JdbcSource(source.replace("#{v,","#{"+missing+",")).plan(from,to,new SqlEngine()).get(0);
            assertEquals(missing,"MAPPER_ARGUMENT_NAME_REQUIRED",absent.diagnostic);
            assertTrue(absent.edits.isEmpty());
        }
        for (String name:Arrays.asList("v","param2")) {
            String mapped=source.replace("#{v,","#{"+name+",");
            UnitPlan valid=new JdbcSource(mapped).plan(from,to,new SqlEngine()).get(0);
            assertEquals("",valid.diagnostic);
            assertFalse(valid.edits.isEmpty());
            String conflict=mapped.replace("byte ","long ");
            UnitPlan invalid=new JdbcSource(conflict).plan(from,to,new SqlEngine()).get(0);
            assertEquals("BIND_HANDLER_TYPE_CONFLICT",invalid.diagnostic);
            assertEquals(conflict.indexOf("@Param(\"v\") long input"),invalid.offset);
            assertTrue(invalid.edits.isEmpty());
        }
    }

    @Test public void javaMapperOwnersShareTheXmlHandlerContract() {
        String marker="#{v,javaType=java.lang.Byte,jdbcType=TINYINT,typeHandler=org.apache.ibatis.type.ByteTypeHandler}";
        String sql="SELECT CAST("+marker+" AS INT) AS [n]";
        String owner="import org.apache.ibatis.annotations.Select; public interface M {";
        for (String annotation:Arrays.asList("@Select(\""+sql+"\")","@Select({\"SELECT\",\""+sql.substring(7)+"\"})",
                "@Select(\"<script>"+sql+"</script>\")")) {
            String source=owner+annotation+" int query(byte v);}";
            UnitPlan valid=new JdbcSource(source).plan(from,to,new SqlEngine()).get(0);
            assertEquals("",valid.diagnostic);
            assertEquals("[n]",valid.edits.get(0).range.in(source));
            UnitPlan invalid=new JdbcSource(source.replace("byte v","long v")).plan(from,to,new SqlEngine()).get(0);
            assertEquals("BIND_HANDLER_TYPE_CONFLICT",invalid.diagnostic);
            assertTrue(invalid.edits.isEmpty());
        }
        String shared="import org.apache.ibatis.annotations.SelectProvider; public interface M {"+
                "@SelectProvider(Queries.class) int first(byte v); @SelectProvider(Queries.class) int second(long v);"+
                "class Queries { public static String provideSql(){return \""+sql+"\";} }}";
        List<UnitPlan> plans=new JdbcSource(shared).plan(from,to,new SqlEngine());
        assertEquals(2,plans.size());
        assertTrue(plans.stream().allMatch(item->item.diagnostic.equals("BIND_HANDLER_TYPE_CONFLICT") && item.edits.isEmpty()));
        assertTrue(plans.stream().anyMatch(item->item.subject.equals("SHARED_PROVIDER") && item.offset==shared.indexOf("@SelectProvider")));
        assertTrue(plans.stream().anyMatch(item->item.subject.equals("LONG_TO_BYTE") && item.offset==shared.indexOf("long v")));
        List<UnitPlan> different=new JdbcSource(shared.replace("byte v","int v")).plan(from,to,new SqlEngine());
        assertTrue(different.stream().anyMatch(item->item.subject.equals("INTEGER_TO_BYTE")));
        assertTrue(different.stream().anyMatch(item->item.subject.equals("LONG_TO_BYTE")));
    }

    @Test public void byteHandlersKeepSignedInputSeparateFromServerStorage() throws Exception {
        String modern="#{v,javaType=java.lang.Byte,jdbcType=TINYINT,typeHandler=org.apache.ibatis.type.ByteTypeHandler}";
        String legacy="#v,javaType=java.lang.Byte,jdbcType=TINYINT,handler=com.ibatis.sqlmap.engine.type.ByteTypeHandler#";
        for (String marker:Arrays.asList(modern,legacy)) {
            String sql="SELECT CAST("+marker+" AS INT) AS [n]";
            String xml=marker.equals(modern)?"<mapper namespace='m'><select id='q'>"+sql+"</select></mapper>":
                    "<sqlMap namespace='m'><select id='q'>"+sql+"</select></sqlMap>";
            UnitPlan valid=new MapperXml(xml).plan(from,to,new SqlEngine()).get(0);
            assertEquals("",valid.diagnostic);
            assertFalse(new MapperXml(xml.replace("java.lang.Byte","java.lang.Integer"))
                    .plan(from,to,new SqlEngine()).get(0).diagnostic.isEmpty());
        }
    }

    @Test public void directNativeConsumersValidateEveryClassAndMapping() throws Exception {
        String declaration="import jakarta.persistence.EntityManager; import jakarta.persistence.SqlResultSetMapping; "+
                "import jakarta.persistence.ColumnResult; @SqlResultSetMapping(name=\"ids\",columns="+
                "@ColumnResult(name=\"UserId\",type=Integer.class)) class C { void read(EntityManager em){ "+
                "String sql=\"SELECT CAST(7 AS INT) AS [UserId]\"; em.createNativeQuery(sql,Integer.class); "+
                "em.createNativeQuery(sql,\"ids\"); }}";
        SqlEngine engine=new SqlEngine();
        for (String code:Arrays.asList(declaration,declaration.replace("sql,Integer.class","sql,String.class"),
                declaration.replace("name=\"UserId\"","name=\"missing\""),
                declaration.replace("class C {","class C { static class Integer {} "))) {
            List<UnitPlan> plans=new io.utililabs.jsm.extract.JdbcSource(code).plan(from,to,engine);
            assertFalse(plans.isEmpty());
            if (code.equals(declaration)) assertTrue(plans.stream().allMatch(plan->plan.diagnostic.isEmpty()));
            else {
                assertTrue(plans.stream().anyMatch(plan->plan.diagnostic.equals("JPA_RESULT_CONTRACT_REQUIRED")));
                assertTrue(plans.stream().allMatch(plan->plan.edits.isEmpty()));
            }
        }
    }

    @Test public void inlineNativeResultsUseOnlyTheirOwnDeclaration() throws Exception {
        String sql="SELECT CAST(NULL AS INT) AS [UserId]";
        String orm="<entity-mappings xmlns='https://jakarta.ee/xml/ns/persistence/orm' version='3.2'>"+
                "<named-native-query name='read'><query>"+sql+"</query><column-result name='UserId' class='java.lang.Integer'/>"+
                "</named-native-query></entity-mappings>";
        String java="import jakarta.persistence.NamedNativeQuery; import jakarta.persistence.ColumnResult; "+
                "@NamedNativeQuery(name=\"read\",query=\""+sql+"\",columns=@ColumnResult(name=\"UserId\",type=Integer.class)) class C {}";
        SqlEngine engine=new SqlEngine();
        FileExtractors extractors=new FileExtractors(from,to,engine,new ScriptPlanner(engine));
        for (String xml:Arrays.asList(orm,orm.replace("java.lang.Integer","int"),orm.replace("name='UserId'","name='id'"),
                orm.replace("name='read'","name='read' result-set-mapping='other'"),orm.replace("3.2","3.1"))) {
            UnitPlan plan=extractors.plan("xml",xml,"xml",Collections.emptyList(),null,null,ignored->{}).get(0);
            assertEquals(xml.equals(orm)?"":"JPA_RESULT_CONTRACT_REQUIRED",plan.diagnostic);
        }
        for (String source:Arrays.asList(java,java.replace("Integer.class","int.class"),java.replace("name=\"UserId\"","name=\"id\""),
                java.replace("columns=","resultClass=Integer.class,columns="))) {
            UnitPlan plan=new JdbcSource(source).plan(from,to,engine).get(0);
            assertEquals(source.equals(java)?"":"JPA_RESULT_CONTRACT_REQUIRED",plan.diagnostic);
        }
    }

    @Test public void nativeResultMappingsRequireMatchingLabelsAcrossBothContainers() throws Exception {
        String sql="SELECT CAST(7 AS INT) AS [UserId]";
        String orm="<entity-mappings xmlns='https://jakarta.ee/xml/ns/persistence/orm'>"+
                "<named-native-query name='read' result-set-mapping='ids'><query>"+sql+"</query></named-native-query>"+
                "<sql-result-set-mapping name='ids'><column-result name='UserId' class='java.lang.Integer'/>"+
                "</sql-result-set-mapping></entity-mappings>";
        String java="import jakarta.persistence.NamedNativeQuery; import jakarta.persistence.SqlResultSetMapping; "+
                "import jakarta.persistence.ColumnResult; @NamedNativeQuery(name=\"read\",query=\""+sql+
                "\",resultSetMapping=\"ids\") @SqlResultSetMapping(name=\"ids\",columns=@ColumnResult(name=\"UserId\",type=Integer.class)) class C {}";
        SqlEngine engine=new SqlEngine();
        FileExtractors extractors=new FileExtractors(from,to,engine,new ScriptPlanner(engine));
        for (boolean primitive:Arrays.asList(true,false)) {
            String expected=primitive?"JPA_RESULT_CONTRACT_REQUIRED":"";
            String xml=orm.replace("CAST(7","CAST(NULL").replace("java.lang.Integer",primitive?"int":"java.lang.Integer");
            String annotated=java.replace("CAST(7","CAST(NULL").replace("Integer.class",primitive?"int.class":"Integer.class");
            assertEquals(expected,extractors.plan("xml",xml,"xml",Collections.emptyList(),null,null,
                    ignored->{}).get(0).diagnostic);
            assertEquals(expected,new io.utililabs.jsm.extract.JdbcSource(annotated)
                    .plan(from,to,engine).get(0).diagnostic);
        }
        for (String name:Arrays.asList("UserId","Missing")) {
            String expected=name.equals("UserId")?"":"JPA_RESULT_CONTRACT_REQUIRED";
            assertEquals(expected,extractors.plan("xml",orm.replace("'UserId'","'"+name+"'"),"xml",
                    Collections.emptyList(),null,null,ignored->{}).get(0).diagnostic);
            assertEquals(expected,new io.utililabs.jsm.extract.JdbcSource(java.replace("\"UserId\"","\""+name+"\""))
                    .plan(from,to,engine).get(0).diagnostic);
        }
    }

    @Test public void nativeResultReceiversPreserveDiscriminatorsAndConstructorOrder() throws Exception {
        String prefix="import jakarta.persistence.NamedNativeQuery; import jakarta.persistence.SqlResultSetMapping; "+
                "import jakarta.persistence.ConstructorResult; import jakarta.persistence.ColumnResult; "+
                "import jakarta.persistence.EntityResult; import jakarta.persistence.FieldResult; "+
                "@NamedNativeQuery(name=\"read\",query=\"SELECT CAST(7 AS INT) AS [UserId], "+
                "CAST(8 AS BIGINT) AS [DeptId]\",resultSetMapping=\"ids\") "+
                "@SqlResultSetMapping(name=\"ids\",";
        String record="classes=@ConstructorResult(targetClass=Row.class,columns={@ColumnResult(name=\"UserId\"),"+
                "@ColumnResult(name=\"DeptId\")})) class C {} record Row(int id, long department) {}";
        String entity="entities=@EntityResult(entityClass=Row.class, discriminatorColumn=\"DeptId\","+
                "fields=@FieldResult(name=\"id\",column=\"UserId\"))) class C {} class Row { int id; }";
        SqlEngine engine=new SqlEngine();
        for (String suffix:Arrays.asList(record,entity)) {
            String java=prefix+suffix;
            assertEquals("",new io.utililabs.jsm.extract.JdbcSource(java).plan(from,to,engine).get(0).diagnostic);
            for (String invalid:Arrays.asList(java.replace("CAST(7","CAST(NULL"),
                    java.replace("name=\"DeptId\"","name=\"Missing\"")
                            .replace("discriminatorColumn=\"DeptId\"","discriminatorColumn=\"Missing\"")))
                assertEquals("JPA_RESULT_CONTRACT_REQUIRED",new io.utililabs.jsm.extract.JdbcSource(invalid)
                        .plan(from,to,engine).get(0).diagnostic);
        }
    }

    @Test public void ormEditsPreserveEntityAndCdataBoundaries() throws Exception {
        String orm="<o:entity-mappings xmlns:o='https://jakarta.ee/xml/ns/persistence/orm'>"+
                "<o:named-native-query name='read'><o:query>/* &#x1F600; */ SELECT <![CDATA[CAST(7 AS INT)]]>"+
                " AS &#91;UserId&#93;</o:query></o:named-native-query></o:entity-mappings>";
        SqlEngine engine=new SqlEngine();
        FileExtractors extractors=new FileExtractors(from,to,engine,new ScriptPlanner(engine));
        UnitPlan local=extractors.plan("xml",orm,"xml",Collections.emptyList(),null,null,ignored->{}).get(0);
        assertEquals(local.diagnostic,1,local.edits.size());
        assertEquals("&#91;UserId&#93;",local.edits.get(0).range.in(orm));
        assertEquals("\"UserId\"",local.edits.get(0).replacement);
        String split=orm.replace("UserId","User<![CDATA[Id]]>");
        UnitPlan crossed=extractors.plan("xml",split,"xml",Collections.emptyList(),null,null,ignored->{}).get(0);
        assertEquals("TEMPLATE_PATCH_CROSSES_NODE",crossed.diagnostic);
        assertTrue(crossed.edits.isEmpty());
    }

    @Test public void aFailedConsumerProtectsConnectedFragmentsOnly() throws Exception {
        String xml="<mapper namespace='m'><sql id='leftKey'>CAST(1 AS INT) AS [A]</sql>"+
                "<sql id='rightKey'>CAST(2 AS INT) AS [B]</sql>"+
                "<select id='both'>SELECT <include refid='leftKey'/>, <include refid='rightKey'/></select>"+
                "<select id='broken'>SELECT <include refid='rightKey'/> FROM</select>"+
                "<sql id='other'>CAST(3 AS INT) AS [C]</sql>"+
                "<select id='good'>SELECT <include refid='other'/></select></mapper>";
        List<UnitPlan> plans=new MapperXml(xml).plan(from,to,new SqlEngine());
        assertEquals(6,plans.size());
        for (int i=0;i<4;i++) {
            assertTrue(plans.get(i).edits.isEmpty());
            assertFalse(plans.get(i).diagnostic.isEmpty());
        }
        assertEquals(1,plans.get(4).edits.size());
        assertEquals(Integer.toString(xml.indexOf("<sql id='other'")),plans.get(4).sharedGroup);
        assertEquals(plans.get(4).sharedGroup,plans.get(5).sharedGroup);
        assertEquals("",plans.get(5).diagnostic);
    }

    @Test public void nestedFragmentEditsRequireEveryTerminalConsumer() throws Exception {
        String xml="<mapper namespace='m'><sql id='leaf'>CAST(${n} AS INT) AS [X]</sql>"+
                "<sql id='leftArm'><include refid='leaf'><property name='n' value='1'/></include></sql>"+
                "<sql id='rightArm'><include refid='leaf'><property name='n' value='2'/></include></sql>"+
                "<select id='one'>SELECT <include refid='leftArm'/></select>"+
                "<select id='two'>SELECT <include refid='rightArm'/></select>"+
                "<select id='independent'>SELECT CAST(3 AS INT) AS [Z]</select></mapper>";
        List<UnitPlan> plans=new MapperXml(xml).plan(from,to,new SqlEngine());
        assertEquals(6,plans.size());
        assertEquals(1,plans.get(0).edits.size());
        assertEquals("[X]",plans.get(0).edits.get(0).range.in(xml));
        assertFalse(plans.get(0).sharedGroup.isEmpty());
        for (int i=1;i<5;i++) {
            assertEquals("",plans.get(i).diagnostic);
            assertEquals(plans.get(0).sharedGroup,plans.get(i).sharedGroup);
            assertTrue(plans.get(i).edits.isEmpty());
        }
        assertTrue(plans.get(5).sharedGroup.isEmpty());
        String invalid=xml.replace("value='2'","value='1 + 1'");
        List<UnitPlan> issues=new MapperXml(invalid).plan(from,to,new SqlEngine());
        for (int i=0;i<5;i++) {
            assertTrue(issues.get(i).edits.isEmpty());
            assertFalse(issues.get(i).diagnostic.isEmpty());
        }
        assertEquals(1,issues.get(5).edits.size());
    }

    @Test public void includePropertiesStayLocalAndProtectGeneratedTokens() throws Exception {
        String xml="<!DOCTYPE mapper PUBLIC '-//mybatis.org//DTD Mapper 3.0//EN' 'https://mybatis.org/dtd/mybatis-3-mapper.dtd'>"+
                "<mapper namespace='m'><sql id='cast'><![CDATA[CAST(${n} AS INT)]]></sql>"+
                "<sql id='field'><include refid='cast'><property name='n' value='${amount}'/></include></sql>"+
                "<select id='read'>SELECT <include refid='field'><property name='amount' value='7'/></include> AS [X], "+
                "<include refid='field'><property name='amount' value='12'/></include> AS [Y]</select></mapper>";
        UnitPlan result=new MapperXml(xml).plan(from,to,new SqlEngine()).get(2);
        assertEquals("",result.diagnostic);
        assertEquals(2,result.edits.size());
        StringBuilder target=new StringBuilder(xml);
        for (int i=1;i>=0;i--) {
            TextEdit e=result.edits.get(i);
            target.replace(e.range.start,e.range.end,e.replacement);
        }
        assertEquals(xml.replace("[X]","\"X\"").replace("[Y]","\"Y\""),target.toString());
        for (String document:Arrays.asList(xml,target.toString())) {
            String generated=mapperConfiguration(document,null).getMappedStatement("m.read").getBoundSql(null).getSql();
            assertTrue(generated.contains("CAST(7 AS INT)"));
            assertTrue(generated.contains("CAST(12 AS INT)"));
        }
        String scaled=xml.replace("value='${amount}'","value='${amount}0'");
        UnitPlan composed=new MapperXml(scaled).plan(from,to,new SqlEngine()).get(2);
        assertEquals(composed.diagnostic,2,composed.edits.size());
        String rendered=mapperConfiguration(scaled,null).getMappedStatement("m.read").getBoundSql(null).getSql();
        assertTrue(rendered.contains("CAST(70 AS INT)"));
        assertTrue(rendered.contains("CAST(120 AS INT)"));
        for (String invalid:Arrays.asList(xml.replace("value='12'","value='1 + 2'"),
                scaled.replace("${amount}0","${amount} + 1"),
                scaled.replace("${amount}0","${unknown}0"),
                xml.replace("<property name='amount' value='12'/>",""),
                xml.replace("value='7'/>","value='7'/><property name='amount' value='9'/>"))) {
            UnitPlan issue=new MapperXml(invalid).plan(from,to,new SqlEngine()).get(2);
            assertEquals("FRAGMENT_PROPERTY_REQUIRED",issue.diagnostic);
            assertTrue(issue.edits.isEmpty());
        }
    }

    @Test public void fragmentAttributesResolvePerCallerBeforeLoopAnalysis() throws Exception {
        String xml="<!DOCTYPE mapper PUBLIC '-//mybatis.org//DTD Mapper 3.0//EN' 'https://mybatis.org/dtd/mybatis-3-mapper.dtd'>"+
                "<mapper namespace='m'><sql id='filter'><trim prefix='${clause}'>"+
                "<foreach collection='${list}' item='v' open='CAST(7 AS INT) IN (' separator=',' close=')'>"+
                "#{v,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}</foreach></trim></sql>";
        for (String key:Arrays.asList("ids","others"))
            xml+="<select id='"+key+"'>SELECT CAST(1 AS INT) AS [X] <include refid='filter'>"+
                    "<property name='list' value='"+key+"'/><property name='clause' value='WHERE'/></include></select>";
        xml+="</mapper>";
        MapperXml mapper=new MapperXml(xml);
        MapperXml.Fragments fragments=new MapperXml.Fragments();
        fragments.add(mapper);
        MapperXml.Inputs inputs=new MapperXml.Inputs() {
            public boolean conflicts(String statement,String property,MapperSymbol.ValueType type) { return true; }
            public Integer collectionBound(String statement,String property) {
                return statement.equals("m."+property)?2:null;
            }
        };
        List<UnitPlan> units=mapper.plan(from,to,new SqlEngine(),ignored->{},fragments,inputs);
        Configuration runtime=mapperConfiguration(xml,null);
        for (UnitPlan unit:units.subList(1,3)) {
            assertEquals(unit.diagnostic,1,unit.edits.size());
            BoundSql actual=runtime.getMappedStatement("m."+unit.id)
                    .getBoundSql(Collections.singletonMap(unit.id,Arrays.asList(1,2)));
            assertTrue(actual.getSql().contains("WHERE"));
            assertEquals(2,actual.getParameterMappings().size());
        }
    }

    @Test public void mapperAliasesLinkSharedMarkersAndCollectionBounds() throws Exception {
        String type=",jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String xml="<!DOCTYPE mapper PUBLIC '-//mybatis.org//DTD Mapper 3.0//EN' 'https://mybatis.org/dtd/mybatis-3-mapper.dtd'>"+
                "<mapper namespace='m'><sql id='field'>CAST(#{key"+type+" AS INT)</sql>"+
                "<select id='lookup'><bind name='base' value='amount'/><bind name='key' value='base'/>"+
                "<bind name='items' value='ids'/>SELECT <include refid='field'/> AS [X]"+
                "<where><foreach collection='items' item='v' open='CAST(7 AS INT) IN (' separator=',' close=')'>"+
                "#{v"+type+"</foreach></where></select></mapper>";
        MapperXml original=new MapperXml(xml);
        MapperXml.Fragments catalog=new MapperXml.Fragments();
        catalog.add(original);
        List<String> seen=new ArrayList<>();
        MapperXml.Inputs contracts=new MapperXml.Inputs() {
            public boolean conflicts(String statement,String property,MapperSymbol.ValueType expected) {
                seen.add(property);
                return !property.equals("amount");
            }
            public Integer collectionBound(String statement,String property) { return property.equals("ids")?2:null; }
        };
        UnitPlan plan=original.plan(from,to,new SqlEngine(),ignored->{},catalog,contracts).get(1);
        assertEquals("",plan.diagnostic);
        assertEquals(1,plan.edits.size());
        assertTrue(seen.contains("amount"));
        String alias="<bind name='key' value='base'/>";
        String inFragment=xml.replace(alias,"").replace("<sql id='field'>","<sql id='field'>"+alias);
        String afterText=xml.replace(alias,"").replace("SELECT <include","SELECT "+alias+"<include");
        String definite="base == null or base != null";
        String selected="<choose><when test='"+definite+"'>"+alias+"</when>"+
                "<otherwise><bind name='key' value='other'/></otherwise></choose>";
        for (String shifted:Arrays.asList(inFragment,afterText,
                xml.replace("value='base'","value='base == null ? null : base'"),
                xml.replace("value='base'","value='null != base ? base : null'"),
                xml.replace(alias,"<if test='"+definite+"'>"+alias+"</if>"),xml.replace(alias,selected),
                xml.replace(alias,selected.replace(definite,"base != null").replace("value='other'","value='base'")))) {
            seen.clear();
            MapperXml document=new MapperXml(shifted);
            MapperXml.Fragments fragments=new MapperXml.Fragments();
            fragments.add(document);
            UnitPlan shiftedPlan=document.plan(from,to,new SqlEngine(),ignored->{},fragments,contracts).get(1);
            assertEquals(shiftedPlan.diagnostic+" @"+shiftedPlan.offset+" variant "+shifted.indexOf(alias),1,shiftedPlan.edits.size());
            assertTrue(seen.contains("amount"));
        }
        for (String invalid:Arrays.asList(xml.replace("value='base'","value='base == null ? null : other'"),
                xml.replace(alias,"<choose><when test='base != null'>"+alias+"</when></choose>"),
                xml.replace(alias,selected.replace(definite,"base != null"))))
            assertEquals("MYBATIS_OGNL_BIND_SCOPE_REQUIRED",new MapperXml(invalid).plan(from,to,new SqlEngine()).get(1).diagnostic);
        String late=xml.replace(alias,"").replace(" AS [X]"," AS [X]"+alias);
        assertEquals("MYBATIS_OGNL_BIND_SCOPE_REQUIRED",new MapperXml(late).plan(from,to,new SqlEngine()).get(1).diagnostic);
        Map<String,Object> args=new HashMap<>();
        args.put("ids",Arrays.asList(1,2)); args.put("amount",5);
        for (String document:Arrays.asList(xml,xml.replace("[X]","\"X\""))) {
            BoundSql sql=mapperConfiguration(document,null).getMappedStatement("m.lookup").getBoundSql(args);
            List<Object> actual=new ArrayList<>();
            for (ParameterMapping marker:sql.getParameterMappings()) actual.add(sql.getAdditionalParameter(marker.getProperty()));
            assertEquals(Arrays.asList(5,1,2),actual);
        }
        for (String invalid:Arrays.asList(xml.replace("name='key'","name='base'"),
                xml.replace("value='amount'","value='key'"),xml.replace("value='base'","value='base + 1'"),
                xml.replace("<bind name='base' value='amount'/>","<if test='x'><bind name='base' value='amount'/></if>")))
            assertEquals("MYBATIS_OGNL_BIND_SCOPE_REQUIRED",new MapperXml(invalid).plan(from,to,new SqlEngine()).get(1).diagnostic);
    }

    @Test public void capturedFallbacksPreserveBothCallerPathsAndHandlerChecks() throws Exception {
        String xml="<mapper namespace='m'><sql id='field'>CAST(#{key,jdbcType=INTEGER,"+
                "typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT)</sql>"+
                "<select id='lookup'><bind name='a' value='amount'/><bind name='b' value='backup'/>"+
                "<bind name='chosen' value='a != null ? a : b'/><bind name='key' value='chosen'/>"+
                "SELECT <include refid='field'/> AS [X]</select></mapper>";
        for (boolean incompatible:Arrays.asList(false,true)) {
            java.util.Set<String> seen=new java.util.HashSet<>();
            MapperXml.Inputs contracts=new MapperXml.Inputs() {
                public boolean conflicts(String statement,String property,MapperSymbol.ValueType expected) {
                    seen.add(property);
                    return incompatible && property.equals("backup");
                }
                public BindContract inputCapacity(boolean legacy,String statement,String property,java.sql.JDBCType type) {
                    return property.equals("amount")?BindContract.sqlNull(type):
                            BindContract.integer(type,java.math.BigDecimal.TEN);
                }
            };
            MapperXml mapper=new MapperXml(xml);
            MapperXml.Fragments fragments=new MapperXml.Fragments();
            fragments.add(mapper);
            UnitPlan result=mapper.plan(from,to,new SqlEngine(),ignored->{},fragments,contracts).get(1);
            assertEquals(new java.util.HashSet<>(Arrays.asList("amount","backup")),seen);
            assertEquals(incompatible?"BIND_HANDLER_TYPE_CONFLICT":"",result.diagnostic);
            assertEquals(incompatible?0:1,result.edits.size());
        }
    }

    @Test public void repeatedIncludesKeepStatementAliasesSeparateFromLoopItems() throws Exception {
        String type=",jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String xml="<!DOCTYPE mapper PUBLIC '-//mybatis.org//DTD Mapper 3.0//EN' 'https://mybatis.org/dtd/mybatis-3-mapper.dtd'>"+
                "<mapper namespace='m'><sql id='pair'>#{v"+type+",#{key"+type+"</sql>"+
                "<select id='lookup'><bind name='key' value='amount'/>SELECT CAST(7 AS INT) AS [X]"+
                "<where><foreach collection='ids' item='v' open='CAST(7 AS INT) IN (' separator=',' close=')'>"+
                "<include refid='pair'/></foreach></where></select></mapper>";
        MapperXml original=new MapperXml(xml);
        MapperXml.Fragments catalog=new MapperXml.Fragments();
        catalog.add(original);
        List<String> seen=new ArrayList<>();
        MapperXml.Inputs contracts=new MapperXml.Inputs() {
            public boolean conflicts(String statement,String property,MapperSymbol.ValueType expected) {
                seen.add(property);
                return !property.equals("amount");
            }
            public Integer collectionBound(String statement,String property) { return property.equals("ids")?2:null; }
        };
        UnitPlan plan=original.plan(from,to,new SqlEngine(),ignored->{},catalog,contracts).get(1);
        assertEquals("",plan.diagnostic);
        assertEquals(1,plan.edits.size());
        assertTrue(seen.contains("amount"));
        Map<String,Object> args=new HashMap<>();
        args.put("ids",Arrays.asList(3,8)); args.put("amount",5);
        for (String document:Arrays.asList(xml,xml.replace("[X]","\"X\""))) {
            BoundSql sql=mapperConfiguration(document,null).getMappedStatement("m.lookup").getBoundSql(args);
            List<Object> actual=new ArrayList<>();
            for (ParameterMapping marker:sql.getParameterMappings()) actual.add(sql.getAdditionalParameter(marker.getProperty()));
            assertEquals(Arrays.asList(3,5,8,5),actual);
        }
    }

    @Test public void foreachRecognizesOnlySharedNamedCallerInputsOutsideLoopScope() throws Exception {
        String type=",jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String xml="<mapper namespace='m'><select id='q'>SELECT CAST(7 AS INT) AS [X]"+
                "<where><foreach collection='ids' item='v' separator=' OR '>"+
                "CAST(7 AS INT)=#{v"+type+" AND CAST(8 AS INT)=#{limitId"+type+
                "</foreach></where></select></mapper>";
        String java="import java.util.Map; import java.util.List; class Caller {"+
                "void run(org.apache.ibatis.session.SqlSession db){"+
                "db.selectOne(\"m.q\",Map.of(\"ids\",List.of(2),\"limitId\",8));";
        Path base=files.getRoot().toPath();
        Files.write(base.resolve("inputs.xml"),xml.getBytes(StandardCharsets.UTF_8));
        Path caller=Files.write(base.resolve("Caller.java"),(java+"}}").getBytes(StandardCharsets.UTF_8));
        MigrationRequest request=MigrationRequest.builder().source(base).from("sqlserver").to("postgresql")
                .fromVersion("2022").toVersion("16").mapperCollectionBound("m.q","ids",2).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult first=session.convert(request);
            assertTrue(first.getDiagnostics().isEmpty()?"":first.getDiagnostics().get(0).code,first.getDiagnostics().isEmpty());
            assertEquals(3,first.sqlCoverage.mapperPaths);
            Files.write(caller,(java+"db.selectOne(\"m.q\",Map.of(\"ids\",List.of(1)));}}").getBytes(StandardCharsets.UTF_8));
            assertTrue(session.convert(request).getDiagnostics().stream()
                    .anyMatch(issue->"MYBATIS_FOREACH_BIND_REQUIRED".equals(issue.code)));
        }
    }

    @Test public void foreachKeepsCapturedTestsStableButItemReadsIndependent() throws Exception {
        String xml="<mapper namespace='m'><select id='q'><bind name='flag' value='enabled'/>"+
                "SELECT CAST(7 AS INT) AS [X]<where><foreach collection='ids' item='v' separator=' OR '>"+
                "CAST(7 AS INT)=#{v,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}"+
                "<if test='flag != null'> AND 2=2</if></foreach></where></select></mapper>";
        Path file=Files.write(files.getRoot().toPath().resolve("capture.xml"),xml.getBytes(StandardCharsets.UTF_8));
        MigrationRequest request=MigrationRequest.builder().source(file).from("sqlserver").to("postgresql")
                .fromVersion("2022").toVersion("16").mapperCollectionBound("m.q","ids",3).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult stable=session.convert(request);
            assertTrue(stable.getDiagnostics().isEmpty());
            assertEquals(7,stable.sqlCoverage.mapperPaths);
            for (String condition:Arrays.asList("v","enabled")) {
                Files.write(file,xml.replace("flag !=",condition+" !=").getBytes(StandardCharsets.UTF_8));
                MigrationResult varying=session.convert(request);
                assertTrue(varying.getDiagnostics().isEmpty());
                assertEquals(15,varying.sqlCoverage.mapperPaths);
            }
            Files.write(file,xml.replace("item='v'","item='flag'").getBytes(StandardCharsets.UTF_8));
            assertEquals("MYBATIS_FOREACH_BIND_REQUIRED",session.convert(request).getDiagnostics().get(0).code);
        }
    }

    @Test public void foreachIndexWithoutItemRetainsOuterOwnerAcrossNestedPaths() throws Exception {
        String type=",jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String xml="<mapper namespace='m'><select id='q'>SELECT CAST(7 AS INT) AS [X]<where>"+
                "<foreach collection='groups' item='g' separator=' OR '>CAST(7 AS INT)=#{g.a"+type+
                "<foreach collection='g.ids' index='i' open=' OR CAST(7 AS INT) IN (' close=')' separator=','>"+
                "#{i"+type+",#{g.a"+type+"</foreach></foreach></where></select></mapper>";
        Path file=Files.write(files.getRoot().toPath().resolve("indices.xml"),xml.getBytes(StandardCharsets.UTF_8));
        MigrationRequest request=MigrationRequest.builder().source(file).from("sqlserver").to("postgresql")
                .fromVersion("2022").toVersion("16").mapperCollectionBound("m.q","groups",1)
                .mapperCollectionBound("m.q","groups.ids",2).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request);
            assertTrue(result.getDiagnostics().isEmpty());
            assertEquals(1,result.getPlan().get(0).changes);
            assertEquals(4,result.sqlCoverage.mapperPaths);
            for (String name:Arrays.asList("g","null","_parameter")) {
                Files.write(file,xml.replace("index='i'","index='"+name+"'").getBytes(StandardCharsets.UTF_8));
                assertFalse(session.convert(request).getDiagnostics().isEmpty());
            }
        }
        Map<String,Object> row=new HashMap<>();
        row.put("a",7); row.put("ids",Arrays.asList(9,12));
        Map<String,?> parameters=Collections.singletonMap("groups",Collections.singletonList(row));
        for (String candidate:Arrays.asList(xml,xml.replace("[X]","\"X\""))) {
            BoundSql path=bound(candidate,parameters);
            List<Object> actual=new ArrayList<>();
            for (ParameterMapping marker:path.getParameterMappings()) actual.add(path.getAdditionalParameter(marker.getProperty()));
            assertEquals(Arrays.asList(7,0,7,1,7),actual);
        }
    }

    @Test public void foreachTracksOuterItemsAndBothIndexBindings() throws Exception {
        String type=",jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String xml="<mapper namespace='m'><select id='q'>SELECT CAST(7 AS INT) AS [X]<where>"+
                "<foreach collection='groups' item='g' index='outerIdx' separator=' OR '>"+
                "CAST(7 AS INT)=#{outerIdx"+type+"<foreach collection='g.ids' item='v' index='innerIdx' "+
                "open=' OR CAST(7 AS INT) IN (' close=')' separator=','>"+
                "#{outerIdx"+type+",#{g.a"+type+",#{innerIdx"+type+",#{v"+type+
                "</foreach></foreach></where></select></mapper>";
        Path file=Files.write(files.getRoot().toPath().resolve("keys.xml"),xml.getBytes(StandardCharsets.UTF_8));
        MigrationRequest request=MigrationRequest.builder().source(file).from("sqlserver").to("postgresql")
                .fromVersion("2022").toVersion("16")
                .mapperCollectionBound("m.q","groups",2).mapperCollectionBound("m.q","groups.ids",2).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request);
            assertEquals(result.getDiagnostics().isEmpty()?"":result.getDiagnostics().get(0).code,1,result.getPlan().size());
            assertTrue(result.getDiagnostics().isEmpty()?"":result.getDiagnostics().get(0).code,result.getDiagnostics().isEmpty());
            assertEquals(1,result.getPlan().get(0).changes);
            for (String collision:Arrays.asList("outerIdx","g","v")) {
                Files.write(file,xml.replace("index='innerIdx'","index='"+collision+"'").getBytes(StandardCharsets.UTF_8));
                assertEquals("MYBATIS_FOREACH_BIND_REQUIRED",session.convert(request).getDiagnostics().get(0).code);
            }
        }
        Map<String,Object> row=new HashMap<>();
        row.put("a",3); row.put("ids",Arrays.asList(11,22));
        Map<String,?> params=Collections.singletonMap("groups",Arrays.asList(row,row));
        BoundSql original=bound(xml,params),target=bound(xml.replace("[X]","\"X\""),params);
        assertEquals(original.getSql().replace("[X]","\"X\""),target.getSql());
        for (BoundSql path:Arrays.asList(original,target)) {
            List<Object> actual=new ArrayList<>();
            for (ParameterMapping marker:path.getParameterMappings()) actual.add(path.getAdditionalParameter(marker.getProperty()));
            assertEquals(Arrays.asList(0,0,3,0,11,0,3,1,22,1,1,3,0,11,1,3,1,22),actual);
        }
    }

    @Test public void nestedCollectionsUseTheDeclaringScope() throws Exception {
        String marker="#{v,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String xml="<mapper namespace='m'><select id='q'>SELECT CAST(7 AS INT) AS [X]<where>"+
                "<foreach collection='groups' item='g' separator=' OR '>"+
                "<foreach collection='g.rows' item='r' separator=' OR '>"+
                "<foreach collection='g.ids' item='v' separator=' OR '>CAST(7 AS INT)="+marker+
                "</foreach></foreach></foreach></where></select></mapper>";
        Path file=files.getRoot().toPath().resolve("nested.xml");
        MigrationRequest request=MigrationRequest.builder().source(file).from("sqlserver").to("postgresql")
                .fromVersion("2022").toVersion("16").mapperCollectionBound("m.q","groups",1)
                .mapperCollectionBound("m.q","groups.rows",1).mapperCollectionBound("m.q","groups.ids",1)
                .mapperCollectionBound("m.q","ids",1).build();
        Map<String,Object> group=new HashMap<>(),params=new HashMap<>();
        group.put("rows",Collections.singletonList(Collections.emptyMap()));
        group.put("ids",Collections.singletonList(7));
        params.put("groups",Collections.singletonList(group));
        params.put("ids",Collections.singletonList(9));
        try (JsmSession session=Jsm.open()) {
            for (String path:Arrays.asList("g.ids","_parameter.ids","r.ids")) {
                String source=xml.replace("g.ids",path);
                Files.write(file,source.getBytes(StandardCharsets.UTF_8));
                MigrationResult result=session.convert(request);
                if (path.equals("r.ids")) {
                    assertEquals("MYBATIS_FOREACH_BOUND_REQUIRED",result.getDiagnostics().get(0).code);
                    continue;
                }
                assertEquals(path,1,result.getPlan().size());
                BoundSql sql=bound(source,params);
                assertEquals(path.equals("g.ids")?7:9,sql.getAdditionalParameter(sql.getParameterMappings().get(0).getProperty()));
            }
        }
    }

    @Test public void nestedForeachResolvesItemFieldsPerIteration() throws Exception {
        String type=",jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String xml="<mapper namespace='m'><select id='q'>SELECT CAST(7 AS INT) AS [X]<where>"+
                "<foreach collection='groups' item='g' open='(' close=')' separator=' OR '>"+
                "CAST(7 AS INT) IN (#{g.a"+type+",#{g.b"+type+")"+
                "<foreach collection='g.ids' item='v' open=' OR CAST(7 AS INT) IN (' close=')' separator=','>"+
                "#{v"+type+"</foreach></foreach></where></select></mapper>";
        Path mapper=Files.write(files.getRoot().toPath().resolve("nested.xml"),xml.getBytes(StandardCharsets.UTF_8));
        MigrationRequest.Builder request=MigrationRequest.builder().source(mapper).from("sqlserver").to("postgresql")
                .mapperCollectionBound("m.q","groups",2);
        try (JsmSession session=Jsm.open()) {
            assertEquals("MYBATIS_FOREACH_BOUND_REQUIRED",session.convert(request.build()).getDiagnostics().get(0).code);
            request.mapperCollectionBound("m.q","groups.ids",2).limits(Limits.builder().maxVariants(13).build());
            MigrationResult result=session.convert(request.build());
            assertEquals(result.getDiagnostics().isEmpty()?"":result.getDiagnostics().get(0).code,1,result.getPlan().size());
            assertEquals(1,result.getPlan().get(0).changes);
            request.limits(Limits.builder().maxVariants(12).build());
            assertEquals(1,result.sqlCoverage.identified);
            assertEquals(13,result.sqlCoverage.mapperPaths);
            assertEquals(12,result.sqlCoverage.extraPaths);
            MigrationResult.Total paths=result.getAssessmentTotals().stream()
                    .filter(total->total.dimension==MigrationResult.Dimension.FILE).findFirst().get();
            assertEquals(result.sqlCoverage.mapperPaths,paths.mapperPaths);
            assertEquals(result.sqlCoverage.extraPaths,paths.extraPaths);
            assertEquals(paths.sqlUnits,paths.ready+paths.unchanged+paths.review+paths.failed);
            assertEquals(100.0,result.sqlCoverage.staticVerificationPercent,0.0);
            assertEquals("TEMPLATE_VARIANT_LIMIT",session.convert(request.build()).getDiagnostics().get(0).code);
            Files.write(mapper,xml.replace("g.b","other.b").getBytes(StandardCharsets.UTF_8));
            assertEquals("MYBATIS_FOREACH_BIND_REQUIRED",session.convert(request.build()).getDiagnostics().get(0).code);
        }
        for (int n=0;n<=2;n++) for (int m=0;m<=2;m++) {
            List<Map<String,Object>> groups=new ArrayList<>();
            List<Integer> expected=new ArrayList<>();
            for (int size:new int[]{n,m}) {
                Map<String,Object> row=new HashMap<>();
                List<Integer> ids=Arrays.asList(5,9).subList(0,size);
                row.put("a",size); row.put("b",7); row.put("ids",ids);
                groups.add(row);
                expected.add(size); expected.add(7); expected.addAll(ids);
            }
            Map<String,?> params=Collections.singletonMap("groups",groups);
            BoundSql a=bound(xml,params),b=bound(xml.replace("[X]","\"X\""),params);
            assertEquals(a.getSql().replace("[X]","\"X\""),b.getSql());
            for (BoundSql path:Arrays.asList(a,b)) {
                List<Object> actual=new ArrayList<>();
                for (ParameterMapping mapping:path.getParameterMappings()) {
                    assertEquals(IntegerTypeHandler.class,mapping.getTypeHandler().getClass());
                    actual.add(path.getAdditionalParameter(mapping.getProperty()));
                }
                assertEquals(expected,actual);
            }
        }
    }

    @Test public void boundedForeachPreservesBindOrderAtEveryLength() throws Exception {
        String marker="#{item, jdbcType=INTEGER, typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String xml="<mapper namespace='m'><select id='q'>SELECT CAST(7 AS INT) AS [X]"+
                "<where><foreach collection='ids' item='item' open='CAST(7 AS INT) IN (' close=')' separator=',' nullable='true'>"+
                marker+"</foreach></where></select></mapper>";
        Path mapper=Files.write(files.getRoot().toPath().resolve("mapper.xml"),xml.getBytes(StandardCharsets.UTF_8));
        MigrationRequest.Builder request=MigrationRequest.builder().source(mapper).from("sqlserver").to("postgresql");
        try (JsmSession session=Jsm.open()) {
            assertEquals("MYBATIS_FOREACH_BOUND_REQUIRED",session.convert(request.build()).getDiagnostics().get(0).code);
            MigrationResult verified=session.convert(request.mapperCollectionBound("m.q","ids",3).build());
            assertTrue(verified.getDiagnostics().toString(),verified.getDiagnostics().isEmpty());
            assertEquals(1,verified.getPlan().get(0).changes);
            assertEquals("TEMPLATE_VARIANT_LIMIT",session.convert(request.limits(
                    Limits.builder().maxVariants(3).build()).build()).getDiagnostics().get(0).code);
        }
        assertEquals(xml,new String(Files.readAllBytes(mapper),StandardCharsets.UTF_8));
        String target=xml.replace("[X]","\"X\"");
        List<Integer> values=Arrays.asList(9,7,9);
        for (int length=0;length<=3;length++) {
            Map<String,List<Integer>> parameters=Collections.singletonMap("ids",values.subList(0,length));
            BoundSql original=bound(xml,parameters),candidate=bound(target,parameters);
            assertEquals(original.getSql().replace("[X]","\"X\""),candidate.getSql());
            assertEquals(length,original.getParameterMappings().size());
            assertEquals(length,candidate.getParameterMappings().size());
            for (int i=0;i<length;i++) {
                ParameterMapping a=original.getParameterMappings().get(i),b=candidate.getParameterMappings().get(i);
                assertEquals(a.getProperty(),b.getProperty());
                assertEquals(a.getJdbcType(),b.getJdbcType());
                assertEquals(a.getTypeHandler().getClass(),b.getTypeHandler().getClass());
                assertEquals(values.get(i),original.getAdditionalParameter(a.getProperty()));
                assertEquals(values.get(i),candidate.getAdditionalParameter(b.getProperty()));
            }
        }
    }

    private SchemaCatalog procedureCatalog(DialectProfile profile,String product,String version,String name,int lastMode) {
        return procedureCatalog(profile,product,version,name,lastMode,0);
    }

    private SchemaCatalog procedureCatalog(DialectProfile profile,String product,String version,String name,int lastMode,int width) {
        com.google.gson.JsonObject snapshot=new com.google.gson.JsonObject();
        snapshot.addProperty("schemaVersion",1);
        com.google.gson.JsonObject env=new com.google.gson.JsonObject();
        env.addProperty("dialect",profile.dialect.id());
        env.addProperty("product",product); env.addProperty("version",version);
        snapshot.add("environment",env);
        for (String section:Arrays.asList("tables","columns","routines","arguments","procedures","procedureContracts","procedureArguments"))
            snapshot.add(section,new com.google.gson.JsonArray());
        com.google.gson.JsonObject key=new com.google.gson.JsonObject();
        key.addProperty("PROCEDURE_SCHEM","app"); key.addProperty("PROCEDURE_NAME",name);
        key.addProperty("SPECIFIC_NAME",name+"_1");
        com.google.gson.JsonObject row=key.deepCopy();
        row.addProperty("PROCEDURE_TYPE",java.sql.DatabaseMetaData.procedureNoResult);
        snapshot.getAsJsonArray("procedures").add(row);
        com.google.gson.JsonObject approval=key.deepCopy();
        approval.addProperty("contractId","account_check"); approval.addProperty("evaluation","JDBC_CALL");
        if (width>0) approval.addProperty("characterDomain","NONEMPTY_PRESERVE_SPACES");
        approval.addProperty("arity",3);
        snapshot.getAsJsonArray("procedureContracts").add(approval);
        for (int i=1;i<=3;i++) {
            com.google.gson.JsonObject parameter=key.deepCopy();
            parameter.addProperty("ORDINAL_POSITION",i);
            parameter.addProperty("DATA_TYPE",java.sql.Types.INTEGER);
            parameter.addProperty("TYPE_NAME","INT"); parameter.addProperty("NULLABLE",1);
            parameter.addProperty("COLUMN_TYPE",i==1?java.sql.DatabaseMetaData.procedureColumnIn:
                    i==2?java.sql.DatabaseMetaData.procedureColumnOut:lastMode);
            if (width>0 && i>1) {
                parameter.addProperty("TYPE_NAME","VARCHAR");
                parameter.addProperty("DATA_TYPE",java.sql.Types.VARCHAR);
                parameter.addProperty("PRECISION",width);
            }
            snapshot.getAsJsonArray("procedureArguments").add(parameter);
        }
        return SchemaCatalog.metadata(snapshot.toString(),profile);
    }

    @Test public void callableCharacterOutputsKeepGetterHandlerWidthAndDirection() throws Exception {
        DialectProfile.TextWidth width=DialectProfile.TextWidth.UTF8_CODE_POINTS;
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0.36",null,false,width);
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16",null,false,width);
        SchemaCatalog left=procedureCatalog(mysql,"MySQL","8.0.36","old_check",2,8);
        SqlEngine engine=new SqlEngine(left,procedureCatalog(pg,"PostgreSQL","16.2","new_check",2,8));
        String code="import java.sql.Connection; import java.sql.CallableStatement; import java.sql.Types; class App { String run(Connection db,int id) throws Exception { "+
                "try (CallableStatement s=db.prepareCall(\"{call app.old_check(?, ?, ?)}\")) { "+
                "s.setInt(1,id); s.registerOutParameter(2,Types.VARCHAR); "+
                "s.setString(3,\"0001 \"); s.registerOutParameter(3,Types.VARCHAR); s.execute(); return s.getString(2); } }}";
        UnitPlan jdbc=new JdbcSource(code).plan(mysql,pg,engine).get(0);
        assertEquals("",jdbc.diagnostic);
        assertEquals("new_check",jdbc.edits.get(0).replacement);
        for (String bad:Arrays.asList(code.replace("getString","getInt"),code.replace("0001 ","123456789")))
            assertTrue(new JdbcSource(bad).plan(mysql,pg,engine).get(0).edits.isEmpty());
        SqlEngine drift=new SqlEngine(left,procedureCatalog(pg,"PostgreSQL","16.2","new_check",2,7));
        assertTrue(new JdbcSource(code).plan(mysql,pg,drift).get(0).edits.isEmpty());
        SqlEngine outputs=new SqlEngine(procedureCatalog(mysql,"MySQL","8.0.36","old_check",4,8),
                procedureCatalog(pg,"PostgreSQL","16.2","new_check",4,8));
        String text=",mode=OUT,javaType=java.lang.String,jdbcType=VARCHAR,typeHandler=org.apache.ibatis.type.StringTypeHandler}";
        String xml="<mapper namespace='demo'><select id='run' statementType='CALLABLE'>{call app.old_check("+
                "#{id,javaType=java.lang.Integer,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler},"+
                "#{first"+text+",#{second"+text+")}</select></mapper>";
        UnitPlan mapped=new MapperXml(xml).plan(mysql,pg,outputs).get(0);
        assertEquals("",mapped.diagnostic);
        assertEquals("new_check",mapped.edits.get(0).replacement);
    }

    @Test public void externalCallableMapKeepsPhysicalSlotsAndModes() throws Exception {
        SqlEngine engine=new SqlEngine(procedureCatalog(from,"Microsoft SQL Server","16.0","old_check",2),
                procedureCatalog(to,"PostgreSQL","16.2","new_check",2));
        String parameter="<parameter javaType='java.lang.Integer' jdbcType='INTEGER' "+
                "typeHandler='org.apache.ibatis.type.IntegerTypeHandler' property='";
        String xml="<!DOCTYPE mapper PUBLIC '-//mybatis.org//DTD Mapper 3.0//EN' "+
                "'http://mybatis.org/dtd/mybatis-3-mapper.dtd'><mapper namespace='demo'>"+
                "<parameterMap id='params' type='java.util.Map'>"+parameter+"id' mode='IN'/>"+
                parameter+"n' mode='OUT'/>"+parameter+"m' mode='INOUT'/></parameterMap>"+
                "<select id='callCheck' parameterMap='params' statementType='CALLABLE'>"+
                "{call app.old_check(?, ?, ?)}</select></mapper>";
        UnitPlan plan=new MapperXml(xml).plan(from,to,engine).get(0);
        assertEquals("",plan.diagnostic);
        assertEquals(1,plan.edits.size());
        TextEdit change=plan.edits.get(0);
        String target=xml.substring(0,change.range.start)+change.replacement+xml.substring(change.range.end);
        assertEquals(xml.replace("old_check","new_check"),target);
        for (String input:Arrays.asList(xml,target)) {
            BoundSql bound=mapperConfiguration(input,null).getMappedStatement("demo.callCheck").getBoundSql(new HashMap<>());
            List<ParameterMapping> slots=bound.getParameterMappings();
            assertEquals(3,slots.size());
            for (int i=0;i<slots.size();i++) {
                ParameterMapping slot=slots.get(i);
                assertEquals(Arrays.asList("id","n","m").get(i),slot.getProperty());
                assertEquals(Arrays.asList(ParameterMode.IN,ParameterMode.OUT,ParameterMode.INOUT).get(i),slot.getMode());
                assertTrue(slot.getTypeHandler() instanceof IntegerTypeHandler);
            }
        }
        for (String bad:Arrays.asList(xml.replace("?, ?, ?","?, ?"),xml.replace("mode='OUT'","mode='IN'"),
                xml.replace("mode='OUT'","mode='OUT' numericScale='2'"),xml.replace("property='n'","property='m'"),
                xml.replace("?, ?, ?","#{id}, ?, ?"),xml.replace("?, ?, ?","?, ?, <if test='flag'>?</if>"))) {
            UnitPlan rejected=new MapperXml(bad).plan(from,to,engine).get(0);
            assertFalse(rejected.diagnostic.isEmpty());
            assertTrue(rejected.edits.isEmpty());
        }
    }

    @Test public void callableMapperKeepsModeAndHandlerOrderInBoundSql() throws Exception {
        SqlEngine engine=new SqlEngine(procedureCatalog(from,"Microsoft SQL Server","16.0","old_check",2),
                procedureCatalog(to,"PostgreSQL","16.2","new_check",2));
        String suffix=",javaType=java.lang.Integer,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String xml="<mapper namespace=\"demo\"><select id=\"callCheck\" statementType=\"CALLABLE\">"+
                "{call app.old_check(#{id,mode=IN"+suffix+", #{n,mode=OUT"+suffix+", #{m,mode=INOUT"+suffix+")}"+
                "</select></mapper>";
        UnitPlan plan=new MapperXml(xml).plan(from,to,engine).get(0);
        assertEquals("",plan.diagnostic);
        assertEquals(1,plan.edits.size());
        TextEdit name=plan.edits.get(0);
        assertEquals("old_check",name.range.in(xml));
        assertEquals("new_check",name.replacement);
        String target=xml.substring(0,name.range.start)+name.replacement+xml.substring(name.range.end);
        for (String input:Arrays.asList(xml,target)) {
            BoundSql result=bound(input,Collections.emptyMap());
            List<ParameterMapping> slots=result.getParameterMappings();
            assertEquals(3,slots.size());
            assertEquals(ParameterMode.IN,slots.get(0).getMode());
            assertEquals(ParameterMode.OUT,slots.get(1).getMode());
            assertEquals(ParameterMode.INOUT,slots.get(2).getMode());
            assertEquals("m",slots.get(2).getProperty());
            for (ParameterMapping slot:slots) assertTrue(slot.getTypeHandler() instanceof IntegerTypeHandler);
        }
        for (String nested:Arrays.asList(xml.replace("m,mode","n.code,mode"),xml.replace("n,mode","m.code,mode"))) {
            UnitPlan conflict=new MapperXml(nested).plan(from,to,engine).get(0);
            assertEquals("MAPPER_OUTPUT_PATH_CONFLICT",conflict.diagnostic);
            assertTrue(conflict.edits.isEmpty());
        }
        assertEquals("",new MapperXml(xml.replace("m,mode","nCode,mode")).plan(from,to,engine).get(0).diagnostic);
        for (String invalid:Arrays.asList(xml.replace("INOUT","IN"),xml.replace("m,mode","n,mode"),
                xml.replace("CALLABLE","PREPARED"),xml.replace("IntegerTypeHandler","LongTypeHandler")))
            assertTrue(new MapperXml(invalid).plan(from,to,engine).get(0).edits.isEmpty());
    }

    @Test public void procedureOutputConstructorsRequireTheSameReceiverAndSlotTypes() {
        SchemaCatalog left=procedureCatalog(from,"Microsoft SQL Server","16.0","old_check",2);
        SchemaCatalog right=procedureCatalog(to,"PostgreSQL","16.2","new_check",2);
        SqlEngine engine=new SqlEngine(left,right);
        String code="import java.sql.Connection; import java.sql.CallableStatement; import java.sql.Types; "+
                "record Result(Integer a, Integer b) {} class App { Result run(Connection db,int id) throws Exception { "+
                "try (CallableStatement s=db.prepareCall(\"{call app.old_check(?, ?, ?)}\")) { "+
                "s.setInt(1,id); s.registerOutParameter(2,Types.INTEGER); "+
                "s.setInt(3,id); s.registerOutParameter(3,Types.INTEGER); s.execute(); "+
                "return new Result(s.getObject(2,Integer.class),s.getObject(3,Integer.class)); } }}";
        for (String valid:Arrays.asList(code,code.replace("return new","Result result=new").replace(")); }",")); return result; }"),
                code.replace("record Result(Integer a, Integer b) {}","class Result { Result(Integer a,Integer b) {} }"))) {
            UnitPlan plan=new JdbcSource(valid).plan(from,to,engine).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(1,plan.edits.size());
            assertEquals("old_check",plan.edits.get(0).range.in(valid));
            assertEquals("new_check",plan.edits.get(0).replacement);
        }
        for (String invalid:Arrays.asList(code.replace("Integer a","int a"),code.replace("Integer b","Long b"),
                code.replace("s.getObject(3","other.getObject(3"),code.replace("getObject(3","getObject(1"),
                code.replace("s.execute();",""),code.replace("3,Integer.class","3,Long.class"))) {
            UnitPlan held=new JdbcSource(invalid).plan(from,to,engine).get(0);
            assertTrue(held.edits.isEmpty());
            assertEquals("PROCEDURE_CALL_CONTRACT_REQUIRED",held.diagnostic);
        }
    }

    @Test public void callableStatementsKeepInputAndOutputContracts() {
        SchemaCatalog left=procedureCatalog(from,"Microsoft SQL Server","16.0","old_check",2);
        SchemaCatalog right=procedureCatalog(to,"PostgreSQL","16.2","new_check",2);
        SqlEngine engine=new SqlEngine(left,right);
        String code="import java.sql.Connection; import java.sql.CallableStatement; import java.sql.Types; "+
                "class App { int run(Connection db, int id) throws Exception { "+
                "try (CallableStatement s=db.prepareCall(\"{call app.old_check(?, ?, ?)}\")) { "+
                "s.setInt(1,id); s.registerOutParameter(2,Types.INTEGER); "+
                "s.setInt(3,id); s.registerOutParameter(3,Types.INTEGER); s.execute(); return s.getInt(2); } }}";
        UnitPlan plan=new JdbcSource(code).plan(from,to,engine).get(0);
        assertEquals("",plan.diagnostic);
        assertEquals(1,plan.edits.size());
        assertEquals("old_check",plan.edits.get(0).range.in(code));
        assertEquals("new_check",plan.edits.get(0).replacement);
        String bindings=code.substring(code.indexOf("s.setInt(1"),code.indexOf("return s.getInt"));
        for (String reset:Arrays.asList("","s.clearParameters();")) {
            String replay=code.replace("return s.getInt",reset+bindings+"return s.getInt");
            UnitPlan repeated=new JdbcSource(replay).plan(from,to,engine).get(0);
            assertEquals("",repeated.diagnostic);
            assertEquals(1,repeated.edits.size());
            String incomplete=code.replace("return s.getInt",reset+bindings.replace("s.setInt(3,id);","")+"return s.getInt");
            UnitPlan missing=new JdbcSource(incomplete).plan(from,to,engine).get(0);
            assertTrue(missing.edits.isEmpty());
            assertEquals("MODE",missing.subject);
            assertEquals(incomplete.lastIndexOf('?'),missing.offset);
            assertTrue(missing.valueFlow.contains("JDBC_EXECUTION(2)"));
            String mismatch=replay.replace("?, ?, ?","?, /* ? */ ?, ?");
            int last=mismatch.lastIndexOf("Types.INTEGER");
            UnitPlan output=new JdbcSource(mismatch.substring(0,last)+"Types.BIGINT"+mismatch.substring(last+"Types.INTEGER".length()))
                    .plan(from,to,engine).get(0);
            assertEquals("OUTPUT_TYPE",output.subject);
            assertEquals(mismatch.lastIndexOf('?'),output.offset);
            assertTrue(output.valueFlow.contains("PROCEDURE_ARGUMENT(3)"));
        }
        String boxed=code.replace("int run","Integer run").replace("getInt(2)","getObject(2,Integer.class)");
        String observed=boxed.replace("return s.getObject(2,Integer.class);",
                "int value=s.getInt(2); if (s.wasNull()) return null; return value;");
        String restored=observed.replace("if (s.wasNull()) return null; return value;","return s.wasNull()?null:value;");
        String local=restored.replace("return s.wasNull()?null:value;","Integer out=!s.wasNull()?value:null; return out;");
        String alias=local.replace("return out;","Integer copy=out; return copy;");
        for (String valid:Arrays.asList(boxed,observed,restored,local,alias,
                alias.replace("return copy;","if(copy==null) return null; return copy+1;"))) {
            UnitPlan checked=new JdbcSource(valid).plan(from,to,engine).get(0);
            assertEquals(valid.substring(valid.lastIndexOf("s.execute();"))+" "+checked.subject,"",checked.diagnostic);
        }
        for (String bad:Arrays.asList(boxed.replace("Integer.class","Long.class"),boxed.replace("Integer run","int run"),
                restored.replace("?null:value","?null:id"),restored.replace("?null:value","?value:null"),
                restored.replace("return s.wasNull","value=7; return s.wasNull"),
                restored.replace("return s.wasNull","int next=s.getInt(3); return s.wasNull"),
                restored.replace("Integer run","int run"),local.replace("Integer out","int out"),
                alias.replace("Integer copy","int copy"),alias.replace("return copy;","return copy+1;"),
                alias.replace("Integer copy=out;","Integer copy; int n=(copy=out);"),
                code.replace("s.execute();","s.execute(); s.wasNull();"),
                code.replace("s.setInt(3,id);",""),code.replace("s.registerOutParameter(2,Types.INTEGER);",""),
                code.replace("getInt(2)","getLong(2)"),code.replace("?, ?, ?","?, ?"),code.replace("app.",""))) {
            UnitPlan held=new JdbcSource(bad).plan(from,to,engine).get(0);
            assertEquals("PROCEDURE_CALL_CONTRACT_REQUIRED",held.diagnostic);
            assertTrue(held.edits.isEmpty());
        }
        SqlEngine drift=new SqlEngine(left,procedureCatalog(to,"PostgreSQL","16.2","new_check",1));
        assertEquals("PROCEDURE_CALL_CONTRACT_REQUIRED",new JdbcSource(code).plan(from,to,drift).get(0).diagnostic);
    }

    @Test public void springTemporalSlotsKeepApplicationPrecision() {
        String code="import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate; "+
                "import org.springframework.jdbc.core.namedparam.MapSqlParameterSource; "+
                "import java.sql.Types; import java.time.LocalTime; import java.time.temporal.ChronoUnit; "+
                "class C { void run(NamedParameterJdbcTemplate db) { "+
                "MapSqlParameterSource p=new MapSqlParameterSource().addValue(\"at\",EXPRESSION,Types.TIME);"+
                "db.queryForList(\"SELECT CAST(:at AS TIME(6)) AS [ClockValue]\",p); }}";
        for (String expression:Arrays.asList("LocalTime.MAX.truncatedTo(ChronoUnit.MICROS)",
                "LocalTime.MIDNIGHT.minusNanos(1000)","LocalTime.MAX")) {
            UnitPlan plan=new JdbcSource(code.replace("EXPRESSION",expression)).plan(from,to,new SqlEngine()).get(0);
            assertEquals(expression,expression.equals("LocalTime.MAX")?"TIMESTAMP_PRECISION_LOSS":"",plan.diagnostic);
        }
    }

    @Test public void springDecimalDeclarationsDoNotRescaleJavaValues() throws Exception {
        String prefix="import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate; "+
                "import org.springframework.jdbc.core.SqlParameterValue; import java.sql.Types; "+
                "import java.math.BigDecimal; class Reader {void read(NamedParameterJdbcTemplate db) { "+
                "final int scale=2; java.util.Map<String,Object> p=new java.util.HashMap<>(); ";
        String query="db.queryForList(\"SELECT CAST(:price AS DECIMAL(8,2)) AS [Price]\",p); }}";
        String put="p.put(\"price\",new SqlParameterValue(Types.DECIMAL,scale,new BigDecimal(\"12.30\")));";
        UnitPlan plan=new JdbcSource(prefix+put+query).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",plan.diagnostic);
        assertEquals(1,plan.edits.size());
        for (String bad:Arrays.asList(put.replace("scale","1"),put.replace("scale","\"money\""),
                put.replace("scale","39"),put.replace("12.30","12.345"),put.replace("DECIMAL","INTEGER"))) {
            String source=prefix+bad+query;
            UnitPlan rejected=new JdbcSource(source).plan(from,to,new SqlEngine()).get(0);
            assertEquals("SPRING_PARAMETER_CONTRACT_REQUIRED",rejected.diagnostic);
            assertEquals(source.indexOf(":price"),rejected.offset);
            assertTrue(rejected.edits.isEmpty());
        }
    }

    @Test public void springLocalMapsFollowBranchesAndClearAtEachConsumer() throws Exception {
        String prefix="import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate; "+
                "import org.springframework.jdbc.core.SqlParameterValue; import java.util.Map; import java.sql.Types; "+
                "class Reader { void read(NamedParameterJdbcTemplate db,int id,long k,boolean flag) { ";
        String a="new SqlParameterValue(Types.INTEGER,id)",b="new SqlParameterValue(Types.BIGINT,k)";
        String put="p.put(\"id\","+a+");",other="p.put(\"key\","+b+");";
        String first="db.queryForList(\"SELECT CAST(:id AS INT) AS [A]\",p);";
        String second="db.queryForList(\"SELECT CAST(:key AS BIGINT) AS [B]\",p);";
        for (String type:Arrays.asList("HashMap","LinkedHashMap")) {
            String init="Map<String,Object> p=new java.util."+type+"<>();";
            String branch="if(flag){"+put+"}else{p.putAll(Map.of(\"id\","+a+"));}";
            String shared=prefix+init+branch+first+"p.clear();"+other+second+"}}";
            List<UnitPlan> plans=new JdbcSource(shared).plan(from,to,new SqlEngine());
            assertEquals(2,plans.size());
            for (UnitPlan plan:plans) {
                assertEquals("",plan.diagnostic);
                assertEquals(1,plan.edits.size());
            }
            // A missing branch slot is relevant only at the point of consumption.
            String overwrite="if(flag){"+put+"}"+put+first;
            String conditionalReset=put+"if(flag){p.clear();}"+first;
            UnitPlan overwritten=new JdbcSource(prefix+init+overwrite+"}}").plan(from,to,new SqlEngine()).get(0);
            assertEquals("",overwritten.diagnostic);
            assertEquals(1,overwritten.edits.size());
            UnitPlan incomplete=new JdbcSource(prefix+init+conditionalReset+"}}").plan(from,to,new SqlEngine()).get(0);
            assertEquals("SPRING_PARAMETER_CONTRACT_REQUIRED",incomplete.diagnostic);
            assertTrue(incomplete.edits.isEmpty());
            String copied="Map<String,Object> p=new java.util."+type+"<>(Map.of(\"id\","+a+"));";
            UnitPlan copy=new JdbcSource(prefix+copied+first+"}}").plan(from,to,new SqlEngine()).get(0);
            assertEquals("",copy.diagnostic);
            for (String writes:Arrays.asList(put+"p.clear();","if(flag){"+put+"}",put+"accept(p);",
                    put+"p.putIfAbsent(\"id\","+a+");",put+"Map<String,Object> alias=p;")) {
                UnitPlan invalid=new JdbcSource(prefix+init+writes+first+"}}").plan(from,to,new SqlEngine()).get(0);
                assertFalse(invalid.diagnostic.isEmpty());
                assertTrue(invalid.edits.isEmpty());
            }
        }
    }

    @Test public void springTypedMapsKeepPerExecutionSlotsAndRejectEscapes() throws Exception {
        String prefix="import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate; "+
                "import org.springframework.jdbc.core.namedparam.MapSqlParameterSource; "+
                "import org.springframework.jdbc.core.SqlParameterValue; import java.util.Map; import java.sql.Types; "+
                "class Consumer { void run(NamedParameterJdbcTemplate db,int id,long k) { ";
        String a="new SqlParameterValue(Types.INTEGER,id)",b="new SqlParameterValue(Types.BIGINT,k)";
        String sql="db.queryForList(\"SELECT CAST(:key AS BIGINT) AS [A], CAST(:id AS INT) AS [B], CAST(:key AS BIGINT) AS [C]\",p);";
        String other="db.queryForList(\"SELECT CAST(:id AS INT) AS [D], CAST(:key AS BIGINT) AS [E]\",p);";
        String pairs="Map.of(\"id\","+a+",\"key\","+b+")";
        String entries="Map.ofEntries(Map.entry(\"key\","+b+"),Map.entry(\"id\","+a+"))";
        for (String declaration:Arrays.asList("Map<String,Object> p="+pairs+";","Map<String,Object> p="+entries+";",
                "Map<String,Object> p=java.util.Collections.unmodifiableMap(Map.copyOf("+entries+"));",
                "MapSqlParameterSource p=new MapSqlParameterSource("+pairs+");",
                "MapSqlParameterSource p=new MapSqlParameterSource(\"key\","+b+").addValue(\"id\","+a+");")) {
            List<UnitPlan> plans=new JdbcSource(prefix+declaration+sql+other+"}}").plan(from,to,new SqlEngine());
            assertEquals(2,plans.size());
            assertEquals(3,plans.get(0).edits.size());
            assertEquals(2,plans.get(1).edits.size());
        }
        String untyped=prefix+"Map<String,Object> p="+pairs.replace(a,"id")+";"+sql+"}}";
        UnitPlan invalidType=new JdbcSource(untyped).plan(from,to,new SqlEngine()).get(0);
        assertEquals("SPRING_PARAMETER_CONTRACT_REQUIRED",invalidType.diagnostic);
        assertEquals(untyped.indexOf(":id"),invalidType.offset);
        String declaration="MapSqlParameterSource p=new MapSqlParameterSource().addValue(\"id\",id,Types.INTEGER).addValue(\"key\",k,Types.BIGINT);";
        String changed=prefix+declaration+sql+"p.addValue(\"id\",k,Types.BIGINT);"+other+"}}";
        List<UnitPlan> plans=new JdbcSource(changed).plan(from,to,new SqlEngine());
        assertEquals("",plans.get(0).diagnostic);
        assertFalse(plans.get(1).diagnostic.isEmpty());
        for (String unsafe:Arrays.asList(pairs.replace("\"key\"","\"id\""),pairs.replace(a,"id"),
                pairs.replace("Types.INTEGER","Types.BIGINT"),pairs.replace("Map.of","Missing.of"))) {
            UnitPlan rejected=new JdbcSource(prefix+"Map<String,Object> p="+unsafe+";"+sql+"}}").plan(from,to,new SqlEngine()).get(0);
            assertEquals("SPRING_PARAMETER_CONTRACT_REQUIRED",rejected.diagnostic);
            assertTrue(rejected.valueFlow,rejected.valueFlow.startsWith("SPRING_JDBC("));
            assertTrue(rejected.edits.isEmpty());
        }
        for (UnitPlan plan:new JdbcSource(prefix+declaration+sql+"unknown(p);"+other+"}}").plan(from,to,new SqlEngine()))
            assertTrue(plan.edits.isEmpty());
    }

    @Test public void springNamedSourcesHonorStatementScopeAndExplicitTypes() throws Exception {
        String imports="import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate; "+
                "import org.springframework.jdbc.core.namedparam.MapSqlParameterSource; import java.sql.Types; ";
        String java=imports+"class Consumer { Object run(NamedParameterJdbcTemplate db, int id,long key) { "+
                "MapSqlParameterSource p=new MapSqlParameterSource().addValue(\"id\",1,Types.INTEGER); "+
                "p.addValue(\"key\",key,Types.BIGINT).addValue(\"id\",id,Types.INTEGER); "+
                "return db.queryForList(\"SELECT CAST(:key AS BIGINT) AS [A], CAST(:id AS INT) AS [B], "+
                "CAST(:key AS BIGINT) AS [C]\",p); }}";
        UnitPlan plan=new JdbcSource(java).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",plan.diagnostic);
        assertEquals(3,plan.edits.size());
        for (TextEdit edit:plan.edits) assertTrue(edit.range.in(java).matches("\\[[ABC]\\]"));
        String named=java.replace("MapSqlParameterSource p=","String k=\"ke\"+\"y\"; MapSqlParameterSource p=")
                .replace("addValue(\"key\",","addValue(k,");
        assertEquals("",new JdbcSource(named).plan(from,to,new SqlEngine()).get(0).diagnostic);
        String alternative=java.replace("p.addValue","if(id>0) p.addValue")
                .replace("return db","else p.addValue(\"key\",2L,Types.BIGINT); return db");
        UnitPlan joined=new JdbcSource(alternative).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",joined.diagnostic);
        assertEquals(3,joined.edits.size());
        for (String unsafe:Arrays.asList(alternative.replace("2L,Types.BIGINT","2,Types.INTEGER"),java.replace(":id",":Id"),java.replace("key,Types.BIGINT","key,Types.INTEGER"),
                java.replace("p.addValue","if (id>0) p.addValue"),java.replace(":key","?1"))) {
            UnitPlan invalid=new JdbcSource(unsafe).plan(from,to,new SqlEngine()).get(0);
            assertEquals("SPRING_PARAMETER_CONTRACT_REQUIRED",invalid.diagnostic);
            assertTrue(invalid.edits.isEmpty());
        }
    }

    @Test public void coupledBlockFailuresRetainTheirOwnCoordinatesWithoutDuplicateCounts() throws Exception {
        String source="BEGIN_QUERY batch_a\r\nBEGIN; SELECT n FROM t FOR UPDATE NOWAIT;\r\n"+
                "SAVEPOINT step_a; SELECT CAST(7 AS DECIMAL(5,0)) AS n; COMMIT;\r\nEND_QUERY\r\n";
        List<UnitPlan> units=QueryBlocks.plan(source,"BEGIN_QUERY {id}","END_QUERY",to,from,new ScriptPlanner(new SqlEngine(),true));
        assertEquals(5,units.stream().mapToInt(unit->unit.sqlUnits).sum());
        assertTrue(units.stream().allMatch(unit->unit.edits.isEmpty()));
        assertEquals("TRANSACTION_ROW_LOCK_CONTRACT_REQUIRED",units.get(0).diagnostic);
        assertEquals(source.indexOf("FOR UPDATE"),units.get(0).offset);
        for (String marker:Arrays.asList("SAVEPOINT","COMMIT")) {
            UnitPlan dependent=units.stream().filter(unit->unit.offset==source.indexOf(marker)).findFirst().get();
            assertEquals("TRANSACTION_CONTEXT_UNCERTAIN",dependent.diagnostic);
            assertEquals(units.get(0).diagnostic,dependent.subject);
            assertEquals(0,dependent.sqlUnits);
        }
    }

    @Test public void springNullSignalsRequireAnUnconditionalGetterInTheSameArm() {
        String prefix="import org.springframework.jdbc.core.JdbcTemplate; "+
                "class Reader { void run(JdbcTemplate db) { "+
                "db.query(\"SELECT CAST(NULL AS INT) AS [X]\",(rs,i)->{ ";
        String suffix=" if(rs.wasNull()) return null; return n; }); }}";
        String direct="int n=rs.getInt(1);";
        SqlEngine engine=new SqlEngine();
        UnitPlan valid=new JdbcSource(prefix+direct+suffix).plan(from,to,engine).get(0);
        assertEquals("",valid.diagnostic);
        assertEquals(1,valid.edits.size());
        String restored=prefix+direct+" Integer out=rs.wasNull()?null:n; return out; }); }}";
        String typed=prefix+" Integer out=rs.getObject(1,Integer.class); return out; }); }}";
        for (String mapped:Arrays.asList(restored,typed)) {
            String scalar=mapped.replace("db.query(","Integer value=db.queryForObject(");
            for (String safe:Arrays.asList(mapped,scalar))
                assertEquals("",new JdbcSource(safe).plan(from,to,engine).get(0).diagnostic);
            for (String unsafe:Arrays.asList(mapped.replace("return out;","return out+1;"),
                    scalar.replace("Integer value","int value")))
                assertEquals("JDBC_RESULT_READ_CONTRACT_REQUIRED",new JdbcSource(unsafe).plan(from,to,engine).get(0).diagnostic);
        }
        for (String getter:Arrays.asList("int n=i==0?rs.getInt(1):0;",
                "int n=i>0 && rs.getInt(1)>0?1:0;","int n=0; if(i>0) n=rs.getInt(1);")) {
            UnitPlan plan=new JdbcSource(prefix+getter+suffix).plan(from,to,engine).get(0);
            assertEquals(getter,"JDBC_RESULT_READ_CONTRACT_REQUIRED",plan.diagnostic);
            assertTrue(plan.edits.isEmpty());
        }
    }

    @Test public void springScalarAndRowMapperReadsUseJdbcResultContracts() {
        String prefix="import org.springframework.jdbc.core.JdbcTemplate; "+
                "class Reader { void run(JdbcTemplate db) { ";
        String scalar="db.queryForObject(\"SELECT CAST(7 AS INT) AS [X]\",Integer.class);";
        String nullable=scalar.replace("CAST(7","CAST(NULL");
        for (String receiver:Arrays.asList("Integer n="+nullable,"var n="+nullable+"if(n!=null){ int raw=n; }",
                "java.util.List<Integer> ids="+nullable.replace("queryForObject","queryForList")))
            assertEquals("",new JdbcSource(prefix+receiver+"}}").plan(from,to,new SqlEngine()).get(0).diagnostic);
        for (String receiver:Arrays.asList("int n="+nullable,"var n="+nullable+"int raw=n;"))
            assertEquals("JDBC_RESULT_READ_CONTRACT_REQUIRED",
                    new JdbcSource(prefix+receiver+"}}").plan(from,to,new SqlEngine()).get(0).diagnostic);
        String read="db.query(\"SELECT CAST(7 AS INT) AS [X]\",(rs,i)->rs.getInt(\"X\"));";
        String grouped=read.replace("rs.getInt(\"X\")","(rs).getInt(((rs).findColumn(\"X\")))");
        String local="org.springframework.jdbc.core.RowMapper<Integer> reader=(rs,i)->rs.getInt(1);"+
                "db.query(\"SELECT CAST(7 AS INT) AS [X]\",reader);";
        for (String source:Arrays.asList(scalar,scalar.replace("queryForObject","queryForList"),read,grouped,local)) {
            UnitPlan plan=new JdbcSource(prefix+source+"}}").plan(from,to,new SqlEngine()).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(1,plan.edits.size());
        }
        for (String source:Arrays.asList(scalar.replace("Integer.class","String.class"),
                scalar.replace("[X]","[X], CAST(8 AS INT) AS [Y]"),read.replace("\"X\"","\"Z\""),
                read.replace("getInt","getString"),grouped.replace("\"X\"","\"unknown\""),local.replace("getInt(1)","getInt(2)"),
                read.replace("rs.getInt(\"X\")","other(rs)"))) {
            UnitPlan plan=new JdbcSource(prefix+source+"}}").plan(from,to,new SqlEngine()).get(0);
            assertEquals("JDBC_RESULT_READ_CONTRACT_REQUIRED",plan.diagnostic);
            assertTrue(plan.edits.isEmpty());
        }
    }

    @Test public void numericAndCharacterLiteralsNeverEnterSqlStringDiscovery() {
        String fields="class X { int n=42+0x1f; long id=9L; double fraction=2.5; float rate=0.25f; char c='?'; ";
        SqlEngine engine=new SqlEngine();
        assertTrue(new JdbcSource(fields+"}").plan(from,to,engine).isEmpty());
        String source=fields+"String query=\"SEL\"+\"ECT 1 FROM sample\"; }";
        List<UnitPlan> plans=new JdbcSource(source).plan(from,to,engine);
        assertEquals(1,plans.size());
        assertEquals("JAVA_SQL_CONSUMER_REQUIRED",plans.get(0).diagnostic);
        assertEquals(source.indexOf("SEL"),plans.get(0).offset);
    }

    @Test public void deepValueFlowDoesNotBecomeAnUnrestrictedIntBinding() {
        StringBuilder source=new StringBuilder("class X {void run(java.sql.Connection c,int x) throws Exception {int v0=x%0;");
        for (int i=1;i<=48;i++) source.append("int v").append(i).append("=v").append(i-1).append(';');
        source.append("java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS INT) AS [X]\");"+
                "p.setInt(1,v48);p.executeQuery();"+
                "java.sql.PreparedStatement q=c.prepareStatement(\"SELECT CAST(? AS INT) AS [Y]\");"+
                "q.setInt(1,7);q.executeQuery();}}");
        List<UnitPlan> plans=new JdbcSource(source.toString()).plan(from,to,new SqlEngine());
        List<String> ids=new ArrayList<>();
        for (UnitPlan plan:plans) ids.add(plan.id+"/"+plan.diagnostic);
        assertEquals(ids.toString(),2,plans.size());
        assertEquals("JAVA_VALUE_FLOW_LIMIT",plans.get(0).diagnostic);
        assertTrue(plans.get(0).offset<source.indexOf("prepareStatement"));
        assertTrue(plans.get(0).edits.isEmpty());
        assertEquals("",plans.get(1).diagnostic);
        assertFalse(plans.get(1).edits.isEmpty());
    }

    @Test public void deferredBindLimitsRetainProducerAndDoNotPoisonNextCall() {
        StringBuilder java=new StringBuilder("import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate; "+
                "import org.springframework.jdbc.core.SqlParameterValue; import java.util.Map; import java.sql.Types; "+
                "class Consumer {void run(NamedParameterJdbcTemplate db,int x){int v0=x%0;");
        for (int i=1;i<=48;i++) java.append("int v").append(i).append("=v").append(i-1).append(';');
        String call="db.queryForList(\"SELECT CAST(:id AS INT) AS [X]\",Map.of(\"id\",new SqlParameterValue(Types.INTEGER,VALUE)));";
        java.append(call.replace("VALUE","v48")).append(call.replace("VALUE","7")).append("}}");
        List<UnitPlan> plans=new JdbcSource(java.toString()).plan(from,to,new SqlEngine());
        assertEquals(2,plans.size());
        assertEquals("JAVA_VALUE_FLOW_LIMIT",plans.get(0).diagnostic);
        assertTrue(plans.get(0).offset>=0 && plans.get(0).offset<java.indexOf("db.query"));
        assertTrue(plans.get(0).edits.isEmpty());
        assertFalse(plans.get(1).diagnostic,plans.get(1).edits.isEmpty());
    }

    @Test public void temporalProductBudgetDistinguishesInvalidCalendarInput() {
        String java="class X {void run(java.sql.Connection c,boolean a,boolean b,boolean d,boolean e,boolean f,boolean g,boolean h) throws Exception {"+
                "java.time.LocalDateTime v=java.time.LocalDateTime.of(a?2023:2024,b?1:2,d?3:4,e?5:6,f?7:8,g?9:10,h?11:12);"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(TRIM(?) AS VARCHAR(5)) AS [Code]\");"+
                "p.setString(1,v.format(java.time.format.DateTimeFormatter.ofPattern(\"HH:mm\")));p.executeQuery();}}";
        UnitPlan limit=new JdbcSource(java).plan(from,to,new SqlEngine()).get(0);
        assertEquals("JAVA_VALUE_FLOW_LIMIT",limit.diagnostic);
        assertTrue(limit.edits.isEmpty());
        UnitPlan invalid=new JdbcSource(java.replace("b?1:2","13")).plan(from,to,new SqlEngine()).get(0);
        assertFalse(invalid.diagnostic.isEmpty());
        assertNotEquals("JAVA_VALUE_FLOW_LIMIT",invalid.diagnostic);
    }

    @Test public void dominantGuardNarrowsOnlyExecutedBindingArms() {
        String code="class X {void run(java.sql.Connection c,boolean flag,String key) throws Exception {"+
                "GUARD java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DECIMAL(3,0)) AS [X]\");"+
                "p.setLong(1,VALUE); p.executeQuery();}}";
        SqlEngine engine=new SqlEngine();
        for (String[] pair:new String[][]{{"if(!flag)return;","flag?12:1000L"},
                {"if(flag)return;","!flag?12:1000L"},{"if(key==null)return;","key!=null?12:1000L"}}) {
            String sql=code.replace("VALUE",pair[1]);
            UnitPlan safe=new JdbcSource(sql.replace("GUARD",pair[0])).plan(from,to,engine).get(0);
            assertEquals(pair[0],"",safe.diagnostic);
            assertFalse(safe.edits.isEmpty());
            assertFalse(new JdbcSource(sql.replace("GUARD","")).plan(from,to,engine).get(0).diagnostic.isEmpty());
        }
        String changed=code.replace("GUARD","if(!flag)return; flag=false;").replace("VALUE","flag?12:1000L");
        assertFalse(new JdbcSource(changed).plan(from,to,engine).get(0).diagnostic.isEmpty());
    }

    @Test public void switchBindingsRequireEveryNumericAndTextArmToFit() {
        String code="class X {void run(java.sql.Connection c,int n) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(VALUE AS TYPE) AS [X]\");"+
                "p.SET(1,switch(n){case 0 -> FIRST;default -> {yield LAST;}}); p.executeQuery();}}";
        SqlEngine engine=new SqlEngine();
        for (String[] row:new String[][]{
                {"?","DECIMAL(3,0)","setInt","12","999","1000"},
                {"TRIM(?)","VARCHAR(3)","setString","\"001\"","\"020\"","\"0001\""},
                {"?","DECIMAL(5,2)","setBigDecimal","new java.math.BigDecimal(\"1.20\")",
                    "new java.math.BigDecimal(\"-2.01\")","new java.math.BigDecimal(\"2.001\")"}}) {
            String input=code.replace("VALUE",row[0]).replace("TYPE",row[1]).replace("SET",row[2]).replace("FIRST",row[3]);
            UnitPlan accepted=new JdbcSource(input.replace("LAST",row[4])).plan(from,to,engine).get(0);
            assertEquals(row[2],"",accepted.diagnostic);
            assertFalse(accepted.edits.isEmpty());
            String guarded=input.replace("default ->","case 1 -> throw new IllegalStateException();default ->");
            assertEquals("",new JdbcSource(guarded.replace("LAST",row[4])).plan(from,to,engine).get(0).diagnostic);
            assertFalse(new JdbcSource(guarded.replace("LAST",row[5])).plan(from,to,engine).get(0).diagnostic.isEmpty());
            for (String other:Arrays.asList(row[5],"external()")) {
                UnitPlan blocked=new JdbcSource(input.replace("LAST",other)).plan(from,to,engine).get(0);
                assertFalse(row[2]+other,blocked.diagnostic.isEmpty());
                assertTrue(blocked.edits.isEmpty());
            }
        }
    }

    @Test public void inferredLocalsCarryOnlyReachingValuesIntoJdbc() {
        String prefix="class X {void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DECIMAL(3,0)) AS [X]\");"+
                "var a=flag?100:200; var b=a+10; ";
        String execute="p.setInt(1,b); p.executeQuery();}}";
        SqlEngine engine=new SqlEngine();
        for (String body:Arrays.asList("", "b=flag?1:999;", "if(flag){b=4;}else{b=5;}")) {
            UnitPlan valid=new JdbcSource(prefix+body+execute).plan(from,to,engine).get(0);
            assertEquals(body,"",valid.diagnostic);
            assertFalse(valid.edits.isEmpty());
        }
        for (String body:Arrays.asList("b=1000;","b=flag?1:1000;","if(flag){b=2000;}else{b=5;}")) {
            UnitPlan invalid=new JdbcSource(prefix+body+execute).plan(from,to,engine).get(0);
            assertFalse(body,invalid.diagnostic.isEmpty());
            assertTrue(invalid.edits.isEmpty());
        }
    }

    @Test public void civilFieldsAndDiscardedSlotsKeepTheExecutionDomain() {
        String prefix="class X {void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DECIMAL(3,0)) AS [X]\");"+
                "java.time.LocalDateTime ts=java.time.LocalDateTime.of(2024,2,29,23,59,58,123456789);";
        String row="p.setInt(1,ts.getNano()/1000000);";
        String execute="p.executeQuery();}}";
        for (String body:Arrays.asList(row,"p.setInt(1,java.time.LocalDate.from(ts).getDayOfYear());",
                "p.setInt(1,java.time.LocalTime.from(ts).getSecond());",
                "if(flag){p.setInt(1,9000);}else{p.clearParameters();}p.clearParameters();"+row,
                "if(flag){p.setInt(1,9000);}else{p.setLong(1,103L);}"+row)) {
            UnitPlan valid=new JdbcSource(prefix+body+execute).plan(from,to,new SqlEngine()).get(0);
            assertEquals(body,"",valid.diagnostic);
            assertFalse(valid.edits.isEmpty());
        }
        for (String body:Arrays.asList("p.setInt(1,ts.getNano());","p.setInt(1,ts.getYear());",
                "p.setInt(2,7);p.clearParameters();"+row,
                "if(flag){p.setInt(2,7);}else{p.clearParameters();}p.clearParameters();"+row,
                row+"p.addBatch();p.setInt(1,ts.getNano());p.addBatch();p.executeBatch();"+row)) {
            UnitPlan invalid=new JdbcSource(prefix+body+execute).plan(from,to,new SqlEngine()).get(0);
            assertFalse(body,invalid.diagnostic.isEmpty());
            assertTrue(invalid.edits.isEmpty());
        }
    }

    @Test public void directBranchExecutionFreezesItsOwnJdbcSlots() {
        String template="class Reader { void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DECIMAL(3,0)) AS [X]\");"+
                "if(flag){p.setInt(1,7);p.executeQuery();p.setInt(1,9000);}"+
                "else{p.setInt(1,99);p.executeQuery();}p.clearParameters();}}";
        SqlEngine engine=new SqlEngine();
        UnitPlan direct=new JdbcSource(template).plan(from,to,engine).get(0);
        assertEquals("",direct.diagnostic);
        assertEquals(1,direct.edits.size());
        for (String bad:Arrays.asList(template.replace("1,99","1,9000"),template.replace("p.setInt(1,99);",""),
                template.replace("p.setInt(1,7);","p.setLong(1,7L);"))) {
            UnitPlan rejected=new JdbcSource(bad).plan(from,to,engine).get(0);
            assertFalse(rejected.diagnostic.isEmpty());
            assertTrue(rejected.edits.isEmpty());
        }
    }

    @Test public void wideJdbcSnapshotsConsumeWorkOnlyWhenRowsChange() {
        StringBuilder java=new StringBuilder("class X {void run(java.sql.Connection c) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS INT) AS [X]");
        for (int i=2;i<=256;i++) java.append(", CAST(? AS INT) AS [X").append(i).append(']');
        java.append("\");");
        for (int i=1;i<=256;i++) java.append("p.setInt(").append(i).append(",1);");
        for (int i=0;i<257;i++) java.append("p.setInt(1,").append(i+2).append(");p.executeQuery();");
        java.append("java.sql.PreparedStatement q=c.prepareStatement(\"SELECT CAST(? AS INT) AS [Y]\");"+
                "q.setInt(1,1);q.executeQuery();}}");
        List<UnitPlan> plans=new JdbcSource(java.toString()).plan(from,to,new SqlEngine());
        assertEquals(2,plans.size());
        assertEquals("JAVA_VALUE_FLOW_LIMIT",plans.get(0).diagnostic);
        assertEquals(java.lastIndexOf("p.executeQuery"),plans.get(0).offset);
        String stable=java.toString().replaceAll("p\\.setInt\\(1,[0-9]+\\);","p.setInt(1,1);");
        UnitPlan repeated=new JdbcSource(stable).plan(from,to,new SqlEngine()).get(0);
        assertNotEquals("JAVA_VALUE_FLOW_LIMIT",repeated.diagnostic);
        assertTrue(plans.get(0).edits.isEmpty());
        assertFalse(plans.get(1).diagnostic,plans.get(1).edits.isEmpty());
    }

    @Test public void jdbcBranchesKeepPendingRowsSeparateFromExecutedRows() {
        SqlEngine engine=new SqlEngine(plainWriteCatalog(from,"Microsoft SQL Server","16.0"),
                plainWriteCatalog(to,"PostgreSQL","16.0"));
        String prefix="class Reader { void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"INSERT INTO [t](n) VALUES (CAST(CAST(? AS DECIMAL(3,0)) AS INT))\");";
        String branches="if(flag){p.setInt(1,7);p.addBatch();p.clearParameters();}"+
                "else{p.setInt(1,99);p.addBatch();p.clearParameters();}";
        String discarded="p.setLong(1,9000L);p.addBatch();p.setInt(1,7);p.addBatch();p.clearBatch();";
        String execute="p.executeLargeBatch();";
        String query=prefix.replace("INSERT INTO [t](n) VALUES (CAST(CAST(? AS DECIMAL(3,0)) AS INT))",
                "SELECT CAST(? AS DECIMAL(3,0)) AS [X]");
        UnitPlan incompatible=new JdbcSource(query+branches+execute+"}}").plan(from,to,engine).get(0);
        assertEquals("JAVA_QUERY_EXECUTION_CONTRACT_REQUIRED",incompatible.diagnostic);
        assertTrue(incompatible.edits.isEmpty());
        for (String steps:Arrays.asList(branches+execute,discarded+branches+execute,
                discarded+execute+branches+execute,branches+execute+"p.clearBatch();p.executeBatch();",
                "if(flag){"+discarded+execute+"}"+branches+execute,
                branches.replace("p.clearParameters();",execute+"p.clearParameters();"),
                branches+"p.setInt(1,9999);p.clearParameters();"+execute)) {
            UnitPlan plan=new JdbcSource(prefix+steps+"}}").plan(from,to,engine).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(1,plan.edits.size());
        }
        for (String steps:Arrays.asList(branches.replace("1,99","1,9999")+execute,
                discarded.replace("p.clearBatch();",execute)+branches+execute,
                branches.replace("p.setInt(1,7);","")+execute,branches,
                discarded+execute,execute,discarded+execute+branches.replace("1,99","1,9999")+execute)) {
            UnitPlan plan=new JdbcSource(prefix+steps+"}}").plan(from,to,engine).get(0);
            assertFalse(plan.diagnostic.isEmpty());
            assertTrue(plan.edits.isEmpty());
        }
    }

    @Test public void completeSetterBranchesJoinAtExecutionByPhysicalOrNamedSlot() {
        String jdbc="class Reader { void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DECIMAL(3,0)) AS [X], CAST(? AS INT) AS [Y]\");"+
                "if(flag){p.setInt(1,7);p.setInt(2,9);}else{p.setInt(2,99);p.setInt(1,999);}"+
                "p.executeQuery(); p.setInt(1,-1); p.executeQuery(); }}";
        String named="import org.hibernate.Session; import org.hibernate.query.NativeQuery; class Consumer { "+
                "Object run(Session db,boolean flag) { NativeQuery<?> q=db.createNativeQuery("+
                "\"SELECT CAST(:key AS BIGINT) AS [A], CAST(:id AS INT) AS [B]\"); "+
                "if(flag){q.setParameter(\"key\",1L);q.setParameter(\"id\",7);}"+
                "else{q.setParameter(\"id\",4);q.setParameter(\"key\",9L);}return q.getSingleResult(); }}";
        String inherited=jdbc.replace("if(flag){p.setInt(1,7);p.setInt(2,9);}else{p.setInt(2,99);p.setInt(1,999);}",
                "p.setInt(1,999);p.setInt(2,9);if(flag){p.setInt(1,7);if(System.nanoTime()>0)p.setInt(2,99);}");
        String conditional=named.replace("if(flag)", "q.setParameter(\"id\",7);if(flag)").replace("q.setParameter(\"id\",4);","");
        String fluent=named.replace(");q.setParameter(",").setParameter(");
        String reset=jdbc.replace("{p.setInt(","{p.clearParameters();p.setInt(");
        String oneReset=jdbc.replace("if(flag){","if(flag){p.clearParameters();");
        String retained=oneReset.replace("if(flag)","p.setInt(2,3);if(flag)").replace("p.setInt(2,99);","");
        for (String source:Arrays.asList(jdbc,named,inherited,conditional,fluent,reset,oneReset,retained)) {
            UnitPlan plan=new JdbcSource(source).plan(from,to,new SqlEngine()).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(2,plan.edits.size());
        }
        for (String source:Arrays.asList(oneReset.replace("p.setInt(2,9);",""),retained.replace("p.setInt(2,3);",""),
                inherited.replace("999","1000"),inherited.replace("p.setInt(1,999);",""),
                inherited.replace("if(flag)","p.clearParameters();if(flag)"),jdbc.replace("999","1000"),jdbc.replace("p.setInt(2,99);",""),
                jdbc.replace("p.setInt(1,999)","p.setLong(1,999)"),jdbc.replace("p.setInt(1,7);","p.execute();"),
                named.replace("9L","9"),named.replace("q.setParameter(\"id\",4);",""))) {
            UnitPlan plan=new JdbcSource(source).plan(from,to,new SqlEngine()).get(0);
            assertFalse(plan.diagnostic.isEmpty());
            assertTrue(plan.edits.isEmpty());
        }
    }

    @Test public void localParameterKeysFollowValueFlowWithoutChangingPhysicalBindings() throws Exception {
        String base="import org.hibernate.Session; import org.hibernate.query.NativeQuery; class Consumer { "+
                "Object run(Session db, int id, long key, boolean flag) { "+
                "String name=\"k\"+\"ey\"; int first=1; int second=first+1; "+
                "NativeQuery<?> q=db.createNativeQuery(\"SELECT CAST(:key AS BIGINT) AS [A], "+
                "CAST(:id AS INT) AS [B], CAST(:key AS BIGINT) AS [C]\"); "+
                "if(flag){q.setParameter(name,key);}else{q.setParameter(name,9L);}"+
                "q.setParameter(\"id\",id); return q.getSingleResult(); }}";
        String ordinal=base.replace(":key","?2").replace(":id","?1")
                .replace("setParameter(name,","setParameter(second,").replace("setParameter(\"id\",","setParameter(first,");
        for (String source:Arrays.asList(base,ordinal)) {
            UnitPlan plan=new JdbcSource(source).plan(from,to,new SqlEngine()).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(3,plan.edits.size());
            for (TextEdit edit:plan.edits) assertTrue(edit.range.in(source).matches("\\[[ABC]\\]"));
        }
        for (String source:Arrays.asList(base.replace("\"k\"+\"ey\"","flag?\"key\":\"id\""),
                ordinal.replace("first+1","flag?1:2"),ordinal.replace("first+1","first/0"),
                ordinal.replace("first+1","first+2147483647"))) {
            UnitPlan plan=new JdbcSource(source).plan(from,to,new SqlEngine()).get(0);
            assertFalse(plan.diagnostic.isEmpty());
            assertTrue(plan.edits.isEmpty());
        }
    }

    @Test public void nativeParameterNamesAndOrdinalsRetainPhysicalOccurrences() throws Exception {
        String java="import org.hibernate.Session; import org.hibernate.query.NativeQuery; class Consumer { "+
                "Object run(Session db, int id, long key) { NativeQuery<?> q=db.createNativeQuery("+
                "\"SELECT CAST(:key AS BIGINT) AS [A], CAST(:id AS INT) AS [B], CAST(:key AS BIGINT) AS [C]\"); "+
                "q.setParameter(\"id\",id); q.setParameter(\"key\",key); return q.getSingleResult(); }}";
        String ordered=java.replace(":key","?2").replace(":id","?1").replace("\"key\"","2").replace("\"id\"","1");
        for (String source:Arrays.asList(java,ordered)) {
            UnitPlan plan=new JdbcSource(source).plan(from,to,new SqlEngine()).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(3,plan.edits.size());
            for (TextEdit edit:plan.edits) assertTrue(edit.range.in(source).matches("\\[[ABC]\\]"));
        }
        for (String source:Arrays.asList(java,ordered)) {
            String key=source.equals(ordered)?"2":"\"key\"";
            String marker=source.equals(ordered)?"?2":":key";
            String bad=source.replace("return q.getSingleResult();",
                    "q.getSingleResult(); q.setParameter("+key+",id); return q.getSingleResult();");
            UnitPlan repeatedKey=new JdbcSource(bad).plan(from,to,new SqlEngine()).get(0);
            assertEquals("JPA_PARAMETER_PROFILE_REQUIRED",repeatedKey.diagnostic);
            assertEquals(bad.indexOf(marker),repeatedKey.offset);
            assertTrue(repeatedKey.edits.isEmpty());
        }
        for (String input:Arrays.asList(java,ordered)) {
            String branch=input.replace("return q.getSingleResult();",
                    "if(id>0){q.getSingleResult();}else{q.getResultList();}return null;");
            UnitPlan direct=new JdbcSource(branch).plan(from,to,new SqlEngine()).get(0);
            assertEquals("",direct.diagnostic);
            assertEquals(3,direct.edits.size());
            UnitPlan incompatible=new JdbcSource(branch.replace("getResultList()","executeUpdate()"))
                    .plan(from,to,new SqlEngine()).get(0);
            assertFalse(incompatible.diagnostic.isEmpty());
            assertTrue(incompatible.edits.isEmpty());
        }
        String reset=ordered.replace("return q.getSingleResult();",
                "q.getSingleResult(); q.setParameter(1,id); return q.getSingleResult();");
        UnitPlan repeated=new JdbcSource(reset).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",repeated.diagnostic);
        assertEquals(3,repeated.edits.size());
        for (String input:Arrays.asList(ordered,java)) {
            String marker=input.equals(ordered)?"?1":":id";
            String key=input.equals(ordered)?"1":"\"id\"";
            String conflict=input.replace("return q.getSingleResult();",
                    "q.getSingleResult(); q.setParameter("+key+",key); return q.getSingleResult();");
            UnitPlan mismatch=new JdbcSource(conflict).plan(from,to,new SqlEngine()).get(0);
            assertEquals("JPA_PARAMETER_PROFILE_REQUIRED",mismatch.diagnostic);
            assertEquals(conflict.indexOf(marker),mismatch.offset);
            int[] location=Span.location(conflict,conflict.indexOf("createNativeQuery"));
            assertTrue(mismatch.valueFlow,mismatch.valueFlow.startsWith("JPA_NATIVE("+location[0]+","+location[1]+")"));
            assertTrue(mismatch.edits.isEmpty());
        }
        String missing=ordered.replace("q.setParameter(1,id);","");
        UnitPlan incomplete=new JdbcSource(missing).plan(from,to,new SqlEngine()).get(0);
        assertEquals(missing.indexOf("?1"),incomplete.offset);
        String gap=ordered.replace("?2","?3");
        assertEquals(gap.indexOf("?3"),new JdbcSource(gap).plan(from,to,new SqlEngine()).get(0).offset);
        for (String bad:Arrays.asList(java.replace(":id","?1"),java.replace(":id",":other"),
                ordered.replace("?2","?3"),ordered.replace("q.setParameter(1,id);",""))) {
            UnitPlan plan=new JdbcSource(bad).plan(from,to,new SqlEngine()).get(0);
            assertEquals("JPA_PARAMETER_PROFILE_REQUIRED",plan.diagnostic);
            assertTrue(plan.edits.isEmpty());
        }
        String jdbc="import java.sql.Connection; import java.sql.PreparedStatement; class Reader { "+
                "void read(Connection db, int id) throws Exception { try (PreparedStatement p=db.prepareStatement("+
                "\"SELECT CAST(? AS INT) AS [X]\")) { p.setObject(1,id,java.sql.Types.INTEGER); "+
                "java.sql.ResultSet rows=p.executeQuery(); } }}";
        UnitPlan result=new JdbcSource(jdbc).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",result.diagnostic);
        assertEquals(1,result.edits.size());
        assertTrue(new JdbcSource(jdbc.replace("Types.INTEGER","Types.SMALLINT"))
                .plan(from,to,new SqlEngine()).get(0).edits.isEmpty());
    }

    @Test public void integerParsingRequiresEveryRadixAndBranchToFit() {
        String code="class Read { void run(java.sql.Connection c,boolean flag) throws Exception { "+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS SMALLINT) AS [X]\");"+
                "String code=flag?\"007f\":\"-0020\"; p.setInt(1,EXPR);p.executeQuery();}}";
        SqlEngine engine=new SqlEngine();
        for (String expr:Arrays.asList("Integer.parseInt(code,16)","Short.valueOf(code,16)",
                "Integer.valueOf(Short.parseShort(code,16))","Integer.parseInt(\"+0004\")")) {
            UnitPlan item=new JdbcSource(code.replace("EXPR",expr)).plan(from,to,engine).get(0);
            assertEquals(expr,"",item.diagnostic);
            assertFalse(item.edits.isEmpty());
        }
        for (String expr:Arrays.asList("Integer.parseInt(code)","Byte.parseByte(\"128\")",
                "Integer.parseInt(\"1\",37)","Integer.parseInt(\"99999999999999999999999\")",
                "Integer.parseInt(flag?null:\"7\")","Integer.parseInt(flag?\"7\":\"65536\")")) {
            UnitPlan item=new JdbcSource(code.replace("EXPR",expr)).plan(from,to,engine).get(0);
            assertFalse(expr,item.diagnostic.isEmpty());
            assertTrue(item.edits.isEmpty());
        }
    }

    @Test public void declaredIntegerHandlerRetainsNullableBoxedOrigins() {
        String code="class Read { void run(java.sql.Connection c, boolean choose) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS INT) AS [X]\");"+
                "Integer value=choose?null:7; p.setObject(1,value,java.sql.Types.INTEGER);p.executeQuery();}}";
        SqlEngine engine=new SqlEngine();
        String boxed=code.replace("Integer value=choose?null:7;",
                "Integer low=choose?null:7,high=40000; Integer value=choose?low:high;");
        for (String valid:Arrays.asList(code,code.replace("1,value","1,(Integer)null"),boxed,
                code.replace("choose?null:7","choose?(null):7"))) {
            UnitPlan item=new JdbcSource(valid).plan(from,to,engine).get(0);
            assertEquals(valid,"",item.diagnostic);
            assertFalse(item.edits.isEmpty());
        }
        String unbox=code.replace("setObject(1,value,java.sql.Types.INTEGER)","setInt(1,value)");
        for (String unsafe:Arrays.asList(unbox,boxed.replace("choose?low:high","choose?low:40000"),
                unbox.replace("1,value","1,(Integer)null"),
                unbox.replace("choose?null:7","null"),unbox.replace("1,value","1,value+2"))) {
            UnitPlan blocked=new JdbcSource(unsafe).plan(from,to,engine).get(0);
            assertFalse(blocked.diagnostic.isEmpty());
            assertTrue(blocked.edits.isEmpty());
        }
        for (String safe:Arrays.asList(unbox.replace("choose?null:7","7"),
                unbox.replace("Integer value=choose?null:7; p.setInt(1,value)","Integer value=7; p.setLong(1,value)")))
            assertEquals("",new JdbcSource(safe).plan(from,to,engine).get(0).diagnostic);
        String parameter=unbox.replace("boolean choose","Integer value").replace("Integer value=choose?null:7; ","");
        for (String guard:Arrays.asList("if(value==null) return;","if(java.util.Objects.isNull(value)) return;",
                "value=external(); if(value==null) return;")) {
            String guarded=parameter.replace("java.sql.PreparedStatement p=",guard+"java.sql.PreparedStatement p=");
            assertEquals(guard,"",new JdbcSource(guarded).plan(from,to,engine).get(0).diagnostic);
        }
        for (String invalid:Arrays.asList(parameter,parameter.replace("java.sql.PreparedStatement p=",
                "if(value==null)return; value=null; java.sql.PreparedStatement p=")))
            assertTrue(new JdbcSource(invalid).plan(from,to,engine).get(0).edits.isEmpty());
        UnitPlan wrong=new JdbcSource(code.replace("Types.INTEGER","Types.SMALLINT")).plan(from,to,engine).get(0);
        assertFalse(wrong.diagnostic.isEmpty());
        assertTrue(wrong.edits.isEmpty());
    }

    @Test public void civilParserTracksExplicitNumericFormatsAcrossJdbcBranches() {
        String source="class X {void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DATETIME2(6)) AS [X]\");"+
                "String text=flag?\"20240229 235959.122000\":\"20250101 000000.123456\";"+
                "java.time.format.DateTimeFormatter f=java.time.format.DateTimeFormatter.ofPattern(\"uuuuMMdd HHmmss.SSSSSS\");"+
                "java.time.LocalDateTime time=java.time.LocalDateTime.parse(text,f);"+
                "p.setObject(1,time,java.sql.Types.TIMESTAMP);p.executeQuery();}}";
        String reused=source.replace("java.time.LocalDateTime time=",
                "java.time.format.DateTimeFormatter use=flag?f:f.withResolverStyle(java.time.format.ResolverStyle.STRICT);"+
                "java.time.LocalDateTime time=").replace("parse(text,f)","parse(text,use)");
        for (String valid:Arrays.asList(source,source.replace("uuuu","yyyy"),reused,
                reused.replace("SSSSSS\")","SSSSSS\",java.util.Locale.ROOT)"))) {
            UnitPlan plan=new JdbcSource(valid).plan(from,to,new SqlEngine()).get(0);
            assertFalse(plan.diagnostic,plan.edits.isEmpty());
        }
        String ordinal=source.replace("uuuuMMdd","uuuu-DDD").replace("20240229","2024-060").replace("20250101","2025-001");
        String nanos=source.replace("SSSSSS","nnnnnnnnn").replace("122000","122000000").replace("123456","123456000");
        String localized=source.replace("uuuuMMdd","uuuu'년'MM'월'dd'일'").replace("20240229","2024년02월29일")
                .replace("20250101","2025년01월01일");
        for (String valid:Arrays.asList(ordinal,nanos,localized))
            assertEquals("",new JdbcSource(valid).plan(from,to,new SqlEngine()).get(0).diagnostic);
        for (String invalid:Arrays.asList(ordinal.replace("2025-001","2025-366"),nanos.replace("123456000","123456001"),
                reused.replace("uuuu","yyyy"),reused.replace("STRICT","LENIENT"),
                source.replace("20240229","20240230"),
                source.replace("SSSSSS","SSSSSSS").replace("122000","1220000").replace("123456","1234567"),
                source.replace("235959","240000").replace("122000","000000"),source.replace("uuuu","YYYY"))) {
            UnitPlan plan=new JdbcSource(invalid).plan(from,to,new SqlEngine()).get(0);
            assertFalse(plan.diagnostic.isEmpty());
            assertTrue(plan.edits.isEmpty());
        }
    }

    @Test public void civilJdbcValuesJoinAtTheirActualPrecision() {
        String source="class X {void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DATETIME2(6)) AS [X]\");"+
                "String text=flag?\"2024-02-29T23:59:59.122\":\"2025-01-01T00:00:00.123456\";"+
                "java.time.LocalDateTime time=java.time.LocalDateTime.parse(text);"+
                "p.setObject(1,time,java.sql.Types.TIMESTAMP); p.executeQuery();}}";
        UnitPlan plan=new JdbcSource(source).plan(from,to,new SqlEngine()).get(0);
        assertFalse(plan.diagnostic,plan.edits.isEmpty());
        String local=source.replace("p.setObject(1,time,java.sql.Types.TIMESTAMP);",
                "int type=flag?java.sql.Types.TIMESTAMP:java.sql.Types.TIMESTAMP; p.setObject(1,time,type);");
        String typed=local.replace("int type","java.sql.SQLType type").replace("java.sql.Types.","java.sql.JDBCType.");
        for (String valid:Arrays.asList(local,typed))
            assertEquals("",new JdbcSource(valid).plan(from,to,new SqlEngine()).get(0).diagnostic);
        for (String inconsistent:Arrays.asList(local,typed)) {
            String invalid=inconsistent.replace(".TIMESTAMP;",".DATE;");
            UnitPlan guarded=new JdbcSource(invalid).plan(from,to,new SqlEngine()).get(0);
            assertFalse(guarded.diagnostic.isEmpty());
            assertTrue(guarded.edits.isEmpty());
        }
        for (String bad:new String[]{source.replace("123456","1234567"),source.replace("02-29","02-30"),
                source.replace("Types.TIMESTAMP","Types.DATE"),source.replace("parse(text)","now()")}) {
            UnitPlan protectedQuery=new JdbcSource(bad).plan(from,to,new SqlEngine()).get(0);
            assertTrue(protectedQuery.edits.isEmpty());
            assertFalse(protectedQuery.diagnostic.isEmpty());
        }
    }

    @Test public void civilPairsRequireStableSharedGuard() {
        String code="class X {void run(java.sql.Connection c,boolean f,boolean g) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DATETIME2(6)) AS [X]\");"+
                "java.time.LocalDate d=f?java.time.LocalDate.of(2023,1,31):java.time.LocalDate.of(2023,2,28);"+
                "java.time.LocalTime t=!f?java.time.LocalTime.of(23,59):java.time.LocalTime.MIDNIGHT;"+
                "java.time.LocalDateTime stamp=d.atTime(t).plusMinutes(1).withDayOfMonth(31);"+
                "p.setObject(1,stamp,java.sql.Types.TIMESTAMP); p.executeQuery();}}";
        SqlEngine engine=new SqlEngine();
        for (String expr:Arrays.asList("d.atTime(t)","t.atDate(d)","java.time.LocalDateTime.of(d,t)"))
            assertEquals(expr,"",new JdbcSource(code.replace("d.atTime(t)",expr)).plan(from,to,engine).get(0).diagnostic);
        String alias=code.replace("boolean f,boolean g","String key,String other")
                .replace("java.time.LocalDate d=f?","String ref=key; Object copy=ref; java.time.LocalDate d=key!=null?")
                .replace("!f?","java.util.Objects.isNull(copy)?");
        assertEquals("",new JdbcSource(alias).plan(from,to,engine).get(0).diagnostic);
        for (String conflict:Arrays.asList(alias.replace("copy=ref","copy=other"),
                alias.replace("copy=ref","copy=ref; key=other"),alias.replace("copy=ref","copy=ref; ref=other"),
                alias.replace("copy=ref","copy=ref==null?other:ref"),alias.replace("isNull(copy)","nonNull(copy)")))
            assertTrue(new JdbcSource(conflict).plan(from,to,engine).get(0).edits.isEmpty());
        String shifted=code.replace("d.atTime(t)","d.plusDays(1).minusDays(1).atTime(t.plusMinutes(2).minusMinutes(2))");
        String aliased=code.replace("java.time.LocalDateTime stamp=d.atTime(t)",
                "java.time.LocalDate later=d.plusDays(1); java.time.LocalTime earlier=t.minusMinutes(1);"+
                "java.time.LocalDateTime stamp=later.minusDays(1).atTime(earlier.plusMinutes(1))");
        for (String variant:Arrays.asList(shifted,aliased)) {
            assertEquals("",new JdbcSource(variant).plan(from,to,engine).get(0).diagnostic);
            assertTrue(new JdbcSource(variant.replace("!f?","!g?")).plan(from,to,engine).get(0).edits.isEmpty());
        }
        for (String unsafe:Arrays.asList(shifted.replace("minusMinutes(2)","minusMinutes(g?2:3)"),
                code.replace("!f?","!g?"),code.replace("!f?","f?"),
                code.replace("java.time.LocalTime t","f=!f;java.time.LocalTime t")))
            assertFalse(new JdbcSource(unsafe).plan(from,to,engine).get(0).diagnostic.isEmpty());
    }

    @Test public void epochValuesRequireAnExplicitFixedProjectionAndExactJdbcScale() {
        String code="class X {void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DATETIME2(6)) AS [X]\");"+
                "java.time.Instant i=ORIGIN; java.time.LocalDateTime stamp=PROJECT;"+
                "p.setObject(1,stamp,java.sql.Types.TIMESTAMP); p.executeQuery();}}";
        SqlEngine engine=new SqlEngine();
        String utc="java.time.ZoneOffset.UTC";
        String direct="java.time.LocalDateTime.ofInstant(i,"+utc+")";
        String parsed="java.time.Instant.parse(\"2024-03-01T00:15:00.123456Z\")";
        for (String projection:Arrays.asList(direct,"i.atOffset("+utc+").toLocalDateTime()",
                "java.time.OffsetDateTime.ofInstant(i,"+utc+").toLocalDateTime()")) {
            String input=code.replace("PROJECT",projection);
            for (String origin:Arrays.asList(parsed,"java.time.Instant.ofEpochMilli(-1L)",
                    "java.time.Instant.ofEpochSecond(0L,-1000L)","flag?"+parsed+":java.time.Instant.EPOCH",
                    "java.time.OffsetDateTime.parse(\"2024-02-29T19:00:00-05:00\").toInstant()",
                    "java.time.LocalDateTime.of(2024,3,1,0,15).toInstant("+utc+")"))
                assertEquals(origin+" "+projection,"",new JdbcSource(input.replace("ORIGIN",origin)).plan(from,to,engine).get(0).diagnostic);
            for (String bad:Arrays.asList("java.time.Instant.ofEpochSecond(0L,1L)",
                    "java.time.Instant.ofEpochSecond(9223372036854775807L)","java.time.Instant.now()",
                    "java.time.Instant.parse(\"bad\")","flag?"+parsed+":null"))
                assertTrue(new JdbcSource(input.replace("ORIGIN",bad)).plan(from,to,engine).get(0).edits.isEmpty());
        }
        String shifted=code.replace("ORIGIN",parsed).replace("PROJECT",direct+".withDayOfMonth(31)");
        assertEquals("",new JdbcSource(shifted).plan(from,to,engine).get(0).diagnostic);
        for (String unknown:Arrays.asList("java.time.ZoneOffset.ofHours(-1)","java.time.ZoneId.systemDefault()",
                "java.time.ZoneOffset.ofHours(19)","other.ZoneOffset.UTC"))
            assertTrue(new JdbcSource(shifted.replace(utc,unknown)).plan(from,to,engine).get(0).edits.isEmpty());
    }

    @Test public void offsetFlowKeepsInstantAndLocalSemanticsSeparateBeforeJdbcBinding() {
        String code="class X {void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DATETIME2(6)) AS [X]\");"+
                "java.time.LocalDateTime local=java.time.LocalDateTime.of(2024,3,1,0,15,0,123456000);"+
                "java.time.OffsetDateTime z=ORIGIN; java.time.LocalDateTime stamp=z.ADJUST(java.time.ZoneOffset.UTC).toLocalDateTime();"+
                "p.setObject(1,stamp,java.sql.Types.TIMESTAMP); p.executeQuery();}}";
        String parsed="java.time.OffsetDateTime.parse(\"2024-03-01T00:15:00.123456+05:30\")";
        SqlEngine engine=new SqlEngine();
        for (String origin:Arrays.asList(parsed,"local.atOffset(java.time.ZoneOffset.ofHoursMinutes(5,30))",
                "java.time.OffsetDateTime.of(local,java.time.ZoneOffset.of(\"+05:30\"))",
                "flag?"+parsed+":local.atOffset(java.time.ZoneOffset.ofHours(5))")) {
            String source=code.replace("ORIGIN",origin);
            String instant=source.replace("ADJUST","withOffsetSameInstant");
            String day31=instant.replace("toLocalDateTime()","toLocalDateTime().withDayOfMonth(31)");
            for (String valid:Arrays.asList(instant,day31.replace("SameInstant","SameLocal")))
                assertEquals(origin,"",new JdbcSource(valid).plan(from,to,engine).get(0).diagnostic);
            assertTrue(new JdbcSource(day31).plan(from,to,engine).get(0).edits.isEmpty());
        }
        String base=code.replace("ADJUST","withOffsetSameInstant");
        for (String bad:Arrays.asList(parsed.replace("456+","456001+"),parsed.replace("05:30","25:00"),
                "local.atOffset(java.time.ZoneOffset.ofHours(19))","local.atOffset(custom.ZoneOffset.UTC)",
                "local.atOffset(java.time.ZoneOffset.ofHours(1L))",
                "flag?"+parsed+":null"))
            assertTrue(new JdbcSource(base.replace("ORIGIN",bad)).plan(from,to,engine).get(0).edits.isEmpty());
    }

    @Test public void weekdayAdjustmentsPreserveClockAcrossLeapAndMonthBoundaries() {
        String code="class X {void run(java.sql.Connection c) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DATETIME2(6)) AS [X]\");"+
                "java.time.LocalDateTime stamp=java.time.LocalDateTime.of(2024,2,29,23,59,59,123456000);"+
                "java.time.DayOfWeek day=java.time.DayOfWeek.THURSDAY;"+
                "p.setObject(1,stamp.with(java.time.temporal.TemporalAdjusters.METHOD(day)),java.sql.Types.TIMESTAMP);"+
                "p.executeQuery();}}";
        SqlEngine engine=new SqlEngine();
        java.time.LocalDateTime stamp=java.time.LocalDateTime.of(2024,2,29,23,59,59,123456000);
        BindContract input=BindContract.civilTimestamp(stamp);
        Iterator<String> days=Arrays.asList("2024-03-07","2024-02-29","2024-02-22","2024-02-29","2024-02-01","2024-02-29").iterator();
        for (String method:Arrays.asList("next","nextOrSame","previous","previousOrSame","firstInMonth","lastInMonth")) {
            BindContract adjusted=input.calendarBoundary(method,java.time.DayOfWeek.THURSDAY);
            assertEquals(java.time.LocalDate.parse(days.next()).atTime(stamp.toLocalTime()),adjusted.exactCivil().get());
            String source=code.replace("METHOD",method);
            UnitPlan plan=new JdbcSource(source).plan(from,to,engine).get(0);
            assertEquals(method,"",plan.diagnostic);
            assertFalse(plan.edits.isEmpty());
        }
        for (String bad:Arrays.asList(code.replace("123456000","123456001"),code.replace("THURSDAY","INVALID"),
                code.replace("java.time.DayOfWeek","custom.DayOfWeek"),code.replace("METHOD(day)","METHOD(null)")))
            assertTrue(new JdbcSource(bad.replace("METHOD","next")).plan(from,to,engine).get(0).edits.isEmpty());
    }

    @Test public void civilConstructionRetainsDateAndMaximumRequiredFraction() {
        String code="class X {void run(java.sql.Connection c,boolean f) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DATETIME2(6)) AS [X]\");"+
                "java.time.LocalDate d=java.time.LocalDate.of(2024,2,29);"+
                "java.time.LocalTime t=java.time.LocalTime.of(8,9,10,123456000);"+
                "java.time.LocalDateTime stamp=EXPRESSION;"+
                "p.setObject(1,stamp,java.sql.Types.TIMESTAMP); p.executeQuery();}}";
        SqlEngine engine=new SqlEngine();
        for (String expr:Arrays.asList("d.atTime(t)","t.atDate(d)","d.atStartOfDay()","d.atTime(8,9)",
                "java.time.LocalDateTime.of(d,t)","d.atTime(t).toLocalDate().atTime(t)",
                "d.plusYears(1).minusMonths(1).atTime(t.plusHours(19))",
                "d.plusMonths(f?-1:1).atTime(t).withDayOfMonth(31)",
                "t.atDate(d.plusMonths(f?-1:1)).toLocalDate().withDayOfMonth(31).atStartOfDay()",
                "java.time.LocalDateTime.of(d.plusMonths(f?-1:1),t).withDayOfMonth(31)",
                "d.atStartOfDay().minusNanos(1000L)","d.atTime(t).plusDays(f?1:-1).minusSeconds(90)",
                "java.time.YearMonth.from(d).plusMonths(1).atEndOfMonth().atTime(t)",
                "java.time.YearMonth.of(f?2020:2024,java.time.Month.FEBRUARY).atDay(29).atStartOfDay()",
                "java.time.YearMonth.parse(\"2024-02\").minusYears(1).atEndOfMonth().atTime(t)",
                "java.time.LocalDate.ofYearDay(2024,f?60:366).atTime(t)",
                "java.time.LocalDate.ofEpochDay(19000L).atTime(java.time.LocalTime.ofSecondOfDay(86399))",
                "java.time.LocalDateTime.of(2024,java.time.Month.FEBRUARY,29,12,30)",
                "d.atTime(java.time.LocalTime.ofNanoOfDay(86399999999000L))",
                "d.with(java.time.temporal.ChronoField.DAY_OF_YEAR,60).atTime(t)",
                "d.atTime(t.with(java.time.temporal.ChronoField.MILLI_OF_DAY,86399999))",
                "d.atTime(t).with(java.time.temporal.ChronoField.MICRO_OF_SECOND,f?0:999999)",
                "d.atTime(t).with(java.time.temporal.ChronoField.NANO_OF_DAY,86399999999000L)",
                "d.atTime(t).with(java.time.temporal.ChronoField.SECOND_OF_DAY,86399)",
                "d.with(java.time.temporal.TemporalAdjusters.lastDayOfMonth()).atTime(t)",
                "d.atTime(t).with(java.time.temporal.TemporalAdjusters.firstDayOfNextYear())",
                "d.atTime(java.time.LocalTime.MAX).with(t)",
                "d.atTime(t).with(d.plusDays(1))",
                "d.plus(java.time.Period.of(1,-1,2)).atTime(t)",
                "d.minus(java.time.Period.ofWeeks(f?1:2)).atTime(t)",
                "d.atTime(t).plus(java.time.Duration.ofSeconds(1,-1000))",
                "d.atTime(t.minus(java.time.Duration.ofMillis(1)))",
                "d.atTime(t).plusNanos(1).minusNanos(1)",
                "d.withYear(2025).withMonth(3).withDayOfMonth(1).atTime(t.withHour(12))",
                "d.atTime(t).withMinute(59).withSecond(0).withNano(f?0:1000)",
                "d.atTime(t).plus(1,java.time.temporal.ChronoUnit.MICROS).minus(2,java.time.temporal.ChronoUnit.DAYS)",
                "d.atTime(java.time.LocalTime.MAX).truncatedTo(java.time.temporal.ChronoUnit.MICROS)",
                "d.atTime(java.time.LocalTime.MIDNIGHT.minusSeconds(1))"))
            assertEquals(expr,"",new JdbcSource(code.replace("EXPRESSION",expr)).plan(from,to,engine).get(0).diagnostic);
        for (String expr:Arrays.asList("d.atTime(8,9,10,123456001)","d.atTime(24,0)","d.atTime(f?t:null)",
                "d.atTime(t).with(java.time.LocalTime.MAX)",
                "d.atTime(t).with(f?t:null)",
                "d.atTime(t).plus(java.time.Duration.ofNanos(f?1000:1))",
                "d.atTime(t).minus(java.time.Duration.ofDays(Long.MAX_VALUE))",
                "d.plus(java.time.Period.ofWeeks(Integer.MAX_VALUE)).atTime(t)",
                "java.time.YearMonth.of(f?2023:2024,2).atDay(29).atTime(t)",
                "java.time.YearMonth.of(9999,12).atEndOfMonth().atTime(t)",
                "java.time.YearMonth.from(d).atDay(f?20:30).atTime(t)",
                "java.time.YearMonth.parse(\"2024-13\").atEndOfMonth().atTime(t)",
                "java.time.LocalDate.ofYearDay(2023,f?10:366).atTime(t)",
                "d.atTime(java.time.LocalTime.ofSecondOfDay(86400))",
                "d.atTime(java.time.LocalTime.ofNanoOfDay(86399999999999L))",
                "java.time.LocalDate.ofEpochDay(Long.MAX_VALUE).atTime(t)",
                "d.atTime(t).with(java.time.temporal.ChronoField.NANO_OF_DAY,86399999999999L)",
                "d.atTime(t).with(java.time.temporal.ChronoField.MILLI_OF_SECOND,f?999:1000)",
                "d.with(java.time.temporal.ChronoField.SECOND_OF_DAY,10).atTime(t)",
                "d.atTime(java.time.LocalTime.now())","d.atTime(t).plusNanos(f?1000:1)",
                "d.plusYears(9999).atTime(t)","d.atTime(t).minusWeeks(Long.MIN_VALUE)",
                "d.plusMonths(f?-1:0).atTime(t).withDayOfMonth(31)",
                "d.withDayOfMonth(f?28:30).atTime(t)","d.atTime(t).withNano(f?0:1)",
                "d.atTime(t).withHour(24)","d.atTime(t).plus(1,java.time.temporal.ChronoUnit.NANOS)",
                "d.atTime(java.time.LocalTime.MAX)","d.atTime(t).truncatedTo(java.time.temporal.ChronoUnit.MONTHS)")) {
            UnitPlan guarded=new JdbcSource(code.replace("EXPRESSION",expr)).plan(from,to,engine).get(0);
            assertFalse(guarded.diagnostic.isEmpty());
            assertTrue(guarded.edits.isEmpty());
        }
    }

    @Test public void offsetClocksWrapWithoutInventingACalendarDate() {
        String code="class X {void run(java.sql.Connection c) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS TIME(6)) AS [X]\");"+
                "java.time.OffsetTime t=ORIGIN; java.time.LocalTime local=t.withOffsetSameInstant(java.time.ZoneOffset.UTC).toLocalTime();"+
                "p.setObject(1,local,java.sql.Types.TIME); p.executeQuery();}}";
        String shift="java.time.ZoneOffset.ofHoursMinutesSeconds(0,0,30)";
        SqlEngine engine=new SqlEngine();
        for (String value:Arrays.asList("java.time.OffsetTime.parse(\"00:00:01.123456+01:00\")",
                "java.time.LocalTime.of(0,0,1,123456000).atOffset("+shift+")",
                "java.time.OffsetTime.of(java.time.LocalTime.MIDNIGHT,java.time.ZoneOffset.ofTotalSeconds(30))",
                "java.time.OffsetTime.ofInstant(java.time.Instant.ofEpochMilli(-1L),"+shift+")"))
            assertEquals(value,"",new JdbcSource(code.replace("ORIGIN",value)).plan(from,to,engine).get(0).diagnostic);
        for (String value:Arrays.asList("java.time.OffsetTime.parse(\"00:00:01.123456001+01:00\")",
                "java.time.LocalTime.NOON.atOffset("+shift.replace("0,0,30","1,0,-30")+")",
                "java.time.OffsetTime.of(java.time.LocalTime.NOON,java.time.ZoneOffset.ofTotalSeconds(64801))",
                "java.time.OffsetTime.now()"))
            assertTrue(new JdbcSource(code.replace("ORIGIN",value)).plan(from,to,engine).get(0).edits.isEmpty());
    }

    @Test public void clockOnlyBindingsKeepFractionalDigitsAcrossAlternatives() {
        String code="class X {void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS TIME(6)) AS [X]\");"+
                "java.time.LocalTime time=flag?java.time.LocalTime.of(0,0):java.time.LocalTime.parse(\"23:59:59.123456\");"+
                "p.setObject(1,time,java.sql.Types.TIME); p.executeQuery();}}";
        SqlEngine engine=new SqlEngine();
        assertEquals("",new JdbcSource(code).plan(from,to,engine).get(0).diagnostic);
        for (String bad:Arrays.asList(code.replace("123456","123456001"),code.replace("of(0,0)","of(24,0)"),
                code.replace("Types.TIME","Types.TIMESTAMP"),code.replace("TIME(6)","TIME(3)"))) {
            UnitPlan guarded=new JdbcSource(bad).plan(from,to,engine).get(0);
            assertFalse(guarded.diagnostic.isEmpty());
            assertTrue(guarded.edits.isEmpty());
        }
    }

    @Test public void setterFailuresCannotBecomeZeroBindingsOrWideNumericInputs() {
        String source="class X {void run(java.sql.Connection c,boolean flag,int x) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS INT) AS [X]\");"+
                "BODY p.executeQuery();}}";
        SqlEngine engine=new SqlEngine();
        String empty=source.replace("?","1");
        UnitPlan valid=new JdbcSource(empty.replace("BODY","")).plan(from,to,engine).get(0);
        assertEquals("",valid.diagnostic);
        assertEquals(1,valid.edits.size());
        for (String entry:Arrays.asList(source.replace("BODY","p.setInt(1,1/(flag?0:1));"),
                source.replace("BODY","int a=x%0; p.setInt(1,(int)a);"),
                empty.replace("BODY","if(flag)p.setInt(1,1);"),empty.replace("BODY","p.setInt(2,1);"),empty.replace("BODY","p.setInt(1,null);"),
                empty.replace("BODY","p.setInt(1,1); p.executeQuery(); p.clearParameters();"))) {
            UnitPlan plan=new JdbcSource(entry).plan(from,to,engine).get(0);
            assertEquals("BIND_TYPE_AND_NULLABILITY_REQUIRED",plan.diagnostic);
            assertTrue(plan.edits.isEmpty());
        }
    }

    @Test public void mapperBinaryArgumentsKeepOverloadAndLengthEvidence() throws Exception {
        SqlEngine engine=new SqlEngine();
        io.utililabs.jsm.extract.FileExtractors files=new io.utililabs.jsm.extract.FileExtractors(from,to,engine,
                new io.utililabs.jsm.sql.ScriptPlanner(engine));
        String template="package demo; class Caller { void write(org.apache.ibatis.session.SqlSession s) {"+
                "byte[] original=new byte[2]; var copy=java.util.Arrays.copyOf(original,4);"+
                "s.getMapper(Store.class).save(EXPR); }}";
        for (String expression:Arrays.asList("copy","copy.clone()","java.util.Arrays.copyOfRange(original,1,5)",
                "\"😀\".getBytes(java.nio.charset.StandardCharsets.UTF_8)")) {
            List<MapperSymbol> facts=new ArrayList<>();
            files.plan("java",template.replace("EXPR",expression),"java",Collections.emptyList(),null,null,facts::add);
            MapperSymbol argument=facts.stream().filter(f->f.kind==MapperSymbol.Kind.MAPPER_ARGUMENT)
                    .findFirst().orElseThrow(()->new AssertionError(expression));
            assertEquals(expression,"BYTE_ARRAY",argument.javaSignature);
            assertEquals(MapperSymbol.ValueType.BYTE_ARRAY,argument.valueType);
            assertEquals(4,argument.capacity.binaryLengthBound(false).getAsInt());
            assertEquals(4,argument.capacity.binaryLengthBound(true).getAsInt());
        }
    }

    @Test public void integerCoefficientRenderingUsesTheProvedReceiverAndRadix() {
        String code="import java.math.BigInteger; class Reader { void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(TRIM(?) AS VARCHAR(5)) AS [Code]\");"+
                "BigInteger digits=flag?new BigInteger(\"fffff\",16):BigInteger.valueOf(1000000L);"+
                "p.setString(1,EXPR);p.executeQuery(); }}";
        SqlEngine engine=new SqlEngine();
        for (String expr:Arrays.asList("digits.toString(16)","digits.min(BigInteger.valueOf(99999)).toString()",
                "String.valueOf(digits.min(BigInteger.valueOf(99999)))","Integer.toString(digits.divide(BigInteger.TEN.pow(2)).intValueExact())")) {
            String source=code.replace("EXPR",expr);
            UnitPlan plan=new JdbcSource(source).plan(from,to,engine).get(0);
            assertEquals(expr,"",plan.diagnostic);
            assertFalse(plan.edits.isEmpty());
            assertTrue(new JdbcSource(source.replace("VARCHAR(5)","VARCHAR(4)")).plan(from,to,engine).get(0).edits.isEmpty());
        }
        // An unconfirmed text-width profile cannot certify a shorter alternative.
        assertTrue(new JdbcSource(code.replace("1000000L","12345L").replace("EXPR","digits.toString(16)"))
                .plan(from,to,engine).get(0).edits.isEmpty());
        for (String expr:Arrays.asList("digits.toString()","digits.toString(2)","digits.toString(flag?16:2)",
                "Integer.toString(digits.pow(3).intValueExact())","(flag?digits:null).toString()"))
            assertTrue(expr,new JdbcSource(code.replace("EXPR",expr)).plan(from,to,engine).get(0).edits.isEmpty());
    }

    @Test public void unscaledBigIntegerBindingsPreserveJavaScaleAndWidth() {
        String code="import java.math.BigDecimal; import java.math.BigInteger; "+
                "class Reader { void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(TRIM(?) AS VARCHAR(5)) AS [Code]\");"+
                "BigInteger digits=flag?new BigInteger(\"01230\"):BigInteger.valueOf(1240L);"+
                "BigDecimal n=new BigDecimal(digits,2);"+
                "p.setString(1,\" \".concat(EXPR.toPlainString()).trim());p.executeQuery(); }}";
        SqlEngine engine=new SqlEngine();
        for (String expression:Arrays.asList("n","new BigDecimal(n.unscaledValue(),2)",
                "new BigDecimal(digits.add(BigInteger.ONE).subtract(BigInteger.ONE),2)",
                "new BigDecimal(digits.multiply(BigInteger.TEN).divide(BigInteger.TEN),2)",
                "new BigDecimal(digits.divide(digits).add(BigInteger.TEN.pow(3)),2)",
                "new BigDecimal(n.movePointRight(2).toBigIntegerExact(),2)",
                "new BigDecimal(n.toBigInteger().multiply(BigInteger.TEN.pow(2)),2)",
                "new BigDecimal(new BigInteger(\"4ce\",16),2)",
                "new BigDecimal(BigInteger.ONE,3)","new BigDecimal(new BigInteger(\"12345\"))")) {
            String source=code.replace("EXPR",expression);
            UnitPlan plan=new JdbcSource(source).plan(from,to,engine).get(0);
            assertEquals(expression,"",plan.diagnostic);
            assertEquals(1,plan.edits.size());
            UnitPlan narrow=new JdbcSource(source.replace("VARCHAR(5)","VARCHAR(4)")).plan(from,to,engine).get(0);
            assertEquals("TEXT_RETURN_WIDTH_CONTRACT_REQUIRED",narrow.diagnostic);
            assertTrue(narrow.edits.isEmpty());
        }
        for (String expression:Arrays.asList("new BigDecimal(digits,129)",
                "new BigDecimal(digits.divide(flag?BigInteger.ZERO:BigInteger.ONE),2)",
                "new BigDecimal(digits.add(flag?digits:null),2)","new BigDecimal(n.toBigIntegerExact(),2)",
                "new BigDecimal(new BigInteger(\"123\",flag?10:37),2)","new BigDecimal(digits.pow(999999999),2)",
                "new BigDecimal(new BigInteger(\"bad\"),2)","new BigDecimal(flag?digits:null,2)")) {
            UnitPlan plan=new JdbcSource(code.replace("EXPR",expression)).plan(from,to,engine).get(0);
            assertFalse(plan.diagnostic.isEmpty());
            assertTrue(plan.edits.isEmpty());
        }
    }

    @Test public void javaDecimalRenderingPreservesScaleAndNotationBeforeTextBinding() {
        String code="import java.math.BigDecimal; class Reader { void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(TRIM(?) AS VARCHAR(5)) AS [Code]\");"+
                "BigDecimal n=new BigDecimal(\"12.30\"); String s=n.toPlainString();"+
                "p.setString(1,\" \".concat(EXPR).trim());p.executeQuery(); }}";
        SqlEngine engine=new SqlEngine();
        String local=code.replace("BigDecimal n=", "java.math.RoundingMode m=java.math.RoundingMode.HALF_EVEN;"+
                "java.math.MathContext mc=flag?new java.math.MathContext(7,m):java.math.MathContext.DECIMAL32;BigDecimal n=")
                .replace("EXPR","n.round(mc).toPlainString()");
        assertEquals("",new JdbcSource(local).plan(from,to,engine).get(0).diagnostic);
        UnitPlan unknown=new JdbcSource(local.replace("(7,m)","(2,m)")).plan(from,to,engine).get(0);
        assertFalse(unknown.diagnostic.isEmpty());
        assertTrue(unknown.edits.isEmpty());
        String exponent=code.replace("EXPR","BigDecimal.valueOf(1L,7).toString()");
        assertEquals("TEXT_RETURN_WIDTH_CONTRACT_REQUIRED",new JdbcSource(exponent).plan(from,to,engine).get(0).diagnostic);
        UnitPlan exact=new JdbcSource(exponent.replace("VARCHAR(5)","VARCHAR(4)")).plan(from,to,engine).get(0);
        assertEquals("",exact.diagnostic);
        assertEquals(1,exact.edits.size());
        for (String expr:Arrays.asList("s","new BigDecimal(s).toString()","n.toEngineeringString()",
                "n.setScale(2,java.math.RoundingMode.UNNECESSARY).toPlainString()",
                "n.round(java.math.MathContext.DECIMAL32).toPlainString()",
                "n.plus(java.math.MathContext.UNLIMITED).toPlainString()",
                "n.divide(BigDecimal.valueOf(7),new java.math.MathContext(4)).toPlainString()",
                "new BigDecimal(\"12.3049\",new java.math.MathContext(4)).toPlainString()",
                "new BigDecimal(java.math.BigInteger.valueOf(12304),3,new java.math.MathContext(4)).toPlainString()",
                "n.setScale(50).setScale(2).toPlainString()",
                "new BigDecimal(\"1.230E+1\").toPlainString()",
                "BigDecimal.valueOf(12300L).stripTrailingZeros().toPlainString()",
                "n.setScale(flag?1:2,java.math.RoundingMode.DOWN).setScale(2).toPlainString()",
                "BigDecimal.valueOf(1230L,flag?2:3).setScale(2,java.math.RoundingMode.DOWN).add(BigDecimal.TEN).toPlainString()",
                "n.divide(BigDecimal.ONE,2,java.math.RoundingMode.HALF_EVEN).toPlainString()",
                "n.movePointLeft(1).toPlainString()","n.max(BigDecimal.ONE).toPlainString()",
                "BigDecimal.valueOf(1L,10).toString()")) {
            UnitPlan plan=new JdbcSource(code.replace("EXPR",expr)).plan(from,to,engine).get(0);
            assertEquals(expr,"",plan.diagnostic);
            assertEquals(1,plan.edits.size());
            assertEquals("[Code]",plan.edits.get(0).original);
        }
        for (String expr:Arrays.asList("n.setScale(3).toPlainString()","BigDecimal.valueOf(1L,7).toPlainString()",
                "n.round(new java.math.MathContext(2,java.math.RoundingMode.UNNECESSARY)).toPlainString()",
                "n.divide(BigDecimal.ZERO,java.math.MathContext.DECIMAL64).toPlainString()",
                "n.divide(BigDecimal.valueOf(7),java.math.MathContext.DECIMAL64).toPlainString()",
                "n.round(new java.math.MathContext(-1)).toPlainString()",
                "n.setScale(1,java.math.RoundingMode.UNNECESSARY).toPlainString()",
                "n.setScale(flag?2:0,java.math.RoundingMode.UNNECESSARY).toPlainString()",
                "n.divide(BigDecimal.ZERO,2,java.math.RoundingMode.DOWN).toPlainString()",
                "n.movePointLeft(2).toPlainString()",
                "(flag?n:null).toString()","n.divide(BigDecimal.ZERO).toPlainString()")) {
            UnitPlan plan=new JdbcSource(code.replace("EXPR",expr)).plan(from,to,engine).get(0);
            assertFalse(expr,plan.diagnostic.isEmpty());
            assertFalse(plan.diagnostic.endsWith("INTERNAL_FAILURE"));
            assertTrue(plan.edits.isEmpty());
        }
    }

    @Test public void textSettersPreserveRuntimeValuesWithoutInsertingThemIntoSql() {
        String code="class Reader { void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(TRIM(?) AS VARCHAR(5)) AS [Code]\");"+
                "String key=flag?\" 00704 \":\" 00704 \"; p.setString(1,key); p.executeQuery(); }}";
        SqlEngine engine=new SqlEngine();
        UnitPlan changed=new JdbcSource(code).plan(from,to,engine).get(0);
        assertEquals("",changed.diagnostic);
        assertEquals(1,changed.edits.size());
        assertEquals("[Code]",changed.edits.get(0).original);
        assertFalse(changed.edits.get(0).replacement.contains("00704"));
        UnitPlan alternatives=new JdbcSource(code.replace(":\" 00704 \"",":\" 00001 \"")).plan(from,to,engine).get(0);
        assertEquals("",alternatives.diagnostic);
        assertEquals(1,alternatives.edits.size());
        assertEquals("[Code]",alternatives.edits.get(0).original);
        for (String invalid:Arrays.asList(code.replace(" 00704 "," 007004 "),code.replace(":\" 00704 \"",":\" 000001 \""),
                code.replace("setString","setNString"))) {
            UnitPlan blocked=new JdbcSource(invalid).plan(from,to,engine).get(0);
            assertFalse(blocked.diagnostic.isEmpty());
            assertTrue(blocked.edits.isEmpty());
        }
        assertFalse(new com.google.gson.Gson().toJson(BindContract.varchar("fixture-secret")).contains("fixture-secret"));
    }

    @Test public void jdbcLargeChoiceProductsRetainEveryCallerLength() {
        String source="class Reader { void run(java.sql.Connection c,boolean a,boolean b,boolean d,boolean e,boolean f,boolean g) throws Exception {"+
                "String left=(a?\"a\":\"b\")+(b?\"c\":\"d\")+(d?\"e\":\"f\");"+
                "String right=(e?\"g\":\"h\")+(f?\"i\":\"j\")+(g?\"k\":\"l\");"+
                "String key=(left+right);"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(TRIM(?) AS VARCHAR(6)) AS [Code]\");"+
                "p.setString(1,key);p.executeQuery(); }}";
        SqlEngine engine=new SqlEngine();
        UnitPlan safe=new JdbcSource(source).plan(from,to,engine).get(0);
        assertEquals("",safe.diagnostic);
        assertEquals(1,safe.edits.size());
        String extended=source.replace("VARCHAR(6)","VARCHAR(8)").replace("1,key","1,key.concat(\"_\")+7");
        assertEquals("",new JdbcSource(extended).plan(from,to,engine).get(0).diagnostic);
        String projected=source.replace("1,key","1,key.substring(1,4).repeat(2).trim()");
        assertEquals("",new JdbcSource(projected).plan(from,to,engine).get(0).diagnostic);
        assertFalse(new JdbcSource(projected.replace("1,4","1,7")).plan(from,to,engine).get(0).diagnostic.isEmpty());
        UnitPlan wider=new JdbcSource(source.replace("\"l\"","\"long\"")).plan(from,to,engine).get(0);
        assertFalse(wider.diagnostic.isEmpty());
        assertTrue(wider.edits.isEmpty());
    }

    @Test public void civilFormatterPreservesOnlyRequestedFieldsBeforeStringBinding() {
        String template="class Reader {void run(java.sql.Connection c) throws Exception {"+
                "java.time.LocalDateTime v=java.time.LocalDateTime.of(2024,2,1,3,4,5,123456789);"+
                "java.time.format.DateTimeFormatter f=java.time.format.DateTimeFormatter.ofPattern(\"HH:mm\");"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(TRIM(?) AS VARCHAR(5)) AS [Code]\");"+
                "p.setString(1,VALUE);p.executeQuery();}}";
        for (String call:Arrays.asList("v.format(f)","f.format(v)")) {
            String source=template.replace("VALUE",call);
            UnitPlan plan=new JdbcSource(source).plan(from,to,new SqlEngine()).get(0);
            assertFalse(plan.diagnostic,plan.edits.isEmpty());
            String dynamic=source.replace("Connection c)","Connection c,boolean flag)");
            for (String factory:Arrays.asList("java.time.LocalDateTime.of(2024,2,1,flag?3:14,4)",
                    "java.time.LocalDateTime.parse(flag?\"2024-02-01T03:04\":\"2024-02-01T14:09\")",
                    "flag?java.time.LocalDateTime.of(2024,2,1,3,4):java.time.LocalDateTime.of(2024,2,1,14,9)")) {
                String branches=dynamic.replace("java.time.LocalDateTime.of(2024,2,1,3,4,5,123456789)",factory);
                UnitPlan accepted=new JdbcSource(branches).plan(from,to,new SqlEngine()).get(0);
                assertFalse(accepted.diagnostic,accepted.edits.isEmpty());
                assertTrue(new JdbcSource(branches.replace("VARCHAR(5)","VARCHAR(4)"))
                        .plan(from,to,new SqlEngine()).get(0).edits.isEmpty());
            }
            for (String changed:Arrays.asList("HH:mm:ss","ss.SSSSSSSSS","YYYY-ww","MMM dd")) {
                UnitPlan guarded=new JdbcSource(source.replace("HH:mm",changed)).plan(from,to,new SqlEngine()).get(0);
                assertFalse(guarded.diagnostic.isEmpty());
                assertTrue(guarded.edits.isEmpty());
            }
        }
    }

    @Test public void jdbcFormattedStringsKeepPaddingAndJavaNullRendering() {
        String template="class Reader { void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "String part=flag?\"A\":\"B\"; String missing=null;"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(TRIM(?) AS VARCHAR(5)) AS [Code]\");"+
                "p.setString(1,VALUE);p.executeQuery(); }}";
        SqlEngine engine=new SqlEngine();
        for (String value:Arrays.asList("String.format(java.util.Locale.ROOT,\"%s%04d\",\"A\",7)",
                "String.format(java.util.Locale.ROOT,\"%05.2f\",new java.math.BigDecimal(\"3.125\"))",
                "String.format(java.util.Locale.ROOT,\"%,d\",1234)",
                "String.format(java.util.Locale.US,\"%+05d\",17)",
                "String.format(java.util.Locale.ROOT,\"%2$s%1$04d\",7,\"A\")",
                "String.format(java.util.Locale.ROOT,\"%1$02d%<03d\",7)",
                "String.format(java.util.Locale.ROOT,\"%2$s%04d\",7,\"A\")",
                "String.format(java.util.Locale.ROOT,\"%05x\",(short)-1)",
                "String.format(java.util.Locale.ROOT,\"%05o\",(byte)-1)",
                "String.format(java.util.Locale.ROOT,\"%05X\",(byte)-1)",
                "String.format(java.util.Locale.ROOT,\"%.0E\",new java.math.BigDecimal(\"0.125\"))",
                "String.format(java.util.Locale.US,\"%5.3s\",\"abcdef\")",
                "String.format(java.util.Locale.US,\"%s%%\",missing)","String.join(\"-\",\"01\",\"02\")",
                "\"1..23\".replace(\"..\",\"00\")","\"0\".repeat(4)+\"1\"")) {
            UnitPlan plan=new JdbcSource(template.replace("VALUE",value)).plan(from,to,engine).get(0);
            assertEquals(value,"",plan.diagnostic);
            assertEquals(1,plan.edits.size());
            assertEquals("[Code]",plan.edits.get(0).original);
        }
        for (String value:Arrays.asList("String.format(java.util.Locale.ROOT,\"%s%05d\",part,7)",
                "String.format(java.util.Locale.US,\"%.2f\",new java.math.BigDecimal(\"99.999\"))",
                "String.format(java.util.Locale.US,\"%.999f\",new java.math.BigDecimal(\"1\"))",
                "String.format(java.util.Locale.US,\"%03s\",\"abc\")",
                "String.format(java.util.Locale.ROOT,\"%05x\",-1)",
                "String.format(java.util.Locale.ROOT,\"%05o\",(short)-1)",
                "String.format(java.util.Locale.ROOT,\"%<d\",7)",
                "String.format(java.util.Locale.ROOT,\"%999999999$d\",7)",
                "String.format(java.util.Locale.ROOT,\"%2$d\",7)",
                "String.format(java.util.Locale.ROOT,\"%999999999d\",7)","String.format(\"%04d\",7)",
                "String.join(\"-\",part,missing)","\"0\".repeat(2147483647)","\"1\".replace(\"1\",missing)")) {
            UnitPlan rejected=new JdbcSource(template.replace("VALUE",value)).plan(from,to,engine).get(0);
            assertFalse(value,rejected.diagnostic.isEmpty());
            assertTrue(rejected.edits.isEmpty());
        }
    }

    @Test public void formattedBindingsRetainEachMaskAndOneChoicePerArgument() {
        String source="class Reader { void run(java.sql.Connection c,boolean flag,boolean style) throws Exception {"+
                "String part=flag?\"A\":\"B\"; String mask=style?\"%1$s%<s%<s%<s%<s%<s\":\"%1$sAAAAA\";"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(TRIM(?) AS VARCHAR(6)) AS [Code]\");"+
                "p.setString(1,String.format(java.util.Locale.ROOT,mask,part));p.executeQuery(); }}";
        SqlEngine engine=new SqlEngine();
        UnitPlan result=new JdbcSource(source).plan(from,to,engine).get(0);
        assertEquals("",result.diagnostic);
        assertEquals(1,result.edits.size());
        assertEquals("[Code]",result.edits.get(0).original);
        for (String mask:Arrays.asList("%1$sAAAAAA","%2$s","%<s","%1$d")) {
            UnitPlan bad=new JdbcSource(source.replace("%1$sAAAAA",mask)).plan(from,to,engine).get(0);
            assertFalse(mask,bad.diagnostic.isEmpty());
            assertTrue(bad.edits.isEmpty());
        }
    }

    @Test public void staticRenderingDoesNotUseShadowedJavaNames() {
        String template="class Reader { void run(java.sql.Connection c) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(TRIM(?) AS VARCHAR(2)) AS [Code]\");"+
                "p.setString(1,Integer.toString(17));p.executeQuery(); }}";
        SqlEngine engine=new SqlEngine();
        for (String src:Arrays.asList("import other.Integer; "+template,"import static other.Util.Integer; "+template,
                template.replace("class Reader {","class Reader { Helper Integer;"),
                template.replace("class Reader {","class Reader { static class Integer {}"),
                template.replace("Connection c","Connection c,Helper Integer"),
                template.replace("Integer.toString","java.lang.Integer.toString").replace("Connection c","Connection c,Helper java"))) {
            UnitPlan blocked=new JdbcSource(src).plan(from,to,engine).get(0);
            assertFalse(blocked.diagnostic.isEmpty());
            assertTrue(blocked.edits.isEmpty());
        }
    }

    @Test public void jdbcTextTracksPromotionConcatenationAndEmptyBranches() {
        String template="class Reader { void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "int n=1; String key=EXPR; "+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(TRIM(?) AS VARCHAR(2)) AS [Code]\");"+
                "p.setString(1,key); p.executeQuery(); }}";
        SqlEngine engine=new SqlEngine();
        for (String expr:Arrays.asList("n+2+\"0\"","\"0\"+(n+2)","String.valueOf(n+12)",
                "java.lang.Long.toString(19L)","Integer.toString(n+10)")) {
            UnitPlan result=new JdbcSource(template.replace("EXPR",expr)).plan(from,to,engine).get(0);
            assertEquals(expr,"",result.diagnostic);
            assertEquals("[Code]",result.edits.get(0).original);
        }
        for (String expr:Arrays.asList("\"0\"+n+2","String.valueOf(100)","Integer.toString(1L)","Long.toString(1/0)")) {
            UnitPlan result=new JdbcSource(template.replace("EXPR",expr)).plan(from,to,engine).get(0);
            assertFalse(expr,result.diagnostic.isEmpty());
            assertTrue(result.edits.isEmpty());
        }
        String code=template.replace("EXPR","flag?\" \".trim():\"7\".substring(1)")
                .replace("TRIM(?) AS VARCHAR(2)) AS [Code]","CHAR_LENGTH(?) AS DECIMAL(2,0)) AS code");
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0");
        assertEquals("",new JdbcSource(code).plan(mysql,to,engine).get(0).diagnostic);
        UnitPlan conflict=new JdbcSource(code).plan(mysql,new DialectProfile(Dialect.ORACLE,"19c"),engine).get(0);
        assertEquals("CHARACTER_EMPTY_NULL_CONFLICT",conflict.diagnostic);
        assertTrue(conflict.edits.isEmpty());
    }

    @Test public void characterFlowPreservesSharedStringInputsAndRejectsAmbiguousBranches() {
        String code="class Reader { void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "String part=flag?\" 007 \":\" 007X\"; String base=part.trim().substring(0,3); "+
                "String key=base.concat(\"0\") + base.substring(2); "+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(TRIM(?) AS VARCHAR(5)) AS [Code]\");"+
                "p.setString(1,key); p.executeQuery(); }}";
        SqlEngine engine=new SqlEngine();
        UnitPlan changed=new JdbcSource(code).plan(from,to,engine).get(0);
        assertEquals("",changed.diagnostic);
        assertEquals(1,changed.edits.size());
        assertEquals("[Code]",changed.edits.get(0).original);
        // The unconditional assignment dominates both reads. Only "00202" reaches setString.
        String overwritten=code.replace("String key=","base=\"002\"; String key=");
        UnitPlan replacement=new JdbcSource(overwritten).plan(from,to,engine).get(0);
        assertEquals("",replacement.diagnostic);
        assertEquals(1,replacement.edits.size());
        assertEquals("[Code]",replacement.edits.get(0).original);
        UnitPlan conditional=new JdbcSource(overwritten.replace("base=\"002\"","if(flag)base=\"002\""))
                .plan(from,to,engine).get(0);
        assertEquals("",conditional.diagnostic);
        assertEquals(1,conditional.edits.size());
        int scenario=0;
        // Two distinct reachable values are safe when BOTH retain the same
        // contract. A narrower receiver must still fail on either path.
        String choices=code.replace("007X","008X");
        UnitPlan valid=new JdbcSource(choices).plan(from,to,engine).get(0);
        assertEquals("",valid.diagnostic);
        assertEquals(1,valid.edits.size());
        assertEquals("[Code]",valid.edits.get(0).original);
        for (String invalid:Arrays.asList(choices.replace("VARCHAR(5)","VARCHAR(4)"),code.replace("007X","0"),
                overwritten.replace("base=\"002\"","if(flag)base=\"0029\""),
                overwritten.replace("base=\"002\"","base=\"0029\""),code.replace("concat(\"0\")","concat(null)"),
                code.replace("substring(2)","substring(4)"))) {
            UnitPlan blocked=new JdbcSource(invalid).plan(from,to,engine).get(0);
            assertFalse("Character flow scenario "+(++scenario),blocked.diagnostic.isEmpty());
            assertTrue(blocked.edits.isEmpty());
        }
    }

    @Test public void nullGuardsAreLocalToTheCheckedReferenceAndArm() {
        String template="class Reader { void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DECIMAL(5,2)) AS [X]\");"+
                "BODY p.executeQuery(); }}";
        String amount=template.replace("BODY","java.math.BigDecimal n=flag?null:new java.math.BigDecimal(\"-1.20\");"+
                "p.setBigDecimal(1,n==null?new java.math.BigDecimal(\"0.00\"):n.abs());");
        String text=template.replace("CAST(? AS DECIMAL(5,2)","CAST(TRIM(?) AS VARCHAR(3)")
                .replace("BODY","String s=flag?null:\" 007 \";p.setString(1,null!=s?s.trim():\"000\");");
        SqlEngine engine=new SqlEngine();
        for (String source:Arrays.asList(amount,text)) {
            UnitPlan plan=new JdbcSource(source).plan(from,to,engine).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(1,plan.edits.size());
        }
        for (String source:Arrays.asList(amount.replace("n==null","n!=null"),text.replace("null!=s","null==s"),
                text.replace("null!=s","flag"),text.replace("007","1007"))) {
            UnitPlan plan=new JdbcSource(source).plan(from,to,engine).get(0);
            assertFalse(plan.diagnostic.isEmpty());
            assertTrue(plan.edits.isEmpty());
        }
    }

    @Test public void nullableAssignmentsRequireAGuardAfterTheLastJoin() {
        String method="class T {void run(java.sql.Connection c,int key) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DECIMAL(5,2)) AS [X]\");"+
                "java.math.BigDecimal n=new java.math.BigDecimal(\"1.20\"); WRITE "+
                "p.setBigDecimal(1,n.abs());p.executeQuery();}}";
        SqlEngine engine=new SqlEngine();
        for (String write:Arrays.asList("if(key==0)n=null;","switch(key){case 1:n=null;break;}",
                "try{if(key==1)throw new IllegalArgumentException();}catch(IllegalArgumentException e){n=null;}")) {
            String guard="if(n==null)return;";
            UnitPlan safe=new JdbcSource(method.replace("WRITE",write+guard)).plan(from,to,engine).get(0);
            assertEquals(write,"",safe.diagnostic);
            UnitPlan stale=new JdbcSource(method.replace("WRITE",guard+write)).plan(from,to,engine).get(0);
            assertFalse(write,stale.diagnostic.isEmpty());
            assertTrue(stale.edits.isEmpty());
        }
    }

    @Test public void compoundNullGuardsOnlyNarrowDominatedUses() {
        String template="class Reader { void run(java.sql.Connection c,boolean flag,boolean skip) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DECIMAL(5,2)) AS [X]\");"+
                "java.math.BigDecimal n=flag?null:new java.math.BigDecimal(\"-1.20\");"+
                "p.setBigDecimal(1,TEST?n.abs():new java.math.BigDecimal(\"0.00\"));p.executeQuery(); }}";
        SqlEngine engine=new SqlEngine();
        String guarded=template.replace("p.setBigDecimal","if (n==null || skip) return; p.setBigDecimal")
                .replace("TEST?n.abs():new java.math.BigDecimal(\"0.00\")","n.abs()");
        assertEquals("",new JdbcSource(guarded).plan(from,to,engine).get(0).diagnostic);
        assertTrue(new JdbcSource(guarded.replace("|| skip","&& skip")).plan(from,to,engine).get(0).edits.isEmpty());
        for (String condition:Arrays.asList("!(n==null)","n!=null && !skip","!(skip || n==null)",
                "(n!=null && skip) || (n!=null && !skip)")) {
            UnitPlan plan=new JdbcSource(template.replace("TEST",condition)).plan(from,to,engine).get(0);
            assertEquals(condition,"",plan.diagnostic);
            assertEquals(1,plan.edits.size());
        }
        for (String condition:Arrays.asList("n!=null || skip","!(skip && n==null)","n==null && !skip")) {
            UnitPlan plan=new JdbcSource(template.replace("TEST",condition)).plan(from,to,engine).get(0);
            assertFalse(condition,plan.diagnostic.isEmpty());
            assertTrue(plan.edits.isEmpty());
        }
    }

    @Test public void joinedTextFallsBackToCompleteDomainBeforeLengthBinding() {
        String source="class Reader { void run(java.sql.Connection c,int n) throws Exception {"+
                "String missing=null;String s=String.join(\"-\",CHOICES,String.valueOf(missing));"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DECIMAL(1,0)) AS [X]\");"+
                "p.setInt(1,s.length()-11);p.executeQuery(); }}";
        List<String> choices=new ArrayList<>();
        for (int i=0;i<8;i++) choices.add("(n=="+i+"?\"a\":\"b\")");
        source=source.replace("CHOICES",String.join(",",choices));
        SqlEngine engine=new SqlEngine();
        // Eight characters, eight separators, and the four characters of "null".
        assertEquals("",new JdbcSource(source).plan(from,to,engine).get(0).diagnostic);
        for (String other:Arrays.asList(source.replace("\"-\"","\"--\""),source.replace("n==7?\"a\"","n==7?\"aa\""),
                source.replace("String.valueOf(missing)","String.valueOf(null)")))
            assertFalse(new JdbcSource(other).plan(from,to,engine).get(0).diagnostic.isEmpty());
    }

    @Test public void guardedStringCapacityStaysLocalAfterAlternativeLimit() {
        String source="class Reader { void run(java.sql.Connection c,int n) throws Exception {"+
                "String s=CHOICE; java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DECIMAL(1,0)) AS [X]\");"+
                "if (s!=null) {p.setInt(1,s.length());p.executeQuery();} }}";
        List<String> choices=new ArrayList<>();
        for (int i=0;i<8;i++) choices.add("(n=="+i+"?\"a\":\"b\")");
        String expression="n<0?null:"+String.join("+",choices);
        source=source.replace("CHOICE",expression);
        SqlEngine engine=new SqlEngine();
        assertEquals("",new JdbcSource(source).plan(from,to,engine).get(0).diagnostic);
        assertFalse(new JdbcSource(source.replace("s!=null","s==null")).plan(from,to,engine).get(0).diagnostic.isEmpty());
    }

    @Test public void jdbcLengthBindsUseJavaUnitsBeforeSqlConversion() {
        String source="class Reader { void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "String s=flag?\"가 \":\"😀😀😀😀 \";"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DECIMAL(1,0)) AS [X]\");"+
                "p.setInt(1,s.length()); p.executeQuery(); }}";
        SqlEngine engine=new SqlEngine();
        UnitPlan plan=new JdbcSource(source).plan(from,to,engine).get(0);
        assertEquals("",plan.diagnostic);
        assertEquals(1,plan.edits.size());
        String points=source.replace("😀😀😀😀 ","😀😀😀😀😀").replace("s.length()","s.codePointCount(0,s.length())");
        assertEquals("",new JdbcSource(points).plan(from,to,engine).get(0).diagnostic);
        String encoded=source.replace("😀😀😀😀 ","한한한").replace("p.setInt(1,s.length());",
                "byte[] bytes=s.getBytes(java.nio.charset.StandardCharsets.UTF_8); p.setInt(1,bytes.length);");
        assertEquals("",new JdbcSource(encoded).plan(from,to,engine).get(0).diagnostic);
        assertFalse(new JdbcSource(encoded.replace("한한한","한한한 ")).plan(from,to,engine).get(0).diagnostic.isEmpty());
        for (String changed:Arrays.asList(source.replace("😀😀😀😀 ","😀😀😀😀😀"),
                source.replace("\"가 \"","null"),source.replace("s.length()","s.length()+1"))) {
            UnitPlan blocked=new JdbcSource(changed).plan(from,to,engine).get(0);
            assertTrue(blocked.edits.isEmpty());
            assertFalse(blocked.diagnostic.isEmpty());
        }
    }

    @Test public void scalarAssignmentsPreserveAllBranchDomains() {
        String template="class Reader { void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DECIMAL(3,0)) AS [X]\");"+
                "BODY p.executeQuery(); }}";
        String number=template.replace("BODY","int n; if(flag)n=7;else{n=499;} int sum=n+(n); p.setInt(1,sum);");
        String decimal=template.replace("3,0","5,2").replace("BODY","java.math.BigDecimal n; "+
                "if(flag)n=new java.math.BigDecimal(\"1.20\");else n=new java.math.BigDecimal(\"999.99\");"+
                "java.math.BigDecimal copy=n; p.setBigDecimal(1,flag?copy:n);");
        String text=template.replace("DECIMAL(3,0)","VARCHAR(3)").replace("CAST(?","CAST(TRIM(?)")
                .replace("BODY","String s; if(flag){s=\" 007\";}else s=\"007 \"; String key; key=(s).trim(); p.setString(1,key);");
        String nested=number.replace("boolean flag","boolean flag,boolean second")
                .replace("else{n=499;}","else if(second){n=499;}else n=0;");
        String partial=nested.replace("int n;","int n=123;").replace("else n=0;","");
        String early=nested.replace("else n=0;","else return;");
        String guarded=nested.replace("int sum=n+(n); p.setInt(1,sum);",
                "if(second){ p.setInt(1,n); } else { p.setInt(1,n); }");
        SqlEngine engine=new SqlEngine();
        for (String source:Arrays.asList(number,decimal,text,nested,partial,early,guarded)) {
            UnitPlan plan=new JdbcSource(source).plan(from,to,engine).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(1,plan.edits.size());
        }
        for (String source:Arrays.asList(guarded.replace("499","1000"),nested.replace("499","500"),partial.replace("123","500"),
                nested.replace("n=0","n=500"),nested.replace("else n=0;",""),number.replace("499","500"),number.replace("int sum","n++; int sum"),
                decimal.replace("1.20","1.2"),text.replace("007 ","1234 "),text.replace("key=(s)","key=\"x\"; key=(s)"))) {
            UnitPlan plan=new JdbcSource(source).plan(from,to,engine).get(0);
            assertFalse(plan.diagnostic.isEmpty());
            assertTrue(plan.edits.isEmpty());
        }
    }

    @Test public void caughtAssignmentsJoinOnlyAtNormalJdbcContinuation() {
        String method="class T { void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DECIMAL(3,0)) AS [X]\");"+
                "int n=1500; try {if(flag) throw new IllegalArgumentException(); else n=7;}"+
                "catch(IllegalArgumentException ex){HANDLER} p.setInt(1,n); p.executeQuery(); }}";
        SqlEngine engine=new SqlEngine();
        for (String source:Arrays.asList(method.replace("HANDLER","n=999;"),method.replace("HANDLER","return;"),
                method.replace("HANDLER","").replace("1500","1"),method.replace("HANDLER","n=23;")
                        .replace(" p.setInt"," catch(ArithmeticException e){n=4;} p.setInt"))) {
            UnitPlan plan=new JdbcSource(source).plan(from,to,engine).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(1,plan.edits.size());
        }
        for (String source:Arrays.asList(method.replace("HANDLER",""),method.replace("HANDLER","n=1000;"),
                method.replace("HANDLER","n=unknown();"),method.replace("HANDLER","n=9;")
                        .replace(" p.setInt"," finally {n=1000;} p.setInt"))) {
            UnitPlan plan=new JdbcSource(source).plan(from,to,engine).get(0);
            assertFalse(plan.diagnostic.isEmpty());
            assertTrue(plan.edits.isEmpty());
        }
    }

    @Test public void switchAssignmentsKeepOnlyDefinitionsReachingJdbc() {
        String method="class Reader { void run(java.sql.Connection c,int mode) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DECIMAL(3,0)) AS [X]\");"+
                "int n=1200; switch(mode){BODY} p.setInt(1,n); p.executeQuery(); }}";
        String classic=method.replace("BODY","case 1: case 2: n=7;break; case 3:return; default:n=999;");
        String arrow=method.replace("BODY","case 1,2 -> n=1; case 3 -> {return;} default -> {n=999;}");
        String inherited=method.replace("BODY","case 1:n=7;break;").replace("1200","999");
        SqlEngine engine=new SqlEngine();
        for (String source:Arrays.asList(classic,arrow,inherited)) {
            UnitPlan plan=new JdbcSource(source).plan(from,to,engine).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(1,plan.edits.size());
        }
        for (String source:Arrays.asList(arrow.replace("999","1000"),classic.replace("999","1000"),
                inherited.replace("999","1000"),classic.replace("break;",""),classic.replace("return;","break;"))) {
            UnitPlan plan=new JdbcSource(source).plan(from,to,engine).get(0);
            assertFalse(plan.diagnostic.isEmpty());
            assertTrue(plan.edits.isEmpty());
        }
    }

    @Test public void branchDomainsReachJdbcConsumers() throws Exception {
        String java="class Reader { void run(java.sql.Connection c,boolean flag) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\"SELECT CAST(? AS DECIMAL(3,0)) AS [X]\");"+
                "int base=flag?-10:90; int amount=base*10+9; p.setInt(1,amount); p.executeQuery(); }}";
        String decimal=java.replace("3,0","5,2").replace("p.setInt(1,amount)",
                "p.setBigDecimal(1,flag?new java.math.BigDecimal(\"3.14\"):new java.math.BigDecimal(\"999.99\"))");
        for (String code:Arrays.asList(java,decimal,java.replace("base*10+9","(byte)(base*10+9)"))) {
            UnitPlan plan=new JdbcSource(code).plan(from,to,new SqlEngine()).get(0);
            assertEquals("",plan.diagnostic);
            assertEquals(1,plan.edits.size());
        }
        for (String bad:Arrays.asList(java.replace("-10","-101"),java.replace(":90",":100"),
                java.replace(":90",":2147483647"),decimal.replace("3.14","3.1"),decimal.replace("999.99","1000.00"))) {
            UnitPlan plan=new JdbcSource(bad).plan(from,to,new SqlEngine()).get(0);
            assertFalse(plan.diagnostic.isEmpty());
            assertTrue(plan.edits.isEmpty());
        }
    }

    @Test public void javaBindEvidencePreservesJpaPositionsAndMapperMarkers() throws Exception {
        String java="import jakarta.persistence.EntityManager; import jakarta.persistence.Query; class Consumer { "+
                "Object run(EntityManager em, int id) { Query q=em.createNativeQuery(\"SELECT CAST(? AS INT) AS [OrderId]\"); "+
                "q.setParameter(1,id); return q.getSingleResult(); }}";
        UnitPlan jpa=new JdbcSource(java).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",jpa.diagnostic);
        assertEquals(1,jpa.edits.size());
        assertEquals("[OrderId]",jpa.edits.get(0).range.in(java));
        assertEquals("\\\"OrderId\\\"",jpa.edits.get(0).replacement);
        assertEquals("BIND_SQL_CAST_CONTEXT_REQUIRED",new JdbcSource(java.replace("CAST(? AS INT)","?"))
                .plan(from,to,new SqlEngine()).get(0).diagnostic);
        assertEquals("JPA_PARAMETER_PROFILE_REQUIRED",new JdbcSource(java.replace("CAST(? AS INT)","CAST(?1 AS INT)"))
                .plan(from,to,new SqlEngine()).get(0).diagnostic);
        assertEquals("BIND_TYPE_AND_NULLABILITY_REQUIRED",new JdbcSource(java.replace("q.setParameter(1","q.setParameter(2"))
                .plan(from,to,new SqlEngine()).get(0).diagnostic);

        String marker="#{item, jdbcType=INTEGER, typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String sql="SELECT CAST("+marker+" AS INT) AS [X]";
        String mapper="import org.apache.ibatis.annotations.Select; interface Mapper { @Select(\""+sql+"\") int read(int item); }";
        UnitPlan mapped=new JdbcSource(mapper).plan(from,to,new SqlEngine()).get(0);
        assertEquals("",mapped.diagnostic);
        assertEquals(1,mapped.edits.size());
        assertEquals("[X]",mapped.edits.get(0).range.in(mapper));
        BoundSql generated=new XMLLanguageDriver().createSqlSource(new Configuration(),sql.replace("[X]","\"X\""),Map.class)
                .getBoundSql(Collections.singletonMap("item",7));
        assertEquals("SELECT CAST(? AS INT) AS \"X\"",generated.getSql());
        assertEquals("item",generated.getParameterMappings().get(0).getProperty());
        assertEquals(IntegerTypeHandler.class,generated.getParameterMappings().get(0).getTypeHandler().getClass());
    }

    @Test public void explicitDatabaseIdsPreserveMapperSelection() throws Exception {
        String marker="#{value, jdbcType=INTEGER, typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String xml="<?xml version='1.0' encoding='UTF-8'?>\r\n"+
                "<!DOCTYPE mapper PUBLIC '-//mybatis.org//DTD Mapper 3.0//EN' 'https://mybatis.org/dtd/mybatis-3-mapper.dtd'>\r\n"+
                "<mapper namespace='fixture.Query'><select id='one' databaseId = 'read-sql' resultType='int'>\r\n"+
                "SELECT CAST("+marker+" AS INT) AS [Ref] /* ERP-27 */\r\n</select></mapper>";
        MapperXml parsed=new MapperXml(xml);
        MapperXml.Fragments fragments=new MapperXml.Fragments();
        fragments.add(parsed);
        MapperXml.Inputs approvals=new MapperXml.Inputs() {
            @Override public boolean conflicts(String statement,String property,MapperSymbol.ValueType expected) { return false; }
            @Override public MapperXml.DatabaseIds databaseIds(String statement) {
                return statement.equals("fixture.Query.one")?new MapperXml.DatabaseIds("read-sql","read-pg"):null;
            }
        };
        UnitPlan plan=parsed.plan(from,to,new SqlEngine(),ignored->{},fragments,approvals).get(0);
        assertEquals(plan.diagnostic,"",plan.diagnostic);
        assertEquals(2,plan.edits.size());
        StringBuilder updated=new StringBuilder(xml);
        for (int i=plan.edits.size()-1;i>=0;i--) {
            TextEdit edit=plan.edits.get(i);
            updated.replace(edit.range.start,edit.range.end,edit.replacement);
        }
        String target=updated.toString();
        assertEquals(xml.replace("'read-sql'","'read-pg'").replace("[Ref]","\"Ref\""),target);
        Configuration original=mapperConfiguration(xml,"read-sql"),candidate=mapperConfiguration(target,"read-pg");
        assertFalse(mapperConfiguration(target,"read-sql").hasStatement("fixture.Query.one"));
        Map<String,Integer> parameter=Collections.singletonMap("value",7);
        BoundSql left=original.getMappedStatement("fixture.Query.one").getBoundSql(parameter);
        BoundSql right=candidate.getMappedStatement("fixture.Query.one").getBoundSql(parameter);
        assertEquals(left.getSql().replace("[Ref]","\"Ref\""),right.getSql());
        assertEquals(left.getParameterMappings().get(0).getProperty(),right.getParameterMappings().get(0).getProperty());
        assertEquals(left.getParameterMappings().get(0).getTypeHandler().getClass(),right.getParameterMappings().get(0).getTypeHandler().getClass());
        Path input=Files.write(files.getRoot().toPath().resolve("route.xml"),xml.getBytes(StandardCharsets.UTF_8));
        MigrationRequest.Builder request=MigrationRequest.builder().source(input).from("sqlserver").to("postgresql");
        try (JsmSession session=Jsm.open()) {
            assertEquals("DATABASE_ID_SELECTION_REQUIRED",session.convert(request.build()).getDiagnostics().get(0).code);
            MigrationResult selected=session.convert(request.mapperDatabaseIds("fixture.Query.one","read-sql","read-pg").build());
            assertEquals(0,selected.exitCode());
            assertEquals("mapper.database-id",selected.getPlan().get(0).ranges.get(0).rule);
            Path duplicate=Files.write(files.getRoot().toPath().resolve("duplicate.xml"),target.getBytes(StandardCharsets.UTF_8));
            MigrationResult conflict=session.convert(request.sources(Arrays.asList(input,duplicate)).build());
            assertTrue(conflict.exitCode()!=0);
            assertTrue(conflict.getPlan().stream().allMatch(entry->entry.changes==0));
        }
        assertEquals(xml,new String(Files.readAllBytes(input),StandardCharsets.UTF_8));
    }

    @Test public void mapperDatabaseIdBranchesAreIndependentlySelected() throws Exception {
        String xml="<?xml version='1.0' encoding='UTF-8'?>\r\n"+
                "<!DOCTYPE mapper PUBLIC '-//mybatis.org//DTD Mapper 3.0//EN' 'https://mybatis.org/dtd/mybatis-3-mapper.dtd'>\r\n"+
                "<mapper namespace='fixture.Choice'><select id='one' resultType='int'>SELECT\r\n"+
                "<choose><when test=\"_databaseId == 'sql-prod'\"> CAST(7 AS INT) AS [Ref] </when>\r\n"+
                "<when test=\"_databaseId == 'other'\"> CAST(9 AS INT) AS [Unchanged] </when>\r\n"+
                "<otherwise> CAST(8 AS INT) AS [Fallback] </otherwise></choose></select></mapper>";
        MapperXml.Inputs selection=new MapperXml.Inputs() {
            @Override public boolean conflicts(String statement,String property,MapperSymbol.ValueType expected) { return false; }
            @Override public MapperXml.DatabaseIds databaseIds(String statement) {
                return statement.equals("fixture.Choice.one")?new MapperXml.DatabaseIds("sql-prod","pg-prod"):null;
            }
        };
        MapperXml original=new MapperXml(xml);
        MapperXml.Fragments fragments=new MapperXml.Fragments();
        fragments.add(original);
        UnitPlan plan=original.plan(from,to,new SqlEngine(),ignored->{},fragments,selection).get(0);
        assertEquals(plan.diagnostic,"",plan.diagnostic);
        assertEquals(2,plan.edits.size());
        StringBuilder patched=new StringBuilder(xml);
        for (int i=plan.edits.size()-1;i>=0;i--) {
            TextEdit edit=plan.edits.get(i);
            patched.replace(edit.range.start,edit.range.end,edit.replacement);
        }
        String target=patched.toString();
        assertEquals(xml.replace("sql-prod","pg-prod").replace("[Ref]","\"Ref\""),target);
        String id="fixture.Choice.one";
        BoundSql before=mapperConfiguration(xml,"sql-prod").getMappedStatement(id).getBoundSql(null);
        BoundSql after=mapperConfiguration(target,"pg-prod").getMappedStatement(id).getBoundSql(null);
        assertEquals(before.getSql().replace("[Ref]","\"Ref\""),after.getSql());
        assertTrue(mapperConfiguration(target,"other").getMappedStatement(id).getBoundSql(null).getSql().contains("[Unchanged]"));
        MapperXml conflict=new MapperXml(xml.replace("'other'","'pg-prod'"));
        assertEquals("DATABASE_ID_BRANCH_CONFLICT",conflict.plan(from,to,new SqlEngine(),
                ignored->{},fragments,selection).get(0).diagnostic);

        String shared=xml.substring(0,xml.indexOf("<mapper"))+"<mapper namespace='fixture.Choice'><sql id='f'>"+
                "<choose><when test=\"_databaseId == 'sql-prod'\"> CAST(7 AS INT) AS n </when>"+
                "<otherwise> CAST(8 AS INT) AS n </otherwise></choose></sql>"+
                "<select id='one'>SELECT <include refid='f'/></select></mapper>";
        MapperXml referencing=new MapperXml(shared);
        MapperXml.Fragments sharedCatalog=new MapperXml.Fragments();
        sharedCatalog.add(referencing);
        List<UnitPlan> units=referencing.plan(from,to,new SqlEngine(),ignored->{},sharedCatalog,selection);
        StringBuilder migrated=new StringBuilder(shared);
        int edits=0;
        for (UnitPlan unit:units) {
            assertEquals("",unit.diagnostic);
            for (TextEdit edit:unit.edits) {
                migrated.replace(edit.range.start,edit.range.end,edit.replacement);
                edits++;
            }
        }
        assertEquals(1,edits);
        assertEquals(shared.replace("sql-prod","pg-prod"),migrated.toString());
        String statement="fixture.Choice.one";
        assertEquals(mapperConfiguration(shared,"sql-prod").getMappedStatement(statement).getBoundSql(null).getSql(),
                mapperConfiguration(migrated.toString(),"pg-prod").getMappedStatement(statement).getBoundSql(null).getSql());
    }

    @Test public void mapperVariantsKeepInactiveDeclarationsAndReferenceScopes() throws Exception {
        String start="<?xml version='1.0' encoding='UTF-8'?>\r\n"+
                "<!DOCTYPE mapper PUBLIC '-//mybatis.org//DTD Mapper 3.0//EN' 'https://mybatis.org/dtd/mybatis-3-mapper.dtd'>\r\n"+
                "<mapper namespace='fixture.Variant'>";
        String fallback="<select id='one' resultType='int'>SELECT CAST(9 AS INT) AS [Fallback]</select>";
        String vendor="<select id='one' resultType='int' databaseId='sql-prod'>SELECT CAST(7 AS INT) AS [Ref]</select>";
        String alternate="<select id='one' resultType='int' databaseId='other'>SELECT <include refid='optional.Fragment'/></select>";
        String xml=start+fallback+vendor+alternate+"</mapper>";
        String target=start+fallback+vendor.replace("sql-prod","pg-prod").replace("[Ref]","\"Ref\"")+alternate+"</mapper>";
        String id="fixture.Variant.one";
        assertTrue(mapperConfiguration(xml,"sql-prod").getMappedStatement(id).getBoundSql(null).getSql().contains("[Ref]"));
        assertTrue(mapperConfiguration(target,"pg-prod").getMappedStatement(id).getBoundSql(null).getSql().contains("\"Ref\""));
        assertTrue(mapperConfiguration(target,"default").getMappedStatement(id).getBoundSql(null).getSql().contains("[Fallback]"));
        Path input=Files.write(files.getRoot().toPath().resolve("variants.xml"),xml.getBytes(StandardCharsets.UTF_8));
        MigrationRequest.Builder request=MigrationRequest.builder().source(input).from("sqlserver").to("postgresql")
                .mapperDatabaseIds(id,"sql-prod","pg-prod");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request.build());
            assertEquals(result.getDiagnostics().toString(),0,result.exitCode());
            assertEquals(2,result.getPlan().stream().filter(entry->entry.status.equals("INACTIVE_VENDOR")).count());
            assertEquals(2,result.getPlan().stream().filter(entry->entry.status.equals("READY_STATIC")).findFirst().get().changes);
            assertTrue(result.getReferences().isEmpty());
            Path first=Files.write(files.getRoot().toPath().resolve("fallback.xml"),(start+fallback+"</mapper>").getBytes(StandardCharsets.UTF_8));
            Path second=Files.write(files.getRoot().toPath().resolve("vendor.xml"),(start+vendor+"</mapper>").getBytes(StandardCharsets.UTF_8));
            MigrationResult split=session.convert(request.sources(Arrays.asList(first,second)).build());
            assertTrue(split.exitCode()!=0);
            assertTrue(split.getPlan().stream().allMatch(entry->entry.changes==0));
        }
    }

    @Test public void multipleGeneratedKeysFollowColumnNamesBeforeParameterBinding() throws Exception {
        String xml="<!DOCTYPE mapper PUBLIC '-//mybatis.org//DTD Mapper 3.0//EN' 'https://mybatis.org/dtd/mybatis-3-mapper.dtd'>"+
                "<mapper namespace='fixture.Keys'><insert id='add' parameterType='map'>"+
                "<selectKey keyProperty='id,revision' keyColumn='Key,Rev' resultType='map' order='BEFORE'>"+
                "SELECT CAST(12 AS BIGINT) AS [Rev], CAST(7 AS INT) AS [Key]</selectKey>"+
                "INSERT INTO [t](n) VALUES (CAST(#{id, jdbcType=INTEGER, typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT))"+
                "</insert></mapper>";
        SqlEngine engine=new SqlEngine(plainWriteCatalog(from,"Microsoft SQL Server","16.0"),
                plainWriteCatalog(to,"PostgreSQL","16.0"));
        UnitPlan plan=new MapperXml(xml).plan(from,to,engine).get(0);
        assertEquals("",plan.diagnostic);
        StringBuilder patched=new StringBuilder(xml);
        for (int i=plan.edits.size()-1;i>=0;i--) {
            TextEdit edit=plan.edits.get(i);
            patched.replace(edit.range.start,edit.range.end,edit.replacement);
        }
        for (String document:new String[]{xml,patched.toString()}) {
            org.apache.ibatis.mapping.MappedStatement key=mapperConfiguration(document,null)
                    .getMappedStatement("fixture.Keys.add!selectKey");
            assertArrayEquals(new String[]{"id","revision"},key.getKeyProperties());
            assertArrayEquals(new String[]{"Key","Rev"},key.getKeyColumns());
        }
        String nested=xml.replace("id,revision","row.id,row.revision").replace("#{id,","#{row.id,");
        UnitPlan named=new MapperXml(nested).plan(from,to,engine).get(0);
        assertEquals("",named.diagnostic);
        assertArrayEquals(new String[]{"row.id","row.revision"},mapperConfiguration(nested,null)
                .getMappedStatement("fixture.Keys.add!selectKey").getKeyProperties());
        for (String paths:new String[]{"row,row.id","row.id,row","row.id,row.id"}) {
            UnitPlan blocked=new MapperXml(nested.replace("row.id,row.revision",paths)).plan(from,to,engine).get(0);
            assertEquals("MAPPER_OUTPUT_PATH_CONFLICT",blocked.diagnostic);
            assertTrue(blocked.edits.isEmpty());
        }
        for (String invalid:new String[]{"Rev,Key","Key,Key","Key","Key,Missing"}) {
            UnitPlan blocked=new MapperXml(xml.replace("Key,Rev",invalid)).plan(from,to,engine).get(0);
            assertEquals(invalid,"SELECT_KEY_RETURN_CONTRACT_REQUIRED",blocked.diagnostic);
            assertTrue(blocked.edits.isEmpty());
        }
    }

    @Test public void beforeKeyFollowsOnlySharedDtoPathsAcrossAllCallers() throws Exception {
        String xml="<mapper namespace='fixture.Keys'><insert id='add'>"+
                "<selectKey keyProperty='bill.id' keyColumn='Key' resultType='int' order='BEFORE'>"+
                "SELECT CAST(7 AS INT) AS [Key]</selectKey>"+
                "INSERT INTO [t](n) VALUES (CAST(#{param1.id,jdbcType=INTEGER,"+
                "typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT))</insert></mapper>";
        SqlEngine engine=new SqlEngine(plainWriteCatalog(from,"Microsoft SQL Server","16.0"),
                plainWriteCatalog(to,"PostgreSQL","16.0"));
        for (boolean direct:Arrays.asList(false,true)) {
            MapperXml.Inputs callers=new MapperXml.Inputs() {
                @Override public boolean conflicts(String statement,String property,MapperSymbol.ValueType expected) {
                    return property.equals("param1.id");
                }
                @Override public Set<Map<String,String>> outputAliases(String statement) {
                    Set<Map<String,String>> routes=new HashSet<>();
                    routes.add(Collections.singletonMap("param1","bill"));
                    if (direct) routes.add(Collections.emptyMap());
                    return routes;
                }
            };
            UnitPlan unit=new MapperXml(xml).plan(from,to,engine,s->{},new MapperXml.Fragments(),callers).get(0);
            assertEquals(direct?"MAPPER_OUTPUT_PATH_CONFLICT":"",unit.diagnostic);
            if (direct) assertTrue(unit.edits.isEmpty());
        }
    }

    @Test public void capturedNullGuardsNarrowOnlyMatchingKeyInputs() throws Exception {
        String marker=",jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String xml="<!DOCTYPE mapper PUBLIC '-//mybatis.org//DTD Mapper 3.0//EN' 'https://mybatis.org/dtd/mybatis-3-mapper.dtd'>"+
                "<mapper namespace='fixture.Keys'><insert id='add' parameterType='map'>"+
                "<selectKey keyProperty='id' keyColumn='Key' resultType='int' order='BEFORE'>"+
                "<bind name='saved' value='amount'/><bind name='copied' value='saved'/>"+
                "SELECT CAST(<choose><when test='saved != null'>#{copied"+marker+
                "</when><otherwise>7</otherwise></choose> AS INT) AS [Key]</selectKey>"+
                "INSERT INTO [t](n) VALUES (CAST(#{id"+marker+" AS INT))</insert></mapper>";
        SqlEngine engine=new SqlEngine(plainWriteCatalog(from,"Microsoft SQL Server","16.0"),
                plainWriteCatalog(to,"PostgreSQL","16.0"));
        MapperXml.Inputs inputs=new MapperXml.Inputs() {
            @Override public boolean conflicts(String statement,String property,MapperSymbol.ValueType expected) { return false; }
            @Override public BindContract inputCapacity(boolean legacy,String statement,String property,java.sql.JDBCType type) {
                return property.equals("amount")?BindContract.integer(type,java.math.BigDecimal.ONE)
                        .union(BindContract.sqlNull(type)):null;
            }
        };
        for (String variant:Arrays.asList(xml,xml.replace("#{copied","#{amount"),xml.replace("!= null","== null"))) {
            MapperXml mapper=new MapperXml(variant);
            MapperXml.Fragments fragments=new MapperXml.Fragments();
            fragments.add(mapper);
            UnitPlan plan=mapper.plan(from,to,engine,ignored->{},fragments,inputs).get(0);
            if (variant.equals(xml)) assertEquals("",plan.diagnostic);
            else {
                assertFalse(plan.diagnostic.isEmpty());
                assertTrue(plan.edits.isEmpty());
            }
        }
    }

    @Test public void bindAliasLimitIncludesNestedUseAndKeepsIndependentMapper() throws Exception {
        String root=String.join("",Collections.nCopies(510,"x"));
        String start="<mapper namespace='m'><select id='a'><bind name='p' value='"+root+"'/>SELECT "+
                "CAST(#{p.";
        String end=",jdbcType=INTEGER} AS INT) AS [n]</select><select id='b'>SELECT CAST(7 AS INT) AS [n]</select></mapper>";
        String invalid=start+"ab"+end;
        List<UnitPlan> plans=new MapperXml(invalid).plan(from,to,new SqlEngine());
        assertEquals("MYBATIS_OGNL_BIND_SCOPE_REQUIRED",plans.get(0).diagnostic);
        assertEquals(invalid.indexOf("#{"),plans.get(0).offset);
        assertTrue(plans.get(0).edits.isEmpty());
        assertEquals("",plans.get(1).diagnostic);
        assertFalse(plans.get(1).edits.isEmpty());
        UnitPlan limit=new MapperXml(start+"a"+end).plan(from,to,new SqlEngine()).get(0);
        assertNotEquals("MYBATIS_OGNL_BIND_SCOPE_REQUIRED",limit.diagnostic);
    }

    @Test public void failedGroupRegistrationProtectsOnlyThatSharedComponent() throws Exception {
        MapperXml.Fragments catalog=new MapperXml.Fragments();
        SqlEngine engine=new SqlEngine();
        Map<String,MapperXml> files=new LinkedHashMap<>();
        for (String id:Arrays.asList("first","second")) {
            files.put(id+".xml",new MapperXml("<mapper namespace='"+id+"'>"+
                    "<sql id='value'>CAST(1 AS INT) AS [n]</sql>"+
                    "<select id='local'>SELECT <include refid='value'/></select></mapper>"));
            files.put(id+"Reader.xml",new MapperXml("<mapper namespace='"+id+"Reader'>"+
                    "<select id='read'>SELECT <include refid='"+id+".value'/></select></mapper>"));
        }
        files.forEach((name,file)->{ catalog.add(name,file); catalog.writable(name,file); });
        Map<String,List<UnitPlan>> plans=new LinkedHashMap<>();
        for (Map.Entry<String,MapperXml> file:files.entrySet())
            plans.put(file.getKey(),file.getValue().plan(from,to,engine,ignored->{},catalog));
        catalog.finish(paths->{
            if (paths.contains("first.xml")) throw new IllegalStateException("private detail");
        });
        UnitPlan failed=plans.get("first.xml").get(0);
        assertEquals("MAPPER_INTERNAL_FAILURE",failed.diagnostic);
        assertFalse(failed.subject.contains("private detail"));
        for (UnitPlan unit:Arrays.asList(failed,plans.get("first.xml").get(1),plans.get("firstReader.xml").get(0))) {
            assertFalse(unit.diagnostic.isEmpty());
            assertTrue(unit.edits.isEmpty());
        }
        assertEquals(1,plans.get("second.xml").get(0).edits.size());
        assertEquals("",plans.get("second.xml").get(1).diagnostic);
        assertEquals("",plans.get("secondReader.xml").get(0).diagnostic);
    }

    @Test public void mapperFragmentOwnershipCannotBeReassignedByRegistration() throws Exception {
        for (String xml:Arrays.asList("<mapper namespace='q'><sql id='part'>SELECT 1</sql></mapper>",
                "<sqlMap namespace='q'><select id='one'>SELECT 1</select></sqlMap>")) {
            MapperXml original=new MapperXml(xml),copy=new MapperXml(new String(xml));
            MapperXml.Fragments fragments=new MapperXml.Fragments();
            fragments.add("one.xml",original);
            fragments.writable("one.xml",original);
            fragments.writable("one.xml",original);
            assertThrows(IllegalArgumentException.class,()->fragments.writable("two.xml",original));
            assertThrows(IllegalArgumentException.class,()->fragments.add("one.xml",copy));
            assertThrows(IllegalArgumentException.class,()->fragments.writable("one.xml",copy));
            assertThrows(IllegalArgumentException.class,()->fragments.add(null,original));
            assertThrows(IllegalArgumentException.class,()->fragments.writable("",original));
            fragments.writable("one.xml",original);
        }
    }

    @Test public void legacySharedSqlNeedsEveryQualifiedAndLocalReader() throws Exception {
        for (boolean readOnly:Arrays.asList(false,true)) {
            MapperXml owner=new MapperXml("<sqlMap namespace='common'><sql id='total'>CAST(7 AS INT) AS [n]</sql>"+
                    "<select id='local' resultClass='int'>SELECT <include refid='total'/></select></sqlMap>");
            MapperXml reader=new MapperXml("<sqlMap namespace='sales'><select id='one' resultClass='int'>"+
                    "SELECT <include refid='common.total'/></select></sqlMap>");
            MapperXml.Fragments fragments=new MapperXml.Fragments();
            fragments.add("owner.xml",owner);
            fragments.add("reader.xml",reader);
            fragments.writable("owner.xml",owner);
            if (!readOnly) fragments.writable("reader.xml",reader);
            SqlEngine engine=new SqlEngine();
            List<UnitPlan> declarations=owner.plan(from,to,engine,ignored->{},fragments);
            List<UnitPlan> calls=reader.plan(from,to,engine,ignored->{},fragments);
            List<Integer> groups=new ArrayList<>();
            fragments.finish(paths->groups.add(paths.size()));
            assertEquals(readOnly?Collections.emptyList():Collections.singletonList(2),groups);
            assertEquals(readOnly?0:1,declarations.get(0).edits.size());
            assertTrue(calls.get(0).edits.isEmpty());
            if (!readOnly) {
                assertEquals("[n]",declarations.get(0).edits.get(0).original);
                assertEquals("",declarations.get(1).diagnostic);
                assertEquals("",calls.get(0).diagnostic);
            }
        }
    }

    @Test public void crossFileVendorVotesRequireTheSameTargetAndProtectEachConsumer() throws Exception {
        for (boolean conflict:Arrays.asList(false,true)) {
            MapperXml.Inputs routing=new MapperXml.Inputs() {
                @Override public boolean conflicts(String s,String p,MapperSymbol.ValueType type) { return false; }
                @Override public MapperXml.DatabaseIds databaseIds(String s) {
                    return new MapperXml.DatabaseIds("src",conflict && s.endsWith(".two")?"alt":"dst");
                }
            };
            MapperXml owner=new MapperXml("<mapper namespace='shared'><sql id='bits'><choose>\r\n"+
                    "<when test=\"_databaseId == 'src'\">CAST(7 AS INT)</when>"+
                    "<otherwise>CAST(9 AS INT)</otherwise></choose></sql></mapper>");
            MapperXml reader=new MapperXml("<mapper namespace='fixture.Test'>"+
                    "<select id='one'>SELECT <include refid='shared.bits'/> AS [n]</select>"+
                    "<select id='two'>SELECT <include refid='shared.bits'/> AS [m]</select></mapper>");
            MapperXml.Fragments fragments=new MapperXml.Fragments();
            fragments.add("owner.xml",owner);
            fragments.add("reader.xml",reader);
            fragments.writable("owner.xml",owner);
            fragments.writable("reader.xml",reader);
            SqlEngine engine=new SqlEngine();
            List<UnitPlan> calls=reader.plan(from,to,engine,ignored->{},fragments,routing);
            List<UnitPlan> definitions=owner.plan(from,to,engine,ignored->{},fragments,routing);
            List<Integer> groups=new ArrayList<>();
            fragments.finish(paths->groups.add(paths.size()));
            assertEquals(conflict?Collections.emptyList():Collections.singletonList(2),groups);
            for (UnitPlan plan:Arrays.asList(definitions.get(0),calls.get(0),calls.get(1))) {
                assertEquals(conflict?"SHARED_FRAGMENT_REFERENCES_REQUIRED":"",plan.diagnostic);
                assertEquals(conflict?0:1,plan.edits.size());
            }
            if (!conflict) assertEquals("src",definitions.get(0).edits.get(0).original);
        }
    }

    @Test public void crossFileVendorPredicateReportsItsOwnerAndNeverPatchesCallerOffsets() throws Exception {
        MapperXml.Inputs routing=new MapperXml.Inputs() {
            @Override public boolean conflicts(String s,String p,MapperSymbol.ValueType type) { return false; }
            @Override public MapperXml.DatabaseIds databaseIds(String s) { return new MapperXml.DatabaseIds("src","dst"); }
        };
        MapperXml consumer=new MapperXml("<mapper namespace='fixture.Test'><select id='one'>SELECT "+
                "<include refid='shared.bits'/> AS [n]</select></mapper>");
        for (String vendor:Arrays.asList("src","other")) {
            MapperXml owner=new MapperXml("<mapper namespace='shared'><sql id='bits'><choose>\r\n"+
                    "<when test=\"_databaseId == '"+vendor+"'\">CAST(7 AS INT)</when>"+
                    "<otherwise>CAST(9 AS INT)</otherwise></choose></sql></mapper>");
            MapperXml.Fragments fragments=new MapperXml.Fragments();
            fragments.add("owner.xml",owner);
            fragments.add("consumer.xml",consumer);
            UnitPlan result=consumer.plan(from,to,new SqlEngine(),ignored->{},fragments,routing).get(0);
            if ("src".equals(vendor)) {
                assertEquals("SHARED_FRAGMENT_REFERENCES_REQUIRED",result.diagnostic);
                assertTrue(result.edits.isEmpty());
                assertEquals("owner.xml:2:1",result.fragmentLocation);
            } else {
                assertEquals("",result.diagnostic);
                assertEquals(1,result.edits.size());
                assertEquals("[n]",result.edits.get(0).original);
            }
        }
    }

    @Test public void sharedVendorPredicateRequiresEveryConsumerToAgree() throws Exception {
        String xml="<!DOCTYPE mapper PUBLIC '-//mybatis.org//DTD Mapper 3.0//EN' 'https://mybatis.org/dtd/mybatis-3-mapper.dtd'>"+
                "<mapper namespace='fixture.Test'><sql id='shared'><choose><when test=\"_databaseId.equals('src')\">"+
                "CAST(7 AS INT)</when><otherwise>CAST(9 AS INT)</otherwise></choose></sql>"+
                "<sql id='outer'><include refid='shared'/></sql>"+
                "<select id='one' resultType='int'>SELECT <include refid='outer'/> AS n</select>"+
                "<select id='two' resultType='int'>SELECT <include refid='shared'/> AS n</select>"+
                "<select id='other' resultType='int'>SELECT CAST(1 AS INT) AS [k]</select></mapper>";
        for (boolean conflict:new boolean[]{false,true}) {
            MapperXml.Inputs routing=new MapperXml.Inputs() {
                @Override public boolean conflicts(String s,String p,MapperSymbol.ValueType type) { return false; }
                @Override public MapperXml.DatabaseIds databaseIds(String s) {
                    return new MapperXml.DatabaseIds("src",conflict && s.endsWith(".two")?"alt":"dst");
                }
            };
            MapperXml parsed=new MapperXml(xml);
            MapperXml.Fragments catalog=new MapperXml.Fragments();
            catalog.add(parsed);
            List<UnitPlan> units=parsed.plan(from,to,new SqlEngine(),ignored->{},catalog,routing);
            assertEquals("",units.get(4).diagnostic);
            assertFalse(units.get(4).edits.isEmpty());
            if (conflict) {
                for (UnitPlan unit:units.subList(0,4)) {
                    assertFalse(unit.id,unit.diagnostic.isEmpty());
                    assertTrue(unit.edits.isEmpty());
                }
                continue;
            }
            for (UnitPlan unit:units) assertEquals(unit.id,"",unit.diagnostic);
            assertEquals(1,units.get(0).edits.size());
            TextEdit change=units.get(0).edits.get(0);
            assertEquals(xml.indexOf("src"),change.range.start);
            assertEquals("dst",change.replacement);
            String updated=xml.replace("'src'","'dst'");
            for (String id:Arrays.asList("fixture.Test.one","fixture.Test.two"))
                assertEquals(mapperConfiguration(xml,"src").getMappedStatement(id).getBoundSql(null).getSql(),
                        mapperConfiguration(updated,"dst").getMappedStatement(id).getBoundSql(null).getSql());
        }
    }

    @Test public void vendorEqualsOnlyChangesVerifiedStringLiterals() throws Exception {
        MapperXml.Inputs routing=new MapperXml.Inputs() {
            @Override public boolean conflicts(String s,String p,MapperSymbol.ValueType type) { return false; }
            @Override public MapperXml.DatabaseIds databaseIds(String s) { return new MapperXml.DatabaseIds("src","dst"); }
        };
        String start="<!DOCTYPE mapper PUBLIC '-//mybatis.org//DTD Mapper 3.0//EN' 'https://mybatis.org/dtd/mybatis-3-mapper.dtd'>"+
                "<mapper namespace='fixture.Test'><select id='one' resultType='int'>SELECT "+
                "<choose><when test=\"";
        String end="\">CAST(7 AS INT)</when><otherwise>CAST(9 AS INT)</otherwise></choose> AS n</select></mapper>";
        List<String> approved=Arrays.asList("_databaseId.equals('src')","'src'.equals(_databaseId)",
                "_databaseId.equals('src') and !('other'.equals(_databaseId))",
                "_databaseId != null and !'other'.equals(_databaseId) and _databaseId.equals('src')",
                "null neq _databaseId and !_databaseId.equals('other') and 'src' eq _databaseId");
        List<String> tests=new ArrayList<>(approved);
        tests.addAll(Arrays.asList("_databaseId.equals('dst')","_databaseId.equals(user.value)",
                "_databaseId.equals('s')","_databaseId.startsWith('src')",
                "!_databaseId == 'other'","null.equals(_databaseId)","null ne _databaseId"));
        for (String test:tests) {
            String input=start+test+end;
            MapperXml parsed=new MapperXml(input);
            MapperXml.Fragments catalog=new MapperXml.Fragments();
            catalog.add(parsed);
            UnitPlan plan=parsed.plan(from,to,new SqlEngine(),ignored->{},catalog,routing).get(0);
            if (!approved.contains(test)) {
                assertFalse(test,plan.diagnostic.isEmpty());
                assertTrue(plan.edits.isEmpty());
                continue;
            }
            assertEquals(test,"",plan.diagnostic);
            String expected=start+test.replace("'src'","'dst'")+end;
            StringBuilder output=new StringBuilder(input);
            for (int i=plan.edits.size()-1;i>=0;i--) {
                TextEdit edit=plan.edits.get(i);
                output.replace(edit.range.start,edit.range.end,edit.replacement);
            }
            assertEquals(expected,output.toString());
            String id="fixture.Test.one";
            String sql=mapperConfiguration(input,"src").getMappedStatement(id).getBoundSql(null).getSql();
            assertTrue(sql.contains("CAST(7"));
            assertEquals(sql,mapperConfiguration(expected,"dst").getMappedStatement(id).getBoundSql(null).getSql());
        }
    }

    @Test public void vendorKeyRoutingPreservesInactiveKeysAndRejectsTargetCollision() throws Exception {
        String key="<selectKey keyProperty='id' keyColumn='Key' resultType='int' order='BEFORE'>"+
                "SELECT CAST(7 AS INT) AS [Key]</selectKey>";
        String vendor=key.replace("<selectKey ","<selectKey databaseId='src' ");
        String fallback=key.replace("CAST(7","CAST(9");
        String xml="<!DOCTYPE mapper PUBLIC '-//mybatis.org//DTD Mapper 3.0//EN' 'https://mybatis.org/dtd/mybatis-3-mapper.dtd'>"+
                "<mapper namespace='fixture.Keys'><insert id='add' parameterType='map'>"+fallback+vendor+
                "INSERT INTO [t](n) VALUES (CAST(#{id, jdbcType=INTEGER, typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT))"+
                "</insert></mapper>";
        SqlEngine engine=new SqlEngine(plainWriteCatalog(from,"Microsoft SQL Server","16.0"),
                plainWriteCatalog(to,"PostgreSQL","16.0"));
        MapperXml.Inputs routing=new MapperXml.Inputs() {
            @Override public boolean conflicts(String statement,String property,MapperSymbol.ValueType expected) { return false; }
            @Override public MapperXml.DatabaseIds databaseIds(String statement) { return new MapperXml.DatabaseIds("src","dst"); }
        };
        for (String document:new String[]{xml,xml.replace(vendor,vendor.replace("'src'","'dst'")),xml.replace(vendor,vendor+vendor)}) {
            MapperXml parsed=new MapperXml(document);
            MapperXml.Fragments fragments=new MapperXml.Fragments();
            fragments.add(parsed);
            UnitPlan plan=parsed.plan(from,to,engine,ignored->{},fragments,routing).get(0);
            if (!document.equals(xml)) {
                assertEquals(document.contains("'dst'")?"DATABASE_ID_BRANCH_CONFLICT":"SELECT_KEY_SELECTION_REQUIRED",plan.diagnostic);
                assertTrue(plan.edits.isEmpty());
                continue;
            }
            assertEquals(plan.diagnostic,"",plan.diagnostic);
            StringBuilder output=new StringBuilder(xml);
            for (int i=plan.edits.size()-1;i>=0;i--) {
                TextEdit edit=plan.edits.get(i);
                output.replace(edit.range.start,edit.range.end,edit.replacement);
            }
            String expected=vendor.replace("'src'","'dst'").replace("[Key]","\"Key\"");
            assertEquals(xml.replace(vendor,expected).replace("[t]","\"t\""),output.toString());
            String id="fixture.Keys.add!selectKey";
            String before=mapperConfiguration(xml,"src").getMappedStatement(id).getBoundSql(null).getSql();
            assertTrue(before.contains("CAST(7"));
            assertEquals(before.replace("[Key]","\"Key\""),
                    mapperConfiguration(output.toString(),"dst").getMappedStatement(id).getBoundSql(null).getSql());
        }
        String branch="<choose><when test=\"_databaseId == 'src'\">7</when><otherwise>8</otherwise></choose>";
        String selected=vendor.replace("CAST(7","CAST("+branch);
        String routed=xml.replace(vendor,selected);
        MapperXml mapper=new MapperXml(routed);
        MapperXml.Fragments fragments=new MapperXml.Fragments();
        fragments.add(mapper);
        UnitPlan path=mapper.plan(from,to,engine,ignored->{},fragments,routing).get(0);
        assertEquals("",path.diagnostic);
        StringBuilder revised=new StringBuilder(routed);
        for (int i=path.edits.size()-1;i>=0;i--) {
            TextEdit edit=path.edits.get(i);
            revised.replace(edit.range.start,edit.range.end,edit.replacement);
        }
        assertTrue(revised.toString().contains("_databaseId == 'dst'"));
        assertTrue(revised.toString().contains(fallback));
        String mappedId="fixture.Keys.add!selectKey";
        String keySql=mapperConfiguration(routed,"src").getMappedStatement(mappedId).getBoundSql(null).getSql();
        assertEquals(keySql.replace("[Key]","\"Key\""),
                mapperConfiguration(revised.toString(),"dst").getMappedStatement(mappedId).getBoundSql(null).getSql());
        String compound="'src' eq _databaseId and !(_databaseId != 'src') or _databaseId == 'other'";
        String combined=routed.replace("_databaseId == 'src'",compound);
        for (String probe:Arrays.asList(compound,compound.replace("other","dst"),
                compound+" or user.enabled",compound+" or _databaseIdeq 'src'")) {
            String input=combined.replace(compound,probe);
            MapperXml candidate=new MapperXml(input);
            MapperXml.Fragments catalog=new MapperXml.Fragments();
            catalog.add(candidate);
            UnitPlan unit=candidate.plan(from,to,engine,ignored->{},catalog,routing).get(0);
            if (!probe.equals(compound)) {
                assertFalse(unit.diagnostic.isEmpty());
                assertTrue(unit.edits.isEmpty());
                continue;
            }
            assertEquals("",unit.diagnostic);
            StringBuilder output=new StringBuilder(input);
            for (int i=unit.edits.size()-1;i>=0;i--) {
                TextEdit change=unit.edits.get(i);
                output.replace(change.range.start,change.range.end,change.replacement);
            }
            assertTrue(output.toString().contains(compound.replace("'src'","'dst'")));
            String before=mapperConfiguration(input,"src").getMappedStatement(mappedId).getBoundSql(null).getSql();
            assertEquals(before.replace("[Key]","\"Key\""),
                    mapperConfiguration(output.toString(),"dst").getMappedStatement(mappedId).getBoundSql(null).getSql());
        }
    }

    @Test public void selectKeyAndMutationAreVerifiedTogether() throws Exception {
        String marker="#{id, jdbcType=INTEGER, typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String xml="<?xml version='1.0' encoding='UTF-8'?>\r\n"+
                "<!DOCTYPE mapper PUBLIC '-//mybatis.org//DTD Mapper 3.0//EN' 'https://mybatis.org/dtd/mybatis-3-mapper.dtd'>\r\n"+
                "<mapper namespace='fixture.Keys'><insert id='add' parameterType='map'>\r\n"+
                "<selectKey keyProperty='id' keyColumn='Key' resultType='int' order='BEFORE'>"+
                "SELECT CAST(7 AS INT) AS [Key]</selectKey>\r\n"+
                "INSERT INTO [t](n) VALUES (CAST("+marker+" AS INT))\r\n</insert></mapper>";
        SqlEngine engine=new SqlEngine(plainWriteCatalog(from,"Microsoft SQL Server","16.0"),
                plainWriteCatalog(to,"PostgreSQL","16.0"));
        UnitPlan plan=new MapperXml(xml).plan(from,to,engine).get(0);
        assertEquals(plan.diagnostic,"",plan.diagnostic);
        assertEquals(2,plan.sqlUnits);
        assertEquals(2,plan.edits.size());
        StringBuilder patched=new StringBuilder(xml);
        for (int i=plan.edits.size()-1;i>=0;i--) {
            TextEdit edit=plan.edits.get(i);
            patched.replace(edit.range.start,edit.range.end,edit.replacement);
        }
        assertEquals(xml.replace("[Key]","\"Key\"").replace("[t]","\"t\""),patched.toString());
        Configuration before=mapperConfiguration(xml,null),after=mapperConfiguration(patched.toString(),null);
        assertTrue(after.getMappedStatement("fixture.Keys.add").getKeyGenerator() instanceof
                org.apache.ibatis.executor.keygen.SelectKeyGenerator);
        assertEquals(before.getMappedStatement("fixture.Keys.add!selectKey").getBoundSql(null).getSql().replace("[Key]","\"Key\""),
                after.getMappedStatement("fixture.Keys.add!selectKey").getBoundSql(null).getSql());
        Map<String,Integer> params=Collections.singletonMap("id",7);
        assertEquals(before.getMappedStatement("fixture.Keys.add").getBoundSql(params).getSql().replace("[t]","\"t\""),
                after.getMappedStatement("fixture.Keys.add").getBoundSql(params).getSql());
        String dynamic=xml.replace("SELECT CAST(7 AS INT) AS [Key]",
                "SELECT CAST(<choose><when test='flag'>7</when><otherwise>9</otherwise></choose> AS INT) AS [Key]");
        UnitPlan dynamicPlan=new MapperXml(dynamic).plan(from,to,engine).get(0);
        assertEquals("",dynamicPlan.diagnostic);
        assertEquals(2,dynamicPlan.sqlUnits);
        assertEquals(3,dynamicPlan.mapperPaths);
        assertTrue(dynamicPlan.features.containsAll(Arrays.asList(
                SqlPlan.Feature.DML,SqlPlan.Feature.QUERY,SqlPlan.Feature.CAST)));
        assertEquals(2,dynamicPlan.edits.size());
        StringBuilder migrated=new StringBuilder(dynamic);
        for (int i=dynamicPlan.edits.size()-1;i>=0;i--) {
            TextEdit edit=dynamicPlan.edits.get(i);
            migrated.replace(edit.range.start,edit.range.end,edit.replacement);
        }
        Configuration originalKeys=mapperConfiguration(dynamic,null),targetKeys=mapperConfiguration(migrated.toString(),null);
        for (boolean flag:new boolean[]{true,false}) {
            Map<String,Boolean> branch=Collections.singletonMap("flag",flag);
            String previous=originalKeys.getMappedStatement("fixture.Keys.add!selectKey").getBoundSql(branch).getSql();
            String actual=targetKeys.getMappedStatement("fixture.Keys.add!selectKey").getBoundSql(branch).getSql();
            assertEquals(previous.replace("[Key]","\"Key\""),actual);
            assertTrue(actual.contains(flag?"7":"9"));
        }
        for (String invalid:Arrays.asList(dynamic.replace(">9<",">NULL<"),dynamic.replace(">9<",">#{id}<"),
                dynamic.replace("<otherwise>9</otherwise>",""))) {
            UnitPlan blocked=new MapperXml(invalid).plan(from,to,engine).get(0);
            assertFalse(blocked.diagnostic.isEmpty());
            assertTrue(blocked.edits.isEmpty());
        }
        String shared=xml.replace("<insert id='add'", "<sql id='projection'>CAST(7 AS INT) AS [Key]</sql><insert id='add'")
                .replace("SELECT CAST(7 AS INT) AS [Key]", "SELECT <include refid='projection'/>")
                .replace("</mapper>", "<select id='read'>SELECT <include refid='projection'/></select></mapper>");
        MapperXml sharedMapper=new MapperXml(shared);
        MapperXml.Fragments keyFragments=new MapperXml.Fragments();
        keyFragments.add(sharedMapper);
        List<UnitPlan> consumers=sharedMapper.plan(from,to,engine,s->{},keyFragments);
        assertEquals(3,consumers.size());
        for (UnitPlan unit:consumers) assertEquals("",unit.diagnostic);
        assertEquals(1,consumers.get(0).edits.size());
        assertEquals("[Key]",consumers.get(0).edits.get(0).original);
        assertEquals(1,consumers.get(1).edits.size());
        assertTrue(consumers.get(2).edits.isEmpty());

        MapperXml brokenReader=new MapperXml(shared.replace("id='read'>SELECT ","id='read'>SELECT broken, "));
        MapperXml.Fragments unsafeFragments=new MapperXml.Fragments();
        unsafeFragments.add(brokenReader);
        for (UnitPlan unit:brokenReader.plan(from,to,engine,s->{},unsafeFragments))
            assertTrue(unit.edits.isEmpty());
        String seed=marker.replace("#{id,","#{seed,");
        String seeded=xml.replace("CAST(7 AS INT)","CAST("+seed+" AS INT)");
        MapperXml.Inputs supplied=new MapperXml.Inputs() {
            public boolean conflicts(String statement,String property,MapperSymbol.ValueType type) { return false; }
            public BindContract inputCapacity(boolean legacy,String statement,String property,java.sql.JDBCType type) {
                if (legacy || !statement.equals("fixture.Keys.add") || !property.equals("seed") ||
                        type!=java.sql.JDBCType.INTEGER) return null;
                return BindContract.integerRange(type,1,500);
            }
        };
        UnitPlan typed=new MapperXml(seeded).plan(from,to,engine,s->{},new MapperXml.Fragments(),supplied).get(0);
        assertEquals("",typed.diagnostic);
        assertEquals(2,typed.edits.size());
        for (TextEdit edit:typed.edits) assertFalse(edit.original.contains("seed"));
        UnitPlan unknownSeed=new MapperXml(seeded).plan(from,to,engine).get(0);
        assertFalse(unknownSeed.diagnostic.isEmpty());
        assertTrue(unknownSeed.edits.isEmpty());
        UnitPlan wrongKey=new MapperXml(xml.replace("keyColumn='Key'","keyColumn='Other'")).plan(from,to,engine).get(0);
        MapperXml.Inputs stale=(statement,property,type)->property.equals("id");
        assertEquals("",new MapperXml(xml).plan(from,to,engine,s->{},new MapperXml.Fragments(),stale).get(0).diagnostic);
        MapperXml.Inputs readonly=new MapperXml.Inputs() {
            public boolean conflicts(String statement,String property,MapperSymbol.ValueType type) { return false; }
            public boolean readOnlyOutput(String statement) { return statement.equals("fixture.Keys.add"); }
        };
        assertEquals("MAPPER_OUTPUT_READ_ONLY",new MapperXml(xml).plan(from,to,engine,s->{},
                new MapperXml.Fragments(),readonly).get(0).diagnostic);
        String mismatch=xml.replace("jdbcType=INTEGER","jdbcType=BIGINT").replace("IntegerTypeHandler","LongTypeHandler");
        assertEquals("SELECT_KEY_RETURN_CONTRACT_REQUIRED",new MapperXml(mismatch).plan(from,to,engine).get(0).diagnostic);
        String driver=xml.substring(0,xml.indexOf("<selectKey"))+xml.substring(xml.indexOf("</selectKey>")+12);
        driver=driver.replace("<insert ","<insert useGeneratedKeys='true' keyProperty='id' ");
        assertEquals("GENERATED_KEY_DRIVER_CONTRACT_REQUIRED",new MapperXml(driver).plan(from,to,engine).get(0).diagnostic);
        assertEquals("SELECT_KEY_RETURN_CONTRACT_REQUIRED",wrongKey.diagnostic);
        assertTrue(wrongKey.edits.isEmpty());
    }

    private static SchemaCatalog plainWriteCatalog(DialectProfile dialect,String product,String version) {
        return plainWriteCatalog(dialect,product,version,"");
    }

    @Test public void mapperSequenceKeySharesCatalogAndMainWriteContract() throws Exception {
        String suffix=" START WITH 2 INCREMENT BY 1 MINVALUE 1 MAXVALUE 40";
        SqlEngine engine=new SqlEngine(
                plainWriteCatalog(from,"Microsoft SQL Server","16.0","CREATE SEQUENCE ledger.event_id"+suffix+" NO CACHE"),
                plainWriteCatalog(to,"PostgreSQL","16.0","CREATE SEQUENCE ledger.event_id"+suffix+" CACHE 1"));
        String xml="<?xml version='1.0' encoding='UTF-8'?>\r\n"+
                "<!DOCTYPE mapper PUBLIC '-//mybatis.org//DTD Mapper 3.0//EN' 'https://mybatis.org/dtd/mybatis-3-mapper.dtd'>\r\n"+
                "<mapper namespace='fixture.Keys'><insert id='add' parameterType='map'>\r\n"+
                "<selectKey keyProperty='id' keyColumn='key_id' resultType='int' order='BEFORE'>"+
                "SELECT CAST(NEXT VALUE FOR ledger.event_id AS DECIMAL(8,0)) AS key_id</selectKey>\r\n"+
                "INSERT INTO [t](n) VALUES (CAST(#{id, jdbcType=INTEGER, "+
                "typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT))\r\n</insert></mapper>";
        UnitPlan planned=new MapperXml(xml).plan(from,to,engine).get(0);
        assertEquals("",planned.diagnostic);
        assertEquals(2,planned.sqlUnits);
        String wider=xml.replace("resultType='int'","resultType='long'").replace("jdbcType=INTEGER","jdbcType=BIGINT")
                .replace("IntegerTypeHandler","LongTypeHandler");
        UnitPlan bounded=new MapperXml(wider).plan(from,to,engine).get(0);
        assertEquals("",bounded.diagnostic);
        UnitPlan after=new MapperXml(wider.replace("BEFORE","AFTER")).plan(from,to,engine).get(0);
        assertFalse(after.diagnostic.isEmpty());
        assertTrue(after.edits.isEmpty());
        StringBuilder patched=new StringBuilder(xml);
        for (int i=planned.edits.size()-1;i>=0;i--) {
            TextEdit edit=planned.edits.get(i);
            patched.replace(edit.range.start,edit.range.end,edit.replacement);
        }
        assertEquals(xml.replace("NEXT VALUE FOR ledger.event_id","pg_catalog.nextval('ledger.event_id')")
                .replace("[t]","\"t\""),patched.toString());
        Configuration target=mapperConfiguration(patched.toString(),null);
        assertEquals("SELECT CAST(pg_catalog.nextval('ledger.event_id') AS DECIMAL(8,0)) AS key_id",
                target.getMappedStatement("fixture.Keys.add!selectKey").getBoundSql(null).getSql());
    }

    private static SchemaCatalog plainWriteCatalog(DialectProfile dialect,String product,String version,String sequenceDdl) {
        String input="{\"schemaVersion\":1,\"environment\":{\"dialect\":\""+dialect.dialect.id()+
                "\",\"product\":\""+product+"\",\"version\":\""+version+"\"},"+
                "\"tables\":[{\"TABLE_NAME\":\"t\",\"TABLE_TYPE\":\"TABLE\"}],"+
                "\"columns\":[{\"TABLE_NAME\":\"t\",\"COLUMN_NAME\":\"n\",\"TYPE_NAME\":\"INT\",\"DATA_TYPE\":4,"+
                "\"NULLABLE\":1,\"ORDINAL_POSITION\":1,\"IS_GENERATEDCOLUMN\":\"NO\",\"IS_AUTOINCREMENT\":\"NO\"}],"+
                "\"routines\":[],\"arguments\":[],\"routineContracts\":[],"+
                "\"sequenceDdl\":\""+sequenceDdl+"\","+
                "\"writeContracts\":[{\"TABLE_NAME\":\"t\",\"contractId\":\"test_rows\",\"evaluation\":\"PLAIN_ROWS\"}]}";
        return SchemaCatalog.metadata(input,dialect);
    }

    private static Configuration mapperConfiguration(String document,String databaseId) {
        Configuration configuration=new Configuration();
        configuration.setDatabaseId(databaseId);
        new XMLMapperBuilder(new ByteArrayInputStream(document.getBytes(StandardCharsets.UTF_8)),configuration,"fixture-route",configuration.getSqlFragments()).parse();
        return configuration;
    }

    private static BoundSql bound(String document,Map<?,?> params) {
        int select=document.indexOf("<select");
        String body=document.substring(document.indexOf('>',select)+1,document.indexOf("</select>"));
        return new XMLLanguageDriver().createSqlSource(new Configuration(),"<script>"+body+"</script>",Map.class).getBoundSql(params);
    }
}
