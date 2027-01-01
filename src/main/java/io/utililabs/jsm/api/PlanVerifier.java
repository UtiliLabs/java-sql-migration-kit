package io.utililabs.jsm.api;

import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;

import com.google.gson.*;

import io.utililabs.jsm.sql.StrictJson;
import io.utililabs.jsm.source.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

final class PlanVerifier {
    static VerificationResult verify(VerifyRequest request,MigrationResult live,ProgressTracker progress) throws IOException {
        MigrationRequest req=request.migration;
        Map<String,Integer> omissions=new TreeMap<>();
        boolean limited=false,incomplete=false,unavailable=false,cancelled=false,expired=false,internal=false;
        for (Diagnostic diagnostic:live.getDiagnostics()) {
            omissions.merge(diagnostic.verificationScope+"."+diagnostic.code,1,Integer::sum);
            incomplete|=diagnostic.incompleteDiscovery();
            limited|="RESOURCE_LIMIT".equals(diagnostic.category);
            internal|="INTERNAL_DEFECT".equals(diagnostic.category);
            unavailable|=Diagnostic.sourceReadFailed(diagnostic.code);
            switch (diagnostic.code) {
                case "SOURCE_NOT_FOUND":
                case "SOURCE_ATTRIBUTES_UNCONFIRMED": case "SOURCE_IDENTITY_UNAVAILABLE":
                case "SCHEMA_READ_FAILED":
                    unavailable=true;
                    break;
                case "REFERENCE_INDEX_LIMIT":
                    incomplete=true;
                    break;
                default: break;
            }
            cancelled|="CANCELLED".equals(diagnostic.code);
            expired|="SCHEMA_SNAPSHOT_EXPIRED".equals(diagnostic.code);
        }
        // A plan size limit or cancellation must not downgrade a failed live
        // input to a partial verification. Preserve both causes for the caller.
        int liveStatus=live.exitCode();
        String liveFailure=internal?"STATIC_ANALYSIS_FAILED":unavailable?"PLAN_INPUT_UNAVAILABLE":
                liveStatus==5 && !cancelled?"STATIC_ANALYSIS_FAILED":null;
        StoredPlan input;
        try {
            input=new StoredPlan(FileInput.checkedAbsolute(request.plan),req.cancelled);
        } catch (IOException failure) {
            String reason=readFailure(failure);
            return unreadable(reason,"",liveFailure,live,req,omissions,progress);
        }
        String hash=input.guard.hash;
        JsonObject stored;
        try {
            stored=manifest(input.bytes,req.cancelled);
        } catch (IOException invalid) {
            boolean stopped="CANCELLED".equals(invalid.getMessage());
            boolean nodeLimit="JSON_DOCUMENT_VALUE_LIMIT".equals(invalid.getMessage());
            String reason=stopped?"CANCELLED":nodeLimit?"VERIFICATION_EVIDENCE_LIMIT":"PLAN_FORMAT_INVALID";
            return unreadable(reason,hash,liveFailure,live,req,omissions,progress);
        }
        // A failed or truncated replay does not establish a semantic mismatch.
        // Never attach the identity of a different live plan to stored evidence.
        String failure=null,resultStatus="PARTIAL";
        if (liveFailure!=null) {
            failure=liveFailure;
            resultStatus="ERROR";
        } else if (cancelled) failure="CANCELLED";
        else if (expired) failure="SCHEMA_SNAPSHOT_EXPIRED";
        else if (incomplete) failure="VERIFICATION_EVIDENCE_LIMIT";

        Difference difference=Difference.NONE;
        List<Diagnostic> conflicts=new ArrayList<>(1);
        if (failure==null) {
            try { difference=compare(stored,req,live,conflicts); }
            catch (InterruptedIOException stopped) { failure="CANCELLED"; }
            if (difference!=Difference.NONE) {
                if (limited) failure="VERIFICATION_EVIDENCE_LIMIT";
                else {
                    failure="PLAN_REPLAY_MISMATCH";
                    resultStatus="MISMATCH";
                }
            }
        }
        if (failure!=null) {
            omissions.putIfAbsent("RUN."+failure,1);
            progress.verified(0);
            List<Diagnostic> locations=live.getDiagnostics();
            boolean mismatch="MISMATCH".equals(resultStatus);
            if (mismatch && !conflicts.isEmpty()) {
                Diagnostic first=conflicts.get(0);
                omissions.merge(first.verificationScope+"."+first.code,1,Integer::sum);
                conflicts.addAll(locations);
                locations=conflicts;
            }
            return new VerificationResult(resultStatus,failure,hash,false,0,omissions,locations,req,
                    mismatch?difference:Difference.NONE);
        }
        int checked=0;
        boolean inputsConfirmed=false;
        String status="PASSED",reason="";
        try {
            WriteSet.SchemaGuard schemas=WriteSet.requireSchemas(req,live);
            input.guard.requirePublication(req,live,Collections.emptySet());
            schemas.requireCurrent();
            inputsConfirmed=true;
        } catch (IOException problem) {
            String code=Objects.toString(problem.getMessage(),"");
            reason=Arrays.asList("PLAN_REPLAY_MISMATCH","RESULT_VERIFICATION_MISMATCH","RESULT_VERIFICATION_INCOMPLETE",
                    "VERIFICATION_EVIDENCE_LIMIT","VERIFICATION_EVIDENCE_INVALID","SOURCE_CHANGED","SCHEMA_CHANGED",
                    "SCHEMA_SNAPSHOT_EXPIRED","CANCELLED").contains(code)?code:"PLAN_INPUT_UNAVAILABLE";
            switch (reason) {
                case "PLAN_INPUT_UNAVAILABLE": status="ERROR"; break;
                case "RESULT_VERIFICATION_INCOMPLETE": case "CANCELLED": case "VERIFICATION_EVIDENCE_LIMIT":
                case "SCHEMA_SNAPSHOT_EXPIRED": status="PARTIAL"; break;
                default: status="MISMATCH";
            }
        }
        if ("PASSED".equals(status)) {
            long count=live.sqlCoverage.ready+live.sqlCoverage.unchanged;
            if (count>Integer.MAX_VALUE) {
                status="PARTIAL";
                reason="VERIFICATION_EVIDENCE_LIMIT";
            } else checked=(int)count;
            if (reason.isEmpty() && (liveStatus!=0 || !live.sqlCoverage.complete ||
                    live.sqlCoverage.identified!=count)) {
                status="PARTIAL";
                reason=liveStatus!=0?"STATIC_REVIEW_REQUIRED":"STATIC_COVERAGE_INCOMPLETE";
            }
        }
        if (!reason.isEmpty() && (omissions.isEmpty() || !"STATIC_REVIEW_REQUIRED".equals(reason)))
            omissions.putIfAbsent("RUN."+reason,1);
        progress.verified(checked);
        VerificationResult result=new VerificationResult(status,reason,hash,"PASSED".equals(status),checked,omissions,live.getDiagnostics(),req);
        // Retain a veto by file hash, but never sign off on the current analysis
        // as replay evidence if its inputs or prerequisite reports failed.
        return inputsConfirmed?result.withEvidence(planId(live),live.configurationHash,schemaIdentity(req,live)):result;
    }

