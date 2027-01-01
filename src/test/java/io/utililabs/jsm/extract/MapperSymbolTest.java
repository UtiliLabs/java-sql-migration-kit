package io.utililabs.jsm.extract;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

public class MapperSymbolTest {
    @Test public void missingTemplateFailureCannotBeReportedAsAValidVariant() {
        TemplatePaths.Unresolved invalid=new TemplatePaths.Unresolved(null,9,null,null);
        TemplatePaths.Unresolved moved=invalid.at(17);
        assertEquals("MAPPER_INTERNAL_FAILURE",moved.getMessage());
        assertEquals(17,moved.offset);
        assertEquals("",moved.flow);
        assertEquals("",moved.subject);
    }

    @Test public void cdataClosingTokenCannotBeAssembledAcrossEditEdges() throws Exception {
        for (String[] item:new String[][]{{"]]X",">"},{"]X>","]"},{"X>","]]"},
                {"]]X>",""},{"X","]]>"},{"X>","abc]]"},{"]]X",">abc"}}) {
            String source=item[0];
            int at=source.indexOf('X');
            XmlText raw=new XmlText(source,0,source.length(),true);
            XmlText leaf=raw.slice(at,at+1,false).inIteration(2,3);
            TemplatePaths.PathText path=new TemplatePaths.PathText(Collections.singletonList(leaf),source);
            TextEdit edit=new TextEdit(new Span(0,1),"X",item[1],"test");
            TemplatePaths.Unresolved error=assertThrows(TemplatePaths.Unresolved.class,()->path.originalEdit(edit,source));
            assertEquals("CDATA_BOUNDARY_CHANGED",error.getMessage());
            TextEdit safe=path.originalEdit(new TextEdit(new Span(0,1),"X","safe","test"),source);
            assertEquals(at,safe.range.start);
            assertEquals("safe",safe.replacement);
        }
        assertEquals("]]&gt;",new XmlText("",0,0,false).encode("]]>"));
    }

    @Test public void xmlReplacementsRoundTripThroughSlicesAndIterations() {
        String text="&#1;&#x7f;&#x85;&#x9f;&#x2028;&#13;&amp;&lt;&gt;";
        XmlText original=new XmlText(text,0,text.length(),false,false,true);
        String value="\001\177\u0085\u009f\u2028\r&<>";
        assertEquals(value,original.value);
        String encoded=original.slice(0,value.length(),false).inIteration(1,2).encode(value);
        assertEquals("&#1;&#127;&#133;&#159;&#8232;&#13;&amp;&lt;&gt;",encoded);
        assertEquals(value,new XmlText(encoded,0,encoded.length(),false,false,true).value);
        assertThrows(IllegalArgumentException.class,()->new XmlText(text,0,text.length(),false));
        assertThrows(IllegalArgumentException.class,()->new XmlText("&#0;",0,4,false,false,true));
        assertEquals("&#13;\n",new XmlText("",0,0,false).encode("\r\n"));
    }

    @Test public void xmlBreaksKeepPhysicalCoordinatesAndReferenceSemantics() {
        String raw="\r\u0085\u2028&#x85;&#x2028;X";
        XmlText modern=new XmlText(raw,0,raw.length(),false,false,true);
        assertEquals("\n\n\u0085\u2028X",modern.value);
        assertEquals(2,modern.diagnosticOffset(1));
        assertEquals(raw.length()-1,modern.editStart(4));
        assertEquals("  \u0085\u2028X",new XmlText(raw,0,raw.length(),false,true,true).value);
        assertEquals("\n\u0085\u2028\u0085\u2028X",new XmlText(raw,0,raw.length(),false).value);
    }

