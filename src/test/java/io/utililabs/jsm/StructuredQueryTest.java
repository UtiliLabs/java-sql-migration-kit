package io.utililabs.jsm;

import io.utililabs.jsm.api.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class StructuredQueryTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();
    private static final String SQL = "SELECT CAST(7 AS INT) AS [OrderId]";

    @Test public void cancellationInsideOneLargeScalarIsNotASyntaxFailure() {
        char[] payload=new char[65536];
        Arrays.fill(payload,'a');
        String json="{\"query\":\""+new String(payload)+"\"}";
        java.util.concurrent.atomic.AtomicInteger reads=new java.util.concurrent.atomic.AtomicInteger();
        IllegalArgumentException stopped=assertThrows(IllegalArgumentException.class,
                ()->io.utililabs.jsm.sql.StrictJson.object(json,()->reads.incrementAndGet()>=3));
        assertEquals("CANCELLED",stopped.getMessage());
        assertEquals(payload.length,io.utililabs.jsm.sql.StrictJson.object(json).get("query").getAsString().length());
    }

    @Test public void xmlDiagnosticsExposeOnlyKnownPlatformFailures() {
        for (String code:Arrays.asList("XML_PLATFORM_FACTORY_REQUIRED","XML_PLATFORM_POLICY_REQUIRED"))
            assertEquals(code,io.utililabs.jsm.extract.MapperXml.policyCode(new javax.xml.stream.XMLStreamException(code)));
        assertEquals("XML_STRUCTURE_OR_POLICY",io.utililabs.jsm.extract.MapperXml.policyCode(
                new javax.xml.stream.XMLStreamException("XML_PLATFORM_POLICY_REQUIRED: private-path")));
        assertEquals("XML_STRUCTURE_OR_POLICY",io.utililabs.jsm.extract.MapperXml.policyCode(null));
    }

    @Test public void xmlPolicyPrecedesTheFirstReaderAndIgnoresHostServices() throws Exception {
        Thread thread=Thread.currentThread();
        ClassLoader previous=thread.getContextClassLoader();
        ClassLoader host=new ClassLoader(previous) {
            @Override public Enumeration<java.net.URL> getResources(String name) throws java.io.IOException {
                if (name.equals("META-INF/services/javax.xml.stream.XMLInputFactory"))
                    throw new AssertionError("host provider lookup");
                return super.getResources(name);
            }
        };
        try {
            thread.setContextClassLoader(host);
            javax.xml.stream.XMLInputFactory factory=io.utililabs.jsm.source.XmlFactories.input();
            assertSame(host,thread.getContextClassLoader());
            assertEquals(false,factory.getProperty(javax.xml.stream.XMLInputFactory.SUPPORT_DTD));
            assertEquals(false,factory.getProperty(javax.xml.stream.XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES));
            assertEquals(true,factory.getProperty(javax.xml.stream.XMLInputFactory.IS_NAMESPACE_AWARE));
            for (String uri:Arrays.asList("file:///not-accessed","https://unused.invalid/a.dtd")) {
                javax.xml.stream.XMLStreamException rejected=assertThrows(javax.xml.stream.XMLStreamException.class,
                        ()->factory.getXMLResolver().resolveEntity(null,uri,null,null));
                assertEquals("XML_EXTERNAL_REF",rejected.getMessage());
            }
        } finally { thread.setContextClassLoader(previous); }
    }

    @Test public void xincludeNamespaceNeverExposesFallbackOrExternalQueries() throws Exception {
        String namespace="http://www.w3.org/2001/XInclude";
        for (String element:Arrays.asList("<x:include xmlns:x='"+namespace+"' href='unavailable.xml'/>",
                "<include xmlns='"+namespace+"' href='unavailable.xml'><fallback><q>"+SQL+"</q></fallback></include>")) {
            Path input=folder.newFile().toPath();
            String document="<queries><q>"+SQL+"</q>"+element+"</queries>";
            Files.write(input,document.getBytes(StandardCharsets.UTF_8));
            MigrationResult result=convert(input,"xml","queries.q");
            assertTrue(result.getDiagnostics().stream().anyMatch(d->"XML_XINCLUDE_DISABLED".equals(d.code)));
            assertTrue(result.getPlan().stream().allMatch(e->e.changes==0));
            assertArrayEquals(document.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(input));
        }
    }

    @Test public void reportHistoryRequiresSameCauseAndCallContext() throws Exception {
        Path prior=folder.newFile("prior.json").toPath(),baseline=folder.newFile("baseline.json").toPath();
        Path current=folder.newFile("current.json").toPath();
        String header="{schemaVersion:1,version:'v',from:'oracle',to:'mysql',";
        String id="path:'m.xml',queryId:'find'";
        String issue=header+"entries:[{"+id+",status:'REVIEW_REQUIRED'}],diagnostics:[{"+id+",group:'TYPE'}]}";
        String ok=header+"entries:[{"+id+",status:'UNCHANGED'}]}";
        com.google.gson.Gson gson=new com.google.gson.Gson();
        Files.write(prior,gson.toJson(com.google.gson.JsonParser.parseString(issue)).getBytes(StandardCharsets.UTF_8));
        Files.write(baseline,gson.toJson(com.google.gson.JsonParser.parseString(ok)).getBytes(StandardCharsets.UTF_8));
        Files.write(current,Files.readAllBytes(prior));
        try (JsmSession session=Jsm.open()) {
            assertEquals("NEW_FINDING",session.compare(new CompareRequest(baseline,current)).differences.get(0).change);
            CompareRequest request=new CompareRequest(baseline,current,prior);
            assertEquals("RECURRED",session.compare(request).differences.get(0).change);
            Files.write(current,gson.toJson(com.google.gson.JsonParser.parseString(issue.replace("TYPE","BIND")))
                    .getBytes(StandardCharsets.UTF_8));
            assertEquals("NEW_FINDING",session.compare(request).differences.get(0).change);
            String changed=issue.substring(0,issue.length()-1)+",references:[{path:'A.java',queryId:'run',"+
                    "kind:'CALL',targetPath:'m.xml',targetId:'find'}]}";
            Files.write(current,gson.toJson(com.google.gson.JsonParser.parseString(changed)).getBytes(StandardCharsets.UTF_8));
            assertEquals("UNCONFIRMED",session.compare(request).differences.get(0).change);
        }
    }

    @Test public void comparisonRejectsInconsistentScopesAndInvalidCoordinatesBeforeMatching() throws Exception {
        Path baseline=folder.newFile().toPath(),other=folder.newFile().toPath();
        String document="{schemaVersion:1,version:'v',from:'oracle',to:'mysql',source:'one',"+
                "entries:[{path:'a.sql',queryId:'x',status:'READY_STATIC',changes:1,ranges:[{start:2,end:3}]}]}";
        com.google.gson.Gson gson=new com.google.gson.Gson();
        Files.write(baseline,gson.toJson(com.google.gson.JsonParser.parseString(document)).getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            for (String invalid:Arrays.asList(document.replace("'one'","'two'"),document.replace("changes:1","changes:0"),
                    document.replace("start:2","start:4"),document.replace("start:2","start:2,byteStart:9"),
                    document.replace("source:'one'","sources:['one'],referenceRoots:[]"),
                    document.replace("schemaVersion:1","schemaVersion:2"))) {
                Files.write(other,gson.toJson(com.google.gson.JsonParser.parseString(invalid)).getBytes(StandardCharsets.UTF_8));
                assertThrows(IllegalArgumentException.class,()->session.compare(new CompareRequest(baseline,other)));
                if (!invalid.contains("'two'"))
                    assertThrows(IllegalArgumentException.class,()->session.compare(new CompareRequest(other,other)));
            }
        }
    }

    @Test public void recurrenceRequiresTheSameCallerModuleAndDynamicPathsAcrossRoots() throws Exception {
        Path history=folder.newFile().toPath(),baseline=folder.newFile().toPath(),current=folder.newFile().toPath();
        String key="path:'work-2/m.xml',queryId:'find',";
        String caller="path:'work-1/A.java',queryId:'run',";
        String module="module-"+String.join("",Collections.nCopies(64,"a"));
        String report="{schemaVersion:2,version:'v',from:'oracle',to:'mysql',sources:['one','two'],referenceRoots:[],"+
                "fileModules:{'work-1/A.java':'"+module+"'},entries:[{"+key+"status:'REVIEW_REQUIRED'},"+
                "{"+caller+"status:'UNCHANGED'}],assessments:[{"+caller+"source:'oracle',javaPaths:2,extraPaths:3},"+
                "{"+key+"source:'oracle',mapperPaths:3}],diagnostics:[{"+key+"group:'BIND'}],"+
                "references:[{"+caller+"kind:'CALL',targetPath:'work-2/m.xml',targetId:'find'}]}";
        com.google.gson.Gson gson=new com.google.gson.Gson();
        byte[] issue=gson.toJson(com.google.gson.JsonParser.parseString(report)).getBytes(StandardCharsets.UTF_8);
        Files.write(current,issue);
        Files.write(baseline,gson.toJson(com.google.gson.JsonParser.parseString(
                report.replace("REVIEW_REQUIRED","UNCHANGED").replace("{"+key+"group:'BIND'}","")))
                .getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            for (String old:Arrays.asList(report,report.replace("module-a","module-b"),
                    report.replace("extraPaths:3","extraPaths:2"),
                    report.replace("javaPaths:2","javaPaths:1"),report.replace("mapperPaths:3","mapperPaths:2"))) {
                Files.write(history,gson.toJson(com.google.gson.JsonParser.parseString(old)).getBytes(StandardCharsets.UTF_8));
                assertEquals(old.equals(report)?"RECURRED":"NEW_FINDING",
                        session.compare(new CompareRequest(baseline,current,history)).differences.get(0).change);
            }
        }
    }

    @Test public void changingOnlyModuleMembershipIsNotAStatementMove() throws Exception {
        Path a=folder.newFile().toPath(),b=folder.newFile().toPath();
        String key="path:'same.sql',queryId:'run',";
        String report="{schemaVersion:2,version:'v',from:'oracle',to:'mysql',entries:[{"+key+
                "status:'READY_STATIC',changes:0,ranges:[]}],assessments:[{"+key+
                "module:'module-"+String.join("",Collections.nCopies(64,"a"))+"',source:'oracle',sourceOffset:3,rules:[]}]}";
        com.google.gson.Gson gson=new com.google.gson.Gson();
        Files.write(a,gson.toJson(com.google.gson.JsonParser.parseString(report)).getBytes(StandardCharsets.UTF_8));
        Files.write(b,gson.toJson(com.google.gson.JsonParser.parseString(report.replace("module-a","module-b")))
                .getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            assertEquals("UNCONFIRMED",session.compare(new CompareRequest(a,b)).differences.get(0).change);
        }
    }

    @Test public void movementRequiresStableRulesRangesAndParameterContracts() throws Exception {
        Path a=folder.newFile().toPath(),b=folder.newFile().toPath();
        String key="path:'m.xml',queryId:'read',";
        String report="{schemaVersion:2,version:'v',from:'oracle',to:'mysql',entries:[{"+key+
                "status:'READY_STATIC',changes:1,ranges:[{start:10,end:13,rule:'R'}]}],assessments:[{"+key+
                "source:'oracle',sourceOffset:5,rules:['R']}],references:[{"+key+
                "targetPath:'f',targetId:'part',kind:'INCLUDE',parameterFlows:[{producerLine:4,producerType:'INT'}]}]}";
        String moved=report.replace("Offset:5","Offset:6").replace("start:10,end:13","start:11,end:14")
                .replace("producerLine:4","producerLine:5");
        com.google.gson.Gson gson=new com.google.gson.Gson();
        Files.write(a,gson.toJson(com.google.gson.JsonParser.parseString(report)).getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            for (String expected:Arrays.asList("MOVED","CHANGED","UNCONFIRMED")) {
                String input=expected.equals("CHANGED")?moved.replace("end:14","end:15"):
                        expected.equals("UNCONFIRMED")?moved.replace("'INT'","'DATE'"):moved;
                Files.write(b,gson.toJson(com.google.gson.JsonParser.parseString(input)).getBytes(StandardCharsets.UTF_8));
                assertEquals(expected,session.compare(new CompareRequest(a,b)).differences.get(0).change);
            }
        }
    }

    private MigrationResult convert(Path path, String kind, String... keys) throws Exception {
        MigrationRequest.Builder request = MigrationRequest.builder().source(path).from("sqlserver").to("postgresql");
        if (keys.length > 0) request.format(SourceFormat.values("**/*", kind, Arrays.asList(keys)));
        try (JsmSession session = Jsm.open()) { return session.convert(request.build()); }
    }

    @Test public void changingQualifiedNameRetainsEscapedSuffixAcrossHosts() throws Exception {
        String suffix="a\\u0076g";
        String sql="SELECT CAST(pg_catalog."+suffix+"(CAST(6 AS DECIMAL(5,0))) AS DECIMAL(5,0)) AS mean";
        for (String kind:Arrays.asList("json","yaml","properties")) {
            Path file=folder.newFile("aggregate."+kind).toPath();
            String source=kind.equals("json")?"{\"q\":\""+sql+"\"}":kind.equals("yaml")?"q: \""+sql+"\"":"q="+sql;
            Files.write(file,source.getBytes(StandardCharsets.UTF_8));
            MigrationRequest request=MigrationRequest.builder().source(file).from("postgresql").to("sqlserver")
                    .format(SourceFormat.values("**/*",kind,Collections.singletonList("q"))).build();
            try (JsmSession session=Jsm.open()) {
                MigrationResult result=session.convert(request);
                assertEquals(0,result.exitCode());
                String hash=io.utililabs.jsm.source.FileInput.hash(suffix.getBytes(StandardCharsets.UTF_8));
                assertTrue(result.getPlan().stream().flatMap(e->e.ranges.stream()).anyMatch(edit->
                        edit.start==source.indexOf("pg_catalog.") && hash.equals(edit.afterHash)));
            }
        }
    }

    @Test public void overlappingPathsPlanEachScalarOnceAndProtectInvalidParents() throws Exception {
        Path input=folder.newFile("overlap.json").toPath();
        String source="{\"queries\":{\"a\":\""+SQL+"\",\"b\":{\"nested\":\""+SQL+"\"},\"c\":\""+SQL+"\"}}";
        Files.write(input,source.getBytes(StandardCharsets.UTF_8));
        MigrationResult result=convert(input,"json","queries.a","queries.*","queries.b.nested");
        assertEquals(2,result.progress.ready);
        assertEquals(1,result.getDiagnostics().stream().filter(d->d.code.equals("STRUCTURED_STRING_REQUIRED")).count());
        assertEquals(2,result.getPlan().stream().mapToInt(entry->entry.changes).sum());
        assertArrayEquals(source.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(input));
    }

    @Test public void selectedNonStringsDoNotDiscardIndependentStatements() throws Exception {
        for (String kind:Arrays.asList("json","yaml")) {
            Path input=folder.newFile("mixed."+kind).toPath();
            String source=kind.equals("json")?
                    "{\"queries\":[\""+SQL+"\",\r\nnull,\r\n{\"meta\":true},\r\n\""+SQL+"\"]}":
                    "queries:\r\n  - \""+SQL+"\"\r\n  - null\r\n  - {meta: true}\r\n  - \""+SQL+"\"\r\n";
            Files.write(input,source.getBytes(StandardCharsets.UTF_8));
            MigrationResult result=convert(input,kind,"queries.*");
            assertNotEquals(0,result.exitCode());
            assertEquals(2,result.progress.ready);
            assertEquals(2,result.getDiagnostics().stream().filter(d->d.code.equals("STRUCTURED_STRING_REQUIRED")).count());
            Set<Integer> seen=new HashSet<>();
            int priority=Integer.MIN_VALUE;
            for (MigrationResult.Remediation group:result.getRemediations()) {
                assertTrue(priority<=group.priority);
                priority=group.priority;
                assertFalse(group.reanalysis.isEmpty());
                com.google.gson.Gson json=new com.google.gson.Gson();
                assertEquals(group.diagnosticIndices.size(),json.toJsonTree(group).getAsJsonObject()
                        .getAsJsonArray("editorLocations").size());
                int position=0;
                for (int index:group.diagnosticIndices) {
                    assertTrue(seen.add(index));
                    Diagnostic issue=result.getDiagnostics().get(index);
                    assertEquals(group.group,issue.group);
                    assertEquals(group.action,issue.action);
                    assertEquals(issue.editorLocation(),group.editorLocations.get(position++));
                    assertTrue(issue.editorLocation().startsWith(issue.path));
                    assertFalse(json.toJsonTree(issue).getAsJsonObject().has("editorLocation"));
                }
            }
            assertEquals(result.getDiagnostics().size(),seen.size());
            assertArrayEquals(source.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(input));
        }
    }

    @Test public void xmlAttributesAndTextPreserveUnchangedCharacterReferences() throws Exception {
        String identifier="Or&#100;er&#x49;d";
        String query=SQL.replace("OrderId",identifier);
        String xml="<queries><entry sql='"+query+"'><body>"+query+"</body></entry></queries>";
        Path file=folder.newFile("entity.xml").toPath();
        Files.write(file,xml.getBytes(StandardCharsets.UTF_8));
        MigrationResult result=convert(file,"xml","queries.entry.@sql","queries.entry.body");
        assertEquals(0,result.exitCode());
        Set<String> actual=new HashSet<>();
        result.getPlan().forEach(entry->entry.ranges.forEach(edit->actual.add(edit.afterHash)));
        Set<String> expected=new HashSet<>();
        for (String quote:Arrays.asList("&quot;","\""))
            expected.add(io.utililabs.jsm.source.FileInput.hash((quote+identifier+quote).getBytes(StandardCharsets.UTF_8)));
        assertEquals(expected,actual);
    }

    @Test public void xmlQualifiedSelectorsKeepPrefixesAndDetectRebinding() throws Exception {
        Path file=folder.newFile("qualified.data").toPath();
        String row="<q:item sql='not SQL' q:sql='"+SQL+"'><q:body>"+SQL+"</q:body></q:item>";
        String head="<q:root xmlns:q='urn:queries'>";
        Files.write(file,(head+row+"</q:root>").getBytes(StandardCharsets.UTF_8));
        MigrationResult result=convert(file,"xml","q:root.q:item.@q:sql","q:root.q:item.q:body");
        assertEquals(0,result.exitCode());
        assertEquals(2,result.progress.ready);
        String conflict=head+row+row.replace("<q:item ","<q:item xmlns:q='urn:other' ")+"</q:root>";
        Files.write(file,conflict.getBytes(StandardCharsets.UTF_8));
        result=convert(file,"xml","q:root.q:item.@q:sql");
        assertTrue(result.getDiagnostics().stream().anyMatch(d->d.code.equals("XML_NAMESPACE_CONFLICT")));
        assertTrue(result.getPlan().stream().allMatch(entry->entry.changes==0 && entry.ranges.isEmpty()));
        assertArrayEquals(conflict.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(file));
    }

    @Test public void xmlAttributeWhitespaceKeepsPhysicalOffsetsAndSiblingPaths() throws Exception {
        Path file=folder.newFile("attributes.data").toPath();
        String first=SQL.replace("SELECT ","SELECT\r\n\t").replace("OrderId","Or&#100;erId");
        String second=SQL.replace("SELECT ","SELECT -- keep&#10; ");
        String source="<queries><entry first='"+first+"' second='"+second+"'/></queries>";
        Files.write(file,source.getBytes(StandardCharsets.UTF_8));
        MigrationResult result=convert(file,"xml","queries.entry.@first","queries.entry.@second");
        assertEquals(0,result.exitCode());
        assertEquals(2,result.progress.ready);
        assertArrayEquals(source.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(file));
    }

    @Test public void xml11LineEndsTerminateSqlCommentsWithoutMovingEdits() throws Exception {
        Path file=folder.newFile("lines.data").toPath();
        String source="<?xml version=\"1.1\"?><queries><entry\u0085sql='"+
                SQL.replace("SELECT ","SELECT\r\u0085")+"'><body>"+
                SQL.replace("SELECT ","SELECT -- [inactive]\u2028")+"</body><body><![CDATA["+
                SQL.replace("SELECT ","SELECT -- [inactive]\r\u0085")+"]]></body></entry></queries>";
        // Some JDK StAX providers reject XML 1.1 CDATA ending in a literal ']'.
        // Never remove that bracket to fit the parser or edit an unparsed document.
        Files.write(file,source.getBytes(StandardCharsets.UTF_8));
        MigrationResult boundary=convert(file,"xml","queries.entry.@sql","queries.entry.body");
        if (boundary.exitCode()!=0) {
            assertTrue(boundary.getDiagnostics().stream().anyMatch(d->d.code.equals("XML_STRUCTURE_OR_POLICY")));
            assertTrue(boundary.getPlan().stream().allMatch(e->e.ranges.isEmpty()));
        } else assertEquals(3,boundary.progress.ready);
        assertArrayEquals(source.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(file));

        source=source.replace("]]>"," ]]>");
        Files.write(file,source.getBytes(StandardCharsets.UTF_8));
        MigrationResult result=convert(file,"xml","queries.entry.@sql","queries.entry.body");
        assertEquals(0,result.exitCode());
        assertEquals(3,result.progress.ready);
        assertArrayEquals(source.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(file));
    }

    @Test public void continuousXmlTextPreservesBoundariesAroundEachIndividualEdit() throws Exception {
        Path file=folder.newFile("queries.data").toPath();
        String source="<queries><q>\r\n  <![CDATA["+SQL+"]]>\r\n</q>"+
                "<q>"+SQL.replace("OrderId","Or<![CDATA[der]]>Id")+"</q>"+
                "<q>SELECT <!-- inactive --> 1</q><q>SELECT <![CDATA[CAST(7 AS INT)]]> AS [Last]</q></queries>";
        Files.write(file,source.getBytes(StandardCharsets.UTF_8));
        MigrationResult result=convert(file,"xml","queries.q");
        assertNotEquals(0,result.exitCode());
        assertEquals(2,result.progress.ready);
        Set<String> issues=new HashSet<>();
        result.getDiagnostics().forEach(d->issues.add(d.code));
        assertEquals(new HashSet<>(Arrays.asList("TEMPLATE_PATCH_CROSSES_NODE","XML_SQL_NODE_BOUNDARY_REQUIRED")),issues);
        assertArrayEquals(source.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(file));
    }

    @Test public void overlappingKeysShareOneValueButNeverSelectASibling() throws Exception {
        Path file=folder.newFile("keys.any").toPath();
        String[] keys=new String[256];
        for (int i=0;i<254;i++) keys[i]="root.q"+i;
        keys[254]="*.active";
        keys[255]="root.active";
        String[] documents={"{\"root\":{\"active\":\""+SQL+"\",\"inactive\":\""+SQL+"\"}}",
                "root:\n  active: \""+SQL+"\"\n  inactive: \""+SQL+"\"\n",
                "root.active="+SQL+"\nroot.inactive="+SQL,
                "<root><active>"+SQL+"</active><inactive>"+SQL+"</inactive></root>"};
        int i=0;
        for (String kind:Arrays.asList("json","yaml","properties","xml")) {
            String source=documents[i++];
            Files.write(file,source.getBytes(StandardCharsets.UTF_8));
            MigrationResult result=convert(file,kind,keys);
            assertEquals(kind,0,result.exitCode());
            assertEquals(kind,1,result.getPlan().size());
            assertTrue(kind,result.getPlan().get(0).ranges.stream().allMatch(r->r.start<source.lastIndexOf(SQL)));
        }
        String xml="<root><entry sql='"+SQL+"'><body>"+SQL+"</body></entry></root>";
        Files.write(file,xml.getBytes(StandardCharsets.UTF_8));
        MigrationResult body=convert(file,"xml","root.entry.*");
        assertEquals(0,body.exitCode());
        assertEquals(1,body.getPlan().size());
        assertTrue(body.getPlan().get(0).ranges.stream().allMatch(r->r.start>=xml.lastIndexOf(SQL)));
    }

    @Test public void xmlSelectorsPreserveAttributesCdataAndNonSqlContent() throws Exception {
        Path file=folder.newFile("queries.any").toPath();
        String source="<queries label='🍐'><entry sql=\""+SQL.replace("[","&#91;")+"\" example='"+SQL+"'>"+
                "<body><![CDATA["+SQL+"]]></body></entry><!-- 한글 --></queries>";
        Files.write(file,source.getBytes(StandardCharsets.UTF_8));
        MigrationResult result=convert(file,"xml","queries.entry.@sql","queries.*.body");
        assertEquals(0,result.exitCode());
        assertEquals(2,result.getPlan().size());
        assertTrue(result.getPlan().stream().allMatch(item->item.changes>0));
        assertTrue(result.getPlan().get(0).ranges.stream().anyMatch(r->r.start==source.indexOf("&#91;")));
        assertTrue(result.getPlan().get(1).ranges.stream().anyMatch(r->r.start==source.lastIndexOf("[OrderId]")));
        assertArrayEquals(source.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(file));
        Files.write(file,("<mapper namespace='m'><select id='q'>"+SQL+"</select></mapper>").getBytes(StandardCharsets.UTF_8));
        assertNotEquals(0,convert(file,"xml","mapper.select").exitCode());
        assertThrows(IllegalArgumentException.class,()->SourceFormat.values("**/*","xml",Collections.singletonList("q.@*")));
    }

    @Test public void escapedScalarsKeepIndependentBoundariesAcrossLineContinuations() throws Exception {
        String escaped="\\u005bOrderId\\u005d";
        for (String kind:Arrays.asList("properties","yaml","json","xml")) {
            String label=kind.equals("xml")?"&#91;OrderId&#93;":escaped;
            String split=kind.equals("properties") || kind.equals("yaml")?"\\\r\n    ":"";
            String sql="SELECT /* 🍐 */ CAST(7 AS INT) AS "+split+label+split+" /* keep */";
            String source=kind.equals("properties")?"q="+sql:kind.equals("yaml")?"q: \""+sql+"\"":
                    kind.equals("xml")?"<q>"+sql.replace("🍐","&#x1F350;")+"</q>":"{\"q\":\""+sql+"\"}";
            Path file=folder.newFile().toPath();
            Files.write(file,source.getBytes(StandardCharsets.UTF_8));
            MigrationResult result=convert(file,kind,"q");
            assertEquals(kind,0,result.exitCode());
            MigrationResult.Change edit=result.getPlan().get(0).ranges.get(0);
            assertEquals(kind,label,source.substring(edit.start,edit.end));
            assertEquals(kind,source.indexOf(label),edit.start);
        }
    }

    @Test public void incompleteMappingCannotPublishAnEarlierEditFromTheSameScalar() throws Exception {
        String source="queries.broken="+SQL+"; "+SQL.replace("OrderId","A\\\r\n  \"B")+
                "\r\nqueries.next="+SQL.replace("OrderId","next")+"\r\n";
        Path file=folder.newFile("atomic.properties").toPath();
        Files.write(file,source.getBytes(StandardCharsets.UTF_8));
        MigrationResult result=convert(file,"properties","queries.*");
        assertEquals("STRUCTURED_CONTINUATION_REVIEW",result.getDiagnostics().get(0).code);
        assertEquals(2,result.getPlan().size());
        assertTrue(result.getPlan().get(0).ranges.isEmpty());
        assertEquals(source.indexOf("[next]"),result.getPlan().get(1).ranges.get(0).start);
        assertArrayEquals(source.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(file));
    }

    @Test public void escapedKeysAreDiscoveredWithoutGuessingWriteAuthority() throws Exception {
        Path file=folder.newFile("queries.legacy").toPath();
        String source="# inactive SELECT 1\r\n\\u0071uery\\:first="+SQL+"\r\n업무\\ 키="+SQL+"\r\n";
        Files.write(file,source.getBytes(StandardCharsets.UTF_8));
        MigrationResult found=convert(file,"properties");
        assertEquals(2,found.getDiagnostics().size());
        assertTrue(found.getDiagnostics().stream().allMatch(d->d.code.equals("STRUCTURED_PATH_REQUIRED")));
        assertTrue(found.getPlan().stream().noneMatch(entry->entry.changes!=0));
        MigrationResult selected=convert(file,"properties","query:first","업무 키");
        assertEquals(0,selected.exitCode());
        assertEquals(2,selected.progress.ready);
        assertArrayEquals(source.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(file));
    }

    @Test public void equalLengthTypeEditsRetainPhysicalContinuationGaps() throws Exception {
        for (String kind:Arrays.asList("properties","yaml")) {
            String gap="\\\r\n    ";
            String raw="NU"+gap+"MER"+gap+"IC";
            String changed="DE"+gap+"CIM"+gap+"AL";
            String sql="SELECT CAST(7 AS "+raw+"(5,0)) AS n";
            String source=(kind.equals("yaml")?"q: \""+sql+"\"":"q="+sql)+"\r\n";
            Path file=folder.newFile("split."+kind).toPath();
            Files.write(file,source.getBytes(StandardCharsets.UTF_8));
            MigrationRequest request=MigrationRequest.builder().source(file).from("postgresql").to("mysql")
                    .format(SourceFormat.values("**/*",kind,Collections.singletonList("q"))).build();
            try (JsmSession session=Jsm.open()) {
                MigrationResult result=session.convert(request);
                assertEquals(kind+" "+result.getDiagnostics().stream().map(item->item.code).collect(java.util.stream.Collectors.toList()),0,result.exitCode());
                String hash=io.utililabs.jsm.source.FileInput.hash(changed.getBytes(StandardCharsets.UTF_8));
                assertTrue(kind,result.getPlan().stream().flatMap(entry->entry.ranges.stream()).anyMatch(edit->
                        edit.start==source.indexOf(raw) && edit.end==source.indexOf(raw)+raw.length() && hash.equals(edit.afterHash)));
                assertArrayEquals(source.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(file));
            }
        }
    }

    @Test public void continuationMismatchPreservesOtherPropertyPlans() throws Exception {
        String original="queries.first="+SQL+"\nqueries.cross="+SQL.replace("OrderId","A\\\r\n  \"B")+
                "\nqueries.last="+SQL+"\n";
        Path file=folder.newFile("mixed.properties").toPath();
        Files.write(file,original.getBytes(StandardCharsets.UTF_8));
        MigrationResult result=convert(file,"properties","queries.*");
        assertEquals(3,result.getPlan().size());
        assertEquals("STRUCTURED_CONTINUATION_REVIEW",result.getDiagnostics().get(0).code);
        assertEquals(2,result.progress.ready);
        assertEquals(2,result.getPlan().stream().filter(entry->entry.changes==1).count());
        assertArrayEquals(original.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(file));
    }

    @Test public void targetBlockFailureRetainsSourceDiagnostics() throws Exception {
        String original="BEGIN first\nSELECT CAST(7 AS INT) AS \"X\"\nEND\nBEGIN broken\nSELECT [bad\nEND\n";
        Path file=folder.newFile("mixed.qry").toPath();
        Files.write(file,original.getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(file).from("postgresql").to("sqlserver")
                    .format(SourceFormat.blocks("**/*.qry","BEGIN {id}","END")).build());
            Set<String> codes=new HashSet<>();
            result.getDiagnostics().forEach(d->codes.add(d.code));
            assertTrue(codes.toString(),codes.contains("BLOCK_SQL_BOUNDARY_UNCERTAIN"));
            assertEquals(2,codes.size());
            assertEquals(2,result.getPlan().size());
            assertTrue(result.getPlan().stream().allMatch(entry->entry.changes==0));
        }
    }

    @Test public void patchOnlySelectedJsonEscapeWithCorrectBomAndUnicodeOffsets() throws Exception {
        String original = "\ufeff{\"설명\":\"🍐\",\"a.b\":{\"sql\":\"untouched\"},\"q\":[{\"sql\":\"" +
                SQL.replace("[", "\\u005b") + "\"}],\"example\":\"" + SQL + "\"}";
        Path file = folder.newFile("queries.any").toPath();
        byte[] bytes = original.getBytes(StandardCharsets.UTF_8);
        Files.write(file, bytes);
        MigrationResult result = convert(file, "json", "q.*.sql");
        assertEquals(0, result.exitCode());
        assertEquals(1, result.getPlan().size());
        MigrationResult.Change edit = result.getPlan().get(0).ranges.get(0);
        assertEquals("\\u005bOrderId]", new String(bytes, edit.byteStart, edit.byteEnd - edit.byteStart, StandardCharsets.UTF_8));
        assertArrayEquals(bytes, Files.readAllBytes(file));
        assertNotEquals(result.configurationHash, convert(file, "json", "q.0.sql").configurationHash);
        assertEquals("STRUCTURED_PATH_NOT_FOUND", convert(file, "json", "a.b.sql").getDiagnostics().get(0).code);
    }

    @Test public void containerScriptsKeepIndependentStatementIdsAndFileCoordinates() throws Exception {
        String script=SQL+"; "+SQL.replace("OrderId","NextId")+";";
        for (String kind:Arrays.asList("json","yaml","properties","xml","blocks")) {
            String source,base="value-1",key="q";
            switch (kind) {
                case "json": source="{\"q\":\""+script+"\"}"; break;
                case "yaml": source="q: '"+script+"'"; break;
                case "xml": source="<root><q>"+script+"</q></root>"; key="root.q"; break;
                case "blocks": source="BEGIN orders\r\n"+script+"\r\nEND\r\n"; base="orders"; break;
                default: source="q="+script;
            }
            Path file=folder.newFile("two."+kind).toPath();
            Files.write(file,source.getBytes(StandardCharsets.UTF_8));
            SourceFormat format=kind.equals("blocks")?SourceFormat.blocks("**/*","BEGIN {id}","END"):
                    SourceFormat.values("**/*",kind,Collections.singletonList(key));
            try (JsmSession session=Jsm.open()) {
                MigrationResult result=session.convert(MigrationRequest.builder().source(file).from("sqlserver")
                        .to("postgresql").format(format).build());
                assertEquals(kind,0,result.exitCode());
                assertEquals(kind,2,result.getPlan().size());
                for (int i=0;i<2;i++) {
                    MigrationResult.Entry entry=result.getPlan().get(i);
                    assertEquals(base+"/"+(i+1),entry.queryId);
                    MigrationResult.Change edit=entry.ranges.get(0);
                    assertEquals(i==0?"[OrderId]":"[NextId]",source.substring(edit.start,edit.end));
                }
            }
        }
    }

    @Test public void yamlLineSplicesSurviveAlongsideInvalidUnicodeFiles() throws Exception {
        Path dir=folder.newFolder("mixed").toPath();
        String alias="[Ord\\\r\n   er\\u0049d]";
        String healthy="q: \""+SQL.replace("[OrderId]",alias)+"\"\r\n";
        Files.write(dir.resolve("a.yaml"),"q: \"\\Uffffffff\"".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("b.yaml"),healthy.getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("c.yaml"),"q: \"\\ud800\"".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("d.yaml"),healthy.getBytes(StandardCharsets.UTF_8));
        MigrationResult result=convert(dir,"yaml","q");
        assertNotEquals(0,result.exitCode());
        assertEquals(2,result.getDiagnostics().stream().filter(d->"STRUCTURED_SYNTAX".equals(d.code)).count());
        assertEquals(2,result.getPlan().stream().filter(e->e.changes==1).count());
        for (MigrationResult.Entry entry:result.getPlan()) for (MigrationResult.Change change:entry.ranges)
            assertEquals(alias,healthy.substring(change.start,change.end));
    }

    @Test public void yamlStylesPreserveHeaderCommentsCrlfAndRepeatedTokens() throws Exception {
        String sql = SQL.replace(" AS [OrderId]", " /* [OrderId] */ AS [OrderId]");
        String original = "# 🍐\r\nqueries:\r\n  - sql: |2- # [OrderId]\r\n      " + sql +
                "\r\n  - sql: >-\r\n      SELECT CAST(7 AS INT)\r\n      AS [OrderId]" +
                "\r\n  - sql: '" + sql + "'\r\nother: \"" + sql + "\"\r\n";
        Path file = folder.newFile("queries.yaml").toPath();
        byte[] bytes = original.getBytes(StandardCharsets.UTF_8);
        Files.write(file, bytes);
        MigrationResult result = convert(file, "yaml", "queries.*.sql");
        assertEquals(0, result.exitCode());
        assertEquals(3, result.getPlan().size());
        for (MigrationResult.Entry entry : result.getPlan()) {
            assertEquals("READY_STATIC", entry.status);
            MigrationResult.Change edit = entry.ranges.get(0);
            assertEquals("[OrderId]", original.substring(edit.start, edit.end));
            assertEquals("AS ", original.substring(edit.start - 3, edit.start));
            assertEquals("[OrderId]", new String(bytes, edit.byteStart, edit.byteEnd - edit.byteStart, StandardCharsets.UTF_8));
        }
        assertArrayEquals(bytes, Files.readAllBytes(file));
    }

    @Test public void reportAmbiguityAndRejectConflictingContainerEvidence() throws Exception {
        Path file = folder.newFile("q.json").toPath();
        String[][] cases = {
                {"json", "{\"q\":\"x\",\"q\":\"y\"}", "STRUCTURED_DUPLICATE_KEY"},
                {"json", "{\"q\":\"x\",}", "STRUCTURED_SYNTAX"},
                {"json", "{\"q\":true}", "STRUCTURED_STRING_REQUIRED"},
                {"yaml", "q: &s 'abc'\nother: *s", "STRUCTURED_SHARED_VALUE"},
                {"yaml", "q: !custom 'abc'", "STRUCTURED_EXPLICIT_TAG"},
                {"yaml", "q: abc\nq: abc", "STRUCTURED_DUPLICATE_KEY"}
        };
        for (String[] c : cases) {
            Files.write(file, c[1].getBytes(StandardCharsets.UTF_8));
            MigrationResult result = convert(file, c[0], "q");
            assertEquals(c[1], c[2], result.getDiagnostics().get(0).code);
            assertEquals(0, result.getPlan().get(0).changes);
        }
        Files.write(file, ("{\"q\":\"\\u0053ELECT CAST(7 AS INT) AS [OrderId]\"}").getBytes(StandardCharsets.UTF_8));
        assertEquals("STRUCTURED_PATH_REQUIRED", convert(file, "json").getDiagnostics().get(0).code);
    }

    @Test public void propertiesPreserveContinuationEscapesCommentsAndUnselectedValues() throws Exception {
        String original = "! 업무 SELECT CAST(1 AS INT) AS [DoNotUse]\\\r\n" +
                "select: 화면 설명\r\n" +
                "queries.업무\\ 키 \t :  SELECT CAST(7 AS INT) AS \\u005bOr\\\r\n" +
                "\t  d\\u0065rId]\r\n" +
                "other=" + SQL + "\r\n";
        Path file = folder.newFile("service.properties").toPath();
        byte[] bytes = original.getBytes(StandardCharsets.UTF_8);
        Files.write(file, bytes);
        MigrationResult result = convert(file, "properties", "queries.*");
        assertEquals(0, result.exitCode());
        assertEquals(1, result.getPlan().size());
        MigrationResult.Change edit = result.getPlan().get(0).ranges.get(0);
        String raw = original.substring(edit.start, edit.end);
        assertEquals("\\u005bOr\\\r\n\t  d\\u0065rId]", raw);
        assertEquals(io.utililabs.jsm.source.FileInput.hash("\"Or\\\r\n\t  d\\u0065rId\"".getBytes(StandardCharsets.UTF_8)),edit.afterHash);
        assertEquals(raw, new String(bytes, edit.byteStart, edit.byteEnd - edit.byteStart, StandardCharsets.UTF_8));
        assertEquals(0, convert(file, "properties", "queries.업무 키").exitCode());
        MigrationResult unspecified = convert(file, "properties");
        assertTrue(unspecified.getDiagnostics().stream().allMatch(d -> d.code.equals("STRUCTURED_PATH_REQUIRED")));
        assertEquals(2, unspecified.getDiagnostics().size());
        assertArrayEquals(bytes, Files.readAllBytes(file));
    }

    @Test public void propertiesUseJavaEscapeRulesForKeysAndProtectAmbiguousInput() throws Exception {
        Path file = folder.newFile("bundle.legacy").toPath();
        Files.write(file, ("query\\:a = " + SQL + "\r" + "query\\u003aa=" + SQL).getBytes(StandardCharsets.UTF_8));
        assertEquals("STRUCTURED_DUPLICATE_KEY", convert(file, "properties", "query:a").getDiagnostics().get(0).code);
        Files.write(file, ("query\\:a=" + SQL + "\nnotes=bad\\u0G00").getBytes(StandardCharsets.UTF_8));
        MigrationResult invalid = convert(file, "properties", "query:a");
        assertEquals("STRUCTURED_PROPERTY_ESCAPE", invalid.getDiagnostics().get(0).code);
        assertEquals(2, invalid.getDiagnostics().get(0).line);
        assertEquals(0, invalid.getPlan().get(0).changes);
        Files.write(file, ("! commentaire\nquery\\:a\t" + SQL.replace("INT", "\\u004\\\n  9NT") +
                "\nexemple=ol\u00e9").getBytes(StandardCharsets.ISO_8859_1));
        try (JsmSession session = Jsm.open()) {
            MigrationResult legacy = session.convert(MigrationRequest.builder().source(file).from("sqlserver").to("postgresql")
                    .encoding(StandardCharsets.ISO_8859_1)
                    .format(SourceFormat.values("**/*", "properties", Collections.singletonList("query:a"))).build());
            assertEquals(0, legacy.exitCode());
            assertEquals("READY_STATIC", legacy.getPlan().get(0).status);
        }
    }
}
