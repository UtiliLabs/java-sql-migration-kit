package io.utililabs.jsm.cli;

import io.utililabs.jsm.api.*;
import io.utililabs.jsm.sql.Dialect;
import io.utililabs.jsm.sql.Rule;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.Test;
import picocli.CommandLine;
import static org.junit.Assert.*;

public class CliContractTest {
    @Test public void compactStatusKeepsTheFilenameAndOutcomesOnOneLine() {
        String totals="1/3 2500/4000 SQL 2000/6000";
        String name="folder/very-long/업무/😀.sql";
        assertEquals(totals,ConsoleProgress.terminalStatus(totals,"read","ok",name,60,3000));
        assertEquals("1/3 2500/4",ConsoleProgress.terminalStatus(totals,"read","ok",name,10,0));
        assertEquals("read …/😀.sql",ConsoleProgress.terminalStatus(totals,"read","ok",name,13,3000));
        assertEquals("…😀.sql",ConsoleProgress.terminalStatus(totals,"analysis","ok",name,7,3000));
        assertEquals("ok",ConsoleProgress.terminalStatus(totals,"read","ok",name,10,6000));
    }

    @Test public void consolePathsCannotInsertAdditionalDiagnosticLines() {
        String path="루트/\u001b[2Jquery\r\n\u009b\u202e\u2028\u2029.sql";
        assertEquals("루트/?[2Jquery??????.sql",ConsoleProgress.display(path));
        String ordinary="D:/업무 1/😀.sql";
        assertEquals(ordinary,ConsoleProgress.display(ordinary));
    }

    @Test public void reportDefectLeavesIndependentFormatsPublishable() throws Exception {
        Path root=Files.createTempDirectory("jsm-publish").toRealPath();
        Path output=io.utililabs.jsm.source.LocalOutput.createDirectory(root.resolve("reports"));
        List<String> failures=new ArrayList<>();
        try (ConsoleProgress progress=new ConsoleProgress(new PrintWriter(new StringWriter()),false,false,true)) {
            Main.Migration.publish(output,"report.csv",failures,progress,file->{
                file.open().write(1);
                throw new NullPointerException("sensitive report content");
            });
            Main.Migration.publish(output,"report.json",failures,progress,file->
                    file.open().write(2));
            assertEquals(1,failures.size());
            assertTrue(failures.get(0).startsWith("report.csv REPORT_INTERNAL_FAILURE "));
            assertFalse(failures.get(0).contains("sensitive"));
            assertArrayEquals(new byte[]{2},Files.readAllBytes(output.resolve("report.json")));
            Main.Migration.publish(output,"report.json",failures,progress,file->file.open().write(3));
            assertEquals(2,failures.size());
            assertEquals("report.json",failures.get(1));
            Main.Migration.publish(output,"report.xlsx",failures,progress,file->
                    io.utililabs.jsm.source.LocalOutput.requireSpace(output,Long.MAX_VALUE));
            assertEquals("report.xlsx WRITE_SPACE_INSUFFICIENT",failures.get(2));
            Main.Migration.publish(output,"report.html",failures,progress,file->{
                throw new java.nio.file.ReadOnlyFileSystemException();
            });
            assertEquals("report.html WRITE_STORE_READ_ONLY",failures.get(3));
            assertArrayEquals(new byte[]{2},Files.readAllBytes(output.resolve("report.json")));
            try (java.util.stream.Stream<Path> paths=Files.list(output)) { assertEquals(1,paths.count()); }
        } finally {
            Files.deleteIfExists(output.resolve("report.json"));
            Files.deleteIfExists(output);
            Files.deleteIfExists(root);
        }
    }