    static String schemaIdentity(MigrationRequest req,MigrationResult live) {
        JsonArray schemas=new JsonArray();
        schemas.add(schemaHash(req.sourceSchema,live));
        schemas.add(schemaHash(req.targetSchema,live));
        Map<String,String> scoped=new TreeMap<>();
        live.schemaHashes.forEach((file,digest)->scoped.put(file.toString(),digest));
        schemas.add(new Gson().toJsonTree(scoped));
        return VerificationResult.Evidence.hash(schemas);
    }

    private static String schemaHash(Path path,MigrationResult live) {
        return path==null?"":live.schemaHashes.getOrDefault(path.toAbsolutePath().normalize(),"");
    }

    // The evidence contract uses JsonElement spelling (including unescaped HTML)
    // and an explicit field order. Keep the same byte stream across plan versions.
    private static final Gson CANONICAL=new GsonBuilder().disableHtmlEscaping().create();

    static void writeReplay(Object document,java.io.OutputStream output) throws IOException {
        writeDocument(document,StrictJson.replayOutput(output));
    }

    static void writeDocument(Object document,java.io.OutputStream output) throws IOException {
        java.io.Writer writer=new java.io.BufferedWriter(new java.io.OutputStreamWriter(output,StandardCharsets.UTF_8.newEncoder()));
        try {
            CANONICAL.toJson(document,writer);
            writer.flush();
        } catch (com.google.gson.JsonIOException failure) {
            if (failure.getCause() instanceof java.io.IOException) throw (java.io.IOException)failure.getCause();
            throw failure;
        }
    }

    static String planId(MigrationResult live) {
        Map<String,Object> identity=new LinkedHashMap<>();
        identity.put("version",version());
        identity.put("configurationHash",live.configurationHash);
        identity.put("roots",live.getRoots());
        identity.put("sources",live.getSources());
        identity.put("referenceRoots",live.getReferenceRoots());
        identity.put("fileTypes",live.getFileTypes());
        if (!live.getSourceProfiles().isEmpty()) identity.put("sourceProfiles",live.getSourceProfiles());
        if (!live.getStatementSourceProfiles().isEmpty())
            identity.put("statementSourceProfiles",live.getStatementSourceProfiles());
        if (!live.getFileModules().isEmpty()) identity.put("fileModules",live.getFileModules());
        identity.put("entries",live.getPlan());
        identity.put("references",live.getReferences());
        identity.put("diagnostics",live.getDiagnostics());
        return FileInput.hashUtf8(writer->CANONICAL.toJson(identity,writer));
    }

