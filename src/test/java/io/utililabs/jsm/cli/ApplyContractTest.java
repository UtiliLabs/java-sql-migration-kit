package io.utililabs.jsm.cli;

import com.google.gson.*;
import io.utililabs.jsm.api.*;
import io.utililabs.jsm.source.FileInput;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

public class ApplyContractTest {
    @Rule public TemporaryFolder temporary=new TemporaryFolder();
    private static final String SQL="SELECT CAST(7 AS INT) AS [Value] /* 한글 */\r\n";

    @Test public void discardedPathComponentsCannotRedirectPlanReadsOrWrites() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path source=root.resolve("input.sql");
        write(source,SQL);
        Path plan=plan(source,root.resolve("run"));
        Path invalid=source.resolve("..");
        Path regular=Files.createDirectory(root.resolve("nested")).resolve("..");
        Path related=root.relativize(plan);
        byte[] original=Files.readAllBytes(plan);
        assertArrayEquals(original,FileInput.readLocal(regular.resolve(related),FileInput.MAX_BYTES));
        assertThrows(IOException.class,()->FileInput.readLocal(invalid.resolve(related),FileInput.MAX_BYTES));
        assertThrows(IOException.class,()->io.utililabs.jsm.source.LocalOutput.createDirectory(invalid.resolve("out")));
        assertFalse(Files.exists(root.resolve("out")));
        try (JsmSession session=Jsm.open()) {
            MigrationRequest request=migration(source);
            Path alias=invalid.resolve(related);
            VerificationResult outcome=session.verify(new VerifyRequest(alias,request));
            assertFalse(outcome.staticVerified);
            assertTrue(outcome.unverifiedScopes.containsKey("RUN.PLAN_INPUT_UNAVAILABLE"));
            assertThrows(IOException.class,()->session.apply(new ApplyRequest(alias,request,false,false)));
            assertThrows(IOException.class,()->session.recover(new RecoverRequest(invalid.resolve("journal.json"),request)));
        }
        assertArrayEquals(original,Files.readAllBytes(plan));
        assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
    }

    @Test public void windowsGitPathAndHardLinkGuard() throws Exception {
        assumeTrue(java.io.File.separatorChar=='\\');
        Path root=temporary.getRoot().toPath().toRealPath();
        assumeTrue("NTFS".equalsIgnoreCase(Files.getFileStore(root).type()));
        Path project=Files.createDirectory(root.resolve("project"));
        Path file=project.resolve("한글.sql");
        write(file,SQL);
        for (String[] args:new String[][]{{"git","init","-q"},{"git","add","project"},
                {"git","-c","user.name=Test","-c","user.email=test@example.invalid","commit","-qm","fixture"}}) {
            assertEquals(0,new ProcessBuilder(args).directory(root.toFile()).inheritIO().start().waitFor());
        }
        Path alias=Files.createLink(root.resolve("alias.sql"),file);
        String[] args={"c","-q","-A","-s",project.toString(),"-f","sqlserver","-t","postgresql","-o",root.resolve("first").toString()};
        assertTrue(Main.commandLine().execute(args)!=0);
        assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(alias));
        Files.delete(alias);
        args[args.length-1]=root.resolve("second").toString();
        assertEquals(0,Main.commandLine().execute(args));
        assertArrayEquals(SQL.replace("[Value]","\"Value\"").getBytes(StandardCharsets.UTF_8),Files.readAllBytes(file));
    }

    @Test public void cliRecoveryRespectsProviderAndMixedRootIdentities() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path first=Files.createDirectory(root.resolve("one")),second=Files.createDirectory(root.resolve("다른 경로"));
        Path a=first.resolve("read.sql"),b=second.resolve("read.sql");
        String original="\uFEFF"+SQL;
        String changed=original.replace("[Value]","\"Value\"");
        write(a,original);
        write(b,original);
        Path cfg=root.resolve("scope.yml"),run=root.resolve("plan");
        write(cfg,"source:\n  path: ['"+first.toString().replace("'","''")+"', '"+b.toString().replace("'","''")+"']\n");
        String config=cfg.toString(),plan=run.resolve("plan.json").toString();
        assertEquals(0,Main.commandLine().execute("convert","-q","-C",config,"-f","sqlserver","-t","postgresql","-o",run.toString()));
        byte[] manifest=Files.readAllBytes(Paths.get(plan));
        boolean supported;
        try (DirectoryStream<Path> stream=Files.newDirectoryStream(root)) {
            supported=java.io.File.separatorChar=='\\' && "NTFS".equalsIgnoreCase(Files.getFileStore(root).type())
                    || stream instanceof SecureDirectoryStream && Files.getFileStore(root).supportsFileAttributeView("posix");
        }
        java.io.StringWriter out=new java.io.StringWriter();
        int exit=Main.commandLine().setOut(new java.io.PrintWriter(out,true)).execute("ap","-q","-p",plan,"-C",config);
        JsonObject result=JsonParser.parseString(out.toString()).getAsJsonObject();
        String code=result.get("code").getAsString();
        if (supported) {
            assertEquals(code,0,exit);
            for (Path file:Arrays.asList(a,b)) assertArrayEquals(changed.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(file));
            String journal=result.get("journal").getAsString();
            out.getBuffer().setLength(0);
            int recovered=Main.commandLine().setOut(new java.io.PrintWriter(out,true))
                    .execute("rec","-q","-j",journal,"-C",config);
            assertEquals(JsonParser.parseString(out.toString()).getAsJsonObject().get("code").getAsString(),0,recovered);
        } else {
            assertEquals(code,3,exit);
            assertEquals("ATOMIC_SOURCE_REPLACEMENT_UNAVAILABLE",code);
        }
        assertArrayEquals(manifest,Files.readAllBytes(Paths.get(plan)));
        for (Path file:Arrays.asList(a,b)) assertArrayEquals(original.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(file));
    }

    @Test public void jsonOnlyCommandsRetainTheirErrorEnvelope() {
        for (String command:Arrays.asList("v","verify","ap","apply","rec","recover","cmp","compare")) {
            java.io.StringWriter output=new java.io.StringWriter();
            int status=Main.commandLine().setOut(new java.io.PrintWriter(output))
                    .setErr(new java.io.PrintWriter(new java.io.StringWriter())).execute(command);
            assertEquals(command,2,status);
            JsonObject result=JsonParser.parseString(output.toString()).getAsJsonObject();
            assertEquals(command,"ARGUMENTS",result.get("failureStage").getAsString());
            assertEquals(command,status,result.get("exitCode").getAsInt());
        }
    }

    @Test public void providerPathsCannotImpersonateInputOrResourceLimits() throws Exception {
        for (String path:Arrays.asList("CANCELLED","FILE_SIZE_LIMIT","INPUT_MEMORY_LIMIT","JSON_DOCUMENT_VALUE_LIMIT",
                "PLAN_FORMAT_INVALID","REPLAY_DOCUMENT_LIMIT","SOURCE_CHANGED")) {
            java.io.IOException failure=new NoSuchFileException(path);
            assertFalse(FileInput.hasCode(failure,path));
            assertTrue(FileInput.hasCode(new java.io.IOException(path),path));
            java.io.StringWriter errors=new java.io.StringWriter(),output=new java.io.StringWriter();
            picocli.CommandLine cli=Main.commandLine().setOut(new java.io.PrintWriter(output)).setErr(new java.io.PrintWriter(errors));
            picocli.CommandLine.ParseResult parse=cli.parseArgs("c","-i","-f","sqlserver","-t","postgresql","-F","json");
            int status=cli.getExecutionExceptionHandler().handleExecutionException(failure,cli,parse);
            assertEquals(path,5,status);
            assertFalse(errors.toString().contains(path));
            assertTrue(output.toString(),output.toString().contains("IO_FAILURE"));
        }
    }

    @Test public void statusEvidenceNeverReplacesTheOperationOutcome() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path source=root.resolve("query.sql"),run=root.resolve("run");
        write(source,SQL);
        Path config=root.resolve("migration.yml");
        write(config,"source:\n  path: '"+source.toString().replace("'","''")+"'\n");
        assertEquals(0,Main.commandLine().execute("c","-q","-s",source.toString(),"-f","sqlserver",
                "-t","postgresql","-o",run.toString()));
        Path saved=run.resolve("plan.json");
        byte[] original=Files.readAllBytes(saved);
        for (int i=0;i<2;i++) {
            Path output=root.resolve("export-"+i);
            java.io.StringWriter stdout=new java.io.StringWriter(),stderr=new java.io.StringWriter();
            assertEquals(0,Main.commandLine().setOut(new java.io.PrintWriter(stdout)).setErr(new java.io.PrintWriter(stderr))
                    .execute("ap",i==0?"-q":"-v","-p",saved.toString(),"-C",config.toString(),"--output",output.toString()));
            JsonObject json=JsonParser.parseString(stdout.toString()).getAsJsonObject();
            JsonObject counts=json.getAsJsonObject("outcomeCounts");
            assertEquals(1,counts.getAsJsonObject("files").get("EXPORTED").getAsInt());
            assertEquals(1,counts.getAsJsonObject("statements").get("EXPORTED").getAsInt());
            if (i==0) assertEquals("",stderr.toString());
            else {
                assertTrue(stderr.toString(),stderr.toString().contains("내보내기 SKIPPED  PATCHES_EXPORTED"));
                assertTrue(stderr.toString().contains("파일 {EXPORTED=1}  구문 {EXPORTED=1}"));
                assertTrue(stderr.toString().contains("종료 코드 0"));
            }
        }
        try (DirectoryStream<Path> reports=Files.newDirectoryStream(run,"application-*.json")) {
            int count=0;
            for (Path file:reports) {
                String text=new String(Files.readAllBytes(file),StandardCharsets.UTF_8);
                JsonObject result=JsonParser.parseString(text).getAsJsonObject();
                assertEquals("PATCHES_EXPORTED",result.get("code").getAsString());
                assertEquals(1,result.get("affectedFiles").getAsInt());
                assertEquals(1,result.getAsJsonObject("outcomeCounts").getAsJsonObject("files").get("EXPORTED").getAsInt());
                assertFalse(text.contains("SELECT CAST"));
                count++;
            }
            assertEquals(2,count);
        }
        assertArrayEquals(original,Files.readAllBytes(saved));
        assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
    }

    @Test public void legacyPreviewKeepsAdjacentLinesPrivateAcrossAllSeparators() throws Exception {
        Path source=temporary.getRoot().toPath().toRealPath().resolve("legacy.sql");
        java.nio.charset.Charset encoding=java.nio.charset.Charset.forName("EUC-KR");
        for (String separator:java.util.Arrays.asList("\r","\n","\r\n")) {
            String sql="/* private-before */"+separator+"SELECT CAST(7 AS INT) AS [Value] /* 한글 */"+
                    separator+"/* private-after */";
            byte[] original=sql.getBytes(encoding);
            Files.write(source,original);
            MigrationRequest request=MigrationRequest.builder().source(source).encoding(encoding)
                    .from("sqlserver").to("postgresql").build();
            try (JsmSession session=Jsm.open()) {
                MigrationResult result=session.prepareApply(request);
                assertThrows(IllegalArgumentException.class,()->result.writePreview(null));
                java.io.StringWriter output=new java.io.StringWriter();
                result.writePreview(output);
                String patch=output.toString();
                assertTrue(patch.contains("@@ -2,1 +2,1 @@"));
                assertTrue(patch.contains("+SELECT CAST(7 AS INT) AS \"Value\" /* 한글 */"));
                assertFalse(patch.contains("private-"));
                assertFalse(patch.contains("No newline"));
                assertArrayEquals(original,Files.readAllBytes(source));
            }
        }
    }

    @Test public void previewRequiresConsentAndPreservesOriginal() throws Exception {
        Path directory=temporary.getRoot().toPath().toRealPath();
        Path source=directory.resolve("한글.sql"),run=directory.resolve("review");
        write(source,SQL);
        java.io.StringWriter warnings=new java.io.StringWriter();
        assertEquals(0,Main.commandLine().setErr(new java.io.PrintWriter(warnings,true))
                .execute("c","-s",source.toString(),"-f","sqlserver","-t","postgresql","-o",run.toString(),"-D"));
        assertTrue(warnings.toString().contains("preview.patch"));
        String preview=new String(Files.readAllBytes(run.resolve("preview.patch")),StandardCharsets.UTF_8);
        assertTrue(preview.contains("@@ -1,1 +1,1 @@\n-"+SQL));
        assertTrue(preview.contains("+SELECT CAST(7 AS INT) AS \"Value\""));
        assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
        assertFalse(new String(Files.readAllBytes(run.resolve("plan.json")),StandardCharsets.UTF_8).contains("/* 한글 */"));
    }

    @Test public void replayChecksDirectedRulesAndRejectsSelfDeclaredSuccess() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath(),source=root.resolve("read.sql");
        write(source,SQL+"GO\r\n"+SQL);
        MigrationRequest request=migration(source);
        try (JsmSession session=Jsm.open()) {
            MigrationResult live=session.convert(request);
            Path saved=plan(live,root.resolve("run"));
            JsonObject manifest=JsonParser.parseString(new String(Files.readAllBytes(saved),StandardCharsets.UTF_8)).getAsJsonObject();
            manifest.addProperty("ruleVersion",MigrationResult.ruleVersion());
            manifest.add("rules",new Gson().toJsonTree(live.getRuleEvidence()));
            write(saved,manifest.toString());
            VerificationResult positive=session.verify(new VerifyRequest(saved,request));
            assertTrue(positive.staticVerified);
            assertEquals(2,positive.compared);
            for (String key:Arrays.asList("rules","ruleVersion","sourceContext","observedProductions","application","verification","limits")) {
                JsonObject forged=manifest.deepCopy();
                JsonObject direction=forged.getAsJsonArray("rules").get(0).getAsJsonObject()
                        .getAsJsonArray("plannedDirections").get(0).getAsJsonObject();
                if (key.equals("sourceContext")) direction.addProperty(key,"another session");
                else if (key.equals("observedProductions")) assertNotNull(direction.remove(key));
                else if (key.equals("rules") || key.equals("ruleVersion")) forged.remove(key);
                else forged.addProperty(key,"PASSED");
                write(saved,forged.toString());
                assertEquals(key,"MISMATCH",session.verify(new VerifyRequest(saved,request)).verification);
                assertEquals(key,"PLAN_REPLAY_MISMATCH",session.apply(new ApplyRequest(saved,request,false,false)).code);
            }
            assertArrayEquals((SQL+"GO\r\n"+SQL).getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
        }
    }

    @Test public void replayRequiresExactIntegerRanges() throws Exception {
        Path directory=temporary.getRoot().toPath().toRealPath();
        Path source=directory.resolve("test.sql");
        write(source,SQL);
        Path plan=plan(source,directory.resolve("run"));
        JsonObject forged=JsonParser.parseString(new String(Files.readAllBytes(plan),StandardCharsets.UTF_8)).getAsJsonObject();
        JsonObject range=forged.getAsJsonArray("entries").get(0).getAsJsonObject().getAsJsonArray("ranges").get(0).getAsJsonObject();
        range.add("byteEnd",JsonParser.parseString(range.get("byteEnd").getAsString()+".00000000000000000001"));
        write(plan,forged.toString());
        try (JsmSession session=Jsm.open()) {
            assertEquals("PLAN_REPLAY_MISMATCH",session.apply(new ApplyRequest(plan,migration(source),false,false)).code);
        }
        assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
    }

    @Test public void failedLiveAnalysisOutranksAnApparentReplayMismatch() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath(),source=root.resolve("test.sql");
        write(source,SQL);
        Path saved=plan(source,root.resolve("run"));
        Path output=root.resolve("export");
        MigrationRequest broken=MigrationRequest.builder().source(source).from("sqlserver").to("postgresql")
                .sourceSchema(root.resolve("absent.ddl")).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult live=session.prepareApply(broken);
            assertEquals(5,live.exitCode());
            ApplyResult rejected=session.apply(new ApplyRequest(saved,broken,true,false,output),live);
            assertEquals("SOURCE_ANALYSIS_INCOMPLETE",rejected.code);
            assertEquals(5,rejected.exitCode());
            assertEquals("NONE",rejected.replayDifference);
            assertNotNull(rejected.analysisProblem);
            assertEquals("SCHEMA_READ_FAILED",rejected.analysisProblem.code);
            assertTrue(Main.Action.writeSummary(rejected,"내보내기").contains("SCHEMA_READ_FAILED"));
            java.io.ByteArrayOutputStream status=new java.io.ByteArrayOutputStream();
            rejected.writeStatus(status);
            JsonObject document=JsonParser.parseString(status.toString("UTF-8")).getAsJsonObject();
            assertEquals("SCHEMA_READ_FAILED",document.getAsJsonObject("analysisProblem").get("code").getAsString());
            assertEquals(rejected.analysisProblem.path,document.getAsJsonObject("analysisProblem").get("path").getAsString());
            assertTrue(rejected.guidance.stream().anyMatch(step->step.contains("SCHEMA_READ_FAILED")));
            assertEquals(0,rejected.affectedFiles);
            assertTrue(Files.notExists(output));
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
        }
    }

    @Test public void reverseDirectionIsNotRecoveryOrAnIdempotentReplay() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path source=root.resolve("reverse.sql");
        write(source,SQL);
        Path stored=plan(source,root.resolve("run"));
        MigrationRequest reverse=MigrationRequest.builder().source(source).from("postgresql").to("sqlserver").build();
        try (JsmSession session=Jsm.open()) {
            VerificationResult verified=session.verify(new VerifyRequest(stored,reverse));
            assertEquals("PLAN_REPLAY_MISMATCH",verified.reason);
            assertEquals("REVERSE_DIRECTION",verified.replayDifference);
            ApplyResult apply=session.apply(new ApplyRequest(stored,reverse,true,true));
            assertEquals(verified.replayDifference,apply.replayDifference);
            assertEquals(4,apply.exitCode());
            assertEquals(0,apply.affectedFiles);
            assertTrue(apply.guidance.stream().anyMatch(step->step.contains("recover")));
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
        }
    }

    @Test public void replayRejectsAnInventedDiscoveryExclusionWithoutOpeningIt() throws Exception {
        Path directory=temporary.getRoot().toPath().toRealPath();
        Path work=Files.createDirectory(directory.resolve("work"));
        Path sql=work.resolve("query.sql");
        write(sql,SQL);
        Path saved=plan(work,directory.resolve("run"));
        JsonObject manifest=JsonParser.parseString(new String(Files.readAllBytes(saved),StandardCharsets.UTF_8)).getAsJsonObject();
        Path invented=work.resolve("never-create");
        try (JsmSession session=Jsm.open()) {
            for (String path:Arrays.asList(invented.toString(),"relative",work.toString(),
                    directory.resolve("traversal").resolve("..").resolve("run").toString())) {
                manifest.addProperty("output",path);
                write(saved,manifest.toString());
                ApplyResult result=session.apply(new ApplyRequest(saved,migration(work),false,false));
                assertEquals("PLAN_REPLAY_MISMATCH",result.code);
                assertEquals("CONFIGURATION",result.replayDifference);
                assertFalse(Files.exists(invented));
            }
        }
        assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(sql));
    }

    @Test public void rejectsStaleOrForgedPlanAtReplayBeforeOpeningTheWriteBoundary() throws Exception {
        Path directory=temporary.getRoot().toPath().toRealPath();
        Path source=directory.resolve("test.sql");
        write(source,SQL);
        Path plan=plan(source,directory.resolve("run"));
        MigrationRequest migration=migration(source);
        String serialized=new String(Files.readAllBytes(plan),StandardCharsets.UTF_8);
        JsonObject forged=JsonParser.parseString(serialized).getAsJsonObject();
        forged.getAsJsonArray("entries").get(0).getAsJsonObject().getAsJsonArray("ranges")
                .get(0).getAsJsonObject().addProperty("byteStart",0);
        write(plan,forged.toString());
        try (JsmSession session=Jsm.open()) {
            ApplyResult rejected=session.apply(new ApplyRequest(plan,migration,false,false));
            assertEquals("PLAN_REPLAY_MISMATCH",rejected.code);
            assertEquals("ENTRIES",rejected.replayDifference);
            assertEquals(4,rejected.exitCode());
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
            write(plan,serialized);
            JsonObject evidence=new JsonObject();
            evidence.addProperty("planHash",FileInput.hash(serialized.getBytes(StandardCharsets.UTF_8)));
            evidence.addProperty("verification","MISMATCH");
            write(plan.getParent().resolve("verification-result.json"),evidence.toString());
            assertEquals("RESULT_VERIFICATION_MISMATCH",session.apply(new ApplyRequest(plan,migration,false,false)).code);
            write(source,SQL+"-- user edit\r\n");
            assertEquals(4,session.apply(new ApplyRequest(plan,migration,false,false)).exitCode());
            assertTrue(new String(Files.readAllBytes(source),StandardCharsets.UTF_8).contains("user edit"));
        }
        try (DirectoryStream<Path> internal=Files.newDirectoryStream(plan.getParent(),"write-*")) {
            assertFalse(internal.iterator().hasNext());
        }
    }

    @Test public void malformedPlanNeverBorrowsLiveVerificationOrLeaksItsPayload() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path source=root.resolve("sample.sql"),plan=root.resolve("plan.json");
        write(source,SQL);
        try (JsmSession session=Jsm.open()) {
            for (byte[] malformed:java.util.Arrays.asList(new byte[]{(byte)0xc3,0x28},
                    "{\"x\":1,\"x\":2}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    "[\"sensitive\"]".getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                Files.write(plan,malformed);
                for (String action:new String[]{"verify","apply"}) {
                    java.io.StringWriter out=new java.io.StringWriter(),err=new java.io.StringWriter();
                    int exit=Main.commandLine().setOut(new java.io.PrintWriter(out,true))
                            .setErr(new java.io.PrintWriter(err,true)).execute(action,"-p",plan.toString());
                    assertEquals(err.toString(),2,exit);
                    assertEquals("PLAN_FORMAT_INVALID",com.google.gson.JsonParser.parseString(out.toString())
                            .getAsJsonObject().get("code").getAsString());
                    assertFalse((out.toString()+err).contains("sensitive"));
                }
                VerificationResult result=session.verify(new VerifyRequest(plan,migration(source)));
                assertEquals("ERROR",result.verification);
                assertEquals("PLAN_FORMAT_INVALID",result.reason);
                ApplyResult rejected=session.apply(new ApplyRequest(plan,migration(source),true,false));
                assertEquals("PLAN_FORMAT_INVALID",rejected.code);
                assertEquals(0,rejected.affectedFiles);
                assertEquals("",rejected.journal);
                assertArrayEquals(SQL.getBytes(java.nio.charset.StandardCharsets.UTF_8),Files.readAllBytes(source));
                assertEquals(Integer.valueOf(1),result.unverifiedScopes.get("RUN.PLAN_FORMAT_INVALID"));
                assertEquals(0,result.compared);
                assertFalse(result.staticVerified);
                assertNull(result.evidence);
            }
        }
    }

    @Test public void replayLimitsCannotHideIndependentInputFailures() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path input=root.resolve("ok.sql"),plan=root.resolve("large.json");
        write(input,SQL);
        try (java.nio.channels.FileChannel file=java.nio.channels.FileChannel.open(plan,
                StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)) {
            file.write(java.nio.ByteBuffer.wrap(new byte[]{1}),io.utililabs.jsm.source.FileInput.MAX_BYTES);
        }
        try (JsmSession session=Jsm.open()) {
            VerificationResult limited=session.verify(new VerifyRequest(plan,migration(input)));
            assertEquals(3,limited.exitCode());
            assertEquals("VERIFICATION_EVIDENCE_LIMIT",limited.reason);
            VerificationResult failed=session.verify(new VerifyRequest(plan,migration(root.resolve("missing.sql"))));
            assertEquals(5,failed.exitCode());
            assertEquals("PLAN_INPUT_UNAVAILABLE",failed.reason);
            assertTrue(failed.unverifiedScopes.containsKey("RUN.VERIFICATION_EVIDENCE_LIMIT"));
            assertTrue(failed.unverifiedScopes.containsKey("RUN.PLAN_INPUT_UNAVAILABLE"));
            assertFalse(failed.staticVerified);
            assertNull(failed.evidence);
        }
    }

    @Test public void repeatingAMissingSourceNeverEstablishesReplayEvidence() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path source=root.resolve("missing.sql"),sibling=root.resolve("ok.sql");
        write(sibling,SQL);
        MigrationRequest request=MigrationRequest.builder().sources(java.util.Arrays.asList(source,sibling))
                .from("sqlserver").to("postgresql").build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult analysis=session.convert(request);
            assertTrue(analysis.getPlan().stream().anyMatch(e->e.changes>0));
            Path saved=savePlan(analysis,root.resolve("run"));
            VerificationResult rejected=session.verify(new VerifyRequest(saved,request));
            assertEquals("PLAN_INPUT_UNAVAILABLE",rejected.reason);
            assertEquals("ERROR",rejected.verification);
            assertNull(rejected.evidence);
            assertEquals(0,rejected.compared);
            assertFalse(Files.exists(source));
        }
    }

    @Test public void unavailablePlanDoesNotClaimMismatchOrBorrowEvidence() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path source=root.resolve("sample.sql");
        write(source,SQL);
        try (JsmSession session=Jsm.open()) {
            VerificationResult result=session.verify(new VerifyRequest(root.resolve("missing.json"),migration(source)));
            assertEquals("ERROR",result.verification);
            assertEquals(5,result.exitCode());
            assertEquals(Integer.valueOf(1),result.unverifiedScopes.get("RUN.PLAN_INPUT_UNAVAILABLE"));
            assertEquals(0,result.compared);
            assertFalse(result.staticVerified);
            assertNull(result.evidence);
        }
    }

    @Test public void embeddedBatchCommandsKeepTheirDiagnosticOwner() throws Exception {
        Path directory=temporary.getRoot().toPath().toRealPath();
        Path source=directory.resolve("batch.qry");
        write(source,"BEGIN first\r\n"+SQL+"GO 2\r\n"+SQL+"END\r\nBEGIN second\r\n"+SQL+"END\r\n");
        MigrationRequest request=MigrationRequest.builder().from("sqlserver").to("postgresql")
                .sources(Arrays.asList(source)).format(SourceFormat.blocks("*.qry","BEGIN {id}","END")).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult live=session.convert(request);
            Path plan=savePlan(live,directory.resolve("batch-run"));
            VerificationResult result=session.verify(new VerifyRequest(plan,request));
            assertEquals(Integer.valueOf(1),result.unverifiedScopes.get("SCRIPT.CLIENT_CONTEXT_REQUIRED"));
            assertFalse(result.unverifiedScopes.containsKey("SQL.CLIENT_CONTEXT_REQUIRED"));
            assertTrue(result.unverifiedLocations.stream().anyMatch(location->location.scope.equals("SCRIPT") &&
                    location.queryId.startsWith("first") && location.line==3));
            assertEquals(3,live.sqlCoverage.identified);
            assertFalse(result.staticVerified);
        }
    }

    @Test public void verificationSeparatesScriptDiagnosticsAndCountsOnlyStatements() throws Exception {
        Path directory=temporary.getRoot().toPath().toRealPath();
        Path source=directory.resolve("batch.sql");
        write(source,SQL+"GO 2\r\n"+SQL);
        MigrationRequest request=migration(source);
        try (JsmSession session=Jsm.open()) {
            MigrationResult live=session.convert(request);
            Path plan=savePlan(live,directory.resolve("run"));
            VerificationResult result=session.verify(new VerifyRequest(plan,request));
            assertEquals(Integer.valueOf(1),result.unverifiedScopes.get("SCRIPT.CLIENT_CONTEXT_REQUIRED"));
            assertEquals(live.sqlCoverage.ready+live.sqlCoverage.unchanged,result.compared);
            assertFalse(result.staticVerified);
            write(source,SQL);
            VerificationResult changed=session.verify(new VerifyRequest(plan,request));
            assertEquals(Integer.valueOf(1),changed.unverifiedScopes.get("RUN.PLAN_REPLAY_MISMATCH"));
            assertEquals(0,changed.compared);
            write(source,SQL+"GO 2\r\n"+SQL+"GO 2\r\n"+SQL);
            VerificationResult expanded=session.verify(new VerifyRequest(plan,request));
            assertEquals("MISMATCH",expanded.verification);
            assertEquals(Integer.valueOf(1),expanded.unverifiedScopes.get("RUN.PLAN_REPLAY_MISMATCH"));
            assertEquals(Integer.valueOf(2),expanded.unverifiedScopes.get("SCRIPT.CLIENT_CONTEXT_REQUIRED"));
            assertEquals(2,expanded.unverifiedLocations.stream().filter(location->
                    location.scope.equals("SCRIPT") && location.code.equals("CLIENT_CONTEXT_REQUIRED") &&
                    location.line>0 && location.column>0 && !location.path.isEmpty()).count());
            assertEquals(0,expanded.omittedLocations);
            assertEquals("NOT_PERFORMED",expanded.staticInputs.get("databaseExecution"));
            assertNull(expanded.evidence);
            assertEquals(0,expanded.compared);
        }
    }

    @Test public void verificationEvidenceKeepsItsIdentityAcrossPlanFormatting() throws Exception {
        Path directory=temporary.getRoot().toPath().toRealPath();
        Path source=directory.resolve("test.sql");
        String unchanged="SELECT CAST(7 AS INT) AS result /* 한글 */\r\n";
        write(source,unchanged);
        Path plan=plan(source,directory.resolve("run"));
        MigrationRequest migration=migration(source);
        Path report=plan.getParent().resolve("verification-original.json");
        Path output=directory.resolve("export");
        Gson json=new Gson();
        try (JsmSession session=Jsm.open()) {
            VerifyRequest request=new VerifyRequest(plan,migration);
            VerificationResult original=session.verify(request);
            assertEquals("STATIC",original.scope);
            assertEquals("PASSED",original.verification);
            assertTrue(original.staticVerified);
            assertEquals(1,original.compared);
            assertTrue(original.unverifiedScopes.isEmpty());
            assertEquals(0,original.exitCode());
            assertNotNull(original.evidence);
            String planText=new String(Files.readAllBytes(plan),StandardCharsets.UTF_8);
            write(plan,new GsonBuilder().setPrettyPrinting().create().toJson(JsonParser.parseString(planText)));
            VerificationResult reformatted=session.verify(request);
            assertNotEquals(original.planHash,reformatted.planHash);
            assertEquals(original.evidence.planId,reformatted.evidence.planId);
            assertNotEquals(original.evidence.checksum,reformatted.evidence.checksum);

            for (String key:new String[]{"replayDifference","progressDiagnostics","staticInputs"}) {
                JsonObject conflicting=json.toJsonTree(original).getAsJsonObject();
                if (key.equals("replayDifference")) conflicting.addProperty(key,"REVERSE_DIRECTION");
                else if (key.equals("progressDiagnostics")) conflicting.getAsJsonArray(key).add("PROGRESS_DELIVERY_FAILED");
                else conflicting.add(key,new JsonObject());
                write(report,conflicting.toString());
                assertEquals(key,"VERIFICATION_EVIDENCE_INVALID",session.apply(new ApplyRequest(plan,migration,false,false,output)).code);
            }
            JsonObject altered=json.toJsonTree(original).getAsJsonObject();
            altered.getAsJsonObject("unverifiedScopes").addProperty("SQL.UNKNOWN",1);
            write(report,altered.toString());
            assertEquals("VERIFICATION_EVIDENCE_INVALID",session.apply(new ApplyRequest(plan,migration,false,false,output)).code);
            altered=json.toJsonTree(original).getAsJsonObject();
            altered.addProperty("fixtureHash",original.planHash);
            write(report,altered.toString());
            assertEquals("VERIFICATION_EVIDENCE_INVALID",session.apply(new ApplyRequest(plan,migration,false,false,output)).code);
            assertFalse(Files.exists(output));
            write(report,json.toJson(original));
            assertEquals("NO_CHANGES",session.apply(new ApplyRequest(plan,migration,false,false,output)).code);
            JsonObject oldMismatch=new JsonObject();
            oldMismatch.addProperty("planHash",reformatted.planHash);
            oldMismatch.addProperty("verification","PASSED");
            write(report,oldMismatch.toString());
            assertEquals("VERIFICATION_EVIDENCE_INVALID",session.apply(
                    new ApplyRequest(plan,migration,false,false,output)).code);
            JsonObject detached=json.toJsonTree(reformatted).getAsJsonObject();
            detached.remove("evidence");
            write(report,detached.toString());
            VerificationResult rejectedReplay=session.verify(request);
            assertEquals("VERIFICATION_EVIDENCE_INVALID",rejectedReplay.reason);
            assertEquals(0,rejectedReplay.compared);
            assertNull(rejectedReplay.evidence);
            assertEquals("VERIFICATION_EVIDENCE_INVALID",session.apply(
                    new ApplyRequest(plan,migration,false,false,output)).code);
            oldMismatch.addProperty("verification","UNKNOWN");
            write(report,oldMismatch.toString());
            assertEquals("VERIFICATION_EVIDENCE_INVALID",session.apply(
                    new ApplyRequest(plan,migration,false,false,output)).code);
            oldMismatch.addProperty("verification","MISMATCH");
            write(report,oldMismatch.toString());
            assertEquals(4,session.verify(request).exitCode());
            assertEquals("RESULT_VERIFICATION_MISMATCH",session.apply(
                    new ApplyRequest(plan,migration,false,false,output)).code);
            assertFalse(Files.exists(output));
            assertArrayEquals(unchanged.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
        }
    }

    @Test public void displacedLockStopsBeforeReplacement() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        try (DirectoryStream<Path> directory=Files.newDirectoryStream(root)) {
            assumeTrue(directory instanceof SecureDirectoryStream);
        }
        Path source=root.resolve("query.sql"),store=root.resolve(".jsm/write-coordination");
        write(source,SQL);
        Path planned=plan(source,root.resolve("run"));
        java.util.concurrent.atomic.AtomicBoolean changed=new java.util.concurrent.atomic.AtomicBoolean();
        MigrationRequest request=MigrationRequest.builder().source(source).from("sqlserver").to("postgresql")
                .cancelled(()->{
                    if (changed.get() || !Files.isDirectory(store)) return false;
                    try (DirectoryStream<Path> locks=Files.newDirectoryStream(store,"*.lock")) {
                        for (Path lock:locks) {
                            Files.move(lock,root.resolve("displaced-lock"));
                            Files.createFile(lock);
                            changed.set(true);
                            break;
                        }
                    } catch (IOException ex) { throw new java.io.UncheckedIOException(ex); }
                    return false;
                }).build();
        try (JsmSession session=Jsm.open()) {
            ApplyResult rejected=session.apply(new ApplyRequest(planned,request,false,false));
            assertTrue(changed.get());
            assertEquals("SOURCE_LOCKED",rejected.code);
            assertEquals(0,rejected.affectedFiles);
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
        }
    }

    @Test public void draftWithUnexpectedExtendedAttributeCannotReplaceSource() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        try (DirectoryStream<Path> directory=Files.newDirectoryStream(root)) {
            assumeTrue(directory instanceof SecureDirectoryStream);
        }
        Path source=root.resolve("query.sql"),store=root.resolve(".jsm/write-coordination");
        write(source,SQL);
        assumeTrue(Files.getFileStore(source).supportsFileAttributeView("user"));
        Path planned=plan(source,root.resolve("run"));
        java.util.concurrent.atomic.AtomicBoolean changed=new java.util.concurrent.atomic.AtomicBoolean();
        MigrationRequest request=MigrationRequest.builder().source(source).from("sqlserver").to("postgresql")
                .cancelled(()->{
                    if (changed.get() || !Files.isDirectory(store)) return false;
                    try (DirectoryStream<Path> drafts=Files.newDirectoryStream(store,".jsm-*.tmp")) {
                        for (Path draft:drafts) {
                            Files.setAttribute(draft,"user:jsm-test",new byte[]{42},LinkOption.NOFOLLOW_LINKS);
                            changed.set(true);
                            break;
                        }
                    } catch (IOException ex) { throw new java.io.UncheckedIOException(ex); }
                    return false;
                }).build();
        try (JsmSession session=Jsm.open()) {
            ApplyResult rejected=session.apply(new ApplyRequest(planned,request,false,false));
            assertTrue(changed.get());
            assertEquals("SOURCE_ATTRIBUTES_UNCONFIRMED",rejected.code);
            assertEquals(0,rejected.affectedFiles);
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
        }
    }

    @Test public void substitutedDraftCannotReplaceSourceOrBeDeletedByCleanup() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        try (DirectoryStream<Path> directory=Files.newDirectoryStream(root)) {
            assumeTrue(directory instanceof SecureDirectoryStream);
        }
        Path source=root.resolve("query.sql"),store=root.resolve(".jsm/write-coordination");
        write(source,SQL);
        Path planned=plan(source,root.resolve("run"));
        java.util.concurrent.atomic.AtomicReference<Path> external=new java.util.concurrent.atomic.AtomicReference<>();
        MigrationRequest request=MigrationRequest.builder().source(source).from("sqlserver").to("postgresql")
                .cancelled(()->{
                    if (external.get()!=null || !Files.isDirectory(store)) return false;
                    try (DirectoryStream<Path> drafts=Files.newDirectoryStream(store,".jsm-*.tmp")) {
                        for (Path draft:drafts) {
                            Files.move(draft,root.resolve("displaced"));
                            Files.write(draft,new byte[]{42},StandardOpenOption.CREATE_NEW);
                            external.set(draft);
                            break;
                        }
                    } catch (IOException ex) { throw new java.io.UncheckedIOException(ex); }
                    return false;
                }).build();
        try (JsmSession session=Jsm.open()) {
            ApplyResult rejected=session.apply(new ApplyRequest(planned,request,false,false));
            assertEquals("STAGED_SOURCE_CHANGED",rejected.code);
            assertEquals(0,rejected.affectedFiles);
            assertNotNull(external.get());
            assertArrayEquals(new byte[]{42},Files.readAllBytes(external.get()));
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
        }
    }

    @Test public void inPlaceEditWithRestoredTimestampSurvivesPublication() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        try (DirectoryStream<Path> entries=Files.newDirectoryStream(root)) {
            assumeTrue(entries instanceof SecureDirectoryStream);
        }
        Path source=root.resolve("query.sql"),store=root.resolve(".jsm/write-coordination");
        write(source,SQL);
        Path planned=plan(source,root.resolve("run"));
        byte[] external=Files.readAllBytes(source);
        external[0]^=1;
        java.nio.file.attribute.FileTime timestamp=Files.getLastModifiedTime(source);
        java.util.concurrent.atomic.AtomicBoolean changed=new java.util.concurrent.atomic.AtomicBoolean();
        MigrationRequest request=MigrationRequest.builder().source(source).from("sqlserver").to("postgresql")
                .cancelled(()->{
                    if (changed.get() || !Files.isDirectory(store)) return false;
                    try (DirectoryStream<Path> drafts=Files.newDirectoryStream(store,".jsm-*.tmp")) {
                        for (Path draft:drafts) {
                            if (Files.size(draft)==0) continue;
                            Files.write(source,external,StandardOpenOption.WRITE);
                            Files.setLastModifiedTime(source,timestamp);
                            changed.set(true);
                            break;
                        }
                    } catch (IOException ex) { throw new java.io.UncheckedIOException(ex); }
                    return false;
                }).build();
        try (JsmSession session=Jsm.open()) {
            ApplyResult rejected=session.apply(new ApplyRequest(planned,request,false,false));
            assertTrue(changed.get());
            assertEquals("SOURCE_OR_BACKUP_HASH_MISMATCH",rejected.code);
            assertEquals(0,rejected.affectedFiles);
            assertArrayEquals(external,Files.readAllBytes(source));
        }
    }

    @Test public void cancellationBeforeJournalCreationDiscardsOwnedBackups() throws Exception {
        for (String artifact:Arrays.asList("00000000.before","00000000.after","journal.json"))
            cancelDraftAt(artifact);
    }

    private void cancelDraftAt(String artifact) throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        try (DirectoryStream<Path> directory=Files.newDirectoryStream(root)) {
            assumeTrue(directory instanceof SecureDirectoryStream);
        }
        Path source=root.resolve("query.sql");
        write(source,SQL);
        Path planned=plan(source,root.resolve("run-"+artifact));
        java.util.concurrent.atomic.AtomicBoolean cancelled=new java.util.concurrent.atomic.AtomicBoolean();
        MigrationRequest request=MigrationRequest.builder().source(source).from("sqlserver").to("postgresql")
                .cancelled(()->{
                    if (cancelled.get()) return true;
                    try (DirectoryStream<Path> jobs=Files.newDirectoryStream(planned.getParent(),"write-*")) {
                        for (Path job:jobs)
                            if (Files.exists(job.resolve(artifact))) cancelled.set(true);
                    } catch (IOException ex) { throw new java.io.UncheckedIOException(ex); }
                    return cancelled.get();
                }).build();
        try (JsmSession session=Jsm.open()) {
            ApplyResult result=session.apply(new ApplyRequest(planned,request,false,false));
            assertTrue(cancelled.get());
            assertEquals(0,result.affectedFiles);
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
        }
        try (DirectoryStream<Path> jobs=Files.newDirectoryStream(planned.getParent(),"write-*")) {
            assertFalse(jobs.iterator().hasNext());
        }
    }

    @Test public void backupChangedDuringStagingStopsBeforeSourceMove() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        try (DirectoryStream<Path> directory=Files.newDirectoryStream(root)) {
            assumeTrue(directory instanceof SecureDirectoryStream);
        }
        Path source=root.resolve("query.sql"),store=root.resolve(".jsm/write-coordination");
        write(source,SQL);
        Path planned=plan(source,root.resolve("run"));
        java.util.concurrent.atomic.AtomicBoolean changed=new java.util.concurrent.atomic.AtomicBoolean();
        MigrationRequest request=MigrationRequest.builder().source(source).from("sqlserver").to("postgresql")
                .cancelled(()->{
                    if (changed.get() || !Files.isDirectory(store)) return false;
                    try (DirectoryStream<Path> drafts=Files.newDirectoryStream(store,".jsm-*.tmp")) {
                        if (!drafts.iterator().hasNext()) return false;
                        try (DirectoryStream<Path> jobs=Files.newDirectoryStream(planned.getParent(),"write-*")) {
                            for (Path job:jobs) {
                                Files.write(job.resolve("00000000.before"),new byte[]{42},StandardOpenOption.WRITE);
                                changed.set(true);
                            }
                        }
                    } catch (IOException ex) { throw new java.io.UncheckedIOException(ex); }
                    return false;
                }).build();
        try (JsmSession session=Jsm.open()) {
            ApplyResult result=session.apply(new ApplyRequest(planned,request,false,false));
            assertTrue(changed.get());
            assertEquals("SOURCE_OR_BACKUP_HASH_MISMATCH",result.code);
            assertEquals(0,result.affectedFiles);
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
        }
    }

    @Test public void rollbackLeavesExternallyInstalledCandidateAlone() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        try (DirectoryStream<Path> entries=Files.newDirectoryStream(root)) {
            assumeTrue(entries instanceof SecureDirectoryStream);
        }
        Path work=Files.createDirectory(root.resolve("input"));
        Path first=work.resolve("a.sql"),second=work.resolve("b.sql");
        write(first,SQL);
        write(second,SQL);
        Path planned=plan(work,root.resolve("run"));
        byte[] candidate=SQL.replace("[Value]","\"Value\"").getBytes(StandardCharsets.UTF_8);
        java.util.concurrent.atomic.AtomicReference<Path> external=new java.util.concurrent.atomic.AtomicReference<>();
        MigrationRequest migration=MigrationRequest.builder().source(work).from("sqlserver").to("postgresql")
                .cancelled(()->{
                    if (external.get()!=null) return false;
                    try {
                        boolean a=java.util.Arrays.equals(candidate,Files.readAllBytes(first));
                        boolean b=java.util.Arrays.equals(candidate,Files.readAllBytes(second));
                        if (a==b) return false;
                        Path other=a?second:first;
                        Files.write(other,candidate);
                        external.set(other);
                        throw new IllegalStateException("private callback");
                    } catch (IOException ex) { throw new java.io.UncheckedIOException(ex); }
                }).build();
        try (JsmSession session=Jsm.open()) {
            ApplyResult result=session.apply(new ApplyRequest(planned,migration,false,false));
            assertEquals("ROLLED_BACK",result.status);
            assertEquals("CANCELLATION_SIGNAL_FAILED",result.code);
            assertNotNull(external.get());
            assertArrayEquals(candidate,Files.readAllBytes(external.get()));
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),
                    Files.readAllBytes(first.equals(external.get())?second:first));
        }
    }

    @Test public void lateReplayMarkerVetoesTheMoveAfterBackup() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        try (DirectoryStream<Path> stream=Files.newDirectoryStream(root)) {
            assumeTrue(stream instanceof SecureDirectoryStream);
        }
        Path source=root.resolve("query.sql");
        write(source,SQL);
        Path planned=plan(source,root.resolve("run"));
        Path store=root.resolve(".jsm/write-coordination");
        String hash=FileInput.hash(Files.readAllBytes(source));
        String key=source.toString()+'\0'+"POSTGRESQL"+'\0'+hash;
        Path marker=store.resolve(FileInput.hash(key.getBytes(StandardCharsets.UTF_8))+".result");
        MigrationRequest request=MigrationRequest.builder().source(source).from("sqlserver").to("postgresql")
                .cancelled(()->{
                    if (!Files.isDirectory(store) || Files.exists(marker)) return false;
                    try (DirectoryStream<Path> pending=Files.newDirectoryStream(store,"*.pending")) {
                        if (pending.iterator().hasNext())
                            Files.write(marker,hash.getBytes(StandardCharsets.US_ASCII),StandardOpenOption.CREATE_NEW);
                    } catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
                    return false;
                }).build();
        try (JsmSession session=Jsm.open()) {
            ApplyResult result=session.apply(new ApplyRequest(planned,request,false,false));
            assertEquals("TARGET_RESULT_CONFLICT",result.code);
            assertEquals(0,result.affectedFiles);
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
            assertTrue(Files.isRegularFile(marker));
        }
    }

    @Test public void journalRecoversOnlyWhatTheTransactionWrote() throws Exception {
        Path directory=temporary.getRoot().toPath().toRealPath();
        try (DirectoryStream<Path> stream=Files.newDirectoryStream(directory)) {
            assumeTrue(stream instanceof SecureDirectoryStream);
        }
        Path source=directory.resolve("test.sql");
        write(source,SQL);
        // Exercise the filesystem's finest writable timestamp. On Linux
        // this also catches a microsecond-only secure-directory restore.
        Files.setLastModifiedTime(source,FileTime.from(java.time.Instant.ofEpochSecond(1700000000L,123456789)));
        FileTime before=Files.getLastModifiedTime(source);
        Path planned=plan(source,directory.resolve("run"));
        MigrationRequest migration=migration(source);
        try (JsmSession session=Jsm.open()) {
            ApplyResult changed=session.apply(new ApplyRequest(planned,migration,false,false));
            assertEquals(changed.code,"APPLIED",changed.status);
            assertArrayEquals(SQL.replace("[Value]","\"Value\"").getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
            Path journal=Paths.get(changed.journal);
            assertTrue(Files.isRegularFile(journal));
            RecoverRequest recover=new RecoverRequest(journal,migration);
            Path state=journal.resolveSibling("state");
            for (String part:new String[]{"journal.json","state","00000000.before","00000000.after"})
                assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
                        Files.getPosixFilePermissions(journal.resolveSibling(part)));
            byte[] committed=Files.readAllBytes(state);
            Files.write(state,"PREPARED:0".getBytes(StandardCharsets.US_ASCII));
            assertEquals("RECOVERY_REQUIRED",session.recover(recover).status);
            assertArrayEquals(SQL.replace("[Value]","\"Value\"").getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
            Files.write(state,committed);
            write(source,SQL+"-- changed subsequently\r\n");
            assertEquals(6,session.recover(recover).exitCode());
            assertTrue(new String(Files.readAllBytes(source),StandardCharsets.UTF_8).contains("changed subsequently"));
            write(source,SQL.replace("[Value]","\"Value\""));
            java.util.Set<java.nio.file.attribute.PosixFilePermission> original=Files.getPosixFilePermissions(source);
            java.util.Set<java.nio.file.attribute.PosixFilePermission> modified=new java.util.HashSet<>(original);
            java.nio.file.attribute.PosixFilePermission execute=java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE;
            if (!modified.add(execute)) modified.remove(execute);
            Files.setPosixFilePermissions(source,modified);
            assertEquals("RECOVERY_REQUIRED",session.recover(recover).status);
            assertEquals(modified,Files.getPosixFilePermissions(source));
            Files.setPosixFilePermissions(source,original);
            Path store=directory.resolve(".jsm/write-coordination");
            java.util.function.BooleanSupplier armed=()->{
                try (DirectoryStream<Path> markers=Files.newDirectoryStream(store,"*.pending")) {
                    return markers.iterator().hasNext();
                } catch (IOException ex) { throw new java.io.UncheckedIOException(ex); }
            };
            assertFalse(armed.getAsBoolean());
            MigrationRequest interrupt=MigrationRequest.builder().source(source).from("sqlserver").to("postgresql")
                    .cancelled(armed).build();
            ApplyResult suspended=session.recover(new RecoverRequest(journal,interrupt));
            assertEquals("RECOVERY_REQUIRED",suspended.status);
            assertEquals("RECOVERY_CANCELLED",suspended.code);
            assertTrue(suspended.fileOutcomes.containsValue("CHECK_JOURNAL"));
            MigrationRequest earlyStop=MigrationRequest.builder().source(source).from("sqlserver").to("postgresql")
                    .cancelled(()->true).build();
            ApplyResult stopped=session.recover(new RecoverRequest(journal,earlyStop));
            assertEquals("RECOVERY_REQUIRED",stopped.status);
            assertEquals("RECOVERY_CANCELLED",stopped.code);
            assertEquals(changed.journal,stopped.journal);
            assertEquals(0,stopped.affectedFiles);
            assertEquals(6,stopped.exitCode());
            MigrationRequest brokenSignal=MigrationRequest.builder().source(source).from("sqlserver").to("postgresql")
                    .cancelled(()->{ throw new IllegalStateException("private signal"); }).build();
            ApplyResult failed=session.recover(new RecoverRequest(journal,brokenSignal));
            assertEquals("RECOVERY_REQUIRED",failed.status);
            assertEquals("CANCELLATION_SIGNAL_FAILED",failed.code);
            assertEquals(changed.journal,failed.journal);
            assertEquals(0,failed.affectedFiles);
            assertEquals(0,suspended.affectedFiles);
            assertTrue(armed.getAsBoolean());
            assertArrayEquals(SQL.replace("[Value]","\"Value\"").getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
            // Tampering during the final cancellation poll must not disarm the journal.
            MigrationRequest damaged=MigrationRequest.builder().source(source).from("sqlserver").to("postgresql")
                    .cancelled(()->{
                        try {
                            if (java.util.Arrays.equals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source)))
                                Files.write(state,"PREPARED:0".getBytes(StandardCharsets.US_ASCII));
                        } catch (IOException ex) { throw new java.io.UncheckedIOException(ex); }
                        return false;
                    }).build();
            ApplyResult conflicted=session.recover(new RecoverRequest(journal,damaged));
            assertEquals("RECOVERY_REQUIRED",conflicted.status);
            assertTrue(armed.getAsBoolean());
            assertArrayEquals("PREPARED:0".getBytes(StandardCharsets.US_ASCII),Files.readAllBytes(state));
            Files.write(state,"COMMITTED".getBytes(StandardCharsets.US_ASCII));
            // The interrupted restore already wrote the original bytes. A
            // later modification of their timestamp must remain untouched.
            Files.setLastModifiedTime(source,FileTime.fromMillis(before.toMillis()+60000));
            FileTime later=Files.getLastModifiedTime(source);
            ApplyResult attributesChanged=session.recover(recover);
            assertEquals("RECOVERY_REQUIRED",attributesChanged.status);
            assertEquals("SOURCE_ATTRIBUTES_CHANGED",attributesChanged.code);
            assertEquals(6,attributesChanged.exitCode());
            assertEquals(later,Files.getLastModifiedTime(source));
            assertArrayEquals(committed,Files.readAllBytes(state));
            Files.setLastModifiedTime(source,before);
            ApplyResult recovered=session.recover(recover);
            assertEquals("RECOVERED",recovered.status);
            assertEquals(changed.fileOutcomes.keySet(),recovered.fileOutcomes.keySet());
            assertTrue(recovered.fileOutcomes.containsValue("ORIGINAL_VERIFIED"));
            assertFalse(armed.getAsBoolean());
            assertEquals(original,Files.getPosixFilePermissions(source));
            assertEquals(before,Files.getLastModifiedTime(source));
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
            assertEquals("SKIPPED",session.recover(recover).status);
        }
    }

    @Test public void multiRootPartialExportIsolatesTransitiveIncludesAndRetainsPhysicalBytes() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path owner=Files.createDirectory(root.resolve("common")).resolve("same.xml");
        Path caller=Files.createDirectory(root.resolve("한글 caller")).resolve("same.xml");
        String common="<mapper namespace='shared'><sql id='value'>CAST(7 AS INT)</sql></mapper>";
        String mapper="\ufeff<mapper namespace='app'>\r\n"+
                "  <sql id='nested'><include refid='shared.value'/></sql>\r\n"+
                "  <select id='related'>SELECT <include refid='nested'/> AS [Keep]</select>\r\n"+
                "  <select id='broken'>SELECT missing_function(<include refid='shared.value'/>) AS [Bad]</select>\r\n"+
                "  <select id='safe'>SELECT /* 업무 */ CAST(8 AS INT) AS [Independent]</select>\r\n</mapper>";
        write(owner,common);
        write(caller,mapper);
        FileTime original=Files.getLastModifiedTime(owner);
        MigrationRequest req=MigrationRequest.builder().sources(Arrays.asList(owner,caller.getParent(),caller))
                .from("sqlserver").to("postgresql").build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult live=session.prepareApply(req);
            assertEquals(3,live.exitCode());
            Path saved=savePlan(live,root.resolve("run")),output=root.resolve("copy");
            ApplyResult blocked=session.apply(new ApplyRequest(saved,req,false,false,output),live);
            assertEquals("APPLY_REVIEW_REQUIRED",blocked.code);
            assertTrue(Files.notExists(output));
            ApplyResult partial=session.apply(new ApplyRequest(saved,req,true,false,output),live);
            assertEquals(partial.code,"PARTIAL",partial.status);
            assertEquals(1,partial.affectedFiles);
            assertEquals(Integer.valueOf(1),partial.outcomeCounts.statements.get("EXPORTED"));
            assertTrue(partial.statementOutcomes.stream().anyMatch(e->e.queryId.endsWith("related") && e.status.equals("HELD")));
            String key=partial.fileOutcomes.entrySet().stream().filter(e->e.getValue().equals("EXPORTED"))
                    .findFirst().get().getKey();
            assertArrayEquals(mapper.replace("[Independent]","\"Independent\"").getBytes(StandardCharsets.UTF_8),
                    Files.readAllBytes(output.resolve(key)));
            assertArrayEquals(common.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(owner));
            assertEquals(original,Files.getLastModifiedTime(owner));
            assertArrayEquals(mapper.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(caller));
        }
    }

    @Test public void partialPublicationKeepsPerStatementOutcomesAndBinaryExclusions() throws Exception {
        Path base=temporary.getRoot().toPath().toRealPath(),work=Files.createDirectory(base.resolve("work"));
        String mapper="<mapper namespace='demo'><select id='broken'>SELECT missing_function(1) AS [Bad]</select>"+
                "<select id='safe'>SELECT CAST(8 AS INT) AS [Independent]</select></mapper>";
        Path source=work.resolve("query.xml");
        write(source,mapper);
        Files.write(work.resolve("asset.xyz"),new byte[]{0,1,2,0,4,5});
        try (JsmSession session=Jsm.open()) {
            MigrationRequest req=migration(work);
            MigrationResult result=session.convert(req);
            assertEquals(3,result.exitCode());
            Path saved=savePlan(result,base.resolve("run"));
            Path output=base.resolve("copy");
            ApplyResult applied=session.apply(new ApplyRequest(saved,req,true,false,output));
            assertEquals(applied.code,"PARTIAL",applied.status);
            assertEquals("EXPORTED",applied.fileOutcomes.get("query.xml"));
            assertEquals("EXCLUDED_BINARY",applied.fileOutcomes.get("asset.xyz"));
            assertTrue(Files.notExists(output.resolve("asset.xyz")));
            assertEquals(2,applied.statementOutcomes.size());
            assertEquals(Integer.valueOf(1),applied.outcomeCounts.files.get("EXCLUDED_BINARY"));
            assertEquals(Integer.valueOf(1),applied.outcomeCounts.statements.get("HELD"));
            assertEquals(Integer.valueOf(1),applied.outcomeCounts.statements.get("EXPORTED"));
            assertFalse(applied.outcomeCounts.files.containsKey("HELD"));
            assertThrows(UnsupportedOperationException.class,()->applied.outcomeCounts.statements.clear());
            for (ApplyResult.StatementOutcome item:applied.statementOutcomes) {
                assertEquals("query.xml",item.path);
                assertEquals(item.queryId.endsWith("safe")?"EXPORTED":"HELD",item.status);
            }
            assertThrows(UnsupportedOperationException.class,()->applied.statementOutcomes.clear());
            assertArrayEquals(mapper.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
            assertArrayEquals(mapper.replace("[Independent]","\"Independent\"").getBytes(StandardCharsets.UTF_8),
                    Files.readAllBytes(output.resolve("query.xml")));
        }
    }

    @Test public void exportCopiesOnlyTheVerifiedCandidateAndProtectsTheDestination() throws Exception {
        Path directory=temporary.getRoot().toPath().toRealPath();
        Path source=directory.resolve("test.sql");
        write(source,SQL);
        FileTime original=Files.getLastModifiedTime(source);
        Path saved=plan(source,directory.resolve("run"));
        Path output=directory.resolve("export");
        try (JsmSession session=Jsm.open()) {
            ApplyRequest request=new ApplyRequest(saved,migration(source),false,false,output);
            ApplyResult exported=session.apply(request);
            assertEquals(exported.code,0,exported.exitCode());
            assertEquals("PATCHES_EXPORTED",exported.code);
            assertEquals(java.util.Collections.singletonMap("test.sql","EXPORTED"),exported.fileOutcomes);
            assertThrows(UnsupportedOperationException.class,()->exported.fileOutcomes.clear());
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
            assertEquals(original,Files.getLastModifiedTime(source));
            assertArrayEquals(SQL.replace("[Value]","\"Value\"").getBytes(StandardCharsets.UTF_8),
                    Files.readAllBytes(output.resolve("test.sql")));
            if (Files.getFileStore(output).supportsFileAttributeView("posix")) {
                assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
                        Files.getPosixFilePermissions(output.resolve("test.sql")));
            }
            ApplyResult blocked=session.apply(request);
            assertEquals("EXPORT_OUTPUT_CONFLICT",blocked.code);
            assertEquals("NOT_APPLIED",blocked.fileOutcomes.get("test.sql"));
            assertEquals("NOT_APPLIED",blocked.statementOutcomes.get(0).status);
        }
    }

    @Test public void interruptedExportRemovesOwnedDraftAndKeepsOriginal() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path source=root.resolve("file.sql"),output=root.resolve("copy");
        write(source,SQL);
        java.util.concurrent.atomic.AtomicBoolean interrupted=new java.util.concurrent.atomic.AtomicBoolean();
        MigrationRequest request=MigrationRequest.builder().source(source).from("sqlserver").to("postgresql")
                .cancelled(()->{
                    try (DirectoryStream<Path> drafts=Files.newDirectoryStream(root,".jsm-export-*")) {
                        for (Path draft:drafts) if (Files.isRegularFile(draft.resolve("file.sql"))) {
                            interrupted.set(true);
                            Thread.currentThread().interrupt();
                            return true;
                        }
                    } catch (IOException ex) { throw new java.io.UncheckedIOException(ex); }
                    return false;
                }).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.prepareApply(request);
            Path saved=plan(result,root.resolve("run"));
            try {
                ApplyResult cancelled=session.apply(new ApplyRequest(saved,request,false,false,output),result);
                assertEquals("CANCELLED",cancelled.code);
            } catch (java.io.InterruptedIOException cancelled) {
                assertEquals("CANCELLED",cancelled.getMessage());
            } finally {
                assertTrue(Thread.interrupted());
            }
            assertTrue(interrupted.get());
            assertFalse(Files.exists(output));
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
            try (DirectoryStream<Path> drafts=Files.newDirectoryStream(root,".jsm-export-*")) {
                assertFalse(drafts.iterator().hasNext());
            }
        }
    }

    @Test public void exportIsolatesEqualRelativePathsAndRejectsForeignEntries() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path left=Files.createDirectory(root.resolve("left")),right=Files.createDirectory(root.resolve("right"));
        write(left.resolve("same.sql"),SQL);
        write(right.resolve("same.sql"),"  "+SQL);
        Path output=root.resolve("out-copy");
        java.util.concurrent.atomic.AtomicReference<Path> foreign=new java.util.concurrent.atomic.AtomicReference<>();
        MigrationRequest.Builder builder=MigrationRequest.builder().sources(java.util.Arrays.asList(right,left))
                .from("sqlserver").to("postgresql");
        MigrationRequest ordinary=builder.build();
        MigrationRequest intercepted=builder.cancelled(()->{
            if (foreign.get()!=null) return false;
            try (DirectoryStream<Path> drafts=Files.newDirectoryStream(root,".jsm-export-*")) {
                for (Path draft:drafts) {
                    Path extra=draft.resolve("external.sql");
                    Files.write(extra,new byte[]{42},StandardOpenOption.CREATE_NEW);
                    foreign.set(extra);
                }
            } catch (IOException issue) { throw new java.io.UncheckedIOException(issue); }
            return false;
        }).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.prepareApply(intercepted);
            Path saved=plan(result,root.resolve("run"));
            ApplyResult rejected=session.apply(new ApplyRequest(saved,intercepted,false,false,output),result);
            assertEquals("EXPORT_PATH_COLLISION",rejected.code);
            assertFalse(Files.exists(output));
            assertNotNull(foreign.get());
            assertArrayEquals(new byte[]{42},Files.readAllBytes(foreign.get()));
            ApplyResult published=session.apply(new ApplyRequest(saved,ordinary,false,false,output));
            assertEquals(published.code,2,published.affectedFiles);
            String candidate=SQL.replace("[Value]","\"Value\"");
            assertArrayEquals(candidate.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(output.resolve("work-1/same.sql")));
            assertArrayEquals(("  "+candidate).getBytes(StandardCharsets.UTF_8),Files.readAllBytes(output.resolve("work-2/same.sql")));
        }
    }

    @Test public void publicationRejectsEqualSizeDraftEditedDuringReplay() throws Exception {
        rejectReplayEdit(false);
    }

    @Test public void publicationRejectsEqualSizeSourceEditedDuringReplay() throws Exception {
        rejectReplayEdit(true);
    }

    private void rejectReplayEdit(boolean editSource) throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path source=root.resolve("sample.sql"),output=root.resolve("copies");
        write(source,SQL);
        java.util.concurrent.atomic.AtomicBoolean changed=new java.util.concurrent.atomic.AtomicBoolean();
        MigrationRequest request=MigrationRequest.builder().source(source).from("sqlserver").to("postgresql")
                .cancelled(()->{
                    if (changed.get()) return false;
                    try (DirectoryStream<Path> drafts=Files.newDirectoryStream(root,".jsm-export-*")) {
                        for (Path draft:drafts) {
                            Path file=draft.resolve("sample.sql");
                            if (!Files.isRegularFile(file)) continue;
                            // Synchronize with final replay, after staging has finished.
                            boolean replay=false;
                            for (StackTraceElement frame:Thread.currentThread().getStackTrace())
                                if (frame.getClassName().endsWith("PlanVerifier$Guard")) replay=true;
                            if (!replay) continue;
                            if (editSource) file=source;
                            java.nio.file.attribute.FileTime stamp=Files.getLastModifiedTime(file);
                            byte[] bytes=Files.readAllBytes(file);
                            bytes[0]^=1;
                            Files.write(file,bytes,StandardOpenOption.WRITE);
                            Files.setLastModifiedTime(file,stamp);
                            changed.set(true);
                            break;
                        }
                    } catch (IOException ex) { throw new java.io.UncheckedIOException(ex); }
                    return false;
                }).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.prepareApply(request);
            Path saved=plan(result,root.resolve("run"));
            ApplyResult rejected=session.apply(new ApplyRequest(saved,request,false,false,output),result);
            assertTrue(changed.get());
            assertEquals(editSource?"SOURCE_CHANGED":"EXPORT_CONTENT_CHANGED",rejected.code);
            assertFalse(Files.exists(output));
            byte[] expected=SQL.getBytes(StandardCharsets.UTF_8);
            if (editSource) expected[0]^=1;
            assertArrayEquals(expected,Files.readAllBytes(source));
        }
    }

    @Test public void previewRejectsStaleEvidenceBeforeAndDuringOutput() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path source=root.resolve("query.sql"),ddl=root.resolve("schema.sql"),ref=root.resolve("ref.sql");
        write(source,SQL);
        String schema="CREATE TABLE amounts (id INT NOT NULL);";
        write(ddl,schema);
        write(ref,"SELECT 1 AS x;");
        MigrationRequest request=MigrationRequest.builder().source(source).from("sqlserver").to("postgresql")
                .sourceSchema(ddl).referenceRoots(java.util.Collections.singletonList(ref)).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.prepareApply(request);
            java.io.StringWriter captured=new java.io.StringWriter();
            write(ddl,schema.replace("INT","BIGINT"));
            assertEquals("SCHEMA_CHANGED",assertThrows(IOException.class,()->result.writePreview(captured)).getMessage());
            assertEquals("",captured.toString());
            write(ddl,schema);
            // Restoring bytes does not restore the identity and modification
            // evidence. Capture a fresh baseline for the mid-write mutation.
            MigrationResult restored=session.prepareApply(request);
            java.io.Writer changing=new java.io.Writer() {
                boolean changed;
                @Override public void write(char[] data,int offset,int length) throws IOException {
                    if (!changed) {
                        changed=true;
                        Files.write(ref,"SELECT 2 AS x;".getBytes(StandardCharsets.UTF_8));
                    }
                }
                @Override public void flush() {}
                @Override public void close() {}
            };
            assertEquals("SOURCE_CHANGED",assertThrows(IOException.class,()->restored.writePreview(changing)).getMessage());
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
        }
    }

    @Test public void exportRechecksSchemaAfterStagingBeforePublication() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path source=root.resolve("sample.sql"),ddl=root.resolve("schema.sql"),output=root.resolve("copies");
        write(source,SQL);
        write(ddl,"CREATE TABLE amounts (id INT NOT NULL);");
        java.util.concurrent.atomic.AtomicBoolean changed=new java.util.concurrent.atomic.AtomicBoolean();
        MigrationRequest request=MigrationRequest.builder().source(source).from("sqlserver").to("postgresql")
                .sourceSchema(ddl).cancelled(()->{
                    // Use the synchronous checkpoint after staging. Progress delivery is asynchronous.
                    if (changed.get()) return false;
                    try (DirectoryStream<Path> drafts=Files.newDirectoryStream(root,".jsm-export-*")) {
                        for (Path draft:drafts) if (Files.isRegularFile(draft.resolve("sample.sql")) &&
                                changed.compareAndSet(false,true)) write(ddl,"CREATE TABLE amounts (id BIGINT NOT NULL);");
                    } catch (IOException problem) { throw new java.io.UncheckedIOException(problem); }
                    return false;
                }).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.prepareApply(request);
            Path saved=plan(result,root.resolve("run"));
            ApplyResult rejected=session.apply(new ApplyRequest(saved,request,false,false,output),result);
            assertTrue(changed.get());
            assertEquals("SCHEMA_CHANGED",rejected.code);
            assertFalse(Files.exists(output));
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
        }
    }

    @Test public void exportKeepsWrapperAndTokenReplacementAtOneByteBoundary() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path source=root.resolve("sample.sql"),output=root.resolve("copy");
        String input="\ufeff-- 업무\r\nSELECT CAST(pg_catalog.repeat('0', 2) || 'a' || 'b' AS VARCHAR(4)) AS x;\r\n";
        String expected="\ufeff-- 업무\r\nSELECT CAST(CONCAT(CONCAT(REPEAT('0', 2) , 'a') , 'b') AS CHAR(4)) AS x;\r\n";
        write(source,input);
        MigrationRequest request=MigrationRequest.builder().source(source).from("postgresql").fromVersion("16")
                .to("mysql").toVersion("8.0").build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.prepareApply(request);
            assertEquals(0,result.exitCode());
            Path saved=savePlan(result,root.resolve("run"),"postgresql","mysql");
            ApplyResult applied=session.apply(new ApplyRequest(saved,request,false,false,output),result);
            assertEquals(applied.code,0,applied.exitCode());
            assertArrayEquals(input.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
            assertArrayEquals(expected.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(output.resolve("sample.sql")));
        }
    }

    @Test public void schemaEvidenceCannotBeItsOwnInPlaceReplacement() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path source=root.resolve("schema.sql");
        String ddl="CREATE TABLE [App].[Ledger] ([Amount] INT NOT NULL, PRIMARY KEY ([Amount]))";
        write(source,ddl);
        MigrationRequest migration=MigrationRequest.builder().source(source).from("sqlserver").to("postgresql")
                .sourceSchema(source).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult result=session.prepareApply(migration);
            assertTrue(result.getPlan().stream().anyMatch(e->e.changes>0));
            Path saved=plan(result,root.resolve("run"));
            ApplyResult blocked=session.apply(new ApplyRequest(saved,migration,true,false),result);
            assertEquals("SCHEMA_WRITE_CONFLICT",blocked.code);
            assertArrayEquals(ddl.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
            try (DirectoryStream<Path> stores=Files.newDirectoryStream(saved.getParent(),"write-*")) {
                assertFalse(stores.iterator().hasNext());
            }
        }
    }

    @Test public void failedCommonSchemaDoesNotAuthorizePartialExport() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path source=root.resolve("test.sql"), output=root.resolve("export");
        write(source,SQL);
        MigrationRequest migration=MigrationRequest.builder().source(source).from("sqlserver").to("postgresql")
                .targetSchema(root.resolve("missing.json")).build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult prepared=session.prepareApply(migration);
            assertTrue(prepared.getPlan().stream().anyMatch(e->e.changes>0));
            assertTrue(prepared.getDiagnostics().stream().anyMatch(d->"SCHEMA_READ_FAILED".equals(d.code)));
            Path saved=savePlan(prepared,root.resolve("run"));
            assertEquals(5,prepared.exitCode());
            assertEquals("SOURCE_ANALYSIS_INCOMPLETE",
                    session.apply(new ApplyRequest(saved,migration,true,false,output),prepared).code);
            assertFalse(Files.exists(output));
            assertArrayEquals(SQL.getBytes(StandardCharsets.UTF_8),Files.readAllBytes(source));
        }
    }

    @Test public void apiPlansReplayWithoutCliOrLivePayload() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path first=Files.createDirectory(root.resolve("first")).resolve("same.sql");
        Path second=Files.createDirectory(root.resolve("second")).resolve("same.sql");
        write(first,SQL); write(second,SQL);
        MigrationRequest req=MigrationRequest.builder().sources(Arrays.asList(first,second))
                .from("sqlserver").to("postgresql").build();
        MigrationResult result;
        try (JsmSession session=Jsm.open()) {
            result=session.convert(req);
            MigrationResult analysis=session.analyze(req);
            assertThrows(IllegalStateException.class,()->analysis.writePlan(new java.io.ByteArrayOutputStream()));
        }
        assertThrows(IOException.class,()->result.writePlan(new java.io.OutputStream() {
            @Override public void write(int value) throws IOException { throw new IOException("FULL"); }
            @Override public void close() { fail("stream belongs to the caller"); }
        }));
        Path saved=Files.createDirectory(root.resolve("run")).resolve("plan.json");
        try (java.io.OutputStream output=Files.newOutputStream(saved,StandardOpenOption.CREATE_NEW)) {
            result.writePlan(output);
            output.write(10);
        }
        try (JsmSession replay=Jsm.open()) {
            String original=new String(Files.readAllBytes(saved),StandardCharsets.UTF_8);
            for (String absent:java.util.Arrays.asList("runId","roots","both","arrays")) {
                JsonObject changed=JsonParser.parseString(original).getAsJsonObject();
                if ("arrays".equals(absent)) {
                    for (String key:java.util.Arrays.asList("runId","sqlCoverage","statementFeatures","nativeChecks",
                            "diagnosticGroups","remediations","fileModules","sourceProfiles","statementSourceProfiles"))
                        changed.remove(key);
                } else if ("both".equals(absent)) {
                    changed.remove("runId");
                    changed.remove("statementFeatures");
                } else changed.remove(absent);
                Files.write(saved,changed.toString().getBytes(StandardCharsets.UTF_8));
                VerificationResult refused=replay.verify(new VerifyRequest(saved,req));
                assertFalse(refused.staticVerified);
                assertEquals("roots".equals(absent)?"ROOTS":"FORMAT",refused.replayDifference);
            }
            for (String field:java.util.Arrays.asList("statementFeatures","nativeChecks","diagnosticGroups","remediations")) {
                JsonObject altered=JsonParser.parseString(original).getAsJsonObject();
                assertNotNull(altered.remove(field));
                write(saved,altered.toString());
                VerificationResult rejected=replay.verify(new VerifyRequest(saved,req));
                assertFalse(rejected.staticVerified);
                assertEquals(field.equals("statementFeatures")?"ENTRIES":field.equals("nativeChecks")?"RULES":"DIAGNOSTICS",rejected.replayDifference);
            }
            write(saved,original);
            VerificationResult verified=replay.verify(new VerifyRequest(saved,req));
            assertTrue(verified.staticVerified);
            assertEquals("NONE",verified.replayDifference);
            Path evidence=saved.resolveSibling("verification-"+java.util.UUID.randomUUID()+".json");
            try (java.io.OutputStream output=Files.newOutputStream(evidence,StandardOpenOption.CREATE_NEW)) {
                verified.writeVerification(output);
            }
            ApplyResult exported=replay.apply(new ApplyRequest(saved,req,false,false,root.resolve("export")));
            assertEquals("PATCHES_EXPORTED",exported.code);
            assertEquals(2,exported.affectedFiles);
        }
    }

    @Test public void nestedReportPathDoesNotExemptSiblingsOrReclassifiedBinaryInputs() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path work=Files.createDirectory(root.resolve("work")),reports=work.resolve("reports");
        Path run=reports.resolve("nested/run"),binary=work.resolve("asset.bin");
        write(work.resolve("query.sql"),SQL);
        Files.write(binary,new byte[]{0,1,2,3});
        MigrationRequest request=MigrationRequest.builder().source(work).outputDirectory(run)
                .from("sqlserver").to("postgresql").build();
        try (JsmSession session=Jsm.open()) {
            MigrationResult prepared=session.prepareApply(request);
            assertEquals(run.toString(),prepared.reportFields(true).get("output"));
            MigrationRequest moved=MigrationRequest.builder().source(work).outputDirectory(reports.resolve("other"))
                    .from("sqlserver").to("postgresql").build();
            assertNotEquals(prepared.configurationHash,session.convert(moved).configurationHash);
            Files.createDirectories(run);
            Path saved=run.resolve("plan.json");
            try (java.io.OutputStream output=Files.newOutputStream(saved,StandardOpenOption.CREATE_NEW)) {
                prepared.writePlan(output);
            }
            assertEquals("PATCHES_EXPORTED",session.apply(new ApplyRequest(saved,request,false,false,root.resolve("out")),prepared).code);
            Path sibling=reports.resolve("new.sql");
            write(sibling,SQL);
            ApplyRequest retry=new ApplyRequest(saved,request,false,false,root.resolve("retry"));
            assertEquals("SOURCE_CHANGED",session.apply(retry,prepared).code);
            Files.delete(sibling);
            write(binary,SQL);
            assertEquals("SOURCE_CHANGED",session.apply(retry,prepared).code);
            assertFalse(Files.exists(root.resolve("retry")));
        }
    }

    @Test public void preparedDirectoryRejectsNewMembersButSingleFileIgnoresSiblings() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path work=Files.createDirectory(root.resolve("input"));
        Path source=work.resolve("test.sql"), output=root.resolve("out-copy");
        write(source,SQL);
        try (JsmSession session=Jsm.open()) {
            MigrationRequest tree=migration(work);
            MigrationResult snapshot=session.prepareApply(tree);
            Path saved=plan(snapshot,root.resolve("run"));
            write(work.resolve("extra.xml"),"<mapper namespace='extra'/>");
            assertEquals("SOURCE_CHANGED",session.apply(new ApplyRequest(saved,tree,false,false,output),snapshot).code);
            assertFalse(Files.exists(output));

            MigrationRequest single=migration(source);
            MigrationResult isolated=session.prepareApply(single);
            Path second=plan(isolated,root.resolve("run-file"));
            write(work.resolve("another.sql"),SQL);
            assertEquals("PATCHES_EXPORTED",session.apply(new ApplyRequest(second,single,false,false,output),isolated).code);
        }
    }

    @Test public void preparedPlanChecksTheSourceAgainAtTheWriteBoundary() throws Exception {
        Path root=temporary.getRoot().toPath().toRealPath();
        Path source=root.resolve("test.sql");
        write(source,SQL);
        MigrationRequest migration=migration(source);
        try (JsmSession session=Jsm.open()) {
            MigrationResult prepared=session.prepareApply(migration);
            Path saved=plan(prepared,root.resolve("run"));
            write(source,SQL+"-- edit after preparation");
            assertEquals("SOURCE_CHANGED",session.apply(new ApplyRequest(saved,migration,false,false),prepared).code);
            assertThrows(IllegalArgumentException.class,()->session.apply(new ApplyRequest(saved,migration(source),false,false),prepared));
        }
    }

    private static void write(Path file,String text) throws IOException {
        Files.write(file,text.getBytes(StandardCharsets.UTF_8));
    }
    private static MigrationRequest migration(Path source) {
        return MigrationRequest.builder().source(source).from("sqlserver").to("postgresql").build();
    }
    private static Path plan(Path source,Path run) throws IOException {
        MigrationResult result;
        try (JsmSession session=Jsm.open()) {
            result=session.convert(migration(source));
        }
        return plan(result,run);
    }

    private static Path plan(MigrationResult result,Path run) throws IOException {
        assertEquals(0,result.exitCode());
        return savePlan(result,run);
    }
    private static Path savePlan(MigrationResult result,Path run) throws IOException {
        return savePlan(result,run,"sqlserver","postgresql");
    }
    private static Path savePlan(MigrationResult result,Path run,String from,String to) throws IOException {
        JsonObject plan=new JsonObject();
        plan.addProperty("kind","jsm-plan");
        String version=Jsm.class.getPackage().getImplementationVersion();
        plan.addProperty("version",version==null?"development":version);
        plan.addProperty("schemaVersion",result.hasMultipleRoots()?2:1);
        plan.addProperty("from",from);
        plan.addProperty("to",to);
        plan.addProperty("configurationHash",result.configurationHash);
        Gson json=new Gson();
        if (result.hasMultipleRoots()) {
            plan.add("sources",json.toJsonTree(result.getSources()));
            plan.add("referenceRoots",json.toJsonTree(result.getReferenceRoots()));
            plan.add("roots",json.toJsonTree(result.getRoots()));
            plan.add("fileTypes",json.toJsonTree(result.getFileTypes()));
            plan.add("references",json.toJsonTree(result.getReferences()));
            plan.addProperty("ruleVersion",MigrationResult.ruleVersion());
            plan.add("rules",json.toJsonTree(result.getRuleEvidence()));
        } else plan.addProperty("source",result.getSources().get(0));
        plan.add("entries",json.toJsonTree(result.getPlan()));
        plan.add("diagnostics",json.toJsonTree(result.getDiagnostics()));
        Files.createDirectory(run);
        Path saved=run.resolve("plan.json");
        write(saved,plan.toString());
        return saved;
    }
}
