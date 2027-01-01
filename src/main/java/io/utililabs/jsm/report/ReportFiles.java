package io.utililabs.jsm.report;

import com.google.gson.Gson;
import io.utililabs.jsm.api.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import io.utililabs.jsm.source.LocalOutput;
import java.util.*;
import java.util.zip.*;
import javax.xml.stream.*;

/** Report projections consume redacted results. Spreadsheet cells contain only typed inline strings. */
public final class ReportFiles {
    private static final String SHEET="http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final String REL="http://schemas.openxmlformats.org/package/2006/relationships";
    private static final String DOC_REL="http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    private static final String CONTENT="http://schemas.openxmlformats.org/package/2006/content-types";
    private ReportFiles() {}

    @FunctionalInterface
    public interface Output {
        OutputStream open() throws IOException;
        default BufferedWriter utf8() throws IOException {
            return new BufferedWriter(new OutputStreamWriter(open(),StandardCharsets.UTF_8.newEncoder()));
        }
    }
    private static Output create(Path path) {
        return ()->java.nio.channels.Channels.newOutputStream(LocalOutput.createFile(path));
    }

    public static void json(Path path,Object value,Gson gson) throws IOException {
        writeJson(create(path),value,gson);
    }

    public static void writeJson(Output output,Object value,Gson gson) throws IOException {
        try (Writer out=output.utf8()) {
            gson.toJson(value,out);
        } catch (com.google.gson.JsonIOException ex) {
            if (ex.getCause() instanceof IOException) throw (IOException)ex.getCause();
            throw ex;
        }
    }

    private enum Table {
        PLAN("변환 계획","파일","쿼리 ID","상태","변경 구간","규칙 ID","원문 좌표와 검증 계약","SQL 수","매퍼 경로 수","Java 조건 경로 수","의존 그룹","의존 차단","추가 분기"),
        ISSUES("검토 항목","파일","쿼리 ID","행","열","단계","원인 그룹","분류","값 흐름","조치","공통 SQL 위치","편집기 위치","원본 DB","대상 DB","우선순위","위험도","재분석","원본 설정 ID","대상 설정 ID"),
        ROOTS("분석 범위","루트","실제 경로"),
        REFERENCES("참조 관계","호출 위치","쿼리 ID","종류","선언 위치","선언 ID","상태","후보 수","참조 전용 경로 영향"),
        INPUTS("파라미터 값 흐름","값 생성 위치","호출 위치","바인딩 위치","매퍼 ID","값 흐름","Java 연도","SQL 연도","검토 코드"),
        RULES("적용 규칙","규칙 ID","이름","전제","버전 조건","검증","시험 ID","공식 문서"),
        ASSESSMENT("이전 우선순위","순위","난이도","루트","파일","쿼리 ID","상태","원본","대상","의존 그룹","기능","관련 규칙","사유","원본 후보(추정)","확인 방법","SQL 구조","원본 설정 ID","대상 설정 ID","실행계획 확인 항목","모듈 ID","의존 차단"),
        TOTALS("평가 집계","기준","항목","평가 건수","대상 SQL","공유 정의","참조 SQL","수량 미확정","변환 계획 SQL","변경 불필요 SQL","검토 SQL","실패 SQL","매퍼 경로","Java 조건 경로","추가 분기","의존 차단 없는 계획 SQL"),
        NATIVE_CHECKS("구문 버전 조건","원본","대상","원본 설정 ID","대상 설정 ID","기능","구문","원본 조건","원본 판정","대상 조건","대상 판정","관련 규칙 ID","구문 시험 ID"),
        JAA("JAA 영향도","상태","파일","쿼리 ID","원문 오프셋","JAA SQL ID","근거 종류","식별자 또는 해시"),
        SUMMARY("처리 요약","범위","지표","결과");
        final String title;
        final String[] headers;
        Table(String title,String... headers) { this.title=title; this.headers=headers; }
    }

    @FunctionalInterface
    private interface Rows { void write(String... cells) throws IOException; }