    static String version() {
        String version=Jsm.class.getPackage().getImplementationVersion();
        return version==null?"development":version;
    }

    enum Difference {
        NONE, FORMAT, RULES, ROOTS, REVERSE_DIRECTION, DIRECTION, PROFILE, CONFIGURATION,
        FILE_TYPES, REFERENCES, ENTRIES, DIAGNOSTICS
    }

    static final class ReplayMismatch extends IOException {
        private static final long serialVersionUID=1L;
        final Difference difference;
        final transient VerificationResult.Location location;
        ReplayMismatch(Difference difference,List<Diagnostic> conflicts) {
            super("PLAN_REPLAY_MISMATCH");
            this.difference=difference;
            location=conflicts.isEmpty()?null:new VerificationResult.Location(conflicts.get(0));
        }
    }

    static Difference compare(JsonObject plan,MigrationRequest req,MigrationResult live) throws InterruptedIOException {
        return compare(plan,req,live,null);
    }

    static Difference compare(JsonObject plan,MigrationRequest req,MigrationResult live,
                                      List<Diagnostic> conflicts) throws InterruptedIOException {
        WriteSet.requireActive(req.cancelled);
        Gson json=new Gson();
        if (req.sources.isEmpty()) throw new InvalidInput("Stored plan verification requires a file source");
        if (live.getSources().isEmpty()) return Difference.ROOTS;
        boolean scoped=live.hasMultipleRoots();
        boolean sameRoots=scoped?exact(json.toJsonTree(live.getSources()),plan.get("sources")) &&
                exact(json.toJsonTree(live.getReferenceRoots()),plan.get("referenceRoots")) &&
                exact(json.toJsonTree(live.getRoots()),plan.get("roots")) && !plan.has("source"):
                new JsonPrimitive(live.getSources().get(0)).equals(plan.get("source")) && !plan.has("sources") && !plan.has("referenceRoots");
        if (!new JsonPrimitive(version()).equals(plan.get("version")) ||
                !new JsonPrimitive("jsm-plan").equals(plan.get("kind"))) return Difference.FORMAT;
        // Retain the legacy manifest path only for plans without modern evidence.
        // Treat the execution envelope as modern evidence too. Stripping all
        // result arrays together must not bypass the run and rule checks.
        boolean generated=plan.has("runId") || plan.has("sqlCoverage") || plan.has("statementFeatures") || plan.has("nativeChecks") ||
                plan.has("diagnosticGroups") || plan.has("remediations") || plan.has("fileModules") ||
                plan.has("limits") || plan.has("verification") || plan.has("application") ||
                plan.has("sourceProfiles") || plan.has("statementSourceProfiles");
        if (generated && !validRunId(plan.get("runId"))) return Difference.FORMAT;
        if (generated && !plan.has("roots")) return Difference.ROOTS;
        boolean catalog=scoped || generated || plan.has("rules") || plan.has("ruleVersion");
        if (catalog && !new JsonPrimitive(MigrationResult.ruleVersion()).equals(plan.get("ruleVersion")))
            return Difference.RULES;
        JsonPrimitive from=new JsonPrimitive(req.from.dialect.id()),to=new JsonPrimitive(req.to.dialect.id());
        if (!from.equals(plan.get("from")) || !to.equals(plan.get("to")))
            return from.equals(plan.get("to")) && to.equals(plan.get("from"))?
                    Difference.REVERSE_DIRECTION:Difference.DIRECTION;
        if (!sameRoots || plan.has("roots") && !exact(json.toJsonTree(live.getRoots()),plan.get("roots")))
            return Difference.ROOTS;
        if (!exact(new JsonPrimitive(live.schemaVersion()),plan.get("schemaVersion"))) return Difference.FORMAT;
        if (generated && (!plan.has("fromVersion") || !plan.has("toVersion"))) return Difference.PROFILE;
        if (!matchesVersion(plan,"fromVersion",req.from.version) || !matchesVersion(plan,"toVersion",req.to.version) ||
                !matchesLimit(plan,"fromRecursionLimit",req.from.recursionLimit) ||
                !matchesLimit(plan,"toRecursionLimit",req.to.recursionLimit) ||
                (plan.has("fileModules") || !live.getFileModules().isEmpty()) &&
                        !sameItems(req.cancelled,live.getFileModules(),plan.get("fileModules")) ||
                (plan.has("sourceProfiles") || !live.getSourceProfiles().isEmpty()) &&
                        !sameItems(req.cancelled,live.getSourceProfiles(),plan.get("sourceProfiles")) ||
                (plan.has("statementSourceProfiles") || !live.getStatementSourceProfiles().isEmpty()) &&
                        !sameItems(req.cancelled,live.getStatementSourceProfiles(),plan.get("statementSourceProfiles")))
            return Difference.PROFILE;
        if (!new JsonPrimitive(live.configurationHash).equals(plan.get("configurationHash")) ||
                !sameOutputScope(plan.get("output"),req,live.scope)) return Difference.CONFIGURATION;
        if ((plan.has("fileTypes") || scoped || generated) && !sameItems(req.cancelled,live.getFileTypes(),plan.get("fileTypes")))
            return Difference.FILE_TYPES;
        if (plan.has("references") || scoped || generated) {
            List<MigrationResult.Reference> references=live.getReferences();
            int index=firstDifference(req.cancelled,references,plan.get("references"));
            if (index>=0) {
                if (conflicts!=null && index<references.size()) {
                    MigrationResult.Reference ref=references.get(index);
                    conflict(conflicts,ref.path,ref.queryId,ref.line,ref.column,false,"");
                }
                return Difference.REFERENCES;
            }
        }
        List<MigrationResult.Entry> entries=live.getPlan();
        int mismatch=firstDifference(req.cancelled,entries,plan.get("entries"));
        if (mismatch>=0) {
            if (conflicts!=null && mismatch<entries.size()) {
                MigrationResult.Entry current=entries.get(mismatch);
                MigrationResult.Change change=changedRange(plan.get("entries"),mismatch,current,req.cancelled);
                if (change!=null && change.startLine>0 && change.startColumn>0) {
                    conflict(conflicts,current.path,current.queryId,change.startLine,change.startColumn,current.scriptUnit,"");
                    return Difference.ENTRIES;
                }
            }
            return entryMismatch(entries,mismatch,conflicts);
        }
        // Coverage is derived, never an authority for the number of verified
        // statements. Keep earlier plans without this summary replayable.
        if (plan.has("sqlCoverage") && !exact(CANONICAL.toJsonTree(live.sqlCoverage),plan.get("sqlCoverage")))
            return Difference.ENTRIES;
        List<Diagnostic> diagnostics=live.getDiagnostics();
        int issue=firstDifference(req.cancelled,diagnostics,plan.get("diagnostics"));
        if (issue>=0) {
            if (conflicts!=null && issue<diagnostics.size()) {
                Diagnostic current=diagnostics.get(issue);
                conflict(conflicts,current.path,current.queryId,current.line,current.column,
                        "SCRIPT".equals(current.verificationScope),current.fragmentLocation);
            }
            return Difference.DIAGNOSTICS;
        }
        if (generated) {
            int featureMismatch=firstDifference(req.cancelled,live.statementFeatures(),plan.get("statementFeatures"));
            if (featureMismatch>=0) return entryMismatch(entries,featureMismatch,conflicts);
        }
        if ((generated || plan.has("nativeChecks")) &&
                !sameItems(req.cancelled,live.getNativeChecks(),plan.get("nativeChecks")))
            return Difference.RULES;
        if ((generated || plan.has("diagnosticGroups")) &&
                !sameItems(req.cancelled,live.diagnosticGroups(),plan.get("diagnosticGroups")))
            return Difference.DIAGNOSTICS;
        if ((generated || plan.has("remediations")) &&
                !sameItems(req.cancelled,live.getRemediations(),plan.get("remediations")))
            return Difference.DIAGNOSTICS;
        // Old single-root plans contain no rule catalog. A catalog-bearing
        // plan must reproduce the entire directed evidence, not just its ID.
        if (catalog) {
            List<Map<String,Object>> expected=live.getRuleEvidence();
            if ((!expected.isEmpty() || plan.has("rules")) && !sameItems(req.cancelled,expected,plan.get("rules")))
                return Difference.RULES;
        }
        if ((generated || plan.has("limits")) && !exact(CANONICAL.toJsonTree(req.getLimits()),plan.get("limits")))
            return Difference.CONFIGURATION;
        if ((generated || plan.has("verification")) && !new JsonPrimitive("NOT_REQUESTED").equals(plan.get("verification")) ||
                (generated || plan.has("application")) && !new JsonPrimitive("NOT_APPLIED").equals(plan.get("application")))
            return Difference.FORMAT;
        return Difference.NONE;
    }