    @Test public void externalMapsAssignOnlyPhysicalPostgresSlots() throws Exception {
        io.utililabs.jsm.sql.DialectProfile pg=new io.utililabs.jsm.sql.DialectProfile(
                io.utililabs.jsm.sql.Dialect.POSTGRESQL,"16");
        for (boolean legacy:new boolean[]{true,false}) {
            String parameter="id,javaType=java.lang.Integer,jdbcType=INTEGER,"+
                    (legacy?"handler=com.ibatis.sqlmap.engine.type.":"typeHandler=org.apache.ibatis.type.")+"IntegerTypeHandler";
            for (String op:new String[]{"??","??|","??&","@??"}) {
                String sql="SELECT doc "+op+" 'k' FROM t WHERE id=? /* ? */";
                MapperBindings map=new MapperBindings(sql,pg,legacy,false,Collections.singletonList(parameter));
                assertEquals(sql,map.sql);
                assertEquals(Collections.singletonList(java.sql.JDBCType.INTEGER),map.types);
                assertThrows(TemplatePaths.Unresolved.class,()->new MapperBindings(
                        sql.replace(op,op.replace("??","?")),pg,legacy,false,Collections.singletonList(parameter)));
            }
        }
    }

    @Test public void nativeAmbiguityReportsTheActualMarker() throws Exception {
        io.utililabs.jsm.sql.DialectProfile pg=new io.utililabs.jsm.sql.DialectProfile(
                io.utililabs.jsm.sql.Dialect.POSTGRESQL,"16");
        for (MapperBindings.NativeStyle style:MapperBindings.NativeStyle.values()) {
            String sql="SELECT :name::integer /* ambiguous :other */";
            TemplatePaths.Unresolved error=assertThrows(TemplatePaths.Unresolved.class,
                    ()->new MapperBindings(sql,pg,false,style));
            assertEquals(sql.indexOf(":other"),error.offset);
            assertEquals("SELECT ?::integer",new MapperBindings("SELECT :name::integer",pg,false,style).sql);
        }
    }

    @Test public void changedCommentDelimiterCannotIntroduceFrameworkBinding() {
        String prefix="SELECT 1 ";
        int at=prefix.length();
        TextEdit edit=new TextEdit(new Span(at,at+2),"--","#","comment");
        for (boolean legacy:new boolean[]{false,true}) {
            String candidate=prefix+(legacy?"#item#":"#{item}");
            TemplatePaths.Unresolved error=assertThrows(TemplatePaths.Unresolved.class,
                    ()->MapperBindings.verifyUnbound(candidate,Collections.singletonList(edit),legacy));
            assertEquals("BIND_CONTRACT_CHANGED",error.getMessage());
            assertEquals(at,error.offset);
        }
    }

    @Test public void repeatedEmptyBlocksStopBeforeGraphAllocation() {
        StringBuilder source=new StringBuilder();
        for (int i=0;i<=MapperSymbol.MAX_SITES;i++) source.append("BEGIN_QUERY\nEND_QUERY\n");
        QueryBlocks.Boundary failure=assertThrows(QueryBlocks.Boundary.class,()->QueryBlocks.read(
                source.toString(),"BEGIN_QUERY","END_QUERY",io.utililabs.jsm.sql.Dialect.POSTGRESQL));
        assertEquals("REFERENCE_INDEX_LIMIT",failure.getMessage());
        assertEquals("block-"+(MapperSymbol.MAX_SITES+1),failure.queryId);
    }

    @Test public void bindOwnershipCoversEveryAppendWithinTheMarker() {
        String xml="#{key}";
        XmlText open=new XmlText(xml,0,2,false), key=new XmlText(xml,2,5,false), close=new XmlText(xml,5,6,false);
        for (int loop=-1;loop<3;loop++) {
            XmlText[] leaves={open,key,close};
            if (loop>=0) leaves[loop]=leaves[loop].inIteration(1,0);
            TemplatePaths.PathText path=new TemplatePaths.PathText(java.util.Arrays.asList(leaves),xml);
            assertEquals(loop<0?0:-1,path.bindingLeaf(0,path.sql.length(),false));
            assertEquals(-1,path.bindingLeaf(0,path.sql.length(),true));
            assertEquals(1,path.bindingLeaf(path.starts[1],path.starts[1]+3,false));
            assertEquals(-1,path.bindingLeaf(0,path.sql.length()+1,false));
        }
    }