    /** One rectangular sheet joining the columns, not the cardinality, of plan and issue rows. */
    public static void csv(Path path,MigrationResult result) throws IOException {
        writeCsv(create(path),result);
    }

    public static void writeCsv(Output output,MigrationResult result) throws IOException {
        Table[] tables={Table.PLAN,Table.ISSUES};
        Map<String,Integer> columns=new LinkedHashMap<>();
        for (Table table:tables) for (String header:table.headers) columns.putIfAbsent(header,columns.size()+1);
        String[] values=new String[columns.size()+1];
        values[0]="section";
        columns.forEach((name,index)->values[index]=name);
        Objects.requireNonNull(result);
        try (Writer out=output.utf8()) {
            out.write('\uFEFF');
            csvRow(out,values);
            for (Table table:tables) {
                int[] positions=Arrays.stream(table.headers).mapToInt(columns::get).toArray();
                rows(table,result,null,cells->{
                    if (cells.length!=positions.length) throw new IOException("REPORT_COLUMN_MISMATCH");
                    Arrays.fill(values,null);
                    values[0]=table.name();
                    for (int i=0;i<cells.length;i++) values[positions[i]]=cells[i];
                    csvRow(out,values);
                });
            }
        }
    }

    static void csvRow(Writer out,String... values) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("CANCELLED");
        for (int i=0;i<values.length;i++) {
            if (i!=0) out.write(',');
            out.write('"');
            String value=values[i];
            if (value!=null) {
                int first=0;
                while (first<value.length()) {
                    int c=value.codePointAt(first);
                    if (!Character.isWhitespace(c) && !Character.isSpaceChar(c) &&
                            !Character.isISOControl(c) && Character.getType(c)!=Character.FORMAT) break;
                    first+=Character.charCount(c);
                }
                if (first<value.length() && "=+-@\uFF1D\uFF0B\uFF0D\uFF20".indexOf(value.charAt(first))>=0)
                    out.write('\'');
                out.write(value.replace("\"","\"\""));
            }
            out.write('"');
        }
        out.write("\r\n");
    }

    public static List<Map<String,Object>> ruleEvidence(MigrationResult result) {
        return result.getRuleEvidence();
    }

    private static String contracts(MigrationResult.Entry entry) {
        StringBuilder summary=new StringBuilder();
        for (MigrationResult.Change range:entry.ranges) {
            String location=range.startLine+":"+range.startColumn+"-"+range.endLine+":"+range.endColumn+" ["+range.start+","+range.end+") / byte ["+range.byteStart+","+range.byteEnd+") ";
            String evidence=location+range.rule;
            if (range.sourceContract!=null && range.targetContract!=null)
                evidence+=" · "+range.sourceContract+" ⇒ "+range.targetContract;
            if (summary.length()+evidence.length()>30000) {
                summary.append(" … 전체 구간은 plan.json 참조");
                break;
            }
            if (summary.length()>0) summary.append(" | ");
            summary.append(evidence);
        }
        return summary.toString();
    }

    private static void summary(MigrationResult result,Rows out) throws IOException {
        MigrationProgress p=result.progress;
        MigrationResult.SqlCoverage c=result.sqlCoverage;
        out.write("처리","완료 파일",Integer.toString(p.completedFiles));
        out.write("처리","확인된 SQL",Integer.toString(p.completedSql));
        out.write("처리","변환 계획",Integer.toString(p.ready));
        out.write("처리","유지",Integer.toString(p.unchanged));
        out.write("처리","검토",Integer.toString(p.review));
        out.write("처리","실패",Integer.toString(p.failed));
        out.write("대상 SQL","전체 수 확정",c.complete?"예":"아니요");
        out.write("대상 SQL","확인분",Long.toString(c.identified));
        out.write("대상 SQL","수량 미확정 항목",Integer.toString(c.unresolvedUnits));
        out.write("대상 SQL","변환 계획",Long.toString(c.ready));
        out.write("대상 SQL","의존 차단 없는 계획",Long.toString(result.getIndependentReadySql()));
        out.write("대상 SQL","변경 불필요",Long.toString(c.unchanged));
        out.write("대상 SQL","검토",Long.toString(c.review));
        out.write("대상 SQL","실패",Long.toString(c.failed));
        if (c.conversionPercent>=0) {
            out.write("대상 SQL","변환 계획 비율",String.format(Locale.ROOT,"%.1f%%",c.conversionPercent));
            out.write("대상 SQL","정적 검증 비율",String.format(Locale.ROOT,"%.1f%%",c.staticVerificationPercent));
        }
        out.write("분석 범위","참조 SQL",Long.toString(c.references));
        out.write("분석 범위","매퍼 경로",Long.toString(c.mapperPaths));
        out.write("분석 범위","Java 조건 경로",Long.toString(c.javaPaths));
        out.write("분석 범위","추가 분기",Long.toString(c.extraPaths));
        out.write("분석 범위","제외 파일",Integer.toString(c.excludedFiles));
        if (p.filesReconciled && p.completedFiles>0) {
            out.write("파일 대조","SQL",Integer.toString(p.sqlFiles));
            out.write("파일 대조","의심",Integer.toString(p.suspectedFiles));
            out.write("파일 대조","SQL 없음",Integer.toString(p.noSqlFiles));
            out.write("파일 대조","참조·설정",Integer.toString(p.supportFiles));
            out.write("파일 대조","바이너리",Integer.toString(p.excludedFiles));
            out.write("파일 대조","실패",Integer.toString(p.failedFiles));
        }
        for (Map.Entry<String,Long> exclusion:p.discoveryExclusions.entrySet())
            out.write("탐색 제외 (폴더는 각 1건)",exclusion.getKey(),Long.toString(exclusion.getValue()));
    }

    private static void rows(Table table,MigrationResult result,JaaImpact impact,Rows out) throws IOException {
        switch (table) {
            case SUMMARY:
                summary(result,out);
                break;
            case NATIVE_CHECKS:
                for (io.utililabs.jsm.sql.SqlPlan.NativeCheck check:result.getNativeChecks()) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("CANCELLED");
                    out.write(check.source,check.target,check.sourceContext,check.targetContext,check.feature.name(),check.production,
                            check.sourceCondition,check.sourceSupport,check.targetCondition,check.targetSupport,
                            String.join(", ",check.relatedRuleIds),String.join(", ",check.grammarTestIds));
                }
                break;
            case JAA:
                if (impact==null) break;
                out.write(impact.status,"","","","","REPORT",impact.analyzerVersion+" / "+impact.schemaVersion);
                out.write(impact.status,"","","","","UNMATCHED_ANCHORS",Integer.toString(impact.unmatchedAnchors));
                if (impact.unanchoredSqlUnits!=null)
                    out.write(impact.status,"","","","","UNANCHORED_SQL",impact.unanchoredSqlUnits.toString());
                for (JaaImpact.Link link:impact.links) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("CANCELLED");
                    out.write(link.status,link.path,link.queryId,Integer.toString(link.sourceOffset),link.sqlId,"SQL","");
                    evidence(out,link,"API",link.apiIds);
                    evidence(out,link,"CALL",link.callIds);
                    evidence(out,link,"SERVICE_CANDIDATE",link.serviceCandidates);
                    evidence(out,link,"DTO_FIELD_CANDIDATE",link.fieldCandidates);
                    evidence(out,link,"TABLE_SHA256",link.tableHashes);
                    evidence(out,link,"COLUMN_SHA256",link.columnHashes);
                }
                break;
            case PLAN:
                // Assessments are priority sorted. Join on the same file/query
                // identity as partial apply, keeping only non-default decisions.
                Map<String,Map<String,MigrationResult.Assessment>> dependencies=new HashMap<>();
                for (MigrationResult.Assessment item:result.getAssessments()) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("CANCELLED");
                    if (item.dependencyBlocked || !item.dependencyGroup.isEmpty())
                        dependencies.computeIfAbsent(item.path,k->new HashMap<>()).put(item.queryId,item);
                }
                for (MigrationResult.Entry e:result.getPlan()) {
                    MigrationResult.Assessment decision=dependencies.getOrDefault(e.path,Collections.emptyMap()).get(e.queryId);
                    String blocked="NO_SQL".equals(e.status) || "EXCLUDED_BINARY".equals(e.status)?"":
                            Boolean.toString(decision!=null && decision.dependencyBlocked);
                    Set<String> ids=new LinkedHashSet<>();
                    for (MigrationResult.Change change:e.ranges) ids.add(change.rule);
                    out.write(e.path,e.queryId,e.status,Integer.toString(e.changes),String.join(", ",ids),contracts(e),
                            e.sqlUnits<0?"미확정":Integer.toString(e.sqlUnits),e.mapperPaths==0?"":Integer.toString(e.mapperPaths),
                            e.javaPaths==0?"":Integer.toString(e.javaPaths),decision==null?"":decision.dependencyGroup,blocked,
                            e.sqlUnits<0?"미확정":Integer.toString(e.extraPaths()));
                }
                break;
            case ISSUES:
                for (MigrationResult.Remediation r:result.getRemediations()) {
                    for (int index:r.diagnosticIndices) {
                        Diagnostic d=result.getDiagnostics().get(index);
                        out.write(d.path,d.queryId,Integer.toString(d.line),Integer.toString(d.column),
                                d.stage,d.group,d.category,d.valueFlow,d.action,d.fragmentLocation,
                                d.editorLocation(),r.source,r.target,Integer.toString(r.priority),r.risk.name(),r.reanalysis,
                                r.sourceContext,r.targetContext);
                    }
                }
                break;
            case ROOTS:
                for (Map.Entry<String,String> root:result.getRoots().entrySet()) out.write(root.getKey(),root.getValue());
                break;
            case REFERENCES:
                Map<MigrationResult.Reference,String> impacts=result.getReferenceImpacts();
                for (MigrationResult.Reference r:result.getReferences()) out.write(position(r.path,r.line,r.column),r.queryId,
                        r.kind,r.targetPath,r.targetId,r.status,Integer.toString(r.candidates),impacts.getOrDefault(r,""));
                break;
            case INPUTS:
                for (MigrationResult.Reference r:result.getReferences()) for (MigrationResult.ParameterFlow f:r.parameterFlows)
                    out.write(position(r.path,f.producerLine,f.producerColumn),position(r.path,r.line,r.column),
                            position(f.bindPath,f.bindLine,f.bindColumn),r.targetId,f.steps,f.producerYear,f.expectedYear,f.reviewCode);
                break;
            case TOTALS:
                for (MigrationResult.Total total:result.getAssessmentTotals())
                    out.write(total.dimension.name(),total.key,Long.toString(total.items),Long.toString(total.sqlUnits),
                            Long.toString(total.definitions),Long.toString(total.references),Long.toString(total.unresolved),
                            Long.toString(total.ready),Long.toString(total.unchanged),Long.toString(total.review),
                            Long.toString(total.failed),Long.toString(total.mapperPaths),Long.toString(total.javaPaths),
                            Long.toString(total.extraPaths),Long.toString(total.independentReady));
                break;
            case ASSESSMENT:
                for (MigrationResult.Assessment item:result.getAssessments()) {
                    StringJoiner features=new StringJoiner(", ");
                    for (Object feature:item.features) features.add(feature.toString());
                    StringJoiner checks=new StringJoiner(", ");
                    for (MigrationResult.ExecutionPlanCheck check:item.executionPlanChecks) checks.add(check.name());
                    out.write(Integer.toString(item.priority),item.difficulty.name(),item.root,item.path,item.queryId,item.status,
                            item.source,item.target,item.dependencyGroup,features.toString(),String.join(", ",item.rules),
                            String.join(", ",item.reasons),String.join(", ",item.sourceCandidates),String.join(" ",item.guidance),String.join(", ",item.sqlShapes),
                            item.sourceContext,item.targetContext,checks.toString(),item.module,Boolean.toString(item.dependencyBlocked));
                }
                break;
            case RULES:
                for (Map<String,Object> info:ruleEvidence(result)) {
                    StringJoiner tests=new StringJoiner(" ");
                    for (Object test:(List<?>)info.get("testIds")) tests.add(test.toString());
                    StringJoiner references=new StringJoiner(" ");
                    for (Object link:(List<?>)info.get("references")) references.add(link.toString());
                    out.write(info.get("id").toString(),info.get("title").toString(),info.get("precondition").toString(),
                            info.get("versionCondition").toString(),info.get("verification").toString(),tests.toString(),
                            references.toString());
                }
                break;
        }
    }
    private static void evidence(Rows out,JaaImpact.Link link,String kind,Set<String> ids) throws IOException {
        String offset=Integer.toString(link.sourceOffset);
        for (String id:ids) out.write(link.status,link.path,link.queryId,offset,link.sqlId,kind,id);
    }

    private static String position(String path,int line,int column) { return path+":"+line+":"+column; }

    public static void html(Path path,MigrationResult result) throws IOException {
        html(path,result,1000);
    }

    public static void html(Path path,MigrationResult result,JaaImpact impact) throws IOException {
        html(path,result,1000,impact);
    }

    static void html(Path path,MigrationResult result,int rowsPerPage) throws IOException {
        html(path,result,rowsPerPage,null);
    }

    private static void html(Path path,MigrationResult result,int rowsPerPage,JaaImpact impact) throws IOException {
        html(create(path),result,rowsPerPage,impact);
    }

    public static void writeHtml(Output output,MigrationResult result) throws IOException {
        html(output,result,1000,null);
    }

    private static String htmlText(String value) {
        return value.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;");
    }

    private static void html(Output output,MigrationResult result,int rowsPerPage,JaaImpact impact) throws IOException {
        if (impact!=null) impact.requireOwner(result);
        if (rowsPerPage<1) throw new IllegalArgumentException("Invalid HTML page capacity");
        try (BufferedWriter out=output.utf8()) {
            out.write("<!doctype html><html lang=\"ko\"><meta charset=\"utf-8\"><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'\"><title>JSM 분석 결과</title><h1>SQL 마이그레이션 결과</h1>");
            out.write("<p>파일 "+result.progress.completedFiles+" · 확인된 SQL "+result.progress.completedSql+
                    " · 변환 계획 "+result.progress.ready+" · 유지 "+result.progress.unchanged+" · 검토 "+result.progress.review+
                    " · 실패 "+result.progress.failed+"</p>");
            MigrationResult.SqlCoverage coverage=result.sqlCoverage;
            out.write("<p>대상 SQL "+coverage.identified+(coverage.complete?"":" (확인분)")+
                    " · 참조 SQL "+coverage.references+" · 매퍼 경로 "+coverage.mapperPaths+" · Java 조건 경로 "+coverage.javaPaths+
                    " · 추가 분기 "+coverage.extraPaths+" · 제외 파일 "+coverage.excludedFiles+"</p>");
            if (!result.progress.discoveryExclusions.isEmpty())
                out.write("<p>탐색 제외 (폴더는 각 1건) "+htmlText(result.progress.discoveryExclusions.toString())+"</p>");
            if (coverage.conversionPercent>=0)
                out.write(String.format(Locale.ROOT,"<p>변환 계획 %d/%d (%.1f%%) · 정적 검증 %d/%d (%.1f%%)</p>",
                        coverage.ready,coverage.identified,coverage.conversionPercent,
                        coverage.ready+coverage.unchanged,coverage.identified,coverage.staticVerificationPercent));
            for (Table table:Table.values()) {
                HtmlTable pages=new HtmlTable(out,table,rowsPerPage);
                rows(table,result,impact,pages);
                if (pages.count>0) out.write("</tbody></table></details>");
            }
            out.write("</html>");
        }
    }

    private static final class HtmlTable implements Rows {
        final Writer out;
        final Table table;
        final int capacity;
        int count;
        HtmlTable(Writer out,Table table,int capacity) { this.out=out; this.table=table; this.capacity=capacity; }
        public void write(String... cells) throws IOException {
            if (count%capacity==0) {
                if (count>0) out.write("</tbody></table></details>");
                out.write(count==0?"<details open>":"<details>");
                out.write("<summary>"+table.title+(count==0?"":" · "+(count+1)+"번째 항목부터")+"</summary><table><thead><tr>");
                for (String heading:table.headers) out.write("<th>"+heading+"</th>");
                out.write("</tr></thead><tbody>");
            }
            out.write("<tr>");
            for (String cell:cells) out.write("<td>"+htmlText(cell)+"</td>");
            out.write("</tr>");
            count++;
        }
    }

    public static void spreadsheet(Path path,MigrationResult result) throws IOException {
        spreadsheet(path,result,1048575);
    }

    public static void spreadsheet(Path path,MigrationResult result,JaaImpact impact) throws IOException {
        spreadsheet(path,result,1048575,impact);
    }

    static void spreadsheet(Path path,MigrationResult result,int dataRowsPerSheet) throws IOException {
        spreadsheet(path,result,dataRowsPerSheet,null);
    }

    private static void spreadsheet(Path path,MigrationResult result,int dataRowsPerSheet,JaaImpact impact) throws IOException {
        spreadsheet(create(path),result,dataRowsPerSheet,impact);
    }

    public static void writeSpreadsheet(Output output,MigrationResult result) throws IOException {
        spreadsheet(output,result,1048575,null);
    }

    private static void spreadsheet(Output output,MigrationResult result,int dataRowsPerSheet,JaaImpact impact) throws IOException {
        if (impact!=null) impact.requireOwner(result);
        if (dataRowsPerSheet<1 || dataRowsPerSheet>1048575) throw new IllegalArgumentException("Invalid worksheet capacity");
        XMLOutputFactory factory;
        try { factory=io.utililabs.jsm.source.XmlFactories.output(); }
        catch (XMLStreamException unavailable) { throw new IOException("XML_PLATFORM_FACTORY_REQUIRED",unavailable); }
        try (ZipOutputStream zip=new ZipOutputStream(output.open(),StandardCharsets.UTF_8)) {
            Workbook workbook=new Workbook(zip,dataRowsPerSheet,factory);
            for (Table table:Table.values()) {
                workbook.table=table;
                workbook.page=0;
                if (table==Table.PLAN || table==Table.ISSUES) workbook.openSheet();
                rows(table,result,impact,workbook);
                workbook.closeSheet();
            }
            workbook.directory();
        }
    }

    private static final class Workbook implements Rows {
        final ZipOutputStream zip;
        final int capacity;
        final XMLOutputFactory factory;
        final List<String> titles=new ArrayList<>();
        XMLStreamWriter writer;
        Table table;
        int count,page;
        Workbook(ZipOutputStream zip,int capacity,XMLOutputFactory factory) {
            this.zip=zip; this.capacity=capacity; this.factory=factory;
        }
        void openSheet() throws IOException {
            closeSheet();
            titles.add(table.title+(++page==1?"":" "+page));
            zip.putNextEntry(entry("xl/worksheets/sheet"+titles.size()+".xml"));
            try {
                writer=factory.createXMLStreamWriter(zip,"UTF-8");
                writer.writeStartElement("worksheet"); writer.writeDefaultNamespace(SHEET);
                writer.writeStartElement("sheetViews");
                writer.writeStartElement("sheetView");
                writer.writeAttribute("workbookViewId","0");
                writer.writeEmptyElement("pane");
                writer.writeAttribute("ySplit","1");
                writer.writeAttribute("topLeftCell","A2");
                writer.writeAttribute("activePane","bottomLeft");
                writer.writeAttribute("state","frozen");
                writer.writeEndElement(); writer.writeEndElement();
                writer.writeStartElement("sheetData");
                row(writer,table.headers);
                count=0;
            } catch (XMLStreamException ex) { throw new IOException("SPREADSHEET_XML",ex); }
        }
        public void write(String... cells) throws IOException {
            if (writer==null || count==capacity) openSheet();
            try { row(writer,cells); count++; }
            catch (XMLStreamException ex) { throw new IOException("SPREADSHEET_XML",ex); }
        }
        void closeSheet() throws IOException {
            if (writer==null) return;
            try {
                writer.writeEndElement();
                if (count>0) {
                    String column="";
                    for (int n=table.headers.length;n>0;n=(n-1)/26)
                        column=(char)('A'+(n-1)%26)+column;
                    writer.writeEmptyElement("autoFilter");
                    writer.writeAttribute("ref","A1:"+column+(count+1));
                }
                writer.writeEndElement();
                writer.flush(); writer.close(); writer=null;
            } catch (XMLStreamException ex) { throw new IOException("SPREADSHEET_XML",ex); }
            zip.closeEntry();
        }
        void directory() throws IOException {
            StringBuilder types=new StringBuilder("<Types xmlns=\""+CONTENT+"\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/><Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>");
            StringBuilder workbook=new StringBuilder("<workbook xmlns=\""+SHEET+"\" xmlns:r=\""+DOC_REL+"\"><sheets>");
            StringBuilder relations=new StringBuilder("<Relationships xmlns=\""+REL+"\">");
            for (int i=0;i<titles.size();i++) {
                int id=i+1;
                String sheet="worksheets/sheet"+id+".xml";
                types.append("<Override PartName=\"/xl/").append(sheet).append("\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>");
                workbook.append("<sheet name=\"").append(titles.get(i)).append("\" sheetId=\"").append(id).append("\" r:id=\"rId").append(id).append("\"/>");
                relations.append("<Relationship Id=\"rId").append(id).append("\" Type=\"").append(DOC_REL).append("/worksheet\" Target=\"").append(sheet).append("\"/>");
            }
            part(zip,"[Content_Types].xml",types.append("</Types>").toString());
            part(zip,"_rels/.rels","<Relationships xmlns=\""+REL+"\"><Relationship Id=\"rId1\" Type=\""+DOC_REL+"/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>");
            part(zip,"xl/workbook.xml",workbook.append("</sheets></workbook>").toString());
            part(zip,"xl/_rels/workbook.xml.rels",relations.append("</Relationships>").toString());
        }
    }

    private static void row(XMLStreamWriter writer,String... cells) throws XMLStreamException {
        writer.writeStartElement("row");
        for (String cell:cells) {
            if (cell.length()>32767) throw new XMLStreamException("SPREADSHEET_CELL_LIMIT");
            writer.writeStartElement("c");
            writer.writeAttribute("t","inlineStr");
            writer.writeStartElement("is");
            writer.writeStartElement("t");
            writer.writeAttribute("xml","http://www.w3.org/XML/1998/namespace","space","preserve");
            writer.writeCharacters(cellText(cell));
            writer.writeEndElement();
            writer.writeEndElement();
            writer.writeEndElement();
        }
        writer.writeEndElement();
    }

    private static String cellText(String cell) {
        StringBuilder escaped=null;
        for (int i=0;i<cell.length();i++) {
            char c=cell.charAt(i);
            boolean literalEscape=c=='_' && i+6<cell.length() && cell.charAt(i+1)=='x' && cell.charAt(i+6)=='_';
            if (literalEscape) for (int j=i+2;j<i+6;j++) if (Character.digit(cell.charAt(j),16)<0) { literalEscape=false; break; }
            boolean invalid=c<32 && c!='\t' && c!='\n' || c=='\ufffe' || c=='\uffff' ||
                    Character.isHighSurrogate(c) && (i+1==cell.length() || !Character.isLowSurrogate(cell.charAt(i+1))) ||
                    Character.isLowSurrogate(c) && (i==0 || !Character.isHighSurrogate(cell.charAt(i-1)));
            if (literalEscape || invalid) {
                if (escaped==null) escaped=new StringBuilder(cell.substring(0,i));
                escaped.append(String.format(Locale.ROOT,"_x%04X_",(int)c));
            } else if (escaped!=null) escaped.append(c);
        }
        return escaped==null?cell:escaped.toString();
    }

    private static ZipEntry entry(String name) {
        ZipEntry entry=new ZipEntry(name);
        entry.setTime(0);
        return entry;
    }
    private static void part(ZipOutputStream zip,String name,String xml) throws IOException {
        zip.putNextEntry(entry(name));
        zip.write(xml.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