    // Purely lexical. Never resolve a stored output against the filesystem.
    // A reserved subtree does not affect discovery unless a nested root
    // explicitly selects it. In that case evaluate the nested root as well.
    static Path outputExclusion(SourceScope scope,Path output) {
        if (output==null) return null;
        for (SourceScope.Root root:scope.roots) {
            if (root.input.startsWith(output)) return output;
            if (!output.startsWith(root.input)) continue;
            boolean reserved=false;
            for (Path part:root.input.relativize(output)) {
                if (SourceScope.skippedDirectory(part)) { reserved=true; break; }
            }
            if (!reserved) return output;
        }
        return null;
    }

    private static boolean sameOutputScope(JsonElement stored,MigrationRequest request,SourceScope scope) {
        Path candidate=null;
        if (stored!=null) {
            if (!stored.isJsonPrimitive() || !stored.getAsJsonPrimitive().isString()) return false;
            String raw=stored.getAsString();
            try {
                candidate=Paths.get(raw);
                if (!candidate.isAbsolute() || !candidate.normalize().toString().equals(raw)) return false;
            } catch (InvalidPathException invalid) { return false; }
        }
        return Objects.equals(outputExclusion(scope,candidate),outputExclusion(scope,request.outputDirectory));
    }

    private static boolean validRunId(JsonElement value) {
        if (value==null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) return false;
        String text=value.getAsString();
        if (text.length()!=36) return false;
        try {
            UUID uuid=UUID.fromString(text);
            return uuid.version()==4 && uuid.variant()==2 && uuid.toString().equals(text);
        } catch (IllegalArgumentException malformed) { return false; }
    }