    @Test public void invalidBlockCoordinatesDoNotPublishPartialEditsOrHideCancellation() {
        QueryBlocks.Block invalid=new QueryBlocks.Block("broken",new Span(2,1024),null);
        io.utililabs.jsm.sql.ScriptPlanner planner=new io.utililabs.jsm.sql.ScriptPlanner();
        io.utililabs.jsm.sql.DialectProfile from=new io.utililabs.jsm.sql.DialectProfile(
                io.utililabs.jsm.sql.Dialect.SQLSERVER,null);
        io.utililabs.jsm.sql.DialectProfile to=new io.utililabs.jsm.sql.DialectProfile(
                io.utililabs.jsm.sql.Dialect.POSTGRESQL,null);
        String sql="SELECT CAST(7 AS INT) AS [OrderId]";
        QueryBlocks.Block valid=new QueryBlocks.Block("valid",new Span(0,sql.length()),null);
        for (boolean replay:new boolean[]{true,false}) {
            QueryBlocks.Standalone failed=QueryBlocks.standalone(sql,invalid,from,to,planner,replay);
            assertTrue(failed.unresolved);
            assertNull(failed.expected);
            assertEquals(1,failed.units.size());
            UnitPlan problem=failed.units.get(0);
            assertEquals("BLOCK_INTERNAL_FAILURE",problem.diagnostic);
            assertEquals(-1,problem.sqlUnits);
            assertTrue(problem.edits.isEmpty());
            assertFalse(problem.subject.contains(sql));
            QueryBlocks.Standalone next=QueryBlocks.standalone(sql,valid,from,to,planner,replay);
            assertFalse(next.unresolved);
            assertFalse(next.units.get(0).edits.isEmpty());
        }
        java.util.concurrent.CancellationException stopped=new java.util.concurrent.CancellationException();
        assertSame(stopped,assertThrows(java.util.concurrent.CancellationException.class,
                ()->QueryBlocks.blockFailure(valid,stopped,1)));
    }

    @Test public void conditionalIntegerWidthsRequireStaticConstantEvidence() {
        java.sql.JDBCType small=java.sql.JDBCType.SMALLINT,octet=java.sql.JDBCType.TINYINT;
        java.sql.JDBCType integer=java.sql.JDBCType.INTEGER,wide=java.sql.JDBCType.BIGINT;
        for (String token:new String[]{"-128","127","128","-129","32767","32768","other"}) {
            com.github.javaparser.ast.expr.ConditionalExpr choice=com.github.javaparser.StaticJavaParser
                    .parseExpression("test ? value : ("+token+")").asConditionalExpr();
            Long constant=token.equals("other")?null:Long.valueOf(token);
            assertEquals(constant==null?null:constant>=-128 && constant<=127?octet:integer,
                    JdbcSource.conditionalIntegral(choice,octet,integer));
            assertEquals(constant==null?null:constant<=32767?small:integer,
                    JdbcSource.conditionalIntegral(choice,small,integer));
        }
        com.github.javaparser.ast.expr.ConditionalExpr choice=com.github.javaparser.StaticJavaParser
                .parseExpression("test ? a : b").asConditionalExpr();
        assertEquals(small,JdbcSource.conditionalIntegral(choice,octet,small));
        assertEquals(wide,JdbcSource.conditionalIntegral(choice,integer,wide));
    }

