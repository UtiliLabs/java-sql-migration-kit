package io.utililabs.jsm.report;

import io.utililabs.jsm.api.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.w3c.dom.*;
import static org.junit.Assert.*;

public class ReportPageTest {
    @Rule public TemporaryFolder dir=new TemporaryFolder();

    @Test public void csvKeepsPlanAndIssuesSeparateAndNeutralizesFormulaCells() throws Exception {
        StringWriter row=new StringWriter();
        ReportFiles.csvRow(row,"x,\"y\"","\t =1","\uFEFF@x",null);
        assertEquals("\"x,\"\"y\"\"\",\"'\t =1\",\"'\uFEFF@x\",\"\"\r\n",row.toString());
        String tag=new String(Character.toChars(0xE0001));
        String visible=new String(Character.toChars(0x1F4C2));
        StringWriter unicode=new StringWriter();
        ReportFiles.csvRow(unicode,tag+" =1",visible+"=1");
        assertEquals("\"'"+tag+" =1\",\""+visible+"=1\"\r\n",unicode.toString());
        Path root=dir.getRoot().toPath(),file=root.resolve("=1,2.sql"),csv=root.resolve("report.csv");
        Files.write(file,"SELECT 'private-test-value' FROM".getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(file).from("oracle").to("postgresql").build());
            ReportFiles.csv(csv,result);
            String text=new String(Files.readAllBytes(csv),StandardCharsets.UTF_8);
            assertTrue(text.startsWith("\uFEFF\"section\","));
            assertTrue(text.contains("\"PLAN\",\"'=1,2.sql\""));
            assertTrue(text.contains("\"ISSUES\",\"'=1,2.sql\""));
            assertFalse(text.contains("private-test-value"));
            assertThrows(FileAlreadyExistsException.class,()->ReportFiles.csv(csv,result));
        }
    }

    @Test public void unknownSqlCountNeverProducesASuccessPercentage() throws Exception {
        Path root=dir.getRoot().toPath();
        Path file=Files.write(root.resolve("ok.sql"),"SELECT CAST(1 AS INT) AS [A]".getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().sources(Arrays.asList(file,root.resolve("missing.sql")))
                    .from("sqlserver").to("postgresql").build());
            assertFalse(result.sqlCoverage.complete);
            assertTrue(result.sqlCoverage.identified>0);
            Path html=root.resolve("partial.html"),book=root.resolve("partial.xlsx");
            ReportFiles.html(html,result);
            ReportFiles.spreadsheet(book,result);
            String page=new String(Files.readAllBytes(html),StandardCharsets.UTF_8);
            assertTrue(page.contains("<td>전체 수 확정</td><td>아니요</td>"));
            assertFalse(page.contains("정적 검증 비율"));
            try (ZipFile zip=new ZipFile(book.toFile())) {
                NodeList sheets=xml(zip,"xl/workbook.xml").getElementsByTagNameNS("*","sheet");
                String summary=xml(zip,"xl/worksheets/sheet"+sheets.getLength()+".xml").getDocumentElement().getTextContent();
                assertTrue(summary.contains("전체 수 확정아니요"));
                assertFalse(summary.contains("정적 검증 비율"));
            }
        }
    }

    @Test public void workbookPagesContainEveryRowOnceAndHaveResolvableRelationships() throws Exception {
        Path root=dir.getRoot().toPath(),file=root.resolve("한글_x0041_.sql");
        Files.write(file,"SELECT CAST(7 AS INT) AS [A];\nSELECT CAST(8 AS INT) AS [B];".getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(file).from("sqlserver").to("postgresql").build());
            Path out=root.resolve("report.xlsx");
            ReportFiles.spreadsheet(out,result,1);
            try (ZipFile zip=new ZipFile(out.toFile())) {
                NodeList sheets=xml(zip,"xl/workbook.xml").getElementsByTagNameNS("*","sheet");
                NodeList relations=xml(zip,"xl/_rels/workbook.xml.rels").getElementsByTagNameNS("*","Relationship");
                // Two plan sheets plus the empty issues sheet. Each additional evidence row owns a page.
                assertTrue(result.getDiagnostics().isEmpty());
                int detailPages=3+result.getRoots().size()+ReportFiles.ruleEvidence(result).size()+
                        result.getNativeChecks().size()+result.getAssessments().size()+result.getAssessmentTotals().size();
                Map<String,String> totals=new HashMap<>();
                assertEquals(sheets.getLength(),relations.getLength());
                Set<String> seen=new HashSet<>();
                for (int i=0;i<sheets.getLength();i++) {
                    Element sheet=(Element)sheets.item(i),rel=(Element)relations.item(i);
                    assertEquals(sheet.getAttribute("r:id"),rel.getAttribute("Id"));
                    Document page=xml(zip,"xl/"+rel.getAttribute("Target"));
                    if (sheet.getAttribute("name").startsWith("처리 요약")) {
                        NodeList rows=page.getElementsByTagNameNS("*","row");
                        assertEquals(2,rows.getLength());
                        NodeList cells=((Element)rows.item(1)).getElementsByTagNameNS("*","c");
                        assertEquals(3,cells.getLength());
                        String key=cells.item(0).getTextContent()+"/"+cells.item(1).getTextContent();
                        assertNull(key,totals.put(key,cells.item(2).getTextContent()));
                    }
                    if (!sheet.getAttribute("name").startsWith("변환 계획")) continue;
                    Element filter=(Element)page.getElementsByTagNameNS("*","autoFilter").item(0);
                    assertEquals("A1:L2",filter.getAttribute("ref"));
                NodeList columns=page.getElementsByTagNameNS("*","row").item(0).getChildNodes();
                assertEquals(12,columns.getLength());
                assertEquals("의존 그룹",columns.item(9).getTextContent());
                assertEquals("의존 차단",columns.item(10).getTextContent());
                assertEquals("추가 분기",columns.item(11).getTextContent());
                    NodeList rows=page.getElementsByTagNameNS("*","row");
                    assertEquals(2,rows.getLength());
                    NodeList cells=((Element)rows.item(1)).getElementsByTagNameNS("*","t");
                    assertEquals("한글_x005F_x0041_.sql",cells.item(0).getTextContent());
                    assertTrue(seen.add(cells.item(1).getTextContent()));
                }
                assertEquals(detailPages+totals.size(),sheets.getLength());
                assertEquals("2",totals.get("처리/변환 계획"));
                assertEquals("2",totals.get("대상 SQL/확인분"));
                assertEquals("100.0%",totals.get("대상 SQL/정적 검증 비율"));
                assertEquals("1",totals.get("파일 대조/SQL"));
                assertEquals(new HashSet<>(Arrays.asList("sql-1","sql-2")),seen);
            }
            Path html=root.resolve("report.html");
            ReportFiles.html(html,result,1);
            String page=new String(Files.readAllBytes(html),StandardCharsets.UTF_8);
            assertTrue(page.contains("<td>대상 SQL</td><td>정적 검증 비율</td><td>100.0%</td>"));
            assertTrue(page.contains("분석 범위")); assertTrue(page.contains("변환 계획 2"));
            assertTrue(page.contains("<summary>변환 계획 · 2번째 항목부터</summary>"));
            for (String id:Arrays.asList("sql-1","sql-2"))
                assertEquals(2,page.split("<td>"+id+"</td>",-1).length-1);
            assertTrue(page.indexOf("<td>sql-1</td>")<page.indexOf("2번째 항목부터"));
            assertTrue(page.indexOf("<td>sql-2</td>")>page.indexOf("2번째 항목부터"));
        }
    }

    @Test public void moduleIdIsAvailableInBothAssessmentTables() throws Exception {
        Path root=dir.getRoot().toPath(),file=root.resolve("same.sql");
        Files.write(file,"SELECT CAST(3 AS INT) AS [x]".getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(file).from("sqlserver").to("postgresql")
                    .sourceProfile(SourceProfile.files("**/*.sql",new io.utililabs.jsm.sql.DialectProfile(
                            io.utililabs.jsm.sql.Dialect.SQLSERVER,"2022")).inRoot(root)).build());
            String module=result.getFileModules().get("same.sql");
            assertNotNull(module);
            Path html=root.resolve("modules.html"),book=root.resolve("modules.xlsx");
            ReportFiles.html(html,result);
            ReportFiles.spreadsheet(book,result);
            String content=new String(Files.readAllBytes(html),StandardCharsets.UTF_8);
            assertTrue(content.contains("모듈 ID") && content.contains(module));
            try (ZipFile zip=new ZipFile(book.toFile())) {
                boolean found=false;
                for (int i=1;zip.getEntry("xl/worksheets/sheet"+i+".xml")!=null;i++) {
                    String sheet=xml(zip,"xl/worksheets/sheet"+i+".xml").getDocumentElement().getTextContent();
                    if (sheet.contains("모듈 ID") && sheet.contains(module)) { found=true; break; }
                }
                assertTrue(found);
            }
        }
    }

    @Test public void verifiedSpansAndContractsReachBothReportsWithoutValues() throws Exception {
        Path root=dir.getRoot().toPath(),file=root.resolve("example.sql");
        String sql="-- 업무\r\nSELECT CAST(pg_catalog.repeat('secret', 2) AS VARCHAR(12)) AS x;";
        Files.write(file,sql.getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(file)
                    .from("postgresql").fromVersion("16").to("sqlserver").toVersion("2022").build());
            assertEquals(0,result.exitCode());
            int start=sql.indexOf("pg_catalog"),end=sql.indexOf("('secret'");
            int offset=sql.substring(0,start).getBytes(StandardCharsets.UTF_8).length;
            String location="["+start+","+end+") / byte ["+offset+","+(offset+end-start)+") function.character-concatenation";
            Path html=root.resolve("view.html"),book=root.resolve("view.xlsx");
            ReportFiles.html(html,result);
            ReportFiles.spreadsheet(book,result);
            try (ZipFile zip=new ZipFile(book.toFile())) {
                String sheet=xml(zip,"xl/worksheets/sheet1.xml").getDocumentElement().getTextContent();
                for (String report:Arrays.asList(sheet,new String(Files.readAllBytes(html),StandardCharsets.UTF_8))) {
                    assertTrue(report.contains(location));
                    assertTrue(report.contains("postgresql@16 REPEAT("));
                    assertTrue(report.contains("sqlserver@2022 REPEAT("));
                    assertFalse(report.contains("secret"));
                }
            }
        }
    }

    @Test public void directGrammarLinksReachBothReportsEvenWithoutARewrite() throws Exception {
        Path root=dir.getRoot().toPath(),file=root.resolve("query.sql");
        Files.write(file,"WITH q AS (SELECT CAST(1 AS DECIMAL(4,0)) AS n) SELECT n FROM q".getBytes(StandardCharsets.UTF_8));
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.convert(MigrationRequest.builder().source(file).from("mysql").to("postgresql").build());
            Path html=root.resolve("checks.html"),book=root.resolve("checks.xlsx");
            ReportFiles.html(html,result);
            ReportFiles.spreadsheet(book,result);
            StringBuilder text=new StringBuilder();
            try (ZipFile zip=new ZipFile(book.toFile())) {
                for (int i=1;zip.getEntry("xl/worksheets/sheet"+i+".xml")!=null;i++)
                    text.append(xml(zip,"xl/worksheets/sheet"+i+".xml").getDocumentElement().getTextContent());
            }
            for (String report:Arrays.asList(text.toString(),new String(Files.readAllBytes(html),StandardCharsets.UTF_8))) {
                assertTrue(report.contains("MYSQL_CTE"));
                assertTrue(report.contains("DialectVerifierTest.nativeCteAndMutationVersionsAreProvedIndependently"));
                assertTrue(report.contains(io.utililabs.jsm.sql.Rule.RECURSIVE_KEYWORD.id));
            }
        }
    }

    private static Document xml(ZipFile zip,String name) throws Exception {
        ZipEntry entry=zip.getEntry(name);
        assertNotNull(name,entry);
        DocumentBuilderFactory parser=DocumentBuilderFactory.newInstance();
        parser.setNamespaceAware(true);
        parser.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
        try (InputStream input=zip.getInputStream(entry)) { return parser.newDocumentBuilder().parse(input); }
    }
}