    // Old single-root manifests may carry versions only in configurationHash.
    private static boolean matchesVersion(JsonObject plan,String key,String expected) {
        JsonElement value=plan.get(key);
        return value==null || value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() &&
                expected.equals(value.getAsString().toLowerCase(Locale.ROOT));
    }

    // Stored data identifies a differing slot, never its coordinates.
    private static MigrationResult.Change changedRange(JsonElement entries,int index,MigrationResult.Entry current,
            java.util.function.BooleanSupplier cancelled) throws InterruptedIOException {
        if (current.ranges.isEmpty() || entries==null || !entries.isJsonArray() ||
                index>=entries.getAsJsonArray().size()) return null;
        JsonElement item=entries.getAsJsonArray().get(index);
        if (!item.isJsonObject()) return null;
        JsonObject stored=item.getAsJsonObject();
        if (!exact(CANONICAL.toJsonTree(current.path),stored.get("path")) ||
                !exact(CANONICAL.toJsonTree(current.queryId),stored.get("queryId")) ||
                !exact(CANONICAL.toJsonTree(current.sha256),stored.get("sha256"))) return null;
        int slot=firstDifference(cancelled,current.ranges,stored.get("ranges"));
        return slot>=0 && slot<current.ranges.size()?current.ranges.get(slot):null;
    }

    private static Difference entryMismatch(List<MigrationResult.Entry> entries,int index,List<Diagnostic> conflicts) {
        // Report only the live statement. The stored plan is untrusted.
        if (conflicts!=null && index<entries.size()) {
            MigrationResult.Entry entry=entries.get(index);
            conflict(conflicts,entry.path,entry.queryId,entry.sourceLine,entry.sourceColumn,
                    entry.scriptUnit,"");
        }
        return Difference.ENTRIES;
    }

    private static void conflict(List<Diagnostic> conflicts,String path,String id,int line,int column,
                                 boolean script,String fragment) {
        if (line<1 || column<1) return;
        conflicts.add(new Diagnostic("PLAN_ENTRY_MISMATCH",path,id,new int[]{line,column},"","",fragment,script));
    }

    private static boolean sameItems(java.util.function.BooleanSupplier cancelled,List<?> expected,JsonElement stored)
            throws InterruptedIOException {
        return firstDifference(cancelled,expected,stored)<0;
    }

    private static int firstDifference(java.util.function.BooleanSupplier cancelled,List<?> expected,JsonElement stored)
            throws InterruptedIOException {
        if (stored==null || !stored.isJsonArray()) return expected.size();
        JsonArray actual=stored.getAsJsonArray();
        int index=0;
        for (Object item:expected) {
            if ((index&63)==0) WriteSet.requireActive(cancelled);
            if (index>=actual.size() || !exact(CANONICAL.toJsonTree(item),actual.get(index))) return index;
            index++;
        }
        WriteSet.requireActive(cancelled);
        return index==actual.size()?-1:index;
    }

    private static boolean sameItems(java.util.function.BooleanSupplier cancelled,Map<String,?> expected,JsonElement stored)
            throws InterruptedIOException {
        if (stored==null || !stored.isJsonObject() || stored.getAsJsonObject().size()!=expected.size()) return false;
        int index=0;
        for (Map.Entry<String,?> item:expected.entrySet()) {
            if ((index++&63)==0) WriteSet.requireActive(cancelled);
            if (!exact(CANONICAL.toJsonTree(item.getValue()),stored.getAsJsonObject().get(item.getKey()))) return false;
        }
        WriteSet.requireActive(cancelled);
        return true;
    }

    private static boolean matchesLimit(JsonObject plan,String key,Integer limit) {
        return limit==null?!plan.has(key):exact(new JsonPrimitive(limit),plan.get(key));
    }