    @Test public void offlineOptionsAndConfigurationNeverEchoConnectionValues() throws IOException {
        Path dir=Files.createTempDirectory("jsm offline ").toRealPath();
        Path config=dir.resolve("설정.yml");
        try {
            Files.write(config,"migration:\n  source-jdbc-url: private-credential\n".getBytes(StandardCharsets.UTF_8));
            for (String[] args:new String[][]{
                    {"c","-F","json","--source-jdbc-url=private-credential"},
                    {"convert","--format=json","--password","private-credential"},
                    {"v","--iterations=10"},
                    {"convert","-G","-F","json","-C",config.toString()}}) {
                StringWriter error=new StringWriter(),response=new StringWriter();
                assertEquals(2,Main.commandLine().setOut(new PrintWriter(response,true))
                        .setErr(new PrintWriter(error,true)).execute(args));
                assertFalse((response.toString()+error).contains("private-credential"));
                JsonObject result=JsonParser.parseString(response.toString()).getAsJsonObject();
                assertEquals("OFFLINE_ONLY",result.get("code").getAsString());
                assertTrue(result.get("action").getAsString().contains("--schema-source"));
                assertTrue(error.toString().contains("--schema-target"));
            }
            Files.delete(config);
            StringWriter output=new StringWriter();
            CommandLine cli=Main.commandLine().setOut(new PrintWriter(output,true)).setErr(new PrintWriter(output,true));
            assertEquals(0,cli.execute("i","-o",config.toString()));
            byte[] defaults=Configuration.SAMPLE.getBytes(StandardCharsets.UTF_8);
            assertArrayEquals(defaults,Files.readAllBytes(config));
            assertEquals(2,cli.execute("init-config","--output",config.toString()));
            assertArrayEquals(defaults,Files.readAllBytes(config));
        } finally { Files.deleteIfExists(config); Files.deleteIfExists(dir); }
    }

    @Test public void settingsPreviewSharesPrecedenceWithoutTouchingInputs() throws IOException {
        Path config=Files.createTempFile("jsm-settings",".yml");
        try {
            Files.write(config,Configuration.SAMPLE.replace("path: .","path: private-project").getBytes(StandardCharsets.UTF_8));
            for (String option:Arrays.asList("-G","--show-config")) {
                StringWriter response=new StringWriter();
                assertEquals(0,Main.commandLine().setOut(new PrintWriter(response,true))
                        .execute("convert",option,"-C",config.toString(),"-f","mysql","--threads","2","-F","json"));
                JsonObject view=JsonParser.parseString(response.toString()).getAsJsonObject();
                assertEquals("mysql",view.get("from").getAsString());
                assertEquals("postgresql",view.get("to").getAsString());
                assertEquals(2,view.get("threads").getAsInt());
                assertEquals(1,view.get("sourceCount").getAsInt());
                assertFalse(response.toString().contains("private-project"));
                assertFalse(response.toString().contains(config.getFileName().toString()));
            }
            StringWriter defaults=new StringWriter();
            assertEquals(0,Main.commandLine().setOut(new PrintWriter(defaults,true)).execute("analyze","-G"));
            assertTrue(defaults.toString().contains("unset"));
        } finally { Files.deleteIfExists(config); }
    }

    @Test public void failedJsonDeliveryCannotReportSuccess() {
        StringWriter errors=new StringWriter();
        PrintWriter broken=new PrintWriter(new OutputStream() {
            @Override public void write(int value) throws IOException { throw new IOException("private destination"); }
        });
        try {
            int exit=Main.commandLine().setOut(broken).setErr(new PrintWriter(errors,true))
                    .execute("dialects","--format","json");
            assertEquals(5,exit);
            assertTrue(errors.toString().contains("RESULT_OUTPUT_FAILED"));
            assertFalse(errors.toString().contains("private destination"));
        } finally { broken.close(); }
    }

    @Test public void ruleEvidenceLinksToDocumentsAndRunnableFixtures() throws Exception {
        Map<String,Class<?>> suites=new HashMap<>();
        for (Class<?> suite:Arrays.asList(io.utililabs.jsm.CoreContractTest.class,
                io.utililabs.jsm.DirectionContractTest.class,io.utililabs.jsm.ContainerContractTest.class,
                io.utililabs.jsm.sql.DialectVerifierTest.class,ScopeProgressTest.class,
                io.utililabs.jsm.api.VerificationResultTest.class))
            suites.put(suite.getSimpleName(),suite);
        for (Rule rule:Rule.values()) {
            List<?> links=(List<?>)rule.explainEvidence().get("references");
            assertFalse(rule.id,links.isEmpty());
            for (Object link:links) {
                java.net.URI uri=java.net.URI.create((String)link);
                assertEquals(rule.id,"https",uri.getScheme());
                assertNotNull(rule.id,uri.getHost());
            }
            assertEquals(rule.testId,rule.testIds.get(0));
            assertEquals(rule.testIds.size(),new HashSet<>(rule.testIds).size());
            for (String testId:rule.testIds) {
                String[] test=testId.split("[.]",2);
                Class<?> suite=suites.get(test[0]);
                assertNotNull(testId,suite);
                java.lang.reflect.Method method=suite.getMethod(test[1]);
                assertTrue(testId,method.isAnnotationPresent(Test.class));
                assertFalse(testId,method.isAnnotationPresent(org.junit.Ignore.class) ||
                        suite.isAnnotationPresent(org.junit.Ignore.class));
            }
        }
    }

