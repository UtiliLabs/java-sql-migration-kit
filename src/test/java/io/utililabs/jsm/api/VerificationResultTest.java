package io.utililabs.jsm.api;

import java.sql.JDBCType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;

import java.util.*;
import io.utililabs.jsm.extract.*;
import io.utililabs.jsm.sql.*;
import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.FileInput;
import io.utililabs.jsm.source.TextEdit;
import org.junit.Test;
import static org.junit.Assert.*;

public class VerificationResultTest {
    @Test public void conditionalSchemaViewsIsolateTransitiveFailures() throws Exception {
        Path root=Files.createTempDirectory("jsm-view-graph");
        Path left=root.resolve("from.sql"),right=root.resolve("to.sql"),file=root.resolve("queries.sql");
        Path separate=root.resolve("independent.sql");
        try (JsmSession session=Jsm.open()) {
            String stable="CREATE TABLE stable (id INT NOT NULL PRIMARY KEY, k INT NOT NULL);";
            Files.write(left,("CREATE TABLE IF NOT EXISTS uncertain (k INT NOT NULL PRIMARY KEY);\n"+
                    "CREATE VIEW v AS SELECT k FROM uncertain;\nCREATE VIEW v2 AS SELECT k FROM v;\n"+
                    stable).getBytes(StandardCharsets.UTF_8));
            Files.write(right,stable.getBytes(StandardCharsets.UTF_8));
            String independent="SELECT k AS `K` FROM stable;";
            Files.write(file,("SELECT k AS `K` FROM v2; "+independent+" SELECT id FROM stable;").getBytes(StandardCharsets.UTF_8));
            Files.write(separate,independent.getBytes(StandardCharsets.UTF_8));
            MigrationRequest request=MigrationRequest.builder().from("mysql").fromVersion("8.0")
                    .to("postgresql").toVersion("16").sourceSchema(left).targetSchema(right)
                    .sources(Arrays.asList(file,separate)).build();
            MigrationResult result=session.prepareApply(request);
            Set<Integer> lines=new TreeSet<>();
            for (Diagnostic issue:result.getDiagnostics())
                if (issue.queryId.isEmpty() && issue.code.equals("SCHEMA_CONDITIONAL_TABLE_REQUIRED"))
                    lines.add(issue.line);
            assertEquals(result.getDiagnostics().toString(),new TreeSet<>(Arrays.asList(2,3)),lines);
            assertTrue(result.getPlan().stream().anyMatch(e->e.queryId.isEmpty() && e.status.equals("REVIEW_REQUIRED")));
            assertEquals(3,result.exitCode());
            assertEquals(4,result.progress.totalSql);
            assertEquals(3,result.progress.review);
            VerificationResult checked=new VerificationResult("REVIEW_REQUIRED","SCHEMA_CONDITIONAL_TABLE_REQUIRED","",
                    false,0,Collections.emptyMap(),result.getDiagnostics(),request);
            assertEquals("PARTIAL_DDL",checked.staticInputs.get("sourceSchemaKind"));
            assertEquals("LOCAL_DDL",checked.staticInputs.get("targetSchemaKind"));
            assertEquals(4,result.sqlCoverage.identified);
            assertEquals(3,result.sqlCoverage.review);
            assertEquals(1,result.sqlCoverage.ready);
            assertEquals("APPLY_REVIEW_REQUIRED",assertThrows(java.io.IOException.class,
                    ()->WriteSet.collect(request,result,false)).getMessage());
            assertEquals(1,WriteSet.collect(request,result,true).files.size());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.queryId.equals("sql-1") &&
                    d.code.equals("SCHEMA_CONDITIONAL_TABLE_REQUIRED")));
            // Preserve the script as one patch boundary, while analyzing all its statements.
            assertTrue(result.getPlan().stream().anyMatch(e->e.queryId.equals("sql-2") && e.status.equals("REVIEW_REQUIRED")));
            assertFalse(result.getDiagnostics().stream().anyMatch(d->d.queryId.equals("sql-2")));
            assertTrue(result.getPlan().stream().anyMatch(e->e.path.endsWith("independent.sql") && e.status.equals("READY_STATIC")));
            // A PostgreSQL scan can include inherited rows outside the local key.
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.queryId.equals("sql-3") &&
                    d.code.equals("QUERY_CARDINALITY_CHANGED")));
        } finally {
            for (Path path:Arrays.asList(file,separate,left,right,root)) Files.deleteIfExists(path);
        }
    }

    private static final String SEQUENCE_NEXT="SELECT CAST(\"ledger\".\"event_id\".NEXTVAL AS NUMBER(8,0)) AS \"n\" FROM SYS.DUAL";
    private static final String SEQUENCE_CURRENT=SEQUENCE_NEXT.replace("NEXTVAL","CURRVAL");
    private static final String SEQUENCE_PAIR=SEQUENCE_CURRENT.replace(" FROM SYS.DUAL",", "+SEQUENCE_CURRENT.substring(7)
                    .replace("ledger","audit").replace("\"n\"","\"audit_n\""));

    private static MigrationRequest.Builder sequenceRequest(Path left,Path right) throws java.io.IOException {
        String ddl="CREATE SEQUENCE \"ledger\".\"event_id\" START WITH 8 INCREMENT BY 2 MINVALUE 2 MAXVALUE 30 NOCACHE NOCYCLE";
        String schema=ddl+";"+ddl.replace("ledger","audit");
        Files.write(left,schema.getBytes(StandardCharsets.UTF_8));
        Files.write(right,schema.replace("NOCACHE NOCYCLE","CACHE 1 NO CYCLE").getBytes(StandardCharsets.UTF_8));
        return MigrationRequest.builder().from("oracle").fromVersion("19c")
                .to("postgresql").toVersion("16").sourceSchema(left).targetSchema(right).scriptTransactions(true);
    }

    @Test public void workersKeepAllocationEvidenceLocalToEachPhysicalScript() throws Exception {
        Path root=Files.createTempDirectory("jsm-alloc-workers");
        Path left=root.resolve("from.sql"),right=root.resolve("to.sql");
        Path a=Files.createDirectory(root.resolve("one")).resolve("run.sql");
        Path b=Files.createDirectory(root.resolve("two")).resolve("run.sql");
        try (JsmSession session=Jsm.open()) {
            Files.write(a,(SEQUENCE_NEXT+";"+SEQUENCE_CURRENT).getBytes(StandardCharsets.UTF_8));
            Files.write(b,(SEQUENCE_NEXT.replace("ledger","audit")+";"+SEQUENCE_PAIR).getBytes(StandardCharsets.UTF_8));
            MigrationResult result=session.convert(sequenceRequest(left,right)
                    .limits(Limits.builder().threads(2).build()).sources(Arrays.asList(a,b)).build());
            Map<String,Set<String>> paths=new HashMap<>();
            int blocked=0;
            for (MigrationResult.Assessment row:result.getAssessments()) {
                assertFalse(row.dependencyGroup.isEmpty());
                paths.computeIfAbsent(row.dependencyGroup,k->new HashSet<>()).add(row.path);
                if (row.dependencyBlocked) blocked++;
            }
            assertEquals(4,result.getAssessments().size());
            assertEquals(2,blocked);
            assertEquals(2,paths.size());
            for (Set<String> names:paths.values()) assertEquals(1,names.size());
        } finally {
            for (Path file:Arrays.asList(left,right,a,b,a.getParent(),b.getParent(),root)) Files.deleteIfExists(file);
        }
    }

    @Test public void allocationDependenciesReachOnlyTheirScriptConsumers() throws Exception {
        Path root=Files.createTempDirectory("jsm-sequence-links");
        Path left=root.resolve("from.sql"),right=root.resolve("to.sql");
        try (JsmSession session=Jsm.open()) {
            String read="SELECT CAST(1 AS NUMBER(8,0)) AS \"n\" FROM SYS.DUAL";
            MigrationResult result=session.convert(sequenceRequest(left,right)
                    .sql(SEQUENCE_NEXT+";"+read+";"+SEQUENCE_CURRENT).build());
            List<MigrationResult.Assessment> rows=result.getAssessments();
            assertEquals(3,rows.size());
            assertFalse(rows.get(0).dependencyGroup.isEmpty());
            assertEquals(rows.get(0).dependencyGroup,rows.get(2).dependencyGroup);
            assertTrue(rows.get(1).dependencyGroup.isEmpty());
            assertFalse(rows.get(2).dependencyBlocked);
            MigrationResult failed=session.convert(sequenceRequest(left,right)
                    .sql(SEQUENCE_NEXT.replace("ledger","audit")+";"+read+";"+SEQUENCE_PAIR).build());
            assertTrue(failed.getDiagnostics().stream().anyMatch(d->d.code.equals("SEQUENCE_SESSION_VALUE_REQUIRED")));
            assertTrue(failed.getDiagnostics().stream().anyMatch(d->d.queryId.equals("sql-1") &&
                    d.code.equals("REFERENCE_DEPENDENCY_BLOCKED") && d.action.contains("시퀀스")));
            // The SEQUENCE_PAIR script withholds every patch. This read has no sequence
            // dependency and must not inherit either allocation diagnostic.
            MigrationResult.Assessment independent=failed.getAssessments().stream()
                    .filter(row->row.queryId.equals("sql-2")).findFirst().get();
            assertTrue(independent.dependencyGroup.isEmpty());
            assertTrue(independent.dependencyReasons.isEmpty());
            assertEquals("REVIEW_REQUIRED",independent.status);
            assertTrue(failed.getAssessments().stream().filter(row->!row.queryId.equals("sql-2"))
                    .allMatch(row->row.dependencyBlocked && row.dependencyReasons.contains("SEQUENCE_SESSION_VALUE_REQUIRED")));
        } finally {
            Files.deleteIfExists(left);
            Files.deleteIfExists(right);
            Files.deleteIfExists(root);
        }
    }

    @Test public void grammarAdviceUsesTheObservedSourceInsteadOfInferringFromTargetSyntax() throws Exception {
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.analyze(MigrationRequest.builder().from("postgresql").fromVersion("11")
                    .to("sqlserver").sql("SELECT CAST(1 AS INT) AS n WHERE CAST('{}' AS jsonb) @? '$.k'").build());
            MigrationResult.Assessment row=result.getAssessments().get(0);
            assertEquals(Collections.singletonList("postgresql"),row.sourceCandidates);
            assertTrue(row.guidance.toString(),row.guidance.stream().anyMatch(step->
                    step.contains("JSON_PATH_QUESTION") && step.contains("원본 조건 >=12.0")));
            assertTrue(result.getNativeChecks().stream().anyMatch(check->check.sourceContext.equals(row.sourceContext) &&
                    "JSON_PATH_QUESTION".equals(check.production) && "FORBIDDEN".equals(check.sourceSupport)));
        }
    }

    @Test public void candidateSourcesIntersectOnlyObservedGrammarAndLexicalEvidence() {
        assertEquals(Collections.singletonList("postgresql"),Dialect.candidates(EnumSet.of(
                SqlPlan.Feature.JSON_PATH_QUESTION,SqlPlan.Feature.JSON_PRESENCE)));
        assertEquals(Arrays.asList("mysql","mariadb"),Dialect.candidates(EnumSet.of(SqlPlan.Feature.DUPLICATE_UPDATE)));
        assertEquals(Collections.singletonList("sqlserver"),Dialect.candidates(EnumSet.of(
                SqlPlan.Feature.BRACKET_IDENTIFIER,SqlPlan.Feature.APPLY)));
        assertTrue(Dialect.candidates(EnumSet.of(SqlPlan.Feature.DOLLAR_STRING,SqlPlan.Feature.OUTPUT)).isEmpty());
        assertTrue(Dialect.candidates(EnumSet.of(SqlPlan.Feature.CAST,SqlPlan.Feature.JSON_PRESENCE)).isEmpty());
    }

    @Test public void grammarAdviceDistinguishesMissingReleaseFromConfirmedIncompatibility() {
        String sql="SELECT CAST(1 AS INT) AS n WHERE CAST('{}' AS jsonb) @? '$.k'";
        Set<String> groups=new HashSet<>();
        for (String version:new String[]{null,"11"}) {
            SqlPlan plan=new SqlEngine().plan(sql,new DialectProfile(Dialect.POSTGRESQL,version),
                    new DialectProfile(Dialect.SQLSERVER,"2022"));
            Diagnostic diagnostic=new Diagnostic(plan.diagnostic,"input.sql","q",sql,plan.offset,plan.subject,plan.valueFlow);
            assertTrue(diagnostic.action,diagnostic.action.contains(version==null?"정확한 버전":"동등한 구문"));
            assertTrue(diagnostic.valueFlow.contains("POSTGRESQL"));
            assertFalse(diagnostic.valueFlow.contains("$.k"));
            groups.add(diagnostic.group);
        }
        assertEquals(2,groups.size());
    }

    @Test public void applyCountsSeparateSelectedKeysFromUnknownStatementCounts() throws Exception {
        Path mapper=Files.createTempFile("jsm-outcomes",".xml");
        String key="<selectKey keyProperty='id' resultType='int'>SELECT CAST(7 AS INT) AS [k]</selectKey>";
        String body="INSERT INTO missing(n) VALUES (1)</insert>";
        String xml="<mapper namespace='m'><insert id='save'>"+key+body+
                "<insert id='ambiguous'>"+key+key+body+"</mapper>";
        try (JsmSession session=Jsm.open()) {
            Files.write(mapper,xml.getBytes(StandardCharsets.UTF_8));
            MigrationResult live=session.prepareApply(MigrationRequest.builder().source(mapper)
                    .from("sqlserver").to("postgresql").build());
            ApplyResult held=new ApplyResult("REVIEW_REQUIRED","APPLY_REVIEW_REQUIRED",null,0).withPlan(live,null);
            assertEquals(Integer.valueOf(2),held.outcomeCounts.statements.get("HELD"));
            assertEquals(Long.valueOf(2),held.outcomeCounts.sqlUnits.get("HELD"));
            assertEquals(Integer.valueOf(1),held.outcomeCounts.unresolved.get("HELD"));
            assertEquals(live.sqlCoverage.identified,held.outcomeCounts.sqlUnits.get("HELD").longValue());
            assertFalse(live.sqlCoverage.complete);
            assertThrows(UnsupportedOperationException.class,held.outcomeCounts.sqlUnits::clear);
            assertThrows(UnsupportedOperationException.class,held.outcomeCounts.unresolved::clear);
        } finally { Files.deleteIfExists(mapper); }
    }

    @Test public void mapperVariantsExcludeTheFirstPathOfEachStatement() {
        List<MigrationResult.Entry> units=new ArrayList<>();
        for (int paths:new int[]{2,3,5}) {
            units.add(new MigrationResult.Entry("orders.xml","insert"+paths,"READY_STATIC",
                    Collections.emptyList(),Collections.emptyList(),"",false,"",false,
                    2,paths,0,false,Collections.emptySet(),Collections.emptySet()));
        }
        MigrationResult.SqlCoverage totals=new MigrationResult.SqlCoverage(units,null);
        assertEquals(6,totals.identified);
        assertEquals(6,totals.ready);
        assertEquals(10,totals.mapperPaths);
        assertEquals(4,totals.extraPaths);
        assertFalse(totals.complete);
    }

    @Test public void inconsistentEditsAreNotMissingSchemaEvidence() {
        for (String code:Arrays.asList("PATCH_CONFLICT","PATCH_UNOWNED_CONTENT","PATCH_CANDIDATE_MISMATCH",
                "PATCH_ROLE_CHANGED","PATCH_RULE_SCOPE_MISMATCH","PATCH_LITERAL_RANGE_REQUIRED")) {
            Diagnostic d=new Diagnostic(code,"file.sql","q","private-value",0);
            assertEquals(code,"CONTRACT_CONFLICT",d.category);
            assertEquals(code,"TARGET_VERIFICATION",d.stage);
            assertTrue(code,d.action.contains("새 계획"));
            assertFalse(d.action.contains("private-value"));
        }
    }

    @Test public void unresolvedInputsKeepSpecificActionsAndOriginalLocations() {
        for (String[] sample:new String[][]{
                {"BLOCK_MARKER_CONFLICT","구분자"},{"JAVA_DYNAMIC_EXPRESSION_REQUIRED","Java"},
                {"SOURCE_PROFILE_SELECTOR_REQUIRED","migration.profiles"},{"JOURNAL_AUTHORITY_MISMATCH","recover"},
                {"XML_SOURCE_MAP_MISMATCH","XML"},{"JDBC_PRODUCT_MISMATCH","DB"}}) {
            Diagnostic issue=new Diagnostic(sample[0],"input.sql","query","x\nsecret",2);
            assertEquals("input.sql:2:1",issue.editorLocation());
            assertTrue(sample[0],issue.action.contains(sample[1]));
            assertFalse(issue.action.contains("secret"));
        }
    }

    @Test public void resolutionGuidanceKeepsEngineGapsSeparateFromUserEvidence() {
        for (String[] sample:new String[][]{
                {"COLUMN_TYPE_RULE_MISSING","ENGINE_COVERAGE","엔진"},
                {"COMPARISON_RULE_REQUIRED","ENGINE_COVERAGE","UNKNOWN"},
                {"RELATION_CONTRACT_REQUIRED","EVIDENCE_REQUIRED","소유자"},
                {"WILDCARD_COLUMN_ORIGIN_REQUIRED","EVIDENCE_REQUIRED","열 순서"},
                {"FUNCTION_RESULT_NULLABILITY_REQUIRED","EVIDENCE_REQUIRED","NULL"},
                {"FRACTION_PRECISION_REQUIRED","EVIDENCE_REQUIRED","소수 초"}}) {
            Diagnostic issue=new Diagnostic(sample[0],"query.sql","item","private-value",2);
            assertEquals(sample[0],sample[1],issue.category);
            assertTrue(issue.action,issue.action.contains(sample[2]));
            assertFalse(issue.action.contains("private-value"));
        }
        for (String code:Arrays.asList("INACTIVE_SQL_ACTIVATED","ACTIVE_SQL_DEACTIVATED")) {
            Diagnostic issue=new Diagnostic(code,"query.sql","item","private-value",2);
            assertEquals("TARGET_VERIFICATION",issue.stage);
            assertTrue(issue.action.contains("실행 범위"));
        }
    }

    @Test public void diagnosticRolesDoNotDependOnEmbeddedWords() {
        Map<String,String> expected=new LinkedHashMap<>();
        expected.put("CLIENT_DELIMITER_INVALID","EVIDENCE_REQUIRED");
        expected.put("CUSTOM_PARAMETER_DELIMITER_CONFLICT","CONTRACT_CONFLICT");
        expected.put("ROW_LIMIT_COLUMN_LABEL_CONFLICT","CONTRACT_CONFLICT");
        expected.put("RECURSION_SERVER_LIMIT_REQUIRED","EVIDENCE_REQUIRED");
        expected.put("JDBC_RESULT_READ_CONTRACT_REQUIRED","EVIDENCE_REQUIRED");
        expected.put("TRANSACTION_READ_ONLY","EVIDENCE_REQUIRED");
        expected.put("FORMAT_RULE_REQUIRED","INPUT_DIAGNOSTIC");
        expected.put("SOURCE_FILE_IDENTITY_CONFLICT","INPUT_DIAGNOSTIC");
        expected.put("SCHEMA_READ_FAILED","INPUT_DIAGNOSTIC");
        expected.put("SQL_PARSE_TIME_LIMIT","RESOURCE_LIMIT");
        expected.forEach((code,category)->{
            Diagnostic problem=new Diagnostic(code,"a.sql","q","",0);
            assertEquals(code,category,problem.category);
            if (code.equals("FORMAT_RULE_REQUIRED")) {
                assertEquals("EXTRACTION",problem.stage);
                assertTrue(problem.action.contains("source.formats"));
            }
        });
    }

    @Test public void abandonedSymbolBatchesReleaseTheirCapacity() throws Exception {
        String xml="<mapper namespace=\"sample\"><select id=\"lookup\">SELECT 1</select></mapper>";
        List<MapperSymbol> symbols=new ArrayList<>();
        new MapperXml(xml).symbols(symbols::add);
        ReferenceIndex index=new ReferenceIndex();
        for (int attempt=0;attempt<3;attempt++) {
            try (ReferenceIndex.Batch abandoned=index.new Batch()) {
                for (int i=0;i<(attempt==0?131201:65536);i++) abandoned.accept(symbols.get(0));
            }
        }
        List<Diagnostic> issues=new ArrayList<>();
        index.resolve(new ArrayList<>(),issues::add,Collections.emptyMap(),Collections.emptyMap(),null);
        assertTrue(issues.isEmpty());
    }

    @Test public void pendingFileCannotEvictAnIndependentPublishedBatch() throws Exception {
        String xml="<mapper namespace='sample'><select id='lookup'>SELECT 1</select></mapper>";
        List<MapperSymbol> symbols=new ArrayList<>();
        new MapperXml(xml).symbols(symbols::add);
        ReferenceIndex index=new ReferenceIndex();
        try (ReferenceIndex.Batch abandoned=index.new Batch(); ReferenceIndex.Batch valid=index.new Batch()) {
            for (int i=0;i<131072;i++) abandoned.accept(symbols.get(0));
            for (int i=0;i<1024;i++) valid.accept(symbols.get(0));
            valid.publish("published.xml",xml);
        }
        List<Diagnostic> issues=new ArrayList<>();
        index.resolve(new ArrayList<>(),issues::add,Collections.emptyMap(),Collections.emptyMap(),null);
        assertTrue(issues.stream().noneMatch(item->item.code.equals("REFERENCE_INDEX_LIMIT")));
    }

    @Test public void providerResourcesAndSqlSymbolsShareOneReferenceBudget() throws Exception {
        ReferenceIndex index=new ReferenceIndex();
        assertTrue(index.reserveProviderSites("config.xml",MapperSymbol.MAX_SITES));
        String xml="<mapper namespace='sample'><select id='lookup'>SELECT 1</select></mapper>";
        List<MapperSymbol> symbols=new ArrayList<>();
        new MapperXml(xml).symbols(symbols::add);
        index.add("mapper.xml",xml,symbols);
        List<MigrationResult.Entry> entries=new ArrayList<>();
        for (String path:Arrays.asList("config.xml","mapper.xml","independent.sql"))
            entries.add(new MigrationResult.Entry(path,"lookup","READY_STATIC",""));
        List<Diagnostic> diagnostics=new ArrayList<>();
        index.resolve(entries,diagnostics::add,Collections.emptyMap(),Collections.emptyMap(),null);
        assertTrue(diagnostics.stream().anyMatch(d->d.code.equals("REFERENCE_INDEX_LIMIT")));
        assertEquals("REVIEW_REQUIRED",entries.get(0).status);
        assertEquals("REVIEW_REQUIRED",entries.get(1).status);
        assertEquals("READY_STATIC",entries.get(2).status);
    }

    @Test public void independentBatchesShareThePublishedReferenceTextBudget() throws Exception {
        String name=new String(new char[480]).replace((char)0,'a');
        String xml="<mapper namespace='"+name+"'><select id='lookup'>SELECT 1</select></mapper>";
        List<MapperSymbol> symbols=new ArrayList<>();
        new MapperXml(xml).symbols(symbols::add);
        MapperSymbol site=symbols.get(0);
        int count=(int)(MapperSymbol.MAX_TEXT_UNITS/site.referenceTextUnits());
        assertTrue(count+1<MapperSymbol.MAX_SITES);
        ReferenceIndex index=new ReferenceIndex();
        index.add("a.xml",xml,Collections.nCopies(count,site));
        assertTrue(index.reserveProviderSites("settings.xml",1));
        index.add("b.xml",xml,Collections.singletonList(site));
        assertFalse(index.reserveProviderSites("settings.xml",1));
        List<Diagnostic> issues=new ArrayList<>();
        index.resolve(new ArrayList<>(),issues::add,Collections.emptyMap(),Collections.emptyMap(),null);
        assertTrue(issues.stream().anyMatch(d->d.code.equals("REFERENCE_INDEX_LIMIT")));
    }

    @Test public void referenceBudgetProtectsEvictedAndLateParticipantsOnly() throws Exception {
        ReferenceIndex index=new ReferenceIndex();
        List<MapperSymbol> symbols=new ArrayList<>();
        String xml="<mapper namespace=\"sample\"><select id=\"lookup\">SELECT 1</select></mapper>";
        new MapperXml(xml).symbols(symbols::add);
        MapperSymbol symbol=symbols.get(0);
        index.add("early.xml",xml,symbols);
        index.add("large.xml",xml,Collections.nCopies(131073,symbol));
        try (ReferenceIndex.Batch late=index.new Batch()) {
            late.accept(symbol);
            late.publish("late.xml",xml);
        }
        List<MigrationResult.Entry> entries=new ArrayList<>();
        for (String file:Arrays.asList("early.xml","large.xml","late.xml","independent.sql"))
            entries.add(new MigrationResult.Entry(file,"lookup","READY_STATIC",""));
        List<Diagnostic> diagnostics=new ArrayList<>();
        index.resolve(entries,diagnostics::add,Collections.emptyMap(),Collections.emptyMap(),null);
        assertTrue(diagnostics.stream().anyMatch(d->d.code.equals("REFERENCE_INDEX_LIMIT")));
        for (int i=0;i<3;i++) assertEquals("REVIEW_REQUIRED",entries.get(i).status);
        assertEquals("READY_STATIC",entries.get(3).status);
        index.protectIncomplete(entries,Collections.emptySet());
        assertEquals("READY_STATIC",entries.get(3).status);
    }

    @Test public void auxiliaryReadsRejectNonFilesAndLinkedParents() throws Exception {
        Path root=Files.createTempDirectory("jsm-local").toRealPath();
        Path input=root.resolve("config.yml"),link=root.resolve("alias");
        try {
            Files.write(input,new byte[]{65,66});
            assertArrayEquals(new byte[]{65,66},FileInput.readLocal(input,2));
            assertThrows(java.io.IOException.class,()->FileInput.readLocal(input,1));
            assertThrows(java.io.IOException.class,()->FileInput.readLocal(root,2));
            try { Files.createSymbolicLink(link,root); }
            catch (UnsupportedOperationException | java.nio.file.FileSystemException unavailable) {
                org.junit.Assume.assumeNoException(unavailable);
            }
            Path alias=link.resolve(input.getFileName());
            assertEquals("SOURCE_LINK",assertThrows(java.io.IOException.class,()->FileInput.readLocal(alias,2)).getMessage());
            assertThrows(java.io.IOException.class,()->PlanVerifier.read(alias));
        } finally {
            Files.deleteIfExists(link);
            Files.deleteIfExists(input);
            Files.deleteIfExists(root);
        }
    }

    @Test public void moduleCoordinatesReferToTheOriginalXmlAndJavaBytes() throws Exception {
        org.junit.rules.TemporaryFolder temp=new org.junit.rules.TemporaryFolder();
        temp.create();
        try (JsmSession session=Jsm.open()) {
            Path root=temp.getRoot().toPath();
            String sql="SELECT CAST(7 AS INT) AS ";
            String xmlAlias="&#91;Id&#93;",javaAlias="\\u005bId\\u005d";
            String xml="<mapper namespace='orders'>\r\n<select id='read'>/* 😃 */ "+sql+xmlAlias+"</select></mapper>";
            String java="class Orders {\r\n /* 😃 */ void run(java.sql.Connection c) throws Exception { c.prepareStatement(\""+
                    sql+javaAlias+"\"); } }";
            Files.write(root.resolve("mapper.xml"),("\uFEFF"+xml).getBytes(StandardCharsets.UTF_8));
            Files.write(root.resolve("Orders.java"),("\uFEFF"+java).getBytes(StandardCharsets.UTF_8));
            MigrationResult result=session.convert(MigrationRequest.builder().source(root).from("sqlserver").to("postgresql")
                    .sourceProfile(SourceProfile.files("**/*",new DialectProfile(Dialect.SQLSERVER,"2022")).inRoot(root)).build());
            assertEquals(2,result.progress.ready);
            assertEquals(2,result.getPlan().size());
            for (MigrationResult.Entry entry:result.getPlan()) {
                boolean mapper=entry.path.endsWith(".xml");
                String original=mapper?xml:java,alias=mapper?xmlAlias:javaAlias;
                assertEquals(FileInput.hash(Files.readAllBytes(root.resolve(entry.path))),entry.sha256);
                assertFalse(entry.queryId.isEmpty());
                assertNotNull(result.getFileModules().get(entry.path));
                assertEquals(1,entry.ranges.size());
                MigrationResult.Change range=entry.ranges.get(0);
                int start=original.indexOf(alias),lineStart=original.indexOf('\n')+1;
                assertEquals(start,range.start);
                assertEquals(start+alias.length(),range.end);
                assertEquals(3+original.substring(0,start).getBytes(StandardCharsets.UTF_8).length,range.byteStart);
                assertEquals(range.byteStart+alias.length(),range.byteEnd);
                assertEquals(2,range.startLine);
                assertEquals(2,range.endLine);
                assertEquals(1+original.codePointCount(lineStart,start),range.startColumn);
                assertEquals(range.startColumn+alias.length(),range.endColumn);
            }
        } finally { temp.delete(); }
    }

    @Test public void patchProofUsesCodePointColumnsAndPhysicalByteRanges() throws Exception {
        String text="a\r\n\uD83D\uDE00X\nY";
        byte[] raw=("\uFEFF"+text).getBytes(StandardCharsets.UTF_8);
        io.utililabs.jsm.source.SourceDocument doc=io.utililabs.jsm.source.SourceDocument.decode(raw,null);
        TextEdit edit=new TextEdit(new Span(5,8),"X\nY","Z","rule","a","b");
        Span bytes=doc.byteRanges(Collections.singletonList(edit)).get(0);
        MigrationResult.Change proof=new MigrationResult.Change(edit,bytes,doc);
        assertEquals(10,proof.byteStart);
        assertEquals(13,proof.byteEnd);
        assertEquals(2,proof.startLine);
        assertEquals(2,proof.startColumn);
        assertEquals(3,proof.endLine);
        assertEquals(2,proof.endColumn);
        assertTrue(proof.matchesCoordinates(doc,bytes));
        assertFalse(proof.matchesCoordinates(io.utililabs.jsm.source.SourceDocument.decode(
                text.replace('\n',' ').getBytes(StandardCharsets.UTF_8),null),bytes));
    }

    @Test public void directSqlPreservesBomAndLineEndingsAcrossOutcomes() throws Exception {
        try (JsmSession session=Jsm.open()) {
            for (String text:Arrays.asList("SELECT 1","SELECT CAST(","\uFEFFSELECT 2","")) {
                String input="\uFEFF"+text+"\r\n";
                MigrationRequest request=MigrationRequest.builder().from("oracle").to("postgresql").sql(input).build();
                assertEquals(input,session.analyze(request).getSql());
                MigrationRequest plain=MigrationRequest.builder().from("oracle").to("postgresql").sql(text+"\r\n").build();
                if (!text.startsWith("\uFEFF"))
                    assertEquals("\uFEFF"+session.convert(plain).getSql(),session.convert(request).getSql());
            }
        }
    }

    @Test public void oversizedSnapshotIsRefusedBeforeReadingTheStream() {
        long over=Runtime.getRuntime().maxMemory()/8L+1;
        assertFalse(FileInput.fitsBuffer(over));
        if (over>Integer.MAX_VALUE-8L) return;
        java.io.InputStream untouched=new java.io.InputStream() {
            @Override public int read() { throw new AssertionError("unexpected allocation"); }
        };
        assertEquals("INPUT_MEMORY_LIMIT",assertThrows(java.io.IOException.class,()->
                FileInput.readExact(untouched,Integer.MAX_VALUE-8,over,()->false)).getMessage());
    }

    @Test public void interruptedReconciliationKeepsTheLastCompleteSnapshot() {
        try (ProgressTracker tracker=new ProgressTracker(null,null,null,false)) {
            tracker.analysis();
            MigrationResult.Entry item=new MigrationResult.Entry("<sql>","q","UNCHANGED","");
            tracker.count(item);
            java.util.concurrent.atomic.AtomicInteger polls=new java.util.concurrent.atomic.AtomicInteger();
            assertThrows(java.util.concurrent.CancellationException.class,()->tracker.reconcile(
                    Collections.nCopies(1024,item),()->{
                        assertFalse(Thread.holdsLock(tracker));
                        if (polls.incrementAndGet()==2) throw new java.util.concurrent.CancellationException();
                    }));
            assertEquals(1,tracker.analysisSnapshot().unchanged);
        }
    }

    @Test public void unknownFileDoesNotMaskIndependentSqlAccountingErrors() {
        try (ProgressTracker tracker=new ProgressTracker(null,null,null,false)) {
            tracker.analysis(3);
            for (String path:Arrays.asList("broken","lost","extra")) tracker.admit(path);
            tracker.incompleteSql("broken");
            tracker.containerSql("lost",2);
            tracker.containerSql("extra",0);
            for (String path:Arrays.asList("broken","lost","extra")) tracker.done(path);
            assertTrue(tracker.reconcile(Arrays.asList(
                    new MigrationResult.Entry("broken","","REVIEW_REQUIRED",""),
                    new MigrationResult.Entry("lost","q","UNCHANGED",""),
                    new MigrationResult.Entry("extra","q","UNCHANGED",""))).isEmpty());
            assertEquals(Arrays.asList("lost","extra"),tracker.sqlConflicts);
            assertEquals(2,tracker.finish().failedFiles);
        }
    }

    @Test public void finalSqlCountMustMatchBothDiscoveryAndOwnedEntries() {
        for (int processed=0;processed<=2;processed++) {
            try (ProgressTracker tracker=new ProgressTracker(null,null,null,false)) {
                tracker.analysis();
                tracker.foundSql(2,true);
                for (int i=0;i<processed;i++) tracker.processedSql();
                tracker.reconcile(Collections.singletonList(new MigrationResult.Entry("<sql>","q","UNCHANGED","")));
                assertTrue(tracker.sqlConflict);
                assertEquals(-1,tracker.finish().totalSql);
            }
        }
        try (ProgressTracker tracker=new ProgressTracker(null,null,null,false)) {
            tracker.analysis();
            tracker.incompleteSql();
            tracker.processedSql();
            tracker.reconcile(Collections.singletonList(new MigrationResult.Entry("<sql>","q","UNCHANGED","")));
            assertFalse(tracker.sqlConflict);
            assertEquals(-1,tracker.finish().totalSql);
        }
    }

    @Test public void fileAccountingRequiresOneCompletionAndAnOwnedResult() {
        try (ProgressTracker tracker=new ProgressTracker(null,null,null,false)) {
            List<String> files=Arrays.asList("a","b","c","d","e","f");
            tracker.analysis(files.size());
            for (String path:files) tracker.admit(path);
            tracker.containerSql("a",2);
            tracker.containerSql("f",1);
            for (String path:files) tracker.done(path);
            assertTrue(tracker.reconcile(Arrays.asList(
                    new MigrationResult.Entry("a","one","READY_STATIC",""),
                    new MigrationResult.Entry("a","two","UNCHANGED",""),
                    new MigrationResult.Entry("b","","NO_SQL",""),
                    new MigrationResult.Entry("c","","REVIEW_REQUIRED",""),
                    new MigrationResult.Entry("d","","REFERENCE_USAGE",""),
                    new MigrationResult.Entry("e","","EXCLUDED_BINARY",""),
                    new MigrationResult.Entry("f","one","UNCHANGED",""),
                    new MigrationResult.Entry("f","","FAILED",""),
                    new MigrationResult.Entry("<scope>","","FAILED",""))).isEmpty());
            MigrationProgress p=tracker.finish();
            assertTrue(p.filesReconciled);
            assertEquals(6,p.completedFiles);
            for (int n:new int[]{p.sqlFiles,p.noSqlFiles,p.suspectedFiles,p.supportFiles,p.excludedFiles,p.failedFiles})
                assertEquals(1,n);
        }
        try (ProgressTracker tracker=new ProgressTracker(null,null,null,false)) {
            tracker.analysis(2);
            tracker.admit("a"); tracker.admit("b");
            tracker.done("a"); tracker.done("a");
            assertEquals(Arrays.asList("b","<scope>"),tracker.reconcile(Arrays.asList(
                    new MigrationResult.Entry("a","","NO_SQL",""),new MigrationResult.Entry("alias","","NO_SQL",""))));
            MigrationProgress p=tracker.finish();
            assertFalse(p.filesReconciled);
            assertEquals(1,p.completedFiles);
            assertEquals(-1,p.percent);
        }
    }

    @Test public void sortingOneLargeFileObservesCancellationWithinTheMerge() throws Exception {
        List<io.utililabs.jsm.source.TextEdit> edits=new ArrayList<>();
        for (int i=0;i<4096;i++) {
            int offset=(i*37)%4096;
            edits.add(new io.utililabs.jsm.source.TextEdit(new io.utililabs.jsm.source.Span(offset,offset+1),
                    "x","y","example"));
        }
        java.util.concurrent.atomic.AtomicInteger calls=new java.util.concurrent.atomic.AtomicInteger();
        assertEquals("CANCELLED",assertThrows(java.io.InterruptedIOException.class,
                ()->WriteSet.sortChanges(new ArrayList<>(edits),()->calls.incrementAndGet()==2)).getMessage());
        WriteSet.sortChanges(edits,()->false);
        for (int i=0;i<edits.size();i++) assertEquals(i,edits.get(i).range.start);
    }

    @Test public void cancelledPreflightLeavesNoCoordinationFiles() throws Exception {
        Path root=Files.createTempDirectory("jsm-preflight").toRealPath();
        try {
            io.utililabs.jsm.source.SourceScope scope=new io.utililabs.jsm.source.SourceScope(
                    Collections.singletonList(root),Collections.emptyList());
            List<Path> paths=Arrays.asList(root.resolve("a.sql"),root.resolve("b.sql"));
            java.util.concurrent.atomic.AtomicInteger calls=new java.util.concurrent.atomic.AtomicInteger();
            assertThrows(java.io.InterruptedIOException.class,()->WriteTransaction.preflight(paths,scope,
                    ()->calls.incrementAndGet()==2));
            assertTrue(Files.notExists(root.resolve(".jsm")));
            assertThrows(java.io.InterruptedIOException.class,()->WriteJournal.read(root.resolve("journal.json"),()->true));
        } finally { Files.delete(root); }
    }

    @Test public void lockCleanupPreservesCompletedJournalAndClosesIndependentTargets() {
        List<Integer> closed=new ArrayList<>();
        RuntimeException defect=new IllegalStateException("private-db-value");
        List<java.io.Closeable> resources=Arrays.asList(
                ()->{ closed.add(1); throw new java.io.IOException("private-path"); },
                ()->{ closed.add(2); throw defect; },
                ()->closed.add(3));
        assertSame(defect,assertThrows(IllegalStateException.class,()->WriteTransaction.closeTargets(resources)));
        assertEquals(Arrays.asList(1,2,3),closed);
        assertEquals(1,defect.getSuppressed().length);
        for (String state:Arrays.asList("APPLIED","RECOVERED","RECOVERY_REQUIRED")) {
            ApplyResult outcome=new ApplyResult(state,"",java.nio.file.Paths.get("journal.json"),2)
                    .cleanupFailure().defect(defect).withDelivery(Collections.emptyList());
            assertEquals(state,outcome.status);
            assertEquals("journal.json",outcome.journal);
            assertEquals(2,outcome.affectedFiles);
            assertEquals("SOURCE_LOCK_RELEASE_FAILED",outcome.cleanupCode);
            assertEquals(state.equals("RECOVERY_REQUIRED")?6:5,outcome.exitCode());
            assertFalse(new com.google.gson.Gson().toJson(outcome).contains("private-"));
        }
    }

    @Test public void physicalModulesSurviveNestedProfilesAndCannotBeReassignedDuringReplay() throws Exception {
        org.junit.rules.TemporaryFolder temp=new org.junit.rules.TemporaryFolder();
        temp.create();
        try (JsmSession session=Jsm.open()) {
            Path root=temp.getRoot().toPath(),parent=temp.newFolder("app").toPath();
            Path child=Files.createDirectory(parent.resolve("child"));
            for (Path dir:Arrays.asList(root,parent,child))
                Files.write(dir.resolve("same.sql"),"SELECT CAST(3 AS INT) AS [x]".getBytes(StandardCharsets.UTF_8));
            DialectProfile profile=new DialectProfile(Dialect.SQLSERVER,"2022");
            MigrationRequest req=MigrationRequest.builder().source(root).from("sqlserver").fromVersion("2022")
                    .to("postgresql").sourceProfile(SourceProfile.files("**/*.sql",profile).inRoot(child))
                    .sourceProfile(SourceProfile.files("**/*.sql",profile).inRoot(parent)).build();
            MigrationResult live=session.convert(req);
            assertEquals(0,live.exitCode());
            assertEquals(2,live.getFileModules().size());
            assertEquals(2,new HashSet<>(live.getFileModules().values()).size());
            assertEquals(3,MigrationResult.summarize(live.getAssessments(),MigrationResult.Dimension.MODULE).size());
            for (MigrationResult.Assessment item:live.getAssessments())
                assertEquals(live.getFileModules().getOrDefault(item.path,item.root),item.module);
            java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
            live.writePlan(bytes);
            com.google.gson.JsonObject plan=PlanVerifier.manifest(bytes.toByteArray());
            assertEquals(PlanVerifier.Difference.NONE,PlanVerifier.compare(plan,req,live));
            plan.getAsJsonObject("fileModules").addProperty("app/child/same.sql",live.getFileModules().get("app/same.sql"));
            assertEquals(PlanVerifier.Difference.PROFILE,PlanVerifier.compare(plan,req,live));
            plan.remove("fileModules");
            assertEquals(PlanVerifier.Difference.PROFILE,PlanVerifier.compare(plan,req,live));
        } finally { temp.delete(); }
    }

    @Test public void replayUsesOnlyLiveCoordinatesForTheFirstChangedRange() throws Exception {
        Path file=Files.createTempFile("jsm-replay-offset-",".sql");
        try (JsmSession session=Jsm.open()) {
            String sql="SELECT CAST(1 AS INT) AS [one],\r\n  CAST(2 AS INT) AS [two]";
            Files.write(file,sql.getBytes(StandardCharsets.UTF_8));
            MigrationRequest request=MigrationRequest.builder().source(file).from("sqlserver").to("postgresql").build();
            MigrationResult live=session.convert(request);
            java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
            live.writePlan(bytes);
            com.google.gson.JsonObject plan=PlanVerifier.manifest(bytes.toByteArray());
            com.google.gson.JsonObject item=plan.getAsJsonArray("entries").get(0).getAsJsonObject();
            com.google.gson.JsonObject forged=item.getAsJsonArray("ranges").get(1).getAsJsonObject();
            forged.addProperty("startLine",777);
            forged.addProperty("startColumn",888);
            List<Diagnostic> conflicts=new ArrayList<>();
            assertEquals(PlanVerifier.Difference.ENTRIES,PlanVerifier.compare(plan,request,live,conflicts));
            assertEquals(1,conflicts.size());
            assertEquals(2,conflicts.get(0).line);
            assertEquals(sql.indexOf("[two]")-sql.indexOf('\n'),conflicts.get(0).column);
        } finally { Files.deleteIfExists(file); }
    }

    @Test public void gitAttributesAndStatusMustReferToTheSameFile() throws Exception {
        Path path=java.nio.file.Paths.get("src","업무 쿼리.sql");
        String name="src/업무 쿼리.sql";
        String attributes=name+"\0filter\0unset\0"+name+"\0working-tree-encoding\0unspecified\0";
        assertNull(WriteTransaction.requireGitAttributes(attributes,path));
        io.utililabs.jsm.source.SourceDocument doc=io.utililabs.jsm.source.SourceDocument.decode(
                new byte[]{(byte)0xff,(byte)0xfe,65,0},null);
        assertTrue(doc.matchesEncoding(java.nio.charset.StandardCharsets.UTF_16));
        assertTrue(doc.matchesEncoding(java.nio.charset.StandardCharsets.UTF_16LE));
        assertFalse(doc.matchesEncoding(java.nio.charset.StandardCharsets.UTF_16BE));
        assertFalse(doc.matchesEncoding(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(java.nio.charset.StandardCharsets.UTF_16,
                WriteTransaction.requireGitAttributes(attributes.replace("unspecified","UTF-16"),path));
        for (String invalid:Arrays.asList(attributes+attributes,attributes.replace("unset","lfs"),
                attributes.replace("unspecified","invalid-encoding"),attributes.replace("src/","other/"),""))
            assertThrows(java.io.IOException.class,()->WriteTransaction.requireGitAttributes(invalid,path));
        for (int length:new int[]{40,64}) {
            String oid=String.join("",Collections.nCopies(length,"a"));
            String other=oid.replace('a','b');
            String tracked="H 100644 "+oid+" 0\t"+name+'\0';
            String record="1 .M N... 100644 100644 100644 "+oid+" "+oid+" "+name+'\0';
            assertEquals(".M",WriteTransaction.requireDirtyFile(record,path,tracked));
            String changed=record.replace(oid+" "+oid,other+" "+oid);
            for (String flags:Arrays.asList("M.","MM"))
                assertEquals(flags,WriteTransaction.requireDirtyFile(changed.replace(".M",flags),path,tracked));
            for (String invalid:Arrays.asList(record+record,record.replace("src/","other/"),"?? "+name+'\0',"",
                    changed,record.replace(oid,other),record.replace("1 .M","2 RM"),
                    record.replace("N...","S..."),record.replace("100644","120000")))
                assertThrows(java.io.IOException.class,()->WriteTransaction.requireDirtyFile(invalid,path,tracked));
        }
    }

    @Test public void defaultExtensionsAndExplicitFiltersHaveIndependentSnapshots() {
        MigrationRequest.Builder builder=MigrationRequest.builder().source(java.nio.file.Paths.get("."))
                .from("oracle").to("postgresql");
        MigrationRequest defaults=builder.build();
        Set<String> expected=new TreeSet<>(Arrays.asList("sql","xml","java","qry","query","hql","jpql",
                "properties","yaml","yml","json"));
        assertEquals(expected,defaults.extensions);
        assertFalse(defaults.restrictExtensions);
        for (String name:expected)
            assertEquals(name,MigrationRequest.extension(java.nio.file.Paths.get("x."+name.toUpperCase(Locale.ROOT))));
        MigrationRequest more=builder.addExtensions(Arrays.asList("Biz","BIZ")).build();
        assertEquals(12,more.extensions.size());
        assertFalse(more.restrictExtensions);
        assertFalse(defaults.extensions.contains("biz"));
        builder.extensions(Arrays.asList("SQL","Xml")).addExtensions(Collections.singletonList("Biz"));
        for (List<String> invalid:Arrays.asList(Collections.<String>emptyList(),Arrays.asList("x",".sql"),Arrays.asList("*"))) {
            assertEquals("FILE_EXTENSION_REQUIRED",assertThrows(IllegalArgumentException.class,
                    ()->builder.extensions(invalid)).getMessage());
        }
        MigrationRequest only=builder.build();
        assertTrue(only.restrictExtensions);
        assertEquals(new TreeSet<>(Arrays.asList("sql","xml","biz")),only.extensions);
    }

    @Test public void gitIndexRequiresOneExactRegularStageZeroEntry() throws Exception {
        Path path=java.nio.file.Paths.get("src","query name.sql");
        String hash=String.join("",Collections.nCopies(40,"a"));
        String record="H 100644 "+hash+" 0\tsrc/query name.sql\0";
        WriteTransaction.requireTrackedFile(record,path);
        WriteTransaction.requireTrackedFile(record.replace("100644","100755").replace(hash,hash+hash.substring(0,24)),path);
        for (String invalid:Arrays.asList(record+record,record.replace("100644","120000"),
                record.replace("100644","160000"),record.replace(" 0\t"," 2\t"),
                record.replace("H ","h "),record.replace("H ","S "),record.replace("src/","lib/"))) {
            assertEquals("GIT_SOURCE_TRACKING_REQUIRED",assertThrows(java.io.IOException.class,
                    ()->WriteTransaction.requireTrackedFile(invalid,path)).getMessage());
        }
    }

    @Test public void replayMarkerFollowsPhysicalPathTargetAndCommittedContent() {
        Path file=java.nio.file.Paths.get("work","query.sql").toAbsolutePath();
        Path store=file.getParent().resolve(".jsm/write-coordination");
        MigrationRequest forward=MigrationRequest.builder().source(file).from("oracle").to("postgresql").build();
        MigrationRequest reverse=MigrationRequest.builder().source(file).from("postgresql").to("oracle").build();
        MigrationRequest folder=MigrationRequest.builder().source(file.getParent()).from("mysql").to("postgresql").build();
        Path marker=WriteTransaction.resultMarker(store,file,forward,"after");
        assertEquals(marker,WriteTransaction.resultMarker(store,file,folder,"after"));
        assertNotEquals(marker,WriteTransaction.resultMarker(store,file,reverse,"after"));
        assertNotEquals(marker,WriteTransaction.resultMarker(store,file,forward,"before"));
        assertNotEquals(marker,WriteTransaction.resultMarker(store,file.resolveSibling("b.sql"),forward,"after"));
    }

    @Test public void specificRemediesTakePrecedenceOverFamilyMessages() {
        for (String[] sample:new String[][]{
                {"AGGREGATE_FILTER_INPUT_REQUIRED","FILTER"},
                {"ROUNDING_BIND_SCALE_REQUIRED","setInt"},
                {"FUNCTION_DEFAULT_CONTRACT_CHANGED","trailingDefaultNullability"},
                {"DATABASE_ID_PROVIDER_CONFLICT","databaseIdProvider"},
                {"DATABASE_ID_PRODUCT_EVIDENCE_REQUIRED","from-jdbc-product"},
                {"FORMAT_BIND_VALUE_REQUIRED","NULL"},
                {"SCHEMA_SEARCH_PATH_SHADOWED","출력 컬럼"},
                {"NULL_CHOICE_EVALUATION_CHANGED","호출 횟수"}}) {
            Diagnostic issue=new Diagnostic(sample[0],"sample.sql","id","",0);
            assertTrue(sample[0],issue.action.contains(sample[1]));
        }
    }

    @Test public void verificationGuidanceSeparatesProfilesFromSourceDiscovery() {
        for (String subject:Arrays.asList("SOURCE_PROFILE","TARGET_PROFILE")) {
            Diagnostic mismatch=new Diagnostic("VERIFICATION_CONTRACT_MISMATCH","input.sql","q",
                    new int[]{3,4},subject,"");
            assertEquals("TARGET_VERIFICATION",mismatch.stage);
            assertEquals("CONTRACT_CONFLICT",mismatch.category);
            assertTrue(mismatch.action.contains(subject.startsWith("SOURCE")?"원본 DB":"대상 DB"));
            assertTrue(mismatch.action.contains("sourceContext"));
        }
        assertEquals("TARGET_VERIFICATION",new Diagnostic("SOURCE_CONTRACT_MISMATCH","in","q","",0).stage);
        for (String[] sample:new String[][]{{"CASE_BRANCH_DOMAIN_REQUIRED","ELSE"},
                {"SET_TYPE_PROMOTION_REQUIRED","정밀도"},{"ROW_LIMIT_ORDER_PROOF_REQUIRED","UNIQUE"},
                {"ORDER_TYPE_CONTRACT_REQUIRED","collation"},{"ROW_LIMIT_CONTRACT_CHANGED","바인딩"}})
            assertTrue(new Diagnostic(sample[0],"input.sql","q","",0).action.contains(sample[1]));
    }

    @Test public void unknownTailKeepsClosedPrefixButNeverClaimsFullCoverage() throws Exception {
        try (JsmSession session=Jsm.open()) {
            String text="SELECT CAST(7 AS DECIMAL(3,0)) AS n; SELECT 'unfinished";
            MigrationResult result=session.convert(MigrationRequest.builder().from("postgresql").to("mysql").sql(text).build());
            assertEquals(3,result.exitCode());
            assertEquals(-1,result.progress.totalSql);
            assertFalse(result.sqlCoverage.complete);
            assertEquals(1,result.sqlCoverage.unchanged);
            assertEquals(text,result.getSql());
            assertTrue(result.getPlan().stream().allMatch(item->item.changes==0));
        }
    }

    @Test public void incompleteTransactionsCarryFileDiagnosticsIntoTheirDependencyGroup() throws Exception {
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().from("postgresql").to("sqlserver")
                    .scriptTransactions(true).sql("BEGIN; SELECT CAST(7 AS INT) AS \"item\";").build());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("TRANSACTION_UNCLOSED")));
            assertTrue(result.getAssessments().size()>=2);
            assertEquals(0,result.sqlCoverage.unchanged);
            assertEquals(0,result.sqlCoverage.ready);
            assertTrue(result.sqlCoverage.review>0);
            for (MigrationResult.Assessment item:result.getAssessments()) {
                assertTrue(item.reasons.contains("TRANSACTION_UNCLOSED"));
                assertTrue(item.dependencyReasons.contains("TRANSACTION_UNCLOSED"));
                assertSame(item.dependencyReasons,result.getDependencyReasons().get(item.dependencyGroup));
                assertFalse(item.dependencyGroup.isEmpty());
                assertTrue(item.priority<=3);
            }
        }
    }

    @Test public void verificationGuidanceSeparatesPhysicalSlotAndValueDomains() {
        Set<String> instructions=new HashSet<>();
        for (String subject:Arrays.asList("COUNT","MODE","ARGUMENT_ROLE","EVALUATION_SITE","EXPRESSION",
                "NUMERIC_RANGE","TEXT_PADDING","TIME_PRECISION","NULLABILITY")) {
            Diagnostic issue=new Diagnostic("BIND_CONTRACT_CHANGED","input.sql","s",new int[]{2,3},subject,"");
            assertEquals("TARGET_VERIFICATION",issue.stage);
            assertTrue(instructions.add(issue.action));
            assertEquals("BIND_CONTRACT_CHANGED-"+subject,issue.group);
        }
        for (String code:Arrays.asList("RESULT_MULTISET_CHANGED","PREDICATE_CONTRACT_CHANGED",
                "TOKEN_ATTACHMENT_CHANGED","ROW_SOURCE_CHANGED"))
            assertEquals("TARGET_VERIFICATION",new Diagnostic(code,"input.sql","s","",0).stage);
    }

    @Test public void assessmentRejectsDriftingSelectionsAndKeepsTypedCastGuidance() throws Exception {
        try (JsmSession session=Jsm.open()) {
            MigrationResult analysis=session.analyze(MigrationRequest.builder().from("postgresql").to("sqlserver")
                    .sql("SELECT CAST(FALSE AS BOOLEAN) AS flag").build());
            MigrationResult.Assessment first=analysis.getAssessments().get(0);
            assertTrue(first.features.contains(SqlPlan.Feature.CAST));
            Collection<MigrationResult.Assessment> drifting=new AbstractCollection<MigrationResult.Assessment>() {
                @Override public int size() { return 1; }
                @Override public Iterator<MigrationResult.Assessment> iterator() {
                    return Arrays.asList(first,first).iterator();
                }
            };
            assertThrows(IllegalArgumentException.class,()->MigrationResult.summarize(drifting,MigrationResult.Dimension.FILE));
            MigrationResult rejected=session.analyze(MigrationRequest.builder().from("postgresql").to("sqlserver")
                    .sql("SELECT CAST(0.1 AS FLOAT4) AS n").build());
            assertTrue(rejected.getAssessments().get(0).guidance.stream().anyMatch(step->step.contains("중간 CAST")));
        }
    }

    @Test public void recoveryGuidanceDistinguishesParsingFromRejectedCandidates() {
        Set<String> actions=new HashSet<>();
        for (String code:Arrays.asList("SQL_TOKEN_EXPECTED","UNCLOSED_DOLLAR_QUOTE","PATCH_ROLE_CHANGED",
                "TOKEN_ATTACHMENT_CHANGED","SCRIPT_BOUNDARIES_CHANGED","NUMERIC_FORMAT_OVERFLOW",
                "BINARY_STYLE_REQUIRED","CTE_NAME_REQUIRED","BITWISE_INTEGER_WIDTH_REQUIRED")) {
            Diagnostic issue=new Diagnostic(code,"input.sql","s","private-value",3);
            assertFalse(issue.action.contains("private-value"));
            assertTrue(code,actions.add(issue.action));
            if (code.startsWith("SQL_") || code.startsWith("UNCLOSED")) {
                assertEquals("PARSING",issue.stage);
                assertEquals("SYNTAX_DIAGNOSTIC",issue.category);
            }
            if (code.endsWith("CHANGED")) assertEquals("TARGET_VERIFICATION",issue.stage);
        }
    }

    @Test public void previewStreamsWideLinesAndHonorsCancellationInsideOneLine() throws Exception {
        String large=String.join("",Collections.nCopies(8190,"x"))+"🚀"+String.join("",Collections.nCopies(10240,"한"));
        List<TextEdit> changes=Collections.singletonList(new TextEdit(new Span(0,1),"x","X","test"));
        java.io.StringWriter out=new java.io.StringWriter();
        PreviewDiff.write(out,"wide.sql",large,changes,()->false);
        assertTrue(out.toString().contains("-"+large+"\n\\ No newline at end of file\n+X"+large.substring(1)));
        int[] calls={0};
        assertThrows(java.io.InterruptedIOException.class,()->PreviewDiff.write(new java.io.StringWriter(),
                "wide.sql",large,changes,()->++calls[0]>4));
    }

    @Test public void previewDoesNotExposeAnAdjacentLineAtExactBoundaries() throws Exception {
        String first="old\r\n",source=first+"private\r\nend";
        for (String change:Arrays.asList("", "new\r\n", "a\r\nb\r\n")) {
            java.io.StringWriter out=new java.io.StringWriter();
            PreviewDiff.write(out,"folder/a.sql",source,Arrays.asList(
                    new TextEdit(new Span(0,first.length()),first,change,"test"),
                    new TextEdit(new Span(source.length()-3,source.length()),"end","last","test")),()->false);
            String patch=out.toString();
            assertFalse(patch.contains("private"));
            assertTrue(patch.contains("-old\r\n"));
            assertTrue(patch.contains("+last\n\\ No newline at end of file"));
            int finalLine=change.isEmpty()?2:change.indexOf('b')<0?3:4;
            assertTrue(patch.contains("@@ -3,1 +"+finalLine+",1 @@"));
        }
        java.io.StringWriter inserted=new java.io.StringWriter();
        PreviewDiff.write(inserted,"a.sql",source,Collections.singletonList(
                new TextEdit(new Span(0,0),"","prefix\n","test")),()->false);
        assertTrue(inserted.toString().endsWith("@@ -0,0 +1,1 @@\n+prefix\n"));
    }

    @Test public void staticSchemaKindsSeparateMissingInvalidAndLocalSources() {
        MigrationRequest request=MigrationRequest.builder().source(java.nio.file.Paths.get("q.sql"))
                .from("mysql").to("postgresql").sourceSchema(java.nio.file.Paths.get("a.sql"))
                .targetSchema(java.nio.file.Paths.get("b.JSON")).build();
        assertEquals("LOCAL_DDL",VerificationResult.inputs(request).get("sourceSchemaKind"));
        assertEquals("LOCAL_SNAPSHOT",VerificationResult.inputs(request).get("targetSchemaKind"));
        VerificationResult error=new VerificationResult("ERROR","SCHEMA_INPUT_INVALID","",false,0,
                Collections.emptyMap(),Collections.singletonList(
                        new Diagnostic("SCHEMA_INPUT_INVALID","<target-schema>","","",0)),request);
        assertEquals("INVALID",error.staticInputs.get("targetSchemaKind"));
        assertEquals("NOT_PERFORMED",error.staticInputs.get("databaseExecution"));
        MigrationRequest absent=MigrationRequest.builder().source(java.nio.file.Paths.get("q.sql"))
                .from("mysql").to("postgresql").build();
        assertEquals("ABSENT",VerificationResult.inputs(absent).get("targetSchemaKind"));
    }

    @Test public void producerFailureOutranksRelatedEvidenceWithoutDuplicatingDirectReasons() throws Exception {
        Path folder=Files.createTempDirectory("jsm-impact");
        try {
            io.utililabs.jsm.source.SourceScope scope=new io.utililabs.jsm.source.SourceScope(
                    Collections.singletonList(folder),Collections.emptyList());
            for (String status:Arrays.asList("FAILED","INVALID_INPUT","REVIEW_REQUIRED")) {
                List<MigrationResult.Entry> units=new ArrayList<>();
                for (String id:Arrays.asList("producer","consumer","separate")) {
                    units.add(new MigrationResult.Entry("orders.xml",id,id.equals("producer")?status:"UNCHANGED",
                            Collections.emptyList(),Collections.emptyList(),"",false,
                            id.equals("separate")?"":"shared",id.equals("producer")));
                }
                units.set(0,units.get(0).withoutEdits("REVIEW_REQUIRED"));
                assertEquals(status,units.get(0).status);
                String code="JDBC_RESULT_READ_CONTRACT_REQUIRED";
                MigrationResult result=new MigrationResult(units,Collections.singletonList(
                        new Diagnostic(code,"orders.xml","consumer","",0)),null,"",scope,
                        Collections.emptyMap(),null,Collections.emptyList(),Collections.emptyMap(),Collections.emptyMap(),
                        Collections.emptyMap(),Collections.emptyMap(),null,false,Collections.emptyMap(),Collections.emptyMap(),
                        java.time.Instant.MAX,Collections.emptyMap(),Collections.emptyMap(),Collections.emptyMap(),
                        new DialectProfile(Dialect.POSTGRESQL,"16"),new DialectProfile(Dialect.MYSQL,"8.0"),Limits.builder().build(),true,null);
                assertEquals(3,result.getAssessments().size());
                assertEquals(status.equals("FAILED")?5:status.equals("INVALID_INPUT")?2:3,result.exitCode());
                MigrationResult.Remediation action=result.getRemediations().get(0);
                assertEquals(Collections.singletonList(0),action.diagnosticIndices);
                assertEquals(2,result.getAffectedAssessments(action).size());
                assertEquals(status.equals("REVIEW_REQUIRED")?MigrationResult.Difficulty.INFORMATION_REQUIRED:
                        MigrationResult.Difficulty.BLOCKED,action.risk);
                for (MigrationResult.Assessment item:result.getAssessments()) {
                    if (item.queryId.equals("separate")) {
                        assertFalse(item.dependencyBlocked);
                        assertEquals(MigrationResult.Difficulty.UNCHANGED,item.difficulty);
                        continue;
                    }
                    assertTrue(item.dependencyBlocked);
                    assertEquals(status.equals("REVIEW_REQUIRED")?MigrationResult.Difficulty.INFORMATION_REQUIRED:
                            MigrationResult.Difficulty.BLOCKED,item.difficulty);
                    assertEquals(Collections.singleton(code),item.dependencyReasons);
                    assertEquals(item.queryId.equals("consumer"),item.reasons.contains(code));
                }
            }
        } finally { Files.deleteIfExists(folder); }
    }

    @Test public void partialChangesRespectSharedDependenciesAndIndependentSiblings() throws Exception {
        Path xml=Files.createTempFile("partial-dependency",".xml");
        try (JsmSession session=Jsm.open()) {
            String mapper="<mapper namespace='demo'><sql id='inner'>CAST(7 AS INT)</sql>"+
                    "<sql id='outer'><include refid='inner'/></sql>"+
                    "<select id='related'>SELECT <include refid='outer'/> AS [Shared]</select>"+
                    "<select id='broken'>SELECT missing_function(<include refid='inner'/>) AS [Bad]</select>"+
                    "<select id='separate'>SELECT CAST(8 AS INT) AS [Independent]</select></mapper>";
            Files.write(xml,mapper.getBytes(StandardCharsets.UTF_8));
            MigrationRequest request=MigrationRequest.builder().source(xml).from("sqlserver").to("postgresql").build();
            MigrationResult live=session.prepareApply(request);
            assertEquals(3,live.exitCode());
            assertThrows(java.io.IOException.class,()->WriteSet.collect(request,live,false));
            java.util.concurrent.atomic.AtomicInteger polls=new java.util.concurrent.atomic.AtomicInteger();
            assertThrows(java.io.InterruptedIOException.class,()->live.blockedChanges(()->{
                assertFalse(Thread.holdsLock(live));
                return polls.incrementAndGet()>1;
            }));
            java.util.Set<MigrationResult.Entry> blocked=live.blockedChanges(()->false);
            assertThrows(java.io.InterruptedIOException.class,()->live.blockedChanges(()->true));
            boolean independent=false,related=false;
            for (MigrationResult.Entry entry:live.getPlan()) {
                if (entry.queryId.endsWith("related")) related=entry.changes==0 || blocked.contains(entry);
                if (entry.queryId.endsWith("separate")) independent=entry.changes>0 && !blocked.contains(entry);
            }
            assertTrue(independent && related);
            assertTrue(live.getAssessments().stream().anyMatch(item->
                    item.queryId.endsWith("related") && item.dependencyBlocked));
            assertTrue(live.getAssessments().stream().anyMatch(item->
                    item.queryId.endsWith("separate") && !item.dependencyBlocked));
            java.io.StringWriter preview=new java.io.StringWriter();
            live.writePreview(preview);
            assertTrue(preview.toString().contains("\"Independent\""));
            assertFalse(preview.toString().contains("\"Shared\""));
            assertEquals(1,live.getIndependentReadySql());
            assertEquals(1,live.getAssessmentTotals().stream()
                    .filter(total->total.dimension==MigrationResult.Dimension.FILE)
                    .mapToLong(total->total.independentReady).sum());
            Path reports=Files.createTempDirectory("partial-reports");
            Path csv=reports.resolve("plan.csv");
            try {
                io.utililabs.jsm.report.ReportFiles.csv(csv,live);
                List<String> lines=Files.readAllLines(csv,StandardCharsets.UTF_8);
                assertTrue(lines.get(0).contains("\"의존 그룹\",\"의존 차단\""));
                for (MigrationResult.Assessment item:live.getAssessments()) {
                    if (!item.queryId.endsWith("related") && !item.queryId.endsWith("separate")) continue;
                    assertTrue(lines.stream().anyMatch(line->line.startsWith("\"PLAN\",") &&
                            line.contains("\""+item.queryId+"\"") &&
                            line.contains("\""+item.dependencyGroup+"\",\""+item.dependencyBlocked+"\"")));
                }
            } finally { Files.deleteIfExists(csv); Files.deleteIfExists(reports); }
            java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
            live.writePlan(bytes);
            for (String section:new String[]{"references","diagnostics"}) {
                com.google.gson.JsonObject document=PlanVerifier.manifest(bytes.toByteArray());
                com.google.gson.JsonObject item=document.getAsJsonArray(section).get(0).getAsJsonObject();
                item.addProperty("path","UntrustedFile");
                item.addProperty("line",9999);
                java.util.List<Diagnostic> conflicts=new java.util.ArrayList<>();
                assertEquals(PlanVerifier.Difference.valueOf(section.toUpperCase(java.util.Locale.ROOT)),
                        PlanVerifier.compare(document,request,live,conflicts));
                assertEquals(1,conflicts.size());
                assertNotEquals("UntrustedFile",conflicts.get(0).path);
                assertEquals(1,conflicts.get(0).line);
            }
        } finally { Files.deleteIfExists(xml); }
    }

    @Test public void unchangedPlansRejectStaleInputsBeforeReportingNoOp() throws Exception {
        Path sql=Files.createTempFile("replay",".sql");
        try (JsmSession session=Jsm.open()) {
            Files.write(sql,"SELECT CAST(7 AS DECIMAL(3,0)) AS n".getBytes(StandardCharsets.UTF_8));
            MigrationRequest request=MigrationRequest.builder().source(sql).from("mysql").to("postgresql").build();
            MigrationResult analysis=session.analyze(request);
            assertThrows(java.io.IOException.class,()->WriteSet.collect(request,analysis,true));
            MigrationResult live=session.prepareApply(request);
            assertTrue(WriteSet.collect(request,live,true).files.isEmpty());
            Files.write(sql,"SELECT 19 AS n".getBytes(StandardCharsets.UTF_8));
            assertEquals("SOURCE_CHANGED",assertThrows(java.io.IOException.class,
                    ()->WriteSet.collect(request,live,true)).getMessage());
        } finally { Files.deleteIfExists(sql); }
    }

    @Test public void jaaEvidenceRequiresOriginalReportAndSourceIdentity() throws Exception {
        Path sql=Files.createTempFile("jaa-source",".sql");
        try (JsmSession session=Jsm.open()) {
            Files.write(sql,"SELECT CAST(7 AS DECIMAL(3,0)) AS n".getBytes(StandardCharsets.UTF_8));
            MigrationResult result=session.analyze(MigrationRequest.builder().source(sql).from("mysql").to("postgresql").build());
            MigrationResult.Entry entry=result.getPlan().get(0);
            String hash=entry.sha256;
            String report=("{'schemaVersion':'r9','analyzerVersion':'1.0','status':'COMPLETE','records':["+
                    "{'fields':{'ENTRY_ID':'SQL-X','MODULE':'orders'},'facts':{'sqlShapes':["+
                    "{'sqlId':'SQL-X','tables':[{'table':'secret_table'}],'columns':[{'column':'secret_key'}]}]}},"+
                    "{'fields':{'ENTRY_ID':'API-X','ROW_TYPE':'API'},'facts':{'sqlCalls':[{'sqlId':'SQL-X','id':'CALL-X'}],"+
                    "'callEdges':[{'calleeId':'METHOD-X'}],'fields':[{'id':'FIELD-X'}]}}]}")
                    .replace('\'','"').replace("-X","-"+hash);
            String digest=io.utililabs.jsm.source.FileInput.hash(report.getBytes(StandardCharsets.UTF_8));
            JaaImpact.Anchor key=new JaaImpact.Anchor("SQL-"+hash,"orders",entry.path,entry.queryId,0,hash,digest);
            JaaImpact linked=result.assessJaa(report,Collections.singletonList(key));
            assertEquals("MATCHED",linked.status);
            assertTrue(linked.links.get(0).serviceCandidates.contains("METHOD-"+hash));
            assertFalse(linked.links.get(0).tableHashes.contains("secret_table"));
            java.io.ByteArrayOutputStream json=new java.io.ByteArrayOutputStream();
            result.writeReport(json,linked);
            String emitted=json.toString("UTF-8");
            assertTrue(emitted.contains("jaaImpact"));
            assertTrue(emitted.contains("METHOD-"+hash));
            assertFalse(emitted.contains("secret_table"));
            assertThrows(IllegalArgumentException.class,()->linked.requireOwner(null));
            assertEquals("REPORT_MISMATCH",result.assessJaa(report+" ",Collections.singletonList(key)).status);
            MigrationResult other=session.analyze(MigrationRequest.builder().source(sql).from("mysql").to("postgresql").build());
            assertThrows(IllegalArgumentException.class,()->other.writeReport(json,linked));
            for (String invalid:Arrays.asList("null","42","{}","{\"column\":\" \"}")) {
                String partial=report.replace("{\"column\":\"secret_key\"}",invalid);
                JaaImpact.Anchor anchor=new JaaImpact.Anchor("SQL-"+hash,"orders",entry.path,entry.queryId,0,hash,
                        FileInput.hash(partial.getBytes(StandardCharsets.UTF_8)));
                JaaImpact incomplete=result.assessJaa(partial,Collections.singletonList(anchor));
                assertEquals("PARTIAL",incomplete.status);
                assertEquals("PARTIAL_EVIDENCE",incomplete.links.get(0).status);
                assertTrue(incomplete.links.get(0).columnHashes.isEmpty());
                assertEquals(linked.links.get(0).tableHashes,incomplete.links.get(0).tableHashes);
            }
            String nativeCall=report.replace("CALL-","SQL_CALL-");
            String wrongCall=nativeCall.replace("SQL_CALL-","FIELD-");
            String brokenShapes=nativeCall.replace("\"sqlShapes\":[","\"sqlShapes\":[null,");
            String brokenEdges=nativeCall.replace("\"callEdges\":[","\"callEdges\":[false,");
            String duplicateApi=nativeCall.substring(0,nativeCall.length()-2)+","+
                    nativeCall.substring(nativeCall.indexOf("{\"fields\":{\"ENTRY_ID\":\"API-"));
            String missingCalls=duplicateApi.replaceFirst("sqlCalls","ignored");
            int lastCalls=duplicateApi.lastIndexOf("sqlCalls");
            String missingLast=duplicateApi.substring(0,lastCalls)+"ignored"+duplicateApi.substring(lastCalls+8);
            List<String> ambiguous=Arrays.asList(duplicateApi,missingCalls,missingLast);
            for (String variant:Arrays.asList(nativeCall,wrongCall,brokenShapes,brokenEdges,duplicateApi,missingCalls,missingLast)) {
                JaaImpact.Anchor anchor=new JaaImpact.Anchor("SQL-"+hash,"orders",entry.path,entry.queryId,0,hash,
                        FileInput.hash(variant.getBytes(StandardCharsets.UTF_8)));
                JaaImpact impact=result.assessJaa(variant,Collections.singletonList(anchor));
                assertEquals(variant.equals(nativeCall)?"MATCHED":"PARTIAL",impact.status);
                JaaImpact.Link link=impact.links.get(0);
                if (ambiguous.contains(variant)) {
                    assertEquals("AMBIGUOUS",link.status);
                    assertTrue(link.tableHashes.isEmpty());
                } else assertEquals(linked.links.get(0).tableHashes,link.tableHashes);
                if (variant.equals(wrongCall) || ambiguous.contains(variant)) {
                    assertTrue(link.callIds.isEmpty());
                    assertTrue(link.serviceCandidates.isEmpty());
                } else assertTrue(link.callIds.contains("SQL_CALL-"+hash));
            }
            for (String status:Arrays.asList("PARTIAL","FAILED","CANCELLED","")) {
                String raw=nativeCall.replace("COMPLETE",status);
                JaaImpact.Anchor original=new JaaImpact.Anchor("SQL-"+hash,"orders",entry.path,entry.queryId,0,hash,
                        FileInput.hash(raw.getBytes(StandardCharsets.UTF_8)));
                JaaImpact candidate=result.assessJaa(raw,Collections.singletonList(original));
                if ("PARTIAL".equals(status)) {
                    assertEquals("PARTIAL",candidate.status);
                    assertEquals("PARTIAL_EVIDENCE",candidate.links.get(0).status);
                    assertEquals(linked.links.get(0).tableHashes,candidate.links.get(0).tableHashes);
                    assertTrue(candidate.links.get(0).callIds.contains("SQL_CALL-"+hash));
                } else {
                    assertEquals("INCOMPLETE_REPORT",candidate.status);
                    assertTrue(candidate.links.isEmpty());
                }
            }
            JaaImpact duplicate=result.assessJaa(report,Arrays.asList(key,key));
            assertEquals("AMBIGUOUS",duplicate.links.get(0).status);
            assertEquals(1,duplicate.unmatchedAnchors);
            assertEquals(Long.valueOf(0),linked.unanchoredSqlUnits);
            JaaImpact.Anchor stale=new JaaImpact.Anchor("SQL-"+hash,"orders",entry.path,entry.queryId,1,hash,digest);
            JaaImpact.Link mismatch=result.assessJaa(report,Collections.singletonList(stale)).links.get(0);
            assertEquals("SOURCE_MISMATCH",mismatch.status);
            assertTrue(mismatch.callIds.isEmpty());
            assertEquals("INVALID_REPORT",result.assessJaa("{",Collections.singletonList(key)).status);
            assertEquals("UNSUPPORTED_SCHEMA",result.assessJaa(report.replace("r9","r8"),Collections.singletonList(key)).status);
        } finally { Files.deleteIfExists(sql); }
    }

    @Test public void cancelledWriteOnlyDiscardsItsOwnPrefix() throws Exception {
        Path root=Files.createTempDirectory("jsm-prefix"),target=root.resolve("draft");
        byte[] data=new byte[131072];
        try {
            java.util.concurrent.atomic.AtomicInteger calls=new java.util.concurrent.atomic.AtomicInteger();
            assertThrows(java.io.InterruptedIOException.class,()->
                    WriteJournal.store(target,data,()->calls.incrementAndGet()==3));
            assertFalse(Files.exists(target));
            Files.write(target,new byte[]{42});
            assertThrows(java.nio.file.FileAlreadyExistsException.class,()->WriteJournal.store(target,data));
            assertArrayEquals(new byte[]{42},Files.readAllBytes(target));
        } finally {
            Files.deleteIfExists(target);
            Files.delete(root);
        }
    }

    @Test public void storagePreflightRejectsImpossibleAllocationBeforeCreatingData() throws Exception {
        Path root=Files.createTempDirectory("jsm-capacity");
        try {
            WriteJournal.requireSpace(root,0);
            assertEquals("WRITE_SPACE_INSUFFICIENT",assertThrows(java.io.IOException.class,
                    ()->WriteJournal.requireSpace(root,Long.MAX_VALUE)).getMessage());
            assertEquals("WRITE_SIZE_INVALID",assertThrows(java.io.IOException.class,
                    ()->WriteJournal.requireSpace(root,-1)).getMessage());
        } finally { Files.delete(root); }
    }

    @Test public void rootIdentityDoesNotDependOnTheFirstSubdirectory() throws Exception {
        Path parent=Files.createTempDirectory("jsm-roots").toRealPath();
        Path nested=Files.createDirectory(parent.resolve("ref-1"));
        Path file=Files.createFile(nested.resolve("query.sql"));
        try {
            io.utililabs.jsm.source.SourceScope single=new io.utililabs.jsm.source.SourceScope(
                    Collections.singletonList(parent),Collections.emptyList());
            assertEquals("work-1",single.rootId("ref-1/query.sql"));
            assertEquals(file,single.resolveWork("ref-1/query.sql"));
            assertNull(single.resolveInput(null));
            assertNull(single.resolveWork("../query.sql"));
            assertFalse(io.utililabs.jsm.source.SourceScope.skippedDirectory(parent.getRoot()));
            io.utililabs.jsm.source.SourceScope pair=new io.utililabs.jsm.source.SourceScope(
                    Collections.singletonList(parent.resolve("outside.sql")),Collections.singletonList(nested));
            assertEquals(file,pair.resolveInput("ref-1/query.sql"));
            assertNull(pair.resolveWork("ref-1/query.sql"));
            assertNull(pair.resolveWork("work-2/query.sql"));
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(nested);
            Files.deleteIfExists(parent);
        }
    }

    @Test public void assessmentRetainsStaticEvidenceWithoutAnExecutablePatch() throws Exception {
        String sql="SELECT CAST(7 AS DECIMAL(2,0)) AS `k`";
        MigrationRequest request=MigrationRequest.builder().from("mysql").to("postgresql").sql(sql).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult analysis=session.analyze(request);
            MigrationResult conversion=session.convert(request);
            assertEquals(sql,analysis.getSql());
            assertTrue(analysis.getPlan().get(0).ranges.isEmpty());
            MigrationResult.Assessment row=analysis.getAssessments().get(0);
            assertEquals(MigrationResult.Difficulty.AUTOMATIC,row.difficulty);
            assertTrue(row.features.contains(SqlPlan.Feature.QUERY));
            assertTrue(row.features.contains(SqlPlan.Feature.CAST));
            assertFalse(row.rules.isEmpty());
            assertEquals(conversion.getAssessments().get(0).rules,row.rules);
            assertTrue(row.sourceCandidates.contains("mysql"));
            assertTrue(row.sourceCandidates.contains("mariadb"));
            assertFalse(row.sourceCandidates.contains("sqlserver"));
            assertSame(analysis.getAssessments(),analysis.getAssessments());
            assertEquals(1,MigrationResult.summarize(analysis.selectAssessments(
                    item->item.rules.equals(row.rules),java.util.Comparator.comparing(item->item.path)),
                    MigrationResult.Dimension.DIRECTION).get(0).sqlUnits);
            assertTrue(analysis.getAssessmentTotals().stream().anyMatch(total->
                    total.dimension==MigrationResult.Dimension.RULE && row.rules.contains(total.key)));
            assertThrows(UnsupportedOperationException.class,row.features::clear);
            MigrationResult broken=session.analyze(MigrationRequest.builder().from("mysql").to("postgresql")
                    .sql("SELECT CAST(").build());
            assertFalse(broken.getAssessments().isEmpty());
            MigrationResult.Assessment invalid=broken.getAssessments().get(0);
            assertTrue(invalid.sourceCandidates.isEmpty());
            assertFalse(invalid.guidance.isEmpty());
            assertThrows(UnsupportedOperationException.class,invalid.guidance::clear);
            assertTrue(broken.getAssessments().get(0).priority<row.priority);
            assertFalse(broken.getAssessments().get(0).reasons.isEmpty());
        }
    }

    @Test public void cancellationInsidePlanAndSnapshotParsingIsScoped() throws Exception {
        String content="{\"rows\":["+String.join(",",Collections.nCopies(1024,"{}"))+"]}";
        byte[] bytes=content.getBytes(StandardCharsets.UTF_8);
        java.util.concurrent.atomic.AtomicInteger calls=new java.util.concurrent.atomic.AtomicInteger();
        assertEquals("CANCELLED",assertThrows(java.io.IOException.class,
                ()->PlanVerifier.manifest(bytes,()->calls.incrementAndGet()>=3)).getMessage());
        assertEquals(1024,PlanVerifier.manifest(bytes).getAsJsonArray("rows").size());
        calls.set(0);
        DialectProfile db=new DialectProfile(Dialect.POSTGRESQL,"16");
        assertEquals("CANCELLED",assertThrows(IllegalArgumentException.class,
                ()->SchemaCatalog.read(content,db,true,()->calls.incrementAndGet()>=3)).getMessage());
        assertNotNull(SchemaCatalog.read("CREATE TABLE t(id INT)",db,false,()->false));
    }

    @Test public void editProofIncludesRangeRuleContractsAndBothPayloads() {
        Span range=new Span(4,5);
        TextEdit edit=new TextEdit(range,"X","Y","rule","a","b");
        MigrationResult.Change proof=new MigrationResult.Change(edit,new Span(7,8));
        assertTrue(proof.matches(edit));
        assertFalse(proof.matches(new TextEdit(new Span(5,6),"X","Y","rule","a","b")));
        assertFalse(proof.matches(new TextEdit(range,"x","Y","rule","a","b")));
        assertFalse(proof.matches(new TextEdit(range,"X","y","rule","a","b")));
        assertFalse(proof.matches(new TextEdit(range,"X","Y","other","a","b")));
        assertFalse(proof.matches(new TextEdit(range,"X","Y","rule","a","c")));
        assertFalse(proof.matches(new TextEdit(range,"X","Y","rule","c","b")));
    }

    @Test public void recoveryDoesNotAnnounceAnUnperformedSqlInventory() throws Exception {
        Path root=Files.createTempDirectory("recovery-events");
        List<MigrationProgress> events=new ArrayList<>();
        try (JsmSession session=Jsm.open()) {
            MigrationRequest request=MigrationRequest.builder().source(root).from("sqlserver").to("postgresql")
                    .progressListener(events::add).build();
            session.recover(new RecoverRequest(root.resolve("missing.journal"),request));
            assertTrue(events.size()>=2);
            assertEquals(MigrationProgress.Stage.RECOVERY,events.get(0).stage);
            assertEquals(MigrationProgress.Stage.FINALIZATION,events.get(events.size()-1).stage);
            for (MigrationProgress event:events) {
                assertEquals(2,event.stageCount);
                assertEquals(-1,event.totalSql);
                assertEquals(-1,event.percent);
            }
        } finally { Files.deleteIfExists(root); }
    }

    @Test public void preparedApplyKeepsCountsEvenWhenPlanPreflightFails() throws Exception {
        Path root=Files.createTempDirectory("prepared-events"),file=root.resolve("one.sql");
        List<MigrationProgress> events=new ArrayList<>();
        try (JsmSession session=Jsm.open()) {
            Files.write(file,"SELECT CAST(7 AS INT) AS [Item]".getBytes(StandardCharsets.UTF_8));
            MigrationRequest request=MigrationRequest.builder().source(file).from("sqlserver").fromVersion("2022")
                    .to("postgresql").toVersion("16").progressListener(events::add).build();
            MigrationResult prepared=session.prepareApply(request);
            assertEquals(1,prepared.progress.ready);
            events.clear();
            session.apply(new ApplyRequest(root.resolve("missing.json"),request,false,false),prepared);
            assertTrue(events.size()>=2);
            assertEquals(MigrationProgress.Stage.APPLICATION,events.get(0).stage);
            assertEquals(1,events.get(0).stageNumber);
            assertEquals(MigrationProgress.Stage.FINALIZATION,events.get(events.size()-1).stage);
            for (MigrationProgress event:events) {
                assertEquals(2,event.stageCount);
                assertEquals(1,event.ready);
                assertEquals(1,event.completedFiles);
                assertEquals(1,event.totalSql);
                assertEquals(100,event.sqlPercent());
            }
        } finally { Files.deleteIfExists(file); Files.deleteIfExists(root); }
    }

    @Test public void integratedSqlProgressWaitsForEveryContainerBoundary() throws Exception {
        try (JsmSession session=Jsm.open();
             ProgressTracker tracker=new ProgressTracker(session,null,null,false)) {
            tracker.analysis(3);
            for (String file:Arrays.asList("first.sql","other.sql","mapper.xml")) tracker.admit(file);
            tracker.foundSql("first.sql",4,false);
            tracker.processedSql("first.sql");
            tracker.containerSql("mapper.xml",2);
            tracker.foundSql("other.sql",2,false);
            assertEquals(-1,new MigrationProgress(tracker,"","","").sqlPercent());
            tracker.done("mapper.xml");
            MigrationProgress active=new MigrationProgress(tracker,"first.sql","SQL","");
            assertEquals(8,active.totalSql);
            assertEquals(37,active.sqlPercent());
            assertEquals(33,active.percent);
            tracker.incompleteSql("other.sql");
            assertEquals(-1,new MigrationProgress(tracker,"","","").sqlPercent());
            assertEquals(-1,tracker.finish().totalSql);
        }
    }

    @Test public void replayFreezesOnlyCompleteAnalysisCounts() throws Exception {
        try (JsmSession session=Jsm.open();
             ProgressTracker tracker=new ProgressTracker(session,null,null,true)) {
            tracker.containerSql(2);
            tracker.foundSql(2,false);
            tracker.processedSql();
            assertEquals(-1,tracker.analysisSnapshot().totalSql);
            tracker.processedSql();
            assertEquals(4,tracker.analysisSnapshot().totalSql);
            tracker.verification();
            tracker.incompleteSql();
            assertEquals(-1,tracker.finish().totalSql);
        }
    }

    @Test public void parallelFilesPreservePlanReferenceAndDiagnosticOrder() throws Exception {
        Path root=Files.createTempDirectory("jsm-order");
        Map<String,String> files=new LinkedHashMap<>();
        files.put("b.xml","<mapper namespace='b'><select id='read'>SELECT <include refid='shared.key'/> AS [K]</select></mapper>");
        files.put("shared.xml","<mapper namespace='shared'><sql id='key'>CAST(7 AS INT)</sql></mapper>");
        files.put("a.xml","<mapper namespace='a'><select id='read'>SELECT <include refid='shared.key'/> AS [A]</select></mapper>");
        files.put("error.sql","-- 검토\r\nSELECT (");
        files.put("valid.sql","SELECT CAST(4 AS INT) AS [B]");
        try (JsmSession session=Jsm.open()) {
            for (Map.Entry<String,String> input:files.entrySet())
                Files.write(root.resolve(input.getKey()),input.getValue().getBytes(StandardCharsets.UTF_8));
            String prior=null;
            com.google.gson.Gson json=new com.google.gson.Gson();
            for (int workers:new int[]{1,4}) {
                MigrationRequest request=MigrationRequest.builder().source(root).from("sqlserver").to("postgresql")
                        .limits(Limits.builder().threads(workers).build()).build();
                MigrationResult result=session.convert(request);
                assertFalse(result.getReferences().isEmpty());
                assertFalse(result.getDiagnostics().isEmpty());
                assertTrue(result.getPlan().stream().anyMatch(e->e.path.endsWith("valid.sql") && e.changes>0));
                String observed=json.toJson(Arrays.asList(result.getPlan(),result.getReferences(),result.getDiagnostics()));
                if (prior!=null) assertEquals(prior,observed);
                prior=observed;
            }
        } finally {
            for (String name:files.keySet()) Files.deleteIfExists(root.resolve(name));
            Files.deleteIfExists(root);
        }
    }

    @Test public void unchangedSetOperationsRetainNativeEvidenceWithoutAnEditRule() throws Exception {
        String row="SELECT CAST(1 AS DECIMAL(4,0)) AS n";
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().from("postgresql").fromVersion("16")
                    .to("mariadb").toVersion("10.11").sql(row+" EXCEPT ALL "+row).build());
            assertTrue(result.getRuleEvidence().isEmpty());
            assertEquals(1,result.getNativeChecks().stream().filter(check->check.feature.name().equals("SET_ALL") &&
                    check.sourceSupport.equals("ALLOWED") && check.targetSupport.equals("ALLOWED")).count());
        }
    }

    @Test public void streamedEvidencePreservesNullsAndUnescapedUnicode() {
        com.google.gson.JsonObject document=new com.google.gson.JsonObject();
        document.addProperty("message","<xml> & '한글' = \u2028");
        document.add("absent",com.google.gson.JsonNull.INSTANCE);
        assertEquals(io.utililabs.jsm.source.FileInput.hash(document.toString().getBytes(StandardCharsets.UTF_8)),
                VerificationResult.Evidence.hash(document));
    }

    @Test public void streamedIdentityPreservesTheExistingCanonicalBytes() throws Exception {
        com.google.gson.Gson gson=new com.google.gson.Gson();
        try (JsmSession session=Jsm.open()) {
            for (String sql:Arrays.asList("SELECT CAST(7 AS DECIMAL(2,0)) AS n","SELECT (")) {
                MigrationResult live=session.convert(MigrationRequest.builder().from("mysql").to("postgresql").sql(sql).build());
                com.google.gson.JsonObject identity=new com.google.gson.JsonObject();
                String version=Jsm.class.getPackage().getImplementationVersion();
                identity.addProperty("version",version==null?"development":version);
                identity.addProperty("configurationHash",live.configurationHash);
                identity.add("roots",gson.toJsonTree(live.getRoots()));
                identity.add("sources",gson.toJsonTree(live.getSources()));
                identity.add("referenceRoots",gson.toJsonTree(live.getReferenceRoots()));
                identity.add("fileTypes",gson.toJsonTree(live.getFileTypes()));
                if (!live.getSourceProfiles().isEmpty()) identity.add("sourceProfiles",gson.toJsonTree(live.getSourceProfiles()));
                if (!live.getStatementSourceProfiles().isEmpty())
                    identity.add("statementSourceProfiles",gson.toJsonTree(live.getStatementSourceProfiles()));
                identity.add("entries",gson.toJsonTree(live.getPlan()));
                identity.add("references",gson.toJsonTree(live.getReferences()));
                identity.add("diagnostics",gson.toJsonTree(live.getDiagnostics()));
                assertEquals(VerificationResult.Evidence.hash(identity),PlanVerifier.planId(live));
            }
        }
    }

    @Test public void reportFilesRejectBroadenedPermissions() throws Exception {
        Path directory=Files.createTempDirectory("jsm-output-file").toRealPath();
        Path file=directory.resolve("report.json");
        try {
            try (java.nio.channels.FileChannel channel=io.utililabs.jsm.source.LocalOutput.createFile(file)) {
                assertTrue(channel.isOpen());
            }
            io.utililabs.jsm.source.LocalOutput.requirePrivateFile(file);
            if (Files.getFileAttributeView(file,java.nio.file.attribute.PosixFileAttributeView.class)!=null) {
                Files.setPosixFilePermissions(file,java.nio.file.attribute.PosixFilePermissions.fromString("rw-r-----"));
                assertEquals("PRIVATE_OUTPUT_PERMISSIONS_UNAVAILABLE",assertThrows(java.io.IOException.class,
                        ()->io.utililabs.jsm.source.LocalOutput.requirePrivateFile(file)).getMessage());
            }
            assertThrows(java.io.IOException.class,()->io.utililabs.jsm.source.LocalOutput.requirePrivateDirectory(file));
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(directory);
        }
    }

    @Test public void outputPermissionsAreVerifiedAgainBeforePublication() throws Exception {
        Path root=Files.createTempDirectory("jsm-private-output").toRealPath();
        Path child=root.resolve("result");
        try {
            io.utililabs.jsm.source.LocalOutput.createDirectory(child);
            io.utililabs.jsm.source.LocalOutput.requirePrivateDirectory(child);
            if (Files.getFileAttributeView(child,java.nio.file.attribute.PosixFileAttributeView.class)!=null) {
                Files.setPosixFilePermissions(child,java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-x---"));
            } else {
                java.nio.file.attribute.AclFileAttributeView acl=Files.getFileAttributeView(child,
                        java.nio.file.attribute.AclFileAttributeView.class);
                java.nio.file.attribute.AclEntry owner=java.nio.file.attribute.AclEntry.newBuilder()
                        .setType(java.nio.file.attribute.AclEntryType.ALLOW).setPrincipal(acl.getAcl().get(0).principal())
                        .setPermissions(java.util.EnumSet.allOf(java.nio.file.attribute.AclEntryPermission.class)).build();
                acl.setAcl(Collections.singletonList(owner));
            }
            assertEquals("PRIVATE_OUTPUT_PERMISSIONS_UNAVAILABLE",assertThrows(java.io.IOException.class,
                    ()->io.utililabs.jsm.source.LocalOutput.requirePrivateDirectory(child)).getMessage());
        } finally {
            Files.deleteIfExists(child);
            Files.deleteIfExists(root);
        }
    }

    @Test public void dirtyCoordinatesUseTheConfiguredEncodingAndHonorCancellation() throws Exception {
        String text="한글\r\nSELECT 1\n";
        byte[] original=text.getBytes(java.nio.charset.Charset.forName("EUC-KR"));
        WriteTransaction.requireGitLines(original,text,()->false);
        assertThrows(java.io.InterruptedIOException.class,()->WriteTransaction.requireGitLines(original,text,()->true));
        for (byte[] invalid:Arrays.asList(text.getBytes(StandardCharsets.UTF_16LE),
                "one\n".getBytes(StandardCharsets.UTF_8),"one\ntwo\nthree".getBytes(StandardCharsets.UTF_8))) {
            assertEquals("GIT_DIRTY_COORDINATE_UNAVAILABLE",assertThrows(java.io.IOException.class,
                    ()->WriteTransaction.requireGitLines(invalid,text,()->false)).getMessage());
        }
    }

    @Test public void streamedGitCoordinatesKeepNoContentAndRejectBrokenHeaders() throws Exception {
        WriteTransaction.HunkHeaders headers=new WriteTransaction.HunkHeaders();
        String patch="diff --git a/test b/test\n@@ -1,0 +2 @@ 민감\n+@@ -7 +8 @@\n@@ -3 +4 @@\n-old\n+new\n";
        for (byte item:patch.getBytes(java.nio.charset.Charset.forName("EUC-KR")))
            headers.accept(new byte[]{item},1);
        assertEquals("@@ -1,0 +2 @@\n@@ -3 +4 @@\n",headers.finish());
        for (String invalid:Arrays.asList("@@ -1 +", "@@ invalid @@\n","@@ -0,0 +1,2 @\n")) {
            byte[] bytes=invalid.getBytes(StandardCharsets.US_ASCII);
            assertThrows(java.io.IOException.class,()->{
                WriteTransaction.HunkHeaders damaged=new WriteTransaction.HunkHeaders();
                damaged.accept(bytes,bytes.length);
                damaged.finish();
            });
        }
        java.util.concurrent.atomic.AtomicInteger polls=new java.util.concurrent.atomic.AtomicInteger();
        assertThrows(java.io.InterruptedIOException.class,()->WriteTransaction.validateDirtyRanges(
                new String(new char[131072]),null,null,Collections.emptyList(),()->polls.incrementAndGet()==3));
    }

    @Test public void stagedAndWorkingHunksProtectIndependentCoordinates() throws Exception {
        String text="first\nadded\nsecond\nthird\nfourth\n";
        String inserted="@@ -1,0 +2 @@\n+added\n";
        String staged="@@ -2 +2 @@\n-old\n+second\n";
        for (String name:Arrays.asList("first","added","second","third","fourth")) {
            int index=text.indexOf(name);
            List<TextEdit> changes=Collections.singletonList(new TextEdit(new Span(index,index+name.length()),name,"x","fixture"));
            if (name.equals("second") || name.equals("added"))
                assertEquals("GIT_PATCH_OVERLAP",assertThrows(java.io.IOException.class,
                        ()->WriteTransaction.validateDirtyRanges(text,inserted,staged,changes)).getMessage());
            else WriteTransaction.validateDirtyRanges(text,inserted,staged,changes);
        }
        List<TextEdit> third=Collections.singletonList(new TextEdit(new Span(text.indexOf("third"),text.indexOf("third")+5),
                "third","x","fixture"));
        String removed="@@ -1 +0,0 @@\n-deleted\n";
        assertEquals("GIT_PATCH_OVERLAP",assertThrows(java.io.IOException.class,
                ()->WriteTransaction.validateDirtyRanges(text,removed,"@@ -5 +5 @@\n-old\n+third\n",third)).getMessage());
        WriteTransaction.validateDirtyRanges(text,null,staged,third);
        for (String bad:Arrays.asList("Binary files differ","@@ -1 +1000 @@","@@ -999999999999 +1 @@","@@ -1 +3 @@"))
            assertEquals("GIT_DIRTY_COORDINATE_UNAVAILABLE",assertThrows(java.io.IOException.class,
                    ()->WriteTransaction.validateDirtyRanges(text,bad,null,third)).getMessage());
    }

    @Test public void artifactReadsRequireStableRegularFiles() throws Exception {
        Path root=Files.createTempDirectory("jsm-stable");
        Path file=root.resolve("plan.json");
        try {
            assertEquals("SOURCE_IDENTITY_UNAVAILABLE",assertThrows(java.io.IOException.class,
                    ()->PlanVerifier.read(root)).getMessage());
            Files.write(file,new byte[]{1,2});
            java.nio.file.attribute.BasicFileAttributes discovered=WriteSet.identity(file);
            Files.write(file,new byte[]{1,2,3});
            assertEquals("SOURCE_CHANGED",assertThrows(java.io.IOException.class,
                    ()->WriteSet.unchanged(file,128,discovered)).getMessage());
            assertArrayEquals(new byte[]{1,2,3},PlanVerifier.read(file));
            assertThrows(java.io.InterruptedIOException.class,()->PlanVerifier.read(file,()->true));
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(root);
        }
    }

    @Test public void backupAndCandidateMustBothBeRecoverableBeforeArming() throws Exception {
        Path dir=journalDirectory("jsm-backup");
        byte[] before="before".getBytes(StandardCharsets.UTF_8),after="after".getBytes(StandardCharsets.UTF_8);
        String original=io.utililabs.jsm.source.FileInput.hash(before);
        String result=io.utililabs.jsm.source.FileInput.hash(after);
        WriteJournal.Record record=new WriteJournal.Record("file.sql",original,result,
                java.nio.file.attribute.FileTime.fromMillis(1000),null);
        WriteJournal journal=WriteJournal.prepare(dir,UUID.randomUUID(),result,Collections.singletonList(record));
        try {
            Files.write(journal.original(0),before);
            Files.write(journal.candidate(0),after);
            journal.requireRecoveryData(()->false);
            for (Path path:Arrays.asList(journal.original(0),journal.candidate(0))) {
                Files.write(path,new byte[]{0});
                assertEquals("SOURCE_OR_BACKUP_HASH_MISMATCH",assertThrows(java.io.IOException.class,
                        ()->journal.requireRecoveryData(()->false)).getMessage());
                Files.write(path,path.equals(journal.original(0))?before:after);
            }
            assertEquals("",journal.state());
            assertEquals(journal.authority(),WriteJournal.read(journal.manifest()).authority());
        } finally {
            Files.deleteIfExists(journal.candidate(0));
            Files.deleteIfExists(journal.original(0));
            Files.deleteIfExists(journal.manifest());
            Files.deleteIfExists(dir);
        }
    }

    private static Path journalDirectory(String name) throws java.io.IOException {
        Path dir=Files.createTempDirectory(name).toRealPath();
        boolean secure;
        try (java.nio.file.DirectoryStream<Path> entries=Files.newDirectoryStream(dir)) {
            secure=entries instanceof java.nio.file.SecureDirectoryStream;
        }
        if (!secure) Files.delete(dir);
        org.junit.Assume.assumeTrue("Requires secure journal directory operations",secure);
        return dir;
    }

    @Test public void journalTransitionsKeepTheLastPublishedCursorOnFailure() throws Exception {
        Path dir=journalDirectory("jsm-state");
        String before=FileInput.hash(new byte[]{1}),after=FileInput.hash(new byte[]{2});
        WriteJournal.Record record=new WriteJournal.Record("file.sql",before,after,
                java.nio.file.attribute.FileTime.fromMillis(1000),null);
        WriteJournal journal=WriteJournal.prepare(dir,UUID.randomUUID(),after,Collections.singletonList(record));
        try {
            journal.arm(0);
            assertEquals("PREPARED:0",journal.state());
            assertThrows(java.io.IOException.class,()->journal.arm(2));
            assertEquals("PREPARED:0",journal.state());
            journal.arm(1);
            assertEquals("PREPARED:1",journal.state());
            journal.mark("COMMITTED");
            assertEquals("COMMITTED",journal.state());
            assertEquals(journal.authority(),WriteJournal.read(journal.manifest()).authority());
            try (java.nio.file.DirectoryStream<Path> drafts=Files.newDirectoryStream(dir,"state-*.tmp")) {
                assertFalse(drafts.iterator().hasNext());
            }
        } finally {
            Files.deleteIfExists(dir.resolve("state"));
            Files.deleteIfExists(journal.manifest());
            Files.deleteIfExists(dir);
        }
    }

    @Test public void journalAuthorityBindsTheParsedManifestBytes() throws Exception {
        Path dir=journalDirectory("jsm-manifest");
        Path manifest=dir.resolve("journal.json");
        try {
            String before=String.join("",Collections.nCopies(64,"a"));
            String after=String.join("",Collections.nCopies(64,"b"));
            WriteJournal.Record record=new WriteJournal.Record("query.sql",before,after,
                    java.nio.file.attribute.FileTime.fromMillis(42),before);
            WriteJournal prepared=WriteJournal.prepare(dir,UUID.randomUUID(),after,Collections.singletonList(record));
            WriteJournal parsed=WriteJournal.read(manifest);
            assertEquals(prepared.authority(),parsed.authority());
            String text=new String(Files.readAllBytes(manifest),StandardCharsets.UTF_8);
            Files.write(manifest,(text+" ").getBytes(StandardCharsets.UTF_8));
            assertEquals("JOURNAL_AUTHORITY_MISMATCH",assertThrows(java.io.IOException.class,parsed::authority).getMessage());
            assertThrows(java.io.IOException.class,prepared::authority);
            Files.write(manifest,text.replace("\"schemaVersion\":1","\"schemaVersion\":1.0000000000000000001")
                    .getBytes(StandardCharsets.UTF_8));
            assertEquals("JOURNAL_FORMAT_INVALID",assertThrows(java.io.IOException.class,()->WriteJournal.read(manifest)).getMessage());
        } finally {
            Files.deleteIfExists(manifest);
            Files.deleteIfExists(dir);
        }
    }

    @Test public void fragmentDefinitionsDoNotInflateStatementTotals() throws Exception {
        Path mapper=Files.createTempFile("jsm-definition",".xml");
        try (JsmSession session=Jsm.open()) {
            String xml="<mapper namespace='data'><sql id='col'>CAST(1 AS DECIMAL(2,0)) AS n</sql>"+
                    "<select id='read'>SELECT <include refid='col'/></select>"+
                    "<sql id='orphan'>unused</sql></mapper>";
            Files.write(mapper,xml.getBytes(StandardCharsets.UTF_8));
            MigrationResult result=session.convert(MigrationRequest.builder().source(mapper)
                    .from("mysql").to("postgresql").build());
            assertEquals(1,result.sqlCoverage.identified);
            assertEquals(1,result.progress.totalSql);
            assertTrue(result.progress.review>0);
            assertEquals(2,result.getAssessmentTotals().stream()
                    .filter(total->total.dimension==MigrationResult.Dimension.FILE)
                    .mapToLong(total->total.definitions).sum());
            assertTrue(result.getPlan().stream().filter(entry->entry.sharedDefinition)
                    .allMatch(entry->entry.sqlUnits==0 && entry.changes==0));
        } finally { Files.deleteIfExists(mapper); }
    }

    @Test public void replayLocatesTheFirstLiveDifferenceWithoutEchoingStoredData() throws Exception {
        Path root=Files.createTempDirectory("jsm-replay-location");
        Path source=root.resolve("queries.sql"),plan=root.resolve("plan.json");
        try (JsmSession session=Jsm.open()) {
            String sql="SELECT CAST(1 AS DECIMAL(2,0)) AS n;\r\nSELECT CAST(2 AS DECIMAL(2,0)) AS n;";
            Files.write(source,sql.getBytes(StandardCharsets.UTF_8));
            MigrationRequest request=MigrationRequest.builder().source(source).from("mysql").to("postgresql").build();
            MigrationResult live=session.convert(request);
            java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
            live.writePlan(bytes);
            com.google.gson.JsonObject document=PlanVerifier.manifest(bytes.toByteArray());
            com.google.gson.JsonArray features=document.getAsJsonArray("statementFeatures");
            com.google.gson.JsonElement original=features.set(1,new com.google.gson.JsonPrimitive("PrivateFeature"));
            Files.write(plan,document.toString().getBytes(StandardCharsets.UTF_8));
            VerificationResult featureMismatch=session.verify(new VerifyRequest(plan,request));
            assertEquals("MISMATCH",featureMismatch.verification);
            assertEquals(2,featureMismatch.unverifiedLocations.get(0).line);
            features.set(1,original);
            com.google.gson.JsonObject changed=document.getAsJsonArray("entries").get(1).getAsJsonObject();
            changed.addProperty("path","PrivatePath");
            changed.addProperty("queryId","PrivateQuery");
            Files.write(plan,document.toString().getBytes(StandardCharsets.UTF_8));
            VerificationResult result=session.verify(new VerifyRequest(plan,request));
            assertEquals("MISMATCH",result.verification);
            VerificationResult.Location location=result.unverifiedLocations.get(0);
            assertEquals("PLAN_ENTRY_MISMATCH",location.code);
            assertEquals(live.getPlan().get(1).queryId,location.queryId);
            assertEquals(live.getPlan().get(1).path,location.path);
            assertEquals(2,location.line);
            assertFalse(new com.google.gson.Gson().toJson(result).contains("Private"));
            ApplyResult blocked=session.apply(new ApplyRequest(plan,request,true,false));
            assertEquals("MISMATCH",blocked.status);
            assertEquals(0,blocked.affectedFiles);
            assertEquals(location.path,blocked.replayLocation.path);
            assertEquals(location.queryId,blocked.replayLocation.queryId);
            assertEquals(location.line,blocked.replayLocation.line);
            assertEquals(sql,new String(Files.readAllBytes(source),StandardCharsets.UTF_8));
        } finally {
            Files.deleteIfExists(plan);
            Files.deleteIfExists(source);
            Files.deleteIfExists(root);
        }
    }

    @Test public void savedExpressionProofRejectsEitherEditedDomain() throws Exception {
        Path file=Files.createTempFile("jsm-typed-proof",".sql");
        try (JsmSession session=Jsm.open()) {
            Files.write(file,"SELECT CAST(-9 & 15 AS DECIMAL(5,0)) AS x".getBytes(StandardCharsets.UTF_8));
            MigrationRequest request=MigrationRequest.builder().source(file).from("postgresql").fromVersion("16")
                    .to("oracle").toVersion("19c").build();
            MigrationResult live=session.convert(request);
            java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
            live.writePlan(bytes);
            com.google.gson.JsonObject plan=PlanVerifier.manifest(bytes.toByteArray());
            assertEquals(PlanVerifier.Difference.NONE,PlanVerifier.compare(plan,request,live));
            int checked=0;
            for (com.google.gson.JsonElement entry:plan.getAsJsonArray("entries"))
                for (com.google.gson.JsonElement range:entry.getAsJsonObject().getAsJsonArray("ranges")) {
                    com.google.gson.JsonObject edit=range.getAsJsonObject();
                    if (!"function.integer-bitwise".equals(edit.get("rule").getAsString())) continue;
                    for (String field:new String[]{"sourceContract","targetContract"}) {
                        com.google.gson.JsonElement original=edit.get(field);
                        assertTrue(original.getAsString().contains("BIT_AND("));
                        edit.addProperty(field,"invalid");
                        assertEquals(field,PlanVerifier.Difference.ENTRIES,PlanVerifier.compare(plan,request,live));
                        edit.add(field,original);
                        checked++;
                    }
                }
            assertTrue(checked>=2);
        } finally { Files.deleteIfExists(file); }
    }

    @Test public void savedVersionEvidenceMustMatchEachLiveDirection() throws Exception {
        Path file=Files.createTempFile("jsm-native-check",".sql");
        try (JsmSession session=Jsm.open()) {
            Files.write(file,"WITH q AS (SELECT 1 AS n) SELECT n FROM q".getBytes(StandardCharsets.UTF_8));
            MigrationRequest request=MigrationRequest.builder().source(file).from("mysql").fromVersion("8.0")
                    .to("postgresql").toVersion("16").build();
            MigrationResult live=session.convert(request);
            java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
            live.writePlan(bytes);
            com.google.gson.JsonObject plan=PlanVerifier.manifest(bytes.toByteArray());
            assertEquals(PlanVerifier.Difference.NONE,PlanVerifier.compare(plan,request,live));
            com.google.gson.JsonObject check=plan.getAsJsonArray("nativeChecks").get(0).getAsJsonObject();
            for (String field:new String[]{"sourceSupport","targetSupport","sourceCondition","targetCondition","relatedRuleIds","grammarTestIds"}) {
                com.google.gson.JsonElement original=check.get(field);
                check.addProperty(field,"changed");
                assertEquals(field,PlanVerifier.Difference.RULES,PlanVerifier.compare(plan,request,live));
                check.add(field,original);
            }
            plan.getAsJsonArray("nativeChecks").remove(0);
            assertEquals(PlanVerifier.Difference.RULES,PlanVerifier.compare(plan,request,live));
        } finally { Files.deleteIfExists(file); }
    }

    @Test public void planCoverageIsCheckedAgainstLiveEntries() throws Exception {
        Path file=Files.createTempFile("jsm-coverage-input",".sql");
        try (JsmSession session=Jsm.open()) {
            Files.write(file,"SELECT CAST(1 AS DECIMAL(2,0)) AS n;".getBytes(StandardCharsets.UTF_8));
            MigrationRequest request=MigrationRequest.builder().source(file).from("mysql").to("postgresql").build();
            MigrationResult live=session.convert(request);
            java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream();
            live.writePlan(out);
            com.google.gson.JsonObject plan=PlanVerifier.manifest(out.toByteArray());
            assertEquals(PlanVerifier.Difference.NONE,PlanVerifier.compare(plan,request,live));
            com.google.gson.JsonObject counts=plan.getAsJsonObject("sqlCoverage");
            assertEquals(1,counts.get("identified").getAsInt());
            counts.addProperty("identified",0);
            assertEquals(PlanVerifier.Difference.ENTRIES,PlanVerifier.compare(plan,request,live));
            counts.addProperty("identified",1);
            counts.remove("unresolvedUnits");
            assertEquals(PlanVerifier.Difference.ENTRIES,PlanVerifier.compare(plan,request,live));
            plan.remove("sqlCoverage");
            assertEquals(PlanVerifier.Difference.NONE,PlanVerifier.compare(plan,request,live));
        } finally { Files.deleteIfExists(file); }
    }

    @Test public void scopedEvidenceSharesSchemaSelectionAndRedactsSelectors() {
        Path root=java.nio.file.Paths.get("PrivateWork");
        DialectProfile base=new DialectProfile(Dialect.MYSQL,"8.0");
        DialectProfile other=new DialectProfile(Dialect.MARIADB,"10.11");
        MigrationRequest request=MigrationRequest.builder().from("mysql").fromVersion("8.0").to("postgresql")
                .sources(Collections.singletonList(root)).sourceSchema(root.resolve("PrivateDDL.sql"))
                .sourceProfile(SourceProfile.files("PrivateA.sql",base))
                .sourceProfile(SourceProfile.files("PrivateB.xml",other).mapper("PrivateMapper","PrivateSelect"))
                .sourceProfile(SourceProfile.files("PrivateC.xml",other).inRoot(root)
                        .withSchema(root.resolve("PrivateSnapshot.json"))).build();
        Map<String,String> inputs=VerificationResult.inputs(request);
        assertEquals("INHERITED",inputs.get("sourceProfile.1.schema"));
        assertEquals("mariadb@10.11",inputs.get("sourceProfile.2.dialect"));
        assertEquals("QUERY",inputs.get("sourceProfile.2.scope"));
        assertEquals("ABSENT",inputs.get("sourceProfile.2.schema"));
        assertEquals("SELECTED",inputs.get("sourceProfile.3.root"));
        assertEquals("LOCAL_SNAPSHOT",inputs.get("sourceProfile.3.schema"));
        assertFalse(inputs.toString().contains("Private"));
    }

    @Test public void staticInputsExposeOnlyTheDeclaredProfileKeys() {
        java.util.Map<String,String> profile=new java.util.LinkedHashMap<>();
        profile.put("timezone","PrivateRegion");
        profile.put("locale","PrivateLocale");
        MigrationRequest request=MigrationRequest.builder().from("mysql").to("postgresql")
                .sql("SELECT 1").sessionProfiles(profile,Collections.emptyMap()).build();
        java.util.Map<String,String> inputs=VerificationResult.inputs(request);
        assertEquals("locale,timezone",inputs.get("sourceSessionConstraints"));
        assertEquals("",inputs.get("targetSessionConstraints"));
        assertEquals("NOT_PERFORMED",inputs.get("databaseExecution"));
        assertFalse(inputs.toString().contains("Private"));
        assertFalse(inputs.containsValue("SELECT 1"));
    }

    @Test public void rewrittenReportWithStableIdentityCannotEscapeReplay() throws Exception {
        Path directory=Files.createTempDirectory("jsm-evidence-update");
        Path report=directory.resolve("verification-update.json");
        String original="{\"planHash\":\"a\",\"verification\":\"MISMATCH\"}";
        String sql="SELECT CAST(7 AS DECIMAL(2,0)) AS n";
        try (JsmSession session=Jsm.open()) {
            Files.write(report,original.getBytes(StandardCharsets.UTF_8));
            java.nio.file.attribute.FileTime timestamp=Files.getLastModifiedTime(report);
            MigrationResult live=session.convert(MigrationRequest.builder().from("mysql").to("postgresql").sql(sql).build());
            java.util.concurrent.atomic.AtomicInteger polls=new java.util.concurrent.atomic.AtomicInteger();
            MigrationRequest request=MigrationRequest.builder().from("mysql").to("postgresql").sql(sql).cancelled(()->{
                StackTraceElement[] trace=Thread.currentThread().getStackTrace();
                for (int i=1;i<trace.length;i++) {
                    if (!trace[i].getMethodName().equals("requireApplicableVerification") ||
                            !trace[i-1].getMethodName().equals("requireActive")) continue;
                    if (polls.incrementAndGet()==3) try {
                        Files.write(report,original.replace("\"a\"","\"b\"").getBytes(StandardCharsets.UTF_8));
                        Files.setLastModifiedTime(report,timestamp);
                    } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
                }
                return false;
            }).build();
            assertEquals("VERIFICATION_EVIDENCE_INVALID",assertThrows(java.io.IOException.class,
                    ()->PlanVerifier.requireApplicableVerification(directory,"b",live,request)).getMessage());
            assertEquals(3,polls.get());
        } finally {
            Files.deleteIfExists(report);
            Files.deleteIfExists(directory);
        }
    }

    @Test public void verificationInventoryCannotGainAReportDuringReplay() throws Exception {
        Path directory=Files.createTempDirectory("jsm-replay-evidence");
        Path added=directory.resolve("verification-late.json");
        java.util.concurrent.atomic.AtomicInteger polls=new java.util.concurrent.atomic.AtomicInteger();
        MigrationRequest request=MigrationRequest.builder().from("mysql").to("postgresql")
                .sql("SELECT CAST(7 AS DECIMAL(2,0)) AS n").cancelled(()->{
                    if (polls.incrementAndGet()==2) {
                        try { Files.write(added,"{}".getBytes(StandardCharsets.UTF_8)); }
                        catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
                    }
                    return false;
                }).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult live=session.convert(MigrationRequest.builder().from("mysql").to("postgresql")
                    .sql("SELECT CAST(7 AS DECIMAL(2,0)) AS n").build());
            String id=PlanVerifier.planId(live);
            assertEquals("VERIFICATION_EVIDENCE_INVALID",assertThrows(java.io.IOException.class,
                    ()->PlanVerifier.requireApplicableVerification(directory,id,live,request)).getMessage());
        } finally {
            Files.deleteIfExists(added);
            Files.deleteIfExists(directory);
        }
    }

    @Test public void validChecksumCannotReplaceLiveCoverage() throws Exception {
        MigrationRequest request=MigrationRequest.builder().from("mysql").to("postgresql")
                .sql("SELECT CAST(7 AS DECIMAL(2,0)) AS n").build();
        Path directory=Files.createTempDirectory("jsm-coverage");
        Path report=directory.resolve("verification-bound.json");
        try (JsmSession session=Jsm.open()) {
            MigrationResult live=session.convert(request);
            assertEquals(0,live.exitCode());
            String id=PlanVerifier.planId(live);
            for (int count:new int[]{1,0,2}) {
                VerificationResult result=new VerificationResult("PASSED","",id,true,count,Collections.emptyMap())
                        .withEvidence(id,live.configurationHash,PlanVerifier.schemaIdentity(request,live));
                Files.write(report,new com.google.gson.Gson().toJson(result).getBytes(StandardCharsets.UTF_8));
                if (count==1) {
                    PlanVerifier.requireApplicableVerification(directory,id,live,request);
                    com.google.gson.JsonObject incomplete=new com.google.gson.Gson().toJsonTree(result).getAsJsonObject();
                    incomplete.remove("progressDiagnostics");
                    Files.write(report,incomplete.toString().getBytes(StandardCharsets.UTF_8));
                    assertEquals("VERIFICATION_EVIDENCE_INVALID",assertThrows(java.io.IOException.class,
                            ()->PlanVerifier.requireApplicableVerification(directory,id,live,request)).getMessage());
                }
                else assertEquals("VERIFICATION_EVIDENCE_INVALID",assertThrows(java.io.IOException.class,
                        ()->PlanVerifier.requireApplicableVerification(directory,id,live,request)).getMessage());
            }
        } finally {
            Files.deleteIfExists(report);
            Files.deleteIfExists(directory);
        }
    }

    @Test public void replayGuardRejectsReplacedFileEvenWithIdenticalContents() throws Exception {
        Path root=Files.createTempDirectory("jsm-plan-identity").toRealPath();
        Path plan=root.resolve("plan.json"),replacement=root.resolve("replacement");
        try {
            Files.write(plan,new byte[]{123,125});
            Files.write(replacement,new byte[]{123,125});
            org.junit.Assume.assumeNotNull(WriteSet.identity(plan).fileKey());
            PlanVerifier.StoredPlan stored=new PlanVerifier.StoredPlan(plan,()->false);
            Files.move(replacement,plan,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            MigrationRequest request=MigrationRequest.builder().source(plan).from("oracle").to("postgresql").build();
            assertEquals("PLAN_REPLAY_MISMATCH",assertThrows(java.io.IOException.class,
                    ()->stored.guard.requireCurrent(request,null)).getMessage());
        } finally {
            Files.deleteIfExists(plan);
            Files.deleteIfExists(replacement);
            Files.deleteIfExists(root);
        }
    }

    @Test public void replayGuardRejectsSameSizeReplacementAndUnrelatedInputEvidence() throws Exception {
        Path dir=Files.createTempDirectory("jsm-replay-guard").toRealPath();
        Path plan=dir.resolve("custom.json"),report=dir.resolve("verification-input.json");
        MigrationRequest request=MigrationRequest.builder().from("mysql").to("postgresql")
                .sql("SELECT CAST(7 AS DECIMAL(2,0)) AS n").build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult live=session.convert(request);
            byte[] original="{}".getBytes(StandardCharsets.UTF_8);
            Files.write(plan,original);
            PlanVerifier.Guard guard=new PlanVerifier.Guard(plan,original);
            guard.requireCurrent(request,live);
            Files.write(plan,"[]".getBytes(StandardCharsets.UTF_8));
            assertEquals("PLAN_REPLAY_MISMATCH",assertThrows(java.io.IOException.class,
                    ()->guard.requireCurrent(request,live)).getMessage());
            Files.write(plan,original);
            MigrationRequest unrelated=MigrationRequest.builder().from("oracle").to("postgresql").sql("SELECT 1").build();
            VerificationResult proof=new VerificationResult("PASSED","",guard.hash,true,1,
                    Collections.emptyMap(),Collections.emptyList(),unrelated).withEvidence(
                    PlanVerifier.planId(live),live.configurationHash,PlanVerifier.schemaIdentity(request,live));
            Files.write(report,new com.google.gson.Gson().toJson(proof).getBytes(StandardCharsets.UTF_8));
            assertEquals("VERIFICATION_EVIDENCE_INVALID",assertThrows(java.io.IOException.class,
                    ()->guard.requireCurrent(request,live)).getMessage());
        } finally {
            Files.deleteIfExists(report);
            Files.deleteIfExists(plan);
            Files.deleteIfExists(dir);
        }
    }

    @Test public void invalidApiInputPreservesThePriorBuilderAndSession() throws Exception {
        MigrationRequest.Builder builder=MigrationRequest.builder().from("mysql").to("postgresql")
                .sql("SELECT CAST(1 AS DECIMAL(2,0)) AS n").extensions(Collections.singletonList("sql"));
        assertThrows(IllegalArgumentException.class,()->builder.sources(null));
        assertThrows(IllegalArgumentException.class,()->builder.referenceRoots(Collections.singletonList(null)));
        assertThrows(IllegalArgumentException.class,()->builder.extensions(Arrays.asList("java","*.xml")));
        assertThrows(IllegalArgumentException.class,()->builder.addExtensions(Arrays.asList("cfg",null)));
        MigrationRequest request=builder.build();
        assertEquals(Collections.singleton("sql"),request.extensions);
        try (JsmSession session=Jsm.open()) {
            assertEquals("REQUEST_REQUIRED",assertThrows(IllegalArgumentException.class,()->session.convert(null)).getMessage());
            assertThrows(IllegalArgumentException.class,()->session.verify(null));
            assertThrows(IllegalArgumentException.class,()->session.apply(null));
            assertThrows(IllegalArgumentException.class,()->session.recover(null));
            assertEquals(0,session.convert(request).progress.failed);
        }
    }

    @Test public void cancellationCannotPublishHalfAnIndexBatch() throws Exception {
        ReferenceIndex index=new ReferenceIndex();
        String xml="<mapper namespace='m'><sql id='part'>1</sql></mapper>";
        List<MapperSymbol> symbols=new ArrayList<>();
        new MapperXml(xml).symbols(symbols::add);
        assertFalse(symbols.isEmpty());
        List<MapperSymbol> batch=Collections.nCopies(512,symbols.get(0));
        java.util.concurrent.atomic.AtomicInteger checks=new java.util.concurrent.atomic.AtomicInteger();
        assertThrows(java.util.concurrent.CancellationException.class,()->SqlEngine.analysisWorker(
                ()->index.add("cancel.xml",xml,batch),()->checks.incrementAndGet()>=2).run());
        index.add("owner.xml",xml,symbols);
        assertThrows(java.util.concurrent.CancellationException.class,()->SqlEngine.analysisWorker(
                ()->index.resolveInputs(Collections.emptyMap(),Collections.emptyMap()),()->true).run());
        index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
    }

    @Test public void sharedEditFailureUsesTheAffectedStatementLocation() throws Exception {
        ReferenceIndex index=new ReferenceIndex();
        List<MigrationResult.Entry> entries=new ArrayList<>();
        byte[] raw="-- header\r\n  SELECT 1".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        io.utililabs.jsm.source.SourceDocument doc=io.utililabs.jsm.source.SourceDocument.decode(raw,null);
        for (String id:Arrays.asList("broken","peer","other"))
            entries.add(new MigrationResult.Entry("same.sql",id,id.equals("broken")?"FAILED":"READY_STATIC",
                    Collections.emptyList(),Collections.emptyList(),"",false,id.equals("other")?"":"shared",
                    false,1,0,0,false,Collections.emptySet(),Collections.emptySet(),13,Collections.emptySet(),doc));
        List<Diagnostic> diagnostics=new ArrayList<>();
        index.resolve(entries,diagnostics::add,Collections.emptyMap(),Collections.emptyMap(),null);
        assertEquals("FAILED",entries.get(0).status);
        assertEquals("REVIEW_REQUIRED",entries.get(1).status);
        assertEquals("READY_STATIC",entries.get(2).status);
        assertEquals(1,diagnostics.size());
        assertEquals(2,diagnostics.get(0).line);
        assertEquals(3,diagnostics.get(0).column);
    }

    @Test public void providerGroupsCrossResourcesWithoutStandaloneStatements() {
        ReferenceIndex index=new ReferenceIndex();
        index.groupFiles(Arrays.asList("a.xml","bridge.xml"));
        index.groupFiles(Arrays.asList("b.xml","c.xml","other.xml"));
        index.groupFiles(Arrays.asList("bridge.xml","other.xml"));
        Map<String,String> components=index.fileComponents();
        assertEquals(5,components.size());
        for (String label:components.values()) assertEquals("a.xml",label);
        assertThrows(UnsupportedOperationException.class,components::clear);
        List<MigrationResult.Entry> entries=new ArrayList<>();
        entries.add(new MigrationResult.Entry("a.xml","broken","REVIEW_REQUIRED",""));
        entries.add(new MigrationResult.Entry("c.xml","provider","READY_STATIC",""));
        entries.add(new MigrationResult.Entry("independent.xml","provider","READY_STATIC",""));
        List<Diagnostic> diagnostics=new ArrayList<>();
        index.resolve(entries,diagnostics::add,Collections.emptyMap(),Collections.emptyMap(),null);
        assertEquals("REVIEW_REQUIRED",entries.get(1).status);
        assertEquals("READY_STATIC",entries.get(2).status);
        assertEquals(1,diagnostics.size());
        assertEquals("REFERENCE_DEPENDENCY_BLOCKED",diagnostics.get(0).code);
    }

    @Test public void sharedEditFailureReachesConsumersAndRelatedFilesOnly() throws Exception {
        ReferenceIndex index=new ReferenceIndex();
        String owner="<mapper namespace='m'><sql id='part'>1</sql></mapper>";
        String consumer="<mapper namespace='c'><select id='read'>SELECT <include refid='m.part'/></select></mapper>";
        for (String xml:Arrays.asList(owner,consumer)) {
            List<MapperSymbol> symbols=new ArrayList<>();
            new MapperXml(xml).symbols(symbols::add);
            index.add(xml.equals(owner)?"owner.xml":"consumer.xml",xml,Collections.unmodifiableList(symbols));
        }
        index.groupFiles(Arrays.asList("consumer.xml","linked.xml"));
        index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
        List<MigrationResult.Entry> entries=new ArrayList<>();
        for (String id:Arrays.asList("broken","part","unrelated"))
            entries.add(new MigrationResult.Entry(id.equals("unrelated")?"other.xml":"owner.xml",id,
                    id.equals("broken")?"FAILED":"READY_STATIC",Collections.emptyList(),Collections.emptyList(),
                    "",false,"group",id.equals("part")));
        entries.add(new MigrationResult.Entry("consumer.xml","read","READY_STATIC",""));
        entries.add(new MigrationResult.Entry("linked.xml","use","READY_STATIC",""));
        List<Diagnostic> issues=new ArrayList<>();
        index.resolve(entries,issues::add,Collections.emptyMap(),Collections.emptyMap(),null);
        assertEquals("FAILED",entries.get(0).status);
        for (int i:new int[]{1,3,4}) assertEquals("REVIEW_REQUIRED",entries.get(i).status);
        assertEquals("READY_STATIC",entries.get(2).status);
        assertEquals(3,issues.size());
    }

    interface SpecialMapper {
        void fetch(org.apache.ibatis.session.RowBounds rows,@org.apache.ibatis.annotations.Param("param2") long id,
                   org.apache.ibatis.session.ResultHandler<String> sink,
                   @org.apache.ibatis.annotations.Param("price") java.math.BigDecimal price);
    }

    @Test public void mapperDispatchRequiresACompleteSourceHierarchyAcrossFiles() throws Exception {
        SqlEngine engine=new SqlEngine();
        FileExtractors extractors=new FileExtractors(new DialectProfile(Dialect.POSTGRESQL,"16"),
                new DialectProfile(Dialect.SQLSERVER,"2022"),engine,new ScriptPlanner(engine));
        for (String parent:Arrays.asList("implements Key","extends Missing","extends Leaf","implements Key,Other")) {
            ReferenceIndex index=new ReferenceIndex();
            List<MapperSymbol> symbols=new ArrayList<>();
            String xml="<mapper namespace='m.Bills'><select id='fetch'>SELECT 1</select></mapper>";
            new MapperXml(xml).symbols(symbols::add);
            index.add("Bills.xml",xml,symbols);
            int n=0;
            for (String unit:Arrays.asList("interface Key {}","interface Other {}","class Base "+parent+" {}",
                    "class Leaf extends Base {}",
                    "import org.apache.ibatis.annotations.Param; interface Bills {"+
                    "void fetch(@Param(\"fallback\") int a,@Param(\"item\") Object b);"+
                    "void fetch(@Param(\"chosen\") int a,@Param(\"item\") Key b);"+
                    "void fetch(@Param(\"other\") int a,@Param(\"item\") Other b); }",
                    "class Run { void go(org.apache.ibatis.session.SqlSession db,Leaf leaf) {"+
                    "Bills bills=db.getMapper(Bills.class); bills.fetch(8,leaf); }}")) {
                String source="package m; "+unit;
                symbols=new ArrayList<>();
                extractors.plan("java",source,"java",Collections.emptyList(),"","",symbols::add);
                index.add("Type"+n+++".java",source,symbols);
            }
            MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
            java.sql.JDBCType type=java.sql.JDBCType.INTEGER;
            assertEquals(parent,parent.equals("implements Key")?BindContract.integerRange(type,8,8):null,
                    inputs.inputCapacity(false,"m.Bills.fetch","chosen",type));
            assertNull(inputs.inputCapacity(false,"m.Bills.fetch","fallback",type));
            assertNull(inputs.inputCapacity(false,"m.Bills.fetch","other",type));
        }
    }

    @Test public void proxyWideningUsesTheDeclaredPrimitiveBeforeBoxing() throws Exception {
        DialectProfile from=new DialectProfile(Dialect.POSTGRESQL,"16");
        SqlEngine engine=new SqlEngine();
        FileExtractors extractor=new FileExtractors(from,new DialectProfile(Dialect.SQLSERVER,"2022"),engine,new ScriptPlanner(engine));
        String xml="<mapper namespace='Bills'><select id='fetch'>SELECT 1</select></mapper>";
        java.sql.JDBCType wide=java.sql.JDBCType.BIGINT;
        for (String argument:Arrays.asList("8","flag?8:12","optional")) {
            String source="import org.apache.ibatis.annotations.Param; interface Bills { void fetch(@Param(\"id\") long id); }"+
                    "class Run {void go(org.apache.ibatis.session.SqlSession db,boolean flag){"+
                    "Integer optional=flag?8:null; Bills bills=db.getMapper(Bills.class); bills.fetch("+argument+"); }}";
            ReferenceIndex index=new ReferenceIndex();
            List<MapperSymbol> symbols=new ArrayList<>();
            new MapperXml(xml).symbols(symbols::add);
            index.add("Bills.xml",xml,symbols);
            symbols.clear();
            extractor.plan("java",source,"java",Collections.emptyList(),"","",symbols::add);
            index.add("Bills.java",source,symbols);
            MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
            for (String key:Arrays.asList("id","param1")) {
                BindContract actual=inputs.inputCapacity(false,"Bills.fetch",key,wide);
                BindContract expected=argument.equals("optional")?null:argument.equals("8")?
                        BindContract.integerRange(wide,8,8):BindContract.integerChoices(wide,new long[]{8,12});
                assertEquals(argument+" "+key,expected,actual);
                assertNull(inputs.inputCapacity(false,"Bills.fetch",key,java.sql.JDBCType.INTEGER));
            }
        }
    }

    @Test public void proxyAliasesFollowRuntimePositionsAcrossSpecialArguments() throws Exception {
        org.apache.ibatis.reflection.ParamNameResolver resolver=new org.apache.ibatis.reflection.ParamNameResolver(
                new org.apache.ibatis.session.Configuration(),SpecialMapper.class.getMethod("fetch",
                org.apache.ibatis.session.RowBounds.class,long.class,org.apache.ibatis.session.ResultHandler.class,java.math.BigDecimal.class));
        java.math.BigDecimal amount=new java.math.BigDecimal("2.50");
        Map<?,?> actual=(Map<?,?>)resolver.getNamedParams(new Object[]{null,8L,null,amount});
        assertEquals(8L,actual.get("param1"));
        assertEquals(8L,actual.get("param2"));
        assertEquals(amount,actual.get("price"));
        DialectProfile from=new DialectProfile(Dialect.MYSQL,"8.0");
        SqlEngine engine=new SqlEngine();
        FileExtractors extractor=new FileExtractors(from,new DialectProfile(Dialect.POSTGRESQL,"16"),engine,new ScriptPlanner(engine));
        String xml="<mapper namespace=\"Bills\"><select id=\"fetch\">SELECT 1</select></mapper>";
        String java="import org.apache.ibatis.annotations.Param; import org.apache.ibatis.session.RowBounds;"+
                "import java.math.BigDecimal; interface Bills { default void fetch(){}"+
                " void fetch(RowBounds rows,@Param(\"param2\") long id,org.apache.ibatis.session.ResultHandler<String> sink,"+
                " @Param(\"price\") BigDecimal price); } class Run {void go(org.apache.ibatis.session.SqlSession db){"+
                " Bills bills=db.getMapper(Bills.class); bills.fetch(null,8L,null,new BigDecimal(\"2.50\")); }}";
        ReferenceIndex index=new ReferenceIndex();
        List<MapperSymbol> symbols=new ArrayList<>();
        new MapperXml(xml).symbols(symbols::add);
        index.add("Bills.xml",xml,symbols);
        symbols.clear();
        extractor.plan("java",java,"java",Collections.emptyList(),"","",symbols::add);
        index.add("Bills.java",java,symbols);
        MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
        for (String key:Arrays.asList("param1","param2"))
            assertTrue(inputs.conflicts("Bills.fetch",key,MapperSymbol.ValueType.DECIMAL));
        assertEquals(BindContract.decimal(amount).decimalCapacity(),inputs.decimalCapacity("Bills.fetch","price"));
        assertNull(inputs.decimalCapacity("Bills.fetch","param4"));
    }

    @Test public void mapperExpansionCancellationDoesNotLeakAcrossWorkers() throws Exception {
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        DialectProfile server=new DialectProfile(Dialect.SQLSERVER,"2022");
        SqlEngine engine=new SqlEngine();
        MapperXml mapper=new MapperXml("<mapper namespace='app'><select id='q'>SELECT CAST(7 AS INTEGER) AS n"+
                "<if test='flag'> WHERE 1=1</if></select></mapper>");
        int[] checks={0};
        Runnable worker=SqlEngine.analysisWorker(()->assertThrows(java.util.concurrent.CancellationException.class,
                ()->mapper.plan(pg,server,engine)),()->++checks[0]>=2);
        worker.run();
        assertTrue(checks[0]>=2);
        SqlEngine.checkAnalysisCancellation();
    }

    @Test public void nestedMapInputsRequireTheSamePathInEveryCaller() throws Exception {
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0"),pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        SqlEngine engine=new SqlEngine();
        FileExtractors extractor=new FileExtractors(mysql,pg,engine,new ScriptPlanner(engine));
        for (boolean legacy:new boolean[]{false,true}) {
            String root=legacy?"sqlMap":"mapper";
            String xml="<"+root+" namespace='app'><select id='save'>SELECT 1</select></"+root+">";
            String session=legacy?"com.ibatis.sqlmap.client.SqlMapClient":"org.apache.ibatis.session.SqlSession";
            String method=legacy?"queryForObject":"selectOne";
            String use="db."+method+"(\"app.save\",";
            String nested="Map.of(\"user\",Map.of(\"id\",\"001\"))";
            for (String other:Arrays.asList(nested,"Map.of(\"user.id\",\"001\")","Map.of(\"user\",Map.of(\"key\",\"001\"))")) {
                String java="import java.util.Map; class Caller { void run("+session+" db) {"+
                        use+nested+");"+use+other+"); }}";
                ReferenceIndex index=new ReferenceIndex();
                List<MapperSymbol> symbols=new ArrayList<>();
                new MapperXml(xml).symbols(symbols::add);
                index.add("mapper.xml",xml,symbols);
                symbols.clear();
                extractor.plan("java",java,"java",Collections.emptyList(),"","",symbols::add);
                index.add("Calls.java",java,symbols);
                MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
                BindContract observed=inputs.inputCapacity(legacy,"app.save","user.id",JDBCType.VARCHAR);
                assertEquals(nested.equals(other)?BindContract.varchar("001").characterCapacity():null,observed);
            }
        }
    }

    @Test public void excessiveFanOutDoesNotConsumeIndependentStatementBudget() throws Exception {
        DialectProfile from=new DialectProfile(Dialect.MYSQL,"8.0"),to=new DialectProfile(Dialect.POSTGRESQL,"16");
        SqlEngine engine=new SqlEngine();
        ReferenceIndex index=new ReferenceIndex();
        List<MigrationResult.Entry> entries=new ArrayList<>();
        for (String id:Arrays.asList("heavy","small")) {
            String xml="<mapper namespace='app'><select id='"+id+"'>SELECT CAST(#{id,jdbcType=INTEGER} AS DECIMAL(10,0)) AS n</select></mapper>";
            String java="class C { void read(org.apache.ibatis.session.SqlSession db) { db.selectOne(\"app."+id+"\",1); }}";
            List<MapperSymbol> symbols=new ArrayList<>();
            MapperXml mapper=new MapperXml(xml);
            mapper.symbols(symbols::add);
            mapper.plan(from,to,engine,symbols::add,new MapperXml.Fragments());
            MapperSymbol bind=symbols.stream().filter(s->s.kind==MapperSymbol.Kind.BIND_USE).findFirst().get();
            if (id.equals("heavy")) symbols.addAll(Collections.nCopies(512,bind));
            index.add(id+".xml",xml,symbols);
            symbols.clear();
            new FileExtractors(from,to,engine,new ScriptPlanner(engine)).plan("java",java,"java",
                    Collections.emptyList(),"","",symbols::add);
            MapperSymbol call=symbols.stream().filter(s->s.kind==MapperSymbol.Kind.CALL).findFirst().get();
            index.add(id+".java",java,Collections.nCopies(id.equals("heavy")?256:1,call));
            entries.add(new MigrationResult.Entry(id+".xml",id,"READY_STATIC",""));
        }
        index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
        List<Diagnostic> issues=new ArrayList<>();
        index.resolve(entries,issues::add,Collections.emptyMap(),Collections.emptyMap(),null);
        assertEquals(1,issues.stream().filter(d->d.code.equals("REFERENCE_FLOW_LIMIT")).count());
        assertEquals("REVIEW_REQUIRED",entries.get(0).status);
        assertEquals("READY_STATIC",entries.get(1).status);
    }

    @Test public void duplicateCallerPropertiesCannotSupplyBindingEvidence() throws Exception {
        String xml="<mapper namespace='app'><select id='save'>SELECT 1</select></mapper>";
        String java="import java.util.Map; class Caller { void run(org.apache.ibatis.session.SqlSession db) {"+
                "db.selectOne(\"app.save\",Map.of(\"name\",\"ABCDE\")); }}";
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0"),pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        SqlEngine engine=new SqlEngine();
        ReferenceIndex index=new ReferenceIndex();
        List<MapperSymbol> symbols=new ArrayList<>();
        new MapperXml(xml).symbols(symbols::add);
        index.add("mapper.xml",xml,symbols);
        symbols.clear();
        new FileExtractors(mysql,pg,engine,new ScriptPlanner(engine)).plan("java",java,"java",Collections.emptyList(),
                "","",symbols::add);
        MapperSymbol input=symbols.stream().filter(s->s.kind==MapperSymbol.Kind.CALL_INPUT).findFirst().get();
        symbols.add(input);
        index.add("Caller.java",java,symbols);
        assertNull(index.resolveInputs(Collections.emptyMap(),Collections.emptyMap()).characterCapacity("app.save","name"));
        List<MigrationResult.Entry> entries=new ArrayList<>();
        entries.add(new MigrationResult.Entry("mapper.xml","save","READY_STATIC",""));
        List<Diagnostic> issues=new ArrayList<>();
        index.resolve(entries,issues::add,Collections.emptyMap(),Collections.emptyMap(),null);
        assertTrue(issues.stream().anyMatch(d->d.code.equals("REFERENCE_INPUT_CONFLICT")));
        assertEquals("REVIEW_REQUIRED",entries.get(0).status);
    }

    @Test public void dynamicLookupsDoNotBorrowStaticCallerRanges() throws Exception {
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0"),pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        SqlEngine engine=new SqlEngine();
        FileExtractors extractor=new FileExtractors(mysql,pg,engine,new ScriptPlanner(engine));
        String xml="<mapper namespace='app'><select id='save'>SELECT 1</select>"+
                "<select id='find'>SELECT 2</select></mapper>";
        String fixed="db.selectOne(\"app.save\",Map.of(\"name\",\"ABC\"));"+
                "db.selectOne(\"app.find\",Map.of(\"name\",\"XYZ\"));";
        String dynamic="db.selectOne(\"app.sa\"+suffix,values);";
        for (String calls:Arrays.asList(fixed+dynamic,dynamic+fixed)) {
            ReferenceIndex index=new ReferenceIndex();
            List<MapperSymbol> symbols=new ArrayList<>();
            new MapperXml(xml).symbols(symbols::add);
            index.add("mapper.xml",xml,symbols);
            String java="import java.util.Map; class Caller {void run(org.apache.ibatis.session.SqlSession db,"+
                    "String suffix,Map<String,Object> values){"+calls+"}}";
            symbols.clear();
            extractor.plan("java",java,"java",Collections.emptyList(),"","",symbols::add);
            index.add("Caller.java",java,symbols);
            MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
            assertNull(inputs.characterCapacity("app.save","name"));
            assertEquals(BindContract.varchar("XYZ").characterCapacity(),inputs.characterCapacity("app.find","name"));
        }
    }

    @Test public void callerCapacitiesPreserveBothUnitsAndRequireEveryProducer() throws Exception {
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0"),pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        SqlEngine engine=new SqlEngine();
        FileExtractors extractor=new FileExtractors(mysql,pg,engine,new ScriptPlanner(engine));
        String xml="<mapper namespace='app'><select id='save' statementType='CALLABLE'>{call app.save("+
                "#{name,javaType=java.lang.String,jdbcType=VARCHAR,typeHandler=org.apache.ibatis.type.StringTypeHandler})}</select></mapper>";
        for (String other:Arrays.asList("\"한🍐\"","unknown")) {
            ReferenceIndex index=new ReferenceIndex();
            List<MapperSymbol> symbols=new ArrayList<>();
            new MapperXml(xml).symbols(symbols::add);
            index.add("mapper.xml",xml,symbols);
            String java="import java.util.Map; class Caller { void run(org.apache.ibatis.session.SqlSession db,String unknown) {"+
                    "db.selectOne(\"app.save\",Map.of(\"name\",\"ABCDE\"));db.selectOne(\"app.save\",Map.of(\"name\","+other+")); }}";
            symbols.clear();
            extractor.plan("java",java,"java",Collections.emptyList(),"","",symbols::add);
            index.add("Caller.java",java,symbols);
            MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
            assertNull(inputs.decimalCapacity("app.save","name"));
            BindContract result=inputs.characterCapacity("app.save","name");
            if (other.equals("unknown")) assertNull(result);
            else {
                // Five characters from the first call, seven bytes from the second.
                assertEquals(BindContract.varchar("ABCDE").combinedCapacity(BindContract.varchar("한🍐")),result);
                assertNotEquals(BindContract.varchar("한ABCD").characterCapacity(),result);
                assertNotEquals(BindContract.varchar("한가A12").characterCapacity(),result);
            }
        }
    }

    @Test public void legacyAndModernDecimalCallsDoNotShareSameNamedStatements() throws Exception {
        DialectProfile source=new DialectProfile(Dialect.MYSQL,"8.0");
        DialectProfile target=new DialectProfile(Dialect.POSTGRESQL,"16");
        SqlEngine engine=new SqlEngine();
        FileExtractors extractor=new FileExtractors(source,target,engine,new ScriptPlanner(engine));
        String java="import java.util.Map; import java.math.BigDecimal; class Caller {"+
                "void run(com.ibatis.sqlmap.client.SqlMapClient legacy,org.apache.ibatis.session.SqlSession db) throws Exception {"+
                "legacy.queryForObject(\"same.q\", Map.of(\"n\",new BigDecimal(\"123.45\")));"+
                "db.selectOne(\"same.q\", Map.of(\"n\",new BigDecimal(\"0.123\"))); }}";
        String old="<sqlMap namespace='same'><select id='q'>SELECT CAST("+
                "#n,javaType=java.math.BigDecimal,jdbcType=DECIMAL,handler=com.ibatis.sqlmap.engine.type.BigDecimalTypeHandler#"+
                " AS DECIMAL(5,2)) AS a</select></sqlMap>";
        String modern="<mapper namespace='same'><select id='q'>SELECT CAST("+
                "#{n,jdbcType=DECIMAL,typeHandler=org.apache.ibatis.type.BigDecimalTypeHandler} AS DECIMAL(5,2)) AS a</select></mapper>";
        ReferenceIndex index=new ReferenceIndex();
        List<MapperSymbol> symbols=new ArrayList<>();
        extractor.plan("java",java,"java",Collections.emptyList(),"","",symbols::add);
        index.add("Caller.java",java,symbols);
        for (String xml:Arrays.asList(old,modern)) {
            symbols.clear();
            new MapperXml(xml).symbols(symbols::add);
            index.add(xml.equals(old)?"legacy.xml":"modern.xml",xml,symbols);
        }
        MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
        assertNotNull(inputs.legacyDecimalCapacity("same.q","n"));
        assertNotNull(inputs.decimalCapacity("same.q","n"));
        assertEquals("",new MapperXml(old).plan(source,target,engine,ignored->{},new MapperXml.Fragments(),inputs).get(0).diagnostic);
        assertFalse(new MapperXml(modern).plan(source,target,engine,ignored->{},new MapperXml.Fragments(),inputs).get(0).diagnostic.isEmpty());
    }

    @Test public void constructorDispatchSharesTheSourceHierarchyWithMapperCalls() throws Exception {
        SqlEngine engine=new SqlEngine();
        FileExtractors extractors=new FileExtractors(new DialectProfile(Dialect.MYSQL,"8.0"),
                new DialectProfile(Dialect.POSTGRESQL,"16"),engine,new ScriptPlanner(engine));
        String xml="<mapper namespace='app'><select id='pay'>SELECT 1</select></mapper>";
        for (String link:Arrays.asList("extends Base","extends Missing","extends Leaf")) {
            ReferenceIndex index=new ReferenceIndex();
            List<MapperSymbol> symbols=new ArrayList<>();
            new MapperXml(xml).symbols(symbols::add);
            index.add("mapper.xml",xml,symbols);
            int n=0;
            for (String source:Arrays.asList("class Base {}","final class Leaf "+link+" {}",
                    "import java.math.BigDecimal; final class Args { private final BigDecimal n;"+
                    "Args(Base key,BigDecimal value){this.n=value;} Args(Object key,BigDecimal value){this.n=null;}"+
                    "public BigDecimal getAmount(){return n;} }",
                    "import java.math.BigDecimal; class Caller {void run(org.apache.ibatis.session.SqlSession session,Leaf key){"+
                    "session.selectOne(\"app.pay\",new Args(key,new BigDecimal(\"8.90\"))); }}")) {
                symbols.clear();
                extractors.plan("java",source,"java",Collections.emptyList(),"","",symbols::add);
                index.add("Type"+n+++".java",source,symbols);
            }
            BindContract amount=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap()).decimalCapacity("app.pay","amount");
            if (link.equals("extends Base")) assertEquals(BindContract.decimal(new java.math.BigDecimal("9.99")).decimalCapacity(),amount);
            else assertNull(amount);
        }
    }

    @Test public void constructorArityResolvesOnlyUnambiguousProducerPaths() throws Exception {
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0");
        SqlEngine engine=new SqlEngine();
        FileExtractors extractors=new FileExtractors(mysql,new DialectProfile(Dialect.POSTGRESQL,"16"),engine,new ScriptPlanner(engine));
        String xml="<mapper namespace=\"app\"><select id=\"pay\">SELECT 1</select></mapper>";
        String bean="import java.math.BigDecimal; final class Args {private final BigDecimal n;"+
                "Args(BigDecimal a){this.n=a;} Args(int mode,BigDecimal b){this.n=b;}"+
                "public BigDecimal getAmount(){return n;} ";
        String java="import java.math.BigDecimal; class Caller {void run(org.apache.ibatis.session.SqlSession session){"+
                "session.selectOne(\"app.pay\",new Args(1,new BigDecimal(\"8.90\"))); }}";
        for (String extra:Arrays.asList("","Args(long mode,BigDecimal b){this.n=null;}","Args(String... args){this.n=null;}","duplicate")) {
            ReferenceIndex index=new ReferenceIndex();
            List<MapperSymbol> symbols=new ArrayList<>();
            new MapperXml(xml).symbols(symbols::add);
            index.add("mapper.xml",xml,symbols);
            String declaration=bean+(extra.equals("duplicate")?"":extra)+"}";
            for (String source:Arrays.asList(declaration,java)) {
                symbols.clear();
                extractors.plan("java",source,"java",Collections.emptyList(),"","",symbols::add);
                index.add(source==java?"Caller.java":"Args.java",source,symbols);
                if (source==declaration && extra.equals("duplicate")) index.add("another/Args.java",source,symbols);
            }
            BindContract actual=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap()).decimalCapacity("app.pay","amount");
            if (extra.isEmpty() || extra.startsWith("Args(long ")) assertEquals(BindContract.decimal(new java.math.BigDecimal("9.99")).decimalCapacity(),actual);
            else assertNull(actual);
        }
    }

    @Test public void mapperDecimalCastsConsumeCrossFileEvidenceAtEveryOccurrence() throws Exception {
        DialectProfile source=new DialectProfile(Dialect.MYSQL,"8.0");
        DialectProfile target=new DialectProfile(Dialect.POSTGRESQL,"16");
        SqlEngine engine=new SqlEngine();
        FileExtractors extractors=new FileExtractors(source,target,engine,new ScriptPlanner(engine));
        String property="#{amount,jdbcType=DECIMAL,javaType=java.math.BigDecimal,typeHandler=org.apache.ibatis.type.BigDecimalTypeHandler}";
        String java="import java.util.Map; import java.math.BigDecimal; class Calls {"+
                " void run(org.apache.ibatis.session.SqlSession session) {"+
                " session.selectOne(\"app.lookup\",Map.of(\"amount\",new BigDecimal(\"123.45\"))); }}";
        for (int scale:new int[]{2,1}) {
            String xml="<mapper namespace=\"app\"><select id=\"lookup\">SELECT CAST("+property+
                    " AS DECIMAL(5,2)) AS a, CAST("+property+" AS DECIMAL(6,"+scale+")) AS b</select></mapper>";
            ReferenceIndex index=new ReferenceIndex();
            List<MapperSymbol> symbols=new ArrayList<>();
            MapperXml mapper=new MapperXml(xml);
            mapper.symbols(symbols::add);
            index.add("mapper.xml",xml,symbols);
            symbols.clear();
            extractors.plan("java",java,"java",Collections.emptyList(),"","",symbols::add);
            index.add("call.java",java,symbols);
            MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
            UnitPlan plan=mapper.plan(source,target,engine,ignored->{},new MapperXml.Fragments(),inputs).get(0);
            if (scale==2) assertEquals("",plan.diagnostic);
            else {
                assertFalse(plan.diagnostic.isEmpty());
                assertTrue(plan.edits.isEmpty());
            }
        }
    }

    @Test public void mutableMapTracksOnlyTheLastNestedOutputOwner() throws Exception {
        DialectProfile from=new DialectProfile(Dialect.MYSQL,"8.0"),to=new DialectProfile(Dialect.SQLSERVER,"2022");
        SqlEngine engine=new SqlEngine();
        FileExtractors extractor=new FileExtractors(from,to,engine,new ScriptPlanner(engine));
        String xml="<mapper namespace='app'><select id='pay' statementType='CALLABLE'>{call app.pay("+
                "#{data.amount,mode=OUT,javaType=java.math.BigDecimal,jdbcType=DECIMAL,numericScale=2,"+
                "typeHandler=org.apache.ibatis.type.BigDecimalTypeHandler})}</select></mapper>";
        MapperXml mapper=new MapperXml(xml);
        for (boolean replace:new boolean[]{false,true}) {
            String java="import java.util.Map; import java.util.HashMap; class Calls {"+
                    "void run(org.apache.ibatis.session.SqlSession db){Map p=new HashMap();"+
                    "p.put(\"data\",Map.of(\"child\",Map.of(\"id\",7)));"+
                    (replace?"p.put(\"data\",new HashMap());":"")+"db.selectOne(\"app.pay\",p);}}";
            ReferenceIndex index=new ReferenceIndex();
            List<MapperSymbol> symbols=new ArrayList<>();
            mapper.symbols(symbols::add);
            index.add("mapper.xml",xml,symbols);
            symbols.clear();
            extractor.plan("java",java,"java",Collections.emptyList(),"","",symbols::add);
            index.add("Calls.java",java,symbols);
            MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
            assertFalse(inputs.readOnlyOutput("app.pay","data"));
            assertFalse(inputs.readOnlyOutput("app.pay","other.amount"));
            assertEquals(!replace,inputs.readOnlyOutput("app.pay","data.amount"));
            assertEquals(!replace,inputs.readOnlyOutput("app.pay","data.child.id"));
            String issue=mapper.plan(from,to,engine,ignored->{},new MapperXml.Fragments(),inputs).get(0).diagnostic;
            assertEquals(!replace,"MAPPER_OUTPUT_READ_ONLY".equals(issue));
        }
    }

    @Test public void immutableCallerProtectsOnlyTheLinkedOutputStatement() throws Exception {
        DialectProfile from=new DialectProfile(Dialect.MYSQL,"8.0"),to=new DialectProfile(Dialect.SQLSERVER,"2022");
        SqlEngine engine=new SqlEngine();
        FileExtractors extractor=new FileExtractors(from,to,engine,new ScriptPlanner(engine));
        String xml="<mapper namespace='app'><select id='pay' statementType='CALLABLE'>{call app.pay("+
                "#{amount,mode=OUT,javaType=java.math.BigDecimal,jdbcType=DECIMAL,numericScale=2,"+
                "typeHandler=org.apache.ibatis.type.BigDecimalTypeHandler})}</select>"+
                "<select id='read'>SELECT 1</select></mapper>";
        MapperXml mapper=new MapperXml(xml);
        for (String map:Arrays.asList("Map.of()","Collections.singletonMap(\"id\",1)","Map.copyOf(other)",
                "Collections.unmodifiableMap(other)")) {
            String java="import java.util.Map; import java.util.Collections; class Calls {"+
                    "void run(org.apache.ibatis.session.SqlSession db,Map other){db.selectOne(\"app.pay\","+map+");"+
                    "db.selectOne(\"app.read\",other);}}";
            ReferenceIndex index=new ReferenceIndex();
            List<MapperSymbol> symbols=new ArrayList<>();
            mapper.symbols(symbols::add);
            index.add("mapper.xml",xml,symbols);
            symbols.clear();
            extractor.plan("java",java,"java",Collections.emptyList(),"","",symbols::add);
            index.add("Calls.java",java,symbols);
            MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
            assertFalse(inputs.readOnlyOutput("app.read"));
            assertEquals(map,"MAPPER_OUTPUT_READ_ONLY",mapper.plan(from,to,engine,ignored->{},
                    new MapperXml.Fragments(),inputs).get(0).diagnostic);
        }
    }

    @Test public void byteArrayCapacityIsSharedOnlyByProvenMapperCallers() throws Exception {
        DialectProfile from=new DialectProfile(Dialect.MYSQL,"8.0"),to=new DialectProfile(Dialect.SQLSERVER,"2022");
        SqlEngine engine=new SqlEngine();
        FileExtractors extractor=new FileExtractors(from,to,engine,new ScriptPlanner(engine));
        String xml="<mapper namespace='Store'><insert id='save'>INSERT INTO t(n) VALUES "+
                "(#{payload,javaType=_byte[],jdbcType=VARBINARY,typeHandler=org.apache.ibatis.type.ByteArrayTypeHandler})</insert></mapper>";
        String source="import org.apache.ibatis.annotations.Param; interface Store {void save(@Param("+((char)34)+
                "payload"+((char)34)+") byte[] payload);} class Run { void go(org.apache.ibatis.session.SqlSession db,byte[] external){"+
                "Store store=db.getMapper(Store.class); byte[] local={1,2}; store.save(local);store.save(EXPR);}}";
        for (boolean known:new boolean[]{true,false}) {
            String program=source.replace("EXPR",known?"new byte[4]":"external");
            ReferenceIndex index=new ReferenceIndex();
            List<MapperSymbol> symbols=new ArrayList<>();
            new MapperXml(xml).symbols(symbols::add);
            index.add("mapper.xml",xml,symbols);
            symbols.clear();
            extractor.plan("java",program,"java",Collections.emptyList(),"","",symbols::add);
            index.add("Store.java",program,symbols);
            MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
            for (String property:Arrays.asList("payload","param1"))
                assertEquals(known?io.utililabs.jsm.sql.BindContract.binaryBytes(2,4):null,
                        inputs.inputCapacity(false,"Store.save",property,java.sql.JDBCType.VARBINARY));
        }
    }

    @Test public void inheritedMapperDiamondsKeepOneRouteAndRejectCompetingParents() throws Exception {
        SqlEngine engine=new SqlEngine();
        FileExtractors extractors=new FileExtractors(new DialectProfile(Dialect.POSTGRESQL,"16"),
                new DialectProfile(Dialect.SQLSERVER,"2022"),engine,new ScriptPlanner(engine));
        for (String order:Arrays.asList("Left,Right","Right,Left")) {
            for (String other:Arrays.asList("extends Base {}","extends Missing {}","{void fetch(@Param(\"other\") int x);}")) {
                ReferenceIndex index=new ReferenceIndex();
                String xml="<mapper namespace='m.Base'><select id='fetch'>SELECT 1</select>"+
                        "<select id='direct'>SELECT 1</select></mapper>";
                List<MapperSymbol> symbols=new ArrayList<>();
                new MapperXml(xml).symbols(symbols::add);
                index.add("Base.xml",xml,symbols);
                int n=0;
                for (String unit:Arrays.asList("interface Base {void fetch(@Param(\"id\") int x);void direct(@Param(\"id\") int x);}",
                        "interface Left extends Base {}","interface Right "+other,
                        "interface Child extends "+order+" {}",
                        "class Run {void go(org.apache.ibatis.session.SqlSession db){ Base base=db.getMapper(Base.class);"+
                        "Child child=db.getMapper(Child.class);base.fetch(3); child.fetch(7);base.direct(9);}}")) {
                    String source="package m; import org.apache.ibatis.annotations.Param; "+unit;
                    symbols.clear();
                    extractors.plan("java",source,"java",Collections.emptyList(),"","",symbols::add);
                    index.add("Type"+n+++".java",source,symbols);
                }
                MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
                java.sql.JDBCType jdbc=java.sql.JDBCType.INTEGER;
                BindContract combined=BindContract.integerRange(jdbc,3,3).combinedCapacity(BindContract.integerRange(jdbc,7,7));
                assertEquals(order+other,other.equals("extends Base {}")?combined:null,
                        inputs.inputCapacity(false,"m.Base.fetch","id",jdbc));
                assertEquals(BindContract.integerRange(jdbc,9,9),inputs.inputCapacity(false,"m.Base.direct","id",jdbc));
            }
        }
    }

    @Test public void inheritedOutputsKeepDirectCallAndProxyContracts() throws Exception {
        SqlEngine engine=new SqlEngine();
        FileExtractors extractor=new FileExtractors(new DialectProfile(Dialect.MYSQL,"8.0"),
                new DialectProfile(Dialect.SQLSERVER,"2022"),engine,new ScriptPlanner(engine));
        ReferenceIndex index=new ReferenceIndex();
        String[] sources={
            "package m; public class Args { public int id; }",
            "package m; public interface Child extends Parent {}",
            "package m; import org.apache.ibatis.annotations.Param; public interface Parent { "+
                    "void save(@Param(\"req\") Args request); void read(int arg); }",
            "package m; class Direct { void run(org.apache.ibatis.session.SqlSession db){ "+
                    "db.update(\"m.Child.save\",new Args()); }}"};
        int file=0;
        for (String source:sources) {
            List<MapperSymbol> symbols=new ArrayList<>();
            extractor.plan("java",source,"java",Collections.emptyList(),"","",symbols::add);
            index.add("type"+file+++".java",source,symbols);
        }
        MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
        assertTrue(inputs.readOnlyOutput("m.Child.read","id"));
        assertFalse(inputs.readOnlyOutput("m.Child.save","req.id"));
        assertTrue(inputs.outputAliases("m.Child.save").contains(Collections.emptyMap()));
        assertTrue(inputs.outputAliases("m.Child.save").contains(Collections.singletonMap("param1","req")));
    }

    @Test public void writableOutputTypeFollowsNestedAliasesWithoutBorrowingAnInputValue() throws Exception {
        SqlEngine engine=new SqlEngine();
        FileExtractors extractor=new FileExtractors(new DialectProfile(Dialect.MYSQL,"8.0"),
                new DialectProfile(Dialect.SQLSERVER,"2022"),engine,new ScriptPlanner(engine));
        ReferenceIndex index=new ReferenceIndex();
        int n=0;
        for (String unit:Arrays.asList("class Row { public Long id; public String code; }",
                "class Holder {private Row row; public Row getRow(){return row;}}",
                "interface Base {void save(@Param(\"input\") Holder arg); void plain(Row row);}",
                "interface Intermediate extends Base {}","interface Child extends Base,Intermediate {}")) {
            String java="package m; import org.apache.ibatis.annotations.Param; "+unit;
            List<MapperSymbol> symbols=new ArrayList<>();
            extractor.plan("java",java,"java",Collections.emptyList(),"","",symbols::add);
            index.add("Type"+n+++".java",java,symbols);
        }
        MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
        for (String alias:Arrays.asList("input","param1")) {
            String path=alias+".row.id";
            assertTrue(inputs.outputTypeConflict("m.Child.save",path,JDBCType.INTEGER));
            assertFalse(inputs.outputTypeConflict("m.Child.save",path,JDBCType.BIGINT));
            assertTrue(inputs.outputTypeConflict("m.Child.save",alias+".row.code",JDBCType.BIGINT));
            assertFalse(inputs.outputTypeConflict("m.Child.save",alias+".row.code",JDBCType.VARCHAR));
            assertNull(inputs.inputCapacity(false,"m.Child.save",path,JDBCType.BIGINT));
        }
        assertTrue(inputs.outputTypeConflict("m.Child.plain","id",JDBCType.INTEGER));
        assertFalse(inputs.outputTypeConflict("m.Child.plain","id",JDBCType.BIGINT));
    }

    @Test public void nestedRecordWriteProtectionDoesNotRequireACaller() throws Exception {
        SqlEngine engine=new SqlEngine();
        FileExtractors extractor=new FileExtractors(new DialectProfile(Dialect.MYSQL,"8.0"),
                new DialectProfile(Dialect.SQLSERVER,"2022"),engine,new ScriptPlanner(engine));
        ReferenceIndex index=new ReferenceIndex();
        String[] sources={
            "package m; public record Key(int id) {}",
            "package m; public interface Child extends Keys {}",
            "package m; public interface Second extends Keys {}",
            "package m; public interface Both extends Child,Second {}",
            "package m; public interface Incomplete extends Keys,Absent {}",
            "package m; public interface Alternative { void save(Envelope other); }",
            "package m; public interface Conflict extends Keys,Alternative {}",
            "package m; public class Envelope { private final Key key; public Envelope(Key key){this.key=key;} "+
                    "public Key getKey(){return key;} }",
            "package m; import org.apache.ibatis.annotations.Param; public interface Keys { "+
                    "void save(@Param(\"req\") Envelope request); void single(Envelope request); }"};
        int file=0;
        for (String source:sources) {
            List<MapperSymbol> symbols=new ArrayList<>();
            extractor.plan("java",source,"java",Collections.emptyList(),"","",symbols::add);
            index.add("type"+file+++".java",source,symbols);
        }
        MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
        assertTrue(inputs.readOnlyOutput("m.Keys.save","req.key.id"));
        assertTrue(inputs.readOnlyOutput("m.Child.save","param1.key.id"));
        assertTrue(inputs.readOnlyOutput("m.Both.save","param1.key.id"));
        assertTrue(inputs.outputAliases("m.Both.save").contains(Collections.singletonMap("param1","req")));
        assertFalse(inputs.readOnlyOutput("m.Both.save","req.id"));
        assertTrue(inputs.readOnlyOutput("m.Incomplete.save","req.id"));
        assertTrue(inputs.readOnlyOutput("m.Conflict.save","req.id"));
        assertFalse(inputs.readOnlyOutput("m.Conflict.single","id"));
        assertTrue(inputs.outputAliases("m.Child.save").contains(Collections.singletonMap("param1","req")));
        assertTrue(inputs.readOnlyOutput("m.Keys.save","param1.key.id"));
        assertTrue(inputs.readOnlyOutput("m.Keys.single","key.id"));
        assertFalse(inputs.readOnlyOutput("m.Keys.save","req.id"));
        assertFalse(inputs.readOnlyOutput("m.Keys.save","other.key.id"));
    }

    @Test public void nestedOutputsResolveAliasesWithinEachMapperInvocation() throws Exception {
        DialectProfile from=new DialectProfile(Dialect.MYSQL,"8.0"),to=new DialectProfile(Dialect.SQLSERVER,"2022");
        SqlEngine engine=new SqlEngine();
        FileExtractors extractor=new FileExtractors(from,to,engine,new ScriptPlanner(engine));
        String option=",mode=OUT,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        String xml="<mapper namespace='Bills'><select id='pay' statementType='CALLABLE'>{call app.pay("+
                "#{bill.amount"+option+",#{param1.amount"+option+")}</select></mapper>";
        String java="import org.apache.ibatis.annotations.Param; import model.Bill; "+
                "interface Bills { void pay(@Param(\"bill\") Bill bill); } class Run {"+
                "void go(org.apache.ibatis.session.SqlSession db){ Bills bills=db.getMapper(Bills.class);"+
                "bills.pay(new Bill()); }}";
        ReferenceIndex index=new ReferenceIndex();
        MapperXml mapper=new MapperXml(xml);
        List<MapperSymbol> symbols=new ArrayList<>();
        mapper.symbols(symbols::add);
        index.add("mapper.xml",xml,symbols);
        symbols.clear();
        extractor.plan("java",java,"java",Collections.emptyList(),"","",symbols::add);
        index.add("Bills.java",java,symbols);
        MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
        assertTrue(inputs.outputAliases("Bills.pay").contains(Collections.singletonMap("param1","bill")));
        assertTrue(inputs.outputAliases("Bills.other").isEmpty());
        ReferenceIndex declarations=new ReferenceIndex();
        String contract=java.substring(0,java.indexOf("class Run"));
        String dto="package model; public record Bill(Integer amount) {}";
        symbols.clear();
        mapper.symbols(symbols::add);
        declarations.add("mapper.xml",xml,symbols);
        for (String source:Arrays.asList(contract,dto)) {
            symbols.clear();
            extractor.plan("java",source,"java",Collections.emptyList(),"","",symbols::add);
            declarations.add(source.equals(contract)?"Bills.java":"Bill.java",source,symbols);
        }
        MapperXml.Inputs declared=declarations.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
        assertTrue(declared.readOnlyOutput("Bills.pay","bill.amount"));
        assertTrue(declared.readOnlyOutput("Bills.pay","param1.amount"));
        assertFalse(declared.readOnlyOutput("Bills.pay","other.amount"));
        assertEquals("MAPPER_OUTPUT_PATH_CONFLICT",mapper.plan(from,to,engine,ignored->{},
                new MapperXml.Fragments(),inputs).get(0).diagnostic);
    }

    @Test public void recordComponentsAreInputOnlyForTheResolvedMapperCall() throws Exception {
        DialectProfile from=new DialectProfile(Dialect.MYSQL,"8.0"),to=new DialectProfile(Dialect.SQLSERVER,"2022");
        SqlEngine engine=new SqlEngine();
        FileExtractors extractor=new FileExtractors(from,to,engine,new ScriptPlanner(engine));
        String xml="<mapper namespace='app'><select id='pay' statementType='CALLABLE'>{call app.pay("+
                "#{amount,mode=OUT,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler})}</select>"+
                "<select id='read'>SELECT 1</select></mapper>";
        String record="package model; public record Args(int amount) {}";
        String caller="import model.Args; class Calls {void run(org.apache.ibatis.session.SqlSession db){"+
                "db.selectOne(\"app.pay\",new Args(1));}}";
        MapperXml mapper=new MapperXml(xml);
        ReferenceIndex index=new ReferenceIndex();
        List<MapperSymbol> symbols=new ArrayList<>();
        mapper.symbols(symbols::add);
        index.add("mapper.xml",xml,symbols);
        for (String source:Arrays.asList(caller,record)) {
            symbols.clear();
            extractor.plan("java",source,"java",Collections.emptyList(),"","",symbols::add);
            index.add(source.equals(record)?"Args.java":"Calls.java",source,symbols);
        }
        MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
        assertTrue(inputs.readOnlyOutput("app.pay","amount"));
        assertFalse(inputs.readOnlyOutput("app.read","amount"));
        assertEquals("MAPPER_OUTPUT_READ_ONLY",mapper.plan(from,to,engine,ignored->{},
                new MapperXml.Fragments(),inputs).get(0).diagnostic);
    }

    @Test public void mapperNullEvidenceRequiresAHandlerAndAValidFactory() throws Exception {
        SqlEngine engine=new SqlEngine();
        FileExtractors extractor=new FileExtractors(new DialectProfile(Dialect.MYSQL,"8.0"),
                new DialectProfile(Dialect.SQLSERVER,"2022"),engine,new ScriptPlanner(engine));
        String xml="<mapper namespace='app'><select id='pay'>SELECT 1</select></mapper>";
        String amount="new BigDecimal(\"12.30\")";
        String pay="db.selectOne(\"app.pay\",Collections.singletonMap(\"amount\",%s));";
        String value=String.format(Locale.ROOT,pay,amount),nil=String.format(Locale.ROOT,pay,"null");
        BindContract typed=BindContract.decimal(new java.math.BigDecimal("12.30")).decimalCapacity();
        BindContract nullable=typed.combinedCapacity(BindContract.sqlNull(java.sql.JDBCType.DECIMAL));
        assertTrue(nullable.allowsNull());
        for (String calls:Arrays.asList(value+nil,nil+value,String.format(Locale.ROOT,pay,"flag?null:"+amount),
                "db.selectOne(\"app.pay\",Map.of(\"amount\","+amount+",\"name\",flag?null:\"n\"));")) {
            String java="import java.math.BigDecimal; import java.util.Map; import java.util.Collections; "+
                    "class Calls {void run(org.apache.ibatis.session.SqlSession db,boolean flag){"+calls+"}}";
            ReferenceIndex index=new ReferenceIndex();
            List<MapperSymbol> symbols=new ArrayList<>();
            new MapperXml(xml).symbols(symbols::add);
            index.add("mapper.xml",xml,symbols);
            symbols.clear();
            extractor.plan("java",java,"java",Collections.emptyList(),"","",symbols::add);
            index.add("Calls.java",java,symbols);
            MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
            assertEquals(calls,calls.contains("Map.of")?null:nullable,inputs.decimalCapacity("app.pay","amount"));
            assertNull(inputs.characterCapacity("app.pay","amount"));
        }
    }

    @Test public void mapperBranchesJoinDecimalCapacityAndBoundedJavaStringIndices() throws Exception {
        SqlEngine engine=new SqlEngine();
        FileExtractors extractors=new FileExtractors(new DialectProfile(Dialect.MYSQL,"8.0"),
                new DialectProfile(Dialect.SQLSERVER,"2022"),engine,new ScriptPlanner(engine));
        String xml="<mapper namespace='app'><select id='pay'>SELECT 1</select></mapper>";
        for (int end:new int[]{4,8}) {
            String java="import java.math.BigDecimal; import java.util.Map; class Calls {"+
                    " void run(org.apache.ibatis.session.SqlSession session,boolean flag) {"+
                    " int start=flag?1:2; String code=\"0가나다끝\".substring(start,"+end+");"+
                    " session.selectOne(\"app.pay\",Map.of(\"amount\",flag?new BigDecimal(\"123.4\"):new BigDecimal(\"7.89\"),"+
                    "\"code\",code)); }}";
            ReferenceIndex index=new ReferenceIndex();
            List<MapperSymbol> symbols=new ArrayList<>();
            new MapperXml(xml).symbols(symbols::add);
            index.add("mapper.xml",xml,symbols);
            symbols.clear();
            extractors.plan("java",java,"java",Collections.emptyList(),"","",symbols::add);
            index.add("Calls.java",java,symbols);
            MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
            assertEquals(BindContract.decimal(new java.math.BigDecimal("999.99")).decimalCapacity(),
                    inputs.decimalCapacity("app.pay","amount"));
            assertEquals(end==4?BindContract.varchar("가나다").combinedCapacity(BindContract.varchar("나다")):null,
                    inputs.characterCapacity("app.pay","code"));
        }
    }

    @Test public void nullableBoxedBranchesRetainBothRangeAndHandler() throws Exception {
        SqlEngine engine=new SqlEngine();
        FileExtractors extractors=new FileExtractors(new DialectProfile(Dialect.POSTGRESQL,"16"),
                new DialectProfile(Dialect.SQLSERVER,"2022"),engine,new ScriptPlanner(engine));
        String xml="<mapper namespace='app'><select id='lookup'>SELECT 1</select></mapper>";
        java.sql.JDBCType type=java.sql.JDBCType.INTEGER;
        BindContract small=BindContract.integerRange(type,7,7),wide=BindContract.integerRange(type,40000,40000);
        String nullable="Integer n=flag?null:7;";
        for (String declaration:Arrays.asList(nullable,"Integer n=7;if(flag)n=null;",
                "Integer n;if(flag)n=7;else n=40000;","Integer n=flag?outside:7;")) {
            for (String map:Arrays.asList("Map.of","Collections.singletonMap")) {
                String source="import java.util.Map; import java.util.Collections; class Calls {"+
                        "void run(org.apache.ibatis.session.SqlSession db,boolean flag,Integer outside){"+declaration+
                        "db.selectOne(\"app.lookup\","+map+"(\"n\",n));}}";
                ReferenceIndex index=new ReferenceIndex();
                List<MapperSymbol> symbols=new ArrayList<>();
                new MapperXml(xml).symbols(symbols::add);
                index.add("mapper.xml",xml,symbols);
                symbols.clear();
                extractors.plan("java",source,"java",Collections.emptyList(),"","",symbols::add);
                index.add("Calls.java",source,symbols);
                MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
                BindContract expected=declaration.contains("40000")?small.union(wide):
                        map.equals("Map.of") || declaration.contains("outside")?null:small.union(BindContract.sqlNull(type));
                assertEquals(declaration+map,expected,inputs.inputCapacity(false,"app.lookup","n",type));
                assertNull(inputs.inputCapacity(false,"app.lookup","n",java.sql.JDBCType.BIGINT));
            }
        }
    }

    @Test public void mapperCivilHandlersKeepTheFinestCallerPrecision() throws Exception {
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        DialectProfile server=new DialectProfile(Dialect.SQLSERVER,"2022");
        SqlEngine engine=new SqlEngine();
        FileExtractors extractor=new FileExtractors(pg,server,engine,new ScriptPlanner(engine));
        String caller="import java.util.Map; import java.time.LocalDateTime; class Calls {"+
                "void run(org.apache.ibatis.session.SqlSession db){"+
                "db.selectOne(\"app.lookup\",Map.of(\"at\",LocalDateTime.of(2024,1,31,0,0)"+
                ".plus(java.time.Period.ofMonths(1)).with(java.time.temporal.TemporalAdjusters.lastDayOfMonth())"+
                ".minus(java.time.Duration.ofNanos(100000L))));"+
                "db.selectOne(\"app.lookup\",Map.of(\"at\",LocalDateTime.parse(\"2024-02-29T01:02:03.1\")));"+
                "db.selectOne(\"app.lookup\",Map.of(\"at\",LocalDateTime.of(2024,2,29,1,2,3,123400000)));"+
                "db.selectOne(\"app.lookup\",Map.of(\"at\",LocalDateTime.of(2024,3,1,0,0).minusNanos(100000L)));}}";
        for (int precision:new int[]{3,4}) {
            String xml="<mapper namespace='app'><select id='lookup'>SELECT CAST("+
                    "#{at,javaType=java.time.LocalDateTime,jdbcType=TIMESTAMP,typeHandler=org.apache.ibatis.type.LocalDateTimeTypeHandler}"+
                    " AS TIMESTAMP("+precision+")) AS observed</select></mapper>";
            MapperXml mapper=new MapperXml(xml);
            ReferenceIndex index=new ReferenceIndex();
            List<MapperSymbol> symbols=new ArrayList<>();
            mapper.symbols(symbols::add);
            index.add("mapper.xml",xml,symbols);
            symbols.clear();
            extractor.plan("java",caller,"java",Collections.emptyList(),"","",symbols::add);
            index.add("Calls.java",caller,symbols);
            MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
            UnitPlan plan=mapper.plan(pg,server,engine,ignored->{},new MapperXml.Fragments(),inputs).get(0);
            assertEquals(precision==3?"TIMESTAMP_PRECISION_LOSS":"",plan.diagnostic);
        }
    }

    @Test public void mapperTextCastsRequireTheActualCharacterUnitAndEveryCaller() throws Exception {
        for (boolean legacy:new boolean[]{false,true}) {
            String root=legacy?"sqlMap":"mapper";
            String marker=legacy?"#s,javaType=java.lang.String,jdbcType=VARCHAR,handler=com.ibatis.sqlmap.engine.type.StringTypeHandler#":
                    "#{s,javaType=java.lang.String,jdbcType=VARCHAR,typeHandler=org.apache.ibatis.type.StringTypeHandler}";
            String session=legacy?"com.ibatis.sqlmap.client.SqlMapClient":"org.apache.ibatis.session.SqlSession";
            String method=legacy?"queryForObject":"selectOne";
            String caller="import java.util.Map; class Calls {void run("+session+" db){db."+method+
                    "(\"app.lookup\",Map.of(\"s\",\"한글\"));}}";
            for (DialectProfile.TextWidth unit:DialectProfile.TextWidth.values()) {
                boolean bytes=unit==DialectProfile.TextWidth.UTF8_BYTES;
                DialectProfile from=new DialectProfile(bytes?Dialect.ORACLE:Dialect.POSTGRESQL,bytes?"19c":"16",null,false,unit);
                DialectProfile to=new DialectProfile(bytes?Dialect.TIBERO:Dialect.MYSQL,bytes?"7":"8.0",null,false,unit);
                SqlEngine engine=new SqlEngine();
                FileExtractors extractor=new FileExtractors(from,to,engine,new ScriptPlanner(engine));
                for (int width:new int[]{1,2,6}) {
                    String xml="<"+root+" namespace='app'><select id='lookup'>SELECT CAST("+marker+" AS "+
                            (bytes?"VARCHAR2":"VARCHAR")+"("+width+")) AS v"+(bytes?" FROM DUAL":"")+"</select></"+root+">";
                    MapperXml mapper=new MapperXml(xml);
                    ReferenceIndex index=new ReferenceIndex();
                    List<MapperSymbol> symbols=new ArrayList<>();
                    mapper.symbols(symbols::add);
                    index.add("mapper.xml",xml,symbols);
                    symbols.clear();
                    extractor.plan("java",caller,"java",Collections.emptyList(),"","",symbols::add);
                    index.add("Calls.java",caller,symbols);
                    MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
                    UnitPlan plan=mapper.plan(from,to,engine,ignored->{},new MapperXml.Fragments(),inputs).get(0);
                    assertEquals(root+" "+unit+" "+width+" "+plan.diagnostic,
                            unit!=DialectProfile.TextWidth.UNCONFIRMED && width>=(bytes?6:2),plan.diagnostic.isEmpty());
                }
            }
        }
    }

    @Test public void bothMapperFamiliesRequireEveryCallerForIntegerNarrowing() throws Exception {
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16"),server=new DialectProfile(Dialect.SQLSERVER,"2022");
        SqlEngine engine=new SqlEngine();
        FileExtractors extractors=new FileExtractors(pg,server,engine,new ScriptPlanner(engine));
        for (boolean legacy:new boolean[]{false,true}) {
            String root=legacy?"sqlMap":"mapper";
            String marker=legacy?"#n,javaType=java.lang.Integer,jdbcType=INTEGER,handler=com.ibatis.sqlmap.engine.type.IntegerTypeHandler#":
                    "#{n,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
            String xml="<"+root+" namespace='app'><select id='lookup'>SELECT CAST("+marker+
                    " AS SMALLINT) AS n</select></"+root+">";
            String session=legacy?"com.ibatis.sqlmap.client.SqlMapClient":"org.apache.ibatis.session.SqlSession";
            String method=legacy?"queryForObject":"selectOne";
            for (String second:Arrays.asList("23","40000","outside")) {
                ReferenceIndex index=new ReferenceIndex();
                MapperXml mapper=new MapperXml(xml);
                List<MapperSymbol> symbols=new ArrayList<>();
                mapper.symbols(symbols::add);
                index.add("mapper.xml",xml,symbols);
                for (String value:Arrays.asList("7",second)) {
                    String java="import java.util.Map; class Calls {void run("+session+" db,Object outside){db."+
                            method+"(\"app.lookup\",Map.of(\"n\","+value+"));}}";
                    symbols.clear();
                    extractors.plan("java",java,"java",Collections.emptyList(),"","",symbols::add);
                    index.add(value.equals("7")?"A.java":"B.java",java,symbols);
                }
                MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
                BindContract capacity=inputs.inputCapacity(legacy,"app.lookup","n",java.sql.JDBCType.INTEGER);
                if (second.equals("outside")) assertNull(capacity);
                else assertNotNull(root,capacity);
                assertNull(inputs.inputCapacity(!legacy,"app.lookup","n",java.sql.JDBCType.INTEGER));
                UnitPlan plan=mapper.plan(pg,server,engine,ignored->{},new MapperXml.Fragments(),inputs).get(0);
                assertEquals(root+" "+second+" "+plan.diagnostic,second.equals("23"),plan.diagnostic.isEmpty());
            }
        }
    }

    @Test public void mapperSearchChecksSparseOffsetsAcrossIndependentCallers() throws Exception {
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0"),server=new DialectProfile(Dialect.SQLSERVER,"2022");
        SqlEngine engine=new SqlEngine();
        FileExtractors extractors=new FileExtractors(server,mysql,engine,new ScriptPlanner(engine));
        for (boolean legacy:new boolean[]{false,true}) {
            String root=legacy?"sqlMap":"mapper";
            String marker=legacy?"#n,javaType=java.lang.Integer,jdbcType=INTEGER,handler=com.ibatis.sqlmap.engine.type.IntegerTypeHandler#":
                    "#{n,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
            String xml="<"+root+" namespace='app'><select id='lookup'>SELECT CAST(CHARINDEX('1','10000000001',"+marker+
                    ") AS DECIMAL(1,0)) AS [pos]</select></"+root+">";
            String session=legacy?"com.ibatis.sqlmap.client.SqlMapClient":"org.apache.ibatis.session.SqlSession";
            String method=legacy?"queryForObject":"selectOne";
            for (String second:Arrays.asList("12","11","outside")) {
                ReferenceIndex index=new ReferenceIndex();
                MapperXml mapper=new MapperXml(xml);
                List<MapperSymbol> symbols=new ArrayList<>();
                mapper.symbols(symbols::add);
                index.add("mapper.xml",xml,symbols);
                for (String value:Arrays.asList("1",second)) {
                    String java="import java.util.Map; class Calls {void run("+session+" db,Object outside){db."+
                            method+"(\"app.lookup\",Map.of(\"n\","+value+"));}}";
                    symbols.clear();
                    extractors.plan("java",java,"java",Collections.emptyList(),"","",symbols::add);
                    index.add(value.equals("1")?"A.java":"B.java",java,symbols);
                }
                MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
                BindContract capacity=inputs.inputCapacity(legacy,"app.lookup","n",java.sql.JDBCType.INTEGER);
                if (second.equals("outside")) assertNull(capacity);
                else assertNotNull(root,capacity);
                assertNull(inputs.inputCapacity(!legacy,"app.lookup","n",java.sql.JDBCType.INTEGER));
                UnitPlan plan=mapper.plan(server,mysql,engine,ignored->{},new MapperXml.Fragments(),inputs).get(0);
                assertEquals(root+" "+second+" "+plan.diagnostic,second.equals("12"),!plan.edits.isEmpty());
            }
        }
    }

    @Test public void scalarProxyAndNamedMapShareOnlyProvenDirectProperties() throws Exception {
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0");
        DialectProfile server=new DialectProfile(Dialect.SQLSERVER,"2022");
        SqlEngine engine=new SqlEngine();
        FileExtractors extractors=new FileExtractors(mysql,server,engine,new ScriptPlanner(engine));
        String xml="<mapper namespace=\"app.Pay\"><select id=\"pay\">SELECT 1</select></mapper>";
        String declaration="package app; import java.math.BigDecimal; public interface Pay { int pay(BigDecimal amount); }";
        String wrapper="import app.Pay; import java.math.BigDecimal; import java.util.Map; class Calls { "+
                "void run(org.apache.ibatis.session.SqlSession db){ ";
        String scalar=wrapper+"Pay p=db.getMapper(Pay.class); p.pay(new BigDecimal(\"123.4\")); }}";
        String named=wrapper+"db.selectOne(\"app.Pay.pay\",Map.of(\"amount\",new BigDecimal(\"7.89\"))); }}";
        for (boolean first:new boolean[]{true,false}) for (boolean absent:new boolean[]{false,true}) {
            ReferenceIndex index=new ReferenceIndex();
            List<MapperSymbol> symbols=new ArrayList<>();
            new MapperXml(xml).symbols(symbols::add);
            index.add("pay.xml",xml,symbols);
            String map=absent?named.replace("\"amount\"","\"other\""):named;
            int ordinal=0;
            for (String code:Arrays.asList(declaration,first?scalar:map,first?map:scalar)) {
                symbols.clear();
                extractors.plan("java",code,"java",Collections.emptyList(),"","",symbols::add);
                index.add("source"+ordinal++ +".java",code,symbols);
            }
            MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
            BindContract actual=inputs.decimalCapacity("app.Pay.pay","amount");
            if (absent) assertNull(actual);
            else assertEquals(BindContract.decimal(new java.math.BigDecimal("999.99")).decimalCapacity(),actual);
            assertNull(inputs.decimalCapacity("app.Pay.pay","nested.amount"));
        }
    }

    @Test public void callerCapacityRequiresEvidenceFromEveryJavaInvocation() throws Exception {
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0");
        DialectProfile server=new DialectProfile(Dialect.SQLSERVER,"2022");
        SqlEngine engine=new SqlEngine();
        FileExtractors extractors=new FileExtractors(mysql,server,engine,new ScriptPlanner(engine));
        String xml="<mapper namespace=\"app\"><select id=\"pay\">SELECT 1</select></mapper>";
        for (boolean known:new boolean[]{true,false}) {
            ReferenceIndex index=new ReferenceIndex();
            List<MapperSymbol> symbols=new ArrayList<>();
            new MapperXml(xml).symbols(symbols::add);
            index.add("mapper.xml",xml,symbols);
            for (String value:Arrays.asList("new BigDecimal(\"123.4\")",known?"new BigDecimal(\"7.89\")":"external")) {
                String java="import java.math.BigDecimal; import java.util.Map; class Calls {"+
                        " void run(org.apache.ibatis.session.SqlSession session,BigDecimal external) {"+
                        " session.selectOne(\"app.pay\",Map.of(\"amount\","+value+")); }}";
                symbols.clear();
                extractors.plan("java",java,"java",Collections.emptyList(),"","",symbols::add);
                index.add(value.contains("123")?"A.java":"B.java",java,symbols);
            }
            MapperXml.Inputs inputs=index.resolveInputs(Collections.emptyMap(),Collections.emptyMap());
            BindContract actual=inputs.decimalCapacity("app.pay","amount");
            if (known) assertEquals(BindContract.decimal(new java.math.BigDecimal("999.99")).decimalCapacity(),actual);
            else assertNull(actual);
        }
    }

    @Test public void staticVerificationPreservesStatusWhenDeliveryFails() {
        String[] statuses={"PASSED","MISMATCH","PARTIAL","ERROR"};
        int[] codes={0,4,3,5};
        for (int i=0;i<statuses.length;i++) {
            boolean verified=i==0;
            VerificationResult result=new VerificationResult(statuses[i],verified?"":"PRIOR_FAILURE","plan",
                    verified,2,Collections.emptyMap()).withEvidence("plan","configuration","schema");
            assertEquals(codes[i],result.exitCode());
            assertEquals(verified,result.staticVerified);
            assertEquals(2,result.compared);
            VerificationResult delivery=result.withDelivery(Collections.singletonList("LISTENER_FAILED"));
            assertEquals(5,delivery.exitCode());
            assertEquals(result.verification,delivery.verification);
            assertEquals(result.evidence.checksum,delivery.evidence.checksum);
        }
    }
}
