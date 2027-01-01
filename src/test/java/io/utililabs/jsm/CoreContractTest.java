package io.utililabs.jsm;

import io.utililabs.jsm.api.MigrationResult;
import io.utililabs.jsm.api.SourceFormat;
import io.utililabs.jsm.api.SourceProfile;
import io.utililabs.jsm.sql.*;
import io.utililabs.jsm.source.*;
import io.utililabs.jsm.extract.MapperXml;
import io.utililabs.jsm.extract.UnitPlan;
import java.util.*;
import java.nio.charset.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class CoreContractTest {
    @Test public void sharedLocationIndexRetainsSplitNewlinesAndCodePoints() throws Exception {
        String pad=String.join("",Collections.nCopies(2047,"가"));
        String text=pad+"\r\n"+pad.substring(1)+"\uD83D\uDE00한";
        java.util.function.IntFunction<int[]> locations=Span.locations(text);
        java.util.concurrent.ExecutorService pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.CyclicBarrier start=new java.util.concurrent.CyclicBarrier(2);
            List<java.util.concurrent.Future<?>> reads=new ArrayList<>();
            for (int offset:new int[]{4098,4097}) reads.add(pool.submit(()->{
                start.await(5,java.util.concurrent.TimeUnit.SECONDS);
                assertArrayEquals(Span.location(text,offset),locations.apply(offset));
                assertArrayEquals(new int[]{2,1},locations.apply(2049));
                assertArrayEquals(new int[]{1,2048},locations.apply(2047));
                return null;
            }));
            for (java.util.concurrent.Future<?> read:reads) read.get(10,java.util.concurrent.TimeUnit.SECONDS);
            assertArrayEquals(new int[]{2,2049},locations.apply(text.length()));
        } finally { pool.shutdownNow(); }
    }

    @Test public void boundedEncoderRetainsThePrefixAcrossMultibyteExpansion() throws Exception {
        String ascii=String.join("",Collections.nCopies(2047,"a"));
        for (Charset charset:Arrays.asList(StandardCharsets.UTF_8,StandardCharsets.UTF_16LE,StandardCharsets.UTF_16BE,
                Charset.forName("MS949"),Charset.forName("EUC-KR"))) {
            String bom=charset.name().startsWith("UTF")?"\uFEFF":"";
            String original="-- 주석\r\nX\n";
            String wide=bom.isEmpty()?"한":"\uD83D\uDE00";
            String replacement=ascii+wide+ascii+wide+"한국";
            SourceDocument source=SourceDocument.decode((bom+original).getBytes(charset),charset);
            int at=original.indexOf('X');
            List<TextEdit> edits=Collections.singletonList(new TextEdit(new Span(at,at+1),"X",replacement,"fixture"));
            SourceDocument.Patch patch=source.prepare(edits);
            patch.verify(edits,null);
            assertArrayEquals((bom+original.replace("X",replacement)).getBytes(charset),patch.materialize());
        }
    }

    @Test public void patchCardinalityCannotAllocateFromAnUntrustedListOrBypassEvidence() throws Exception {
        SourceDocument doc=SourceDocument.decode("a".getBytes(StandardCharsets.UTF_8),null);
        TextEdit edit=new TextEdit(new Span(0,1),"a","b","fixture");
        List<TextEdit> huge=Collections.nCopies(Integer.MAX_VALUE,edit);
        assertEquals("PATCH_SOURCE_CONFLICT",assertThrows(SourceDocument.PatchRejected.class,
                ()->doc.prepare(huge)).getMessage());
        List<TextEdit> changed=new AbstractList<TextEdit>() {
            @Override public int size() { return 1; }
            @Override public TextEdit get(int i) { throw new ConcurrentModificationException(); }
        };
        assertThrows(SourceDocument.PatchRejected.class,()->doc.planRanges(changed,null));
        SourceDocument.Patch patch=doc.prepare(Collections.singletonList(edit));
        assertEquals("PATCH_EVIDENCE_MISMATCH",assertThrows(SourceDocument.PatchRejected.class,
                ()->patch.verify(changed,null)).getMessage());
        assertThrows(java.util.concurrent.CancellationException.class,()->patch.verify(Collections.singletonList(edit),()->true));
        assertArrayEquals(new byte[]{98},patch.materialize());
    }

    @Test public void candidateBufferIsCheckedBeforeAllocationAndUnchangedSourceIsReused() {
        String replacement=new String(new char[65536]).replace((char)0,'x');
        long available=Math.min(Integer.MAX_VALUE-8L,Runtime.getRuntime().maxMemory()/8L);
        int count=(int)(available/(2L*replacement.length()))+1;
        String original=replacement.substring(0,count);
        TextEdit.Preview untouched=new TextEdit.Preview(original,Integer.MAX_VALUE);
        assertSame(original,untouched.finish());
        TextEdit.Preview expanded=new TextEdit.Preview(original,Integer.MAX_VALUE);
        for (int i=0;i<count;i++)
            assertTrue(expanded.append(new TextEdit(new Span(i,i+1),"x",replacement,"fixture")));
        assertTrue(expanded.oversized());
        assertEquals("PATCH_SIZE_LIMIT",assertThrows(IllegalStateException.class,expanded::finish).getMessage());
    }

    @Test @SuppressWarnings({"rawtypes","unchecked"})
    public void malformedBuilderInputsFailBeforeDiscovery() {
        io.utililabs.jsm.api.MigrationRequest.Builder builder=io.utililabs.jsm.api.MigrationRequest.builder();
        Collection mixed=Arrays.asList(java.nio.file.Paths.get("a.sql"),"private");
        assertEquals("SOURCE_PATH_REQUIRED",assertThrows(IllegalArgumentException.class,
                ()->builder.sources(mixed)).getMessage());
        assertThrows(IllegalArgumentException.class,()->builder.referenceRoots(mixed));
        assertThrows(IllegalArgumentException.class,()->builder.include(mixed));
        assertThrows(IllegalArgumentException.class,()->builder.addExtensions(mixed));
        assertThrows(IllegalArgumentException.class,()->builder.progressListener(null));
        assertThrows(IllegalArgumentException.class,()->builder.cancelled(null));
        assertThrows(IllegalArgumentException.class,()->builder.limits(null));
        assertThrows(IllegalArgumentException.class,()->builder.sourceProfile(null));
        assertThrows(IllegalArgumentException.class,()->builder.format(null));
        List badIds=Arrays.asList("ok",42);
        Map badNames=Collections.singletonMap("name",42);
        SourceFormat blocks=SourceFormat.blocks("*.qry","BEGIN_QUERY {id}","END_QUERY");
        assertThrows(IllegalArgumentException.class,()->blocks.withFragments("USE_PART {id}",badIds));
        assertThrows(IllegalArgumentException.class,()->blocks.withLineComments(badNames));
        assertThrows(IllegalArgumentException.class,()->SourceFormat.values("*.xml","xml",badIds));
        SourceProfile profile=SourceProfile.files("*.sql",new DialectProfile(Dialect.POSTGRESQL,"16"));
        assertThrows(IllegalArgumentException.class,
                ()->profile.withObjectMappings(badNames,Collections.emptyMap(),Collections.emptyMap()));
        assertThrows(IllegalArgumentException.class,()->MigrationResult.summarize(mixed,MigrationResult.Dimension.FILE));
        assertThrows(IllegalArgumentException.class,()->MigrationResult.summarize(Collections.emptyList(),(MigrationResult.Dimension)null));
    }

    @Test public void encodedEditsKeepTheirInsertionDependencies() {
        TextEdit local=TextEdit.insertion(3,"\"","suffix","prefix").withEvidence("a","b");
        TextEdit mapped=local.remap(new Span(12,12),"","&quot;");
        assertTrue(local.sameOwnership(mapped));
        assertFalse(local.sameOwnership(new TextEdit(new Span(12,12),"","&quot;","suffix","a","b")));
        assertFalse(local.sameOwnership(mapped.withEvidence("a","other")));
        assertFalse(local.sameOwnership(mapped.remap(new Span(12,13),"x","&quot;")));
        assertFalse(local.sameOwnership(null));
    }

    @Test public void streamedTokenBytesPartitionOriginalDocuments() throws Exception {
        for (Charset cs:Arrays.asList(StandardCharsets.UTF_8,StandardCharsets.UTF_16LE,
                StandardCharsets.UTF_16BE,Charset.forName("EUC-KR"))) {
            boolean unicode=cs.name().startsWith("UTF");
            String text="-- 한글\r\nSELECT '문자"+(unicode?"😀":"")+" /* 그대로 */', #{항목} /* 이력 */\n";
            byte[] bytes=((unicode?"\ufeff":"")+text).getBytes(cs);
            SourceDocument doc=SourceDocument.decode(bytes,cs);
            assertEquals(text,doc.text);
            Span.Cursor positions=new Span.Cursor(text);
            for (int offset=0;offset<=text.length();offset++) if (Span.scalarRange(text,offset,offset))
                assertArrayEquals(doc.location(offset),positions.at(offset));
            for (Dialect dialect:Dialect.values()) {
                int[] cursor={0,bytes.length-text.getBytes(cs).length};
                SqlLexer.scanDocument(doc,new DialectProfile(dialect,dialect.baseline),SqlLexer.Templates.MYBATIS,(token,range)->{
                    assertEquals(cursor[0],token.span.start);
                    assertEquals(cursor[1],range.start);
                    assertEquals(token.span.in(text),new String(bytes,range.start,range.end-range.start,cs));
                    assertArrayEquals(Span.location(text,token.span.end),doc.location(token.span.end));
                    cursor[0]=token.span.end;
                    cursor[1]=range.end;
                });
                assertArrayEquals(new int[]{text.length(),bytes.length},cursor);
            }
            SourceDocument.ByteCursor cursor=doc.byteCursor();
            if (unicode) {
                int split=text.indexOf("😀")+1;
                assertThrows(SourceDocument.PatchRejected.class,()->cursor.range(new Span(0,split)));
            }
            cursor.range(new Span(0,text.length()));
            assertThrows(SourceDocument.PatchRejected.class,()->cursor.range(new Span(0,1)));
        }
    }

    @Test public void analysisOnlyOffsetsHonorCancellationWithoutReplayingThePatch() throws Exception {
        byte[] bytes=String.join("",Collections.nCopies(20000," ")).getBytes(StandardCharsets.UTF_8);
        java.util.concurrent.atomic.AtomicInteger checks=new java.util.concurrent.atomic.AtomicInteger();
        assertThrows(java.util.concurrent.CancellationException.class,
                ()->SourceDocument.xmlOpening(bytes,null,()->checks.incrementAndGet()>1));
        SourceDocument doc=SourceDocument.decode(bytes,null);
        assertThrows(java.util.concurrent.CancellationException.class,
                ()->doc.planRanges(Collections.emptyList(),()->true,false));
        assertTrue(doc.planRanges(Collections.emptyList(),()->false,false).isEmpty());
    }

    @Test public void patchCoordinatesUseOneOwnerSnapshotAcrossCallbacks() throws Exception {
        SourceDocument doc=SourceDocument.decode("AB".getBytes(StandardCharsets.UTF_8),StandardCharsets.UTF_8);
        TextEdit a=new TextEdit(new Span(0,1),"A","Q","first");
        TextEdit b=new TextEdit(new Span(1,2),"B","Z","second");
        List<TextEdit> owners=new ArrayList<>(Arrays.asList(b,a));
        List<Span> ranges=doc.planRanges(owners,()->{ owners.clear(); return false; });
        assertEquals(Arrays.asList(b.range,a.range),ranges);
        SourceDocument.Patch patch=doc.prepare(Arrays.asList(a,b));
        List<TextEdit> invalid=Arrays.asList(null,b);
        assertThrows(SourceDocument.PatchRejected.class,()->doc.planRanges(invalid,null));
        assertThrows(SourceDocument.PatchRejected.class,()->patch.verify(invalid,null));
        patch.verify(Arrays.asList(a,b),null);
        assertThrows(java.util.concurrent.CancellationException.class,()->patch.materialize(()->true));
        assertArrayEquals("QZ".getBytes(StandardCharsets.UTF_8),patch.materialize());
    }

    @Test public void interleavedOwnersKeepPhysicalByteCoordinates() throws Exception {
        SourceDocument doc=SourceDocument.decode("한A😀B끝C".getBytes(StandardCharsets.UTF_8),StandardCharsets.UTF_8);
        TextEdit a=new TextEdit(new Span(1,2),"A","XY","first");
        TextEdit b=new TextEdit(new Span(4,5),"B","Y","second");
        TextEdit c=new TextEdit(new Span(6,7),"C","Z","third");
        List<TextEdit> units=Collections.unmodifiableList(Arrays.asList(c,a,b));
        List<Span> spans=doc.planRanges(units,()->false);
        assertEquals(12,spans.get(0).start);
        assertEquals(3,spans.get(1).start);
        assertEquals(8,spans.get(2).start);
        assertSame(c,units.get(0));
        assertThrows(SourceDocument.PatchRejected.class,()->doc.planRanges(Arrays.asList(c,a,c),null));
    }

    @Test public void bytePositionsMatchOriginalEncodingAcrossDecoderBlocks() throws Exception {
        for (Charset charset:Arrays.asList(StandardCharsets.UTF_8,StandardCharsets.UTF_16LE,StandardCharsets.UTF_16BE,
                StandardCharsets.US_ASCII,StandardCharsets.ISO_8859_1,Charset.forName("MS949"),Charset.forName("EUC-KR"))) {
            String padding=String.join("",Collections.nCopies(2047,"a"));
            String suffix=charset.canEncode() && charset.newEncoder().canEncode("😀")?"😀한글":
                    charset.newEncoder().canEncode("한글")?"한글":"ascii";
            String prefix=padding+suffix+"\r\n";
            String mark=charset.name().startsWith("UTF-")?"\ufeff":"";
            byte[] bytes=(mark+prefix+"X").getBytes(charset);
            SourceDocument doc=SourceDocument.decode(bytes,charset);
            SourceDocument.Patch patch=doc.prepare(Collections.singletonList(
                    new TextEdit(new Span(prefix.length(),prefix.length()+1),"X","YZ","name")));
            assertEquals((mark+prefix).getBytes(charset).length,patch.ranges.get(0).start);
            assertEquals(bytes.length,patch.ranges.get(0).end);
            assertArrayEquals((mark+prefix+"YZ").getBytes(charset),patch.materialize());
        }
    }

    @Test public void replayChecksByteSegmentsAcrossDecoderBuffersAndRejectsSubstitution() throws Exception {
        String prefix=String.join("",Collections.nCopies(4095,"x"))+"\uD83D\uDE00";
        String body=prefix+"ABC\r\n\uD55C";
        int start=prefix.length();
        Span slot=new Span(start,start+1);
        TextEdit change=new TextEdit(slot,"A","\uD55C","name");
        for (Charset cs:Arrays.asList(StandardCharsets.UTF_8,StandardCharsets.UTF_16BE,StandardCharsets.UTF_16LE)) {
            SourceDocument doc=SourceDocument.decode(("\ufeff"+body).getBytes(cs),cs);
            SourceDocument.Patch patch=doc.prepare(Collections.singletonList(change));
            assertThrows(java.util.concurrent.CancellationException.class,
                    ()->doc.prepare(Collections.singletonList(change),()->true));
            patch.verify(Collections.singletonList(change),()->false);
            assertThrows(java.util.concurrent.CancellationException.class,
                    ()->patch.verify(Collections.singletonList(change),()->true));
            for (TextEdit wrong:Arrays.asList(new TextEdit(slot,"A","B","name"),
                    new TextEdit(new Span(start+1,start+2),"B","\uD55C","name")))
                assertThrows(SourceDocument.PatchRejected.class,()->patch.verify(Collections.singletonList(wrong),null));
            patch.verify(Collections.singletonList(change),null);
        }
    }

    @Test public void suppliedCandidateMustPreserveEveryUnownedByteAndReplacement() throws Exception {
        for (Charset cs:Arrays.asList(StandardCharsets.UTF_8,StandardCharsets.UTF_16LE,StandardCharsets.UTF_16BE,
                Charset.forName("MS949"),Charset.forName("EUC-KR"))) {
            String mark=cs.name().startsWith("UTF")?"\ufeff":"";
            String prefix="/* \uD55C */\r\n";
            String middle=" -- \uC8FC\uC11D\r\n";
            String source=prefix+"X"+middle+"YZ;";
            int first=prefix.length(),last=source.indexOf("YZ");
            SourceDocument.Patch patch=SourceDocument.decode((mark+source).getBytes(cs),cs).prepare(Arrays.asList(
                    new TextEdit(new Span(first,first+1),"X","longer","name"),
                    new TextEdit(new Span(last,last+2),"YZ","","drop")));
            byte[] expected=(mark+prefix+"longer"+middle+";").getBytes(cs);
            assertTrue(patch.matches(expected));
            for (int i=0;i<expected.length;i++) {
                expected[i]^=1;
                assertFalse(patch.matches(expected));
                expected[i]^=1;
            }
            assertFalse(patch.matches(Arrays.copyOf(expected,expected.length-1)));
            assertArrayEquals(expected,patch.materialize());
        }
    }

    @Test public void patchCannotExposeNewByteOrderMarkAcrossEditBoundaries() throws Exception {
        for (Charset charset:Arrays.asList(StandardCharsets.UTF_8,StandardCharsets.UTF_16LE,StandardCharsets.UTF_16BE)) {
            SourceDocument doc=SourceDocument.decode("x\ufeffa".getBytes(charset),charset);
            TextEdit deletion=new TextEdit(new Span(0,1),"x","","prefix");
            assertEquals("ENCODING_BOM_CHANGED",assertThrows(SourceDocument.PatchRejected.class,
                    ()->doc.prepare(Collections.singletonList(deletion))).getMessage());
            SourceDocument marked=SourceDocument.decode("\ufeffx\ufeffa".getBytes(charset),charset);
            assertArrayEquals("\ufeff\ufeffa".getBytes(charset),marked.patch(Collections.singletonList(deletion)));
        }
        SourceDocument latin=SourceDocument.decode("x\u00bf".getBytes(StandardCharsets.ISO_8859_1),StandardCharsets.ISO_8859_1);
        TextEdit prefix=new TextEdit(new Span(0,1),"x","\u00ef\u00bb","prefix");
        assertThrows(SourceDocument.PatchRejected.class,()->latin.prepare(Collections.singletonList(prefix)));
    }

    @Test public void patchOrderProtectsMultibyteBoundariesAndDuplicateInsertions() throws Exception {
        for (Charset charset:Arrays.asList(StandardCharsets.UTF_8,StandardCharsets.UTF_16LE,StandardCharsets.UTF_16BE)) {
            SourceDocument doc=SourceDocument.decode("가😀a\r\n".getBytes(charset),charset);
            TextEdit prefix=new TextEdit(new Span(3,3),"","(","open");
            TextEdit token=new TextEdit(new Span(3,4),"a","b","name");
            TextEdit end=new TextEdit(new Span(4,4),"",")","close");
            List<TextEdit> edits=Arrays.asList(token,end,prefix);
            edits.sort(TextEdit.ORDER);
            SourceDocument.Patch patch=doc.prepare(edits);
            assertEquals("가😀".getBytes(charset).length,patch.ranges.get(0).start);
            assertArrayEquals("가😀(b)\r\n".getBytes(charset),patch.materialize());
            assertThrows(IllegalArgumentException.class,()->doc.prepare(Arrays.asList(prefix,prefix)));
            assertThrows(IllegalArgumentException.class,()->doc.prepare(Arrays.asList(token,prefix)));
            assertThrows(IllegalArgumentException.class,()->doc.prepare(Collections.singletonList(
                    new TextEdit(new Span(2,2),"","!","split"))));
        }
    }

    @Test public void commentBodyAndExecutionBoundary() throws Exception {
        String source="# NVL(:old); 작성 이력\nselect cast(-7 as signed) as " + (char)96 + "ResultID" + (char)96;
        SqlPlan p=new ScriptPlanner().plan(source,Dialect.MYSQL,Dialect.SQLSERVER);
        assertEquals(p.diagnostic,SqlPlan.Status.READY_STATIC,p.status);
        assertEquals("-- NVL(:old); 작성 이력\nselect cast(-7 as bigint) as [ResultID]",p.candidate);
        assertEquals(3,p.edits.size());
        // A nested comment cannot remain a block on a non-nesting target.
        // Assert the exact body and independently check that no SQL became active.
        SqlPlan shield=new ScriptPlanner().plan("/* inner /* x */ SELECT 1 */",Dialect.POSTGRESQL,Dialect.ORACLE);
        assertEquals(SqlPlan.Status.READY_STATIC,shield.status);
        assertEquals("-- inner /* x */ SELECT 1 ",shield.candidate);
        assertEquals(2,shield.edits.size());
        assertEquals("/*",shield.edits.get(0).original);
        assertEquals("*/",shield.edits.get(1).original);
        List<Token> tokens=new SqlLexer(shield.candidate,Dialect.ORACLE,SqlLexer.Templates.NONE).read();
        assertEquals(1,tokens.size());
        assertEquals(Token.Kind.COMMENT,tokens.get(0).kind);
        for(String raw:Arrays.asList("/*!80000 SELECT 1 */","--+ FULL(t)\nselect 1")) {
            SqlPlan blocked=new ScriptPlanner().plan(raw,Dialect.POSTGRESQL,Dialect.ORACLE);
            assertEquals(raw,blocked.candidate);
            assertTrue(blocked.edits.isEmpty());
        }
    }

    @Test public void sourceCoordinatesCrossBlockBoundariesInEitherDirection() throws Exception {
        String run=String.join("",Collections.nCopies(2047,"가"));
        String text=run+"\r\n"+run.substring(1)+"😀x";
        SourceDocument doc=SourceDocument.decode(text.getBytes(StandardCharsets.UTF_8),StandardCharsets.UTF_8);
        assertArrayEquals(new int[]{2,2049},doc.location(text.length()));
        assertArrayEquals(new int[]{2,1},doc.location(2048));
        assertArrayEquals(new int[]{2,1},doc.location(2049));
        assertArrayEquals(new int[]{1,2048},doc.location(2047));
        assertArrayEquals(new int[]{2,2048},doc.location(4097));
        assertArrayEquals(new int[]{1,1},doc.location(-1));
    }

    @Test public void psqlCommandsRespectQuotedArgumentsAndResumeSqlOnTheSameLine() throws Exception {
        String script="SELECT '\\g' \\g \\echo 'no \\\\ split' \\\\ SELECT 2;";
        assertEquals("ESCAPE_SESSION_REQUIRED",assertThrows(SqlProblem.class,
                ()->ScriptLayout.split(script,Dialect.POSTGRESQL)).getMessage());
        DialectProfile standard=new DialectProfile(Dialect.POSTGRESQL,"16",null,false,
                DialectProfile.TextWidth.UNCONFIRMED,null,DialectProfile.Backslash.LITERAL);
        List<ScriptLayout.Unit> units=ScriptLayout.split(script,standard);
        assertEquals(2,units.stream().filter(u->u.kind==ScriptLayout.Kind.SQL).count());
        assertEquals(2,units.stream().filter(u->u.kind==ScriptLayout.Kind.CLIENT_COMMAND).count());
        assertEquals("SELECT 2",units.get(units.size()-2).span.in(script).trim());
        StringBuilder restored=new StringBuilder();
        for (ScriptLayout.Unit unit:units) restored.append(unit.span.in(script));
        assertEquals(script,restored.toString());
    }

    @Test public void copyExportDoesNotConsumeFollowingStatementsAsData() throws Exception {
        for (String header:Arrays.asList("COPY (SELECT x FROM stdin) TO STDOUT;",
                "\\copy (SELECT x FROM stdin) TO stdout", "\\copy (SELECT 'FROM STDIN') TO stdout")) {
            String sql=header+"\r\nSELECT 2;";
            List<ScriptLayout.Unit> parts=ScriptLayout.split(sql,Dialect.POSTGRESQL);
            assertEquals("SELECT 2",parts.get(parts.size()-2).span.in(sql).trim());
        }
    }

    @Test public void copySendCommandKeepsPhysicalDataBoundaries() throws Exception {
        String start="COPY records FROM STDIN ";
        for (String suffix:Arrays.asList("\\g","\\gx","; -- note",";")) {
            String raw=start+suffix+"\nSELECT 1;\n\\. extra\n'not SQL";
            List<ScriptLayout.Unit> units=ScriptLayout.split(raw,Dialect.POSTGRESQL);
            assertEquals(1,units.stream().filter(u->u.kind==ScriptLayout.Kind.SQL).count());
            assertEquals("\nSELECT 1;\n\\. extra\n'not SQL",units.get(units.size()-1).span.in(raw));
            StringBuilder restored=new StringBuilder();
            for (ScriptLayout.Unit u:units) restored.append(u.span.in(raw));
            assertEquals(raw,restored.toString());
        }
        String export="COPY (SELECT x FROM stdin) TO STDOUT \\g destination\nSELECT 2;";
        assertEquals(2,ScriptLayout.split(export,Dialect.POSTGRESQL).stream()
                .filter(u->u.kind==ScriptLayout.Kind.SQL).count());
        for (String command:Arrays.asList("\\echo pending","\\g \\\\ SELECT 3;","\\gexec"))
            assertThrows(SqlProblem.class,()->ScriptLayout.split(start+command+"\nSELECT 2;",Dialect.POSTGRESQL));
    }

    @Test public void clientPayloadCannotBecomeSql() throws Exception {
        for (String header:Arrays.asList("COPY records FROM STDIN;","\\copy records FROM STDIN",
                "COPY records FROM STDIN; -- audit", "COPY records FROM STDIN \\g", "COPY records FROM STDIN\n\\gx")) {
            for (String newline:Arrays.asList("\r","\n","\r\n")) {
                String data="SELECT 1;"+newline+"/* data ' ;"+newline+"\\.";
                String script=header+newline+data+newline+"SELECT 2;";
                List<ScriptLayout.Unit> parts=ScriptLayout.split(script,Dialect.POSTGRESQL);
                assertTrue(parts.stream().anyMatch(unit->unit.kind==ScriptLayout.Kind.CLIENT_COMMAND &&
                        unit.span.in(script).equals(newline+data)));
                assertEquals("SELECT 2",parts.get(parts.size()-2).span.in(script).trim());
                assertEquals(script,new ScriptPlanner().plan(script,Dialect.POSTGRESQL,Dialect.SQLSERVER).candidate);
            }
        }
        String commands=":setvar db demo\n!! ignored\nSELECT 2;";
        assertTrue(ScriptLayout.looksLikeScript(commands,Dialect.SQLSERVER));
        assertEquals(2,ScriptLayout.split(commands,Dialect.SQLSERVER).stream()
                .filter(unit->unit.kind==ScriptLayout.Kind.CLIENT_COMMAND).count());
    }

    @Test public void scriptDiscoveryAndSegmentationShareClientCommandBoundaries() throws Exception {
        for (Dialect db:Dialect.values()) {
            boolean sqlServer=db==Dialect.SQLSERVER,slash=db==Dialect.ORACLE || db==Dialect.TIBERO;
            boolean delimiter=db==Dialect.MYSQL || db==Dialect.MARIADB;
            assertEquals(sqlServer,ScriptLayout.looksLikeScript("GO -- batch\r\nSELECT 1",db));
            assertEquals(slash,ScriptLayout.looksLikeScript("/\t\r\nSELECT 1",db));
            assertEquals(slash,ScriptLayout.looksLikeScript("PROMPT message\nSELECT 1",db));
            assertEquals(delimiter,ScriptLayout.looksLikeScript("DELIMITER $$\nSELECT 1$$",db));
            assertFalse(ScriptLayout.looksLikeScript("GOAL = 1",db));
            assertFalse(ScriptLayout.looksLikeScript("/tmp/file",db));
            assertFalse(ScriptLayout.looksLikeScript("/* GO */ 'DELIMITER $$'",db));
            if (sqlServer || slash) {
                String batch=sqlServer?"GO -- batch\r\nSELECT 1":"/\t\r\nSELECT 1";
                assertEquals(1,ScriptLayout.split(batch,db).stream().filter(u->u.kind==ScriptLayout.Kind.BATCH).count());
            }
            if (delimiter) assertEquals(1,ScriptLayout.split("DELIMITER $$\nSELECT 1$$",db).stream()
                    .filter(u->u.kind==ScriptLayout.Kind.CLIENT_COMMAND).count());
        }
    }

    @Test public void multilingualDelimitersRemainSingleTokens() throws Exception {
        for (String text:Arrays.asList("nq'[가'; -- 주석 ]'","NQ'🐬가'; /* x */ 🐬'","q'🐬x'--🐬'")) {
            List<Token> tokens=new SqlLexer(text,Dialect.ORACLE,SqlLexer.Templates.NONE).read();
            assertEquals(1,tokens.size());
            assertEquals(Token.Kind.STRING,tokens.get(0).kind);
            assertEquals(text,tokens.get(0).span.in(text));
        }
        String text="$업무😀$ -- disabled ; /* $다른$ */ $업무😀$";
        List<Token> tokens=new SqlLexer(text,Dialect.POSTGRESQL,SqlLexer.Templates.NONE).read();
        assertEquals(1,tokens.size());
        assertEquals(Token.Kind.STRING,tokens.get(0).kind);
        assertEquals(text,tokens.get(0).span.in(text));
        assertEquals(3,ScriptLayout.split("SELECT "+text+";SELECT 1",Dialect.POSTGRESQL).size());
    }

    @Test public void lexicalRolesDependOnDialectAndContainer() throws Exception {
        String text="a--b\n'a;--?' /* NVL */ #{x} # tail";
        List<Token> mysql=new SqlLexer(text,Dialect.MYSQL,SqlLexer.Templates.MYBATIS).read();
        assertEquals(2,mysql.stream().filter(t->t.kind==Token.Kind.COMMENT).count());
        assertEquals(1,mysql.stream().filter(t->t.kind==Token.Kind.BIND).count());
        List<Token> pg=new SqlLexer("doc ? 'k' and x::int = $1 -- ?\n$body$;?$body$",Dialect.POSTGRESQL,SqlLexer.Templates.NONE).read();
        assertEquals(1,pg.stream().filter(t->t.kind==Token.Kind.QUESTION).count());
        assertEquals(1,pg.stream().filter(t->t.kind==Token.Kind.BIND).count());
        for(Dialect d:Dialect.values()) {
            String src="SeLeCt /*한😀*/ 'NVL(?)' -- SQL\n";
            int end=0;
            for(Token t:new SqlLexer(src,d,SqlLexer.Templates.NONE).read()) { assertEquals(end,t.span.start); end=t.span.end; }
            assertEquals(src.length(),end);
        }
    }

    @Test public void clientAndProceduralBoundaries() throws Exception {
        String mysql="DELIMITER $$\nCREATE PROCEDURE f() BEGIN SELECT ';'; END$$\nDELIMITER ;\nSELECT 2;";
        List<ScriptLayout.Unit> units=ScriptLayout.split(mysql,Dialect.MYSQL);
        assertEquals(1,units.stream().filter(u->u.kind==ScriptLayout.Kind.ROUTINE).count());
        assertEquals(2,units.stream().filter(u->u.kind==ScriptLayout.Kind.CLIENT_COMMAND).count());
        assertEquals(1,units.stream().filter(u->u.kind==ScriptLayout.Kind.SQL).count());
        assertEquals(1,ScriptLayout.split("select 'GO'\r\nGO 2\r\n",Dialect.SQLSERVER).stream()
                .filter(u->u.kind==ScriptLayout.Kind.BATCH).count());
        assertEquals(1,ScriptLayout.split("select $x$;/**/$x$;",Dialect.POSTGRESQL).stream()
                .filter(u->u.kind==ScriptLayout.Kind.SQL).count());
        assertEquals(1,ScriptLayout.split("select q'[a;b]' from dual;",Dialect.ORACLE).stream()
                .filter(u->u.kind==ScriptLayout.Kind.SQL).count());
    }

    @Test public void targetFunctionSignatureIsRecomputed() {
        SqlEngine engine=new SqlEngine();
        String arg="select ABS(cast(-3 as smallint)) as [ValueX]";
        assertEquals("RESULT_CONTRACT_CHANGED",engine.plan(arg,Dialect.SQLSERVER,Dialect.POSTGRESQL).diagnostic);
        SqlPlan ok=engine.plan(arg.replace("smallint","integer"),Dialect.SQLSERVER,Dialect.POSTGRESQL);
        assertEquals(ok.diagnostic,SqlPlan.Status.READY_STATIC,ok.status);
        assertEquals("select pg_catalog.ABS(cast(-3 as integer)) as \"ValueX\"",ok.candidate);
        assertEquals(arg.replace("smallint","integer"),engine.plan(ok.candidate,Dialect.POSTGRESQL,Dialect.SQLSERVER).candidate);
        assertEquals(SqlPlan.Status.REVIEW_REQUIRED,engine.plan("select abs(cast(-3 as integer)) as x",Dialect.POSTGRESQL,Dialect.SQLSERVER).status);
        assertEquals("FUNCTION_OVERFLOW_CONTRACT",engine.plan("select ABS(cast(-2147483648 as int)) as x",
                Dialect.SQLSERVER,Dialect.POSTGRESQL).diagnostic);
        String miss="select pkg.holiday(x) as d from t";
        assertEquals("QUALIFIED_FUNCTION_MAPPING_REQUIRED",engine.plan(miss,Dialect.ORACLE,Dialect.MYSQL).diagnostic);
    }

    @Test public void conditionalCommentsRespectVersionAndServer() throws Exception {
        ScriptPlanner planner=new ScriptPlanner();
        String source="/*!50712 SELECT 'guarded' */";
        DialectProfile maria=new DialectProfile(Dialect.MARIADB,"10.11");
        DialectProfile pg=new DialectProfile(Dialect.POSTGRESQL,"16");
        assertEquals(SqlPlan.Status.UNCHANGED,planner.plan(source,maria,pg).status);
        DialectProfile mysql=new DialectProfile(Dialect.MYSQL,"8.0");
        SqlPlan shield=planner.plan(source,maria,mysql);
        assertEquals(SqlPlan.Status.READY_STATIC,shield.status);
        assertEquals("#!50712 SELECT 'guarded' ",shield.candidate);
        List<Token> tokens=new SqlLexer(shield.candidate,mysql,SqlLexer.Templates.NONE).read();
        assertEquals(1,tokens.size());
        assertEquals(Token.Kind.COMMENT,tokens.get(0).kind);
        assertFalse(planner.plan(source,mysql,maria).diagnostic.isEmpty());
        assertEquals("EXECUTABLE_COMMENT_PROFILE_REQUIRED",planner.plan("/*!80015 SELECT 1 */",new DialectProfile(Dialect.MYSQL,"8.0"),pg).diagnostic);
    }

    @Test public void firstNonNullInFilter() {
        SqlEngine engine=new SqlEngine();
        String call="isnull(/*first*/cast(null as int), 9)";
        String sql="select 2 as x where "+call+" >= 1";
        SqlPlan result=engine.plan(sql,Dialect.SQLSERVER,Dialect.POSTGRESQL);
        assertEquals(result.diagnostic, sql.replace("isnull","coalesce"),result.candidate);
        assertEquals(1,result.edits.size());
        for (String uncertain:Arrays.asList("select "+call+" as x",
                sql.replace(", 9",", cast(9 as bigint)"),sql.replace(", 9",", pkg.side_effect()")))
            assertEquals(SqlPlan.Status.REVIEW_REQUIRED,engine.plan(uncertain,Dialect.SQLSERVER,Dialect.POSTGRESQL).status);
        assertEquals(SqlPlan.Status.REVIEW_REQUIRED,
                engine.plan("select 2147483648 as x",Dialect.POSTGRESQL,Dialect.SQLSERVER).status);
    }

    @Test public void predicateUsesTargetScopeAndDepthLimit() throws Exception {
        DialectProfile src=new DialectProfile(Dialect.SQLSERVER,null), dst=new DialectProfile(Dialect.POSTGRESQL,null);
        String ddl="CREATE TABLE acct.ledger (qty INT NOT NULL, reserve_qty INT)";
        String sql="select L.qty as [Result] from acct.ledger L where (L.reserve_qty >= 2 AND L.qty <> 0) OR L.reserve_qty IS NULL";
        SchemaCatalog a=SchemaCatalog.ddl(ddl,src), b=SchemaCatalog.ddl(ddl,dst);
        SqlPlan plan=new SqlEngine(a,b).plan(sql,src,dst);
        assertEquals(plan.diagnostic,SqlPlan.Status.READY_STATIC,plan.status);
        assertTrue(plan.candidate.contains("\"L\".reserve_qty >= 2 AND \"L\".qty <> 0"));
        SchemaCatalog changed=SchemaCatalog.ddl(ddl.replace("reserve_qty INT","reserve_qty INT NOT NULL"),dst);
        assertEquals("PREDICATE_CONTRACT_CHANGED",new SqlEngine(a,changed).plan(sql,src,dst).diagnostic);
        String many="select 1 as x where 1=1"+String.join("",Collections.nCopies(8," and 1=1"));
        io.utililabs.jsm.api.Limits limits=io.utililabs.jsm.api.Limits.builder().maxParseDepth(3).build();
        assertEquals("PARSE_DEPTH_LIMIT",new SqlEngine(a,b,limits).plan(many,src,dst).diagnostic);
        assertThrows(SqlProblem.class,()->VerifiedRead.prepare("select qty from acct.ledger",src,dst));
    }

    @Test public void columnUsesSourceAndDestinationSchema() throws Exception {
        DialectProfile src=new DialectProfile(Dialect.SQLSERVER,null), dst=new DialectProfile(Dialect.POSTGRESQL,null);
        String source="CREATE TABLE acct.ledger (qty INT NOT NULL)";
        SchemaCatalog a=SchemaCatalog.ddl(source,src), b=SchemaCatalog.ddl(source,dst);
        String sql="select qty as [Qty] from acct.ledger";
        SqlPlan result=new SqlEngine(a,b).plan(sql,src,dst);
        assertEquals(result.diagnostic,"select qty as \"Qty\" from acct.ledger",result.candidate);
        SchemaCatalog mismatch=SchemaCatalog.ddl(source.replace("INT","BIGINT"),dst);
        assertEquals("RESULT_CONTRACT_CHANGED",new SqlEngine(a,mismatch).plan(sql,src,dst).diagnostic);
    }

    @Test public void xmlSourceMapAndDeclarationSafety() throws Exception {
        String source="<?xml version='1.0'?><!DOCTYPE mapper SYSTEM 'https://unused.invalid/a.dtd'>"+
                "<mapper namespace='x'><!-- old #{a} --><select id='find'>SELECT CAST(2 AS INT) AS [L&#97;bel]</select>"+
                "<select id='vary'>select 1 -- #{comment}\n<if test='x'>, #{x}</if></select></mapper>";
        List<UnitPlan> plans=new MapperXml(source).plan(Dialect.SQLSERVER,Dialect.POSTGRESQL);
        assertEquals(2,plans.size());
        assertEquals("",plans.get(0).diagnostic);
        TextEdit change=plans.get(0).edits.get(0);
        assertEquals("[L&#97;bel]",change.range.in(source));
        assertEquals("\"L&#97;bel\"",change.replacement);
        assertEquals("\"Label\"",change.replacement.replace("&#97;","a"));
        assertEquals("FRAMEWORK_BIND_CONTRACT_REQUIRED",plans.get(1).diagnostic);
    }

    @Test public void everyMapperPathMustAgreeOnSharedTextEdits() throws Exception {
        String xml="<mapper namespace='q'><sql id='value'>CAST(1 AS INT)</sql><select id='x'>SELECT "+
                "<include refid='value'/> AS [Base]<if test='includeExtra'>, CAST(2 AS INT) AS [More]</if>"+
                "</select></mapper>";
        List<UnitPlan> items=new MapperXml(xml).plan(Dialect.SQLSERVER,Dialect.POSTGRESQL);
        assertEquals(2,items.size());
        assertEquals("",items.get(1).diagnostic);
        assertEquals(2,items.get(1).edits.size());
        assertEquals("[Base]",items.get(1).edits.get(0).range.in(xml));
        String changedBranch=xml.replace(", CAST(2 AS INT) AS [More]"," WHERE pkg.flag()=1");
        assertFalse(new MapperXml(changedBranch).plan(Dialect.SQLSERVER,Dialect.POSTGRESQL).get(1).diagnostic.isEmpty());
    }

    @Test public void unmappedBytesRemainExact() throws Exception {
        for (String cs:Arrays.asList("UTF-8","UTF-16LE","UTF-16BE","MS949","EUC-KR")) {
            Charset charset=Charset.forName(cs);
            String sql="-- 한글\r\nselect cast(5 as int) as [ID]\n";
            byte[] preamble=cs.equals("UTF-8")?new byte[]{(byte)239,(byte)187,(byte)191}:new byte[0];
            byte[] original=prefix(preamble,sql.getBytes(charset));
            SourceDocument document=SourceDocument.decode(original,charset);
            SqlPlan plan=new ScriptPlanner().plan(document.text,Dialect.SQLSERVER,Dialect.POSTGRESQL);
            assertEquals(plan.diagnostic,SqlPlan.Status.READY_STATIC,plan.status);
            assertArrayEquals(prefix(preamble,sql.replace("[ID]","\"ID\"").getBytes(charset)), document.patch(plan.edits));
            assertArrayEquals(original,document.patch(Collections.emptyList()));
        }
    }
    private static byte[] prefix(byte[] bom,byte[] bytes) {
        byte[] out=Arrays.copyOf(bom,bom.length+bytes.length);
        System.arraycopy(bytes,0,out,bom.length,bytes.length);
        return out;
    }
}