    @Test public void javaIntegerSlotsRespectRadixWidthAndSignedMinima() {
        for (String[] pair:new String[][]{
                {"0xFFFF_FFFF","-1"},{"0xffffffffL","4294967295"},{"0b1__001","9"},{"0_10","8"},
                {"-2147483648","-2147483648"},{"-9223372036854775808L","-9223372036854775808"},
                {"0x8000_0000_0000_0000L","-9223372036854775808"},{"-0x80000000","-2147483648"}})
            assertEquals(pair[0],Long.valueOf(pair[1]),
                    JdbcSource.integerLiteral(com.github.javaparser.StaticJavaParser.parseExpression(pair[0])));
        for (String token:new String[]{"2147483648","4294967296","0x100000000","0b_1","8_","09","_3"})
            assertNull(token,JdbcSource.integerLiteral(new com.github.javaparser.ast.expr.IntegerLiteralExpr(token)));
        for (String token:new String[]{"9223372036854775808L","0x1FFFFFFFFFFFFFFFFL","1_L"})
            assertNull(token,JdbcSource.integerLiteral(new com.github.javaparser.ast.expr.LongLiteralExpr(token)));
    }

    @Test public void wideBeanKeepsEachSetterAndItsGetterAliasesSeparate() {
        java.util.List<MapperSymbol.DtoProperty> properties=new java.util.ArrayList<>();
        for (int i=0;i<64;i++) properties.add(new MapperSymbol.DtoProperty("field"+i,-1,
                MapperSymbol.ValueType.STRING,false,"setField"+i,null));
        properties.add(new MapperSymbol.DtoProperty("alternate",-1,
                MapperSymbol.ValueType.STRING,false,"setField31",null));
        MapperSymbol bean=MapperSymbol.dtoType("model.Args",0,"",0,properties);
        for (int i=0;i<=64;i++) {
            MapperSymbol input=MapperSymbol.dtoSetter("mybatis","model.Args","call",0,"setField"+i,
                    new MapperSymbol.Input("value"));
            java.util.List<MapperSymbol> values=input.resolveInputs(bean);
            assertEquals(i==64?0:i==31?2:1,values.size());
            if (i<64) assertEquals("field"+i,values.get(0).parameter);
            if (i==31) assertEquals("alternate",values.get(1).parameter);
        }
    }

    @Test public void physicalCoverageNeverTreatsMissingEvidenceAsAnEmptyPatch() {
        String raw="A"+new String(Character.toChars(0x1f642));
        TextEdit first=new TextEdit(new Span(0,0),"","X","first");
        TextEdit second=new TextEdit(new Span(0,0),"","Y","second");
        com.google.gson.Gson json=new com.google.gson.Gson();
        TextEdit redacted=json.fromJson(json.toJson(first),TextEdit.class);
        for (TextEdit absent:new TextEdit[]{null,redacted}) {
            UnitPlan.Coverage invalid=new UnitPlan.Coverage(raw,raw,Collections.singletonList(absent).iterator());
            assertFalse(invalid.match(0,0,0,0));
            assertFalse(invalid.complete());
        }
        UnitPlan.Coverage duplicate=new UnitPlan.Coverage(raw,"XY"+raw,java.util.Arrays.asList(first,second).iterator());
        assertFalse(duplicate.match(0,3,0,5));
        assertFalse(duplicate.complete());
        UnitPlan.Coverage split=new UnitPlan.Coverage(raw,raw,Collections.<TextEdit>emptyList().iterator());
        assertFalse(split.match(0,2,0,2));
        assertFalse(split.complete());
        TextEdit chained=TextEdit.insertion(0,"Y","second","first");
        UnitPlan.Coverage ordered=new UnitPlan.Coverage(raw,"XY"+raw,java.util.Arrays.asList(first,chained).iterator());
        assertTrue(ordered.match(0,3,0,5));
        assertTrue(ordered.complete());
    }