    @Test public void signaturesAreSharedAcrossApiCliAndReportEvidence() throws Exception {
        JsonObject cli=catalog("e","-r","function.first-non-null","-F","json");
        try (JsmSession session=Jsm.open()) {
            Set<String> ids=new HashSet<>();
            for (Rule rule:Rule.values()) {
                assertTrue(ids.add(rule.id));
                Map<String,Object> report=rule.explainEvidence();
                Map<String,String> api=session.explain(rule.id);
                assertEquals(rule.inputDomains,report.get("inputDomains"));
                assertEquals(String.join(" ",rule.inputDomains),api.get("inputDomains"));
                assertEquals(rule.resultDomain,api.get("resultDomain"));
                assertEquals(String.join(" ",rule.lossRisks),api.get("lossRisks"));
                assertFalse(rule.inputDomains.isEmpty());
                assertFalse(rule.lossRisks.isEmpty());
                assertFalse(rule.resultDomain.isEmpty());
                assertEquals(rule.testId,api.get("testId"));
                assertEquals(rule.testIds,report.get("testIds"));
                assertEquals(String.join(" ",rule.testIds),api.get("testIds"));
                if (rule.id.equals(cli.get("id").getAsString())) {
                    for (String key:report.keySet())
                        assertEquals(key,Main.JSON.toJsonTree(report.get(key)),cli.get(key));
                }
            }
        }
    }

    @Test public void ruleHelpAndDirectionCatalogShareStructuredEvidence() {
        JsonObject catalog=catalog("ls","-F","json");
        assertEquals(6,catalog.getAsJsonArray("databases").size());
        Set<String> directions=new HashSet<>();
        catalog.getAsJsonArray("directions").forEach(edge->{
            JsonObject direction=edge.getAsJsonObject();
            directions.add(direction.get("from").getAsString()+"/"+direction.get("to").getAsString());
            assertNotEquals(direction.get("from"),direction.get("to"));
        });
        assertEquals(30,directions.size());
        JsonObject related=catalog("dialects","--from","postgresql","--to","sqlserver","--format","json");
        assertEquals(1,related.getAsJsonArray("directions").size());
        JsonObject explained=catalog("e","-r","join.named-equality","-F","json");
        assertTrue(explained.getAsJsonArray("references").size()>0);
        assertEquals("DialectVerifierTest.usingJoinKeepsSharedKeysAndOuterRows",explained.get("testId").getAsString());
        assertTrue(related.getAsJsonArray("rules").asList().stream().anyMatch(rule->rule.getAsJsonObject().get("id").equals(explained.get("id"))));
        JsonObject reverse=catalog("ls","-f","sqlserver","-t","postgresql","-F","json");
        assertFalse(reverse.getAsJsonArray("rules").asList().stream().anyMatch(rule->rule.getAsJsonObject().get("id").equals(explained.get("id"))));
    }

    @Test public void allDirectionsReportTheEngineVersionGatesIndependently() {
        for (Dialect from:Dialect.values()) for (Dialect to:Dialect.values()) {
            if (from==to) continue;
            JsonObject inventory=catalog("ls","-f",from.id(),"--from-version",from.baseline,
                    "-t",to.id(),"--to-version",to.baseline,"-F","json");
            JsonObject profiles=inventory.getAsJsonObject("profiles");
            assertEquals(MigrationResult.ruleVersion(),inventory.get("ruleVersion").getAsString());
            for (com.google.gson.JsonElement item:inventory.getAsJsonArray("rules")) {
                JsonObject rule=item.getAsJsonObject();
                if (!rule.has("productionVersions")) continue;
                JsonObject checks=rule.getAsJsonObject("profileChecks");
                assertEquals(rule.getAsJsonObject("productionVersions").keySet(),checks.keySet());
                for (String production:checks.keySet()) for (String side:Arrays.asList("from","to"))
                    assertEquals(profiles.getAsJsonObject(side).getAsJsonObject("productionSupport").get(production),
                            checks.getAsJsonObject(production).get(side));
            }
            for (String side:Arrays.asList("from","to")) {
                Dialect db=side.equals("from")?from:to;
                JsonObject record=profiles.getAsJsonObject(side);
                assertEquals(db.id(),record.get("dialect").getAsString());
                assertEquals(Main.JSON.toJsonTree(new io.utililabs.jsm.sql.DialectProfile(db,db.baseline).productionSupport()),
                        record.get("productionSupport"));
            }
        }
    }