    // Gson can compare a parsed number via double, losing differences at patch boundaries.
    // Walk only the shape of the freshly generated contract, never arbitrary input depth.
    static boolean exact(JsonElement expected,JsonElement stored) {
        if (stored==null) return false;
        if (expected.isJsonObject()) {
            JsonObject fields=expected.getAsJsonObject();
            if (!stored.isJsonObject() || fields.size()!=stored.getAsJsonObject().size()) return false;
            for (Map.Entry<String,JsonElement> field:fields.entrySet())
                if (!exact(field.getValue(),stored.getAsJsonObject().get(field.getKey()))) return false;
            return true;
        }
        if (expected.isJsonArray()) {
            JsonArray items=expected.getAsJsonArray();
            if (!stored.isJsonArray() || items.size()!=stored.getAsJsonArray().size()) return false;
            for (int i=0;i<items.size();i++)
                if (!exact(items.get(i),stored.getAsJsonArray().get(i))) return false;
            return true;
        }
        if (expected.isJsonPrimitive() && expected.getAsJsonPrimitive().isNumber())
            return stored.isJsonPrimitive() && stored.getAsJsonPrimitive().isNumber() &&
                    expected.getAsString().equals(stored.getAsString());
        return expected.equals(stored);
    }

    private static boolean completeStaticEvidence(JsonObject report,long compared,int exitCode) {
        // Legacy reports did not publish a replay difference. A current pass
        // cannot simultaneously assert that a replay or progress delivery failed.
        if (report.has("replayDifference")) {
            if (!new JsonPrimitive(Difference.NONE.name()).equals(report.get("replayDifference")) ||
                    !report.has("progressDiagnostics") || !report.has("unverifiedLocations") ||
                    !report.has("omittedLocations") || !report.has("staticInputs")) return false;
            // The offline verifier never submits a server environment as
            // evidence of a successful static comparison.
            JsonElement environment=report.get("environment");
            if (environment==null || !environment.isJsonObject() || environment.getAsJsonObject().size()!=0) return false;
        }
        JsonElement delivery=report.get("progressDiagnostics");
        if (delivery!=null && (!delivery.isJsonArray() || delivery.getAsJsonArray().size()!=0)) return false;
        if (report.has("mismatch") && !report.get("mismatch").isJsonNull() ||
                report.has("fixtureHash") && !report.get("fixtureHash").isJsonNull()) return false;
        JsonElement omissions=report.get("unverifiedScopes");
        if (report.has("unverifiedLocations") || report.has("omittedLocations")) {
            JsonElement locations=report.get("unverifiedLocations");
            if (locations==null || !locations.isJsonArray() || locations.getAsJsonArray().size()!=0 ||
                    !exact(new JsonPrimitive(0),report.get("omittedLocations"))) return false;
        }
        return exitCode==0 && compared>=0 && compared<=Integer.MAX_VALUE &&
                new JsonPrimitive(true).equals(report.get("staticVerified")) &&
                new JsonPrimitive("").equals(report.get("reason")) &&
                exact(new JsonPrimitive(compared),report.get("compared")) &&
                omissions!=null && omissions.isJsonObject() && omissions.getAsJsonObject().size()==0;
    }

    private static Map<Path,BasicFileAttributes> evidenceFiles(Path directory,
            java.util.function.BooleanSupplier cancelled) throws IOException {
        directory=directory.toAbsolutePath().normalize();
        if (FileInput.linkedParent(directory.resolve("verification-probe.json"))) throw new IOException("SOURCE_LINK");
        Map<Path,BasicFileAttributes> files=new TreeMap<>();
        try (DirectoryStream<Path> reports=Files.newDirectoryStream(directory,"verification-*.json")) {
            for (Path report:reports) {
                WriteSet.requireActive(cancelled);
                if (files.size()==1024) throw new IOException("VERIFICATION_EVIDENCE_LIMIT");
                if (files.put(report,WriteSet.identity(report))!=null)
                    throw new IOException("VERIFICATION_EVIDENCE_INVALID");
            }
        } catch (DirectoryIteratorException problem) { throw problem.getCause(); }
        return files;
    }