    @Test public void physicalCoverageRejectsMarkerAndUntouchedSqlChanges() {
        String source="BEGIN q\nSELECT [x]\nUSE_PART base\nSELECT 2\nEND";
        int start=source.indexOf("SELECT"),at=source.indexOf("[x]"),end=source.indexOf("USE_PART");
        int second=source.lastIndexOf("SELECT"),stop=source.indexOf("END");
        TextEdit edit=new TextEdit(new Span(at,at+3),"[x]","\"x\"","test");
        String expected=source.replace("[x]","\"x\"");
        for (String candidate:new String[]{expected,expected.replace("base","next"),expected.replace("2","3"),
                expected.replace("\"x\"","\"y\""),expected.replace("BEGIN","begin"),expected.replace("END","end")}) {
            UnitPlan.Coverage coverage=new UnitPlan.Coverage(source,candidate,Collections.singletonList(edit).iterator());
            assertEquals(candidate.equals(expected),coverage.match(start,end,start,end) &&
                    coverage.match(second,stop,second,stop) && coverage.complete());
        }
    }

    @Test public void retainedInputTextCountsPropertiesAndEachNestedOccurrence() {
        MapperSymbol.DtoProperty field=new MapperSymbol.DtoProperty("id",0,MapperSymbol.ValueType.UNKNOWN,
                false,"setId",null,MapperSymbol.Transfer.COPY,"Key");
        MapperSymbol leaf=MapperSymbol.dtoType("Dto",0,"",1,Collections.singletonList(field));
        MapperSymbol empty=MapperSymbol.dtoType("Dto",0,"",1,Collections.emptyList());
        assertEquals(empty.referenceTextUnits()+"idsetIdKey".length(),leaf.referenceTextUnits());
        MapperSymbol child=MapperSymbol.nestedArgument("java","Dto","q",0,"",1,leaf);
        MapperSymbol parent=MapperSymbol.nestedArgument("java","Dto","q",0,"",1,child);
        assertEquals(leaf.referenceTextUnits()+2*"javaDtoq".length(),parent.referenceTextUnits());
    }

    @Test public void pendingTextBudgetNeverPublishesAPrefix() {
        MapperSymbol symbol=new MapperSymbol(MapperSymbol.Kind.BIND_USE,"mybatis","",
                new String(new char[8192]).replace((char)0,'Q'),0);
        MapperSymbol.Pending pending=new MapperSymbol.Pending();
        long capacity=MapperSymbol.MAX_TEXT_UNITS/symbol.referenceTextUnits();
        assertTrue(capacity<MapperSymbol.MAX_SITES);
        UnitPlan valid=new UnitPlan("query",0,"",Collections.emptyList());
        for (int i=0;i<capacity;i++) pending.accept(symbol);
        assertSame(valid,pending.check(valid));
        pending.accept(symbol);
        assertEquals("REFERENCE_FLOW_LIMIT",pending.check(valid).diagnostic);
        pending.publish(site->fail("partial reference flow was published"));
    }

    @Test public void pendingVotesPublishOnlyACompleteConsumer() {
        MapperSymbol symbol=new MapperSymbol(MapperSymbol.Kind.BIND_USE,"mybatis","","query",0);
        UnitPlan plan=new UnitPlan("query",0,"",Collections.singletonList(
                new TextEdit(new Span(0,1),"a","b","test")));
        for (int excess=0;excess<=1;excess++) {
            MapperSymbol.Pending pending=new MapperSymbol.Pending();
            AtomicInteger count=new AtomicInteger();
            MapperSymbol.IndexedSink index=site->count.incrementAndGet();
            java.util.function.Consumer<MapperSymbol> sink=pending.sink(index);
            assertTrue(sink instanceof MapperSymbol.IndexedSink);
            for (int i=0;i<MapperSymbol.MAX_SITES+excess;i++) sink.accept(symbol);
            assertEquals(0,count.get());
            UnitPlan result=pending.check(plan);
            assertEquals(excess==0?"":"REFERENCE_FLOW_LIMIT",result.diagnostic);
            assertEquals(excess==0?1:0,result.edits.size());
            UnitPlan failure=plan.revised(0,"SQL_INTERNAL_FAILURE",Collections.emptyList(),1);
            assertSame(failure,pending.check(failure));
            pending.publish(index);
            pending.publish(index);
            assertEquals(excess==0?MapperSymbol.MAX_SITES:0,count.get());
        }
    }
}