    @Test public void unexpectedArgumentFailuresCannotMasqueradeAsValidation() throws Exception {
        for (RuntimeException defect:Arrays.asList(new IllegalArgumentException("private-text"),
                new NumberFormatException("private-text"),new NullPointerException("private-text"))) {
            StringWriter out=new StringWriter(),err=new StringWriter();
            CommandLine root=Main.commandLine().setOut(new PrintWriter(out,true)).setErr(new PrintWriter(err,true));
            CommandLine.ParseResult parsed=root.parseArgs("convert","-i","-f","oracle","-t","mysql","-F","json");
            CommandLine command=parsed.subcommand().commandSpec().commandLine();
            assertEquals(5,root.getExecutionExceptionHandler().handleExecutionException(defect,command,parsed));
            assertEquals("INTERNAL_FAILURE",JsonParser.parseString(out.toString()).getAsJsonObject().get("code").getAsString());
            assertFalse((out.toString()+err).contains("private-text"));
        }
    }

    @Test public void inputCorrectionsAgreeAcrossConsoleAndStructuredOutput() {
        for (String[] test:new String[][]{{"-f","private-text","-t","oracle","UNKNOWN_DIALECT"},
                {"-f","oracle","-t","mysql","--from-version","private-text","DB_VERSION_INVALID"},
                {"-f","oracle","-t","mysql","--encoding","private-text","INPUT_CHARSET_INVALID"},
                {"-f","oracle","-t","mysql","--extensions",".private-text","FILE_EXTENSION_REQUIRED"},
                {"-f","oracle","-t","mysql","--dry-run","--apply","APPLY_MODE_CONFLICT"}}) {
            java.util.List<String> args=new java.util.ArrayList<>(Arrays.asList("convert","-F","json","-s","private-text"));
            args.addAll(Arrays.asList(test).subList(0,test.length-1));
            StringWriter out=new StringWriter(),err=new StringWriter();
            int code=Main.commandLine().setOut(new PrintWriter(out,true)).setErr(new PrintWriter(err,true))
                    .execute(args.toArray(new String[0]));
            assertEquals(test[test.length-1],2,code);
            JsonObject failure=JsonParser.parseString(out.toString()).getAsJsonObject();
            assertEquals(test[test.length-1],failure.get("code").getAsString());
            assertTrue(err.toString().contains(failure.get("action").getAsString()));
            assertFalse((out.toString()+err).contains("private-text"));
        }
    }

    @Test public void malformedSourcePathShowsTheOptionWithoutEchoingTheValue() {
        StringWriter out=new StringWriter(),err=new StringWriter();
        int code=Main.commandLine().setOut(new PrintWriter(out,true)).setErr(new PrintWriter(err,true))
                .execute("c","-F","json","-f","oracle","-t","postgresql","-s","private-text\0path");
        assertEquals(2,code);
        JsonObject failure=JsonParser.parseString(out.toString()).getAsJsonObject();
        assertEquals("INPUT_PATH_INVALID",failure.get("code").getAsString());
        assertTrue(err.toString().contains("--source"));
        assertTrue(err.toString().contains(failure.get("action").getAsString()));
        assertFalse((out.toString()+err).contains("private-text"));
    }

    @Test public void stdinPreservesScriptOnlyWithExplicitConsent() {
        String sql="\uFEFFSELECT CAST(7 AS BIGINT) AS [OrderId] /* private-marker */;\r\n"+
                "SELECT CAST(8 AS BIGINT) AS [OrderId] /* 업무 ID */;\r\n";
        byte[] bytes=sql.getBytes(StandardCharsets.UTF_8);
        JsonObject summary=stdinReport(bytes,0,false);
        assertFalse(summary.has("sql"));
        assertFalse(summary.toString().contains("private-marker"));
        assertEquals(2,summary.getAsJsonArray("entries").size());
        JsonObject full=stdinReport(bytes,0,true);
        assertEquals(sql.replace("[OrderId]","\"OrderId\""),full.get("sql").getAsString());
        assertEquals(summary.get("entries"),full.get("entries"));
        bytes[bytes.length-1]=(byte)0xC3;
        JsonObject failure=stdinReport(bytes,2,true);
        assertEquals("ENCODING_INVALID",failure.get("code").getAsString());
        assertFalse(failure.has("sql"));
        assertFalse(failure.toString().contains("private-marker"));
    }

