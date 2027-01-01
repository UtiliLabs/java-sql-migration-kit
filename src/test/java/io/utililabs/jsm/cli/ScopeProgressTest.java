package io.utililabs.jsm.cli;

import com.google.gson.*;
import io.utililabs.jsm.api.*;
import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;
import io.utililabs.jsm.source.SourceDocument;
import io.utililabs.jsm.source.TextEdit;
import io.utililabs.jsm.extract.MapperXml;
import io.utililabs.jsm.extract.JdbcSource;
import io.utililabs.jsm.sql.BindContract;
import io.utililabs.jsm.sql.SqlEngine;
import io.utililabs.jsm.sql.Dialect;
import io.utililabs.jsm.sql.DialectProfile;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import picocli.CommandLine;
import static org.junit.Assert.*;

public class ScopeProgressTest {
    @Rule public TemporaryFolder files=new TemporaryFolder();
    private static final String SQL="SELECT CAST(7 AS INT) AS [OrderId]";
    private Path write(Path file,String value) throws IOException {
        Files.createDirectories(file.getParent());
        return Files.write(file,value.getBytes(StandardCharsets.UTF_8));
    }
    private MigrationRequest.Builder request(Path... inputs) {
        return MigrationRequest.builder().sources(Arrays.asList(inputs)).from("sqlserver").to("postgresql");
    }