    static void requireApplicableVerification(Path directory,String planHash,MigrationResult live,MigrationRequest request) throws IOException {
        String planId=null,schema=null;
        boolean incomplete=false;
        WriteSet.requireActive(request.cancelled);
        int exit=live.exitCode();
        long compared=live.sqlCoverage.ready+live.sqlCoverage.unchanged;
        Map<Path,BasicFileAttributes> ordered=evidenceFiles(directory,request.cancelled);
        Map<Path,String> reportHashes=new HashMap<>();
        JsonElement expectedInputs=null,schemaInputs=null,legacyInputs=null;
        for (Map.Entry<Path,BasicFileAttributes> entry:ordered.entrySet()) {
            WriteSet.requireActive(request.cancelled);
            Path report=entry.getKey();
            JsonObject evidence;
            try {
                byte[] bytes=WriteSet.unchanged(report,FileInput.MAX_BYTES,entry.getValue(),request.cancelled);
                reportHashes.put(report,FileInput.hash(bytes));
                evidence=object(bytes,request.cancelled);
            }
            catch (IllegalArgumentException | java.nio.charset.CharacterCodingException invalid) {
                if ("JSON_DOCUMENT_VALUE_LIMIT".equals(invalid.getMessage()))
                    throw new IOException("VERIFICATION_EVIDENCE_LIMIT");
                throw new IOException("CANCELLED".equals(invalid.getMessage())?
                        "CANCELLED":"VERIFICATION_EVIDENCE_INVALID");
            }
            catch (IOException failure) { throw new IOException(readFailure(failure),failure); }
            JsonElement binding=evidence.get("evidence");
            boolean sameFile=new JsonPrimitive(planHash).equals(evidence.get("planHash"));
            boolean samePlan=false;
            if (binding!=null && binding.isJsonObject()) {
                if (planId==null) planId=planId(live);
                samePlan=new JsonPrimitive(planId).equals(binding.getAsJsonObject().get("planId"));
            }
            if (!sameFile && !samePlan) continue;
            if (binding!=null) {
                if (!samePlan) throw new IOException("VERIFICATION_EVIDENCE_INVALID");
                JsonObject bound=binding.getAsJsonObject();
                if (schema==null) schema=schemaIdentity(request,live);
                if (!new JsonPrimitive(live.configurationHash).equals(bound.get("configurationHash")) ||
                        !new JsonPrimitive(schema).equals(bound.get("schemaHash")) ||
                        !VerificationResult.Evidence.valid(evidence,bound))
                    throw new IOException("VERIFICATION_EVIDENCE_INVALID");
            }
            JsonElement status=evidence.get("verification");
            if (new JsonPrimitive("MISMATCH").equals(status))
                throw new IOException("RESULT_VERIFICATION_MISMATCH");
            if (new JsonPrimitive("ERROR").equals(status) || new JsonPrimitive("PARTIAL").equals(status)) {
                incomplete=true;
            } else {
                // A hash-only legacy failure remains a veto. A successful
                // report must also bind its evidence to this semantic plan.
                if (!new JsonPrimitive("PASSED").equals(status) || binding==null)
                    throw new IOException("VERIFICATION_EVIDENCE_INVALID");
                JsonElement inputs=evidence.get("staticInputs");
                boolean currentFilePlan=evidence.has("replayDifference") && !request.sources.isEmpty();
                if (currentFilePlan || inputs!=null && (!inputs.isJsonObject() || inputs.getAsJsonObject().size()!=0)) {
                    if (expectedInputs==null) expectedInputs=CANONICAL.toJsonTree(VerificationResult.inputs(request));
                    if (!exact(expectedInputs,inputs)) {
                        if (currentFilePlan && !request.sourceProfiles.isEmpty())
                            throw new IOException("VERIFICATION_EVIDENCE_INVALID");
                        // Older evidence must match one complete previous shape.
                        // Never accept a partially removed set of profile facts.
                        if (schemaInputs==null) schemaInputs=CANONICAL.toJsonTree(
                                VerificationResult.schemaInputs(request,Collections.emptyList()));
                        if (!exact(schemaInputs,inputs)) {
                            if (currentFilePlan) throw new IOException("VERIFICATION_EVIDENCE_INVALID");
                            if (legacyInputs==null) legacyInputs=CANONICAL.toJsonTree(VerificationResult.legacyInputs(request));
                            if (!exact(legacyInputs,inputs)) throw new IOException("VERIFICATION_EVIDENCE_INVALID");
                        }
                    }
                }
                if (!new JsonPrimitive("STATIC").equals(evidence.get("scope")) ||
                        !live.sqlCoverage.complete || compared!=live.sqlCoverage.identified ||
                        !completeStaticEvidence(evidence,compared,exit))
                    throw new IOException("VERIFICATION_EVIDENCE_INVALID");
            }
        }
        WriteSet.requireActive(request.cancelled);
        if (incomplete) throw new IOException("RESULT_VERIFICATION_INCOMPLETE");
        // A failure report can arrive while an earlier report is being decoded.
        // Recheck the inventory without re-entering the caller's callback.
        java.util.function.BooleanSupplier interrupted=()->Thread.currentThread().isInterrupted();
        Map<Path,BasicFileAttributes> current=evidenceFiles(directory,interrupted);
        if (!ordered.keySet().equals(current.keySet())) throw new IOException("VERIFICATION_EVIDENCE_INVALID");
        for (Map.Entry<Path,BasicFileAttributes> entry:ordered.entrySet()) {
            Path path=entry.getKey();
            try {
                WriteSet.checkIdentity(entry.getValue(),current.get(path));
                // In-place edits can retain the file key, length and timestamps.
                // Check every report, including an initially unrelated veto.
                if (!reportHashes.get(path).equals(
                        WriteSet.currentHash(path,FileInput.MAX_BYTES,entry.getValue(),interrupted)))
                    throw new IOException("VERIFICATION_EVIDENCE_INVALID");
            } catch (InterruptedIOException | java.nio.channels.ClosedByInterruptException stopped) { throw stopped; }
            catch (IOException changed) { throw new IOException("VERIFICATION_EVIDENCE_INVALID",changed); }
        }
    }