    private static JsonObject stdinReport(byte[] bytes,int expected,boolean show) {
        StringWriter out=new StringWriter(),err=new StringWriter();
        CommandLine cli=Main.commandLine().setOut(new PrintWriter(out,true)).setErr(new PrintWriter(err,true));
        Main.Convert convert=cli.getSubcommands().get("convert").getCommand();
        convert.input=new ByteArrayInputStream(bytes);
        List<String> args=new ArrayList<>(Arrays.asList("c","-i","-f","sqlserver","-t","postgresql","-F","json","--quiet"));
        if (show) args.add("--include-sql-text");
        int exit=cli.execute(args.toArray(new String[0]));
        assertEquals(err.toString(),expected,exit);
        assertFalse(err.toString().contains("private-marker"));
        return JsonParser.parseString(out.toString()).getAsJsonObject();
    }

    @Test public void structuredErrorsKeepRawArgumentsOutOfStdout() {
        for (String[] args:Arrays.asList(
                new String[]{"c","-i","-F","json","--bad-option","private-text"},
                new String[]{"convert","--stdin","--format=json","--from","oracle","--to","mysql","--apply"},
                new String[]{"convert","-F=json","-s","private-text","--stdin"})) {
            StringWriter out=new StringWriter(),err=new StringWriter();
            int code=Main.commandLine().setOut(new PrintWriter(out,true)).setErr(new PrintWriter(err,true)).execute(args);
            assertEquals(2,code);
            JsonObject failure=JsonParser.parseString(out.toString()).getAsJsonObject();
            assertEquals(code,failure.get("exitCode").getAsInt());
            assertTrue(failure.has("failureStage"));
            assertFalse(failure.get("action").getAsString().isEmpty());
            assertFalse(out.toString().contains("private-text"));
            assertFalse(err.toString().contains("private-text"));
        }
    }

    private static JsonObject catalog(String... args) {
        StringWriter output=new StringWriter();
        CommandLine root=Main.commandLine().setOut(new PrintWriter(output,true));
        assertEquals(0,root.execute(args));
        return JsonParser.parseString(output.toString()).getAsJsonObject();
    }

    @Test public void plainHelpOverridesForcedColorForOnlyOneInvocation() {
        CommandLine cli=Main.commandLine();
        cli.setColorScheme(CommandLine.Help.defaultColorScheme(CommandLine.Help.Ansi.ON));
        for (String[] args:new String[][]{{"c","--no-color","--help"},{"--no-color","-h"},{"d","--no-color","-h"}}) {
            StringWriter output=new StringWriter();
            cli.setOut(new PrintWriter(output,true));
            assertEquals(0,cli.execute(args));
            assertTrue(output.toString().contains("--no-color"));
            assertFalse(output.toString().contains(String.valueOf((char)27)));
            assertEquals(CommandLine.Help.Ansi.ON,cli.getColorScheme().ansi());
        }
    }

    @Test public void aliasesAndHelpHaveOneDefinition() throws IOException {
        List<String> manual=Files.readAllLines(Paths.get("doc/USER-GUIDE.md"),StandardCharsets.UTF_8);
        CommandLine root=Main.commandLine();
        for (CommandLine command:new LinkedHashSet<>(root.getSubcommands().values())) {
            String expected=command.getUsageMessage(CommandLine.Help.Ansi.OFF);
            assertTrue(expected.contains("예시"));
            String name=command.getCommandSpec().name();
            List<String> spellings=new ArrayList<>();
            spellings.add(name);
            for (String alias:command.getCommandSpec().aliases()) {
                String pair="| `"+alias+"` | `"+name+"` |";
                assertTrue(pair,manual.stream().anyMatch(line->line.contains(pair)));
                spellings.add(alias);
            }
            assertTrue(name,spellings.size()>1);
            for (String spelling:spellings) {
                assertSame(command,root.getSubcommands().get(spelling));
                for (String flag:Arrays.asList("-h","--help")) {
                    StringWriter output=new StringWriter();
                    root.setOut(new PrintWriter(output,true));
                    assertEquals(0,root.execute(spelling,flag));
                    assertEquals(expected,output.toString());
                }
            }
        }
        StringWriter errors=new StringWriter();
        root.setErr(new PrintWriter(errors,true));
        assertEquals(2,root.execute("metadata"));
        for (String option:Arrays.asList("--side","--config","--output")) assertTrue(errors.toString().contains(option));
        assertEquals(2,root.execute("conver"));
        assertTrue(errors.toString().contains("convert"));
    }