    @Test public void offlineDefaultsBuildIndependentReadOnlyPlansInEveryDirection() throws Exception {
        Set<String> edges=new HashSet<>();
        Path root=files.newFolder("경로 with spaces").toPath();
        try (JsmSession session=Jsm.open()) {
            for (Dialect from:Dialect.values()) {
                String sql=io.utililabs.jsm.sql.DialectVerifierTest.decimalProjection(from);
                Path source=write(root.resolve(from.id()+".sql"),sql);
                java.nio.file.attribute.FileTime modified=Files.getLastModifiedTime(source);
                for (Dialect to:Dialect.values()) {
                    if (from==to) continue;
                    String edge=from.id()+" -> "+to.id();
                    assertTrue(edges.add(edge));
                    MigrationRequest request=MigrationRequest.builder().sources(Collections.singletonList(source))
                            .from(from.id()).to(to.id()).build();
                    MigrationResult result=session.convert(request);
                    if (from==Dialect.TIBERO || to==Dialect.TIBERO) {
                        // SYS.DUAL is certified only for Tibero's declared baseline.
                        assertEquals(edge,3,result.exitCode());
                        assertEquals(edge,0,result.getPlan().get(0).changes);
                        assertFalse(result.getDiagnostics().isEmpty());
                        assertEquals(edge,"SINGLE_ROW_RELATION_PROFILE_REQUIRED",result.getDiagnostics().get(0).code);
                        assertTrue(result.getDiagnostics().get(0).action.contains("--from-version"));
                        MigrationRequest pinned=MigrationRequest.builder().source(source)
                                .from(from.id()).fromVersion(from.baseline).to(to.id()).toVersion(to.baseline).build();
                        result=session.convert(pinned);
                    }
                    assertEquals(edge+(result.getDiagnostics().isEmpty()?"":" "+result.getDiagnostics().get(0).code),0,result.exitCode());
                    assertEquals(edge,1,result.progress.totalFiles);
                    assertEquals(edge,1,result.progress.ready+result.progress.unchanged);
                    assertEquals(edge,1,result.getPlan().size());
                    MigrationResult.Entry entry=result.getPlan().get(0);
                    assertEquals(edge,io.utililabs.jsm.source.FileInput.hash(sql.getBytes(StandardCharsets.UTF_8)),entry.sha256);
                    String target=io.utililabs.jsm.sql.DialectVerifierTest.decimalProjection(to);
                    assertEquals(edge,!target.equals(sql),entry.changes>0);
                    assertEquals(edge,modified,Files.getLastModifiedTime(source));
                    assertArrayEquals(edge,sql.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
                }
            }
        }
        assertEquals(30,edges.size());
    }

    @Test public void ambiguousPropertiesRetainWholeStatementLocationsAndNoEdits() throws Exception {
        Path root=files.getRoot().toPath();
        Path one=write(root.resolve("one.properties"),"\n"+SQL+";");
        Path two=write(root.resolve("two.properties"),SQL+";\r\n"+SQL+";");
        Path good=write(root.resolve("other.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(one,two,good).build());
            assertEquals(1,result.progress.ready);
            for (String name:Arrays.asList("one.properties","two.properties")) {
                assertTrue(result.getDiagnostics().stream().anyMatch(d->d.path.endsWith(name) && d.line==2 &&
                        d.code.equals("EMBEDDED_SQL_CONTEXT_REQUIRED")));
                assertTrue(result.getPlan().stream().filter(e->e.path.endsWith(name)).allMatch(e->e.changes==0));
            }
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("STRUCTURED_DUPLICATE_KEY")));
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("STRUCTURED_SQL_CONTAINER_AMBIGUOUS")));
        }
    }

    @Test public void utf16MapperDiscoveryUsesContentAcrossMixedRoots() throws Exception {
        Path root=files.getRoot().toPath();
        Path folder=Files.createDirectory(root.resolve("queries"));
        Path legacy=folder.resolve("legacy");
        Path modern=root.resolve("billing.data");
        String opening="\ufeff \r\n<!-- 청구 -->\r\n";
        String ibatis=opening+"<sqlMap namespace='Legacy'><select id='old'>"+SQL+"</select></sqlMap>";
        String mybatis=opening+"<mapper namespace='Bills'><select id='read'>"+SQL+"</select></mapper>";
        Files.write(legacy,ibatis.getBytes(StandardCharsets.UTF_16BE));
        Files.write(modern,mybatis.getBytes(StandardCharsets.UTF_16LE));
        Path ambiguous=folder.resolve("unknown");
        Files.write(ambiguous,mybatis.substring(1).getBytes(StandardCharsets.UTF_16LE));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(folder,modern).build());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.path.endsWith("unknown") &&
                    d.code.equals("XML_ENCODING_REQUIRED")));
            for (Path path:Arrays.asList(legacy,modern)) {
                MigrationResult.Entry entry=result.getPlan().stream().filter(e->e.path.endsWith(path.getFileName().toString()) &&
                        e.status.equals("READY_STATIC")).findFirst().get();
                assertEquals("xml",result.getFileTypes().get(entry.path));
                MigrationResult.Change change=entry.ranges.get(0);
                assertEquals(2+2*change.start,change.byteStart);
                assertEquals(2+2*change.end,change.byteEnd);
            }
            assertArrayEquals(ibatis.getBytes(StandardCharsets.UTF_16BE),Files.readAllBytes(legacy));
            assertArrayEquals(mybatis.getBytes(StandardCharsets.UTF_16LE),Files.readAllBytes(modern));
        }
    }

    @Test public void extensionOperationsUseLayerOrderAndCountTheWholeYamlDocument() throws Exception {
        Path yaml=files.newFile("layers.yml").toPath();
        write(yaml,"source: {extensions: [sql], add-extensions: [xml]}\n");
        for (boolean replace:new boolean[]{true,false}) {
            StringWriter stdout=new StringWriter(),stderr=new StringWriter();
            List<String> args=new ArrayList<>(Arrays.asList("convert","-C",yaml.toString(),"--show-config","-F","json"));
            MigrationRequest.Builder api=Configuration.requestBuilder(yaml);
            if (replace) {
                args.addAll(Arrays.asList("--extensions","qry"));
                api.extensions(Collections.singletonList("qry"));
            }
            args.addAll(Arrays.asList("--add-extensions","custom"));
            api.addExtensions(Collections.singletonList("custom"));
            int code=Main.commandLine().setOut(new PrintWriter(stdout,true)).setErr(new PrintWriter(stderr,true))
                    .execute(args.toArray(new String[0]));
            assertEquals(stderr.toString(),0,code);
            int count=JsonParser.parseString(stdout.toString()).getAsJsonObject().get("extensionCount").getAsInt();
            assertEquals(replace?2:3,count);
            assertEquals(api.redactedSettings().get("extensionCount"),count);
        }
        String full="{}\n#"+String.join("",Collections.nCopies(1048572,"a"));
        write(yaml,full);
        assertNotNull(Configuration.requestBuilder(yaml));
        write(yaml,full+"a");
        assertEquals("YAML_SIZE_LIMIT",assertThrows(InvalidInput.class,()->Configuration.load(yaml)).getMessage());
    }

    @Test public void yamlSchemaRejectsExcessDepthExtraDocumentsAndUnknownKeys() throws Exception {
        Path yaml=files.newFile("input.yml").toPath();
        for (String invalid:Arrays.asList("source: {secret: 1}", "limits: {threads: '2'}",
                "source: {path: !!java.lang.String secret}", "source: {path: &p [secret], include: *p}",
                "{}\n---\nsource: {path: secret}", "limits: "+String.join("",Collections.nCopies(40,"["))+
                        "secret"+String.join("",Collections.nCopies(40,"]")))) {
            write(yaml,invalid);
            InvalidInput error=assertThrows(InvalidInput.class,()->Configuration.requestBuilder(yaml));
            assertFalse(error.getMessage().contains("secret"));
        }
    }

    @Test public void yamlNullRequiresAnExplicitlyNullableSetting() throws Exception {
        Path yaml=files.newFile("nulls.yml").toPath();
        String migration="migration:\n  from: mysql\n  to: postgresql\n";
        write(yaml,migration+"  schema-source: null\n  schema-target: ~\n");
        assertNotNull(Configuration.requestBuilder(yaml));
        for (String invalid:Arrays.asList("null","source: null","limits: ~","report:","apply: null",
                "source: {parameter-styles: null}","source: {profiles: [null]}",
                "source: {mapper-database-ids: {secret: null}}","migration: {table-mapping: null}")) {
            write(yaml,invalid);
            assertThrows(InvalidInput.class,()->Configuration.load(yaml));
            assertThrows(InvalidInput.class,()->Configuration.requestBuilder(yaml));
        }
    }

    @Test public void yamlRequestUsesOneSafeDocumentAndExplicitOverrides() throws Exception {
        Path folder=files.getRoot().toPath().toRealPath();
        Path first=write(folder.resolve("first.sql"),SQL),other=write(folder.resolve("other.sql"),SQL);
        String sources="source:\n  path: ['"+first+"', '"+other+"']\n";
        String migration="migration:\n  from: sqlserver\n  to: postgresql\n";
        Path yaml=write(folder.resolve("settings.yml"),sources+migration+"limits:\n  threads: 2\n");
        try (JsmSession session=Jsm.open()) {
            MigrationRequest.Builder settings=Configuration.requestBuilder(yaml);
            MigrationRequest both=settings.build();
            MigrationRequest single=settings.source(first).build();
            assertEquals(2,both.getLimits().threads);
            assertEquals(2,session.convert(both).getSources().size());
            assertEquals(1,session.convert(single).getSources().size());
        }
        for (String invalid:Arrays.asList("source:\n  path: [&file secret, *file]\n",
                "source:\n  path: \"secret\\0x\"\n","report:\n  directory: \"secret\\0x\"\n",
                "source:\n  path: secret\n  path: other\n","source:\n  path: !!set {secret: null}\n",
                "limits:\n  threads: !!int secret\n","limits:\n  threads: "+String.join("",Collections.nCopies(1000,"9"))+"\n",
                "apply:\n  enabled: true\n")) {
            write(yaml,migration+invalid);
            IllegalArgumentException failure=assertThrows(IllegalArgumentException.class,()->Configuration.requestBuilder(yaml));
            assertFalse(failure.getMessage().contains("secret"));
        }
    }

    @Test public void scriptDelimitersAndCommentsAreNotAdditionalSqlOutcomes() throws Exception {
        Path script=files.getRoot().toPath().resolve("batches.sql");
        String text="SELECT CAST(1 AS INT) AS [First]\r\nGO\r\n"+
                "/* SELECT 3 */ SELECT CAST(2 AS INT) AS [Second]\r\nGO\r\n";
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(write(script,text)).build());
            assertEquals(2,result.progress.totalSql);
            assertEquals(2,result.progress.ready);
            assertEquals(0,result.progress.unchanged);
            assertEquals(result.sqlCoverage.ready,result.progress.ready);
            assertTrue(result.getPlan().stream().anyMatch(e->e.sqlUnits==0 && e.changes>0));
        }
    }

    @Test public void doctorChecksAllInputsWithoutCreatingOutputOrGrantingWriteAccess() throws Exception {
        Path root=files.getRoot().toPath(),source=write(root.resolve("query.sql"),SQL),out=root.resolve("new/report");
        Path config=write(root.resolve("settings.yaml"),"apply:\n  enabled: true\n");
        assertThrows(IllegalArgumentException.class,()->Configuration.load(config));
        assertNotNull(Configuration.load(config,true));
        write(config,"apply:\n  enabled: true\n  backup: false\n");
        assertThrows(IllegalArgumentException.class,()->Configuration.load(config,true));
        write(config,"migration:\n  from: sqlserver\n  to: postgresql\n");
        StringWriter output=new StringWriter();
        CommandLine cli=Main.commandLine().setOut(new PrintWriter(output,true));
        assertEquals(2,cli.execute("d","-C",config.toString(),"-s",source.toString(),"-s",root.resolve("missing").toString(),
                "-o",out.toString(),"-F","json"));
        JsonObject status=JsonParser.parseString(output.toString()).getAsJsonObject();
        assertTrue(status.get("source[1]").getAsBoolean());
        assertFalse(status.get("source[2]").getAsBoolean());
        assertEquals("NOT_CHECKED",status.get("source[2].inPlaceProvider").getAsString());
        try (DirectoryStream<Path> stream=Files.newDirectoryStream(root)) {
            boolean available=java.io.File.separatorChar=='\\' && "NTFS".equalsIgnoreCase(Files.getFileStore(root).type())
                    || stream instanceof SecureDirectoryStream && Files.getFileStore(root).supportsFileAttributeView("posix");
            assertEquals(available?"AVAILABLE":"ATOMIC_SOURCE_REPLACEMENT_UNAVAILABLE",
                    status.get("source[1].inPlaceProvider").getAsString());
            assertEquals(!available,status.has("inPlaceAction"));
        }
        assertTrue(status.get("outputWritable").getAsBoolean());
        StringWriter invalid=new StringWriter();
        Path misplaced=source.resolve("..").resolve(root.relativize(out));
        assertEquals(2,Main.commandLine().setOut(new PrintWriter(invalid,true)).execute("d","-s",source.toString(),
                "-o",misplaced.toString(),"-F","json"));
        assertFalse(JsonParser.parseString(invalid.toString()).getAsJsonObject().get("outputWritable").getAsBoolean());
        assertFalse(Files.exists(out.getParent()));
        assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
    }

    @Test public void doctorRejectsOverlappingReferenceRootsWithoutDisclosingPaths() throws Exception {
        Path root=files.getRoot().toPath(),source=files.newFolder("work").toPath();
        Path shared=write(source.resolve("shared.sql"),SQL);
        Path cfg=write(root.resolve("settings.yaml"),"source:\n  reference-roots: ['"+shared.toString().replace('\\','/')+"']\n");
        Path output=root.resolve("review");
        StringWriter result=new StringWriter();
        assertEquals(2,Main.commandLine().setOut(new PrintWriter(result,true)).execute("doctor","-C",cfg.toString(),
                "-s",source.toString(),"-F","json","-o",output.toString()));
        JsonObject status=JsonParser.parseString(result.toString()).getAsJsonObject();
        for (String field:Arrays.asList("source[1]","reference[1]")) {
            assertFalse(status.get(field).getAsBoolean());
            assertEquals("SOURCE_AUTHORITY_CONFLICT",status.get(field+".issue").getAsString());
        }
        assertFalse(result.toString().contains("shared.sql"));
        assertFalse(Files.exists(output));
    }

    @Test public void previousRunArtifactsCannotBecomeInputsUnderAnotherOutputRoot() throws Exception {
        Path root=files.newFolder("project").toPath();
        Path output=root.resolve("history");
        String id="12345678-1234-1234-1234-123456789abc";
        Path saved=write(output.resolve("write-"+id+"/00000000.before"),SQL);
        for (String file:Arrays.asList("write-"+id+"/00000000.after","."+id+".part","application-"+id+".json",
                "verification-"+id+".json","recovery-"+id+".json")) write(output.resolve(file),SQL);
        write(output.resolve("write-current/source.sql"),SQL);
        write(root.resolve("src/test/query.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(root).include(Collections.singletonList("**")).build());
            assertEquals(2,result.progress.totalFiles);
            assertEquals(2,result.progress.ready);
            MigrationResult explicit=session.convert(request(saved).build());
            assertTrue(explicit.getDiagnostics().stream().anyMatch(d->d.code.equals("SOURCE_PROTECTED_PATH")));
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(saved));
        }
    }

    @Test public void prunedEntriesAreCountedOnceWithoutCountingUnseenChildren() throws Exception {
        Path root=files.newFolder("scope").toPath();
        String uuid="12345678-1234-1234-1234-123456789abc";
        for (String name:Arrays.asList("keep.sql","skip.sql","readme.txt","build/a.sql","build/b.sql",
                "private/p.sql",".jsm-export-"+uuid+"/copy.sql",".jsm-"+uuid+".tmp",".git"))
            write(root.resolve(name),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(root).include(Collections.singletonList("*.sql"))
                    .exclude(Arrays.asList("private","skip.sql")).build());
            assertEquals(1,result.getPlan().size());
            assertTrue(result.getPlan().get(0).path.endsWith("keep.sql"));
            Map<String,Long> reasons=result.progress.discoveryExclusions;
            assertEquals(Long.valueOf(2),reasons.get("DEFAULT_DIRECTORY"));
            assertEquals(Long.valueOf(2),reasons.get("PROTECTED_ENTRY"));
            assertEquals(Long.valueOf(1),reasons.get("EXCLUDED_DIRECTORY"));
            assertEquals(Long.valueOf(1),reasons.get("EXCLUDED_FILE"));
            assertEquals(Long.valueOf(1),reasons.get("OUTSIDE_INCLUDE"));
            assertEquals(1,result.progress.totalFiles);
            assertThrows(UnsupportedOperationException.class,reasons::clear);
        }
    }

    @Test public void parserAndSharedFragmentIndexesDoNotSerializeSourceGraphs() throws Exception {
        Gson json=new Gson();
        String sql="SELECT 73519 AS invoicePrivate /* confidential */";
        MapperXml mapper=new MapperXml(
                "<mapper namespace='invoicePrivate'><sql id='part'>"+sql+"</sql>"+
                "<select id='read'><include refid='part'/></select></mapper>");
        MapperXml.Fragments index=new MapperXml.Fragments();
        index.add("invoicePrivate.xml",mapper);
        io.utililabs.jsm.sql.SqlLexer lexer=new io.utililabs.jsm.sql.SqlLexer(sql,Dialect.POSTGRESQL,
                io.utililabs.jsm.sql.SqlLexer.Templates.NONE);
        io.utililabs.jsm.sql.SchemaCatalog schema=io.utililabs.jsm.sql.SchemaCatalog.ddl(
                "CREATE TABLE invoicePrivate (id INT)",new io.utililabs.jsm.sql.DialectProfile(Dialect.POSTGRESQL,"16"));
        for (Object value:Arrays.asList(mapper,index,lexer,schema,new SqlEngine(schema,schema))) {
            String serialized=json.toJson(value);
            assertFalse(serialized.toLowerCase(Locale.ROOT).contains("invoiceprivate"));
            assertFalse(serialized.contains("73519"));
            assertFalse(serialized.contains("confidential"));
        }
        assertTrue(mapper.elementCount()>1);
        assertFalse(lexer.read().isEmpty());
    }

    @Test public void defaultSerializationExcludesExecutablePayloadsButPreservesPlanEvidence() throws Exception {
        Gson json=new Gson();
        String input="SELECT CAST(73519 AS INT) AS [invoicePrivate] /* confidential */";
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().sql(input).from("sqlserver").to("postgresql").build());
            assertEquals(input.replace("[invoicePrivate]","\"invoicePrivate\""),result.getSql());
            io.utililabs.jsm.sql.SqlPlan raw=new SqlEngine().plan(input,Dialect.SQLSERVER,Dialect.POSTGRESQL);
            assertEquals(result.getSql(),raw.candidate);
            for (String serialized:Arrays.asList(json.toJson(result),json.toJson(raw),json.toJson(raw.edits))) {
                assertFalse(serialized.contains("invoicePrivate"));
                assertFalse(serialized.contains("73519"));
                assertFalse(serialized.contains("confidential"));
                assertTrue(serialized.contains("sourceContract"));
                assertTrue(serialized.contains("targetContract"));
            }
        }
    }

    @Test public void detachedAdapterAndBindingEvidenceCannotGrantConversion() throws Exception {
        String secret="privateLiteral73519";
        Gson json=new Gson();
        DialectProfile from=new DialectProfile(Dialect.SQLSERVER,"2022"),to=new DialectProfile(Dialect.POSTGRESQL,"16");
        SqlEngine engine=new SqlEngine();
        JdbcSource javaSource=new JdbcSource(
                "class Example { String value=\""+secret+"\"; }");
        MapperXml xml=new MapperXml(
                "<mapper namespace='demo'><select id='q'>SELECT '"+secret+"'</select></mapper>");
        BindContract marker=BindContract.varchar(secret);
        for (Object adapter:Arrays.asList(javaSource,xml,marker)) assertFalse(json.toJson(adapter).contains(secret));
        assertEquals("JAVA_SOURCE_REQUIRED",assertThrows(IllegalArgumentException.class,
                ()->json.fromJson(json.toJson(javaSource),javaSource.getClass()).plan(from,to,engine)).getMessage());
        assertEquals("MAPPER_SOURCE_REQUIRED",assertThrows(IllegalArgumentException.class,
                ()->json.fromJson(json.toJson(xml),xml.getClass()).plan(from,to,engine)).getMessage());
        assertEquals("BIND_TYPE_AND_NULLABILITY_REQUIRED",engine.planBindings("SELECT ? AS [x]",from,to,
                Collections.singletonList(json.fromJson(json.toJson(marker),marker.getClass())),false).diagnostic);
    }

    @Test public void serializedEvidenceCannotBeReplayedAsAnExecutablePatch() throws Exception {
        String input="SELECT CAST(73519 AS INT) AS [invoicePrivate] /* confidential */";
        MigrationRequest.Builder builder=MigrationRequest.builder().sql(input).from("sqlserver").to("postgresql");
        SourceDocument source=SourceDocument.decode(input.getBytes(StandardCharsets.UTF_8),StandardCharsets.UTF_8);
        TextEdit.Preview preview=new TextEdit.Preview(input);
        TextEdit edit=new SqlEngine().plan(input,Dialect.SQLSERVER,Dialect.POSTGRESQL).edits.get(0);
        assertTrue(preview.append(edit));
        String candidate=preview.finish();
        SourceDocument.Patch patch=source.prepare(Collections.singletonList(edit));
        assertEquals(candidate,new String(patch.materialize(),StandardCharsets.UTF_8));
        Gson json=new Gson();
        for (Object item:Arrays.asList(builder,builder.build(),source,preview,edit,patch)) {
            String evidence=json.toJson(item);
            assertFalse(evidence.contains("invoicePrivate"));
            assertFalse(evidence.contains("73519"));
            assertFalse(evidence.contains("confidential"));
            assertFalse(evidence.contains("\"bytes\""));
        }
        SourceDocument detached=json.fromJson(json.toJson(source),SourceDocument.class);
        assertEquals("PATCH_SOURCE_CONFLICT",assertThrows(IllegalArgumentException.class,
                ()->detached.location(0)).getMessage());
        TextEdit evidence=json.fromJson(json.toJson(edit),TextEdit.class);
        assertFalse(evidence.matchesSource(input));
        assertFalse(evidence.follows(null));
        assertEquals("PATCH_SOURCE_CONFLICT",assertThrows(IllegalArgumentException.class,
                ()->evidence.remap(edit.range,edit.original,edit.replacement)).getMessage());
        assertEquals("PATCH_SOURCE_CONFLICT",assertThrows(IllegalArgumentException.class,
                ()->evidence.withEvidence("source","target")).getMessage());
        assertFalse(new TextEdit.Preview(input).append(evidence));
        assertEquals("PATCH_SOURCE_CONFLICT",assertThrows(IllegalArgumentException.class,
                ()->source.prepare(Collections.singletonList(evidence))).getMessage());
        TextEdit.Preview restored=json.fromJson(json.toJson(preview),TextEdit.Preview.class);
        assertThrows(IllegalStateException.class,restored::length);
        assertThrows(IllegalStateException.class,restored::isEmpty);
        assertEquals("PATCH_SOURCE_CONFLICT",assertThrows(IllegalStateException.class,restored::finish).getMessage());
    }

    @Test public void sharedSnapshotKeepsSessionChecksSeparateForEachSource() throws Exception {
        Path root=files.getRoot().toPath();
        Path good=write(root.resolve("good.sql"),SQL),bad=write(root.resolve("bad.sql"),SQL);
        Path snapshot=write(root.resolve("schema.json"),"{\"schemaVersion\":1,\"environment\":{"+
                "\"dialect\":\"sqlserver\",\"product\":\"Microsoft SQL Server\",\"version\":\"16.0\","+
                "\"session.locale\":\"us_english\"},\"tables\":[],\"columns\":[],\"routines\":[],\"arguments\":[]}");
        MigrationRequest.Builder builder=request(good,bad);
        for (String file:Arrays.asList("good.sql","bad.sql")) {
            DialectProfile profile=new DialectProfile(Dialect.SQLSERVER,"2022",null,false,
                    DialectProfile.TextWidth.UNCONFIRMED,null,DialectProfile.Backslash.UNKNOWN,
                    Collections.singletonMap("locale",file.equals("good.sql")?"us_english":"Italian"));
            builder.sourceProfile(SourceProfile.files(file,profile).withSchema(snapshot));
        }
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(builder.build());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.path.endsWith("bad.sql") &&
                    d.code.equals("SCHEMA_JDBC_SESSION_ATTRIBUTE_MISMATCH")));
            assertTrue(result.getPlan().stream().anyMatch(e->e.path.endsWith("good.sql") && e.changes>0));
            assertFalse(result.getPlan().stream().anyMatch(e->e.path.endsWith("bad.sql") && e.changes>0));
        }
    }

    @Test public void sessionIdentityIsScopedAndEquivalentInYamlAndApi() throws Exception {
        Path root=files.getRoot().toPath(),sql=write(root.resolve("sample.sql"),SQL);
        Path yaml=write(root.resolve("settings.yml"),"migration:\n  from: sqlserver\n  to: postgresql\n"+
                "  from-session: {locale: 'us_english'}\n  to-session: {timezone: 'UTC'}\n"+
                "source:\n  profiles:\n    - glob: 'sample.sql'\n      from: sqlserver\n      from-session: {locale: 'Italian'}\n");
        Configuration settings=Configuration.load(yaml);
        MigrationRequest.Builder configured=request(sql).sessionProfiles(settings.fromSession,settings.toSession);
        settings.sourceProfiles.forEach(configured::sourceProfile);
        DialectProfile local=new DialectProfile(Dialect.SQLSERVER,null,null,false,DialectProfile.TextWidth.UNCONFIRMED,
                null,DialectProfile.Backslash.UNKNOWN,Collections.singletonMap("locale","Italian"));
        MigrationRequest.Builder api=request(sql).sessionProfiles(Collections.singletonMap("locale","us_english"),
                Collections.singletonMap("timezone","UTC")).sourceProfile(SourceProfile.files("sample.sql",local));
        try (JsmSession session=Jsm.open()) {
            MigrationResult plan=session.convert(configured.build());
            assertEquals(0,plan.exitCode());
            assertEquals(1,plan.getSourceProfiles().size());
            assertEquals(plan.configurationHash,session.convert(api.build()).configurationHash);
            api.sessionProfiles(settings.fromSession,Collections.singletonMap("timezone","Asia/Seoul"));
            assertNotEquals(plan.configurationHash,session.convert(api.build()).configurationHash);
        }
    }

    @Test public void decodedJavaValuesKeepEscapesAndUntouchedLiterals() throws Exception {
        String body="class Reader {String note=\"[outside]\"; void run(java.sql.Connection c) throws Exception {"+
                "c.prepareStatement(\"SELECT /* \\\"한글\\\" */\\r\\n\" + "+
                "\"CAST(7 AS INT) AS [a],\\tCAST(9 AS INT) AS [b]\");}}";
        Path file=write(files.getRoot().toPath().resolve("Reader.java"),body);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(file).build());
            assertEquals(result.getDiagnostics().isEmpty()?"":result.getDiagnostics().get(0).code,0,result.exitCode());
            MigrationResult.Entry item=result.getPlan().get(0);
            assertEquals(2,item.changes);
            assertEquals(body.indexOf("[a]"),item.ranges.get(0).start);
            assertEquals(body.indexOf("[b]"),item.ranges.get(1).start);
            assertEquals(body,new String(Files.readAllBytes(file),StandardCharsets.UTF_8));
        }
    }

    @Test public void privateSqlAliasesRequireEveryTerminalConsumer() throws Exception {
        Path file=files.getRoot().toPath().resolve("Shared.java");
        String source="class Shared {private static final String SQL=\"SELECT CAST(? AS INT) AS [Code]\";"+
                "void run(java.sql.Connection c) throws Exception {final String first=Shared.SQL; final String second=first;"+
                "java.sql.PreparedStatement a=c.prepareStatement(second);a.setInt(1,1);a.executeQuery();"+
                "java.sql.PreparedStatement b=c.prepareStatement(first);b.setInt(1,2);b.executeQuery();}}";
        try (JsmSession session=Jsm.open()) {
            MigrationRequest request=request(write(file,source)).build();
            MigrationResult ready=session.convert(request);
            assertEquals(2,ready.progress.ready);
            assertEquals(1,ready.getPlan().stream().mapToInt(e->e.changes).sum());
            assertTrue(ready.getPlan().stream().anyMatch(e->e.changes==1 && e.ranges.get(0).start==source.indexOf("[Code]")));
            String local=source.replace("private static final String SQL=\"SELECT CAST(? AS INT) AS [Code]\";","")
                    .replace("final String first=Shared.SQL;","final String first=\"SELECT CAST(? AS INT) AS [Code]\";");
            write(file,local);
            MigrationResult localPlan=session.convert(request);
            assertEquals(2,localPlan.progress.ready);
            assertEquals(1,localPlan.getPlan().stream().mapToInt(e->e.changes).sum());
            for (String invalid:Arrays.asList(local.replace("a.setInt","a.setLong"),source.replace("b.setInt","b.setLong"),
                    source.replace("b.executeQuery();","b.executeQuery();System.out.println(second);"))) {
                write(file,invalid);
                MigrationResult protectedGroup=session.convert(request);
                assertTrue(protectedGroup.getPlan().stream().allMatch(e->e.changes==0));
                assertTrue(protectedGroup.getDiagnostics().stream().anyMatch(d->d.code.startsWith("JAVA_SHARED_")));
            }
        }
    }

    @Test public void mixedJdbcConsumersUseTheSourceIdentifierRules() throws Exception {
        Path file=files.getRoot().toPath().resolve("Shared.java");
        String java="class Shared {void run(java.sql.Connection c) throws Exception {"+
                "final String sql=\"SELECT CAST(1 AS INT) AS [key?]\";"+
                "java.sql.Statement a=c.createStatement();a.executeQuery(sql);"+
                "java.sql.PreparedStatement b=c.prepareStatement(sql);b.executeQuery();}}";
        try (JsmSession session=Jsm.open()) {
            MigrationRequest task=request(write(file,java)).build();
            MigrationResult result=session.convert(task);
            assertFalse(result.getDiagnostics().stream().anyMatch(d->d.code.equals("JAVA_SHARED_BIND_CONFLICT")));
            assertEquals(2,result.progress.totalSql);
            write(file,java.replace("CAST(1","CAST(?"));
            MigrationResult conflict=session.convert(task);
            assertTrue(conflict.getDiagnostics().stream().anyMatch(d->d.code.equals("JAVA_SHARED_BIND_CONFLICT")));
            assertTrue(conflict.getPlan().stream().allMatch(e->e.changes==0));
        }
    }

    @Test public void sharedLocalRequiresCompatibleBindingsAndNoEscapes() throws Exception {
        Path file=files.getRoot().toPath().resolve("Reader.java");
        String java="class Reader {void run(java.sql.Connection c) throws Exception {"+
                "final String sql=\"SELECT CAST(\" + \"? AS INT) AS [value]\";"+
                "java.sql.PreparedStatement a=c.prepareStatement(sql);a.setInt(1,1);a.executeQuery();"+
                "java.sql.PreparedStatement b=c.prepareStatement(sql);b.setInt(1,2);b.executeQuery();}}";
        try (JsmSession session=Jsm.open()) {
            MigrationRequest task=request(write(file,java)).build();
            MigrationResult result=session.convert(task);
            assertEquals(result.getDiagnostics().isEmpty()?"":result.getDiagnostics().get(0).code,0,result.exitCode());
            assertEquals(2,result.progress.ready);
            assertEquals(2,result.progress.totalSql);
            assertEquals(1,result.getPlan().stream().mapToInt(e->e.changes).sum());
            write(file,java.replace("b.setInt","b.setLong"));
            MigrationResult conflict=session.convert(task);
            assertTrue(conflict.getDiagnostics().stream().anyMatch(d->d.code.equals("JAVA_SHARED_BIND_CONFLICT")));
            assertTrue(conflict.getPlan().stream().allMatch(e->e.changes==0));
            write(file,java.replace("}}","System.out.println(sql);}}"));
            MigrationResult escape=session.convert(task);
            assertTrue(escape.getDiagnostics().stream().anyMatch(d->d.code.equals("JAVA_SHARED_USAGE_REQUIRED")));
            assertTrue(escape.getPlan().stream().allMatch(e->e.changes==0));
        }
    }

    @Test public void localFragmentRequiresEveryConsumerAndPatchesOnlyTheDefinition() throws Exception {
        Path dir=files.getRoot().toPath();
        String xml="<mapper namespace='example'><sql id='key'>CAST(7 AS INT) AS [Shared]</sql>"+
                "<select id='first'>SELECT <include refid='key'/></select>"+
                "<select id='second'>SELECT <include refid='key'/> WHERE 1=1</select>"+
                "<select id='separate'>"+SQL+"</select></mapper>";
        Path file=write(dir.resolve("local.xml"),xml);
        try (JsmSession session=Jsm.open()) {
            MigrationRequest task=request(file).build();
            MigrationResult result=session.convert(task);
            assertEquals(0,result.exitCode());
            assertEquals(3,result.progress.ready);
            assertEquals(3,result.progress.totalSql);
            assertEquals(2,result.getPlan().stream().mapToInt(entry->entry.changes).sum());
            MigrationResult.Entry definition=result.getPlan().stream().filter(e->e.queryId.equals("key")).findFirst().get();
            assertEquals(1,definition.changes);
            assertEquals(xml.indexOf("[Shared]"),definition.ranges.get(0).start);
            write(file,xml.replace("WHERE 1=1","WHERE pkg.unknown()=1"));
            MigrationResult blocked=session.convert(task);
            assertTrue(blocked.getPlan().stream().filter(e->!e.queryId.equals("separate")).allMatch(e->e.changes==0));
            assertEquals(1,blocked.progress.ready);
            assertEquals(3,blocked.exitCode());
            write(file,xml);
            Path external=write(dir.resolve("external.xml"),"<mapper namespace='other'><select id='other'>SELECT "+
                    "<include refid='example.key'/></select></mapper>");
            MigrationResult mixed=session.convert(request(file).referenceRoots(Collections.singletonList(external)).build());
            assertTrue(mixed.getPlan().stream().filter(e->!e.queryId.equals("separate")).allMatch(e->e.changes==0));
            assertEquals(1,mixed.progress.ready);
            assertEquals(xml,new String(Files.readAllBytes(file),StandardCharsets.UTF_8));
        }
    }

    @Test public void nestedExpansionFailuresKeepLeafAndConsumerCoordinates() throws Exception {
        Path root=files.getRoot().toPath();
        Path defs=write(root.resolve("shared.xml"),"<mapper namespace='shared'>\n"+
                "<sql id='outer'><include refid='inner'/></sql>\n"+
                "<sql id='inner'>\n  <include refid='absent'/></sql></mapper>");
        Path mapper=write(root.resolve("consumer.xml"),"<mapper namespace='api'>\n<select id='query'>SELECT\n"+
                "  <include refid='shared.outer'/></select></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(mapper).referenceRoots(Collections.singletonList(defs)).build());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.path.endsWith("consumer.xml") &&
                    d.code.equals("FRAGMENT_REFERENCE_REQUIRED") && d.line==3 && d.column==3 &&
                    d.fragmentLocation.endsWith("shared.xml:4:3")));
        }
    }

    @Test public void fragmentAndLiteralDiagnosticsUseTheirOwningDocuments() throws Exception {
        Path dir=files.getRoot().toPath();
        String fragment="<mapper namespace='shared'><sql id='value'>\r\nCAST(7 AS INT) AS [Shared]</sql></mapper>";
        Path defs=write(dir.resolve("shared.xml"),fragment);
        Path mapper=write(dir.resolve("consumer.xml"),"<mapper namespace='api'>\n<select id='query'>SELECT "+
                "<include refid='shared.value'/></select></mapper>");
        Path java=write(dir.resolve("Reader.java"),"class Reader {void read(java.sql.Connection c) throws Exception {"+
                "c.prepareStatement(\"SELECT \" +\n    \"qty FROM ledger\");}}");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(mapper,java).referenceRoots(Collections.singletonList(defs)).build());
            Diagnostic related=result.getDiagnostics().stream().filter(d->d.code.equals("SHARED_FRAGMENT_EDIT_REQUIRED"))
                    .findFirst().get();
            assertTrue(related.path.endsWith("consumer.xml"));
            assertEquals(2,related.line);
            assertTrue(related.fragmentLocation,related.fragmentLocation.endsWith("shared.xml:2:19"));
            Diagnostic literal=result.getDiagnostics().stream().filter(d->d.path.endsWith("Reader.java")).findFirst()
                    .orElseThrow(()->new AssertionError("Missing diagnostic for Java projection"));
            assertEquals("COLUMN_TYPE_OR_ORIGIN_REQUIRED",literal.code);
            assertEquals(literal.code,2,literal.line);
            assertEquals(6,literal.column);
            assertTrue(result.getPlan().stream().allMatch(e->e.changes==0));
            assertEquals(fragment,new String(Files.readAllBytes(defs),StandardCharsets.UTF_8));
        }
    }

    @Test public void sharedEditsExcludeUnrelatedFailuresInTheSameMapper() throws Exception {
        Path root=files.newFolder().toPath();
        write(root.resolve("owner.xml"),"<mapper namespace='common'><sql id='value'>"+
                "CAST(7 AS INT) AS [Shared]</sql></mapper>");
        write(root.resolve("reader.xml"),"<mapper namespace='app'>"+
                "<select id='uses'>SELECT <include refid='common.value'/></select>"+
                "<select id='broken'>SELECT <include refid='missing.value'/></select>"+
                "<select id='other'>"+SQL+"</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.prepareApply(request(root).build());
            assertNotEquals(0,result.exitCode());
            Map<String,String> groups=new HashMap<>();
            for (MigrationResult.Assessment item:result.getAssessments()) groups.put(item.queryId,item.dependencyGroup);
            assertFalse(groups.get("uses").isEmpty());
            assertNotEquals(groups.get("uses"),groups.get("broken"));
            assertNotEquals(groups.get("uses"),groups.get("other"));
            StringWriter patch=new StringWriter();
            result.writePreview(patch);
            assertTrue(patch.toString().contains("owner.xml"));
            assertTrue(patch.toString().contains("reader.xml"));
        }
    }

    @Test public void unresolvedIncludesOnlyProtectTheirOwnMapperRuntime() throws Exception {
        Path root=files.newFolder().toPath();
        Path common=write(root.resolve("common.xml"),"<mapper namespace='shared'><sql id='value'>"+
                "CAST(7 AS INT) AS [Shared]</sql></mapper>");
        Path reader=write(root.resolve("reader.xml"),"<mapper namespace='app'><select id='read'>"+
                "SELECT <include refid='shared.value'/></select></mapper>");
        try (JsmSession session=Jsm.open()) {
            for (String family:Arrays.asList("sqlMap","mapper")) {
                Path unknown=write(root.resolve("unknown.xml"),"<"+family+" namespace='other'><select id='unknown'>"+
                        "SELECT <include refid='$"+"{name}'/></select></"+family+">");
                MigrationResult result=session.convert(request(common,reader,unknown).build());
                assertNotEquals(0,result.exitCode());
                assertEquals(family,"sqlMap".equals(family),result.getPlan().stream()
                        .anyMatch(e->e.path.endsWith("common.xml") && e.changes>0));
            }
        }
    }

    @Test public void ruleEvidenceSurvivesContainerOffsetsWithoutLiteralValues() throws Exception {
        Path root=files.getRoot().toPath();
        String sql="SELECT CAST(pg_catalog.sum(CAST(913.24 AS DECIMAL(6,2))) AS DECIMAL(8,2)) AS amount";
        write(root.resolve("sample.sql"),"-- heading\r\n"+sql+";");
        write(root.resolve("Sample.java"),"class Sample {void read(java.sql.Connection c) throws Exception {"+
                "c.prepareStatement(\""+sql+"\");}}");
        write(root.resolve("sample.xml"),"<mapper namespace='example.Sample'><select id='read'>"+sql+"</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().sources(Collections.singletonList(root))
                    .from("postgresql").to("sqlserver").build());
            Set<String> paths=new HashSet<>();
            for (MigrationResult.Entry entry:result.getPlan()) for (MigrationResult.Change change:entry.ranges) {
                if (!change.rule.equals("function.numeric-aggregate")) continue;
                paths.add(entry.path);
                assertTrue(change.sourceContract,change.sourceContract.startsWith("postgresql@"));
                assertTrue(change.targetContract,change.targetContract.startsWith("sqlserver@"));
                for (String evidence:Arrays.asList(change.sourceContract,change.targetContract)) {
                    assertTrue(evidence,evidence.contains("SUM(EXACT_DECIMAL(6,2)) -> EXACT_DECIMAL(8,2)"));
                    assertFalse(evidence.contains("913.24"));
                }
            }
            assertEquals(paths.toString(),3,paths.size());
        }
    }

    @Test public void sharedOrmExpansionCannotStarveIndependentScripts() throws Exception {
        Path root=files.getRoot().toPath(),meta=root.resolve("resources/META-INF");
        StringBuilder descriptor=new StringBuilder("<persistence xmlns='https://jakarta.ee/xml/ns/persistence'>");
        StringBuilder orm=new StringBuilder("<entity-mappings xmlns='https://jakarta.ee/xml/ns/persistence/orm'>");
        for (int i=0;i<365;i++) {
            descriptor.append("<persistence-unit name='unit").append(i)
                    .append("'><exclude-unlisted-classes/></persistence-unit>");
            orm.append("<entity class='app.Record").append(i).append("'/>");
        }
        write(meta.resolve("persistence.xml"),descriptor.append("</persistence>").toString());
        write(meta.resolve("orm.xml"),orm.append("</entity-mappings>").toString());
        write(root.resolve("independent.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(root).build());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("REFERENCE_INDEX_LIMIT")));
            assertTrue(result.getPlan().stream().anyMatch(e->e.path.endsWith("independent.sql") && e.changes>0));
            assertNotEquals(0,result.exitCode());
        }
    }

    @Test public void sharedResultMappingComparesOnlyReferencedProperties() throws Exception {
        Path root=files.getRoot().toPath(),meta=root.resolve("META-INF");
        String start="<entity-mappings xmlns='https://jakarta.ee/xml/ns/persistence/orm'>";
        write(root.resolve("app/Row.java"),"package app; @jakarta.persistence.Entity public class Row { "+
                "private Integer stored; public Integer getId(){return stored;} public void setId(Integer v){this.stored=v;} }");
        write(meta.resolve("orm.xml"),start+"<sql-result-set-mapping name='order'><entity-result entity-class='app.Row'>"+
                "<field-result name='id' column='OrderId'/></entity-result></sql-result-set-mapping></entity-mappings>");
        StringBuilder persistence=new StringBuilder("<persistence xmlns='https://jakarta.ee/xml/ns/persistence'>");
        String access="<entity class='app.Row' access='PROPERTY'/></entity-mappings>";
        for (String name:Arrays.asList("a","b")) {
            persistence.append("<persistence-unit name='").append(name).append("'><mapping-file>META-INF/")
                    .append(name).append(".xml</mapping-file><exclude-unlisted-classes/></persistence-unit>");
            write(meta.resolve(name+".xml"),start+"<named-native-query name='read"+name+"' result-set-mapping='order'>"+
                    "<query>"+SQL+"</query></named-native-query>"+access);
        }
        write(meta.resolve("persistence.xml"),persistence.append("</persistence>").toString());
        try (JsmSession session=Jsm.open()) {
            MigrationRequest migration=request(root).build();
            assertEquals(2,session.convert(migration).getPlan().stream().filter(e->e.changes>0).count());
            write(meta.resolve("b.xml"),start+"<named-native-query name='readb' result-set-mapping='order'><query>"+
                    SQL+"</query></named-native-query>"+access.replace("PROPERTY","FIELD"));
            MigrationResult conflict=session.convert(migration);
            assertTrue(conflict.getDiagnostics().stream().anyMatch(d->d.code.equals("JPA_RESULT_CONTRACT_REQUIRED")));
            assertFalse(conflict.getPlan().stream().anyMatch(e->e.changes>0));
        }
    }

    @Test public void standaloneOrmAccessIsScopedToEachMappedAttribute() throws Exception {
        Path root=files.getRoot().toPath();
        write(root.resolve("app/Row.java"),"package app; public class Row { private Integer stored; "+
                "public Integer getId(){return stored;} public void setId(Integer v){this.stored=v;} }");
        String xml="<entity-mappings xmlns='https://jakarta.ee/xml/ns/persistence/orm'>"+
                "<named-native-query name='read' result-set-mapping='order'><query>"+SQL+"</query></named-native-query>"+
                "<sql-result-set-mapping name='order'><entity-result entity-class='app.Row'>"+
                "<field-result name='id' column='OrderId'/></entity-result></sql-result-set-mapping>"+
                "<entity class='app.Row' access='FIELD'><attributes>MEMBER</attributes></entity></entity-mappings>";
        Path orm=root.resolve("orm.xml");
        try (JsmSession session=Jsm.open()) {
            MigrationRequest migration=request(root).build();
            write(orm,xml.replace("MEMBER","<basic name='id' access='PROPERTY'/>"));
            assertTrue(session.convert(migration).getPlan().stream().anyMatch(e->e.changes>0));
            for (String member:Arrays.asList("<basic name='id'/>","<transient name='id'/>",
                    "<basic name='id' access='PROPERTY'><convert converter='app.Convert'/></basic>")) {
                write(orm,xml.replace("MEMBER",member));
                MigrationResult invalid=session.convert(migration);
                assertTrue(invalid.getDiagnostics().stream().anyMatch(d->d.code.equals("JPA_RESULT_CONTRACT_REQUIRED")));
                assertFalse(invalid.getPlan().stream().anyMatch(e->e.changes>0));
            }
        }
    }

    @Test public void ormEntityAccessOverridesDocumentDefaultOnlyWithinItsUnit() throws Exception {
        Path root=files.getRoot().toPath(),meta=root.resolve("classes/META-INF");
        write(meta.resolve("persistence.xml"),"<persistence xmlns='https://jakarta.ee/xml/ns/persistence'>"+
                "<persistence-unit name='app'><exclude-unlisted-classes/></persistence-unit></persistence>");
        write(root.resolve("app/Row.java"),"package app; @jakarta.persistence.Entity public class Row { "+
                "private Integer storage; public Integer getId(){return storage;} "+
                "public void setId(Integer value){this.storage=value;} }");
        String xml="<entity-mappings xmlns='https://jakarta.ee/xml/ns/persistence/orm'><access>FIELD</access>"+
                "<named-native-query name='read' result-set-mapping='order'><query>"+SQL+"</query></named-native-query>"+
                "<sql-result-set-mapping name='order'><entity-result entity-class='app.Row'>"+
                "<field-result name='id' column='OrderId'/></entity-result></sql-result-set-mapping>"+
                "<entity class='app.Row' access='PROPERTY'/></entity-mappings>";
        Path orm=meta.resolve("orm.xml");
        try (JsmSession session=Jsm.open()) {
            MigrationRequest migration=request(root).build();
            write(orm,xml);
            MigrationResult valid=session.convert(migration);
            assertTrue(valid.getPlan().stream().anyMatch(e->e.path.endsWith("orm.xml") && e.changes>0));
            write(orm,xml.replace(" access='PROPERTY'",""));
            MigrationResult invalid=session.convert(migration);
            assertTrue(invalid.getDiagnostics().stream().anyMatch(d->d.code.equals("JPA_RESULT_CONTRACT_REQUIRED")));
            assertFalse(invalid.getPlan().stream().anyMatch(e->e.changes>0));
        }
    }

    @Test public void jpaPropertyResultsRequireAnUnmodifiedAccessorPair() throws Exception {
        Path root=files.getRoot().toPath(),meta=root.resolve("resources/META-INF");
        write(meta.resolve("persistence.xml"),"<persistence xmlns='https://jakarta.ee/xml/ns/persistence'>"+
                "<persistence-unit name='one'><mapping-file>META-INF/queries.xml</mapping-file>"+
                "<exclude-unlisted-classes/></persistence-unit></persistence>");
        write(meta.resolve("queries.xml"),"<entity-mappings xmlns='https://jakarta.ee/xml/ns/persistence/orm'>"+
                "<named-native-query name='read' result-set-mapping='order'><query>"+SQL+"</query></named-native-query>"+
                "<sql-result-set-mapping name='order'><entity-result entity-class='app.Row'>"+
                "<field-result name='id' column='OrderId'/></entity-result></sql-result-set-mapping></entity-mappings>");
        String access="@jakarta.persistence.Access(jakarta.persistence.AccessType.PROPERTY)";
        String source="package app; "+access+" public class Row { private Integer stored; "+
                "public Integer getId(){ return stored; } protected void setId(Integer v){ this.stored=v; }}";
        Path entity=root.resolve("app/Row.java");
        try (JsmSession session=Jsm.open()) {
            MigrationRequest migration=request(root).build();
            for (String valid:Arrays.asList(source,source.replace(access,"").replace("public Integer getId",
                    "@jakarta.persistence.Id public Integer getId"))) {
                write(entity,valid);
                MigrationResult result=session.convert(migration);
                assertEquals(0,result.exitCode());
                assertTrue(result.getPlan().stream().anyMatch(e->e.path.endsWith("queries.xml") && e.changes>0));
            }
            for (String invalid:Arrays.asList(source.replace("PROPERTY","FIELD"),source.replace("stored=v","stored=v+1"),
                    source.replace("return stored","return stored+1"),source.replace("public Integer getId",
                    "@jakarta.persistence.Convert(converter=Custom.class) public Integer getId"))) {
                write(entity,invalid);
                MigrationResult result=session.convert(migration);
                assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("JPA_RESULT_CONTRACT_REQUIRED")));
                assertFalse(result.getPlan().stream().anyMatch(e->e.changes>0));
            }
        }
    }

    @Test public void invalidPersistenceResourceCannotBorrowAnotherMapping() throws Exception {
        Path root=files.getRoot().toPath(),meta=root.resolve("resources/META-INF");
        String start="<entity-mappings xmlns='https://jakarta.ee/xml/ns/persistence/orm'>";
        write(meta.resolve("queries.xml"),start+"<named-native-query name='read' result-set-mapping='order'><query>"+
                SQL+"</query></named-native-query></entity-mappings>");
        write(meta.resolve("labels.xml"),start+"<sql-result-set-mapping name='order'>"+
                "<column-result name='OrderId' class='java.lang.Integer'/></sql-result-set-mapping></entity-mappings>");
        write(root.resolve("independent.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationRequest migration=request(root).build();
            for (String path:Arrays.asList("META-INF//labels.xml","META-INF/labels.xml/","META-INF/Labels.xml",
                    "META-INF/./labels.xml","<invalid/>")) {
                write(meta.resolve("persistence.xml"),"<persistence xmlns='https://jakarta.ee/xml/ns/persistence'>"+
                        "<persistence-unit name='one'><mapping-file>META-INF/queries.xml</mapping-file>"+
                        "<mapping-file>"+path+"</mapping-file><exclude-unlisted-classes/></persistence-unit></persistence>");
                MigrationResult result=session.convert(migration);
                assertTrue(path,result.getDiagnostics().stream().anyMatch(d->d.code.equals("REFERENCE_JPA_UNIT_REQUIRED")));
                assertTrue(path,result.getPlan().stream().anyMatch(e->e.path.endsWith("independent.sql") && e.changes>0));
                assertFalse(path,result.getPlan().stream().anyMatch(e->e.path.endsWith("queries.xml") && e.changes>0));
            }
        }
    }

    @Test public void jpaResultMappingUsesOnlyTheSelectedPersistenceUnit() throws Exception {
        Path root=files.getRoot().toPath(),meta=root.resolve("resources/META-INF");
        String descriptor="<persistence xmlns='https://jakarta.ee/xml/ns/persistence'>"+
                "<persistence-unit name='one'><mapping-file>META-INF/queries.xml</mapping-file>"+
                "<mapping-file>META-INF/labels.xml</mapping-file><exclude-unlisted-classes/></persistence-unit>"+
                "<persistence-unit name='two'><mapping-file>META-INF/other.xml</mapping-file>"+
                "<exclude-unlisted-classes/></persistence-unit></persistence>";
        write(meta.resolve("persistence.xml"),descriptor);
        String start="<entity-mappings xmlns='https://jakarta.ee/xml/ns/persistence/orm'>";
        String mapping=start+"<sql-result-set-mapping name='order'><column-result name='OrderId' class='java.lang.Integer'/>"+
                "</sql-result-set-mapping></entity-mappings>";
        write(meta.resolve("queries.xml"),start+"<named-native-query name='read' result-set-mapping='order'><query>"+
                SQL+"</query></named-native-query></entity-mappings>");
        write(meta.resolve("labels.xml"),mapping);
        write(meta.resolve("other.xml"),mapping.replace("OrderId","OtherId"));
        try (JsmSession session=Jsm.open()) {
            MigrationRequest migration=request(root).build();
            MigrationResult valid=session.convert(migration);
            assertTrue(valid.getReferences().stream().anyMatch(ref->ref.kind.equals("JPA_RESULT_MAPPING") &&
                    ref.targetPath.endsWith("labels.xml")));
            assertEquals(1,valid.getPlan().stream().mapToInt(e->e.changes).sum());
            String constructor=mapping.replace("<column-result name='OrderId' class='java.lang.Integer'/>",
                    "<constructor-result target-class='app.Row'><column-result name='OrderId'/></constructor-result>");
            write(meta.resolve("labels.xml"),constructor);
            Path dto=root.resolve("sources/Row.java");
            write(dto,"package app; public record Row(Integer orderId) {}");
            assertEquals(1,session.convert(migration).getPlan().stream().mapToInt(e->e.changes).sum());
            String query="<named-native-query name='read' result-set-mapping='order'><query>";
            String end="</query></named-native-query></entity-mappings>";
            write(meta.resolve("queries.xml"),start+query+SQL.replace("CAST(7","CAST(NULL")+end);
            assertEquals(1,session.convert(migration).getPlan().stream().mapToInt(e->e.changes).sum());
            write(dto,"package app; public record Row(int orderId) {}");
            assertTrue(session.convert(migration).getDiagnostics().stream()
                    .anyMatch(d->d.code.equals("JPA_RESULT_CONTRACT_REQUIRED")));
            write(meta.resolve("queries.xml"),start+query+
                    "SELECT CAST('2021-04-01T00:00:00.123456' AS DATETIME2(6)) AS [OrderId]"+end);
            write(dto,"package app; public record Row(java.sql.Timestamp orderId) {}");
            MigrationResult timestamp=session.convert(migration);
            assertEquals(0,timestamp.exitCode());
            assertTrue(timestamp.getPlan().stream().anyMatch(e->e.changes>0));
            write(meta.resolve("queries.xml"),start+query+SQL+end);
            write(dto,"package app; public record Row(java.time.LocalDate orderId) {}");
            assertTrue(session.convert(migration).getDiagnostics().stream()
                    .anyMatch(d->d.code.equals("JPA_RESULT_CONTRACT_REQUIRED")));
            String entity=mapping.replace("<column-result name='OrderId' class='java.lang.Integer'/>",
                    "<entity-result entity-class='app.Row'><field-result name='id' column='OrderId'/></entity-result>");
            write(meta.resolve("labels.xml"),entity);
            write(dto,"package app; public class Row { private int id; }");
            MigrationResult entityResult=session.convert(migration);
            assertEquals(0,entityResult.exitCode());
            assertEquals(1,entityResult.getReferences().stream().filter(ref->ref.kind.equals("JPA_RESULT_RECEIVER") &&
                    ref.path.endsWith("labels.xml") && ref.targetPath.endsWith("Row.java") && ref.targetId.equals("app.Row")).count());
            write(meta.resolve("queries.xml"),start+query+SQL.replace("CAST(7","CAST(NULL")+end);
            assertTrue(session.convert(migration).getDiagnostics().stream()
                    .anyMatch(d->d.code.equals("JPA_RESULT_CONTRACT_REQUIRED")));
            write(dto,"package app; public class Row { private Integer id; }");
            assertEquals(0,session.convert(migration).exitCode());
            write(meta.resolve("queries.xml"),start+query+SQL+end);
            for (String field:new String[]{"String id","int other","transient int id","static int id"}) {
                write(dto,"package app; public class Row { private "+field+"; }");
                assertTrue(field,session.convert(migration).getDiagnostics().stream()
                        .anyMatch(d->d.code.equals("JPA_RESULT_CONTRACT_REQUIRED")));
            }
            write(meta.resolve("labels.xml"),mapping.replace("OrderId","Missing"));
            MigrationResult conflict=session.convert(migration);
            assertTrue(conflict.getDiagnostics().stream().anyMatch(d->d.code.equals("JPA_RESULT_CONTRACT_REQUIRED")));
            // getPlan also contains the protected declaration. Preserve the
            // review evidence and require every proposed patch to be absent.
            assertTrue(conflict.getPlan().stream().anyMatch(e->e.path.endsWith("queries.xml") &&
                    e.status.equals("REVIEW_REQUIRED")));
            assertTrue(conflict.getPlan().stream().allMatch(e->e.changes==0 && e.ranges.isEmpty()));
        }
    }

    @Test public void mapperIdAlternativesAndUnknownPrefixesProtectOnlyReachableStatements() throws Exception {
        Path root=files.getRoot().toPath();
        Path app=root.resolve("Call.java");
        for (boolean legacy:new boolean[]{false,true}) {
            String receiver=legacy?"com.ibatis.sqlmap.client.SqlMapClient":"org.apache.ibatis.session.SqlSession";
            String method=legacy?"queryForObject":"selectOne";
            String tag=legacy?"sqlMap":"mapper";
            String xml="<"+tag+" namespace='acct'><select id='findA'>"+SQL+"</select>"+
                    "<select id='findB'>"+SQL+"</select><select id='other'>"+SQL+"</select></"+tag+">";
            Path mapper=write(root.resolve("acct.xml"),xml);
            String java="class Call {void run("+receiver+" s,boolean flag,String key) throws Exception {s."+
                    method+"(LOOKUP);}}";
            try (JsmSession session=Jsm.open()) {
                MigrationRequest task=request(app,mapper).build();
                write(app,java.replace("LOOKUP","flag?\"acct.findA\":\"acct.findB\""));
                MigrationResult exact=session.convert(task);
                assertEquals(2,exact.getReferences().stream().filter(ref->ref.status.equals("DECLARATION_MATCH")).count());
                write(app,java.replace("LOOKUP","\"acct.find\"+key"));
                MigrationResult dynamic=session.convert(task);
                assertEquals(2,dynamic.getDiagnostics().stream().filter(d->d.code.equals("REFERENCE_DYNAMIC_ID_REQUIRED")).count());
                assertEquals(1,dynamic.getPlan().stream().mapToInt(e->e.changes).sum());
                assertTrue(dynamic.getPlan().stream().anyMatch(e->e.queryId.equals("other") && e.changes==1));
                for (String lookup:Arrays.asList("(flag?\"acct.findA\":\"acct.findB\")+key",
                        "flag?\"acct.findA\"+key:\"acct.findB\"+key","local")) {
                    String body=java.replace("LOOKUP",lookup);
                    if (lookup.equals("local")) body=body.replace("{s.","{String local; if(flag)local=\"acct.findA\"+key;"+
                            "else local=\"acct.findB\"+key; s.");
                    write(app,body);
                    MigrationResult paths=session.convert(task);
                    assertEquals(lookup,2,paths.getDiagnostics().stream().filter(d->d.code.equals("REFERENCE_DYNAMIC_ID_REQUIRED")).count());
                    assertEquals(1,paths.getPlan().stream().mapToInt(e->e.changes).sum());
                }
                write(app,java.replace("LOOKUP","flag?\"acct.findA\"+key:key"));
                assertEquals(0,session.convert(task).getPlan().stream().mapToInt(e->e.changes).sum());
            }
        }
    }

    @Test public void namedQueryConstantsKeepDeclarationAndCallerScopesSeparate() throws Exception {
        Path root=files.getRoot().toPath();
        write(root.resolve("META-INF/persistence.xml"),"<persistence xmlns='https://jakarta.ee/xml/ns/persistence'>"+
                "<persistence-unit name='unit'><class>app.Account</class><exclude-unlisted-classes/>"+
                "</persistence-unit></persistence>");
        String source="package app; interface Keys {String PREFIX=\"account.\"; String FIND=PREFIX+\"find\";}"+
                "@jakarta.persistence.Entity @jakarta.persistence.NamedNativeQuery(name=Keys.FIND,query=\""+SQL+"\") "+
                "class Account {static final String UNIT=\"unit\";"+
                "@jakarta.persistence.PersistenceContext(unitName=Account.UNIT) jakarta.persistence.EntityManager em;"+
                "void read(){em.createNamedQuery(Keys.FIND).getResultList();}}";
        Path file=write(root.resolve("app/Account.java"),source);
        try (JsmSession session=Jsm.open()) {
            MigrationRequest migration=request(root).build();
            MigrationResult result=session.convert(migration);
            assertTrue(result.getReferences().stream().anyMatch(link->link.kind.equals("JPA_NAMED_QUERY") &&
                    link.status.equals("DECLARATION_MATCH")));
            assertEquals(1,result.getPlan().stream().mapToInt(entry->entry.changes).sum());
            write(file,source.replace("PREFIX+\"find\"","Keys.FIND"));
            assertTrue(session.convert(migration).getPlan().stream().allMatch(entry->entry.changes==0));
            write(file,source.replace("void read()","void read(Object Keys)"));
            assertFalse(session.convert(migration).getReferences().stream().anyMatch(link->
                    link.kind.equals("JPA_NAMED_QUERY") && link.status.equals("DECLARATION_MATCH")));
        }
    }

    @Test public void dynamicJpaPrefixesStayInsideTheSelectedUnit() throws Exception {
        Path root=files.getRoot().toPath(),meta=root.resolve("META-INF");
        StringBuilder units=new StringBuilder("<persistence xmlns='https://jakarta.ee/xml/ns/persistence'>");
        for (String unit:Arrays.asList("east","west")) {
            units.append("<persistence-unit name='").append(unit).append("'><mapping-file>META-INF/")
                    .append(unit).append(".xml</mapping-file><exclude-unlisted-classes/></persistence-unit>");
            StringBuilder queries=new StringBuilder("<entity-mappings xmlns='https://jakarta.ee/xml/ns/persistence/orm'>");
            for (String name:Arrays.asList("a.find","b.find","other"))
                queries.append("<named-native-query name='").append(name).append("'><query>").append(SQL)
                        .append("</query></named-native-query>");
            write(meta.resolve(unit+".xml"),queries.append("</entity-mappings>").toString());
        }
        write(meta.resolve("persistence.xml"),units.append("</persistence>").toString());
        write(root.resolve("Client.java"),"class Client { @jakarta.persistence.PersistenceContext(unitName=\"east\") "+
                "jakarta.persistence.EntityManager em; void use(boolean flag,String suffix){"+
                "em.createNamedQuery((flag?\"a.\":\"b.\")+suffix); }}");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(root).build());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("JPA_NAMED_QUERY_SCOPE_REQUIRED")));
            assertEquals(1,result.getPlan().stream().filter(e->e.path.endsWith("east.xml")).mapToInt(e->e.changes).sum());
            assertEquals(3,result.getPlan().stream().filter(e->e.path.endsWith("west.xml")).mapToInt(e->e.changes).sum());
        }
    }

    @Test public void namedJpaQueriesResolveWithinTheirPersistenceUnit() throws Exception {
        Path root=files.getRoot().toPath(),meta=root.resolve("resources/META-INF");
        write(meta.resolve("persistence.xml"),"<persistence xmlns='https://jakarta.ee/xml/ns/persistence'>"+
                "<persistence-unit name='a'><class>app.Left</class><exclude-unlisted-classes>true</exclude-unlisted-classes></persistence-unit>"+
                "<persistence-unit name='b'><mapping-file>META-INF/queries.xml</mapping-file><exclude-unlisted-classes/></persistence-unit>"+
                "</persistence>");
        write(meta.resolve("queries.xml"),"<entity-mappings xmlns='https://jakarta.ee/xml/ns/persistence/orm'>"+
                "<named-native-query name='same'><query>"+SQL+"</query></named-native-query></entity-mappings>");
        write(root.resolve("sources/Left.java"),"package app; @jakarta.persistence.Entity "+
                "@jakarta.persistence.NamedNativeQuery(name=\"same\",query=\""+SQL+"\") class Left {}");
        String caller="class Callers {"+
                "@jakarta.persistence.PersistenceContext(unitName=\"a\") jakarta.persistence.EntityManager a;"+
                "@jakarta.persistence.PersistenceContext(unitName=\"b\") jakarta.persistence.EntityManager b;"+
                "void read(){a.createNamedQuery(\"same\");this.b.createNamedQuery(\"same\");}}";
        Path consumer=write(root.resolve("sources/Callers.java"),caller);
        try (JsmSession session=Jsm.open()) {
            MigrationRequest migration=request(root).build();
            MigrationResult original=session.convert(migration);
            assertEquals(0,original.exitCode());
            assertEquals(2,original.getReferences().size());
            assertTrue(original.getReferences().stream().allMatch(ref->ref.kind.equals("JPA_NAMED_QUERY") &&
                    ref.status.equals("DECLARATION_MATCH")));
            assertTrue(original.getReferences().stream().anyMatch(ref->ref.targetPath.endsWith("Left.java")));
            assertTrue(original.getReferences().stream().anyMatch(ref->ref.targetPath.endsWith("queries.xml")));
            assertEquals(2,original.getPlan().stream().mapToInt(e->e.changes).sum());
            write(consumer,caller.replace("void read()","void read(String external)")
                    .replace("a.createNamedQuery(\"same\")","a.createNamedQuery(external)"));
            MigrationResult dynamic=session.convert(migration);
            assertTrue(dynamic.getDiagnostics().stream().anyMatch(d->d.code.equals("JPA_NAMED_QUERY_SCOPE_REQUIRED")));
            assertEquals(1,dynamic.getPlan().stream().mapToInt(e->e.changes).sum());
            assertTrue(dynamic.getPlan().stream().filter(e->e.changes>0).allMatch(e->e.path.endsWith("queries.xml")));
            write(consumer,caller.replace("void read()","void read(String external)")
                    .replace("a.createNamedQuery(\"same\")","a.createNamedQuery(\"other.\"+external)"));
            assertEquals(2,session.convert(migration).getPlan().stream().mapToInt(e->e.changes).sum());
            write(consumer,caller.replace("void read()","void read(boolean flag)")
                    .replace("a.createNamedQuery(\"same\")","a.createNamedQuery(flag?\"same\":\"absent\")"));
            MigrationResult choice=session.convert(migration);
            assertEquals(3,choice.getReferences().stream().filter(ref->ref.kind.equals("JPA_NAMED_QUERY")).count());
            assertEquals(1,choice.getReferences().stream().filter(ref->ref.status.equals("UNRESOLVED")).count());
            String typed=caller.replace("a.createNamedQuery(\"same\")","a.createNamedQuery(\"same\").getResultList()")
                    .replace("this.b.createNamedQuery(\"same\")","this.b.createNamedQuery(\"same\").getSingleResult()");
            write(consumer,typed.replace(".getResultList()",".getResultList().stream().count()"));
            assertEquals(2,session.convert(migration).getPlan().stream().mapToInt(e->e.changes).sum());
            String typedResult=typed.replace("createNamedQuery(\"same\")","createNamedQuery(\"same\",java.lang.Integer.class)");
            write(consumer,typedResult);
            assertEquals(2,session.convert(migration).getPlan().stream().mapToInt(e->e.changes).sum());
            String aliases=typedResult.replace("void read(){","void read(){var manager=a; Class<Integer> result=Integer.class;")
                    .replace("a.createNamedQuery","manager.createNamedQuery").replace("java.lang.Integer.class","result");
            write(consumer,aliases);
            assertEquals(2,session.convert(migration).getPlan().stream().mapToInt(e->e.changes).sum());
            write(consumer,aliases.replace("Integer.class;","Integer.class; result=unknown();"));
            MigrationResult dynamicType=session.convert(migration);
            assertEquals(2,dynamicType.getDiagnostics().stream().filter(d->d.code.equals("JPA_RESULT_CONTRACT_REQUIRED")).count());
            assertTrue(dynamicType.getPlan().stream().allMatch(e->e.changes==0));
            write(consumer,typedResult.replace("java.lang.Integer.class","java.time.LocalDate.class"));
            MigrationResult resultConflict=session.convert(migration);
            assertEquals(2,resultConflict.getDiagnostics().stream().filter(d->d.code.equals("JPA_RESULT_CONTRACT_REQUIRED")).count());
            assertTrue(resultConflict.getPlan().stream().allMatch(e->e.changes==0));
            write(consumer,typed.replace(".getResultList()",".executeUpdate()"));
            MigrationResult execution=session.convert(migration);
            assertTrue(execution.getDiagnostics().stream().anyMatch(d->d.code.equals("REFERENCE_JPA_EXECUTION_CONFLICT")));
            assertEquals(1,execution.getPlan().stream().mapToInt(e->e.changes).sum());
            write(consumer,typed.replace(".getSingleResult()",".setParameter(1,7).getSingleResult()"));
            MigrationResult arguments=session.convert(migration);
            assertTrue(arguments.getDiagnostics().stream().anyMatch(d->d.code.equals("REFERENCE_JPA_PARAMETER_CONFLICT")));
            assertEquals(1,arguments.getPlan().stream().mapToInt(e->e.changes).sum());
            for (String key:Arrays.asList("2","\"named\"")) {
                write(consumer,typed.replace("void read()","void read(Object external)")
                        .replace(".getResultList()",".setParameter("+key+",external).getResultList()"));
                MigrationResult mismatch=session.convert(migration);
                assertTrue(mismatch.getDiagnostics().stream().anyMatch(d->d.code.equals("REFERENCE_JPA_PARAMETER_CONFLICT")));
                assertEquals(1,mismatch.getPlan().stream().mapToInt(e->e.changes).sum());
            }
            write(consumer,caller.replace("this.b.createNamedQuery(\"same\")","this.b.createNamedQuery(\"missing\")"));
            MigrationResult missing=session.convert(migration);
            assertEquals(3,missing.exitCode());
            assertTrue(missing.getDiagnostics().stream().anyMatch(d->d.code.equals("REFERENCE_DECLARATION_REQUIRED")));
            assertEquals(2,missing.getPlan().stream().mapToInt(e->e.changes).sum());
            assertTrue(missing.getReferences().stream().anyMatch(ref->ref.status.equals("UNRESOLVED")));
        }
    }

    @Test public void sameVersionPlansKeepDistinctSessionEvidence() throws Exception {
        Path root=files.getRoot().toPath();
        write(root.resolve("first.sql"),SQL);
        write(root.resolve("second.sql"),SQL);
        write(root.resolve("third.sql"),SQL);
        DialectProfile base=new DialectProfile(Dialect.SQLSERVER,"2022");
        DialectProfile alternate=new DialectProfile(Dialect.SQLSERVER,"2022",null,true);
        MigrationRequest migration=request(root).from("sqlserver").fromVersion("2022").toVersion("16")
                .sourceProfile(SourceProfile.files("second.sql",alternate)).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(migration);
            String destination=new DialectProfile(Dialect.POSTGRESQL,"16").contextId();
            for (MigrationResult.Assessment item:result.getAssessments()) {
                assertEquals(destination,item.targetContext);
                assertEquals(item.path.endsWith("second.sql")?alternate.contextId():base.contextId(),item.sourceContext);
            }
            Gson json=new Gson();
            ByteArrayOutputStream rendered=new ByteArrayOutputStream();
            result.writeReport(rendered,null);
            JsonObject report=json.fromJson(rendered.toString("UTF-8"),JsonObject.class);
            Path valid=write(root.resolve("valid.json"),json.toJson(report));
            io.utililabs.jsm.report.ReportComparison.compare(valid,valid);
            JsonObject missingRow=report.deepCopy();
            missingRow.getAsJsonArray("assessments").remove(1);
            Path lost=write(root.resolve("lost.json"),json.toJson(missingRow));
            assertThrows(InvalidInput.class,()->io.utililabs.jsm.report.ReportComparison.compare(valid,lost));
            JsonObject row=report.getAsJsonArray("assessments").get(1).getAsJsonObject();
            row.addProperty("targetContext",alternate.contextId());
            Path mixed=write(root.resolve("mixed.json"),json.toJson(report));
            assertThrows(InvalidInput.class,()->io.utililabs.jsm.report.ReportComparison.compare(valid,mixed));
            row.remove("sourceContext");
            row.remove("targetContext");
            Path incomplete=write(root.resolve("incomplete.json"),json.toJson(report));
            assertThrows(InvalidInput.class,()->io.utililabs.jsm.report.ReportComparison.compare(valid,incomplete));
            assertFalse(result.getRuleEvidence().isEmpty());
            for (Map<String,Object> rule:result.getRuleEvidence()) {
                List<?> directions=(List<?>)rule.get("plannedDirections");
                assertEquals(2,directions.size());
                Set<Object> contexts=new HashSet<>();
                for (Object edge:directions) contexts.add(((Map<?,?>)edge).get("sourceContext"));
                assertEquals(new HashSet<>(Arrays.asList(base.contextId(),alternate.contextId())),contexts);
            }
        }
    }

    @Test public void planComparisonTopicsAreStatementLocalAndDoNotChangeApproval() throws Exception {
        Path file=write(files.getRoot().toPath().resolve("topics.sql"),
                "SELECT CAST(7 AS INT) AS [Choice] WHERE 1=1;"+
                "SELECT CAST(7 AS INT) AS [Choice] /* ORDER BY private_value */;");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(file).build());
            assertEquals(2,result.progress.ready);
            List<MigrationResult.Assessment> items=result.getAssessments();
            assertEquals(2,items.size());
            assertEquals(1,items.stream().filter(item->item.executionPlanChecks.equals(
                    Collections.singleton(MigrationResult.ExecutionPlanCheck.PREDICATE_ACCESS))).count());
            assertEquals(1,items.stream().filter(item->item.executionPlanChecks.isEmpty()).count());
            ByteArrayOutputStream report=new ByteArrayOutputStream();
            result.writeReport(report,null);
            String json=report.toString("UTF-8");
            assertTrue(json.contains("executionPlanChecks"));
            assertTrue(json.contains("PREDICATE_ACCESS"));
            assertFalse(json.contains("private_value"));
        }
    }

    @Test public void affectedAssessmentsBelongOnlyToTheOriginalAnalysis() throws Exception {
        Path root=files.getRoot().toPath();
        for (String name:Arrays.asList("left.sql","right.sql"))
            write(root.resolve(name),"SELECT CAST(1234 AS DECIMAL(2,0)) AS [OrderId]");
        write(root.resolve("separate.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(root).build());
            MigrationResult other=session.convert(request(root.resolve("separate.sql")).build());
            MigrationResult.Remediation group=result.getRemediations().get(0);
            List<MigrationResult.Assessment> affected=result.getAffectedAssessments(group);
            assertEquals(2,affected.size());
            assertTrue(affected.get(0).path.endsWith("left.sql"));
            assertTrue(affected.get(1).path.endsWith("right.sql"));
            assertThrows(UnsupportedOperationException.class,affected::clear);
            assertThrows(IllegalArgumentException.class,()->other.getAffectedAssessments(group));
            assertThrows(IllegalArgumentException.class,()->result.getAffectedAssessments(null));
        }
    }

    @Test public void remediationGroupsUseTheEffectiveSessionEvenWhenNoEditIsSafe() throws Exception {
        Path root=files.getRoot().toPath();
        String invalid="SELECT CAST(1234 AS DECIMAL(2,0)) AS [OrderId]";
        for (String path:Arrays.asList("first.sql","second.sql","third.sql")) write(root.resolve(path),invalid);
        DialectProfile base=new DialectProfile(Dialect.SQLSERVER,"2022");
        DialectProfile alternate=new DialectProfile(Dialect.SQLSERVER,"2022",null,true);
        MigrationRequest migration=request(root).fromVersion("2022").toVersion("16")
                .sourceProfile(SourceProfile.files("second.sql",alternate)).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(migration);
            Map<String,Set<String>> paths=new HashMap<>();
            for (MigrationResult.Remediation item:result.getRemediations()) {
                for (int index:item.diagnosticIndices) {
                    Diagnostic issue=result.getDiagnostics().get(index);
                    if (issue.path.endsWith(".sql"))
                        paths.computeIfAbsent(item.sourceContext,k->new HashSet<>()).add(issue.path);
                }
            }
            assertEquals(2,paths.size());
            assertEquals(2,paths.get(base.contextId()).size());
            assertEquals(1,paths.get(alternate.contextId()).size());
            assertTrue(paths.get(alternate.contextId()).iterator().next().endsWith("second.sql"));
        }
    }

    @Test public void sessionOverloadsKeepParametersSeparateFromHandlersKeysAndBounds() throws Exception {
        Path root=files.getRoot().toPath();
        Path modern=write(root.resolve("modern.xml"),"<mapper namespace='m'><select id='one'>SELECT CAST("+
                "#{id,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT) AS [Value]</select></mapper>");
        Path legacy=write(root.resolve("legacy.xml"),"<sqlMap namespace='l'><select id='old'>SELECT CAST("+
                "#id,javaType=java.lang.Long,jdbcType=BIGINT,handler=com.ibatis.sqlmap.engine.type.LongTypeHandler# AS BIGINT) AS [Value]</select></sqlMap>");
        String args="Map.of(\"id\",1L)";
        Path caller=write(root.resolve("Calls.java"),"import java.util.Map; class Calls { void run("+
                "org.apache.ibatis.session.SqlSession a,com.ibatis.sqlmap.client.SqlMapExecutor b,"+
                "com.ibatis.sqlmap.client.SqlMapSession c) throws Exception {"+
                "a.selectMap(\"m.one\","+args+",\"Value\");a.select(\"m.one\","+args+",null,null);"+
                "a.selectList(\"m.one\","+args+",null);a.selectCursor(\"m.one\","+args+",null);"+
                "b.queryForList(\"old\","+args+",0,2);b.queryForMap(\"old\","+args+",\"Value\");"+
                "c.queryWithRowHandler(\"old\","+args+",null);c.queryForPaginatedList(\"old\","+args+",10);"+
                "a.selectMap(\"m.one\",\"Value\");b.queryForList(\"old\",0,2); }}");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(caller,modern,legacy).build());
            int conflict=0,matched=0;
            assertEquals(10,result.getReferences().size());
            for (MigrationResult.Reference ref:result.getReferences())
                for (MigrationResult.ParameterFlow flow:ref.parameterFlows) {
                    if (!"LONG".equals(flow.producerType)) continue;
                    if ("BIND_HANDLER_TYPE_CONFLICT".equals(flow.reviewCode)) conflict++;
                    if (flow.reviewCode.isEmpty()) matched++;
                }
            assertEquals(4,conflict);
            assertEquals(4,matched);
        }
    }

    @Test public void shortIbatisCallsShareEvidenceOnlyWithOneRawDeclaration() throws Exception {
        Path root=files.getRoot().toPath();
        String mapper="<sqlMap namespace='billing'><select id='find'>"+SQL+"</select></sqlMap>";
        Path first=write(root.resolve("billing.xml"),mapper);
        Path second=write(root.resolve("shipping.xml"),mapper.replace("billing","shipping"));
        Path call=write(root.resolve("Lookup.java"),"class Lookup { Object run(com.ibatis.sqlmap.client.SqlMapClient db) {"+
                "return db.queryForObject(\"find\"); }}");
        try (JsmSession session=Jsm.open()) {
            MigrationResult one=session.convert(request(call,first).build());
            assertEquals(0,one.exitCode());
            assertTrue(one.getReferences().stream().anyMatch(r->r.kind.equals("CALL") &&
                    r.targetPath.endsWith("billing.xml") && r.status.equals("DECLARATION_MATCH")));
            MigrationResult ambiguous=session.convert(request(call,first,second).build());
            assertNotEquals(0,ambiguous.exitCode());
            assertEquals(2,ambiguous.getDiagnostics().stream().filter(d->d.path.endsWith(".xml") &&
                    d.code.equals("REFERENCE_DECLARATION_CONFLICT")).count());
            assertFalse(ambiguous.getPlan().stream().anyMatch(e->e.changes>0));
        }
    }

    @Test public void dottedIbatisIdsKeepOneOwnerAcrossNestedDocuments() throws Exception {
        Path root=files.getRoot().toPath();
        Path owner=write(root.resolve("fragments.xml"),"<sqlMap namespace='defs'>"+
                "<sql id='common.item'>CAST(7 AS INT) AS [OrderId]</sql></sqlMap>");
        Path reader=write(root.resolve("read.xml"),"<sqlMap namespace='reads'>"+
                "<sql id='local'><include refid='common.item'/></sql>"+
                "<select id='orders.one'>SELECT <include refid='local'/></select>"+
                "<select id='orders.two'>SELECT <include refid='common.item'/></select></sqlMap>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(reader,owner).build());
            assertEquals(result.getDiagnostics().stream().map(d->d.code).collect(java.util.stream.Collectors.joining(",")),
                    0,result.exitCode());
            assertEquals(1,result.getPlan().stream().filter(e->e.changes>0).count());
            assertTrue(result.getPlan().stream().anyMatch(e->e.path.endsWith("fragments.xml") &&
                    e.queryId.equals("common.item") && e.changes>0));
            MigrationResult readOnly=session.convert(request(reader).referenceRoots(Collections.singletonList(owner)).build());
            assertNotEquals(0,readOnly.exitCode());
            assertTrue(readOnly.getPlan().stream().noneMatch(e->e.changes>0));
        }
    }

    @Test public void sharedMapperVotesUseEffectiveProfilesAcrossNestedIncludes() throws Exception {
        Path root=files.getRoot().toPath();
        Path mapper=write(root.resolve("work.xml"),"<mapper namespace='demo'>"+
                "<sql id='column'>CAST(7 AS INT) AS [OrderId]</sql>"+
                "<sql id='projection'><include refid='column'/></sql>"+
                "<select id='one'>SELECT <include refid='projection'/></select>"+
                "<select id='two'>SELECT <include refid='column'/></select></mapper>");
        DialectProfile db=new DialectProfile(Dialect.SQLSERVER,"2022");
        MigrationRequest.Builder selection=request(mapper).from("oracle").fromVersion("19c").toVersion("16")
                .sourceProfile(SourceProfile.files("work.xml",db).mapper("demo",null))
                .sourceProfile(SourceProfile.files("work.xml",new DialectProfile(Dialect.SQLSERVER,"2022")).mapper("demo","one"));
        try (JsmSession session=Jsm.open()) {
            MigrationResult same=session.convert(selection.build());
            assertEquals(0,same.exitCode());
            assertTrue(same.getPlan().stream().anyMatch(e->e.queryId.equals("column") && e.changes>0));
            assertTrue(same.getPlan().stream().filter(e->!e.queryId.equals("column")).allMatch(e->e.changes==0));
            DialectProfile other=new DialectProfile(Dialect.SQLSERVER,"2022",null,true);
            MigrationResult mismatch=session.convert(selection.sourceProfile(
                    SourceProfile.files("work.xml",other).mapper("demo","projection")).build());
            assertTrue(mismatch.getDiagnostics().stream().anyMatch(d->d.code.equals("REFERENCE_SOURCE_PROFILE_CONFLICT")));
            assertTrue(mismatch.getPlan().stream().allMatch(e->e.changes==0));
        }
    }

    @Test public void mixedSourceProfilesSelectFilesModulesAndMapperStatements() throws Exception {
        Path root=files.getRoot().toPath(),legacy=root.resolve("legacy"),server=root.resolve("server");
        String ora="SELECT CAST(7 AS NUMBER(4,0)) AS \"OrderId\" FROM SYS.DUAL";
        write(legacy.resolve("older.sql"),ora);
        write(server.resolve("nested/query.sql"),SQL);
        write(legacy.resolve("current.sql"),"SELECT CAST(7 AS INT) AS \"OrderId\"");
        write(legacy.resolve("catalog.sql"),"SELECT ledger.n AS [OrderId] FROM acct.ledger");
        Path sourceDdl=write(root.resolve("source-ddl.txt"),"CREATE TABLE acct.ledger(n INT)");
        Path targetDdl=write(root.resolve("target-ddl.txt"),"CREATE TABLE acct.account(n INT)");
        String mapper="<mapper namespace='demo'>"+
                "<sql id='shared'>CAST(7 AS DECIMAL(4,0))</sql>"+
                "<select id='links'>SELECT <include refid='shared'/> AS [Scope]</select>"+
                "<select id='server'>"+SQL+"</select>"+
                "<select id='fromOracle'>"+ora+"</select>"+
                "<select id='already'>SELECT CAST(7 AS INT) AS \"OrderId\"</select></mapper>";
        write(legacy.resolve("work.xml"),mapper);
        DialectProfile oraProfile=new DialectProfile(Dialect.ORACLE,"19c");
        DialectProfile serverProfile=new DialectProfile(Dialect.SQLSERVER,"2022");
        DialectProfile pgProfile=new DialectProfile(Dialect.POSTGRESQL,"16");
        MigrationRequest.Builder api=request(legacy,server).from("oracle").fromVersion("19c").toVersion("16").targetSchema(targetDdl)
                .sourceProfile(SourceProfile.files("**/*.sql",serverProfile).inRoot(server))
                .sourceProfile(SourceProfile.files("current.sql",pgProfile))
                .sourceProfile(SourceProfile.files("catalog.sql",serverProfile).withSchema(sourceDdl)
                        .withObjectMappings(Collections.emptyMap(),Collections.singletonMap("acct.ledger","acct.account"),Collections.emptyMap()))
                .sourceProfile(SourceProfile.files("work.xml",serverProfile).mapper("demo",null))
                .sourceProfile(SourceProfile.files("work.xml",oraProfile).mapper("demo","fromOracle"))
                .sourceProfile(SourceProfile.files("work.xml",oraProfile).mapper("demo","shared"))
                .sourceProfile(SourceProfile.files("work.xml",pgProfile).mapper("demo","already"));
        Path yaml=write(root.resolve("profiles.yml"),"source:\n  profiles:\n"+
                "    - {glob: '**/*.sql', root: '"+server.toString().replace('\\','/')+"', from: sqlserver, from-version: '2022'}\n"+
                "    - {glob: current.sql, from: postgresql, from-version: '16'}\n"+
                "    - {glob: catalog.sql, from: sqlserver, from-version: '2022', schema: '"+sourceDdl.toString().replace('\\','/')+
                "', table-mapping: {acct.ledger: acct.account}}\n"+
                "    - {glob: work.xml, namespace: demo, from: sqlserver, from-version: '2022'}\n"+
                "    - {glob: work.xml, namespace: demo, query-id: fromOracle, from: oracle, from-version: '19c'}\n"+
                "    - {glob: work.xml, namespace: demo, query-id: shared, from: oracle, from-version: '19c'}\n"+
                "    - {glob: work.xml, namespace: demo, query-id: already, from: postgresql, from-version: '16'}\n");
        MigrationRequest.Builder configured=request(legacy,server).from("oracle").fromVersion("19c").toVersion("16").targetSchema(targetDdl);
        Configuration.load(yaml).sourceProfiles.forEach(configured::sourceProfile);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(api.build()),viaYaml=session.convert(configured.build());
            assertEquals(3,result.exitCode());
            assertEquals(viaYaml.configurationHash,result.configurationHash);
            assertEquals(result.getSourceProfiles(),viaYaml.getSourceProfiles());
            assertEquals(result.getStatementSourceProfiles(),viaYaml.getStatementSourceProfiles());
            assertTrue(result.getSourceProfiles().entrySet().stream().anyMatch(p->p.getKey().endsWith("nested/query.sql") &&
                    p.getValue().equals("sqlserver@2022")));
            Map<String,String> xml=result.getStatementSourceProfiles().values().iterator().next();
            assertEquals(result.getRuleEvidence(),viaYaml.getRuleEvidence());
            Set<Object> plannedSources=new HashSet<>();
            for (Map<String,Object> rule:result.getRuleEvidence()) {
                for (Object direction:(List<?>)rule.get("plannedDirections")) {
                    Map<?,?> pair=(Map<?,?>)direction;
                    assertEquals("postgresql@16",pair.get("target"));
                    plannedSources.add(pair.get("source"));
                    if (rule.containsKey("productionVersions")) assertTrue(pair.containsKey("profileChecks"));
                }
            }
            assertEquals(new HashSet<>(Arrays.asList("oracle@19c","sqlserver@2022")),plannedSources);
            assertEquals("oracle@19c",xml.get("fromOracle"));
            assertEquals("sqlserver@2022",xml.get("server"));
            assertTrue(result.getPlan().stream().anyMatch(e->e.path.endsWith("current.sql") && e.status.equals("ALREADY_TARGET")));
            assertTrue(result.getPlan().stream().anyMatch(e->e.queryId.equals("already") &&
                    e.status.equals("ALREADY_TARGET") && e.sqlUnits==1 && e.changes==0));
            assertTrue(result.sqlCoverage.references>=2);
            assertTrue(result.getPlan().stream().anyMatch(e->e.queryId.equals("links") && e.changes==0 && e.status.equals("REVIEW_REQUIRED")));
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("REFERENCE_SOURCE_PROFILE_CONFLICT")));
            assertTrue(result.getPlan().stream().anyMatch(e->e.queryId.equals("fromOracle") && e.changes>0));
            assertTrue(result.getPlan().stream().anyMatch(e->e.queryId.equals("server") && e.changes>0));
            assertTrue(result.getPlan().stream().anyMatch(e->e.path.endsWith("catalog.sql") && e.changes>1));
            MigrationResult conflict=session.convert(api.sourceProfile(SourceProfile.files("**/*.sql",oraProfile).inRoot(server)).build());
            assertTrue(conflict.getDiagnostics().stream().anyMatch(d->d.path.endsWith("nested/query.sql") && d.code.equals("SOURCE_PROFILE_CONFLICT")));
            assertTrue(conflict.getPlan().stream().anyMatch(e->e.path.endsWith("older.sql") && e.changes>0));
        }
    }

    @Test public void ambiguousResourcesRetainDeclarationLocationsAndProtectCandidates() throws Exception {
        Path root=files.getRoot().toPath();
        String cfg="<configuration>\n<databaseIdProvider type='DB_VENDOR'/>\n<mappers>\n"+
                "  <mapper resource='shared.xml'/>\n  <mapper resource='missing.xml'/>\n</mappers></configuration>";
        for (String id:Arrays.asList("left","right")) {
            write(root.resolve(id+".xml"),cfg);
            write(root.resolve(id+"/shared.xml"),"<mapper namespace='demo."+id+"'><select id='read'>"+
                    SQL+"</select></mapper>");
        }
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(root).build());
            assertEquals(2,result.getReferences().stream().filter(r->r.kind.equals("MAPPER_RESOURCE") &&
                    r.line==4 && r.column==3 && r.candidates==2 && r.targetPath.isEmpty()).count());
            assertEquals(2,result.getReferences().stream().filter(r->r.kind.equals("MAPPER_RESOURCE") &&
                    r.line==5 && r.column==3 && r.candidates==0).count());
            assertFalse(result.getPlan().stream().anyMatch(e->e.changes>0));
        }
    }

    @Test public void overlappingProviderResourcesPropagateFailuresOnlyWithinTheirComponent() throws Exception {
        Path root=files.getRoot().toPath();
        String config="<configuration><databaseIdProvider type='DB_VENDOR'>"+
                "<property name='SQL Server' value='mssql'/><property name='PostgreSQL' value='pg'/>"+
                "</databaseIdProvider><mappers><mapper resource='first.xml'/><mapper resource='second.xml'/>"+
                "</mappers></configuration>";
        for (String id:Arrays.asList("one","two","three","four","five","six"))
            write(root.resolve(id+".xml"),"<mapper namespace='demo."+id+"'><select id='read' databaseId='mssql'>"+
                    SQL+"</select></mapper>");
        String[][] pairs={{"three","four"},{"two","three"},{"one","two"},{"missing","one"},{"five","six"}};
        for (int i=0;i<pairs.length;i++)
            write(root.resolve("config"+i+".xml"),config.replace("first.xml",pairs[i][0]+".xml")
                    .replace("second.xml",pairs[i][1]+".xml"));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(root).jdbcProductNames("Microsoft SQL Server","PostgreSQL").build());
            assertEquals(3,result.getDiagnostics().stream().filter(d->d.code.equals("DATABASE_ID_PROVIDER_CONFLICT")).count());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("DATABASE_ID_RESOURCE_REQUIRED")));
            for (String id:Arrays.asList("one","two","three","four","five","six"))
                assertEquals(id,id.equals("five") || id.equals("six"),
                        result.getPlan().stream().anyMatch(e->e.path.endsWith(id+".xml") && e.changes>0));
        }
    }

    @Test public void sharedProviderConflictProtectsBothOwnersRegardlessOfOrder() throws Exception {
        Path root=files.getRoot().toPath();
        String config="<configuration><databaseIdProvider type='DB_VENDOR'>"+
                "<property name='SQL Server' value='mssql'/><property name='PostgreSQL' value='pg'/>"+
                "</databaseIdProvider><mappers><mapper resource='shared.xml'/><mapper resource='side.xml'/>"+
                "</mappers></configuration>";
        for (String id:Arrays.asList("shared","left","right"))
            write(root.resolve(id+".xml"),"<mapper namespace='demo."+id+"'><select id='read' databaseId='mssql'>"+
                    SQL+"</select></mapper>");
        write(root.resolve("independent.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationRequest migration=request(root).jdbcProductNames("Microsoft SQL Server","PostgreSQL").build();
            for (boolean reverse:new boolean[]{false,true}) {
                write(root.resolve(reverse?"z.xml":"a.xml"),config.replace("side.xml","left.xml"));
                write(root.resolve(reverse?"a.xml":"z.xml"),config.replace("side.xml","right.xml").replace("'pg'","'other'"));
                MigrationResult result=session.convert(migration);
                assertEquals(2,result.getDiagnostics().stream().filter(d->d.code.equals("DATABASE_ID_PROVIDER_CONFLICT")).count());
                assertFalse(result.getPlan().stream().anyMatch(e->e.path.endsWith(".xml") && e.changes>0));
                assertTrue(result.getPlan().stream().anyMatch(e->e.path.endsWith("independent.sql") && e.changes>0));
            }
        }
    }

    @Test public void providerRoutesUseJdbcNamesAndOnlyTheirDeclaredMapperResource() throws Exception {
        Path root=files.getRoot().toPath();
        String cfg="<configuration><databaseIdProvider type='DB_VENDOR'>"+
                "<property name='SQL Server' value='mssql'/><property name='PostgreSQL' value='pg'/>"+
                "</databaseIdProvider><mappers><mapper resource='mapper/query.xml'/></mappers></configuration>";
        Path profile=write(root.resolve("mybatis.xml"),cfg);
        String xml="<mapper namespace='demo.Entry'><select id='show' databaseId='mssql'>"+SQL+"</select></mapper>";
        Path mapper=write(root.resolve("work/mapper/query.xml"),xml);
        Path independent=write(root.resolve("independent.xml"),xml.replace("demo.Entry","demo.Independent"));
        Path a=write(root.resolve("source.json"),productSnapshot("sqlserver","Microsoft SQL Server","16.0"));
        Path b=write(root.resolve("target.json"),productSnapshot("postgresql","PostgreSQL","16.0"));
        MigrationRequest.Builder request=request(profile,mapper,independent).sourceSchema(a).targetSchema(b);
        try (JsmSession session=Jsm.open()) {
            MigrationResult offline=session.convert(request(profile,mapper,independent)
                    .jdbcProductNames("Microsoft SQL Server","PostgreSQL").build());
            assertTrue(offline.getPlan().stream().anyMatch(entry->entry.path.endsWith("query.xml") &&
                    entry.ranges.stream().anyMatch(change->change.rule.equals("mapper.database-id"))));
            MigrationRequest.Builder scoped=request(profile,mapper).from("oracle").fromVersion("19c").targetSchema(b)
                    .sourceProfile(SourceProfile.files("query.xml",new DialectProfile(Dialect.ORACLE,"19c")).mapper("demo.Entry",null))
                    .sourceProfile(SourceProfile.files("query.xml",new DialectProfile(Dialect.SQLSERVER,"2022"))
                            .withSchema(a).mapper("demo.Entry","show"));
            MigrationResult routed=session.convert(scoped.build());
            assertTrue(routed.getPlan().stream().anyMatch(entry->entry.path.endsWith("query.xml") &&
                    entry.ranges.stream().anyMatch(change->change.rule.equals("mapper.database-id"))));
            write(mapper,xml.replace("</mapper>","<select id='other'>SELECT 1 FROM dual</select></mapper>"));
            MigrationResult mixed=session.convert(scoped.build());
            assertTrue(mixed.getDiagnostics().stream().anyMatch(d->d.code.equals("DATABASE_ID_PRODUCT_EVIDENCE_CONFLICT")));
            assertFalse(mixed.getPlan().stream().anyMatch(entry->entry.changes>0));
            write(mapper,xml);
            MigrationResult conflict=session.convert(request(profile,mapper,independent).sourceSchema(a)
                    .jdbcProductNames("SQL Server","PostgreSQL").build());
            assertTrue(conflict.getDiagnostics().stream().anyMatch(d->d.code.equals("DATABASE_ID_PRODUCT_EVIDENCE_CONFLICT")));
            assertFalse(conflict.getPlan().stream().anyMatch(entry->entry.path.endsWith("query.xml") && entry.changes>0));
            MigrationResult result=session.convert(request.build());
            assertTrue(result.getPlan().stream().anyMatch(entry->entry.path.endsWith("query.xml") &&
                    entry.ranges.stream().anyMatch(change->change.rule.equals("mapper.database-id"))));
            assertTrue(result.getPlan().stream().anyMatch(entry->entry.path.endsWith("independent.xml") &&
                    entry.status.equals("REVIEW_REQUIRED")));
            assertTrue(result.getReferences().stream().anyMatch(link->link.kind.equals("MAPPER_RESOURCE") &&
                    link.targetPath.endsWith("query.xml") && link.candidates==1));
            assertTrue(result.getPlan().stream().anyMatch(entry->entry.path.endsWith("mybatis.xml") &&
                    entry.status.equals("UNCHANGED")));

            write(profile,cfg.replace("<property name='PostgreSQL' value='pg'/>",""));
            MigrationResult preserved=session.convert(request.build());
            assertTrue(preserved.getPlan().stream().anyMatch(entry->entry.queryId.equals("databaseIdProvider") &&
                    entry.ranges.stream().anyMatch(change->change.rule.equals("mapper.provider-alias"))));
            assertTrue(preserved.getPlan().stream().anyMatch(entry->entry.path.endsWith("query.xml") &&
                    entry.status.equals("READY_STATIC") && entry.ranges.stream().noneMatch(change->change.rule.equals("mapper.database-id"))));

            write(mapper,xml.replace(SQL,"SELECT id FROM unconfirmed_table"));
            MigrationResult protectedGroup=session.convert(request.build());
            assertTrue(protectedGroup.getPlan().stream().anyMatch(entry->entry.queryId.equals("databaseIdProvider") &&
                    entry.status.equals("REVIEW_REQUIRED") && entry.changes==0));

            String group=protectedGroup.getAssessments().stream().filter(item->item.queryId.equals("databaseIdProvider"))
                    .findFirst().get().dependencyGroup;
            assertFalse(group.isEmpty());
            assertTrue(protectedGroup.getAssessments().stream().anyMatch(item->item.path.endsWith("query.xml") &&
                    group.equals(item.dependencyGroup) && item.dependencyReasons.contains("REFERENCE_DEPENDENCY_BLOCKED")));
            assertFalse(protectedGroup.getAssessments().stream().anyMatch(item->item.path.endsWith("independent.xml") &&
                    group.equals(item.dependencyGroup)));

            write(mapper,xml);
            write(profile,cfg.replace("<property name='SQL Server'", "<property name='Microsoft' value='other'/><property name='SQL Server'"));
            MigrationResult ambiguous=session.convert(request.build());
            assertTrue(ambiguous.getDiagnostics().stream().anyMatch(d->d.code.equals("DATABASE_ID_PROVIDER_SELECTION_REQUIRED")));
            assertTrue(ambiguous.getPlan().stream().noneMatch(entry->entry.path.endsWith("query.xml") && entry.changes>0));
        }
    }

    private static String productSnapshot(String dialect,String product,String version) {
        JsonObject snapshot=new JsonObject(),environment=new JsonObject();
        snapshot.addProperty("schemaVersion",1);
        environment.addProperty("dialect",dialect); environment.addProperty("product",product); environment.addProperty("version",version);
        snapshot.add("environment",environment);
        for (String array:Arrays.asList("tables","columns","routines","arguments")) snapshot.add(array,new JsonArray());
        return snapshot.toString();
    }

    @Test public void indexedParametersUseTheSameYamlBindingContract() throws Exception {
        Path root=files.getRoot().toPath();
        Path container=write(root.resolve("named.qry"),"BEGIN_QUERY ledger\n"+
                "SELECT CAST({{items[0].amount}} AS BIGINT) AS [Id]\nEND_QUERY\n");
        String yaml="source:\n  parameter-styles:\n    company:\n"+
                "      prefix: '{{'\n      suffix: '}}'\n      kind: named-bind\n"+
                "      types:\n        'items[0].amount': integer\n"+
                "  formats:\n    - glob: 'named.qry'\n      format: blocks\n      start-delimiter: 'BEGIN_QUERY {id}'\n"+
                "      end-delimiter: END_QUERY\n      parameter-style: company\n";
        Configuration config=Configuration.load(write(root.resolve("binding.yml"),yaml));
        MigrationRequest.Builder request=request(container);
        config.sourceFormats.forEach(request::format);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request.build());
            assertTrue(result.getPlan().stream().anyMatch(entry->entry.queryId.equals("ledger") &&
                    "READY_STATIC".equals(entry.status) && entry.changes==1));
        }
        Path invalid=write(root.resolve("invalid.yml"),yaml.replace(": integer",": ınteger"));
        IllegalArgumentException error=org.junit.Assert.assertThrows(IllegalArgumentException.class,()->Configuration.load(invalid));
        assertEquals("CUSTOM_PARAMETER_TYPE_REQUIRED",error.getMessage());
    }

    @Test public void declaredParametersAffectOnlyTheirQueryContainer() throws Exception {
        Path root=files.getRoot().toPath();
        String sql="SELECT CAST(@{account.id} AS BIGINT) AS [Id]";
        Path container=write(root.resolve("named.qry"),"BEGIN_QUERY ledger\r\n"+sql+"\r\nEND_QUERY\r\n");
        Path plain=write(root.resolve("plain.sql"),sql);
        Path configuration=write(root.resolve("migration.yml"),"source:\n  parameter-styles:\n    company:\n"+
                "      prefix: '@{'\n      suffix: '}'\n      kind: named-bind\n      types:\n        account.id: INTEGER\n"+
                "  formats:\n    - glob: 'named.qry'\n      format: blocks\n      start-delimiter: 'BEGIN_QUERY {id}'\n"+
                "      end-delimiter: END_QUERY\n      parameter-style: company\n");
        Configuration config=Configuration.load(configuration);
        MigrationRequest.Builder request=request(container,plain);
        config.sourceFormats.forEach(request::format);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request.build());
            assertTrue(result.getPlan().stream().anyMatch(entry->entry.queryId.equals("ledger") &&
                    "READY_STATIC".equals(entry.status) && entry.changes==1));
            assertTrue(result.getPlan().stream().anyMatch(entry->entry.path.endsWith("plain.sql") &&
                    "REVIEW_REQUIRED".equals(entry.status) && entry.changes==0));
            assertEquals(3,result.exitCode());
        }
    }

    @Test public void replacingAnExplicitFileNeverAuthorizesRecursiveDiscovery() throws Exception {
        Path folder=files.getRoot().toPath().toRealPath(),source=folder.resolve("single.sql");
        write(source,SQL);
        io.utililabs.jsm.source.SourceScope scope=new io.utililabs.jsm.source.SourceScope(
                Collections.singletonList(source),Collections.emptyList());
        io.utililabs.jsm.source.SourceScope.Root root=scope.roots.get(0);
        assertTrue(root.matchesInput(Files.readAttributes(source,java.nio.file.attribute.BasicFileAttributes.class)));
        Files.move(source,folder.resolve("saved.sql"));
        Files.createDirectory(source);
        Path child=source.resolve("not-selected.sql");
        write(child,SQL);
        assertFalse(root.matchesInput(Files.readAttributes(source,java.nio.file.attribute.BasicFileAttributes.class)));
        assertFalse(root.contains(child));
        assertNull(scope.resolveInput(root.key(child)));
    }

    @Test public void limitedFileCannotConsumeAnotherWorkersInventory() throws Exception {
        Path base=files.getRoot().toPath();
        write(base.resolve("a.sql"),SQL);
        write(base.resolve("b.sql"),String.join("",Collections.nCopies(8,SQL)));
        write(base.resolve("c.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(base).limits(
                    Limits.builder().threads(2).maxFileBytes(SQL.getBytes(StandardCharsets.UTF_8).length+16).build()).build());
            assertEquals(3,result.exitCode());
            assertEquals(2,result.progress.ready);
            assertEquals(1,result.progress.suspectedFiles);
            assertEquals(3,result.progress.completedFiles);
            assertTrue(result.progress.filesReconciled);
            assertEquals(-1,result.progress.totalSql);
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("FILE_SIZE_LIMIT")));
        }
    }

    @Test public void referenceRoleDoesNotOverrideAnUnclosedScript() throws Exception {
        Path base=files.getRoot().toPath();
        Path work=write(base.resolve("work.sql"),"SELECT CAST(1 AS INT) AS \"n\";");
        Path ref=write(base.resolve("ref.sql"),"BEGIN; SELECT CAST(7 AS INT) AS \"item\";");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().from("postgresql").to("sqlserver")
                    .source(work).referenceRoots(Collections.singletonList(ref)).scriptTransactions(true).build());
            assertEquals(3,result.exitCode());
            assertTrue(result.progress.filesReconciled);
            assertTrue(result.sqlCoverage.references>0);
            assertEquals(1,result.sqlCoverage.identified);
            assertTrue(result.getPlan().stream().anyMatch(e->e.path.startsWith("ref-") &&
                    e.status.equals("REVIEW_REQUIRED") && e.changes==0));
            assertFalse(result.getPlan().stream().anyMatch(e->e.path.startsWith("ref-") &&
                    e.status.equals("REFERENCE_ONLY")));
        }
    }

    @Test public void repeatedInputsStillObserveCancellationAndDiscardedParents() throws Exception {
        Path root=files.getRoot().toPath(),file=write(root.resolve("valid.sql"),SQL);
        List<Path> repeated=Collections.nCopies(256,file);
        assertThrows(java.io.InterruptedIOException.class,()->new io.utililabs.jsm.source.SourceScope(
                repeated,Collections.emptyList(),Collections.emptyList(),64,()->true));
        assertEquals(1,new io.utililabs.jsm.source.SourceScope(repeated,Collections.emptyList()).roots.size());
        Path discarded=root.resolve("absent").resolve("..").resolve("valid.sql");
        for (List<Path> pair:Arrays.asList(Arrays.asList(file,discarded),Arrays.asList(discarded,file))) {
            io.utililabs.jsm.source.SourceScope scope=new io.utililabs.jsm.source.SourceScope(pair,Collections.emptyList());
            assertEquals(1,scope.roots.size());
            assertEquals("SOURCE_NOT_FOUND",scope.roots.get(0).problem);
        }
    }

    @Test public void mixedRootsHaveOneInventoryAndReferencesHaveNoEdits() throws Exception {
        Path base=files.getRoot().toPath(),dir=base.resolve("한글 경로");
        Path nested=write(dir.resolve("nested/same.sql"),SQL+";\n"+SQL+";");
        Path only=write(base.resolve("folder,2/same.sql"),SQL);
        write(only.resolveSibling("unselected.sql"),"SELECT invalid");
        Path ref=write(base.resolve("reference/same.sql"),SQL);
        List<MigrationProgress> events=new ArrayList<>();
        List<Integer> counts=new ArrayList<>();
        long modified=Files.getLastModifiedTime(ref).toMillis();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(nested,dir,dir,only).referenceRoots(Collections.singletonList(ref))
                    .progressListener(events::add).progress(counts::add).build());
            assertEquals(0,result.exitCode());
            assertEquals(3,result.getRoots().size());
            assertEquals(4,result.getPlan().size());
            assertEquals(Arrays.asList(1,2,3),counts);
            assertTrue(result.progress.filesReconciled);
            assertEquals(3,result.progress.sqlFiles);
            assertEquals(3,result.progress.totalFiles);
            assertEquals(3,result.progress.completedFiles);
            assertEquals(4,result.progress.totalSql);
            assertEquals(3,result.progress.ready);
            assertEquals(100,result.progress.percent);
            assertEquals(-1,events.get(0).percent);
            assertEquals(MigrationProgress.Stage.DISCOVERY,events.get(0).stage);
            assertEquals(MigrationProgress.Stage.FINALIZATION,events.get(events.size()-1).stage);
            assertTrue(events.stream().anyMatch(p->p.stage==MigrationProgress.Stage.ANALYSIS && !p.currentFile.isEmpty()));
            assertTrue(result.getPlan().stream().anyMatch(e->e.path.startsWith("ref-") && e.status.equals("REFERENCE_ONLY") && e.changes==0));
            assertEquals(modified,Files.getLastModifiedTime(ref).toMillis());
        }
    }

    @Test public void nestedWorkRootsCannotResetAncestorExclusions() throws Exception {
        Path root=files.getRoot().toPath(),build=root.resolve("build"),out=build.resolve("out");
        write(root.resolve("plain.sql"),SQL);
        write(build.resolve("visible.sql"),SQL);
        Path hidden=write(out.resolve("hidden.sql"),SQL);
        write(out.resolve("visible.sql"),SQL);
        write(out.resolve("private/other.sql"),SQL);
        List<String> exclusions=Arrays.asList("build/out/hidden.sql","build/out/private/**");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(out,root,build).exclude(exclusions).build());
            assertEquals(3,result.progress.ready);
            assertTrue(result.getPlan().stream().noneMatch(e->e.path.endsWith("hidden.sql") || e.path.endsWith("other.sql")));
            MigrationResult conflict=session.convert(request(root,out,build,hidden).exclude(exclusions).build());
            assertEquals(3,conflict.progress.ready);
            assertTrue(conflict.getDiagnostics().stream().anyMatch(d->d.code.equals("SOURCE_EXCLUDED_BY_RULE")));
        }
    }

    @Test public void explicitNestedFileSurvivesDefaultSkipAndReportsAnExplicitExclusion() throws Exception {
        Path root=files.getRoot().toPath(),explicit=write(root.resolve("build/explicit.sql"),SQL);
        write(root.resolve("build/sibling.sql"),SQL);
        write(root.resolve("plain.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationResult both=session.convert(request(root,explicit,explicit).build());
            assertEquals(2,both.progress.ready);
            assertEquals(2,both.progress.totalFiles);
            assertTrue(both.getPlan().stream().anyMatch(e->e.path.endsWith("/explicit.sql")));
            MigrationResult conflict=session.convert(request(root,explicit).exclude(Collections.singletonList("build/**")).build());
            assertTrue(conflict.getDiagnostics().stream().anyMatch(d->d.code.equals("SOURCE_EXCLUDED_BY_RULE")));
            assertEquals(1,conflict.progress.ready);
            Path deep=write(root.resolve("src/nested/query.sql"),SQL);
            MigrationResult limited=session.convert(request(root,deep).limits(Limits.builder().maxDepth(1).build()).build());
            assertEquals(2,limited.progress.ready);
            assertTrue(limited.getPlan().stream().anyMatch(e->e.path.endsWith("/query.sql") && e.changes>0));
            MigrationResult filtered=session.convert(request(root,deep).include(Collections.singletonList("plain.sql")).build());
            assertTrue(filtered.getDiagnostics().stream().anyMatch(d->d.path.endsWith("query.sql") && d.code.equals("SOURCE_EXCLUDED_BY_RULE")));
        }
    }

    @Test public void statementSpecificityCanResolveFileTiesWithoutBorrowingTheFallback() throws Exception {
        Path root=files.newFolder().toPath();
        Path xml=write(root.resolve("queries.xml"),"<mapper namespace='orders'>"+
                "<select id='selected'>"+SQL+"</select><select id='ambiguous'>"+SQL+"</select></mapper>");
        DialectProfile server=new DialectProfile(Dialect.SQLSERVER,"2022");
        MigrationRequest request=request(xml).sourceProfile(SourceProfile.files("*.xml",server))
                .sourceProfile(SourceProfile.files("queries.xml",new DialectProfile(Dialect.ORACLE,"19c")))
                .sourceProfile(SourceProfile.files("queries.xml",server).mapper("orders","selected")).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request);
            assertTrue(result.getPlan().stream().anyMatch(e->e.queryId.equals("selected") && e.changes>0));
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.queryId.equals("ambiguous") &&
                    d.code.equals("SOURCE_PROFILE_CONFLICT")));
            assertTrue(result.getPlan().stream().filter(e->e.queryId.equals("ambiguous")).allMatch(e->e.changes==0));
            assertTrue(result.getAssessments().stream().anyMatch(e->e.queryId.equals("ambiguous") &&
                    e.source.equals("UNRESOLVED") && e.sourceContext.equals("UNRESOLVED")));
        }
    }

    @Test public void explicitSubtreesCoverOnlyTheirOwnDepthBoundary() throws Exception {
        Path root=files.newFolder().toPath(),child=root.resolve("child");
        write(child.resolve("one.sql"),SQL);
        write(root.resolve("two.sql"),SQL);
        Limits limit=Limits.builder().maxDepth(1).maxFiles(2).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult covered=session.convert(request(child,root,child).limits(limit).build());
            assertEquals(0,covered.exitCode());
            assertEquals(2,covered.progress.ready);
            write(root.resolve("unselected/three.sql"),SQL);
            MigrationResult missing=session.convert(request(root,child).limits(limit).build());
            assertNotEquals(0,missing.exitCode());
            assertEquals(2,missing.progress.ready);
            assertEquals(1,missing.getDiagnostics().stream().filter(d->d.code.equals("DIRECTORY_DEPTH_LIMIT")).count());
            MigrationResult excluded=session.convert(request(root,child).limits(limit)
                    .exclude(Collections.singletonList("child")).build());
            assertTrue(excluded.getDiagnostics().stream().anyMatch(d->d.code.equals("SOURCE_EXCLUDED_BY_RULE")));
            assertEquals(1,excluded.progress.ready);
        }
    }

    @Test public void unmappablePatchesKeepUnitDiagnosticsAndDoNotBlockIndependentFiles() throws Exception {
        Path root=files.newFolder().toPath();
        Path before=write(root.resolve("from.ddl"),"CREATE TABLE [App].[Ledger] ([Amount] INT NOT NULL)");
        Path after=write(root.resolve("to.ddl"),"CREATE TABLE finance.\"원장\" (net INT NOT NULL)");
        String query="SELECT [Ledger].[Amount] FROM [App].[Ledger]";
        Path script=write(root.resolve("legacy.sql"),query+";\n"+SQL+";");
        Path mapper=write(root.resolve("legacy.xml"),"<mapper namespace='demo.M'>"+
                "<select id='find'>"+query+"</select><select id='plain'>"+SQL+"</select></mapper>");
        Path other=write(root.resolve("other.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.prepareApply(request(script,mapper,other)
                    .sourceSchema(before).targetSchema(after).encoding(StandardCharsets.US_ASCII)
                    .tableMapping("[App].[Ledger]","finance.\"원장\"")
                    .columnMapping("[App].[Ledger].[Amount]","finance.\"원장\".net").build());
            assertNotEquals(0,result.exitCode());
            for (String name:Arrays.asList("legacy.sql","legacy.xml")) {
                assertEquals(2,result.getPlan().stream().filter(e->e.path.endsWith(name) && !e.queryId.isEmpty()).count());
                assertTrue(result.getPlan().stream().filter(e->e.path.endsWith(name)).allMatch(e->e.changes==0));
                assertTrue(result.getDiagnostics().stream().anyMatch(d->d.path.endsWith(name) &&
                        !d.queryId.isEmpty() && d.code.equals("PATCH_ENCODING_REQUIRED")));
            }
            assertTrue(result.getPlan().stream().anyMatch(e->e.path.endsWith("other.sql") && e.changes>0));
            assertEquals(5,result.progress.totalSql);
            assertEquals(query+";\n"+SQL+";",new String(Files.readAllBytes(script),StandardCharsets.US_ASCII));
        }
    }

    @Test public void discoveryCountsFilesAcrossRootsWithoutChargingDirectories() throws Exception {
        Path root=files.newFolder().toPath();
        Path one=write(root.resolve("one/nested/a.sql"),SQL);
        Path two=write(root.resolve("two/b.sql"),SQL);
        Limits limit=Limits.builder().maxFiles(2).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult mixed=session.convert(request(root.resolve("one"),one,two).limits(limit).build());
            assertEquals(0,mixed.exitCode());
            assertEquals(2,mixed.progress.ready);
            write(root.resolve("three/c.sql"),SQL);
            MigrationResult limited=session.prepareApply(request(root).limits(limit).build());
            assertNotEquals(0,limited.exitCode());
            assertEquals(2,limited.progress.ready);
            assertTrue(limited.getDiagnostics().stream().anyMatch(d->d.code.equals("DISCOVERY_FILE_LIMIT")));
            assertEquals("SOURCE_ANALYSIS_INCOMPLETE",assertThrows(IOException.class,
                    ()->limited.writePreview(new StringWriter())).getMessage());
        }
    }

    @Test public void cancellingACompletedSqlBatchDoesNotPublishAPartialResult() throws Exception {
        Path file=write(files.getRoot().toPath().resolve("bulk.sql"),String.join(";",Collections.nCopies(257,SQL)));
        AtomicBoolean cancelled=new AtomicBoolean();
        try (JsmSession session=Jsm.open()) {
            Thread coordinator=Thread.currentThread();
            MigrationRequest batch=request(file).cancelled(()->{
                if (Thread.currentThread()!=coordinator) return false;
                for (StackTraceElement frame:Thread.currentThread().getStackTrace())
                    if (frame.getClassName().equals(JsmSession.class.getName()+"$Job") &&
                            frame.getMethodName().equals("publishFile")) return cancelled.compareAndSet(false,true);
                return false;
            }).build();
            assertEquals("CANCELLED",assertThrows(InterruptedIOException.class,()->session.convert(batch)).getMessage());
            assertTrue(cancelled.get());
            MigrationResult resumed=session.convert(request(write(file,SQL)).build());
            assertEquals(0,resumed.exitCode());
            assertEquals(1,resumed.progress.ready);
        }
    }

    @Test public void cancellationFailureNeverReadsCallerExceptionState() throws Exception {
        AtomicInteger inspected=new AtomicInteger();
        RuntimeException broken=new RuntimeException("private") {
            private static final long serialVersionUID=1L;
            @Override public StackTraceElement[] getStackTrace() {
                inspected.incrementAndGet();
                throw new IllegalStateException("private trace");
            }
        };
        Path file=write(files.getRoot().toPath().resolve("independent.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            for (MigrationRequest.Builder builder:Arrays.asList(request(file),request().sql(SQL))) {
                MigrationRequest bad=builder.cancelled(()->{throw broken;}).build();
                IOException failure=assertThrows(IOException.class,()->session.convert(bad));
                assertEquals("CANCELLATION_SIGNAL_FAILED",failure.getMessage());
                assertNull(failure.getCause());
                assertEquals(0,inspected.get());
                assertEquals(1,session.convert(request(file).build()).progress.ready);
            }
        }
    }

    @Test public void callerCollectionsCannotLeakFailuresOrHideInternalDefects() {
        Collection<Path> paths=new AbstractCollection<Path>() {
            @Override public int size() { return 1; }
            @Override public Iterator<Path> iterator() {
                return new Iterator<Path>() {
                    @Override public boolean hasNext() { return true; }
                    @Override public Path next() { throw new NullPointerException("private path"); }
                };
            }
        };
        MigrationRequest.Builder builder=MigrationRequest.builder();
        InvalidInput error=assertThrows(InvalidInput.class,()->builder.sources(paths));
        assertEquals("SOURCE_PATH_REQUIRED",error.getMessage());
        assertNull(error.getCause());
        Map<String,String> settings=new AbstractMap<String,String>() {
            @Override public int size() { return 1; }
            @Override public Set<Entry<String,String>> entrySet() {
                return Collections.singleton(new Entry<String,String>() {
                    @Override public String getKey() { return "timezone"; }
                    @Override public String getValue() { throw new IllegalStateException("private value"); }
                    @Override public String setValue(String value) { throw new UnsupportedOperationException(); }
                });
            }
        };
        InvalidInput failure=assertThrows(InvalidInput.class,()->builder.sessionProfiles(settings,Collections.emptyMap()));
        assertFalse(failure.getMessage().contains("private"));
        assertNull(failure.getCause());
        SourceFormat blocks=SourceFormat.blocks("*.qry","BEGIN_QUERY {id}","END_QUERY");
        assertThrows(InvalidInput.class,()->blocks.withLineComments(settings));
        List<String> broken=new AbstractList<String>() {
            @Override public int size() { throw new InvalidInput("private error"); }
            @Override public String get(int index) { throw new AssertionError(); }
        };
        assertEquals("Invalid key path",assertThrows(InvalidInput.class,()->SourceFormat.values("*.json","json",broken)).getMessage());
        assertEquals("BLOCK_REFERENCE_FORMAT_REQUIRED",
                assertThrows(InvalidInput.class,()->blocks.withFragments("REF {id}",broken)).getMessage());
        assertTrue(assertThrows(InvalidInput.class,()->SourceFormat.values("*.json","json",
                Collections.nCopies(257,"stmt"))).getMessage().startsWith("Specify json"));
        IllegalStateException defect=new IllegalStateException();
        assertSame(defect,assertThrows(IllegalStateException.class,()->
                io.utililabs.jsm.internal.InputSnapshot.visit(Collections.singleton("x"),1,"INPUT",item->{ throw defect; })));
        assertSame(builder,builder.sources(Collections.singleton(Paths.get("ok.sql"))));
    }

    @Test public void directInputValidatesEncodedSizeAndIsolatesCallbackFailures() throws Exception {
        String input="SELECT CAST(1 AS INT) AS [n] /* \uD83D\uDE00\uAC00 */";
        int bytes=input.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        MigrationRequest.Builder builder=MigrationRequest.builder().from("sqlserver").to("postgresql").sql(input);
        try (JsmSession session=Jsm.open()) {
            MigrationRequest shortLimit=builder.limits(Limits.builder().maxFileBytes(bytes-1).build()).build();
            assertEquals("SQL_SIZE_LIMIT",assertThrows(IllegalArgumentException.class,
                    ()->session.convert(shortLimit)).getMessage());
            MigrationRequest valid=builder.limits(Limits.builder().maxFileBytes(bytes).build()).build();
            MigrationRequest malformed=builder.sql("\uD800").build();
            assertThrows(java.nio.charset.MalformedInputException.class,()->session.convert(malformed));
            MigrationRequest broken=builder.sql(input).cancelled(()->{throw new NullPointerException("secret");}).build();
            java.io.IOException error=assertThrows(java.io.IOException.class,()->session.convert(broken));
            assertEquals("CANCELLATION_SIGNAL_FAILED",error.getMessage());
            assertNull(error.getCause());
            MigrationRequest stop=builder.cancelled(()->{throw new java.util.concurrent.CancellationException();}).build();
            assertThrows(InterruptedIOException.class,()->session.convert(stop));
            assertNotNull(session.convert(valid));
        }
    }

    @Test(timeout=8000) public void workerSignalFailureCannotBecomeAPartialPlan() throws Exception {
        Path file=write(files.getRoot().toPath().resolve("worker.sql"),SQL);
        Thread caller=Thread.currentThread();
        AtomicBoolean failed=new AtomicBoolean();
        MigrationRequest operation=request(file).cancelled(()->{
            if (Thread.currentThread()!=caller && failed.compareAndSet(false,true))
                throw new NullPointerException("private callback text");
            return false;
        }).build();
        try (JsmSession session=Jsm.open()) {
            IOException failure=assertThrows(IOException.class,()->session.convert(operation));
            assertTrue(failed.get());
            assertEquals("CANCELLATION_SIGNAL_FAILED",failure.getMessage());
            assertNull(failure.getCause());
            assertEquals(1,session.convert(operation).getPlan().size());
        }
    }

    @Test(timeout=8000) public void busySessionsRejectCallbackCyclesAndReleaseInterruptedWaiters() throws Exception {
        CountDownLatch occupied=new CountDownLatch(1),release=new CountDownLatch(1);
        AtomicBoolean held=new AtomicBoolean(),checked=new AtomicBoolean();
        ExecutorService callers=Executors.newFixedThreadPool(2);
        MigrationRequest.Builder input=MigrationRequest.builder().sql(SQL).from("sqlserver").to("postgresql");
        MigrationRequest plain=input.build();
        MigrationRequest blocking=input.cancelled(()->{
            if (held.compareAndSet(false,true)) {
                occupied.countDown();
                try { return !release.await(5,TimeUnit.SECONDS); }
                catch (InterruptedException stop) { Thread.currentThread().interrupt(); return true; }
            }
            return false;
        }).build();
        try (JsmSession busy=Jsm.open(); JsmSession other=Jsm.open()) {
            Future<MigrationResult> first=callers.submit(()->busy.convert(blocking));
            try {
                assertTrue(occupied.await(2,TimeUnit.SECONDS));
                MigrationRequest nested=input.cancelled(()->{
                    if (checked.compareAndSet(false,true)) {
                        assertEquals("CALLBACK_SESSION_BUSY",assertThrows(IllegalStateException.class,
                                ()->busy.convert(plain)).getMessage());
                        assertThrows(IllegalStateException.class,busy::close);
                    }
                    return false;
                }).build();
                assertEquals(0,other.convert(nested).exitCode());
                assertTrue(checked.get());
                Future<Boolean> stopped=callers.submit(()->{
                    Thread.currentThread().interrupt();
                    try {
                        assertThrows(InterruptedIOException.class,()->busy.convert(plain));
                        return Thread.currentThread().isInterrupted();
                    } finally { Thread.interrupted(); }
                });
                assertTrue(stopped.get(2,TimeUnit.SECONDS));
            } finally { release.countDown(); }
            assertEquals(0,first.get(2,TimeUnit.SECONDS).exitCode());
            assertEquals(0,busy.convert(plain).exitCode());
        } finally { callers.shutdownNow(); }
    }

    @Test(timeout=6000) public void cancellationCallbacksCannotReenterOrCloseTheirActiveSession() throws Exception {
        Path file=write(files.getRoot().toPath().resolve("one.sql"),SQL);
        Thread caller=Thread.currentThread();
        java.util.concurrent.atomic.AtomicBoolean main=new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean worker=new java.util.concurrent.atomic.AtomicBoolean();
        try (JsmSession session=Jsm.open()) {
            MigrationRequest normal=request(file).build();
            MigrationRequest guarded=request(file).cancelled(()->{
                java.util.concurrent.atomic.AtomicBoolean seen=Thread.currentThread()==caller?main:worker;
                if (seen.compareAndSet(false,true)) {
                    assertEquals("ANALYSIS_SESSION_REENTRY",assertThrows(IllegalStateException.class,
                            ()->session.convert(normal)).getMessage());
                    assertThrows(IllegalStateException.class,session::close);
                }
                return false;
            }).build();
            assertEquals(1,session.convert(guarded).progress.ready);
            assertTrue(main.get());
            assertTrue(worker.get());
            assertEquals(1,session.convert(normal).progress.ready);
        }
    }

    // Inject after the public signal guard, before publishing the request to
    // any thread. A throwing user callback tests cancellation, not a worker
    // defect. Keep fault injection entirely outside the production API.
    private static MigrationRequest internalFault(MigrationRequest.Builder builder,
            java.util.function.BooleanSupplier checkpoint) throws ReflectiveOperationException {
        MigrationRequest request=builder.build();
        java.lang.reflect.Field field=MigrationRequest.class.getDeclaredField("cancelled");
        field.setAccessible(true);
        field.set(request,checkpoint);
        return request;
    }

    @Test(timeout=6000) public void cancelledScanPreservesConcurrentDefectsWithoutInputText() throws Exception {
        Path file=write(files.getRoot().toPath().resolve("one.sql"),SQL);
        Thread caller=Thread.currentThread();
        CountDownLatch waiting=new CountDownLatch(1);
        try (JsmSession session=Jsm.open()) {
            MigrationRequest task=internalFault(request(file).limits(Limits.builder().threads(1).build()),()->{
                if (Thread.currentThread()==caller) return waiting.getCount()==0;
                waiting.countDown();
                try { new CountDownLatch(1).await(3,TimeUnit.SECONDS); }
                catch (InterruptedException signal) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("private worker details");
                }
                return false;
            });
            InterruptedIOException failure=assertThrows(InterruptedIOException.class,()->session.convert(task));
            assertEquals("CANCELLED",failure.getMessage());
            assertEquals(1,failure.getSuppressed().length);
            Throwable detail=failure.getSuppressed()[0];
            assertTrue(detail.getMessage().matches("WORKER_INTERNAL_FAILURE-[0-9a-f]{64}"));
            assertNull(detail.getCause());
            assertEquals(1,session.convert(request(file).build()).progress.ready);
        }
    }

    @Test(timeout=6000) public void cancellationStopsBlockedWorkerAndPreservesCallerInterrupt() throws Exception {
        Path base=files.getRoot().toPath();
        Path a=write(base.resolve("a.sql"),SQL),b=write(base.resolve("b.sql"),SQL);
        Thread caller=Thread.currentThread();
        try (JsmSession session=Jsm.open()) {
            for (boolean interrupt:new boolean[]{false,true}) {
                CountDownLatch entered=new CountDownLatch(1);
                AtomicBoolean left=new AtomicBoolean();
                AtomicInteger starts=new AtomicInteger();
                MigrationRequest task=request(a,b).limits(Limits.builder().threads(1).build()).cancelled(()->{
                    if (Thread.currentThread()==caller) return !interrupt && entered.getCount()==0;
                    starts.incrementAndGet();
                    entered.countDown();
                    if (interrupt) caller.interrupt();
                    try { new CountDownLatch(1).await(3,TimeUnit.SECONDS); }
                    catch (InterruptedException signal) { Thread.currentThread().interrupt(); }
                    finally { left.set(true); }
                    return true;
                }).build();
                try {
                    assertThrows(InterruptedIOException.class,()->session.convert(task));
                    assertEquals(interrupt,caller.isInterrupted());
                    assertTrue(left.get());
                    assertEquals(1,starts.get());
                } finally { Thread.interrupted(); }
            }
            assertEquals(2,session.convert(request(a,b).build()).progress.ready);
        }
    }

    @Test public void independentBlockPlansSurviveMalformedSibling() throws Exception {
        String input="BEGIN first\r\n"+SQL+"\r\nEND\r\nBEGIN broken\nSELECT (\nEND\n"+
                "BEGIN last\n"+SQL+"\nEND\n";
        Path file=write(files.getRoot().toPath().resolve("mixed.qry"),input);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(file).format(SourceFormat.blocks("**/*.qry","BEGIN {id}","END")).build());
            assertNotEquals(0,result.exitCode());
            assertEquals(2,result.progress.ready);
            assertEquals(2,result.getPlan().stream().filter(e->e.changes==1 &&
                    Arrays.asList("first","last").contains(e.queryId)).count());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("UNBALANCED_PAREN")));
            assertEquals(input,new String(Files.readAllBytes(file),StandardCharsets.UTF_8));
        }
    }

    @Test public void missingProfileSchemaIsLocalToItsConsumersAcrossContainers() throws Exception {
        Path root=files.getRoot().toPath();
        Path blocks=write(root.resolve("mixed.qry"),"BEGIN_QUERY broken\n"+SQL+"\nEND_QUERY\n"+
                "BEGIN_QUERY good\n"+SQL+"\nEND_QUERY\n");
        Path xml=write(root.resolve("mixed.xml"),"<mapper namespace=\"demo\">"+
                "<select id=\"broken\">"+SQL+"</select><select id=\"good\">"+SQL+"</select></mapper>");
        DialectProfile server=new DialectProfile(Dialect.SQLSERVER,"2022");
        try (JsmSession session=Jsm.open()) {
            for (Path path:Arrays.asList(blocks,xml)) {
                String name=path.getFileName().toString();
                SourceProfile base=SourceProfile.files(name,server);
                MigrationRequest migration=MigrationRequest.builder().source(path).from("oracle").to("postgresql")
                        .format(SourceFormat.blocks("*.qry","BEGIN_QUERY {id}","END_QUERY"))
                        .sourceProfile(base.withSchema(root.resolve("missing.ddl")))
                        .sourceProfile(base.mapper(null,"good")).build();
                MigrationResult result=session.convert(migration);
                assertNotEquals(0,result.exitCode());
                assertTrue(result.getDiagnostics().stream().anyMatch(d->d.queryId.startsWith("broken") &&
                        d.code.equals("SOURCE_PROFILE_SCHEMA_INVALID")));
                assertTrue(result.getPlan().stream().anyMatch(e->e.queryId.startsWith("good") &&
                        e.status.equals("READY_STATIC") && e.changes>0));
                assertFalse(result.getDiagnostics().stream().anyMatch(d->d.code.endsWith("INTERNAL_FAILURE")));
            }
        }
    }

    @Test public void blockOriginsFollowScriptItemsAndProtectSharedDefinitions() throws Exception {
        Path file=files.getRoot().toPath().resolve("mixed.qry");
        String text="BEGIN_QUERY legacy\n"+SQL+";\n"+SQL+";\nEND_QUERY\n"+
                "BEGIN_QUERY nativePg\nSELECT $$\nEND_QUERY\n$$\nEND_QUERY\n"+
                "BEGIN_QUERY fields\nCAST(1 AS INT) AS [Code]\nEND_QUERY\n"+
                "BEGIN_QUERY foreign\nSELECT\nUSE_PART fields\nEND_QUERY\n";
        write(file,text);
        SourceFormat blocks=SourceFormat.blocks("*.qry","BEGIN_QUERY {id}","END_QUERY")
                .withFragments("USE_PART {id}",Collections.singletonList("fields"));
        DialectProfile server=new DialectProfile(Dialect.SQLSERVER,"2022");
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        MigrationRequest req=MigrationRequest.builder().source(file).from("oracle").to("postgresql").format(blocks)
                .sourceProfile(SourceProfile.files("*.qry",server).mapper(null,"legacy"))
                .sourceProfile(SourceProfile.files("*.qry",pg).mapper(null,"nativePg"))
                .sourceProfile(SourceProfile.files("*.qry",server).mapper(null,"fields")).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(req);
            Map<String,String> profiles=result.getStatementSourceProfiles().values().iterator().next();
            assertEquals("sqlserver@2022",profiles.get("legacy/1"));
            assertEquals("sqlserver@2022",profiles.get("legacy/2"));
            assertEquals("postgresql@16",profiles.get("nativePg"));
            assertTrue(result.getPlan().stream().anyMatch(e->e.queryId.equals("nativePg") && e.status.equals("ALREADY_TARGET")));
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("SOURCE_PROFILE_CONFLICT")));
            assertFalse(result.getPlan().stream().anyMatch(e->e.changes>0 && !e.queryId.startsWith("legacy/")));
            assertEquals(text,new String(Files.readAllBytes(file),StandardCharsets.UTF_8));
        }
    }

    @Test public void mixedMissingAndCyclicBlocksPreserveIndependentWork() throws Exception {
        Path file=files.getRoot().toPath().resolve("cycle.qry");
        write(file,"BEGIN_QUERY a\nUSE_PART missing\nUSE_PART b\nEND_QUERY\n"+
                "BEGIN_QUERY b\nUSE_PART a\nEND_QUERY\nBEGIN_QUERY good\n"+SQL+"\nEND_QUERY\n");
        SourceFormat blocks=SourceFormat.blocks("*.qry","BEGIN_QUERY {id}","END_QUERY")
                .withFragments("USE_PART {id}",Arrays.asList("a","b"));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(file).format(blocks).build());
            assertTrue(result.getPlan().stream().anyMatch(e->e.queryId.equals("good") && e.changes>0));
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("BLOCK_REFERENCE_REQUIRED")));
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("BLOCK_REFERENCE_CYCLE")));
            assertFalse(result.getDiagnostics().stream().anyMatch(d->d.code.contains("INTERNAL_FAILURE")));
        }
    }

    @Test public void javaDepthLimitPreservesIndependentSql() throws Exception {
        Path base=files.getRoot().toPath();
        Path a=write(base.resolve("a.sql"),SQL),z=write(base.resolve("z.sql"),SQL);
        String expression=String.join("+",Collections.nCopies(96,"1"));
        Path java=write(base.resolve("B.java"),"class B { int value="+expression+"; }");
        Path broken=write(base.resolve("C.java"),"class C { void bad( { }");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(a,java,broken,z)
                    .limits(Limits.builder().threads(2).maxParseDepth(32).build()).build());
            assertEquals(2,result.progress.ready);
            assertNotEquals(0,result.exitCode());
            Set<String> codes=new HashSet<>();
            result.getDiagnostics().forEach(d->codes.add(d.code));
            assertEquals(new HashSet<>(Arrays.asList("JAVA_PARSE_DEPTH_LIMIT","JAVA_PARSE_INCOMPLETE")),codes);
        }
    }

    @Test public void brokenDdlReportsOriginalStatementAndKeepsIndependentReads() throws Exception {
        Path base=files.getRoot().toPath();
        Path input=write(base.resolve("read.sql"),SQL);
        Path schema=write(base.resolve("schema.ddl"),"CREATE TABLE a (id INT);\r\n"+
                "-- private_marker\r\n  CREATE TABLE b (id INT, UNIQUE (missing))");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(input).sourceSchema(schema).build());
            assertNotEquals(0,result.exitCode());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->"DDL_KEY_COLUMN_REQUIRED".equals(d.code)
                    && d.line==3 && d.column==3 && !d.action.contains("private_marker")));
            assertTrue(result.getPlan().stream().anyMatch(e->e.changes>0));
        }
    }

    @Test public void expandedNamespaceBudgetIsLocalToOneWorkerInput() throws Exception {
        Path base=files.getRoot().toPath();
        Path a=write(base.resolve("a.sql"),SQL),z=write(base.resolve("z.sql"),SQL);
        String prefix=String.join("",Collections.nCopies(8192,"x"));
        String xml="<mapper namespace='"+prefix+"'>\n"+
                String.join("\n",Collections.nCopies(513,"<sql id='part'>1</sql>"))+"</mapper>";
        Path mapper=write(base.resolve("m.xml"),xml);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(a,mapper,z)
                    .limits(Limits.builder().threads(2).build()).build());
            assertNotEquals(0,result.exitCode());
            assertEquals(2,result.progress.ready);
            assertTrue(result.getDiagnostics().stream().anyMatch(d->"XML_QUALIFIER_LIMIT".equals(d.code)
                    && d.line==514 && d.column==1));
            assertArrayEquals(xml.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(mapper));
        }
    }

    @Test public void xmlDepthFailureKeepsLocationAndIndependentFiles() throws Exception {
        Path base=files.getRoot().toPath();
        Path a=write(base.resolve("a.sql"),SQL),z=write(base.resolve("z.sql"),SQL);
        String xml="<mapper namespace='app'>\n<select id='ok'>"+SQL+"</select>\n"+
                "<select id='deep'>\n"+String.join("\n",Collections.nCopies(10,"<if test='enabled'>"))+
                SQL+String.join("",Collections.nCopies(10,"</if>"))+"</select></mapper>";
        Path mapper=write(base.resolve("m.xml"),xml);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(a,mapper,z)
                    .limits(Limits.builder().threads(2).maxParseDepth(8).build()).build());
            assertNotEquals(0,result.exitCode());
            assertEquals(2,result.progress.ready);
            assertTrue(result.getDiagnostics().stream().anyMatch(d->"XML_PARSE_DEPTH_LIMIT".equals(d.code)
                    && d.line==10 && d.column==1));
            assertArrayEquals(xml.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(mapper));
        }
    }

    @Test public void incompleteMapperReportsTheOpenQueryAndRetainsClosedDeclarations() throws Exception {
        Path root=files.getRoot().toPath();
        String start="<mapper namespace='app'>\r\n<select id='first'>"+SQL+"</select>\r\n<select id='broken'>\r\n";
        String[] sections={"<![CDATA[SELECT 1","<!-- SELECT 2","<?meta data","<if test='x","<if "};
        String[] causes={"CDATA","COMMENT","INSTRUCTION","ATTRIBUTE","TAG"};
        for (int i=0;i<sections.length;i++) write(root.resolve(causes[i]+".xml"),start+sections[i]);
        write(root.resolve("keep.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(root).build());
            assertNotEquals(0,result.exitCode());
            assertEquals(1,result.progress.ready);
            for (String cause:causes) {
                String suffix=cause+".xml";
                assertTrue(cause,result.getDiagnostics().stream().anyMatch(d->d.path.endsWith(suffix) &&
                        d.queryId.equals("first") && d.code.equals("MAPPER_INCOMPLETE_DOCUMENT")));
                assertTrue(cause,result.getDiagnostics().stream().anyMatch(d->d.path.endsWith(suffix) &&
                        d.queryId.equals("broken") && d.code.equals("XML_UNCLOSED_"+cause) &&
                        d.line==4 && d.column==(cause.equals("ATTRIBUTE")?10:1)));
            }
            assertFalse(result.getPlan().stream().anyMatch(e->e.path.endsWith(".xml") && e.changes!=0));
        }
    }

    @Test public void invalidEntitiesKeepQueryOwnerAndIndependentFiles() throws Exception {
        Path root=files.getRoot().toPath();
        String start="<mapper namespace='app'>\r\n<select id='first'>"+SQL+"</select>\r\n<select id='broken'>\r\nSELECT ";
        String[] invalid={"&#x110000;","&unknown;","&#0;","&#;"};
        for (int i=0;i<invalid.length;i++)
            write(root.resolve("bad"+i+".xml"),start+invalid[i]+"</select></mapper>");
        write(root.resolve("keep.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(root).limits(Limits.builder().threads(2).build()).build());
            assertNotEquals(0,result.exitCode());
            assertEquals(1,result.progress.ready);
            for (int i=0;i<invalid.length;i++) {
                String suffix="bad"+i+".xml",code=i==1?"XML_ENTITY_UNRESOLVED":"XML_ENTITY_INVALID";
                assertTrue(suffix,result.getDiagnostics().stream().anyMatch(d->d.path.endsWith(suffix) &&
                        d.queryId.equals("first") && d.code.equals("MAPPER_INCOMPLETE_DOCUMENT")));
                assertTrue(suffix,result.getDiagnostics().stream().anyMatch(d->d.path.endsWith(suffix) &&
                        d.queryId.equals("broken") && d.code.equals(code) && d.line==4 && d.column==8));
            }
            assertFalse(result.getPlan().stream().anyMatch(e->e.path.endsWith(".xml") && e.changes!=0));
        }
    }

    @Test public void failedProfileSchemasKeepOneIdentityPerInputAndDialect() throws Exception {
        Path root=files.getRoot().toPath();
        String bad="CREATE TABLE t (id INT NOT NULL);\nCREATE TABLE t (id INT NOT NULL);";
        Path first=write(root.resolve("one.ddl"),bad),second=write(root.resolve("two.ddl"),bad);
        Path good=write(root.resolve("good.sql"),SQL);
        MigrationRequest.Builder builder=request(good);
        DialectProfile server=new DialectProfile(Dialect.SQLSERVER,"2022");
        for (String name:Arrays.asList("a.sql","b.sql","c.sql")) {
            SourceProfile rule=SourceProfile.files(name,server).withSchema(name.equals("c.sql")?second:first);
            if (name.equals("b.sql")) rule=rule.withObjectMappings(Collections.emptyMap(),
                    Collections.singletonMap("app.t","app.other_t"),Collections.emptyMap());
            builder.sourceProfile(rule);
        }
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(builder.build());
            Set<String> paths=new HashSet<>();
            for (Diagnostic diagnostic:result.getDiagnostics()) if (diagnostic.path.startsWith("<profile-schema")) {
                assertEquals("SCHEMA_INPUT",diagnostic.stage);
                assertEquals("SCHEMA_TABLE_CONFLICT",diagnostic.code);
                assertEquals(2,diagnostic.line);
                assertTrue(paths.add(diagnostic.path));
            }
            assertEquals(2,paths.size());
            assertEquals(1,result.progress.ready);
            assertNotEquals(0,result.exitCode());
        }
    }

    @Test public void invalidSynonymRetainsSafeCauseAndIndependentAnalysis() throws Exception {
        Path root=files.getRoot().toPath();
        Path input=write(root.resolve("independent.sql"),SQL);
        Path schema=write(root.resolve("local.json"),("{'schemaVersion':1,'environment':{"+
                "'dialect':'sqlserver','product':'Microsoft SQL Server','version':'16.0'},"+
                "'tables':[{'TABLE_TYPE':'SYNONYM','TABLE_SCHEM':'app','TABLE_NAME':'legacy',"+
                "'readTarget':{'TABLE_SCHEM':'app','TABLE_NAME':'private_object','access':'LOCAL_EQUIVALENT_SELECT'}}],"+
                "'columns':[],'routines':[],'arguments':[]}").replace('\'','"'));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.prepareApply(request(input).sourceSchema(schema).build());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("SYNONYM_TARGET_CONTRACT_REQUIRED") &&
                    d.stage.equals("SCHEMA_INPUT") && d.path.equals("<source-schema>")));
            assertNotEquals(0,result.exitCode());
            assertEquals(1,result.progress.ready);
            java.io.ByteArrayOutputStream report=new java.io.ByteArrayOutputStream();
            result.writeReport(report,null);
            assertFalse(report.toString("UTF-8").contains("private_object"));
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(input));
        }
    }

    @Test public void duplicateSchemaDeclarationKeepsItsStageAndLine() throws Exception {
        Path root=files.getRoot().toPath();
        Path ddl=write(root.resolve("schema.sql"),"CREATE TABLE t (id INT NOT NULL);\r\nCREATE TABLE t (id INT NOT NULL);");
        Path sql=write(root.resolve("independent.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.prepareApply(request(sql).sourceSchema(ddl).build());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.path.equals("<source-schema>") &&
                    d.stage.equals("SCHEMA_INPUT") && d.code.equals("SCHEMA_TABLE_CONFLICT") && d.line==2));
            assertNotEquals(0,result.exitCode());
            assertEquals(1,result.progress.ready);
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(sql));
        }
    }

    @Test public void schemaDefectKeepsIndependentSqlButNeverAuthorizesApplication() throws Exception {
        Path base=files.getRoot().toPath();
        Path ddl=write(base.resolve("schema.sql"),"CREATE TABLE t (id INT NOT NULL)");
        Path sql=write(base.resolve("independent.sql"),SQL);
        AtomicBoolean injected=new AtomicBoolean();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.prepareApply(internalFault(request(sql).sourceSchema(ddl),()->{
                if (!injected.get()) for (StackTraceElement frame:Thread.currentThread().getStackTrace())
                    if (frame.getClassName().equals("io.utililabs.jsm.sql.SchemaCatalog") &&
                            injected.compareAndSet(false,true))
                        throw new IndexOutOfBoundsException("private metadata");
                return false;
            }));
            assertTrue(injected.get());
            assertEquals(5,result.exitCode());
            assertEquals(1,result.progress.ready);
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.group.matches("SCHEMA_ANALYSIS_INTERNAL_FAILURE-[0-9a-f]{64}")));
            StringWriter writer=new StringWriter();
            assertEquals("SOURCE_ANALYSIS_INCOMPLETE",assertThrows(IOException.class,()->result.writePreview(writer)).getMessage());
            assertEquals("",writer.toString());
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(sql));
        }
    }

    @Test public void javaLiteralFailureKeepsLaterCallsAndProtectsTheFile() throws Exception {
        String first="void first(java.sql.Connection c) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\""+SQL+"\");p.executeQuery();}";
        assertJavaFailureIsolated("readLiterals",first);
        assertJavaFailureIsolated("readAlternatives",first.replace("\""+SQL+"\"","true ? \""+SQL+"\" : \""+SQL+"\""));
        assertJavaFailureIsolated("readCandidates","String candidate=\""+SQL+"\";");
    }

    private void assertJavaFailureIsolated(String boundary,String first) throws Exception {
        Path base=files.newFolder(boundary).toPath();
        String original="class QuerySource {"+first+"void second(java.sql.Connection c) throws Exception {"+
                "java.sql.PreparedStatement p=c.prepareStatement(\""+SQL+"\");p.executeQuery();}}";
        Path javaFile=write(base.resolve("QuerySource.java"),original);
        Path standalone=write(base.resolve("independent.sql"),SQL);
        AtomicBoolean injected=new AtomicBoolean();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(internalFault(request(javaFile,standalone),()->{
                if (!injected.get()) for (StackTraceElement frame:Thread.currentThread().getStackTrace())
                    if (frame.getMethodName().equals(boundary) && injected.compareAndSet(false,true))
                        throw new NullPointerException("private literal content");
                return false;
            }));
            assertTrue(injected.get());
            assertEquals(5,result.exitCode());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("JAVA_SQL_INTERNAL_FAILURE") &&
                    d.line==1 && !d.queryId.isEmpty() && d.group.matches("JAVA_SQL_INTERNAL_FAILURE-[0-9a-f]{64}")));
            assertTrue(result.getPlan().stream().anyMatch(e->e.path.endsWith("independent.sql") && e.changes>0));
            assertTrue(result.getPlan().stream().anyMatch(e->e.path.endsWith(".java") && e.status.equals("FAILED")));
            assertTrue(result.getPlan().stream().anyMatch(e->e.path.endsWith(".java") && e.status.equals("REVIEW_REQUIRED")));
            assertFalse(result.getPlan().stream().anyMatch(e->e.path.endsWith(".java") && e.changes>0));
            assertArrayEquals(original.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(javaFile));
        }
    }

    @Test public void referenceFailureDiscardsGraphWithoutLosingStandaloneResults() throws Exception {
        Path base=files.getRoot().toPath();
        Path standalone=write(base.resolve("independent.sql"),SQL);
        Path mapper=write(base.resolve("query.xml"),"<mapper namespace='example'><select id='find'>"+SQL+"</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            for (String stage:Arrays.asList("resolveInputs","resolve")) {
                AtomicBoolean injected=new AtomicBoolean();
                MigrationResult result=session.convert(internalFault(request(standalone,mapper),()->{
                    if (!injected.get()) for (StackTraceElement frame:Thread.currentThread().getStackTrace())
                        if (frame.getClassName().equals("io.utililabs.jsm.api.ReferenceIndex") &&
                                frame.getMethodName().equals(stage) && injected.compareAndSet(false,true))
                            throw new IllegalStateException("private coordinator details");
                    return false;
                }));
                assertTrue(injected.get());
                assertEquals(5,result.exitCode());
                assertTrue(result.getReferences().isEmpty());
                assertEquals(1,result.progress.ready);
                assertEquals(1,result.progress.failed);
                assertEquals(-1,result.progress.totalSql);
                assertTrue(result.getPlan().stream().anyMatch(e->e.path.endsWith("independent.sql") && e.changes>0));
                assertFalse(result.getPlan().stream().anyMatch(e->e.path.endsWith("query.xml") && e.changes>0));
                String code=stage.equals("resolve")?"REFERENCE_RESOLUTION_INTERNAL_FAILURE":"REFERENCE_INPUT_INTERNAL_FAILURE";
                assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals(code) &&
                        d.group.matches(code+"-[0-9a-f]{64}") && d.stage.equals("REFERENCE_RESOLUTION")));
            }
            assertEquals(0,session.convert(request(standalone).build()).exitCode());
        }
    }

    @Test public void ambiguousVendorKeysLeaveSqlTotalsUnknownWithoutHidingOtherFiles() throws Exception {
        Path root=files.getRoot().toPath();
        String key="<selectKey keyProperty='id' resultType='int'>SELECT 1</selectKey>";
        Path broken=write(root.resolve("key.xml"),"<mapper namespace='m'><insert id='save'>"+
                key+key+"INSERT INTO t VALUES (1)</insert></mapper>");
        Path independent=write(root.resolve("good.sql"),SQL);
        List<MigrationProgress> events=new ArrayList<>();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(broken,independent).progressListener(events::add).build());
            assertEquals(2,result.progress.completedFiles);
            assertEquals(1,result.progress.ready);
            assertEquals(-1,result.progress.totalSql);
            assertFalse(result.sqlCoverage.complete);
            assertTrue(result.sqlCoverage.conversionPercent<0);
            assertTrue(result.sqlCoverage.staticVerificationPercent<0);
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("SELECT_KEY_SELECTION_REQUIRED")));
            assertEquals(-1,events.get(events.size()-1).totalSql);
        }
    }

    @Test public void replayOfVanishedInputReportsAnUnavailableSnapshot() throws Exception {
        Path dir=files.newFolder("replay").toPath();
        write(dir.resolve("a.sql"),SQL);
        Path removed=write(dir.resolve("b.sql"),SQL);
        Path plan=files.newFile("plan.json").toPath();
        Thread caller=Thread.currentThread();
        AtomicBoolean inject=new AtomicBoolean(true);
        try (JsmSession session=Jsm.open()) {
            MigrationRequest initial=request(dir).limits(Limits.builder().threads(1).build()).build();
            try (java.io.OutputStream output=Files.newOutputStream(plan)) {
                session.convert(initial).writePlan(output);
            }
            MigrationRequest replay=request(dir).limits(Limits.builder().threads(1).build())
                    .cancelled(()->{
                        if (Thread.currentThread()!=caller && inject.compareAndSet(true,false)) {
                            try { Files.delete(removed); }
                            catch (java.io.IOException failure) { throw new AssertionError(failure); }
                        }
                        return false;
                    }).build();
            VerificationResult result=session.verify(new VerifyRequest(plan,replay));
            assertFalse(inject.get());
            assertEquals(5,result.exitCode());
            assertEquals("PLAN_INPUT_UNAVAILABLE",result.reason);
            assertFalse(result.staticVerified);
        }
    }

    @Test public void lateBinaryNulCannotEnterSqlOrHideUtf16Siblings() throws Exception {
        Path dir=files.newFolder("binary-boundary").toPath();
        String mixed="/*"+String.join("",Collections.nCopies(8300,"a"))+"*/\r\n"+SQL+";\n\0"+SQL;
        write(dir.resolve("late.bin"),mixed);
        Path declared=write(dir.resolve("broken.SqL"),mixed);
        Path utf16=dir.resolve("clean.SQL");
        Files.write(utf16,SQL.getBytes(StandardCharsets.UTF_16));
        write(dir.resolve("ok.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(dir).build());
            assertNotEquals(0,result.exitCode());
            assertEquals(1,result.sqlCoverage.excludedFiles);
            assertEquals(2,result.progress.ready);
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("ENCODING_NUL_CHARACTER")
                    && d.line==3 && d.column==1));
            assertArrayEquals(mixed.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(declared));
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_16),Files.readAllBytes(utf16));
        }
    }

    @Test public void replacedAncestorInvalidatesOnlyItsOwnInventory() throws Exception {
        Path dir=files.newFolder("snapshot").toPath();
        Path old=Files.createDirectory(dir.resolve("old"));
        Path nested=Files.createDirectory(old.resolve("nested"));
        write(nested.resolve("a.sql"),SQL);
        write(dir.resolve("b.sql"),SQL);
        AtomicBoolean inject=new AtomicBoolean(true);
        Thread caller=Thread.currentThread();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(dir).limits(Limits.builder().threads(1).build())
                    .cancelled(()->{
                        if (Thread.currentThread()!=caller && inject.compareAndSet(true,false)) {
                            try {
                                Path moved=Files.move(old,dir.resolve("moved"));
                                Files.createDirectory(old);
                                Files.move(moved.resolve("nested"),nested);
                            } catch (java.io.IOException failure) { throw new AssertionError(failure); }
                        }
                        return false;
                    }).build());
            assertFalse(inject.get());
            assertEquals(5,result.exitCode());
            assertEquals(1,result.progress.ready);
            assertEquals(1,result.progress.failed);
            assertEquals(2,result.progress.completedFiles);
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("SOURCE_CHANGED")));
        }
    }

    @Test public void vanishedInventoryEntryDoesNotHideIndependentFiles() throws Exception {
        Path dir=files.newFolder("inventory").toPath();
        write(dir.resolve("a.sql"),SQL);
        Path removed=write(dir.resolve("b.sql"),SQL);
        write(dir.resolve("c.sql"),SQL);
        AtomicBoolean inject=new AtomicBoolean(true);
        Thread caller=Thread.currentThread();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(dir).limits(Limits.builder().threads(1).build())
                    .cancelled(()->{
                        if (Thread.currentThread()!=caller && inject.compareAndSet(true,false)) {
                            try { Files.delete(removed); }
                            catch (java.io.IOException failure) { throw new AssertionError(failure); }
                        }
                        return false;
                    }).build());
            assertFalse(inject.get());
            assertEquals(5,result.exitCode());
            assertEquals(2,result.progress.ready);
            assertEquals(1,result.progress.failed);
            assertEquals(3,result.progress.completedFiles);
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("SOURCE_CHANGED")));
        }
    }

    @Test public void missingRootAndWorkerFailureKeepIndependentResults() throws Exception {
        Path base=files.getRoot().toPath();
        Path a=write(base.resolve("a.sql"),SQL),b=write(base.resolve("b.sql"),SQL),c=write(base.resolve("c.sql"),SQL);
        AtomicBoolean inject=new AtomicBoolean(true);
        List<MigrationProgress> events=new ArrayList<>();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(internalFault(request(a,b,c,base.resolve("missing"))
                    .limits(Limits.builder().threads(2).build()).progressListener(events::add),()->{
                        if (Thread.currentThread().getName().startsWith("pool-") && inject.getAndSet(false))
                            throw new IllegalStateException("private input must never appear");
                        return false;
                    }));
            assertEquals(5,result.exitCode());
            assertEquals(2,result.progress.ready);
            assertEquals(2,result.progress.failed);
            assertEquals(-1,result.progress.totalFiles);
            assertEquals(-1,result.progress.totalSql);
            assertTrue(events.stream().anyMatch(p->p.diagnosticCode.equals("WORKER_INTERNAL_FAILURE")));
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.group.matches("WORKER_INTERNAL_FAILURE-[0-9a-f]{64}")));
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("SOURCE_NOT_FOUND")));
            MigrationResult conflict=session.convert(request(a,b).referenceRoots(Collections.singletonList(a)).build());
            assertEquals(2,conflict.exitCode());
            assertEquals(1,conflict.progress.ready);
            assertTrue(conflict.getDiagnostics().stream().allMatch(d->d.code.equals("SOURCE_AUTHORITY_CONFLICT")));
        }
    }

    @Test public void heartbeatRunsWhileWorkerIsBusy() throws Exception {
        Path sql=write(files.getRoot().toPath().resolve("one.sql"),SQL);
        CountDownLatch heartbeat=new CountDownLatch(1);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(sql).cancelled(()->{
                if (Thread.currentThread().getName().startsWith("pool-")) try {
                    assertTrue(heartbeat.await(5,TimeUnit.SECONDS));
                } catch (InterruptedException ex) { Thread.currentThread().interrupt(); return true; }
                return false;
            }).progressListener(p->{
                if (p.elapsedMillis>=500 && p.currentFile.equals("one.sql") && p.completedFiles==0)
                    heartbeat.countDown();
            }).build());
            assertEquals(0,result.exitCode());
        }
    }

    @Test(timeout=8000) public void callbackFailureAndSameSessionReentryAreIsolatedFromSqlResults() throws Exception {
        Path sql=write(files.getRoot().toPath().resolve("one.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationRequest plain=request(sql).build();
            AtomicBoolean rejected=new AtomicBoolean();
            MigrationResult result=session.convert(request(sql).progress(n->{throw new IllegalStateException("private");})
                    .progressListener(p->{
                        assertEquals(6,session.dialects().size());
                        if (p.stage!=MigrationProgress.Stage.ANALYSIS) return;
                        try { session.convert(plain); }
                        catch (IllegalStateException expected) { rejected.set(true); }
                        catch (IOException wrong) { throw new AssertionError(wrong); }
                        throw new NullPointerException("private");
                    }).build());
            assertTrue(rejected.get());
            assertEquals(1,result.progress.ready);
            assertEquals(0,result.progress.failed);
            assertEquals(5,result.exitCode());
            assertEquals(2,result.getDiagnostics().stream().filter(d->d.stage.equals("PROGRESS_DELIVERY")).count());
            assertEquals(0,session.convert(plain).exitCode());
        }
    }

    @Test(timeout=8000) public void fatalProgressErrorReachesCallerWithoutUncaughtConsoleDelivery() throws Exception {
        Path sql=write(files.getRoot().toPath().resolve("one.sql"),SQL);
        AtomicBoolean leaked=new AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<Thread> worker=new java.util.concurrent.atomic.AtomicReference<>();
        AssertionError failure=new AssertionError("private callback detail");
        try (JsmSession session=Jsm.open()) {
            MigrationRequest input=request(sql).progressListener(event->{
                Thread current=Thread.currentThread();
                worker.set(current);
                current.setUncaughtExceptionHandler((thread,error)->leaked.set(true));
                throw failure;
            }).build();
            assertSame(failure,assertThrows(AssertionError.class,()->session.convert(input)));
            worker.get().join(2000);
            assertFalse(worker.get().isAlive());
            assertFalse(leaked.get());
        }
    }

    @Test(timeout=8000) public void interruptedSubscriberCannotSilenceTheOtherChannel() throws Exception {
        Path sql=write(files.getRoot().toPath().resolve("one.sql"),SQL);
        AtomicInteger filesDone=new AtomicInteger();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(sql).progress(filesDone::set)
                    .progressListener(event->Thread.currentThread().interrupt()).build());
            assertEquals(1,filesDone.get());
            assertEquals(1,result.progress.ready);
            assertEquals(5,result.exitCode());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("PROGRESS_LISTENER_FAILED")));
            assertFalse(Thread.currentThread().isInterrupted());
        }
    }

    @Test(timeout=8000) public void slowListenerDoesNotHoldAnalysisAndGetsBoundedShutdown() throws Exception {
        CountDownLatch pause=new CountDownLatch(1);
        Path sql=write(files.getRoot().toPath().resolve("one.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(sql).progressListener(p->{
                try { pause.await(); } catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
            }).build());
            assertEquals(1,result.progress.ready);
            assertEquals(5,result.exitCode());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("PROGRESS_LISTENER_TIMEOUT")));
        } finally { pause.countDown(); }
    }

    @Test public void referenceImpactSeparatesReadonlyCallersFromSharedInputs() throws Exception {
        Path base=files.getRoot().toPath();
        Path java=write(base.resolve("app/Read.src"),"class Read { void load(org.apache.ibatis.session.SqlSession db){ db.selectOne(\"billing.find\"); } }");
        Path mapper=write(base.resolve("sql/B.xml"),"<mapper namespace='billing'><select id='find'>"+
                "SELECT CAST(<include refid='shared.field'/> AS INT) AS [OrderId]</select></mapper>");
        Path shared=write(base.resolve("shared/B.xml"),"<mapper namespace='shared'><sql id='field'>7</sql></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(mapper).referenceRoots(Arrays.asList(shared,java)).build());
            assertEquals(new HashSet<>(Arrays.asList("REFERENCE_CALLER_AFFECTED","REFERENCE_TARGET_USED_BY_CHANGE")),
                    new HashSet<>(result.getReferenceImpacts().values()));
            assertTrue(result.getPlan().stream().anyMatch(e->e.changes>0));
            assertTrue(result.getPlan().stream().filter(e->e.path.startsWith("ref-")).allMatch(e->e.changes==0));
        }
    }

    @Test public void callerAndIncludeLocateDeclarationsAcrossRootsAndBlockDuplicateIds() throws Exception {
        Path base=files.getRoot().toPath();
        Path java=write(base.resolve("app/Read.src"),"class Read { void load(org.apache.ibatis.session.SqlSession db){ db.selectOne(\"billing.find\"); } }");
        Path mapper=write(base.resolve("sql/B.xml"),"<mapper namespace='billing'><select id='find'>SELECT <include refid='shared.field'/></select></mapper>");
        Path shared=write(base.resolve("shared/B.xml"),"<mapper namespace='shared'><sql id='field'>1 AS value</sql></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(java,mapper).referenceRoots(Collections.singletonList(shared)).build());
            assertEquals(2,result.getReferences().size());
            assertTrue(result.getReferences().stream().allMatch(r->r.status.equals("DECLARATION_MATCH") && r.line==1));
            assertTrue(result.getReferences().stream().anyMatch(r->r.kind.equals("INCLUDE") && r.targetPath.startsWith("ref-")));
            Path copy=write(base.resolve("another/B.xml"),"<mapper namespace='billing'><select id='find'>"+SQL+"</select></mapper>");
            MigrationResult ambiguous=session.convert(request(java,mapper,copy).referenceRoots(Collections.singletonList(shared)).build());
            assertTrue(ambiguous.getReferences().stream().anyMatch(r->r.kind.equals("CALL") && r.candidates==2));
            assertTrue(ambiguous.getPlan().stream().noneMatch(e->e.changes>0));
        }
    }

    @Test public void readonlyInputsRemainVisibleThroughIntermediateWorkFragments() throws Exception {
        Path dir=files.getRoot().toPath();
        Path consumer=write(dir.resolve("A.xml"),"<mapper namespace='api'><select id='query'>SELECT "+
                "<include refid='work.expr'/> AS [Result]</select></mapper>");
        Path work=write(dir.resolve("B.xml"),"<mapper namespace='work'><sql id='expr'>"+
                "<include refid='shared.value'/></sql></mapper>");
        Path defs=write(dir.resolve("C.xml"),"<mapper namespace='shared'><sql id='value'>CAST(7 AS INT)</sql></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(consumer,work).referenceRoots(Collections.singletonList(defs)).build());
            assertEquals(0,result.exitCode());
            assertTrue(result.getReferenceImpacts().containsValue("REFERENCE_TARGET_USED_BY_CHANGE"));
        }
    }

    @Test public void repeatedRemoteFragmentsRetainEveryProjectionAndOwner() throws Exception {
        Path dir=files.getRoot().toPath();
        String include="<include refid='shared.expr'/>";
        Path consumer=write(dir.resolve("app/A.xml"),"<mapper namespace='api'><select id='query'>SELECT "+
                include+" AS [First], "+include+" AS [Second], "+include+" AS [Third]</select></mapper>");
        String shared="<mapper namespace='shared'><sql id='value'>CAST(7 AS INT)</sql>"+
                "<sql id='expr'><include refid='value'/></sql></mapper>";
        Path defs=write(dir.resolve("other/B.xml"),shared);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(consumer).referenceRoots(Collections.singletonList(defs)).build());
            assertEquals(0,result.exitCode());
            assertTrue(result.getPlan().stream().anyMatch(e->e.queryId.equals("query") && e.changes==3));
            assertArrayEquals(shared.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(defs));
        }
    }

    @Test public void writableFragmentsCollectOneVotePerConsumerAndPatchTheOwnerOnly() throws Exception {
        Path dir=files.getRoot().toPath();
        String source="<mapper namespace='shared'>\r\n<!-- 원문 -->\r\n"+
                "<sql id='value'>CAST(7 AS INT) AS [Shared]</sql>"+
                "<sql id='outer'><include refid='value'/></sql></mapper>";
        Path owner=write(dir.resolve("shared.xml"),source);
        String xml="<mapper namespace='%s'><select id='get'>SELECT <include refid='shared.%s'/></select></mapper>";
        Path first=write(dir.resolve("a.xml"),String.format(xml,"a","outer"));
        Path last=write(dir.resolve("z.xml"),String.format(xml,"z","value"));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(first,owner,last).build());
            assertEquals(result.getDiagnostics().stream().map(d->d.code).collect(java.util.stream.Collectors.joining(",")),
                    0,result.exitCode());
            assertEquals(1,result.getPlan().stream().mapToInt(e->e.changes).sum());
            MigrationResult.Entry item=result.getPlan().stream().filter(e->e.changes==1).findFirst().get();
            assertTrue(item.path.endsWith("shared.xml"));
            assertEquals("value",item.queryId);
            assertEquals(source.indexOf("[Shared]"),item.ranges.get(0).start);
            assertArrayEquals(source.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(owner));
            assertEquals(3,result.progress.completedFiles);
        }
    }

    @Test public void projectFragmentsParticipateInPlanningAndNeverBorrowConsumerOffsets() throws Exception {
        Path dir=files.getRoot().toPath();
        Path consumer=write(dir.resolve("app/A.xml"),"<mapper namespace='api'><select id='query'>SELECT <include refid='shared.expr'/> AS [Result]</select></mapper>");
        String shared="<mapper namespace='shared'><sql id='value'>CAST(7 AS INT)</sql><sql id='expr'><include refid='value'/></sql></mapper>";
        Path defs=write(dir.resolve("other/B.xml"),shared);
        Path independent=write(dir.resolve("i.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationRequest request=request(consumer,independent).referenceRoots(Collections.singletonList(defs)).build();
            MigrationResult result=session.convert(request);
            assertEquals(0,result.exitCode());
            assertEquals(2,result.progress.ready);
            assertEquals(2,result.progress.totalSql);
            assertEquals(3,result.progress.completedFiles);
            assertTrue(result.getPlan().stream().anyMatch(e->e.queryId.equals("query") && e.changes==1));
            write(defs,shared.replace("CAST(7 AS INT)","CAST(7 AS INT) AS [FromFragment]"));
            write(consumer,"<mapper namespace='api'><select id='query'>SELECT <include refid='shared.expr'/></select></mapper>");
            result=session.convert(request);
            assertEquals(3,result.exitCode());
            assertEquals(1,result.progress.ready);
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("SHARED_FRAGMENT_EDIT_REQUIRED")));
            assertTrue(result.getPlan().stream().filter(e->!e.path.endsWith("i.sql")).allMatch(e->e.changes==0));
        }
    }

    @Test public void rejectedProvidersDoNotOpenArchivesOrCancelLocalSelections() throws Exception {
        Path dir=files.getRoot().toPath();
        Path file=write(dir.resolve("local.sql"),SQL);
        Path foreign;
        try (FileSystem zip=FileSystems.newFileSystem(java.net.URI.create("jar:"+dir.resolve("foreign.zip").toUri()),
                Collections.singletonMap("create","true"))) {
            foreign=zip.getPath("/private-query.sql");
        }
        try (JsmSession session=Jsm.open()) {
            MigrationResult local=session.convert(request(file).build());
            MigrationResult result=session.convert(request(foreign,file).referenceRoots(Collections.singletonList(foreign)).build());
            assertEquals(1,result.progress.ready);
            assertNotEquals(0,result.exitCode());
            assertNotEquals(local.configurationHash,result.configurationHash);
            assertEquals(1,result.getPlan().stream().filter(entry->entry.path.endsWith("/local.sql")).count());
            assertEquals(2,result.getDiagnostics().size());
            for (Diagnostic issue:result.getDiagnostics()) {
                assertEquals("LOCAL_PATH_REQUIRED",issue.code);
                assertTrue(issue.path,issue.path.equals("<source-1>") || issue.path.equals("<reference-1>"));
            }
            assertNotEquals(0,session.convert(request(foreign).build()).exitCode());
            assertThrows(IllegalArgumentException.class,()->new io.utililabs.jsm.source.SourceScope(
                    Arrays.asList(file,foreign),Collections.emptyList()));
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(file));
        }
    }

    @Test public void explicitNetworkRootIsRejectedBeforeDiscovery() throws Exception {
        org.junit.Assume.assumeTrue(File.separatorChar=='\\');
        Path file=write(files.getRoot().toPath().resolve("local.sql"),SQL);
        Path remote=Paths.get("\\\\offline.invalid\\share\\never.sql");
        assertFalse(io.utililabs.jsm.source.FileInput.local(remote));
        assertEquals(Arrays.asList(remote,file),Configuration.paths(Arrays.asList(remote.toString(),file.toString()),false));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(remote,file).build());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("LOCAL_PATH_REQUIRED") &&
                    d.stage.equals("DISCOVERY") && d.category.equals("INPUT_DIAGNOSTIC")));
            assertEquals(1,result.progress.ready);
            assertNotEquals(0,result.exitCode());
        }
    }

    @Test public void referenceScopeProtectsPendingAndResolvedPathsWithoutCreatingThem() throws Exception {
        Path base=files.getRoot().toPath().toRealPath(),reserved=base.resolve("future/ref");
        Path run=base.resolve("future");
        assertTrue(io.utililabs.jsm.source.SourceScope.outputConflict(run,Collections.singletonList(base),
                Collections.singletonList(reserved),false));
        assertTrue(io.utililabs.jsm.source.SourceScope.outputConflict(run,Collections.singletonList(reserved),
                Collections.emptyList(),false));
        assertTrue(io.utililabs.jsm.source.SourceScope.outputConflict(run,Collections.singletonList(base),
                Collections.emptyList(),false,run.resolve("plan.json")));
        assertTrue(io.utililabs.jsm.source.SourceScope.outputConflict(run,Collections.singletonList(base),
                Collections.emptyList(),true));
        assertFalse(io.utililabs.jsm.source.SourceScope.outputConflict(run,Collections.singletonList(base),
                Collections.emptyList(),false));
        assertFalse(Files.exists(run));
        assertTrue(io.utililabs.jsm.source.SourceScope.inReferenceScope(reserved.resolve("report"),
                Collections.singletonList(reserved)));
        assertFalse(io.utililabs.jsm.source.SourceScope.inReferenceScope(base.resolve("future/ref2"),
                Collections.singletonList(reserved)));
        assertFalse(Files.exists(base.resolve("future")));
        Path physical=Files.createDirectory(base.resolve("ref"));
        Path alias=base.resolve("alias");
        try { Files.createSymbolicLink(alias,physical); }
        catch (UnsupportedOperationException | IOException denied) { org.junit.Assume.assumeNoException(denied); }
        assertTrue(io.utililabs.jsm.source.SourceScope.inReferenceScope(alias.resolve("missing/out"),
                Collections.singletonList(physical.resolve("missing"))));
        assertTrue(io.utililabs.jsm.source.SourceScope.outputConflict(alias.resolve("new"),Collections.singletonList(base),
                Collections.emptyList(),false,null,physical.resolve("new/schema.sql")));
        assertFalse(Files.exists(physical.resolve("new")));
        assertTrue(io.utililabs.jsm.source.SourceScope.inReferenceScope(physical.resolve("out"),
                Collections.singletonList(alias)));
        assertTrue(io.utililabs.jsm.source.SourceScope.inReferenceScope(physical.resolve("nested/out"),
                Collections.singletonList(alias.resolve("nested"))));
    }

    @Test public void linkOutsideExplicitFilesDoesNotRequireScanningItsParent() throws Exception {
        Path base=files.getRoot().toPath();
        org.junit.Assume.assumeTrue(base.getFileSystem().supportedFileAttributeViews().contains("unix"));
        Path input=write(base.resolve("input.sql"),SQL),other=write(base.resolve("other.sql"),SQL);
        Path outside=Files.createLink(base.resolve("outside.sql"),input);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(input,other).build());
            assertEquals(2,result.progress.completedFiles);
            assertEquals(1,result.progress.ready);
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("SOURCE_FILE_IDENTITY_CONFLICT")));
            assertFalse(result.getPlan().stream().anyMatch(e->e.path.endsWith("outside.sql")));
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(outside));
        }
    }

    @Test public void incompleteSchemaAndHardLinkProtectOnlyAffectedScope() throws Exception {
        Path base=files.getRoot().toPath(),a=write(base.resolve("a.sql"),SQL),b=write(base.resolve("b.sql"),SQL);
        Path link=Files.createLink(base.resolve("linked.sql"),a);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(a,b).referenceRoots(Collections.singletonList(link))
                    .sourceSchema(base.resolve("absent.ddl")).build());
            assertEquals(5,result.exitCode());
            assertEquals(2,result.progress.completedFiles);
            assertEquals(1,result.progress.ready);
            assertEquals(1,result.getPlan().stream().filter(e->e.changes>0).count());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("SOURCE_FILE_IDENTITY_CONFLICT")));
        }
    }

    @Test public void sharedSqlKeepsItsPhysicalBindAndLogicalCaller() throws Exception {
        Path base=files.getRoot().toPath();
        String java="import java.util.HashMap;\nimport java.text.SimpleDateFormat;\n"+
                "class Billing { void run(org.apache.ibatis.session.SqlSession session){\n"+
                "HashMap<String,Object> params=new HashMap<>();\n"+
                "String date=new SimpleDateFormat(\"YYYYMMddHHmmss\").format(new java.util.Date());\n"+
                "params.put(\"searchDate\",date);\nsession.selectOne(\"m.find\",params);\n} }";
        Path source=write(base.resolve("app/billing.src"),java);
        Path second=write(base.resolve("app/other.java"),java.replace("Billing","Other")
                .replace("m.find","m.other").replace("YYYYMMdd","yyyyMMdd"));
        Path mapper=write(base.resolve("sql/queries.xml"),"<mapper namespace='m'>"+
                "<select id='find'>SELECT id FROM dates <include refid='shared.filter'/></select>"+
                "<select id='other'>SELECT id FROM dates <include refid='shared.filter'/></select></mapper>");
        Path shared=write(base.resolve("sql/shared.xml"),"<mapper namespace='shared'>\r\n"+
                "<sql id='filter'>WHERE created &gt;= TO_DATE(\r\n  #{searchDate},'YYYYMMDDHH24MISS')</sql></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(source,second,mapper,shared).from("oracle").to("mysql").build());
            MigrationResult.Reference ref=result.getReferences().stream()
                    .filter(r->r.kind.equals("CALL") && r.targetId.equals("find")).findFirst().get();
            assertTrue(ref.targetPath.endsWith("queries.xml"));
            assertEquals(1,ref.parameterFlows.size());
            MigrationResult.ParameterFlow flow=ref.parameterFlows.get(0);
            assertTrue(flow.bindPath.endsWith("shared.xml"));
            assertEquals(3,flow.bindLine);
            assertEquals(3,flow.bindColumn);
            assertEquals(5,flow.producerLine);
            assertEquals("FORMAT_YEAR_BASIS_REVIEW",flow.reviewCode);
            MigrationResult.Reference other=result.getReferences().stream()
                    .filter(r->r.kind.equals("CALL") && r.targetId.equals("other")).findFirst().get();
            assertEquals(1,other.parameterFlows.size());
            MigrationResult.ParameterFlow calendar=other.parameterFlows.get(0);
            assertEquals(flow.bindPath,calendar.bindPath);
            assertEquals(flow.bindLine,calendar.bindLine);
            assertEquals("CALENDAR",calendar.producerYear);
            assertEquals("",calendar.reviewCode);
        }
    }

    @Test public void javaProducerAndMapperBindAreLinkedAtTheirOwnSourcePositions() throws Exception {
        Path base=files.getRoot().toPath();
        String java="import java.util.HashMap;\nimport java.text.SimpleDateFormat;\n"+
                "class Billing { void run(org.apache.ibatis.session.SqlSession session){\n"+
                "HashMap<String,Object> params=new HashMap<>();\n"+
                "String date=new SimpleDateFormat(\"YYYYMMddHHmmss\").format(new java.util.Date());\n"+
                "params.put(\"searchDate\",date);\nsession.selectOne(\"m.find\",params);\n} }";
        Path source=write(base.resolve("app/billing.src"),java);
        String xml="<mapper namespace='m'>\n<select id='find'>SELECT id FROM dates\n"+
                "WHERE created >= TO_DATE(#{searchDate},'YYYYMMDDHH24MISS')</select></mapper>";
        Path mapper=write(base.resolve("sql/queries.xml"),xml);
        try (JsmSession session=Jsm.open()) {
            MigrationRequest request=request(source,mapper).from("oracle").to("mysql").build();
            MigrationResult result=session.convert(request);
            MigrationResult.Reference ref=result.getReferences().get(0);
            assertEquals("DECLARATION_MATCH",ref.status);
            assertEquals(1,ref.parameterFlows.size());
            MigrationResult.ParameterFlow flow=ref.parameterFlows.get(0);
            assertEquals(5,flow.producerLine); assertEquals(3,flow.bindLine);
            assertEquals("WHERE created >= TO_DATE(".length()+1,flow.bindColumn);
            assertTrue(flow.steps.contains("WEEK_YEAR(4)")); assertTrue(flow.steps.contains("SECOND(2)"));
            assertEquals("WEEK",flow.producerYear); assertEquals("CALENDAR",flow.expectedYear);
            assertEquals("FORMAT_YEAR_BASIS_REVIEW",flow.reviewCode);
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals(flow.reviewCode) && d.path.equals(ref.path) && d.line==5));
            assertTrue(flow.steps.contains("MAP_PUT → MYBATIS_BIND → BIND → FORMATTED_DATA_ARGUMENT → TO_DATE"));
            assertEquals(3,result.exitCode());
            write(source,java.replace("YYYYMMddHHmmss","yyyyMMddHHmmss"));
            assertEquals("",session.convert(request).getReferences().get(0).parameterFlows.get(0).reviewCode);
            String iso=java.replace("new SimpleDateFormat(\"YYYYMMddHHmmss\").format(new java.util.Date())",
                    "java.time.format.DateTimeFormatter.ISO_WEEK_DATE.format(java.time.LocalDate.of(2025,1,1))");
            write(source,iso);
            MigrationResult.ParameterFlow week=session.convert(request).getReferences().get(0).parameterFlows.get(0);
            assertEquals("WEEK",week.producerYear);
            assertEquals("FORMAT_YEAR_BASIS_REVIEW",week.reviewCode);
            assertFalse(week.steps.contains("2025"));
            write(source,iso.replace("ISO_WEEK_DATE","ISO_ORDINAL_DATE"));
            assertEquals("CALENDAR",session.convert(request).getReferences().get(0).parameterFlows.get(0).producerYear);
            write(source,java.replace("params.put(","if(System.currentTimeMillis()>0) params.put("));
            assertTrue(session.convert(request).getReferences().get(0).parameterFlows.isEmpty());
            write(source,java.replace("session.selectOne","params.put(\"searchDate\",\"private-payload\");\nsession.selectOne"));
            String redacted=session.convert(request).getReferences().get(0).parameterFlows.get(0).steps;
            assertTrue(redacted.startsWith("JAVA_STRING_LITERAL")); assertFalse(redacted.contains("private"));
        }
    }

    @Test public void temporalReceiverFollowsFormatterBranchesWithoutSharingCallerEvidence() throws Exception {
        Path root=files.getRoot().toPath();
        String java="import java.time.format.DateTimeFormatter; import java.util.HashMap; "+
                "class Mixed { void query(org.apache.ibatis.session.SqlSession db,boolean flag,boolean present,java.time.LocalDate date){"+
                "DateTimeFormatter f=flag?DateTimeFormatter.ofPattern(\"YYYYMMdd\",java.util.Locale.US):"+
                "DateTimeFormatter.ofPattern(\"uuuuMMdd\");"+
                "String key=present?date.format(f.withLocale(java.util.Locale.ROOT)).trim():null;"+
                "HashMap<String,Object> p=new HashMap<>(); p.put(\"day\",key); db.selectOne(\"m.one\",p); }}";
        Path mixed=write(root.resolve("Mixed.java"),java);
        Path fixed=write(root.resolve("Fixed.java"),java.replace("Mixed","Fixed").replace("YYYY","uuuu"));
        Path xml=write(root.resolve("one.xml"),"<mapper namespace='m'><select id='one'>SELECT id FROM dates "+
                "WHERE created >= TO_DATE(#{day},'YYYYMMDD')</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(mixed,fixed,xml).from("oracle").to("mysql").build());
            assertEquals(2,result.getReferences().size());
            for (MigrationResult.Reference ref:result.getReferences()) {
                assertEquals(1,ref.parameterFlows.size());
                MigrationResult.ParameterFlow flow=ref.parameterFlows.get(0);
                boolean conflict=ref.path.endsWith("Mixed.java");
                assertTrue(flow.steps.contains("JAVA_TRIM"));
                assertEquals(conflict?"MIXED":"CALENDAR",flow.producerYear);
                assertEquals(conflict?"FORMAT_YEAR_BASIS_REVIEW":"",flow.reviewCode);
                assertFalse(flow.steps.contains("uuuuMMdd"));
            }
        }
    }

    @Test public void sharedFormatterBranchesStayWithTheirMapperCaller() throws Exception {
        Path root=files.getRoot().toPath();
        String source="import java.time.format.DateTimeFormatter; import java.util.HashMap; "+
                "class Billing { void query(org.apache.ibatis.session.SqlSession db,boolean flag,java.time.LocalDate date){"+
                "String year; if(flag) year=\"YYYY\"; else year=\"uuuu\"; "+
                "DateTimeFormatter f=DateTimeFormatter.ofPattern(year+\"MMdd\");"+
                "String key=f.format(date); String other=f.format(date);"+
                "HashMap<String,Object> p=new HashMap<>(); p.put(\"whenKey\",flag?key:other); db.selectOne(\"m.one\",p); }}";
        Path first=write(root.resolve("Billing.java"),source);
        Path second=write(root.resolve("Safe.java"),source.replace("Billing","Safe").replace("YYYY","uuuu"));
        Path xml=write(root.resolve("one.xml"),"<mapper namespace='m'><select id='one'>SELECT id FROM dates "+
                "WHERE created >= TO_DATE(#{whenKey},'YYYYMMDD')</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(first,second,xml).from("oracle").to("mysql").build());
            assertEquals(2,result.getReferences().size());
            for (MigrationResult.Reference ref:result.getReferences()) {
                assertEquals(1,ref.parameterFlows.size());
                MigrationResult.ParameterFlow flow=ref.parameterFlows.get(0);
                boolean mixed=ref.path.endsWith("Billing.java");
                assertEquals(mixed?"MIXED":"CALENDAR",flow.producerYear);
                assertEquals(mixed?"FORMAT_YEAR_BASIS_REVIEW":"",flow.reviewCode);
                assertFalse(flow.steps.contains("uuuu"));
                assertTrue(flow.steps.contains("PROLEPTIC_YEAR"));
            }
        }
    }

    @Test public void immutableMapFactoriesRetainCallerTypesAndRejectShadowedNames() throws Exception {
        Path root=files.getRoot().toPath();
        String template="import java.util.Map; import java.util.Collections; class Billing { "+
                "void query(org.apache.ibatis.session.SqlSession db){ Map<String,Object> p=FACTORY; "+
                "db.selectOne(\"m.one\",p); db.selectOne(\"m.one\",p); }}";
        Path xml=write(root.resolve("one.xml"),"<mapper namespace='m'><select id='one'>SELECT CAST("+
                "#{id,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT) AS [Value]</select></mapper>");
        Path source=root.resolve("Billing.java");
        try (JsmSession session=Jsm.open()) {
            for (String factory:Arrays.asList("Map.of(\"id\",1L)","Collections.singletonMap(\"id\",1L)",
                    "Map.copyOf(Collections.singletonMap(\"id\",1L))",
                    "Collections.unmodifiableMap(Map.of(\"id\",1L))",
                    "Map.ofEntries(Map.entry(\"k\",42),Map.entry(\"id\",1L))")) {
                write(source,template.replace("FACTORY",factory));
                MigrationResult result=session.convert(request(source,xml).build());
                assertEquals(2,result.getReferences().size());
                for (MigrationResult.Reference ref:result.getReferences()) {
                    assertEquals(1,ref.parameterFlows.size());
                    MigrationResult.ParameterFlow flow=ref.parameterFlows.get(0);
                    assertTrue(flow.steps.contains("MAP_FACTORY"));
                    assertEquals("LONG",flow.producerType);
                    assertEquals("BIND_HANDLER_TYPE_CONFLICT",flow.reviewCode);
                }
            }
            String nullable="Collections.singletonMap(\"id\",null)";
            write(source,template.replace("FACTORY","Map.copyOf("+nullable+")"));
            assertTrue(session.convert(request(source,xml).build()).getReferences().stream()
                    .allMatch(ref->ref.parameterFlows.isEmpty()));
            for (String invalid:Arrays.asList(template.replace("FACTORY","Map.of(\"id\",1,\"id\",2L)"),
                    template.replace("FACTORY","Map.of(\"id\",1L)").replace("db){","db, Object Map){"))) {
                write(source,invalid);
                MigrationResult result=session.convert(request(source,xml).build());
                assertEquals(2,result.getReferences().size());
                assertTrue(result.getReferences().stream().allMatch(ref->ref.parameterFlows.isEmpty()));
            }
        }
    }

    @Test public void untypedNullBranchesWaitForTheMapperHandler() throws Exception {
        Path root=files.getRoot().toPath();
        String java="import java.util.HashMap; class Billing { void query(org.apache.ibatis.session.SqlSession db,boolean flag){"+
                "HashMap<String,Object> p=new HashMap<>(); p.put(\"id\",EXPR); db.selectOne(\"m.one\",p); }}";
        Path xml=write(root.resolve("one.xml"),"<mapper namespace='m'><select id='one'>SELECT CAST("+
                "#{id,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT) AS [Value]</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            for (String value:Arrays.asList("null","(null)","flag ? null : (null)","flag ? (flag ? null : null) : null")) {
                Path caller=write(root.resolve("Billing.java"),java.replace("EXPR",value));
                MigrationResult result=session.convert(request(caller,xml).build());
                MigrationResult.ParameterFlow flow=result.getReferences().get(0).parameterFlows.get(0);
                assertEquals(value,"JAVA_NULL",flow.producerType);
                assertEquals("",flow.reviewCode);
            }
            for (String value:Arrays.asList("(java.time.LocalDate)null","day","flag ? day : null")) {
                Path typed=write(root.resolve("Billing.java"),java.replace("EXPR",value)
                        .replace("p.put","java.time.LocalDate day=null; p.put"));
                MigrationResult conflict=session.convert(request(typed,xml).build());
                assertTrue(value,conflict.getDiagnostics().stream().anyMatch(d->d.code.equals("BIND_HANDLER_TYPE_CONFLICT")));
            }
        }
    }

    @Test public void mapperInputUsesPromotedTypeAcrossCallers() throws Exception {
        Path root=files.getRoot().toPath();
        String source="import java.util.HashMap; class Billing { void query(org.apache.ibatis.session.SqlSession db,boolean flag){"+
                "HashMap<String,Object> p=new HashMap<>(); int id=flag?5:6; p.put(\"id\",id); db.selectOne(\"m.one\",p); }}";
        Path first=write(root.resolve("Billing.java"),source);
        Path other=write(root.resolve("Other.java"),source.replace("Billing","Other").replace("int id","long id"));
        Path xml=write(root.resolve("one.xml"),"<mapper namespace='m'><select id='one'>SELECT CAST("+
                "#{id,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT) AS [Value]</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(first,other,xml).build());
            assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("BIND_HANDLER_TYPE_CONFLICT")));
            assertFalse(result.getPlan().stream().anyMatch(e->e.changes>0));
        }
    }

    @Test public void projectInputTypeIsCheckedBeforePlanningTheMappedStatement() throws Exception {
        Path root=files.getRoot().toPath();
        String java="import java.util.HashMap; class Billing { void query(org.apache.ibatis.session.SqlSession db){\n"+
                "HashMap<String,Object> p=new HashMap<>();\np.put(\"id\",17L);\ndb.selectOne(\"m.one\",p); }}";
        Path app=write(root.resolve("app/caller.java"),java);
        String marker="#{id,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}";
        Path xml=write(root.resolve("query/one.xml"),"<mapper namespace='m'>\n<select id='one'>SELECT CAST("+
                marker+" AS INT) AS [Value]</select><select id='sibling'>SELECT CAST(5 AS INT) AS [Other]</select></mapper>");
        Path standalone=write(root.resolve("separate.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationRequest migration=request(app,xml,standalone).build();
            MigrationResult bad=session.convert(migration);
            assertEquals(3,bad.exitCode());
            assertEquals(2,bad.progress.ready);
            assertTrue(bad.getPlan().stream().anyMatch(e->e.queryId.equals("sibling") && e.status.equals("READY_STATIC") && e.changes==1));
            assertEquals(2,bad.getDiagnostics().stream().filter(d->d.code.equals("BIND_HANDLER_TYPE_CONFLICT")).count());
            assertTrue(bad.getPlan().stream().anyMatch(e->e.queryId.equals("one") && e.status.equals("REVIEW_REQUIRED") && e.changes==0));
            MigrationResult.ParameterFlow flow=bad.getReferences().get(0).parameterFlows.get(0);
            assertEquals("LONG",flow.producerType);
            assertEquals("INTEGER",flow.expectedType);
            assertEquals(3,flow.producerLine);
            write(app,java.replace("17L","17"));
            MigrationResult matched=session.convert(migration);
            assertEquals(0,matched.exitCode());
            assertEquals(3,matched.progress.ready);
            assertEquals("INTEGER",matched.getReferences().get(0).parameterFlows.get(0).producerType);
        }
    }

    @Test public void mutableDtoWritersRequireAnUnbrokenFieldCopyAcrossFiles() throws Exception {
        Path root=files.getRoot().toPath();
        String bean="package model; public class Args { private long raw; "+
                "public void setInput(long x){this.raw=x;} public long getId(){return raw;} }";
        Path dto=write(root.resolve("model/Args.java"),bean);
        String caller="import model.Args; class Caller { void run(org.apache.ibatis.session.SqlSession modern,"+
                "com.ibatis.sqlmap.client.SqlMapClient legacy) throws Exception {\n"+
                "Args a=new Args(); a.setInput(2);\na.setInput(3L); modern.selectOne(\"modern.find\",a);\n"+
                "Args b=new Args(); b.setInput(7L); legacy.queryForObject(\"legacy.find\",b); }}";
        Path app=write(root.resolve("app/Caller.java"),caller);
        Path modern=write(root.resolve("sql/m.xml"),"<mapper namespace='modern'><select id='find'>SELECT CAST("+
                "#{id,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT) AS [Result]</select></mapper>");
        Path legacy=write(root.resolve("sql/l.xml"),"<sqlMap namespace='legacy'><select id='find'>SELECT CAST("+
                "#id,javaType=java.lang.Long,jdbcType=BIGINT,handler=com.ibatis.sqlmap.engine.type.LongTypeHandler# AS BIGINT) AS [Result]</select></sqlMap>");
        try (JsmSession session=Jsm.open()) {
            MigrationRequest migration=request(app,modern,legacy).referenceRoots(Collections.singletonList(dto)).build();
            MigrationResult result=session.convert(migration);
            List<MigrationResult.ParameterFlow> flows=new ArrayList<>();
            for (MigrationResult.Reference ref:result.getReferences()) flows.addAll(ref.parameterFlows);
            assertEquals(2,flows.size());
            assertTrue(flows.stream().allMatch(f->f.producerType.equals("LONG") && f.steps.contains("DTO_SETTER")));
            assertTrue(flows.stream().anyMatch(f->f.producerLine==3 && f.reviewCode.equals("BIND_HANDLER_TYPE_CONFLICT")));
            assertTrue(flows.stream().anyMatch(f->f.producerLine==4 && f.reviewCode.isEmpty()));
            write(app,caller.replace("a.setInput(3L)","if(flag)a.setInput(3L)"));
            assertEquals(1,session.convert(migration).getReferences().stream().mapToInt(r->r.parameterFlows.size()).sum());
            for (String unsafe:Arrays.asList(bean.replace("raw=x","raw=x+1"),bean.replace("return raw","return raw+1"),
                    bean.replace("public long getId","public void setInput(int x){this.raw=x;} public long getId"))) {
                write(dto,unsafe);
                assertTrue(session.convert(migration).getReferences().stream().allMatch(ref->ref.parameterFlows.isEmpty()));
            }
        }
    }

    @Test public void declaredDtoTypeSpecializesOnlyItsOwnNullInput() throws Exception {
        Path root=files.getRoot().toPath();
        Path dto=write(root.resolve("model/Args.java"),"package model; public final class Args {"+
                "private final java.lang.Long raw; public Args(java.lang.Long value){ this.raw=value; } "+
                "public java.lang.Long getId(){return raw;} }");
        Path app=write(root.resolve("Caller.java"),"import model.Args; class Caller {"+
                "void run(org.apache.ibatis.session.SqlSession s){s.selectOne(\"m.find\",new Args(null));}}");
        Path mapper=write(root.resolve("args.xml"),"<mapper namespace='m'><select id='find'>SELECT CAST("+
                "#{id,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT) AS [X]</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(app,mapper).referenceRoots(Collections.singletonList(dto)).build());
            assertTrue(result.getReferences().stream().flatMap(link->link.parameterFlows.stream()).anyMatch(flow->
                    flow.producerType.equals("LONG") && flow.steps.contains("DECLARED_NULL") &&
                    flow.reviewCode.equals("BIND_HANDLER_TYPE_CONFLICT")));
            assertTrue(result.getPlan().stream().noneMatch(entry->entry.changes>0));
        }
    }

    @Test public void immutableDtoInputsResolveAcrossFilesAndMapperFrameworks() throws Exception {
        Path root=files.getRoot().toPath();
        String declaration="package model;\npublic final class Args {\n private final long raw;\n"+
                " public Args(long incoming){this.raw=incoming;}\n public long getId(){return raw;}\n}";
        Path dto=write(root.resolve("model/Args.java"),declaration);
        Path app=write(root.resolve("application/Caller.java"),"import model.Args;\n"+
                "class Caller { void run(org.apache.ibatis.session.SqlSession modern, com.ibatis.sqlmap.client.SqlMapClient legacy) throws Exception {\n"+
                "modern.selectOne(\"modern.find\",new Args(17));\nlegacy.queryForObject(\"legacy.find\",new Args(18));\n} }");
        Path modern=write(root.resolve("query/modern.xml"),"<mapper namespace='modern'><select id='find'>SELECT CAST("+
                "#{id,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT) AS [Result]</select></mapper>");
        Path legacy=write(root.resolve("query/legacy.xml"),"<sqlMap namespace='legacy'><select id='find'>SELECT CAST("+
                "#id,javaType=java.lang.Long,jdbcType=BIGINT,handler=com.ibatis.sqlmap.engine.type.LongTypeHandler# AS BIGINT) AS [Result]</select></sqlMap>");
        try (JsmSession session=Jsm.open()) {
            MigrationRequest migration=request(app,modern,legacy).referenceRoots(Collections.singletonList(dto)).build();
            MigrationResult result=session.convert(migration);
            assertEquals(3,result.exitCode());
            List<MigrationResult.ParameterFlow> flows=new ArrayList<>();
            for (MigrationResult.Reference link:result.getReferences()) flows.addAll(link.parameterFlows);
            assertEquals(2,flows.size());
            assertTrue(flows.stream().allMatch(flow->flow.producerType.equals("LONG") && flow.steps.contains("DTO_CONSTRUCTOR")));
            assertTrue(flows.stream().anyMatch(flow->flow.expectedType.equals("INTEGER") && flow.producerLine==3 &&
                    flow.reviewCode.equals("BIND_HANDLER_TYPE_CONFLICT")));
            assertTrue(flows.stream().anyMatch(flow->flow.expectedType.equals("LONG") && flow.producerLine==4 && flow.reviewCode.isEmpty()));
            assertTrue(result.getPlan().stream().anyMatch(entry->entry.path.endsWith("legacy.xml") && entry.changes==1));
            assertTrue(result.getPlan().stream().anyMatch(entry->entry.path.endsWith("modern.xml") && entry.changes==0));
            assertEquals(declaration,new String(Files.readAllBytes(dto),StandardCharsets.UTF_8));

            write(dto,declaration.replace("raw=incoming","raw=incoming+1"));
            MigrationResult opaque=session.convert(migration);
            assertTrue(opaque.getReferences().stream().allMatch(ref->ref.parameterFlows.isEmpty()));
        }
    }

    public interface RuntimeProxyParameters {
        int method(@org.apache.ibatis.annotations.Param("id") long id,@org.apache.ibatis.annotations.Param("label") String label);
    }

    @Test public void recordComponentsFollowCanonicalCopiesAndFrameworkAccessors() throws Exception {
        Path root=files.getRoot().toPath();
        String header="package model; public record Args(long id,String code) { ";
        Path dto=root.resolve("model/Args.java");
        Path caller=write(root.resolve("Calls.java"),"import model.Args; class Calls {void read(org.apache.ibatis.session.SqlSession db){ "+
                "db.selectOne(\"m.lookup\",new Args(3L,\" 001 \")); }}");
        Path xml=write(root.resolve("map.xml"),"<mapper namespace='m'><select id='lookup'>SELECT "+
                "#{code,jdbcType=VARCHAR,typeHandler=org.apache.ibatis.type.StringTypeHandler} AS [Code]</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            for (String body:new String[]{"public Args {code=code==null?null:code.trim();}",
                    "public Args(long id,String code){this.id=id;this.code=code!=null?code.trim():null;} public String code(){return this.code;}"}) {
                write(dto,header+body+"}");
                MigrationResult result=session.convert(request(caller,dto,xml).build());
                assertTrue(result.getReferences().stream().flatMap(ref->ref.parameterFlows.stream())
                        .anyMatch(flow->flow.steps.contains("NULL_SAFE_TRIM") && flow.steps.contains("DTO_CONSTRUCTOR")));
            }
            write(dto,header+"public String code(){return code.substring(1);}}");
            assertTrue(session.convert(request(caller,dto,xml).build()).getReferences().stream()
                    .flatMap(ref->ref.parameterFlows.stream()).anyMatch(flow->flow.steps.contains("SUBSTRING")));
            for (String body:new String[]{"public String code(){return code.substring((int)id);}",
                    "public Args {code=code+id;}","public Args(long id,String code){this.id=id;this.code=null;}"}) {
                write(dto,header+body+"}");
                assertTrue(body,session.convert(request(caller,dto,xml).build()).getReferences().stream()
                        .allMatch(ref->ref.parameterFlows.isEmpty()));
            }
        }
    }

    @Test public void dtoBranchesRequireOneDominatingWriteAndTheSameNullGuard() throws Exception {
        Path root=files.getRoot().toPath();
        String model="package model; public class Args { private String raw; "+
                "public String getCode(){if(null==raw) return null; return raw.trim();} "+
                "public void setCode(String x){if(x==null){this.raw=null;return;} this.raw=x.trim();} }";
        Path caller=write(root.resolve("Calls.java"),"import model.Args; class Calls {void read(org.apache.ibatis.session.SqlSession db){ "+
                "Args input=new Args(); input.setCode(\" 001 \"); db.selectOne(\"m.lookup\",input); }}");
        Path xml=write(root.resolve("map.xml"),"<mapper namespace='m'><select id='lookup'>SELECT "+
                "#{code,jdbcType=VARCHAR,typeHandler=org.apache.ibatis.type.StringTypeHandler} AS [Code]</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            int n=0;
            for (String source:Arrays.asList(model,model.replace("return;} this.raw","}else this.raw"),
                    model.replace("return;} this.raw","} this.raw"),model.replace("null==raw","null==other"))) {
                Path dto=write(root.resolve("case"+n+"/Args.java"),source);
                MigrationResult result=session.convert(request(caller,dto,xml).build());
                assertEquals(n<2,result.getReferences().stream().flatMap(ref->ref.parameterFlows.stream())
                        .anyMatch(flow->flow.steps.indexOf("NULL_SAFE_TRIM")>=0 &&
                                flow.steps.indexOf("NULL_SAFE_TRIM")!=flow.steps.lastIndexOf("NULL_SAFE_TRIM")));
                n++;
            }
        }
    }

    @Test public void dtoStringTransfersRequireTheGuardedArgument() throws Exception {
        Path root=files.getRoot().toPath();
        String model="package model; public class Args { private String raw; public String getCode(){return raw;} "+
                "public void setCode(String x){this.raw=x==null?null:x.trim();} }";
        Path dto=write(root.resolve("model/Args.java"),model);
        Path caller=write(root.resolve("Calls.java"),"import model.Args; class Calls {void read(org.apache.ibatis.session.SqlSession db){ "+
                "Args input=new Args(); input.setCode(\" 001 \"); db.selectOne(\"m.lookup\",input); }}");
        Path xml=write(root.resolve("map.xml"),"<mapper namespace='m'><select id='lookup'>SELECT "+
                "#{code,jdbcType=VARCHAR,typeHandler=org.apache.ibatis.type.StringTypeHandler} AS [Code]</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(caller,dto,xml).build());
            assertTrue(result.getReferences().stream().flatMap(ref->ref.parameterFlows.stream())
                    .anyMatch(flow->flow.steps.contains("NULL_SAFE_TRIM") && flow.steps.contains("DTO_SETTER")));
            Path local=write(root.resolve("local/Args.java"),model.replace("this.raw=x==null?null:x.trim();",
                    "final String cleaned=x==null?null:x.trim(); this.raw=cleaned;"));
            MigrationResult viaLocal=session.convert(request(caller,local,xml).build());
            assertTrue(viaLocal.getReferences().stream().flatMap(ref->ref.parameterFlows.stream())
                    .anyMatch(flow->flow.steps.contains("NULL_SAFE_TRIM") && flow.steps.contains("DTO_SETTER")));
            Path unrelated=write(root.resolve("other/Args.java"),model.replace("x==null","raw==null"));
            MigrationResult invalid=session.convert(request(caller,unrelated,xml).build());
            assertTrue(invalid.getReferences().stream().allMatch(ref->ref.parameterFlows.isEmpty()));
        }
    }

    @Test public void nestedRecordAccessorDefaultsOnlyTheMissingArm() throws Exception {
        Path root=files.getRoot().toPath();
        String record="package model; public record Args(String code) { "+
                "public String code(){return this.code==null?\"0000\":code.substring(1,3);} }";
        Path dto=write(root.resolve("model/Args.java"),record);
        Path mapper=write(root.resolve("m/Query.java"),"package m; import org.apache.ibatis.annotations.Param; "+
                "public interface Query { int find(@Param(\"filter\") model.Args input); }");
        String application="import m.Query; import model.Args; class Calls { "+
                "void run(org.apache.ibatis.session.SqlSession db){db.getMapper(Query.class).find(new Args(VALUE));}}";
        Path caller=root.resolve("Calls.java");
        String xml="<mapper namespace='m.Query'><select id='find'>SELECT CAST(TRIM(#{filter.code,"+
                "javaType=java.lang.String,jdbcType=VARCHAR,typeHandler=org.apache.ibatis.type.StringTypeHandler}) "+
                "AS VARCHAR(3)) AS [Code]</select></mapper>";
        Path query=write(root.resolve("query.xml"),xml);
        try (JsmSession session=Jsm.open()) {
            for (String value:Arrays.asList("null","\"012\"")) {
                write(caller,application.replace("VALUE",value));
                MigrationResult result=session.convert(request(caller,mapper,dto,query).build());
                boolean missing=value.equals("null");
                assertTrue(result.getReferences().stream().flatMap(ref->ref.parameterFlows.stream())
                        .anyMatch(flow->flow.steps.contains("MYBATIS_PARAM") && flow.steps.contains("GETTER") &&
                                flow.steps.contains("NULL_DEFAULT")==missing && flow.steps.contains("NULL_SAFE_SUBSTRING")!=missing));
                if (missing) assertTrue(result.getPlan().stream().noneMatch(entry->entry.changes>0));
            }
        }
    }

    @Test public void guardedDtoTransfersFollowJavaOrderAndRejectUnsafeSlices() throws Exception {
        Path root=files.getRoot().toPath();
        String model="package model; public class Args { private String raw; public String getCode(){return raw;} "+
                "public void setCode(String x){this.raw=x==null?null:x.trim().substring(0,2).repeat(2);} }";
        Path dto=write(root.resolve("model/Args.java"),model);
        Path caller=write(root.resolve("Calls.java"),"import model.Args; class Calls {void read(org.apache.ibatis.session.SqlSession db){ "+
                "Args input=new Args(); input.setCode(\" 001 \"); db.selectOne(\"m.lookup\",input); }}");
        Path xml=write(root.resolve("map.xml"),"<mapper namespace='m'><select id='lookup'>SELECT "+
                "#{code,jdbcType=VARCHAR,typeHandler=org.apache.ibatis.type.StringTypeHandler} AS [Code]</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(caller,dto,xml).build());
            assertTrue(result.getReferences().stream().flatMap(ref->ref.parameterFlows.stream())
                    .anyMatch(flow->flow.steps.contains("NULL_SAFE_SUBSTRING") && flow.steps.contains("NULL_SAFE_REPEAT")));
            Path affix=write(root.resolve("affix/Args.java"),model.replace("x.trim().substring(0,2).repeat(2)",
                    "(\"privatePrefix\"+x.trim()).concat(\"hiddenSuffix\")+\" \""));
            MigrationResult decorated=session.convert(request(caller,affix,xml).build());
            assertTrue(decorated.getReferences().stream().flatMap(ref->ref.parameterFlows.stream())
                    .anyMatch(flow->flow.steps.contains("NULL_SAFE_PREFIX") && flow.steps.contains("NULL_SAFE_CONCAT") &&
                            flow.steps.contains("NULL_SAFE_SUFFIX") && !flow.steps.contains("privatePrefix") &&
                            !flow.steps.contains("hiddenSuffix")));
            Path reader=write(root.resolve("read/Args.java"),model.replace("return raw;",
                    "return this.raw==null?null:this.raw.substring(1,4).concat(\"X\");"));
            MigrationResult read=session.convert(request(caller,reader,xml).build());
            assertTrue(read.getReferences().stream().flatMap(ref->ref.parameterFlows.stream())
                    .anyMatch(flow->flow.steps.contains("NULL_SAFE_REPEAT") && flow.steps.contains("GETTER") &&
                            flow.steps.lastIndexOf("NULL_SAFE_SUBSTRING")>flow.steps.indexOf("GETTER") &&
                            flow.steps.contains("NULL_SAFE_CONCAT")));
            Path tooShort=write(root.resolve("short/Args.java"),model.replace("return raw;",
                    "return raw.substring(1,5);"));
            MigrationResult rejected=session.convert(request(caller,tooShort,xml).build());
            assertTrue(rejected.getReferences().stream().flatMap(ref->ref.parameterFlows.stream())
                    .noneMatch(flow->flow.steps.contains("SUBSTRING")));
            Path unsafe=write(root.resolve("other/Args.java"),model.replace("0,2","0,4"));
            MigrationResult invalid=session.convert(request(caller,unsafe,xml).build());
            assertTrue(invalid.getReferences().stream().flatMap(ref->ref.parameterFlows.stream())
                    .noneMatch(flow->flow.steps.contains("NULL_SAFE_REPEAT")));
        }
    }

    @Test public void dtoOverloadsMapEachOrdinalThroughItsOwnConstructor() throws Exception {
        Path root=files.getRoot().toPath();
        Path dto=write(root.resolve("model/Args.java"),"package model; public final class Args { "+
                "private final long id; private final int n; "+
                "public Args(long id,int n){this.id=id;this.n=n;} "+
                "public Args(int n,long id){this.id=id;this.n=n;} public long getId(){return id;} }");
        Path caller=write(root.resolve("Caller.java"),"import model.Args; class Caller { void read(org.apache.ibatis.session.SqlSession db){\n"+
                "db.selectOne(\"m.ids\",new Args(1,\n2L));\ndb.selectOne(\"m.ids\",new Args(3L,\n4)); }}");
        Path xml=write(root.resolve("ids.xml"),"<mapper namespace='m'><select id='ids'>SELECT CAST("+
                "#{id,jdbcType=BIGINT,typeHandler=org.apache.ibatis.type.LongTypeHandler} AS BIGINT) AS [Result]</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(caller,dto,xml).build());
            List<Integer> lines=new ArrayList<>();
            for (MigrationResult.Reference ref:result.getReferences())
                for (MigrationResult.ParameterFlow flow:ref.parameterFlows) lines.add(flow.producerLine);
            Collections.sort(lines);
            assertEquals(Arrays.asList(3,4),lines);
        }
    }

    @Test public void proxyDtoPathsFollowDeclaredTypeAndRuntimeParameterNames() throws Exception {
        Path root=files.getRoot().toPath();
        Path dto=write(root.resolve("model/Args.java"),"package model; public record Args(long id) {}");
        Path method=root.resolve("m/Query.java"),xml=root.resolve("query.xml");
        Path caller=write(root.resolve("Calls.java"),"import m.Query; import model.Args; class Calls { "+
                "void run(org.apache.ibatis.session.SqlSession db){db.getMapper(Query.class).find(new Args(42));}}");
        String header="package m; import org.apache.ibatis.annotations.Param; public interface Query { int find(";
        String query="<mapper namespace='m.Query'><select id='find'>SELECT CAST(#{%s,jdbcType=BIGINT,"+
                "typeHandler=org.apache.ibatis.type.LongTypeHandler} AS BIGINT) AS [Result]</select></mapper>";
        try (JsmSession session=Jsm.open()) {
            for (String key:new String[]{"id","filter.id","param1.id"}) {
                String prefix=key.equals("id")?"":"@Param(\"filter\") ";
                write(xml,String.format(Locale.ROOT,query,key));
                write(method,header+prefix+"model.Args input); }");
                MigrationResult result=session.convert(request(caller,method,dto,xml).build());
                assertTrue(key,result.getReferences().stream().flatMap(ref->ref.parameterFlows.stream())
                        .anyMatch(flow->flow.producerType.equals("LONG") && flow.steps.contains("DTO_CONSTRUCTOR") &&
                                flow.steps.contains("MYBATIS_PARAM")));
                write(method,header+prefix+"other.Args input); }");
                assertTrue(session.convert(request(caller,method,dto,xml).build()).getReferences().stream()
                        .allMatch(ref->ref.parameterFlows.isEmpty()));
            }
        }
    }

    @Test public void inheritedMapperCallsUseChildSqlAndDeclaringParameterNames() throws Exception {
        Path root=files.getRoot().toPath();
        String base="package m; import org.apache.ibatis.annotations.Param; "+
                "public interface Base { int find(@Param(\"id\") int id); default int helper(){return 0;} }";
        Path parent=write(root.resolve("m/Base.java"),base);
        Path child=write(root.resolve("m/Child.java"),"package m; public interface Child extends Base { "+
                "default int find(long id){return 1;} }");
        Path caller=write(root.resolve("Calls.java"),"import m.Child; class Calls { void read(org.apache.ibatis.session.SqlSession db){ "+
                "Child proxy=db.getMapper(Child.class); proxy.find((short)3); proxy.find(4L); proxy.helper(); }}");
        String mapper="<mapper namespace='m.Base'><select id='find'>SELECT CAST("+
                "#{id,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT) AS [Result]</select></mapper>";
        Path fallback=write(root.resolve("base.xml"),mapper);
        Path override=write(root.resolve("child.xml"),mapper.replace("m.Base","m.Child"));
        try (JsmSession session=Jsm.open()) {
            for (boolean own:new boolean[]{true,false}) {
                Path[] inputs=own?new Path[]{caller,child,parent,fallback,override}:new Path[]{caller,child,parent,fallback};
                MigrationResult result=session.convert(request(inputs).build());
                assertEquals(1,result.getReferences().size());
                MigrationResult.Reference ref=result.getReferences().get(0);
                assertTrue(ref.targetPath.endsWith(own?"child.xml":"base.xml"));
                assertEquals(1,ref.parameterFlows.size());
                assertTrue(ref.parameterFlows.get(0).steps.contains("MYBATIS_PARAM"));
            }
            StringBuilder helpers=new StringBuilder();
            for (int i=0;i<512;i++) helpers.append("proxy.helper();");
            Path mixed=write(root.resolve("Mixed.java"),"import m.Child; class Mixed { void read(org.apache.ibatis.session.SqlSession db){ "+
                    "Child proxy=db.getMapper(Child.class); "+helpers+"proxy.find((short)7);"+helpers+"proxy.find((short)9); }}");
            MigrationResult linked=session.convert(request(mixed,child,parent,fallback).build());
            assertEquals(2,linked.getReferences().size());
            assertTrue(linked.getReferences().stream().allMatch(ref->ref.targetPath.endsWith("base.xml") && ref.parameterFlows.size()==1));
            Path cycle=write(root.resolve("other/Base.java"),base.replace("interface Base","interface Base extends Child"));
            for (Path resource:Arrays.asList(override,fallback)) {
                MigrationResult invalid=session.convert(request(caller,child,cycle,resource).build());
                assertTrue(invalid.getDiagnostics().stream().anyMatch(d->d.code.equals("REFERENCE_MAPPER_METHOD_REQUIRED")));
                assertTrue(invalid.getPlan().stream().anyMatch(entry->entry.queryId.equals("find") &&
                        entry.status.equals("REVIEW_REQUIRED") && entry.changes==0));
            }
        }
    }

    @Test public void nestedMapperConstructorsKeepOnlyTheirOwnPropertyPath() throws Exception {
        Path root=files.getRoot().toPath();
        Path key=write(root.resolve("m/Key.java"),"package m; public record Key(int id) {}");
        Path requestType=write(root.resolve("m/Envelope.java"),"package m; public final class Envelope { "+
                "private final Key key; public Envelope(Key key){this.key=key;} public Key getKey(){return key;} }");
        Path mapper=write(root.resolve("m/Lookup.java"),"package m; import org.apache.ibatis.annotations.Param; "+
                "public interface Lookup { int find(@Param(\"req\") Envelope request); }");
        Path caller=write(root.resolve("Calls.java"),"import m.Lookup; import m.Key; import m.Envelope; class Calls { "+
                "void run(org.apache.ibatis.session.SqlSession db){ Lookup f=db.getMapper(Lookup.class); "+
                "f.find(new Envelope(new Key(19))); }}");
        Path xml=write(root.resolve("lookup.xml"),"<mapper namespace='m.Lookup'><select id='find'>"+
                "SELECT CAST(#{req.key.id,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler} "+
                "AS INT) AS [Result]</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(caller,mapper,requestType,key,xml).build());
            assertEquals(1,result.getReferences().size());
            MigrationResult.Reference ref=result.getReferences().get(0);
            assertEquals(1,ref.parameterFlows.size());
            assertEquals("INTEGER",ref.parameterFlows.get(0).producerType);
            assertTrue(ref.parameterFlows.get(0).steps.contains("DTO_CONSTRUCTOR → GETTER → DTO_CONSTRUCTOR → GETTER"));
        }
    }

    @Test public void mapperNullAndDtoOverloadsKeepOnlySqlInvocations() throws Exception {
        Path root=files.getRoot().toPath();
        Path dto=write(root.resolve("model/Key.java"),"package model; public record Key(int id) {}");
        Path mapper=write(root.resolve("model/Lookup.java"),"package model; "+
                "import org.apache.ibatis.annotations.Param; public interface Lookup { "+
                "int read(@Param(\"id\") int id); default int read(String local){return 0;} "+
                "int load(Key key); default int load(String local){return 0;} }");
        Path caller=write(root.resolve("Calls.java"),"import model.Lookup; import model.Key; class Calls { "+
                "void run(org.apache.ibatis.session.SqlSession db){ Lookup f=db.getMapper(Lookup.class); "+
                "f.read(null); f.read(3); f.load(new Key(4)); f.load(\"skip\"); }}");
        String select="<select id='%s'>SELECT CAST(#{id,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT) AS [Result]</select>";
        Path xml=write(root.resolve("lookup.xml"),"<mapper namespace='model.Lookup'>"+
                String.format(select,"read")+String.format(select,"load")+"</mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(caller,mapper,dto,xml).build());
            assertEquals(2,result.getReferences().size());
            for (MigrationResult.Reference ref:result.getReferences()) assertEquals(1,ref.parameterFlows.size());
        }
    }

    @Test public void switchDefinitionsReachSeparateMapperRootsWithoutLosingTheDefault() throws Exception {
        Path root=files.getRoot().toPath();
        Path mapper=write(root.resolve("contract/model/Lookup.java"),"package model; public interface Lookup { "+
                "java.math.BigDecimal read(int value); }");
        String body="import model.Lookup; class Calls { void run(org.apache.ibatis.session.SqlSession db,int mode){"+
                "Lookup f=db.getMapper(Lookup.class); int n=999; switch(mode){case 0:n=7;break;}"+
                "switch(mode){case 1: f.read(n);break;default:return;} }}";
        Path caller=write(root.resolve("client/Calls.java"),body);
        Path xml=write(root.resolve("sql/lookup.xml"),"<mapper namespace='model.Lookup'><select id='read'>"+
                "SELECT CAST(#{value,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}"+
                " AS DECIMAL(3,0)) AS [Result]</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationRequest req=request(caller,mapper,xml).build();
            MigrationResult result=session.convert(req);
            assertEquals(1,result.getReferences().size());
            assertEquals(1,result.getReferences().get(0).parameterFlows.size());
            assertEquals(result.getDiagnostics().isEmpty()?"":result.getDiagnostics().get(0).code,1,result.progress.ready);
            write(caller,body.replace("999","1000"));
            assertEquals(0,session.convert(req).progress.ready);
        }
    }

    public interface ScalarLookup { int read(int value); }

    @Test public void singleScalarUsesTheBoundValueOnlyForDirectMapperInputs() throws Exception {
        String sql="SELECT CAST(#{external,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT) AS [Result]";
        org.apache.ibatis.session.Configuration config=new org.apache.ibatis.session.Configuration();
        Object argument=new org.apache.ibatis.reflection.ParamNameResolver(config,
                ScalarLookup.class.getMethod("read",int.class)).getNamedParams(new Object[]{37});
        org.apache.ibatis.mapping.SqlSource source=config.getDefaultScriptingLanguageInstance()
                .createSqlSource(config,sql,Integer.class);
        org.apache.ibatis.mapping.MappedStatement statement=new org.apache.ibatis.mapping.MappedStatement.Builder(
                config,"model.Lookup.read",source,org.apache.ibatis.mapping.SqlCommandType.SELECT).build();
        List<Object> calls=new ArrayList<>();
        Class<java.sql.PreparedStatement> api=java.sql.PreparedStatement.class;
        java.sql.PreparedStatement receiver=api.cast(java.lang.reflect.Proxy.newProxyInstance(api.getClassLoader(),
                new Class<?>[]{api},(proxy,method,args)->{
                    calls.add(method.getName());
                    Collections.addAll(calls,args);
                    return null;
                }));
        config.newParameterHandler(statement,argument,statement.getBoundSql(argument)).setParameters(receiver);
        assertEquals(Arrays.asList("setInt",1,37),calls);

        Path root=files.getRoot().toPath();
        Path mapper=write(root.resolve("model/Lookup.java"),"package model; public interface Lookup { "+
                "int read(int value); int pair(int value,int another); }");
        Path caller=write(root.resolve("Calls.java"),"import model.Lookup; class Calls { "+
                "void run(org.apache.ibatis.session.SqlSession db){ Lookup f=db.getMapper(Lookup.class); "+
                "f.read(37); f.pair(1,2); }}");
        Path xml=write(root.resolve("lookup.xml"),"<mapper namespace='model.Lookup'><select id='read'>"+sql+
                "</select><select id='pair'>"+sql+"</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(caller,mapper,xml).build());
            assertEquals(2,result.getReferences().size());
            int count=0;
            for (MigrationResult.Reference ref:result.getReferences()) {
                count+=ref.parameterFlows.size();
                assertEquals(ref.queryId.startsWith("read@")?1:0,ref.parameterFlows.size());
                if (!ref.parameterFlows.isEmpty()) assertEquals("INTEGER",ref.parameterFlows.get(0).producerType);
            }
            assertEquals(1,count);
        }
    }

    public interface MixedLookup {
        int read(int first,org.apache.ibatis.session.RowBounds page,
                @org.apache.ibatis.annotations.Param("last") String second);
    }

    @Test public void mixedGenericNamesSkipSpecialArgumentsAndProtectNameCollisions() throws Exception {
        for (boolean actual:new boolean[]{false,true}) {
            org.apache.ibatis.session.Configuration config=new org.apache.ibatis.session.Configuration();
            config.setUseActualParamName(actual);
            Map<?,?> args=(Map<?,?>)new org.apache.ibatis.reflection.ParamNameResolver(config,
                    MixedLookup.class.getMethod("read",int.class,org.apache.ibatis.session.RowBounds.class,String.class))
                    .getNamedParams(new Object[]{12,org.apache.ibatis.session.RowBounds.DEFAULT,"s"});
            assertEquals(12,args.get("param1"));
            assertEquals("s",args.get("param2"));
            assertEquals("s",args.get("last"));
        }
        Path root=files.getRoot().toPath();
        Path mapper=write(root.resolve("model/MixedLookup.java"),"package model; import org.apache.ibatis.annotations.Param; "+
                "import org.apache.ibatis.session.RowBounds; public interface MixedLookup { "+
                "int read(int first,RowBounds page,@Param(\"last\") String second); "+
                "int unsafe(int first,int param1); }");
        Path caller=write(root.resolve("Calls.java"),"import model.MixedLookup; class Calls { "+
                "void run(org.apache.ibatis.session.SqlSession db){ MixedLookup f=db.getMapper(MixedLookup.class); "+
                "f.read(12,null,\"s\"); f.unsafe(1,2); }}");
        String sql="SELECT CAST(#{param1,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT) AS [Result]";
        Path xml=write(root.resolve("lookup.xml"),"<mapper namespace='model.MixedLookup'><select id='read'>"+sql+
                "</select><select id='unsafe'>"+sql+"</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(caller,mapper,xml).build());
            assertEquals(2,result.getReferences().size());
            for (MigrationResult.Reference ref:result.getReferences())
                assertEquals(ref.queryId.startsWith("read@")?1:0,ref.parameterFlows.size());
        }
    }

    @Test public void primitiveDispatchPreservesIndependentMapperOrdinals() throws Exception {
        Path root=files.getRoot().toPath();
        Path mapper=write(root.resolve("model/Fees.java"),"package model; public interface Fees { "+
                "int read(boolean active, int id); default int read(Boolean active,int id){return 0;} "+
                "int rate(double amount,int id); default int rate(Number amount,int id){return 0;} "+
                "int find(int code,int id); default int find(short code,int id){return 0;} }");
        String query="<select id='%s'>SELECT CAST(#{param2,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}"+
                " AS INT) AS [Result]</select>";
        Path xml=write(root.resolve("fees.xml"),"<mapper namespace='model.Fees'>"+
                String.format(query,"read")+String.format(query,"rate")+String.format(query,"find")+"</mapper>");
        Path caller=write(root.resolve("Calls.java"),"import model.Fees; class Calls { "+
                "void read(org.apache.ibatis.session.SqlSession db,Boolean active,Float amount,Character code) { "+
                "Fees f=db.getMapper(Fees.class); f.read(true,1); f.read(active,2); "+
                "f.rate(2.5f,3); f.rate(amount,4); f.find(code,5); f.find((short)1,6); }}");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(caller,mapper,xml).build());
            assertEquals(3,result.getReferences().size());
            for (MigrationResult.Reference ref:result.getReferences()) {
                assertEquals(1,ref.parameterFlows.size());
                assertEquals("INTEGER",ref.parameterFlows.get(0).producerType);
            }
        }
    }

    @Test public void referenceWideningPrecedesUnboxingAndPreservesNullSpecificity() throws Exception {
        Path root=files.getRoot().toPath();
        Path mapper=write(root.resolve("model/Fees.java"),"package model; import org.apache.ibatis.annotations.Param; "+
                "public interface Fees { int lookup(@Param(\"id\") int id); "+
                "default int lookup(Number id){return 1;} default int lookup(Object id){return 2;} "+
                "int charge(@Param(\"id\") Integer id); default int charge(java.lang.Number id){return 1;} "+
                "default int charge(Object id){return 2;} }");
        String query="<select id='%s'>SELECT CAST(#{id,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}"+
                " AS INT) AS [Result]</select>";
        Path xml=write(root.resolve("fees.xml"),"<mapper namespace='model.Fees'>"+
                String.format(query,"lookup")+String.format(query,"charge")+"</mapper>");
        Path caller=write(root.resolve("Calls.java"),"import model.Fees; class Calls { "+
                "void read(org.apache.ibatis.session.SqlSession db, Integer boxed) { Fees f=db.getMapper(Fees.class); "+
                "f.lookup(boxed); f.lookup(2); f.charge(3); f.charge(null); }}");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(caller,mapper,xml).build());
            assertEquals(3,result.getReferences().size());
            for (MigrationResult.Reference ref:result.getReferences()) assertEquals(1,ref.parameterFlows.size());
        }
    }

    @Test public void inferredConditionalWidthsSelectOnlyTheCorrectMapperMethod() throws Exception {
        Path root=files.getRoot().toPath();
        Path mapper=write(root.resolve("model/Bills.java"),"package model; import org.apache.ibatis.annotations.Param; "+
                "public interface Bills { default int fetch(byte id){return 0;} "+
                "int fetch(@Param(\"id\") int id); default int fetch(short id){return 1;} }");
        Path xml=write(root.resolve("bills.xml"),"<mapper namespace='model.Bills'><select id='fetch'>SELECT CAST("+
                "#{id,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT) AS [Result]</select></mapper>");
        Path caller=write(root.resolve("Calls.java"),"import model.Bills; class Calls { "+
                "void read(org.apache.ibatis.session.SqlSession db,boolean flag) { Bills bills=db.getMapper(Bills.class); "+
                "var narrow=flag?(byte)1:127; var wide=flag?(byte)1:128; bills.fetch(narrow); bills.fetch(wide); "+
                "bills.fetch(flag?(byte)1:(short)2); bills.fetch(flag?32768:(short)2); }}");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(caller,mapper,xml).build());
            assertEquals(2,result.getReferences().size());
            for (MigrationResult.Reference ref:result.getReferences()) {
                assertEquals(1,ref.parameterFlows.size());
                assertEquals("INTEGER",ref.parameterFlows.get(0).producerType);
            }
        }
    }

    @Test public void mapperInvocationPhasesDoNotBorrowAnotherOverloadsBindings() throws Exception {
        Path root=files.getRoot().toPath();
        Path mapper=write(root.resolve("model/Fees.java"),"package model; import org.apache.ibatis.annotations.Param; "+
                "public interface Fees { default int byId(Integer id){return 0;} int byId(@Param(\"id\") long id); "+
                "int boxed(@Param(\"id\") Integer id); default int boxed(String key){return 0;} "+
                "int widened(@Param(\"id\") int id); default int widened(long id){return 0;} }");
        String query="<select id='%s'>SELECT CAST(#{id,jdbcType=%s,typeHandler=org.apache.ibatis.type.%sTypeHandler}"+
                " AS %s) AS [Result]</select>";
        Path xml=write(root.resolve("fees.xml"),"<mapper namespace='model.Fees'>"+
                String.format(query,"byId","BIGINT","Long","BIGINT")+
                String.format(query,"boxed","INTEGER","Integer","INT")+
                String.format(query,"widened","INTEGER","Integer","INT")+"</mapper>");
        Path caller=write(root.resolve("Calls.java"),"import model.Fees; class Calls { "+
                "void read(org.apache.ibatis.session.SqlSession db, Short small) { Fees f=db.getMapper(Fees.class); "+
                "f.byId(-7); f.boxed(2+3); f.widened(small); f.boxed(\"local\"); }}");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(caller,mapper,xml).build());
            assertEquals(3,result.getReferences().size());
            for (MigrationResult.Reference reference:result.getReferences())
                assertEquals(1,reference.parameterFlows.size());
        }
    }

    @Test public void inferredMapperArgumentsKeepPrimitiveAndBoxedDispatchSeparate() throws Exception {
        Path root=files.getRoot().toPath();
        Path mapper=write(root.resolve("model/Bills.java"),"package model; import org.apache.ibatis.annotations.Param; "+
                "public interface Bills { default int fetch(Integer id){return 0;} "+
                "int fetch(@Param(\"id\") int id); default int fetch(String label){return 1;} }");
        Path xml=write(root.resolve("bills.xml"),"<mapper namespace='model.Bills'><select id='fetch'>SELECT CAST("+
                "#{id,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT) AS [Result]</select></mapper>");
        Path caller=write(root.resolve("Calls.java"),"import model.Bills; class Calls { "+
                "void read(org.apache.ibatis.session.SqlSession db,boolean flag) { Bills bills=db.getMapper(Bills.class); "+
                "var n=3; var alias=n; var boxed=(Integer)4; var label=flag?\"foo\":\"bar\"; "+
                "bills.fetch(alias); bills.fetch(boxed); bills.fetch(label); bills.fetch(flag?5:6); "+
                "bills.fetch(flag?null:7); bills.fetch(java.lang.Integer.valueOf(8)); bills.fetch(Integer.valueOf(9)); }}");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(caller,mapper,xml).build());
            assertEquals(2,result.getReferences().size());
            for (MigrationResult.Reference ref:result.getReferences()) {
                assertEquals(1,ref.parameterFlows.size());
                assertEquals("INTEGER",ref.parameterFlows.get(0).producerType);
            }
            assertFalse(result.getDiagnostics().stream().anyMatch(d->d.code.equals("REFERENCE_MAPPER_METHOD_REQUIRED")));
        }
    }

    @Test public void mapperOverloadsUseStaticTypesBeforeProducerValues() throws Exception {
        Path root=files.getRoot().toPath();
        Path mapper=write(root.resolve("model/Bills.java"),"package model; import org.apache.ibatis.annotations.Param; "+
                "public interface Bills { default int fetch(Integer id){return 0;} "+
                "int fetch(@Param(\"id\") int id); default int fetch(String label){return 1;} default int fetch(long id){return 2;} }");
        Path xml=write(root.resolve("bills.xml"),"<mapper namespace='model.Bills'><select id='fetch'>SELECT CAST("+
                "#{id,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT) AS [Result]</select></mapper>");
        String prefix="import model.Bills; class Calls { void read(org.apache.ibatis.session.SqlSession db) { "+
                "Bills bills=db.getMapper(Bills.class); Integer boxed=8; ";
        Path caller=write(root.resolve("Calls.java"),prefix+"bills.fetch(boxed); bills.fetch(\"local\"); bills.fetch((short)8); }}");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(caller,mapper,xml).build());
            assertEquals(1,result.getReferences().size());
            assertEquals(1,result.getReferences().get(0).parameterFlows.size());
            assertEquals("INTEGER",result.getReferences().get(0).parameterFlows.get(0).producerType);
            Path unknown=write(root.resolve("Other.java"),prefix+"bills.fetch(null); }}");
            MigrationResult unresolved=session.convert(request(unknown,mapper,xml).build());
            assertTrue(unresolved.getDiagnostics().stream().anyMatch(d->d.code.equals("REFERENCE_MAPPER_METHOD_REQUIRED")));
        }
    }

    @Test public void conflictingMapperParentsReportOneCallerAndBothAffectedStatements() throws Exception {
        Path root=files.getRoot().toPath().toRealPath();
        Path left=write(root.resolve("Left.java"),"package model; public interface Left {void fetch(int a);}");
        Path right=write(root.resolve("Right.java"),"package model; public interface Right {void fetch(int b);}");
        Path child=write(root.resolve("Child.java"),"package model; public interface Child extends Left,Right {}");
        Path caller=write(root.resolve("Calls.java"),"import model.Child; class Calls {"+
                "void read(org.apache.ibatis.session.SqlSession db) {Child x=db.getMapper(Child.class); x.fetch(3);}}");
        Path a=write(root.resolve("left.xml"),"<mapper namespace='model.Left'>\n<select id='fetch'>"+SQL+
                "</select>\n<select id='other'>"+SQL+"</select></mapper>");
        Path b=write(root.resolve("right.xml"),"<mapper namespace='model.Right'>\n<select id='fetch'>"+SQL+"</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(left,right,child,caller,a,b).build());
            assertEquals(1,result.getDiagnostics().stream().filter(d->d.code.equals("REFERENCE_MAPPER_METHOD_REQUIRED")).count());
            assertEquals(2,result.getDiagnostics().stream().filter(d->d.code.equals("REFERENCE_DEPENDENCY_BLOCKED") &&
                    d.queryId.equals("fetch")).count());
            assertEquals(2,result.getPlan().stream().filter(e->e.queryId.equals("fetch") &&
                    e.status.equals("REVIEW_REQUIRED") && e.changes==0).count());
            assertTrue(result.getPlan().stream().anyMatch(e->e.queryId.equals("other") && e.changes>0));
        }
    }

    @Test public void explicitMapperProxyLinksNamedArgumentsToXmlAndAnnotationSql() throws Exception {
        org.apache.ibatis.reflection.ParamNameResolver resolver=new org.apache.ibatis.reflection.ParamNameResolver(
                new org.apache.ibatis.session.Configuration(),RuntimeProxyParameters.class.getMethod("method",long.class,String.class));
        Map<?,?> runtime=(Map<?,?>)resolver.getNamedParams(new Object[]{17L,"label"});
        assertEquals(17L,runtime.get("id"));
        assertEquals(17L,runtime.get("param1"));
        assertEquals("label",runtime.get("param2"));

        Path root=files.getRoot().toPath();
        Path mapper=write(root.resolve("model/Reports.java"),"package model;\n"+
                "import org.apache.ibatis.annotations.Param;\nimport org.apache.ibatis.annotations.Select;\n"+
                "public interface Reports { int xml(@Param(\"id\") long value);\n"+
                "@Select(\"SELECT CAST(#{param1,jdbcType=BIGINT,typeHandler=org.apache.ibatis.type.LongTypeHandler} AS BIGINT) AS [Result]\")\n"+
                "long direct(@Param(\"id\") long value); default int helper(){return 0;} }");
        Path caller=write(root.resolve("app/Calls.java"),"import model.Reports;\n"+
                "class Calls { void read(org.apache.ibatis.session.SqlSession session) {\n"+
                " Reports proxy=session.getMapper(Reports.class);\n proxy.xml(17);\n proxy.direct(18);\n proxy.helper();\n} }");
        Path xml=write(root.resolve("query/reports.xml"),"<mapper namespace='model.Reports'><select id='xml'>SELECT CAST("+
                "#{id,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler} AS INT) AS [Result]</select>"+
                "<select id='independent'>SELECT 1 AS [Result]</select></mapper>");
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(caller,mapper,xml).build());
            assertEquals(3,result.exitCode());
            assertEquals(2,result.getReferences().size());
            List<MigrationResult.ParameterFlow> flows=new ArrayList<>();
            for (MigrationResult.Reference ref:result.getReferences()) flows.addAll(ref.parameterFlows);
            assertEquals(2,flows.size());
            assertTrue(flows.stream().allMatch(flow->flow.producerType.equals("LONG") && flow.steps.contains("MYBATIS_PARAM")));
            assertTrue(flows.stream().map(flow->flow.producerLine+" "+flow.expectedType+" "+flow.reviewCode)
                    .collect(java.util.stream.Collectors.joining(", ")),flows.stream().anyMatch(flow->flow.producerLine==4 && flow.expectedType.equals("INTEGER") &&
                    flow.reviewCode.equals("BIND_HANDLER_TYPE_CONFLICT")));
            assertTrue(flows.stream().anyMatch(flow->flow.producerLine==5 && flow.expectedType.equals("LONG") && flow.reviewCode.isEmpty()));
            assertTrue(result.getDiagnostics().stream().map(item->item.code).collect(java.util.stream.Collectors.joining(", ")),
                    result.getPlan().stream().anyMatch(entry->entry.path.endsWith("Reports.java") && entry.changes==1));
            assertTrue(result.getPlan().stream().anyMatch(entry->entry.queryId.equals("xml") && entry.changes==0));
            MigrationResult unresolved=session.convert(request(caller,xml).build());
            assertTrue(unresolved.getDiagnostics().stream().anyMatch(d->d.code.equals("REFERENCE_MAPPER_METHOD_REQUIRED")));
            assertTrue(unresolved.getPlan().stream().anyMatch(entry->entry.queryId.equals("xml") &&
                    entry.status.equals("REVIEW_REQUIRED") && entry.changes==0));
            assertTrue(unresolved.getPlan().stream().anyMatch(entry->entry.queryId.equals("independent") && entry.changes==1));
        }
    }

    @Test public void mixedFiltersAndReferenceInputsOnlyProduceAPlanByDefault() throws Exception {
        Path base=files.getRoot().toPath(),root=files.newFolder("작업 대상").toPath();
        Path source=write(root.resolve("first.SQL"),SQL);
        Path extra=write(root.resolve("nested/second.custom"),SQL);
        Path ignored=write(root.resolve("nested/skip.sql"),SQL);
        Path other=write(root.resolve("third.query"),SQL);
        Path reference=write(base.resolve("reference.sql"),SQL);
        Path config=write(base.resolve("rules.yml"),"source:\n  extensions: [query]\n");
        List<Path> filesToCheck=Arrays.asList(source,extra,ignored,other,reference);
        Map<Path,java.nio.file.attribute.FileTime> before=new LinkedHashMap<>();
        for (Path file:filesToCheck) before.put(file,Files.getLastModifiedTime(file));
        StringWriter stdout=new StringWriter(),stderr=new StringWriter();
        CommandLine cli=Main.commandLine().setOut(new PrintWriter(stdout,true)).setErr(new PrintWriter(stderr,true));
        Path output=base.resolve("plan");
        int code=cli.execute("convert","--source",root.toString(),"-s",extra.toString(),
                "--reference-root",reference.toString(),"--config",config.toString(),
                "--extensions","sql","--add-extensions","custom","--include","**/*","--exclude","**/skip.sql",
                "--encoding","UTF-8","--threads","2","--from","sqlserver","--from-version","2022",
                "--to","postgresql","--to-version","16","--output",output.toString(),"--format","json");
        assertEquals(stderr.toString(),0,code);
        JsonObject result=JsonParser.parseString(stdout.toString()).getAsJsonObject();
        assertEquals(2,result.getAsJsonObject("progress").get("ready").getAsInt());
        assertEquals(1,result.getAsJsonObject("sqlCoverage").get("references").getAsInt());
        assertEquals("NOT_APPLIED",result.get("application").getAsString());
        assertTrue(Files.isRegularFile(output.resolve("plan.json")));
        for (Path file:filesToCheck) {
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(file));
            assertEquals(before.get(file),Files.getLastModifiedTime(file));
        }
    }

    @Test public void reservedOutputDoesNotHideInputsOrCreateTheirParents() throws Exception {
        Path base=files.getRoot().toPath(),sql=write(base.resolve("one.sql"),SQL);
        Path output=base.resolve("future"),missing=output.resolve("pending.sql");
        CommandLine cli=Main.commandLine();
        StringWriter stdout=new StringWriter(),stderr=new StringWriter();
        cli.setOut(new PrintWriter(stdout,true)); cli.setErr(new PrintWriter(stderr,true));
        assertEquals(5,cli.execute("c","-s",sql.toString(),"-s",missing.toString(),
                "-f","sqlserver","-t","postgresql","-F","json","-o",output.toString()));
        JsonObject summary=JsonParser.parseString(stdout.toString()).getAsJsonObject();
        assertEquals(1,summary.getAsJsonObject("progress").get("ready").getAsInt());
        assertEquals("OUTPUT_SCOPE_CONFLICT",summary.getAsJsonArray("reportFailures").get(0).getAsString());
        assertTrue(stdout.toString().contains("SOURCE_NOT_FOUND"));
        assertTrue(Files.notExists(output));
    }

    @Test public void outputFailureStillDeliversTheFinalMachineSummary() throws Exception {
        Path base=files.getRoot().toPath(),sql=write(base.resolve("one.sql"),SQL);
        CommandLine cli=Main.commandLine();
        StringWriter stdout=new StringWriter(),stderr=new StringWriter();
        cli.setOut(new PrintWriter(stdout,true)); cli.setErr(new PrintWriter(stderr,true));
        assertEquals(5,cli.execute("c","-s",sql.toString(),"-f","sqlserver","-t","postgresql","-F","json","-o",base.toString()));
        JsonObject summary=JsonParser.parseString(stdout.toString()).getAsJsonObject();
        assertEquals(1,summary.getAsJsonObject("progress").get("ready").getAsInt());
        assertEquals("OUTPUT_DIRECTORY",summary.getAsJsonArray("reportFailures").get(0).getAsString());
        assertFalse(summary.has("output"));
        assertEquals(base.toAbsolutePath().toString(),summary.get("failedOutput").getAsString());
        assertTrue(stderr.toString().contains("출력 실패 경로  "+base.toAbsolutePath()));
        assertEquals(SQL,new String(Files.readAllBytes(sql),java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(Files.notExists(base.resolve("plan.json")));
        assertTrue(stderr.toString().contains("보고서 작성 실패"));
        assertTrue(stderr.toString().contains("보고서 오류 1"));
        assertTrue(stderr.toString().contains("종료 코드 5"));
        assertFalse(stderr.toString().contains("보고서 폴더"));
    }

    @Test public void configuredXmlKeysSeparateIndependentSqlFromMixedNodes() throws Exception {
        Path base=files.getRoot().toPath();
        Path config=write(base.resolve("config.yml"),"source:\n  formats:\n"+
                "    - {glob: '**/*.data', format: xml, key-paths: ['queries.q','queries.entry.@sql']}\n");
        Path input=write(base.resolve("sql.data"),"<queries><q>"+SQL+"</q><q>SELECT <part/> FROM t</q>"+
                "<entry sql='"+SQL+"'/></queries>");
        CommandLine cli=Main.commandLine();
        StringWriter stdout=new StringWriter();
        cli.setOut(new PrintWriter(stdout,true)); cli.setErr(new PrintWriter(new StringWriter(),true));
        assertNotEquals(0,cli.execute("c","-s",input.toString(),"-C",config.toString(),"-f","sqlserver","-t","postgresql",
                "-o",base.resolve("out").toString(),"-F","json"));
        JsonObject report=JsonParser.parseString(stdout.toString()).getAsJsonObject();
        assertEquals(3,report.getAsJsonArray("entries").size());
        assertEquals(2,report.getAsJsonObject("progress").get("ready").getAsInt());
        assertTrue(stdout.toString().contains("XML_SQL_NODE_BOUNDARY_REQUIRED"));
    }

    @Test public void mixedFileEncodingsReplayAndConflictsLeaveIndependentFilesAvailable() throws Exception {
        Path root=files.getRoot().toPath(),inputs=Files.createDirectory(root.resolve("inputs"));
        Path legacy=inputs.resolve("업무.properties");
        Files.write(legacy,("query.one="+SQL+"\r\n설명=한글\r\n").getBytes(java.nio.charset.Charset.forName("MS949")));
        write(inputs.resolve("empty.sql"),"/* inactive SELECT */\r\n");
        write(inputs.resolve("other.sql"),SQL);
        String yaml="source:\n  encoding: auto\n  encodings:\n    - {glob: '**/*.properties', encoding: MS949}\n"+
                "  formats:\n    - {glob: '**/*.properties', format: properties, key-paths: ['query.*']}\n";
        Path config=write(root.resolve("config.yml"),yaml),out=root.resolve("results");
        CommandLine cli=Main.commandLine();
        StringWriter stdout=new StringWriter();
        cli.setOut(new PrintWriter(stdout,true)); cli.setErr(new PrintWriter(new StringWriter(),true));
        assertEquals(0,cli.execute("c","-s",inputs.toString(),"-C",config.toString(),"-e","UTF-8","-f","sqlserver","-t","postgresql",
                "-o",out.toString(),"-F","json"));
        JsonObject report=JsonParser.parseString(stdout.toString()).getAsJsonObject();
        assertEquals(3,report.getAsJsonArray("entries").size());
        assertEquals(2,report.getAsJsonObject("progress").get("ready").getAsInt());
        try (JsmSession session=Jsm.open()) {
            MigrationRequest.Builder request=request(inputs).encoding(StandardCharsets.UTF_8)
                    .encoding("**/*.properties",java.nio.charset.Charset.forName("MS949"))
                    .format(SourceFormat.values("**/*.properties","properties",Collections.singletonList("query.*")));
            VerificationResult replay=session.verify(new VerifyRequest(out.resolve("plan.json"),request.build()));
            assertTrue(replay.staticVerified);
            MigrationResult conflict=session.convert(request.encoding("업무.*",StandardCharsets.UTF_16LE).build());
            assertEquals(2,conflict.exitCode());
            assertEquals(1,conflict.progress.ready);
            assertTrue(conflict.getDiagnostics().stream().anyMatch(d->d.code.equals("ENCODING_RULE_CONFLICT")));
            assertTrue(conflict.getPlan().stream().anyMatch(e->e.path.equals("empty.sql") && e.status.equals("NO_SQL")));
        }
        Path xml=write(inputs.resolve("mapper.xml"),"<?xml version='1.0' encoding='Unknown-Jsm-Encoding'?><mapper/>");
        try (JsmSession session=Jsm.open()) {
            assertEquals("XML_ENCODING_UNSUPPORTED",session.convert(request(xml).build()).getDiagnostics().get(0).code);
        }
    }

    @Test public void invalidEncodingReportsPhysicalPositionAndKeepsIndependentWork() throws Exception {
        Path root=files.newFolder("encoding").toPath();
        byte[] prefix="\uFEFF-- private\r\n한\uD83D\uDE00".getBytes(StandardCharsets.UTF_8);
        byte[] bad=Arrays.copyOf(prefix,prefix.length+1);
        bad[prefix.length]=(byte)0xff;
        Files.write(root.resolve("broken.sql"),bad);
        write(root.resolve("later.sql"),SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(request(root).build());
            io.utililabs.jsm.api.Diagnostic failed=result.getDiagnostics().stream()
                    .filter(d->d.code.equals("ENCODING_INVALID")).findFirst().get();
            assertEquals(2,failed.line);
            assertEquals(3,failed.column);
            assertEquals("BYTE_OFFSET "+prefix.length,failed.valueFlow);
            assertFalse(failed.action.contains("private"));
            assertEquals(1,result.progress.ready);
            assertArrayEquals(bad,Files.readAllBytes(root.resolve("broken.sql")));
        }
    }

    @Test public void spreadsheetFailurePreservesOtherReportsAndTheEntireQueryId() throws Exception {
        Path base=files.getRoot().toPath(),out=base.resolve("results");
        char[] letters=new char[32768];
        Arrays.fill(letters,'a');
        String id=new String(letters);
        Path input=write(base.resolve("mapper.xml"),"<mapper namespace='m'><select id='"+id+"'>"+SQL+"</select></mapper>");
        CommandLine cli=Main.commandLine();
        StringWriter stdout=new StringWriter(),stderr=new StringWriter();
        cli.setOut(new PrintWriter(stdout,true)); cli.setErr(new PrintWriter(stderr,true));
        assertEquals(5,cli.execute("c","-s",input.toString(),"-f","sqlserver","-t","postgresql","-F","json","-o",out.toString()));
        JsonObject console=JsonParser.parseString(stdout.toString()).getAsJsonObject();
        JsonObject disk=JsonParser.parseString(new String(Files.readAllBytes(out.resolve("report.json")),StandardCharsets.UTF_8)).getAsJsonObject();
        for (JsonObject report:Arrays.asList(console,disk)) {
            assertEquals("report.xlsx",report.getAsJsonArray("reportFailures").get(0).getAsString());
            assertEquals("REPORT_GENERATION",report.get("failureStage").getAsString());
            assertEquals(5,report.get("exitCode").getAsInt());
            assertEquals("NOT_APPLIED",report.get("application").getAsString());
            assertEquals(id,report.getAsJsonArray("entries").get(0).getAsJsonObject().get("queryId").getAsString());
        }
        assertTrue(Files.isRegularFile(out.resolve("plan.json")));
        assertTrue(new String(Files.readAllBytes(out.resolve("report.html")),StandardCharsets.UTF_8).contains(id));
        try (java.util.stream.Stream<Path> files=Files.list(out)) { assertEquals(3,files.count()); }
    }

    @Test public void yamlAndRepeatedCliOptionsReplayTheSamePlanAndKeepStdoutJson() throws Exception {
        Path base=files.getRoot().toPath(),a=write(base.resolve("한 글/a.sql"),SQL),b=write(base.resolve("q,b.sql"),SQL);
        String yaml="source:\n  path:\n    - '"+a.toString().replace('\\','/')+"'\n    - '"+b.toString().replace('\\','/')+
                "'\nmigration:\n  from: sqlserver\n  to: postgresql\nreport:\n  formats: [json]\n";
        Path config=write(base.resolve("input.yml"),yaml);
        Path out=base.resolve("results");
        CommandLine cli=Main.commandLine();
        StringWriter stdout=new StringWriter(),stderr=new StringWriter();
        cli.setOut(new PrintWriter(stdout,true)); cli.setErr(new PrintWriter(stderr,true));
        assertEquals(0,cli.execute("c","-s",a.toString(),"--source",b.toString(),"-C",config.toString(),"-o",out.toString(),"-F","json"));
        JsonObject report=JsonParser.parseString(stdout.toString()).getAsJsonObject();
        assertEquals(2,report.getAsJsonObject("progress").get("totalSql").getAsInt());
        assertTrue(stderr.toString().contains("[1/3]"));
        assertTrue(stderr.toString().contains("종료 코드 0"));
        assertTrue(stderr.toString().contains("보고서 폴더  "+out));
        if (Files.getFileStore(out).supportsFileAttributeView("posix"))
            for (String name:Arrays.asList("plan.json","report.json"))
                assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
                        Files.getPosixFilePermissions(out.resolve(name)));
        JsonObject plan=JsonParser.parseString(new String(Files.readAllBytes(out.resolve("plan.json")),StandardCharsets.UTF_8)).getAsJsonObject();
        assertFalse(plan.has("progress")); assertEquals(2,plan.get("schemaVersion").getAsInt());
        try (JsmSession session=Jsm.open()) {
            VerificationResult replay=session.verify(new VerifyRequest(out.resolve("plan.json"),request(b,a).build()));
            assertEquals("PASSED",replay.verification);
        }
        stdout.getBuffer().setLength(0); stderr.getBuffer().setLength(0);
        assertEquals(0,cli.execute("convert","-C",config.toString(),"-q","-F","json","-o",base.resolve("second").toString()));
        assertTrue(stderr.toString().isEmpty());
        assertEquals(report.get("configurationHash"),JsonParser.parseString(stdout.toString()).getAsJsonObject().get("configurationHash"));
    }
}