    private static VerificationResult unreadable(String reason,String hash,String liveFailure,
            MigrationResult live,MigrationRequest request,Map<String,Integer> omissions,ProgressTracker progress) {
        omissions.putIfAbsent("RUN."+reason,1);
        boolean partial="CANCELLED".equals(reason) || "VERIFICATION_EVIDENCE_LIMIT".equals(reason);
        if (liveFailure!=null) {
            omissions.putIfAbsent("RUN."+liveFailure,1);
            if (partial) reason=liveFailure;
            partial=false;
        }
        progress.verified(0);
        return new VerificationResult(partial?"PARTIAL":"ERROR",reason,hash,false,0,omissions,live.getDiagnostics(),request);
    }

    private static String readFailure(IOException failure) {
        if (failure instanceof InterruptedIOException || failure instanceof java.nio.channels.ClosedByInterruptException ||
                Thread.currentThread().isInterrupted()) return "CANCELLED";
        return FileInput.hasCode(failure,"FILE_SIZE_LIMIT") || FileInput.hasCode(failure,"INPUT_MEMORY_LIMIT")?"VERIFICATION_EVIDENCE_LIMIT":"PLAN_INPUT_UNAVAILABLE";
    }

    /** Capture the identity used for the first read before any replay work starts. */
    static final class StoredPlan {
        final byte[] bytes;
        final Guard guard;
        StoredPlan(Path path,java.util.function.BooleanSupplier cancelled) throws IOException {
            WriteSet.requireActive(cancelled);
            if (FileInput.linkedParent(path)) throw new IOException("SOURCE_LINK");
            BasicFileAttributes before=WriteSet.identity(path);
            bytes=WriteSet.unchanged(path,FileInput.MAX_BYTES,before,cancelled);
            guard=new Guard(path,bytes,before);
        }
    }

    /** A plan can be changed while backups are being prepared. Recheck the
     * exact path supplied by the caller, including nondefault manifest names. */
    static final class Guard {
        final Path plan;
        final String hash;
        private final int length;
        private final Object fileKey;
        private final java.nio.file.attribute.FileTime created;
        Guard(Path plan,byte[] bytes) throws IOException {
            this(plan,bytes,WriteSet.identity(plan));
        }
        private Guard(Path plan,byte[] bytes,BasicFileAttributes before) {
            fileKey=before.fileKey();
            created=before.creationTime();
            this.plan=plan;
            this.hash=FileInput.hash(bytes);
            this.length=bytes.length;
        }
        void requirePublication(MigrationRequest request,MigrationResult live,Set<String> replaced) throws IOException {
            requireCurrent(request,live);
            WriteSet.requirePublicationInputs(request,live,replaced);
        }

        void requireCurrent(MigrationRequest request,MigrationResult live) throws IOException {
            WriteSet.requireActive(request.cancelled);
            if (FileInput.linkedParent(plan)) throw new IOException("SOURCE_LINK");
            BasicFileAttributes identity=WriteSet.identity(plan);
            if (!Objects.equals(identity.fileKey(),fileKey) || !created.equals(identity.creationTime()) || identity.size()!=length ||
                    !hash.equals(WriteSet.currentHash(plan,FileInput.MAX_BYTES,identity,request.cancelled)))
                throw new IOException("PLAN_REPLAY_MISMATCH");
            requireApplicableVerification(plan.getParent(),hash,live,request);
            WriteSet.checkIdentity(identity,WriteSet.identity(plan));
            // Evidence validation may have invoked application callbacks.
            if (!hash.equals(WriteSet.currentHash(plan,FileInput.MAX_BYTES,identity,
                    ()->Thread.currentThread().isInterrupted()))) throw new IOException("PLAN_REPLAY_MISMATCH");
        }
    }

    static byte[] read(Path path) throws IOException { return read(path,()->false); }

    static byte[] read(Path path,java.util.function.BooleanSupplier cancelled) throws IOException {
        WriteSet.requireActive(cancelled);
        Path absolute=FileInput.checkedAbsolute(path);
        if (FileInput.linkedParent(absolute)) throw new IOException("SOURCE_LINK");
        return WriteSet.unchanged(absolute,FileInput.MAX_BYTES,WriteSet.identity(absolute),cancelled);
    }
    static JsonObject manifest(byte[] bytes) throws IOException {
        return manifest(bytes,()->false);
    }
    static JsonObject manifest(byte[] bytes,java.util.function.BooleanSupplier cancelled) throws IOException {
        WriteSet.requireActive(cancelled);
        JsonObject result=StrictJson.plan(bytes,cancelled);
        WriteSet.requireActive(cancelled);
        return result;
    }

    static JsonObject object(byte[] bytes) throws IOException {
        return object(bytes,()->false);
    }

    static JsonObject object(byte[] bytes,java.util.function.BooleanSupplier cancelled) throws IOException {
        WriteSet.requireActive(cancelled);
        String text=SourceDocument.decode(bytes,StandardCharsets.UTF_8).text;
        JsonObject parsed=StrictJson.object(text,cancelled);
        WriteSet.requireActive(cancelled);
        return parsed;
    }
}