    @Test public void publishedCommandLinesUseRegisteredOptions() throws IOException {
        java.util.regex.Pattern token=java.util.regex.Pattern.compile("\\G\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"']+))");
        String prefix="java -jar jsm.jar ";
        for (String path:Arrays.asList("README.md","doc/USER-GUIDE.md")) {
            Set<String> commands=new HashSet<>();
            for (String line:Files.readAllLines(Paths.get(path),StandardCharsets.UTF_8)) {
                int offset=line.indexOf(prefix);
                if (offset!=0 && (offset<3 || !line.substring(0,offset).endsWith(" | "))) continue;
                String arguments=line.substring(offset+prefix.length()).trim();
                java.util.regex.Matcher matcher=token.matcher(arguments);
                List<String> args=new ArrayList<>();
                int end=0;
                while (matcher.find()) {
                    end=matcher.end();
                    args.add(matcher.group(1)!=null?matcher.group(1):matcher.group(2)!=null?matcher.group(2):matcher.group(3));
                }
                assertEquals(line,arguments.length(),end);
                CommandLine.ParseResult parsed=Main.commandLine().parseArgs(args.toArray(new String[0]));
                if (parsed.hasSubcommand()) commands.add(args.get(0));
                else assertTrue(line,parsed.isUsageHelpRequested() || parsed.hasMatchedOption("--version"));
            }
            assertTrue(path,commands.containsAll(Arrays.asList("c","convert","v","verify")));
        }
    }

    @Test public void publishedDirectionTablesMatchTheCatalog() throws IOException {
        List<String> names=Arrays.asList("Oracle","PostgreSQL","MySQL","MariaDB","SQL Server","Tibero");
        Dialect[] databases=Dialect.values();
        assertEquals(names.size(),databases.length);
        Map<Dialect,Set<Dialect>> edges=new EnumMap<>(Dialect.class);
        for (Rule.Direction direction:Rule.directions(null,null)) {
            Dialect source=Dialect.parse(direction.from),target=Dialect.parse(direction.to);
            assertNotEquals(source,target);
            assertEquals(source.baseline,direction.fromBaseline);
            assertEquals(target.baseline,direction.toBaseline);
            assertTrue(edges.computeIfAbsent(source,k->EnumSet.noneOf(Dialect.class)).add(target));
        }
        List<String> table=new ArrayList<>();
        table.add("| 원본 ↓ / 대상 → | "+String.join(" | ",names)+" |");
        table.add("| --- | "+String.join(" | ",Collections.nCopies(names.size(),":---:"))+" |");
        int directions=0;
        for (int row=0;row<databases.length;row++) {
            String name=names.get(row);
            Dialect source=databases[row];
            assertEquals(source,Dialect.parse(name.replace(" ","")));
            List<String> cells=new ArrayList<>();
            for (Dialect target:databases) {
                boolean supported=edges.getOrDefault(source,Collections.emptySet()).contains(target);
                assertEquals(source+" -> "+target,source!=target,supported);
                cells.add(supported?"✓":"—");
                if (supported) directions++;
            }
            table.add("| "+name+" | "+String.join(" | ",cells)+" |");
        }
        assertEquals(30,directions);
        for (String path:Arrays.asList("README.md","doc/USER-GUIDE.md")) {
            List<String> lines=Files.readAllLines(Paths.get(path),StandardCharsets.UTF_8);
            int start=lines.indexOf(table.get(0));
            assertTrue(path,start>=0 && lines.size()-start>=table.size());
            assertEquals(path,start,lines.lastIndexOf(table.get(0)));
            assertEquals(path,table,lines.subList(start,start+table.size()));
        }
    }

    @Test public void sameDialectOnlyAnalyzesAndBothProfilesAreExplicit() throws IOException {
        try (JsmSession session=Jsm.open()) {
            for (Dialect db:Dialect.values()) {
                MigrationRequest request=MigrationRequest.builder().from(db.name()).to(db.id()).sql("/* 업무 */").build();
                assertEquals(0,session.analyze(request).exitCode());
                try { session.convert(request); fail("distinct dialects required"); }
                catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("different dialects")); }
            }
        }
        for (String value:Arrays.asList("pg","db2","",null)) {
            try { Dialect.parse(value); fail("explicit dialect required"); }
            catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("UNKNOWN_DIALECT")); }
        }
    }
}
