package io.utililabs.jsm.api;

import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;

import io.utililabs.jsm.extract.FileExtractors;
import io.utililabs.jsm.extract.MapperXml;
import io.utililabs.jsm.extract.UnitPlan;
import io.utililabs.jsm.source.*;
import io.utililabs.jsm.sql.*;
import java.io.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;
import javax.xml.stream.XMLStreamException;

/**
 * A session serializes operations. Use an independent session for concurrent work.
 * Progress listeners and cancellation probes may query dialects and rules, but
 * attempts to execute or close their own or another busy session fail immediately
 * with {@link IllegalStateException}. An interrupted caller waiting to execute
 * retains its interrupt flag and receives {@link InterruptedIOException}.
 */
public final class JsmSession implements AutoCloseable {
    private volatile boolean closed;
    private final ReentrantLock operationLock=new ReentrantLock(true);
    private static final ThreadLocal<JsmSession> ANALYSIS_OWNER=new ThreadLocal<>();

    // A listener or a cancellation probe may start a separate idle session,
    // but cannot wait for a busy one. Two workers must never wait on each
    // other's caller while those callers wait for their respective workers.
    private boolean enterCallback() {
        boolean listener=ProgressDispatch.checkReentry(this);
        JsmSession owner=ANALYSIS_OWNER.get();
        if (operationLock.isHeldByCurrentThread() || owner==this)
            throw new IllegalStateException("ANALYSIS_SESSION_REENTRY");
        if (!listener && owner==null) return false;
        if (!operationLock.tryLock()) throw new IllegalStateException("CALLBACK_SESSION_BUSY");
        return true;
    }

    private Runnable ownedWorker(Runnable worker) {
        return ()->{
            ANALYSIS_OWNER.set(this);
            try { worker.run(); }
            finally { ANALYSIS_OWNER.remove(); }
        };
    }

    JsmSession() {}
    private interface SessionWork<T> { T run() throws IOException; }
    private <T> T execute(Object request,SessionWork<T> work) throws IOException {
        if (!enterCallback()) {
            try { operationLock.lockInterruptibly(); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("CANCELLED");
            }
        }
        JsmSession prior=ANALYSIS_OWNER.get();
        try {
            ANALYSIS_OWNER.set(this);
            requireOpen();
            if (request==null) throw new InvalidInput("REQUEST_REQUIRED");
            try { return work.run(); }
            catch (MigrationRequest.SignalFailure failure) {
                throw new IOException("CANCELLATION_SIGNAL_FAILED");
            }
        } finally {
            if (prior==null) ANALYSIS_OWNER.remove();
            else ANALYSIS_OWNER.set(prior);
            operationLock.unlock();
        }
    }
    /**
     * Analyze the input scope without changing files.
     * @param request immutable operation settings
     * @return operation result including partial or unsuccessful outcomes
     * @throws IllegalArgumentException for a missing or inconsistent request
     * @throws IllegalStateException if closed or called from this session's progress or cancellation callback
     * @throws IOException if processing cannot finish, including cancellation or signal failure
     */
    public MigrationResult analyze(MigrationRequest request) throws IOException { return execute(request,()->run(request,true)); }
    /**
     * Plan a conversion without applying it.
     * @param request immutable operation settings
     * @return operation result including partial or unsuccessful outcomes
     * @throws IllegalArgumentException for a missing or inconsistent request
     * @throws IllegalStateException if closed or called from this session's progress or cancellation callback
     * @throws IOException if processing cannot finish, including cancellation or signal failure
     */
    public MigrationResult convert(MigrationRequest request) throws IOException { return execute(request,()->run(request,false)); }
    /**
     * Wait for the active operation and reject subsequent requests. Repeated calls are safe.
     * @throws IllegalStateException when called from this session's progress or cancellation callback
     */
    @Override public void close() {
        if (!enterCallback()) operationLock.lock();
        try { closed=true; }
        finally { operationLock.unlock(); }
    }
    private void requireOpen() { if (closed) throw new IllegalStateException("SESSION_CLOSED"); }
    /**
     * List supported servers and baseline releases.
     * @return immutable dialect ID to version mapping
     * @throws IllegalStateException when the session is closed
     */
    public Map<String,String> dialects() {
        requireOpen();
        Map<String,String> profiles=new LinkedHashMap<>();
        for (Dialect db:Dialect.values()) profiles.put(db.id(),db.baseline);
        return Collections.unmodifiableMap(profiles);
    }
    /**
     * Inspect the evidence and conditions for a conversion rule.
     * @param id rule identifier
     * @return rule details in display order
     * @throws IllegalArgumentException for an unknown rule
     * @throws IllegalStateException when the session is closed
     */
    public Map<String,String> explain(String id) {
        requireOpen();
        Rule rule=Rule.find(id);
        Map<String,String> detail=new LinkedHashMap<>();
        rule.explainEvidence().forEach((key,value)->{
            if (value instanceof Map<?,?>) {
                detail.put(key,new com.google.gson.Gson().toJson(value));
            } else if (value instanceof List<?>) {
                StringJoiner text=new StringJoiner(" ");
                for (Object part:(List<?>)value) text.add(part.toString());
                detail.put(key,text.toString());
            } else detail.put(key,value.toString());
        });
        return Collections.unmodifiableMap(detail);
    }
    /**
     * Compare reports in chronological order.
     * @param request immutable operation settings
     * @return operation result including partial or unsuccessful outcomes
     * @throws IllegalArgumentException for a missing or inconsistent request
     * @throws IllegalStateException if closed or called from this session's progress or cancellation callback
     * @throws IOException if processing cannot finish, including cancellation or signal failure
     */
    public CompareResult compare(CompareRequest request) throws IOException {
        return execute(request,()->new CompareResult(io.utililabs.jsm.report.ReportComparison.compare(request.baseline,request.current,request.history)));
    }
    /**
     * Verify a saved plan against a fresh analysis.
     * @param request immutable operation settings
     * @return operation result including partial or unsuccessful outcomes
     * @throws IllegalArgumentException for a missing or inconsistent request
     * @throws IllegalStateException if closed or called from this session's progress or cancellation callback
     * @throws IOException if processing cannot finish, including cancellation or signal failure
     */
    public VerificationResult verify(VerifyRequest request) throws IOException {
        return execute(request,()->{
            try (ProgressTracker progress=new ProgressTracker(this,request.migration.progressListener,request.migration.progress,true)) {
                MigrationResult live=run(request.migration,false,progress,false);
                progress.verification();
                VerificationResult result=PlanVerifier.verify(request,live,progress);
                progress.finish();
                return result.withDelivery(progress.finishDelivery());
            }
        });
    }

    /**
     * Apply a published plan under the requested write policy.
     * @param request immutable operation settings
     * @return operation result including partial or unsuccessful outcomes
     * @throws IllegalArgumentException for a missing or inconsistent request
     * @throws IllegalStateException if closed or called from this session's progress or cancellation callback
     * @throws IOException if processing cannot finish, including cancellation or signal failure
     */
    public ApplyResult apply(ApplyRequest request) throws IOException {
        return apply(request,null);
    }

    /**
     * Retain bounded patch data for a subsequent apply without changing files.
     * @param request immutable operation settings
     * @return operation result including partial or unsuccessful outcomes
     * @throws IllegalArgumentException for a missing or inconsistent request
     * @throws IllegalStateException if closed or called from this session's progress or cancellation callback
     * @throws IOException if processing cannot finish, including cancellation or signal failure
     */
    public MigrationResult prepareApply(MigrationRequest request) throws IOException {
        return execute(request,()->{
            if (request.sources.isEmpty()) throw new InvalidInput("APPLY_PLAN_PATH_REQUIRED");
            try (ProgressTracker progress=new ProgressTracker(this,request.progressListener,request.progress,false)) {
                return run(request,false,progress,true);
            }
        });
    }

    /**
     * Apply a published plan under the requested write policy.
     * @param request immutable operation settings
     * @param prepared result of {@link #prepareApply} for the identical migration request,
     *                 or null to perform a fresh analysis
     * @return operation result including partial or unsuccessful outcomes
     * @throws IllegalArgumentException for a missing or inconsistent request
     * @throws IllegalStateException if closed or called from this session's progress or cancellation callback
     * @throws IOException if processing cannot finish, including cancellation or signal failure
     */
    public ApplyResult apply(ApplyRequest request,MigrationResult prepared) throws IOException {
        return execute(request,()->{
            MigrationRequest migration=request.migration;
            if (prepared!=null && prepared.preparedFor!=migration) throw new InvalidInput("PREPARED_REQUEST_MISMATCH");
            Path plan=FileInput.checkedAbsolute(request.plan);
            if (migration.sources.isEmpty() || plan.getParent()==null) throw new InvalidInput("APPLY_PLAN_PATH_REQUIRED");
            if (SourceScope.inReferenceScope(plan.getParent(),migration.referenceRoots))
                throw new InvalidInput("APPLY_OUTPUT_IN_REFERENCE_SCOPE");
            try (ProgressTracker progress=ProgressTracker.forApply(this,migration,prepared)) {
                PlanVerifier.Guard guard;
                com.google.gson.JsonObject manifest;
                try {
                    if (FileInput.linkedParent(plan) || !plan.equals(plan.toRealPath())) throw new IOException("APPLY_PLAN_PATH_REQUIRED");
                    PlanVerifier.StoredPlan stored=new PlanVerifier.StoredPlan(plan,migration.cancelled);
                    guard=stored.guard;
                    manifest=PlanVerifier.manifest(stored.bytes,migration.cancelled);
                } catch (IOException blocked) {
                    if (prepared==null) progress.incompleteSql();
                    progress.finish();
                    return writeFailure(blocked).withDelivery(progress.finishDelivery());
                }
                MigrationResult live=prepared==null?run(migration,false,progress,true):prepared;
                if (prepared==null) progress.application();
                ApplyResult result;
                WriteSet set=null;
                try {
                    set=WriteSet.prepare(manifest,migration,live,request.allowPartial);
                    PlanVerifier.requireApplicableVerification(plan.getParent(),guard.hash,live,migration);
                    result=request.output==null?
                            WriteTransaction.apply(guard,set,migration,live,request.allowDirty,progress):
                            WriteTransaction.export(request.output,guard,set,migration,live,progress);
                } catch (IOException blocked) { result=writeFailure(blocked); }
                progress.finish();
                return result.withPlan(live,set).withDelivery(progress.finishDelivery());
            }
        });
    }

    /**
     * Restore interrupted work using the authorized journal.
     * @param request immutable operation settings
     * @return operation result including partial or unsuccessful outcomes
     * @throws IllegalArgumentException for a missing or inconsistent request
     * @throws IllegalStateException if closed or called from this session's progress or cancellation callback
     * @throws IOException if processing cannot finish, including cancellation or signal failure
     */
    public ApplyResult recover(RecoverRequest request) throws IOException {
        return execute(request,()->{
            MigrationRequest migration=request.migration;
            if (migration.sources.isEmpty()) throw new InvalidInput("RECOVERY_SOURCE_REQUIRED");
            SourceScope scope=new SourceScope(migration.sources,migration.referenceRoots,migration.exclude,migration.limits.maxDepth);
            Path journal=FileInput.checkedAbsolute(request.journal);
            if (SourceScope.inReferenceScope(journal,migration.referenceRoots))
                throw new InvalidInput("RECOVERY_OUTPUT_IN_REFERENCE_SCOPE");
            try (ProgressTracker progress=ProgressTracker.forRecovery(this,migration)) {
                ApplyResult result;
                try { result=WriteTransaction.recover(journal,scope,migration.cancelled,progress); }
                catch (MigrationRequest.SignalFailure failed) {
                    // Resolution and locking also poll cancellation, before
                    // the transaction has a verified manifest or file count.
                    result=new ApplyResult("RECOVERY_REQUIRED","CANCELLATION_SIGNAL_FAILED",journal,0);
                } catch (InterruptedIOException stopped) {
                    result=new ApplyResult("RECOVERY_REQUIRED","RECOVERY_CANCELLED",journal,0);
                } catch (IOException blocked) { result=writeFailure(blocked); }
                progress.finish();
                return result.withDelivery(progress.finishDelivery());
            }
        });
    }

    private static ApplyResult writeFailure(IOException failure) {
        if (failure instanceof PlanVerifier.ReplayMismatch) return new ApplyResult((PlanVerifier.ReplayMismatch)failure);
        String code=ApplyResult.failureCode(failure,"WRITE_IO_FAILED");
        return new ApplyResult(ApplyResult.failureStatus(code),code,null,0);
    }

    private MigrationResult run(MigrationRequest request,boolean analysis) throws IOException {
        requireOpen();
        try (ProgressTracker progress=new ProgressTracker(this,request.progressListener,request.progress,false)) {
            return run(request,analysis,progress);
        }
    }

    private MigrationResult run(MigrationRequest request,boolean analysis,ProgressTracker progress) throws IOException {
        return run(request,analysis,progress,false);
    }

    private MigrationResult run(MigrationRequest request,boolean analysis,ProgressTracker progress,boolean retainPayload) throws IOException {
        if (!analysis && request.from.dialect == request.to.dialect) throw new InvalidInput("Conversion requires different dialects");
        if (Thread.currentThread().isInterrupted() || request.cancelled.getAsBoolean()) throw new InterruptedIOException("CANCELLED");
        Job job;
        try { job=new Job(request,analysis,progress,retainPayload); }
        catch (CancellationException stopped) { throw new InterruptedIOException("CANCELLED"); }
        String candidate=null;
        try {
            if (request.sql!=null) candidate=job.planDirect();
            else job.scan(this);
            job.requireActive();
        } catch (CancellationException | InterruptedIOException stopped) {
            if (job.signalFailed) {
                IOException failure=new IOException("CANCELLATION_SIGNAL_FAILED");
                // Only worker diagnostics sanitized by scan() can cross this boundary.
                for (Throwable concurrent:stopped.getSuppressed())
                    if (concurrent instanceof WorkerDiagnostic) failure.addSuppressed(concurrent);
                throw failure;
            }
            if (stopped instanceof InterruptedIOException) throw (InterruptedIOException)stopped;
            throw new InterruptedIOException("CANCELLED");
        }
        return job.result(candidate);
    }

    private static final class WorkerDiagnostic extends IOException {
        private static final long serialVersionUID=1L;
        WorkerDiagnostic(String code) { super(code); }
    }

    private static final class Job {
        final MigrationRequest req;
        final boolean analysis;
        // Only the coordinator publishes completed batches into these lists.
        final List<MigrationResult.Entry> entries=new ArrayList<>();
        final List<Diagnostic> problems=new ArrayList<>();
        final SourceContext defaultSource,conflictingSource;
        final Map<SourceProfile,SourceContext> configuredSources;
        private final Map<Path,String> moduleRoots=new HashMap<>();
        private final Map<String,String> fileModules=new ConcurrentHashMap<>();
        final Map<String,DialectProfile> fileProfiles=new ConcurrentHashMap<>();
        final Map<String,String> fileContracts=new ConcurrentHashMap<>();
        final Map<String,Map<String,DialectProfile>> statementProfiles=new TreeMap<>();
        final Map<List<String>,String> statementContracts=new HashMap<>();
        final Set<String> alreadyTarget=ConcurrentHashMap.newKeySet();
        final String configurationHash;
        final SourceScope scope;
        final Map<String,String> types=new ConcurrentHashMap<>();
        final Map<String,BasicFileAttributes> observedIdentity=new HashMap<>();
        final Map<Path,WriteSet.Directory> directories=new LinkedHashMap<>();
        java.time.Instant schemaDeadline=java.time.Instant.MAX;
        final Map<Path,String> schemaHashes=new LinkedHashMap<>();
        final Map<Path,WriteSet.SchemaIdentity> schemaIdentities=new LinkedHashMap<>();
        // Construction-only cache. Mapping rules do not affect schema parsing,
        // but the complete dialect and session profile do.
        private final Map<Path,Map<String,SchemaCatalog>> parsedSchemas=new HashMap<>();
        // Invalid inputs are stable for this run too. Keep only the same
        // redacted evidence as the first attempt, never an exception or SQL.
        private final Map<String,List<String>> failedProfileSchemas=new HashMap<>();
        private int profileSchemaFailures;
        final ProgressTracker progress;
        final ReferenceIndex index=new ReferenceIndex();
        final Set<String> waiting=new HashSet<>();
        final NavigableMap<String,MapperInput> mapperBodies=new TreeMap<>();
        final Set<String> providerFiles=new HashSet<>();
        final List<MigrationResult.Reference> providerReferences=new ArrayList<>();
        final String targetProduct;
        private long mapperBytes,mapperNodes;
        private String firstEvicted;
        private static String productName(SchemaCatalog schema,String declared) {
            String observed=schema.databaseProduct();
            if (declared.isEmpty()) return observed;
            return observed.isEmpty() || observed.equals(declared)?declared:null;
        }

        private static final class SourceContext {
            final DialectProfile dialect;
            final String key,problem,product;
            final SqlEngine engine;
            final FileExtractors files;
            final Map<SourceFormat,FileExtractors> formats=new HashMap<>();

            // Only the container reader can be shared when file rules tie.
            // No statement may obtain SQL evidence from this fallback.
            SourceContext(SourceContext container) {
                dialect=container.dialect;
                engine=container.engine;
                files=container.files;
                formats.putAll(container.formats);
                product=null;
                key=problem="SOURCE_PROFILE_CONFLICT";
            }

            SourceContext(DialectProfile dialect,SchemaCatalog schema,SchemaCatalog target,ObjectMappings mappings,
                          MigrationRequest req,String key,String problem) {
                this.dialect=dialect; this.key=key; this.problem=problem;
                product=productName(schema,dialect.dialect==req.from.dialect?req.fromJdbcProduct:"");
                engine=new SqlEngine(schema,target,req.limits,mappings);
                files=new FileExtractors(dialect,req.to,engine,new ScriptPlanner(engine,req.scriptTransactions),req.myBatisDtdHttps,problem);
                for (SourceFormat format:req.formats) if (format.parameters!=null)
                    formats.put(format,files.withParameterStyle(format.parameters));
            }
        }
        private static final class MapperInput {
            final MapperXml mapper;
            final SourceContext origin;
            final List<SourceProfile> rules;
            final SourceDocument doc;
            final String hash,resourcePath;
            final boolean reference,aliased;
            final long bytes;
            MapperInput(MapperXml mapper,SourceContext origin,List<SourceProfile> rules,SourceDocument doc,String hash,
                        boolean reference,boolean aliased,long bytes,Path file) {
                this.mapper=mapper; this.doc=doc; this.hash=hash; this.reference=reference; this.aliased=aliased; this.bytes=bytes;
                this.origin=origin;
                this.rules=rules;
                this.resourcePath=file.toString().replace('\\','/');
            }
        }
        private static final class ResourceMatch {
            String first;
            int count;
            void add(String path,Set<String> ambiguous) {
                if (++count==1) first=path;
                else {
                    if (count==2) ambiguous.add(first);
                    ambiguous.add(path);
                }
            }
        }
        private static final class ProviderRouting {
            final Map<String,MapperXml.DatabaseIds> statements;
            final Map<String,UnitPlan> configurations=new TreeMap<>();
            final Set<String> unresolvedMappers=new HashSet<>();
            ProviderRouting(Map<String,MapperXml.DatabaseIds> manual) { statements=new TreeMap<>(manual); }
        }
        private void retainMapper(String path,MapperInput input) {
            waiting.add(path);
            if (input.mapper.isProviderConfiguration()) providerFiles.add(path);
            if (firstEvicted!=null && path.compareTo(firstEvicted)>=0) return;
            mapperBodies.put(path,input);
            mapperBytes+=input.bytes;
            mapperNodes+=input.mapper.elementCount();
            while (mapperBytes>32L*1024*1024 || mapperNodes>250000) {
                Map.Entry<String,MapperInput> dropped=mapperBodies.pollLastEntry();
                firstEvicted=dropped.getKey();
                mapperBytes-=dropped.getValue().bytes;
                mapperNodes-=dropped.getValue().mapper.elementCount();
            }
        }

        private volatile boolean stopping,signalFailed;
        private String planDirect() throws IOException {
            byte[] bytes=directInput();
            SourceDocument doc=SourceDocument.decode(bytes,null);
            String path="<sql>";
            progress.analysis();
            progress.operation(path,"SQL_ANALYSIS");
            FileResult file=new FileResult();
            current.set(file);
            String candidate;
            try {
                candidate=sql(path,doc,FileInput.hash(bytes),false,defaultSource.files.scripts(),req.from,file);
                // SourceDocument excludes the BOM from parser coordinates.
                // A direct result has no file encoder to restore it.
                if (req.sql.startsWith("\uFEFF")) candidate="\uFEFF"+candidate;
            } catch (CancellationException stopped) {
                throw stopped;
            } catch (RuntimeException defect) {
                discardFile(path,defect);
                candidate=req.sql;
            } finally { current.remove(); }
            publishFile(file,path);
            if (!file.allocationSources.isEmpty())
                SqlEngine.analysisWorker(this::resolveReferences,this::cancelled).run();
            return reconcileInventory()?candidate:req.sql;
        }

        private void discardFile(String path,RuntimeException defect) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            issue(path,"WORKER_INTERNAL_FAILURE",SqlPlan.defectSignature(defect));
        }

        private byte[] directInput() throws IOException {
            String sql=req.sql;
            int limit=req.limits.maxFileBytes;
            if (sql.length()>limit) throw new InvalidInput("SQL_SIZE_LIMIT");
            // Bound the allocation before encoding. A UTF-16 length check alone
            // admits a threefold expansion and the encoder's growth buffers.
            long bytes=0;
            int check=0;
            for (int i=0;i<sql.length();) {
                if ((check++ & 8191)==0) requireActive();
                int cp=sql.codePointAt(i);
                if (cp>=Character.MIN_SURROGATE && cp<=Character.MAX_SURROGATE)
                    throw new MalformedInputException(1);
                bytes+=cp<128?1:cp<2048?2:cp<=Character.MAX_VALUE?3:4;
                if (bytes>limit) throw new InvalidInput("SQL_SIZE_LIMIT");
                i+=Character.charCount(cp);
            }
            requireActive();
            if (!FileInput.fitsBuffer(bytes)) throw new IOException("INPUT_MEMORY_LIMIT");
            byte[] result=new byte[(int)bytes];
            java.nio.charset.CharsetEncoder encoder=StandardCharsets.UTF_8.newEncoder();
            java.nio.ByteBuffer output=java.nio.ByteBuffer.wrap(result);
            java.nio.CharBuffer input=java.nio.CharBuffer.wrap(sql);
            CoderResult status=encoder.encode(input,output,true);
            if (status.isError()) status.throwException();
            if (!status.isUnderflow() || !encoder.flush(output).isUnderflow() || output.hasRemaining())
                throw new IOException("SQL_ENCODING_SIZE_MISMATCH");
            return result;
        }

        private boolean cancelled() {
            if (stopping) return true;
            try {
                if (Thread.currentThread().isInterrupted() || req.cancelled.getAsBoolean()) stopping=true;
            } catch (MigrationRequest.SignalFailure failure) {
                // A failed session-wide signal must not become a parser or worker
                // defect. Stop the job, drain its workers, then report on the caller.
                signalFailed=true;
                stopping=true;
            }
            return stopping;
        }
        // Keep large post-parse batches cancellable without calling user
        // callbacks under the progress monitor or once per comparator call.
        private void batchCheckpoint(int count) {
            if (count>0 && (count&255)==0) checkCancellation();
        }

        private void checkCancellation() {
            if (cancelled()) throw new CancellationException();
        }

        private <T> void order(List<T> items,Comparator<T> comparator) {
            if (items.size()<256) {
                items.sort(comparator);
                return;
            }
            items.sort(new Comparator<T>() {
                private int comparisons;
                @Override public int compare(T left,T right) {
                    batchCheckpoint(++comparisons);
                    return comparator.compare(left,right);
                }
            });
        }

        private void requireActive() throws InterruptedIOException {
            if (cancelled()) throw new InterruptedIOException("CANCELLED");
        }

        private void resolveReferences() {
            Set<String> mapperPaths=new TreeSet<>(waiting);
            String stage="REFERENCE_INPUT_INTERNAL_FAILURE";
            try {
                planMappers();
                stage="REFERENCE_RESOLUTION_INTERNAL_FAILURE";
                // Do not publish half a graph or the diagnostics of a discarded
                // traversal. The resolver changes entry states only at the end.
                List<Diagnostic> pendingIssues=new ArrayList<>();
                List<MigrationResult.Reference> resolved=index.resolve(entries,pendingIssues::add,
                        fileContracts,statementContracts,scope);
                SqlEngine.checkAnalysisCancellation();
                resolved.addAll(providerReferences);
                references=resolved;
                for (Diagnostic problem:pendingIssues) diagnostic(problem);
            } catch (CancellationException stopped) {
                throw stopped;
            } catch (RuntimeException defect) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                references=Collections.emptyList();
                providerReferences.clear();
                mapperBodies.clear();
                index.protectIncomplete(entries,mapperPaths);
                String signature=SqlPlan.defectSignature(defect);
                if (waiting.isEmpty()) issue("<scope>",stage,signature);
                for (String path:new TreeSet<>(waiting)) {
                    issue(path,stage,signature);
                    progress.done(path);
                }
                waiting.clear();
            }
        }

        private void planMappers() {
            MapperXml.Fragments fragments=new MapperXml.Fragments();
            if (mapperBodies.size()!=waiting.size() || problems.stream().anyMatch(d->
                    !types.containsKey(d.path) || "xml".equals(types.get(d.path)))) fragments.incompleteIndex();
            ProviderRouting providers=providerRouting();
            MapperXml.Inputs inputs=index.resolveInputs(req.mapperCollectionBounds,providers.statements);
            mapperBodies.forEach((path,input)->{
                if (input.mapper.isMapper()) {
                    fragments.add(path,input.mapper);
                    if (!input.reference && !input.aliased && !providers.unresolvedMappers.contains(path))
                        fragments.writable(path,input.mapper);
                }
            });
            // A staged plan owns its source until fragment verification completes.
            // No second lookup in the discovery cache can change that pairing.
            class Staged {
                final MapperInput input;
                final List<UnitPlan> units;
                Staged(MapperInput input,List<UnitPlan> units) { this.input=input; this.units=units; }
            }
            Map<String,Staged> staged=new LinkedHashMap<>();
            for (String path:new TreeSet<>(waiting)) {
                if (cancelled()) throw new CancellationException();
                MapperInput input=mapperBodies.remove(path);
                progress.operation(path,"MAPPER_PLAN");
                FileResult file=new FileResult();
                file.aliased=input!=null && input.aliased;
                current.set(file);
                try {
                    if (input==null) issue(path,"MAPPER_INDEX_LIMIT");
                    else if (providers.configurations.containsKey(path))
                        container(path,input.doc,input.hash,withMyBatisDtd(input,Collections.singletonList(providers.configurations.get(path))),input.reference);
                    else if (providers.unresolvedMappers.contains(path)) issue(path,"DATABASE_ID_PROVIDER_CONTEXT_REQUIRED");
                    else try (ReferenceIndex.Batch symbols=index.new Batch()) {
                        List<UnitPlan> units=input.mapper.isMapper()?input.mapper.plan(input.origin.dialect,req.to,input.origin.engine,
                                symbols,fragments,inputs,(namespace,id)->statementOrigin(path,input,namespace,id)):input.mapper.embedded();
                        if (fragments.staged(input.mapper)) {
                            symbols.publish(path,input.doc.text);
                            staged.put(path,new Staged(input,units));
                            continue;
                        }
                        container(path,input.doc,input.hash,withMyBatisDtd(input,units),input.reference,input.mapper.isMapper());
                        symbols.publish(path,input.doc.text);
                    }
                } catch (XMLStreamException ex) { issue(path,MapperXml.policyCode(ex)); }
                catch (CancellationException cancelledTask) { throw cancelledTask; }
                catch (RuntimeException defect) {
                    discardFile(path,defect);
                } finally {
                    if (input!=null && !staged.containsKey(path)) fragments.abandon(input.mapper);
                    current.remove();
                }
                publishFile(file,path);
                waiting.remove(path);
                progress.done(path);
            }
            if (staged.isEmpty()) return;
            fragments.finishUnits(index::groupFragments);
            for (Map.Entry<String,Staged> document:staged.entrySet()) {
                if (cancelled()) throw new CancellationException();
                String path=document.getKey();
                MapperInput input=document.getValue().input;
                progress.operation(path,"MAPPER_PLAN");
                FileResult file=new FileResult();
                file.aliased=input.aliased;
                current.set(file);
                try {
                    container(path,input.doc,input.hash,withMyBatisDtd(input,document.getValue().units),input.reference,true);
                } catch (XMLStreamException ex) { issue(path,MapperXml.policyCode(ex)); }
                catch (CancellationException cancelledTask) { throw cancelledTask; }
                catch (RuntimeException defect) { discardFile(path,defect); }
                finally { current.remove(); }
                publishFile(file,path);
                waiting.remove(path);
                progress.done(path);
            }
        }

        private SourceContext effectiveSource(MapperInput input,String namespace,String id) {
            return effectiveSource(input.origin,input.rules,namespace,id);
        }

        private SourceContext effectiveSource(SourceContext fallback,List<SourceProfile> rules,String namespace,String id) {
            SourceContext selected=null;
            int specificity=-1;
            boolean conflict=false;
            for (SourceProfile rule:rules) {
                if (!rule.matchesStatement(namespace,id)) continue;
                int rank=rule.queryId==null?0:rule.namespace==null?1:2;
                if (rank<specificity) continue;
                SourceContext candidate=configuredSources.get(rule);
                if (rank>specificity) {
                    selected=candidate;
                    specificity=rank;
                    conflict=false;
                } else if (!selected.key.equals(candidate.key)) conflict=true;
            }
            return conflict?null:selected!=null?selected:fallback==conflictingSource?null:fallback;
        }

        private MapperXml.StatementOrigin statementOrigin(String path,MapperInput input,String namespace,String id) {
            SourceContext selected=effectiveSource(input,namespace,id);
            if (selected==input.origin && input.rules.stream().noneMatch(rule->rule.matchesStatement(namespace,id))) {
                if (!input.origin.problem.isEmpty())
                    return new MapperXml.StatementOrigin(input.origin.dialect,input.origin.engine,input.origin.problem);
                if (input.origin!=defaultSource && input.origin.dialect.dialect==req.to.dialect && !input.rules.isEmpty())
                    return new MapperXml.StatementOrigin(input.origin.dialect,input.origin.engine,"");
                return null;
            }
            if (selected==null) {
                statementContracts.put(Arrays.asList(path,id),conflictingSource.key);
                return new MapperXml.StatementOrigin(input.origin.dialect,input.origin.engine,conflictingSource.problem);
            }
            recordSource(path,id,selected);
            return new MapperXml.StatementOrigin(selected.dialect,selected.engine,selected.problem);
        }

        private synchronized void recordSource(String path,String id,SourceContext selected) {
            statementProfiles.computeIfAbsent(path,ignored->new TreeMap<>()).put(id,selected.dialect);
            statementContracts.put(Arrays.asList(path,id),selected==defaultSource?"":selected.key);
        }

        private List<UnitPlan> planBlocks(String path,String text,SourceFormat format,SourceContext fallback,
                                          List<SourceProfile> rules,ReferenceIndex.Batch symbols) {
            Map<String,SourceContext> contexts=new HashMap<>();
            FileExtractors configured=fallback.formats.getOrDefault(format,fallback.files);
            List<UnitPlan> units=configured.blocks(text,format.start,format.end,format.include,format.fragments,
                    format.lineComments,symbols,id->{
                        SourceContext selected=effectiveSource(fallback,rules,"",id);
                        if (selected==null) return null;
                        contexts.put(id,selected);
                        return selected.formats.getOrDefault(format,selected.files);
                    });
            // A block id cannot contain '/'. Independent script items append /ordinal.
            for (UnitPlan unit:units) {
                int split=unit.id.indexOf('/');
                SourceContext selected=contexts.get(split<0?unit.id:unit.id.substring(0,split));
                if (selected!=null) recordSource(path,unit.id,selected);
            }
            return units;
        }

        private List<UnitPlan> withMyBatisDtd(MapperInput input,List<UnitPlan> units) throws XMLStreamException {
            if (!req.myBatisDtdHttps || input.reference || input.aliased || !input.mapper.isMyBatisDtdDocument() ||
                    units.stream().anyMatch(unit->!unit.diagnostic.isEmpty())) return units;
            UnitPlan declaration=input.mapper.httpsDtd();
            if (declaration.diagnostic.isEmpty() && declaration.edits.isEmpty()) return units;
            List<UnitPlan> all=new ArrayList<>(units);
            all.add(declaration);
            return all;
        }

        private Set<String> mapperProducts(MapperInput mapper,Set<String> statements) {
            Set<String> products=new HashSet<>();
            String namespace=mapper.mapper.mapperNamespace();
            for (String qualified:statements) {
                SqlEngine.checkAnalysisCancellation();
                String id=namespace.isEmpty()?qualified:qualified.substring(namespace.length()+1);
                SourceContext active=effectiveSource(mapper,namespace,id);
                products.add(active==null || !active.problem.isEmpty()?null:active.product);
                if (products.size()>1 || products.contains(null)) break;
            }
            return products;
        }

        private ProviderRouting providerRouting() {
            ProviderRouting result=new ProviderRouting(req.mapperDatabaseIds);
            Map<String,MapperXml.ProviderConfiguration> configs=new TreeMap<>();
            Map<String,ResourceMatch> matches=new HashMap<>();
            for (Map.Entry<String,MapperInput> file:mapperBodies.entrySet()) {
                SqlEngine.checkAnalysisCancellation();
                MapperInput input=file.getValue();
                if (!input.mapper.isProviderConfiguration()) continue;
                MapperXml.ProviderConfiguration configuration=input.mapper.providerConfiguration();
                if (!index.reserveProviderSites(file.getKey(),configuration.resources.size())) {
                    mapperBodies.forEach((path,owner)->{
                        if (owner.mapper.isProviderConfiguration() || owner.mapper.isMapper())
                            result.unresolvedMappers.add(path);
                    });
                    return result;
                }
                configs.put(file.getKey(),configuration);
                for (String resource:configuration.resources) matches.computeIfAbsent(resource,key->new ResourceMatch());
            }
            if (configs.isEmpty() && providerFiles.isEmpty()) return result;
            Map<String,Set<String>> statements=new HashMap<>();
            Set<String> seen=new HashSet<>(),duplicateIds=new HashSet<>();
            int longest=matches.keySet().stream().mapToInt(String::length).max().orElse(0);
            mapperBodies.forEach((path,input)->{
                if (!input.mapper.isMapper()) return;
                Set<String> ids=input.mapper.statementIds();
                statements.put(path,ids);
                for (String id:ids) if (!seen.add(id)) duplicateIds.add(id);
                String actual=input.resourcePath;
                int first=Math.max(0,actual.length()-longest-1);
                for (int slash=actual.indexOf('/',first);slash>=0;slash=actual.indexOf('/',slash+1)) {
                    ResourceMatch found=matches.get(actual.substring(slash+1));
                    if (found!=null) found.add(path,result.unresolvedMappers);
                }
            });
            Map<String,MapperXml.DatabaseIds> inferred=new HashMap<>();
            Map<String,Set<String>> productsByMapper=new HashMap<>();
            Map<String,Set<String>> resourcesByConfig=new LinkedHashMap<>();
            Map<String,UnitPlan> aliases=new HashMap<>();
            Set<String> conflicts=new HashSet<>();
            if (!configs.keySet().containsAll(providerFiles)) result.unresolvedMappers.addAll(statements.keySet());
            for (Map.Entry<String,MapperXml.ProviderConfiguration> entry:configs.entrySet()) {
                SqlEngine.checkAnalysisCancellation();
                MapperInput configInput=mapperBodies.get(entry.getKey());
                MapperXml.ProviderConfiguration configuration=entry.getValue();
                Set<String> linked=new LinkedHashSet<>();
                String problem=configuration.diagnostic;
                if (configInput.aliased) problem="DATABASE_ID_PROVIDER_CONFLICT";
                for (String resource:configuration.resources) {
                    SqlEngine.checkAnalysisCancellation();
                    int[] position=configInput.doc.location(configuration.resourceOffset(resource));
                    ResourceMatch found=matches.get(resource);
                    if (found.count==1) linked.add(found.first);
                    providerReferences.add(new MigrationResult.Reference(entry.getKey(),"databaseIdProvider","MAPPER_RESOURCE",
                            position,found.count,found.count==1?found.first:"","",Collections.emptyList()));
                    if (found.count!=1 && problem.isEmpty()) problem="DATABASE_ID_RESOURCE_REQUIRED";
                }
                MapperXml.DatabaseIds ids=null;
                UnitPlan aliasPatch=null;
                if (problem.isEmpty()) {
                    Set<String> products=new HashSet<>();
                    for (String path:linked) {
                        products.addAll(productsByMapper.computeIfAbsent(path,
                                key->mapperProducts(mapperBodies.get(key),statements.get(key))));
                        if (products.size()>1 || products.contains(null)) break;
                    }
                    String sourceProduct=products.size()==1?products.iterator().next():"";
                    if (products.size()>1 || products.contains(null) || targetProduct==null) problem="DATABASE_ID_PRODUCT_EVIDENCE_CONFLICT";
                    else if (sourceProduct.isEmpty() || targetProduct.isEmpty()) problem="DATABASE_ID_PRODUCT_EVIDENCE_REQUIRED";
                    Set<String> before=problem.isEmpty()?configuration.effectiveIds(sourceProduct):Collections.emptySet();
                    Set<String> after=problem.isEmpty()?configuration.effectiveIds(targetProduct):Collections.emptySet();
                    if (problem.isEmpty() && before.size()==1 && after.isEmpty() && !configInput.reference &&
                            linked.stream().noneMatch(path->mapperBodies.get(path).reference)) {
                        try {
                            aliasPatch=configInput.mapper.preserveProviderAlias(configuration,sourceProduct,targetProduct);
                            problem=aliasPatch.diagnostic;
                            if (problem.isEmpty()) after=before;
                        } catch (XMLStreamException invalid) { problem="DATABASE_ID_PROVIDER_CONTRACT_CHANGED"; }
                    }
                    if (problem.isEmpty() && (before.size()!=1 || after.size()!=1)) problem="DATABASE_ID_PROVIDER_SELECTION_REQUIRED";
                    if (problem.isEmpty()) try { ids=new MapperXml.DatabaseIds(before.iterator().next(),after.iterator().next()); }
                    catch (IllegalArgumentException invalid) { problem="DATABASE_ID_PROVIDER_MAPPING_REQUIRED"; }
                }
                if (ids!=null) {
                    resourcesByConfig.put(entry.getKey(),linked);
                    for (String path:linked) {
                        MapperXml.DatabaseIds previous=inferred.putIfAbsent(path,ids);
                        if (previous!=null) {
                            if (!previous.equals(ids)) conflicts.add(path);
                            continue;
                        }
                        if (mapperBodies.get(path).aliased) conflicts.add(path);
                        for (String id:statements.get(path)) {
                            SqlEngine.checkAnalysisCancellation();
                            MapperXml.DatabaseIds manual=req.mapperDatabaseIds.get(id);
                            if (duplicateIds.contains(id) || manual!=null && !manual.equals(ids)) {
                                conflicts.add(path);
                                break;
                            }
                        }
                    }
                    if (aliasPatch!=null && !aliasPatch.edits.isEmpty()) aliases.put(entry.getKey(),aliasPatch);
                } else result.unresolvedMappers.addAll(linked);
                result.configurations.put(entry.getKey(),UnitPlan.declaration("databaseIdProvider",configuration.offset,problem));
            }
            // A shared resource can connect arbitrarily many provider configurations.
            // Close the affected component before publishing any alias or statement ID.
            result.unresolvedMappers.addAll(conflicts);
            Set<String> blocked=new HashSet<>();
            if (!result.unresolvedMappers.isEmpty()) {
                Map<String,List<String>> owners=new HashMap<>();
                resourcesByConfig.forEach((config,linked)->{
                    for (String path:linked) {
                        SqlEngine.checkAnalysisCancellation();
                        owners.computeIfAbsent(path,key->new ArrayList<>()).add(config);
                    }
                });
                Deque<String> pending=new ArrayDeque<>(result.unresolvedMappers);
                while (!pending.isEmpty()) {
                    SqlEngine.checkAnalysisCancellation();
                    for (String config:owners.getOrDefault(pending.removeFirst(),Collections.emptyList())) {
                        if (!blocked.add(config)) continue;
                        for (String path:resourcesByConfig.get(config)) {
                            SqlEngine.checkAnalysisCancellation();
                            if (result.unresolvedMappers.add(path)) pending.addLast(path);
                        }
                    }
                }
            }
            resourcesByConfig.forEach((config,linked)->{
                SqlEngine.checkAnalysisCancellation();
                if (blocked.contains(config)) {
                    result.configurations.put(config,UnitPlan.declaration("databaseIdProvider",
                            configs.get(config).offset,"DATABASE_ID_PROVIDER_CONFLICT"));
                } else if (aliases.containsKey(config)) {
                    linked.add(config);
                    index.groupFiles(linked);
                    result.configurations.put(config,aliases.get(config));
                }
            });
            inferred.forEach((path,ids)->{
                if (!result.unresolvedMappers.contains(path)) for (String id:statements.get(path)) result.statements.putIfAbsent(id,ids);
            });
            return result;
        }
        List<MigrationResult.Reference> references=Collections.emptyList();
        MigrationResult result(String sql) throws IOException {
            if (MigrationResult.expired(schemaDeadline))
                diagnostic(new Diagnostic("SCHEMA_SNAPSHOT_EXPIRED","<scope>","","",0));
            MigrationProgress snapshot=progress.verifying?progress.analysisSnapshot():progress.finish();
            if (!progress.verifying) for (String code:progress.finishDelivery())
                problems.add(new Diagnostic(code,"<progress>","","",0));
            return new MigrationResult(entries,problems,sql,configurationHash,scope,types,snapshot,references,index.fileComponents(),index.fragmentPeers(),observedIdentity,directories,
                    retainPayload?req:null,payloadMissing,schemaHashes,schemaIdentities,schemaDeadline,fileProfiles,statementProfiles,fileModules,
                    req.from,req.to,req.limits,analysis,req.outputDirectory);
        }
        final List<InputFile> inventory=new ArrayList<>();
        final Map<Future<FileResult>,InputFile> tasks=new IdentityHashMap<>();
        final ThreadLocal<FileResult> current=new ThreadLocal<>();
        private static final class FileResult {
            // Aliases still contribute evidence, but cannot own a patch.
            private boolean aliased,payloadMissing;
            private long reserved;
            private MapperXml deferred;
            private MapperInput pendingMapper;
            void defer(MapperXml mapper) {
                if (deferred!=null || mapper==null) throw new IllegalStateException("MAPPER_PLAN_OWNERSHIP_CONFLICT");
                deferred=mapper;
            }
            final Map<String,List<String>> allocationSources=new LinkedHashMap<>();
            final Set<String> heldScriptEdits=new HashSet<>();
            final List<MigrationResult.Entry> entries=new ArrayList<>();
            final List<Diagnostic> diagnostics=new ArrayList<>();
        }
        private void entry(MigrationResult.Entry item) {
            FileResult file=current.get();
            if (file!=null) file.entries.add(item);
            else { entries.add(item); progress.count(item); }
        }
        private void diagnostic(Diagnostic problem) {
            FileResult file=current.get();
            if (file!=null) file.diagnostics.add(problem);
            else { problems.add(problem); progress.error(problem.path,problem.code); }
        }
        private FileResult process(InputFile input) {
            String key=input.key;
            FileResult file=new FileResult();
            file.aliased=input.aliased;
            current.set(file);
            boolean completed=false;
            try {
                progress.begin(key);
                if (cancelled()) issue(key,"CANCELLED");
                else inspect(input,file);
                completed=true;
            } finally {
                current.remove();
                if (!completed) discardPending(file);
            }
            // Future completion transfers ownership to the coordinator. Do
            // not publish half a worker result, even if the task is cancelled.
            return file;
        }
        private void publishFile(FileResult file,String key) {
            payloadMissing|=file.payloadMissing;
            boolean aliased=file.aliased && file.pendingMapper==null;
            int delivered=0;
            for (MigrationResult.Entry item:file.entries) {
                batchCheckpoint(delivered++);
                entry(aliased?item.withoutEdits("REVIEW_REQUIRED"):item);
            }
            for (Map.Entry<String,List<String>> link:file.allocationSources.entrySet())
                for (String producer:link.getValue()) {
                    batchCheckpoint(delivered++);
                    index.linkStatements(key,link.getKey(),producer,file.heldScriptEdits);
                }
            if (aliased) diagnostic(new Diagnostic("SOURCE_FILE_IDENTITY_CONFLICT",key,"","",0));
            for (Diagnostic problem:file.diagnostics) {
                batchCheckpoint(delivered++);
                diagnostic(problem);
            }
        }
        private static final class InputFile {
            final SourceScope.Root root;
            final Path file;
            final BasicFileAttributes attributes;
            final String key,relative;
            boolean aliased;
            String discoveryFailure;
            // Discovery failures and oversized files never allocate a read
            // buffer. Their logical size must not drain the worker window.
            long readReservation(int maxFileBytes) {
                long size=attributes.size();
                return discoveryFailure==null && size>0 && size<=maxFileBytes?size:0;
            }
            final WriteSet.Directory parent;
            InputFile(SourceScope.Root root,Path file,BasicFileAttributes attributes,WriteSet.Directory parent) {
                this.parent=parent;
                this.root=root; this.file=file; this.attributes=attributes;
                relative=root.relative(file);
                key=root.key(file);
            }
        }
        private long visitedFiles,visitedDirectories;
        private boolean discoveryLimited;
        // Bound admitted source bytes as well as task count. A single larger file
        // runs alone. The coordinator is the sole owner of both reservations.
        private final long inputWindow=Math.max(1,Runtime.getRuntime().maxMemory()/64);
        private long reservedBytes;
        final boolean retainPayload;
        private static final long PAYLOAD_LIMIT=32L*1024*1024;
        private long retainedCharacters;
        private boolean payloadMissing;

        // Charge a file atomically. Only a published omission invalidates a
        // write plan. Aborted workers return their reservations before exit.
        private synchronized boolean reserve(FileResult owner,long count) {
            if (count>PAYLOAD_LIMIT-retainedCharacters) {
                owner.payloadMissing=true;
                return false;
            }
            retainedCharacters+=count;
            owner.reserved+=count;
            return true;
        }

        private void discardPending(FileResult file) {
            file.entries.clear();
            file.allocationSources.clear();
            file.heldScriptEdits.clear();
            file.diagnostics.clear();
            file.pendingMapper=null;
            file.deferred=null;
            file.payloadMissing=false;
            if (file.reserved!=0) synchronized (this) {
                retainedCharacters-=file.reserved;
                file.reserved=0;
            }
        }
        private final List<String> rejectedRoots=new ArrayList<>();

        Job(MigrationRequest req,boolean analysis,ProgressTracker progress,boolean retainPayload) throws IOException {
            this.req=req; this.analysis=analysis;
            this.retainPayload=retainPayload;
            this.progress=progress;
            scope=new SourceScope(req.sources,req.referenceRoots,req.exclude,req.limits.maxDepth,req.cancelled,rejectedRoots);
            List<String> evidence=new ArrayList<>(Arrays.asList(req.from.dialect.id(),req.from.version,
                    req.to.dialect.id(),req.to.version,req.encoding==null?"auto":req.encoding.name(),
                    String.join(",",req.extensions),Boolean.toString(req.restrictExtensions)));
            for (String rejected:rejectedRoots) evidence.add("nonlocal "+rejected);
            Path excluded=PlanVerifier.outputExclusion(scope,req.outputDirectory);
            if (excluded!=null) evidence.add("excluded output "+excluded);
            if (req.from.recursionLimit!=null) evidence.add("source recursion limit "+req.from.recursionLimit);
            if (req.to.recursionLimit!=null) evidence.add("target recursion limit "+req.to.recursionLimit);
            if (req.from.statementClockConfirmed) evidence.add("source statement clock confirmed");
            if (req.to.statementClockConfirmed) evidence.add("target statement clock confirmed");
            if (req.from.textWidth!=DialectProfile.TextWidth.UNCONFIRMED) evidence.add("source text width "+req.from.textWidth.name());
            if (req.to.textWidth!=DialectProfile.TextWidth.UNCONFIRMED) evidence.add("target text width "+req.to.textWidth.name());
            if (req.from.gregorianWeekStart!=null) evidence.add("source Gregorian week start "+req.from.gregorianWeekStart.name());
            if (req.to.gregorianWeekStart!=null) evidence.add("target Gregorian week start "+req.to.gregorianWeekStart.name());
            if (req.from.sessionHash!=null) evidence.add("source session "+req.from.sessionHash);
            if (req.to.sessionHash!=null) evidence.add("target session "+req.to.sessionHash);
            if (req.from.backslash!=DialectProfile.Backslash.UNKNOWN) evidence.add("source string backslash "+req.from.backslash);
            if (req.to.backslash!=DialectProfile.Backslash.UNKNOWN) evidence.add("target string backslash "+req.to.backslash);
            if (req.scriptTransactions) evidence.add("script-owned transactions");
            if (req.myBatisDtdHttps) evidence.add("MyBatis standard HTTPS DTD");
            SchemaCatalog originalSchema=schemaInput(req.sourceSchema,req.from,evidence,"<source-schema>");
            requireActive();
            SchemaCatalog targetSchema=schemaInput(req.targetSchema,req.to,evidence,"<target-schema>");
            if (!req.fromJdbcProduct.isEmpty() || !req.toJdbcProduct.isEmpty())
                evidence.add(new com.google.gson.Gson().toJson(Arrays.asList("jdbc-products",req.fromJdbcProduct,req.toJdbcProduct)));
            targetProduct=productName(targetSchema,req.toJdbcProduct);
            String baseDialect=req.from.contextId();
            String baseKey=baseDialect+"\n"+absoluteSchema(req.sourceSchema)+"\n"+req.objectMappings.fingerprint();
            defaultSource=new SourceContext(req.from,originalSchema,targetSchema,req.objectMappings,req,baseKey,"");
            conflictingSource=new SourceContext(defaultSource);
            Map<String,SourceContext> contexts=new HashMap<>();
            Map<SourceProfile,SourceContext> profiles=new LinkedHashMap<>();
            req.sourceProfiles.forEach((rule,mappings)->{
                if (cancelled()) return;
                boolean sameDialect=rule.usesDefaultContext(req);
                Path scopedSchema=rule.effectiveSchema(req);
                String key=rule.dialect.contextId()+"\n"+absoluteSchema(scopedSchema)+"\n"+mappings.fingerprint();
                evidence.add(new com.google.gson.Gson().toJson(Arrays.asList(rule.files.pattern,Objects.toString(rule.root,""),
                        rule.namespace,rule.queryId,key)));
                SourceContext context=key.equals(baseKey)?defaultSource:contexts.computeIfAbsent(key,ignored->{
                    if (sameDialect && absoluteSchema(scopedSchema).equals(absoluteSchema(req.sourceSchema)))
                        return new SourceContext(rule.dialect,originalSchema,targetSchema,mappings,req,key,"");
                    return sourceContext(rule.dialect,scopedSchema,targetSchema,mappings,key,evidence);
                });
                profiles.put(rule,context);
            });
            requireActive();
            configuredSources=Collections.unmodifiableMap(profiles);
            for (SourceProfile rule:profiles.keySet()) if (rule.root!=null)
                moduleRoots.computeIfAbsent(rule.root,path->"module-"+FileInput.hash(
                        path.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            parsedSchemas.clear();
            failedProfileSchemas.clear();
            if (!retainPayload && !progress.verifying) {
                schemaHashes.clear();
                schemaIdentities.clear();
            }
            String mappingFingerprint=req.objectMappings.fingerprint();
            if (!mappingFingerprint.isEmpty()) evidence.add("object mappings "+mappingFingerprint);
            Limits l=req.limits;
            evidence.add(Arrays.asList(l.threads,l.maxFiles,l.maxFileBytes,l.maxDepth,l.maxParseDepth,l.maxVariants,
                    // Preserve the legacy default-limit fingerprint used by existing plans.
                    l.statementTimeoutSeconds,30,100000,268435456).toString());
            for (RelativeGlob glob:req.include) evidence.add("include "+glob.pattern);
            for (RelativeGlob glob:req.exclude) evidence.add("exclude "+glob.pattern);
            SortedSet<String> encodings=new TreeSet<>();
            req.fileEncodings.forEach((glob,charset)->encodings.add("encoding "+glob.pattern.length()+" "+glob.pattern+" "+
                    (charset==null?"auto":charset.name())));
            evidence.addAll(encodings);
            req.mapperCollectionBounds.forEach((statement,values)->values.forEach((collection,max)->
                    evidence.add("mapper bound "+statement.length()+" "+statement+" "+collection+" "+max)));
            req.mapperDatabaseIds.forEach((statement,ids)->evidence.add(
                    "mapper databaseId "+statement.length()+" "+statement+" "+ids.source+" "+ids.target));
            if (scope.multiple) {
                for (String path:scope.sources) evidence.add("work "+path.length()+" "+path);
                for (String path:scope.references) evidence.add("reference "+path.length()+" "+path);
            }
            if (!req.formats.isEmpty()) {
                com.google.gson.Gson json=new com.google.gson.Gson();
                for (SourceFormat format:req.formats) {
                    requireActive();
                    evidence.add(json.toJson(Arrays.asList("source-format",format.files.pattern,format.kind,
                            format.start,format.end,new TreeSet<>(format.keys),
                            format.parameters==null?null:format.parameters.fingerprint(),
                            format.include,new TreeSet<>(format.fragments),new TreeMap<>(format.lineComments))));
                }
            }
            // Keep the default plan representation. Use an explicit envelope
            // when a field contains the legacy record separator.
            boolean multiline=evidence.stream().anyMatch(field->field.indexOf('\n')>=0 || field.indexOf('\r')>=0);
            configurationHash=FileInput.hashUtf8Checked(writer->{
                if (multiline) {
                    writer.write("configuration-json\n");
                    new com.google.gson.Gson().toJson(evidence,writer);
                } else {
                    for (int i=0;i<evidence.size();i++) {
                        if ((i&255)==0) requireActive();
                        if (i!=0) writer.write('\n');
                        writer.write(evidence.get(i));
                    }
                }
            });
        }

        // Keep unvalidated aliases distinct until schema() checks discarded path components.
        private static String absoluteSchema(Path path) { return path==null?"":path.toAbsolutePath().toString(); }

        private SourceContext sourceContext(DialectProfile dialect,Path schema,SchemaCatalog target,ObjectMappings mappings,
                                            String key,List<String> evidence) {
            SchemaCatalog input=SchemaCatalog.empty();
            String problem="";
            String schemaKey=dialect.contextId()+"\n"+absoluteSchema(schema);
            List<String> previous=failedProfileSchemas.get(schemaKey);
            if (previous!=null) {
                evidence.addAll(previous);
                return new SourceContext(dialect,input,target,mappings,req,key,previous.get(previous.size()-1));
            }
            int start=evidence.size();
            try { input=schema(schema,dialect,evidence,null); }
            catch (IOException | RuntimeException invalid) {
                problem=schemaProblem(invalid,"SOURCE_PROFILE_SCHEMA_INVALID");
                evidence.add(problem);
                failedProfileSchemas.put(schemaKey,new ArrayList<>(evidence.subList(start,evidence.size())));
                if (invalid instanceof SchemaCatalog.DeclarationProblem || "SCHEMA_ANALYSIS_INTERNAL_FAILURE".equals(problem)) {
                    schemaFailure(profileSchemaId(++profileSchemaFailures),problem,invalid);
                }
            }
            return new SourceContext(dialect,input,target,mappings,req,key,problem);
        }

        private static String profileSchemaId(int number) {
            return number==1?"<profile-schema>":"<profile-schema-"+number+">";
        }

        private SchemaCatalog schema(Path path,DialectProfile profile,List<String> evidence,String schemaId) throws IOException {
            if (path==null) { evidence.add(""); return SchemaCatalog.empty(); }
            Path absolute=FileInput.checkedAbsolute(path);
            String profileKey=profile.contextId();
            Map<String,SchemaCatalog> cache=parsedSchemas.computeIfAbsent(absolute,ignored->new HashMap<>());
            SchemaCatalog cached=cache.get(profileKey);
            if (cached!=null) {
                evidence.add(schemaHashes.get(absolute));
                return cached;
            }
            try {
                WriteSet.requireActive(req.cancelled);
                if (FileInput.linkedParent(absolute)) throw new IOException("SOURCE_LINK");
                WriteSet.SchemaIdentity anchor=schemaIdentities.get(absolute);
                if (anchor==null) anchor=new WriteSet.SchemaIdentity(absolute);
                BasicFileAttributes identity=anchor.current(absolute);
                byte[] bytes=WriteSet.unchanged(absolute,FileInput.MAX_BYTES,identity,this::cancelled);
                anchor.current(absolute);
                schemaIdentities.putIfAbsent(absolute,anchor);
                String hash=FileInput.hash(bytes);
                evidence.add(hash);
                String previous=schemaHashes.putIfAbsent(absolute,hash);
                if (previous!=null && !previous.equals(hash))
                    throw new InvalidInput("SCHEMA_SNAPSHOT_CHANGED");
                SourceDocument document=SourceDocument.decode(bytes,null);
                boolean snapshot=MigrationRequest.isSchemaSnapshot(path);
                String owner=schemaId==null?profileSchemaId(profileSchemaFailures+1):schemaId;
                // Publish only after the whole catalog has parsed. Do not retain an exception
                // stack per dependent statement while processing a long declaration chain.
                List<Diagnostic> dependencies=new ArrayList<>();
                SchemaCatalog catalog=SchemaCatalog.read(document.text,profile,snapshot,this::cancelled,req.limits,
                        issue->dependencies.add(new Diagnostic(issue.getMessage(),owner,"",document.location(issue.offset),
                                issue.subject,issue.flow,"")));
                if (!dependencies.isEmpty()) {
                    if (schemaId==null) profileSchemaFailures++;
                    entry(new MigrationResult.Entry(owner,"","REVIEW_REQUIRED",""));
                    for (Diagnostic issue:dependencies) {
                        requireActive();
                        diagnostic(issue);
                    }
                }
                if (catalog.validUntil.isBefore(schemaDeadline)) schemaDeadline=catalog.validUntil;
                cache.put(profileKey,catalog);
                return catalog;
            } catch (IOException problem) {
                if (FileInput.hasCode(problem,"SOURCE_CHANGED"))
                    throw new InvalidInput("SCHEMA_SNAPSHOT_CHANGED");
                throw problem;
            }
        }
        private SchemaCatalog schemaInput(Path path,DialectProfile profile,List<String> evidence,String id) {
            try { return schema(path,profile,evidence,id); }
            catch (IOException | RuntimeException ex) {
                String code=schemaProblem(ex,ex instanceof IOException?"SCHEMA_READ_FAILED":"SCHEMA_INPUT_INVALID");
                evidence.add(code);
                schemaFailure(id,code,ex);
                return SchemaCatalog.empty();
            }
        }

        private void schemaFailure(String id,String code,Exception failure) {
            entry(new MigrationResult.Entry(id,"","FAILED",""));
            if (failure instanceof SchemaCatalog.DeclarationProblem) {
                SchemaCatalog.DeclarationProblem ddl=(SchemaCatalog.DeclarationProblem)failure;
                diagnostic(new Diagnostic(code,id,"",new int[]{ddl.line,ddl.column},ddl.subject,ddl.valueFlow,""));
            } else {
                String signature="SCHEMA_ANALYSIS_INTERNAL_FAILURE".equals(code)?workerSignature(failure):"";
                diagnostic(new Diagnostic(code,id,"","",0,signature,""));
            }
        }

        private static String schemaProblem(Exception ex,String fallback) {
            if (ex instanceof CancellationException || ex instanceof InterruptedIOException ||
                    ex instanceof java.nio.channels.ClosedByInterruptException ||
                    FileInput.hasCode(ex,"CANCELLED") ||
                    ex.getClass()==IllegalArgumentException.class && "CANCELLED".equals(ex.getMessage()))
                throw new CancellationException();
            if (ex instanceof SecurityException) return "SCHEMA_READ_FAILED";
            if (ex instanceof SchemaCatalog.DeclarationProblem) return ex.getMessage();
            if (ex instanceof NumberFormatException || ex instanceof RuntimeException && !(ex instanceof IllegalArgumentException))
                return "SCHEMA_ANALYSIS_INTERNAL_FAILURE";
            if (ex instanceof IllegalArgumentException && Arrays.asList("JSON_DOCUMENT_VALUE_LIMIT","JSON_DOCUMENT_DEPTH_LIMIT","PARSE_DEPTH_LIMIT","SQL_PARSE_TIME_LIMIT","SQL_PARSER_WORKER_LIMIT","TOKEN_LIMIT",
                    "SYNONYM_TARGET_CONTRACT_REQUIRED","CHARACTER_EMPTY_NULL_CONFLICT","CHARACTER_KEY_TYPE_REQUIRED",
                    "DDL_INDEX_ENVIRONMENT_REQUIRED","DDL_INDEX_FILTER_EVIDENCE_REQUIRED",
                    "DDL_INDEX_NAME_EVIDENCE_REQUIRED","DDL_INDEX_UNIQUE_EVIDENCE_REQUIRED",
                    "DML_UPSERT_KEY_REQUIRED","DML_UPSERT_OBSERVATION_REQUIRED",
                    "DDL_KEY_COLUMN_REQUIRED","SCHEMA_PRIMARY_KEY_CONFLICT","DDL_COLUMN_TYPE_REQUIRED",
                    "SCHEMA_PRIMARY_KEY_CONTRACT_REQUIRED","SCHEMA_UNIQUE_KEY_CONTRACT_REQUIRED",
                    "SCHEMA_DEFAULT_EVIDENCE_CONFLICT","SCHEMA_INTEGER_FIELD_INVALID",
                    "FUNCTION_PARAMETER_CONTRACT_REQUIRED","FUNCTION_NUMERIC_RANGE_INVALID",
                    "FUNCTION_NUMERIC_ARGUMENT_INVALID","PROCEDURE_NUMERIC_ARGUMENT_INVALID",
                    "CIVIL_ROUTINE_RANGE_INVALID","CLOCK_TIME_RANGE_INVALID",
                    "FUNCTION_DEFAULT_CONTRACT_REQUIRED","FUNCTION_DEFAULT_PROFILE_REQUIRED",
                    "PROCEDURE_CALL_CONTRACT_REQUIRED",
                    "SCHEMA_FOREIGN_KEY_CONTRACT_REQUIRED","SCHEMA_TYPE_DIMENSION_CONFLICT",
                    "SCHEMA_TEXT_DEFAULT_RANGE_REQUIRED","SCHEMA_TEXT_DOMAIN_CONFLICT","SCHEMA_SEQUENCE_CONFLICT",
                    "JSON_DUPLICATE_KEY_REQUIRED","JSON_UNICODE_REQUIRED").contains(ex.getMessage()))
                return ex.getMessage();
            if (ex instanceof IllegalArgumentException && ex.getMessage()!=null &&
                    ex.getMessage().matches("SCHEMA_(?:RELATION_KIND_CONFLICT|COLUMN_CATALOG_CONFLICT|(?:CIVIL|CHARACTER)_DOMAIN_CONFLICT|IDENTIFIER_REQUIRED|DROP_CONTRACT_REQUIRED|SNAPSHOT_(CHANGED|HASH_MISMATCH|TIME_INVALID|FUTURE|EXPIRED)|JDBC_(SESSION_ATTRIBUTE_MISMATCH|PRODUCT_MISMATCH|PRODUCT_UNCONFIRMED|PROFILE_MISMATCH|VERSION_UNCONFIRMED|PATCH_VERSION_UNCONFIRMED)|NUMERIC_DEFAULT_(EVIDENCE|RANGE)_REQUIRED|COLUMN_DOMAIN_EVIDENCE_REQUIRED|SEARCH_PATH_(REQUIRED|CONFLICT))"))
                return ex.getMessage();
            return fallback;
        }

        void scan(JsmSession owner) throws IOException {
            ThreadFactory factory=Executors.defaultThreadFactory();
            int parallelism=(int)Math.min(req.limits.threads,Math.max(1L,Runtime.getRuntime().maxMemory()/(64L<<20)));
            ThreadPoolExecutor pool=new ThreadPoolExecutor(parallelism,parallelism,0L,TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(parallelism*2),task->{
                        Thread worker=factory.newThread(owner.ownedWorker(SqlEngine.analysisWorker(task,this::cancelled)));
                        worker.setDaemon(true);
                        return worker;
                    });
            CompletionService<FileResult> workers=new ExecutorCompletionService<>(pool);
            IOException aborted=null;
            try {
                for (String rejected:rejectedRoots) {
                    requireActive();
                    progress.incompleteInventory();
                    issue(rejected,"LOCAL_PATH_REQUIRED");
                }
                for (SourceScope.Root root:scope.roots) {
                    requireActive();
                    if (!root.problem.isEmpty()) { progress.incompleteInventory(); issue(root.key(root.input),root.problem); continue; }
                    try { walk(root); }
                    catch (InterruptedIOException ex) { throw ex; }
                    catch (IOException | SecurityException ex) { progress.incompleteInventory(); issue(root.key(root.input),FileInput.readFailure(ex)); }
                    requireActive();
                    if (discoveryLimited) break;
                }
                uniqueInputs();
                progress.analysis(inventory.size());
                for (InputFile input:inventory) {
                    requireActive();
                    long bytes=input.readReservation(req.limits.maxFileBytes);
                    while (!tasks.isEmpty() && (tasks.size()>=parallelism*2 || bytes>inputWindow-reservedBytes)) {
                        complete(workers);
                        requireActive();
                    }
                    progress.admit(input.key);
                    Future<FileResult> task=workers.submit(()->process(input));
                    tasks.put(task,input);
                    reservedBytes+=bytes;
                }
                inventory.clear();
                while (!tasks.isEmpty()) complete(workers);
            } catch (IOException failure) {
                aborted=failure;
                throw failure;
            } finally {
                if (!tasks.isEmpty()) stopping=true;
                pool.shutdownNow();
                boolean interrupted=Thread.interrupted();
                try {
                    long start=System.nanoTime();
                    long grace=TimeUnit.SECONDS.toNanos(Math.min(5,req.limits.statementTimeoutSeconds));
                    while (!pool.isTerminated() && System.nanoTime()-start<grace) {
                        try { pool.awaitTermination(100,TimeUnit.MILLISECONDS); }
                        catch (InterruptedException signal) { interrupted=true; }
                    }
                    // Preserve concurrent worker failures without attaching private exception messages.
                    if (!pool.isTerminated() && aborted!=null)
                        aborted.addSuppressed(new WorkerDiagnostic("WORKER_SHUTDOWN_TIMEOUT"));
                    for (Future<FileResult> task:tasks.keySet()) if (task.isDone() && !task.isCancelled()) {
                        try { task.get(); }
                        catch (ExecutionException failure) {
                            Throwable cause=failure.getCause();
                            if (cause instanceof Error) throw (Error)cause;
                            if (aborted!=null && !workerCancelled(cause))
                                aborted.addSuppressed(new WorkerDiagnostic("WORKER_INTERNAL_FAILURE-"+workerSignature(cause)));
                        } catch (InterruptedException signal) { interrupted=true; }
                    }
                } finally {
                    tasks.clear();
                    if (interrupted) Thread.currentThread().interrupt();
                }
            }
            requireActive();
            try {
                SqlEngine.analysisWorker(this::resolveReferences,this::cancelled).run();
            } catch (CancellationException cancelledTask) {
                throw new InterruptedIOException("CANCELLED");
            }
            requireActive();
            if (!alreadyTarget.isEmpty()) for (int i=0;i<entries.size();i++) {
                batchCheckpoint(i);
                MigrationResult.Entry entry=entries.get(i);
                if (alreadyTarget.contains(entry.path) && entry.status.equals("REFERENCE_ONLY"))
                    entries.set(i,entry.withoutEdits("ALREADY_TARGET"));
            }

            reconcileInventory();
            order(entries,Comparator.comparing((MigrationResult.Entry e)->e.path).thenComparing(e->e.queryId));
            order(problems,Comparator.comparing((Diagnostic d)->d.path).thenComparingInt(d->d.line).thenComparingInt(d->d.column)
                    .thenComparing(d->d.queryId).thenComparing(d->d.code).thenComparing(d->d.group).thenComparing(d->d.valueFlow)
                    .thenComparing(d->d.fragmentLocation,Comparator.nullsFirst(Comparator.naturalOrder())));
        }

        private boolean reconcileInventory() {
            for (String path:progress.reconcile(entries,this::checkCancellation))
                issue(path,"FILE_INVENTORY_INTERNAL_FAILURE");
            for (String path:progress.sqlConflicts) issue(path,"SQL_INVENTORY_INTERNAL_FAILURE");
            if (progress.sqlConflict && progress.sqlConflicts.isEmpty())
                issue(req.sql==null?"<scope>":"<sql>","SQL_INVENTORY_INTERNAL_FAILURE");
            return progress.reconciled && !progress.sqlConflict;
        }

        // On providers without file keys, a vanished earlier candidate must
        // not poison every later file in the same timestamp and size bucket.
        private InputFile findAlias(List<InputFile> candidates,InputFile file) throws IOException {
            int comparisons=0;
            for (Iterator<InputFile> it=candidates.iterator();it.hasNext();) {
                InputFile candidate=it.next();
                if ((comparisons++ & 63)==0) requireActive();
                try {
                    if (Files.isSameFile(candidate.file,file.file)) return candidate;
                } catch (InterruptedIOException stopped) {
                    throw stopped;
                } catch (IOException | SecurityException comparison) {
                    requireActive();
                    try {
                        FileInput.checkIdentity(candidate.attributes,FileInput.identity(candidate.file));
                    } catch (InterruptedIOException stopped) {
                        throw stopped;
                    } catch (IOException | SecurityException changed) {
                        requireActive();
                        candidate.discoveryFailure=FileInput.readFailure(changed);
                        progress.incompleteInventory();
                        it.remove();
                        continue;
                    }
                    // The earlier candidate is still valid. Do not admit an
                    // unconfirmed second path into the writable inventory.
                    throw comparison;
                }
            }
            return null;
        }

        private void uniqueInputs() throws InterruptedIOException {
            order(inventory,Comparator.comparing(input->input.key));
            Map<Object,InputFile> identities=new HashMap<>();
            Map<List<Object>,List<InputFile>> possible=new HashMap<>();
            // Compact once. Removing many aliases from an ArrayList while
            // walking it would shift the remaining files on every rejection.
            int retained=0;
            for (int read=0;read<inventory.size();read++) {
                requireActive();
                InputFile file=inventory.get(read),alias=null;
                Object key=file.attributes.fileKey();
                if (key!=null) alias=identities.putIfAbsent(key,file);
                else {
                    List<Object> signature=Arrays.asList(file.attributes.size(),file.attributes.creationTime(),file.attributes.lastModifiedTime());
                    List<InputFile> group=possible.computeIfAbsent(signature,k->new ArrayList<>());
                    try {
                        alias=findAlias(group,file);
                    } catch (InterruptedIOException stopped) {
                        throw stopped;
                    } catch (IOException | SecurityException ex) {
                        progress.incompleteInventory();
                        issue(file.key,FileInput.readFailure(ex)); continue;
                    }
                    if (alias==null) group.add(file);
                }
                if (alias!=null) {
                    alias.aliased=true;
                    issue(file.key,"SOURCE_FILE_IDENTITY_CONFLICT");
                    continue;
                }
                if (retained!=read) inventory.set(retained,file);
                retained++;
            }
            inventory.subList(retained,inventory.size()).clear();
        }

        private void walk(SourceScope.Root root) throws IOException {
            Path input=root.input;
            if (req.outputDirectory!=null && input.startsWith(req.outputDirectory)) {
                progress.incompleteInventory();
                issue(root.key(input),"SOURCE_OUTPUT_SCOPE_CONFLICT");
                return;
            }
            Files.walkFileTree(input,Collections.emptySet(),req.limits.maxDepth,new SimpleFileVisitor<Path>() {
                private final Deque<WriteSet.Directory> ancestors=new ArrayDeque<>();
                private FileVisitResult changedRoot() {
                    progress.incompleteInventory();
                    issue(root.key(input),"SOURCE_CHANGED");
                    return FileVisitResult.TERMINATE;
                }
                public FileVisitResult preVisitDirectory(Path dir,BasicFileAttributes attr) {
                    if (dir.equals(input) && !root.matchesInput(attr)) return changedRoot();
                    if (cancelled()) return FileVisitResult.TERMINATE;
                    if (dir.equals(req.outputDirectory)) return skip("OUTPUT_DIRECTORY");
                    if (!dir.equals(input)) {
                        if (SourceScope.skippedDirectory(dir)) return skip("DEFAULT_DIRECTORY");
                        if (root.excluded(dir,req.exclude)) return skip("EXCLUDED_DIRECTORY");
                    }
                    FileVisitResult decision=check(dir,attr);
                    if (decision==FileVisitResult.CONTINUE) {
                        WriteSet.Directory snapshot=new WriteSet.Directory(root,attr,ancestors.peek());
                        ancestors.push(snapshot);
                        if (retainPayload || progress.verifying) directories.put(dir,snapshot);
                    }
                    return decision;
                }
                private FileVisitResult skip(String cause) {
                    progress.skip(cause);
                    return FileVisitResult.SKIP_SUBTREE;
                }
                public FileVisitResult visitFile(Path file,BasicFileAttributes attr) throws IOException {
                    if (file.equals(input) && !root.matchesInput(attr)) return changedRoot();
                    if (cancelled()) return FileVisitResult.TERMINATE;
                    if (file.equals(req.outputDirectory)) return skip("OUTPUT_DIRECTORY");
                    if (SourceScope.protectedName(file)) return skip("PROTECTED_ENTRY");
                    if (attr.isDirectory()) {
                        if (scope.coveredDirectory(root,file,attr)) return FileVisitResult.CONTINUE;
                        if (SourceScope.skippedDirectory(file)) return skip("DEFAULT_DIRECTORY");
                        if (root.excluded(file,req.exclude)) return skip("EXCLUDED_DIRECTORY");
                    }
                    FileVisitResult result=check(file,attr);
                    if (result!=FileVisitResult.CONTINUE) return result;
                    if (!attr.isRegularFile()) {
                        if (attr.isDirectory()) progress.incompleteInventory();
                        issue(root.key(file),attr.isDirectory() ? "DIRECTORY_DEPTH_LIMIT" : "NON_REGULAR_FILE");
                    } else {
                        WriteSet.Directory parent=ancestors.peek();
                        if (parent==null) {
                            if (!file.equals(input) || file.getParent()==null) return changedRoot();
                            parent=new WriteSet.Directory(root,Files.readAttributes(file.getParent(),
                                    BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS));
                        }
                        InputFile discovered=new InputFile(root,file,attr,parent);
                        String reason=req.exclusion(root,discovered.relative,file);
                        if (reason==null) {
                            inventory.add(discovered);
                            if (retainPayload || progress.verifying) observedIdentity.put(discovered.key,attr);
                            progress.discover(discovered.key);
                        } else {
                            progress.skip(reason);
                            if (scope.explicitlyRequested(file)) issue(discovered.key,"SOURCE_EXCLUDED_BY_RULE");
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path dir,IOException failure) throws IOException {
                    ancestors.pop();
                    // SimpleFileVisitor rethrows late iteration errors by default,
                    // which would skip the remaining siblings under this root.
                    if (failure!=null) return unreadable(dir,failure);
                    return cancelled()?FileVisitResult.TERMINATE:FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFileFailed(Path file,IOException failure) throws IOException {
                    if (!withinBudget(file,false)) return FileVisitResult.TERMINATE;
                    return unreadable(file,failure);
                }
                private FileVisitResult unreadable(Path path,IOException failure) throws IOException {
                    requireActive();
                    if (failure instanceof java.nio.channels.ClosedByInterruptException) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException("CANCELLED");
                    }
                    progress.incompleteInventory();
                    issue(root.key(path),FileInput.readFailure(failure));
                    return FileVisitResult.CONTINUE;
                }
                private boolean withinBudget(Path file,boolean directory) {
                    if (cancelled()) return false;
                    // A one-file selection must have the same capacity when
                    // the file is reached through its containing directories.
                    discoveryLimited=directory?++visitedDirectories>Math.max(100000,req.limits.maxFiles):
                            ++visitedFiles>req.limits.maxFiles;
                    if (discoveryLimited) {
                        progress.incompleteInventory();
                        issue(root.key(file),directory?"DISCOVERY_DIRECTORY_LIMIT":"DISCOVERY_FILE_LIMIT");
                    }
                    return !discoveryLimited;
                }
                private FileVisitResult check(Path file,BasicFileAttributes attr) {
                    if (!withinBudget(file,attr.isDirectory())) return FileVisitResult.TERMINATE;
                    if (!root.representable(file)) {
                        progress.incompleteInventory();
                        issue(root.key(file),"SOURCE_PATH_UNREPRESENTABLE");
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (attr.isSymbolicLink() || attr.isOther()) {
                        issue(root.key(file),"SOURCE_LINK");
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        }

        private static boolean workerCancelled(Throwable cause) {
            return cause instanceof InterruptedException || cause instanceof InterruptedIOException ||
                    cause instanceof CancellationException;
        }

        private static String workerSignature(Throwable cause) {
            return cause instanceof RuntimeException?SqlPlan.defectSignature((RuntimeException)cause):"";
        }

        private void complete(CompletionService<FileResult> workers) throws IOException {
            try {
                Future<FileResult> task;
                do { requireActive(); task=workers.poll(100,TimeUnit.MILLISECONDS); } while (task==null);
                InputFile input=tasks.remove(task);
                reservedBytes-=input.readReservation(req.limits.maxFileBytes);
                String path=input.key;
                try {
                    FileResult result=task.get();
                    if (stopping) throw new InterruptedIOException("CANCELLED");
                    if (result.pendingMapper!=null) retainMapper(path,result.pendingMapper);
                    publishFile(result,path);
                }
                catch (ExecutionException ex) {
                    Throwable cause=ex.getCause();
                    if (cause instanceof Error) throw (Error)cause;
                    if (workerCancelled(cause))
                        throw new InterruptedIOException("CANCELLED");
                    issue(path,"WORKER_INTERNAL_FAILURE",workerSignature(cause));
                }
                if (waiting.contains(path)) progress.indexed(path);
                else progress.done(path);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("CANCELLED");
            }
        }

        private void inspect(InputFile input,FileResult batch) {
            SourceScope.Root root=input.root;
            Path file=input.file;
            BasicFileAttributes first=input.attributes;
            String path=input.key;
            // Physical membership is independent of the effective dialect of
            // a mapper statement. Use only declared boundaries, never scan
            // neighbouring directories or infer a build-system layout.
            if (!moduleRoots.isEmpty()) {
                for (Path owner=file;owner!=null;owner=owner.getParent()) {
                    String module=moduleRoots.get(owner);
                    if (module!=null) { fileModules.put(path,module); break; }
                }
            }
            if (input.discoveryFailure!=null) { issue(path,input.discoveryFailure); return; }
            if (first.size()<0) { issue(path,"READ_FAILED"); return; }
            if (first.size()>req.limits.maxFileBytes) { issue(path,"FILE_SIZE_LIMIT"); return; }
            try {
                if (!root.contains(file)) { issue(path,"SOURCE_LINK"); return; }
                input.parent.checkAncestors(file.getParent());
                byte[] bytes=WriteSet.unchanged(file,req.limits.maxFileBytes,first,this::cancelled);
                input.parent.checkAncestors(file.getParent());
                if (!root.reference && !input.aliased) input.aliased=WriteSet.hasOtherLinks(file,false);
                batch.aliased=input.aliased;
                SourceFormat format=null;
                for (SourceFormat candidate:req.formats) if (candidate.files.matches(input.relative)) {
                    if (format!=null) { issue(path,"FORMAT_RULE_CONFLICT"); return; }
                    format=candidate;
                }
                String ext=MigrationRequest.extension(file);
                String kind=format==null?ext:format.kind;
                java.nio.charset.Charset encoding=req.encodingFor(input.relative);
                boolean xml=kind.equals("xml") || format==null && SourceDocument.xmlOpening(bytes,encoding,this::cancelled);
                boolean inferred=format==null && !xml && !req.extensions.contains(kind);
                if (inferred && binary(bytes,encoding)) {
                    excludeBinary(path,bytes);
                    return;
                }
                SourceContext origin=sourceFor(file,input.relative);
                if (origin==null) {
                    // XML tags and configured block headers establish ownership
                    // before dialect selection. All other formats need a unique
                    // file profile to determine their SQL boundaries.
                    if (!xml && !"blocks".equals(kind)) { issue(path,"SOURCE_PROFILE_CONFLICT"); return; }
                    origin=conflictingSource;
                }
                if (origin!=defaultSource) {
                    if (origin!=conflictingSource) fileProfiles.put(path,origin.dialect);
                    fileContracts.put(path,origin.key);
                }
                boolean targetOrigin=origin!=defaultSource && origin!=conflictingSource && origin.dialect.dialect==req.to.dialect;
                SourceDocument doc=xml ? SourceDocument.decodeXml(bytes,encoding)
                        : SourceDocument.decode(bytes,encoding);
                // UTF-16 contains zero bytes even in ordinary text. After
                // decoding, a physical NUL is unsafe for SQL and container
                // boundaries, including beyond the binary probe window.
                int nul=doc.text.indexOf(0);
                if (nul>=0) {
                    if (inferred) {
                        excludeBinary(path,bytes);
                    } else {
                        issue(path,new Diagnostic("ENCODING_NUL_CHARACTER",path,"",doc.location(nul),"",""));
                    }
                    return;
                }
                if (format==null) kind=origin.files.detect(ext,doc.text,xml);
                String hash=FileInput.hash(bytes);
                boolean blocks=kind.equals("blocks") && format!=null;
                List<SourceProfile> rules=kind.equals("xml") || blocks?statementRules(file,input.relative):Collections.emptyList();
                if (blocks) rules.removeIf(rule->rule.namespace!=null);
                if (!origin.problem.isEmpty() && rules.isEmpty()) { issue(path,origin.problem); return; }
                boolean scopedBlocks=blocks && !rules.isEmpty();
                boolean readOnly=root.reference || targetOrigin && rules.isEmpty();
                if (targetOrigin && readOnly && !root.reference) alreadyTarget.add(path);
                types.put(path,kind.isEmpty()?"text":kind);
                progress.operation(path,kind.equals("sql")?"SQL_ANALYSIS":"EXTRACT_AND_ANALYZE");
                FileExtractors configured=origin.formats.getOrDefault(format,origin.files);
                if (kind.equals("sql")) sql(path,doc,hash,readOnly,configured.scripts(),origin.dialect,batch);
                else try (ReferenceIndex.Batch symbols=index.new Batch()) {
                    // Publish deferred work only after this worker has committed
                    // its symbol batch. A rejected batch cannot be planned again.
                    List<UnitPlan> units=scopedBlocks?planBlocks(path,doc.text,format,origin,rules,symbols):
                            format!=null && (format.include!=null || !format.lineComments.isEmpty())?
                            configured.blocks(doc.text,format.start,format.end,format.include,format.fragments,format.lineComments,symbols):
                            configured.plan(kind,doc.text,ext,format==null?Collections.emptyList():format.keys,
                            format==null?null:format.start,format==null?null:format.end,symbols,
                            batch::defer);
                    if (!origin.problem.isEmpty() && !scopedBlocks &&
                            (batch.deferred==null || !batch.deferred.isMapper())) {
                        issue(path,origin.problem);
                        return;
                    }
                    if (batch.deferred!=null && !units.isEmpty())
                        throw new IllegalStateException("MAPPER_PLAN_OWNERSHIP_CONFLICT");
                    if (batch.deferred==null) {
                        if (units.isEmpty() && (kind.equals("qry") || kind.equals("query"))) issue(path,"FORMAT_RULE_REQUIRED");
                        else {
                            if (targetOrigin && !root.reference && !scopedBlocks) alreadyTarget.add(path);
                            container(path,doc,hash,units,readOnly || targetOrigin && !scopedBlocks,verifiedContainerBoundaries(kind));
                        }
                    }
                    symbols.publish(path,doc.text);
                    if (batch.deferred!=null) {
                        MapperXml mapper=batch.deferred;
                        batch.pendingMapper=new MapperInput(mapper,origin,rules,doc,hash,
                                readOnly || targetOrigin && !mapper.isMapper(),input.aliased,first.size(),file);
                    }
                }
            } catch (SourceDocument.InvalidEncoding ex) {
                issue(path,new Diagnostic("ENCODING_INVALID",path,"",new int[]{ex.line,ex.column},"",
                        "BYTE_OFFSET "+ex.byteOffset));
            } catch (CharacterCodingException ex) { issue(path,"ENCODING_INVALID"); }
            catch (XMLStreamException ex) { issue(path,MapperXml.policyCode(ex)); }
            catch (SecurityException denied) { issue(path,FileInput.readFailure(denied)); }
            catch (InterruptedIOException | java.nio.channels.ClosedByInterruptException ex) {
                if (cancelled()) throw new CancellationException();
                issue(path,"READ_FAILED");
            }
            catch (IOException ex) { issue(path,FileInput.readFailure(ex)); }
            catch (IllegalArgumentException ex) {
                String code=ex.getMessage();
                if (code==null || !INPUT_FAILURES.contains(code)) throw ex;
                issue(path,code);
            }
        }

        // Only codes emitted by input adapters may cross the diagnostic boundary.
        // A matching prefix alone cannot identify an arbitrary exception as input.
        private static final Set<String> INPUT_FAILURES=Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
                "JAVA_LITERAL_CONFLICT","JAVA_LITERAL_COORDINATES","JAVA_LITERAL_ESCAPE","JAVA_LITERAL_VALUE_CHANGED",
                "JAVA_PARSE_DEPTH_LIMIT","JAVA_PARSE_INCOMPLETE","JAVA_SOURCE_COORDINATES_REQUIRED","JAVA_SOURCE_REQUIRED",
                "JAVA_STRUCTURE_CHANGED","JAVA_UNICODE_TRANSLATION_REQUIRED",
                "ENCODING_BOM_CONFLICT","ENCODING_RULE_CONFLICT","ENCODING_INVALID","ENCODING_UNSUPPORTED","INPUT_MEMORY_LIMIT",
                "XML_DECLARATION_LIMIT","XML_ENCODING_CONFLICT","XML_ENCODING_REQUIRED","XML_ENCODING_UNSUPPORTED",
                "XML_ENTITY_INVALID","XML_ENTITY_UNRESOLVED","XML_SOURCE_POSITION_REQUIRED","XML_STRUCTURE_OR_POLICY",
                "XML_SURROGATE_BOUNDARY","BLOCK_COMMENT_FORMAT_REQUIRED","BLOCK_ID_INVALID","BLOCK_MARKER_CONFLICT",
                "BLOCK_PARAMETER_CONFLICT","BLOCK_REFERENCE_FORMAT_REQUIRED")));

        private SourceContext sourceFor(Path file,String relative) {
            SourceContext selected=null;
            for (Map.Entry<SourceProfile,SourceContext> entry:configuredSources.entrySet()) {
                if (entry.getKey().statementScoped() || !entry.getKey().matches(file,relative)) continue;
                if (selected!=null && !selected.key.equals(entry.getValue().key)) return null;
                selected=entry.getValue();
            }
            return selected==null?defaultSource:selected;
        }

        private List<SourceProfile> statementRules(Path file,String relative) {
            List<SourceProfile> rules=new ArrayList<>();
            for (SourceProfile rule:configuredSources.keySet())
                if (rule.statementScoped() && rule.matches(file,relative)) rules.add(rule);
            return rules;
        }

        private void excludeBinary(String path,byte[] bytes) {
            types.put(path,"binary");
            entry(new MigrationResult.Entry(path,"","EXCLUDED_BINARY",FileInput.hash(bytes)));
        }

        private boolean binary(byte[] bytes,java.nio.charset.Charset explicit) {
            if (explicit!=null && explicit.name().startsWith("UTF-16")) return false;
            if (bytes.length>=2 && (bytes[0]==(byte)0xff && bytes[1]==(byte)0xfe ||
                    bytes[0]==(byte)0xfe && bytes[1]==(byte)0xff)) return false;
            for (int i=0;i<Math.min(bytes.length,8192);i++)
                if (bytes[i]>=0 && bytes[i]<9 || bytes[i]>13 && bytes[i]<32) return true;
            return false;
        }

        // A rejected physical patch invalidates every edit in the file, but
        // does not erase already established SQL boundaries or diagnostics.
        private static final class PatchCheck {
            final List<Span> ranges;
            final String rejection;
            PatchCheck(List<Span> ranges,String rejection) {
                this.ranges=ranges;
                this.rejection=rejection;
            }
            boolean rejected() { return !rejection.isEmpty(); }
        }

        private PatchCheck patchRanges(SourceDocument doc,List<TextEdit> edits) {
            try {
                return new PatchCheck(doc.planRanges(edits,this::cancelled,progress.verifying || retainPayload),"");
            } catch (SourceDocument.PatchRejected rejected) {
                return new PatchCheck(Collections.emptyList(),rejected.getMessage());
            } catch (CharacterCodingException unmappable) {
                return new PatchCheck(Collections.emptyList(),"PATCH_ENCODING_REQUIRED");
            }
        }

        private void container(String path,SourceDocument doc,String hash,List<UnitPlan> units,boolean reference) {
            container(path,doc,hash,units,reference,false);
        }
        private static boolean verifiedContainerBoundaries(String kind) {
            switch (kind) {
                case "blocks": case "java": case "xml": case "json": case "yaml": case "yml": case "properties": return true;
                default: return false;
            }
        }

        private void container(String path,SourceDocument doc,String hash,List<UnitPlan> units,boolean reference,
                               boolean isolatedUnits) {
            if (units.isEmpty()) { entry(new MigrationResult.Entry(path,"","NO_SQL",hash)); return; }
            boolean blocked=false;
            int visited=0;
            List<TextEdit> all=new ArrayList<>();
            for (UnitPlan item:units) {
                batchCheckpoint(visited++);
                if (!item.diagnostic.isEmpty()) {
                    if (!isolatedUnits || item.id.isEmpty() || item.diagnostic.endsWith("INTERNAL_FAILURE")) {
                        blocked=true;
                        all.clear();
                        break;
                    }
                } else if (!analysis && !reference && !item.edits.isEmpty()) all.addAll(item.edits);
            }
            PatchCheck patch=patchRanges(doc,all);
            blocked|=patch.rejected();
            boolean retain=!blocked && retain(all);
            int editIndex=0;
            visited=0;
            for (UnitPlan item:units) {
                batchCheckpoint(visited++);
                if (item.sqlUnits<0) progress.incompleteSql(path);
                else progress.containerSql(path,item.sqlUnits);
                boolean changed=!item.edits.isEmpty() || !item.sharedGroup.isEmpty();
                String state=item.diagnostic.isEmpty() ? changed ? "READY_STATIC" : "UNCHANGED" : "REVIEW_REQUIRED";
                if (item.diagnostic.endsWith("INTERNAL_FAILURE")) state="FAILED";
                List<TextEdit> safe=analysis||blocked||reference||!item.diagnostic.isEmpty() ? Collections.emptyList():item.edits;
                // Container roles cannot replace a failed or unresolved outcome.
                if (item.diagnostic.isEmpty()) {
                    if (patch.rejected() && changed) {
                        state=issueStatus(patch.rejection);
                        diagnostic(new Diagnostic(patch.rejection,path,item.id,doc.location(item.offset),"","","",item.scriptUnit));
                    } else if (blocked && changed) state="REVIEW_REQUIRED";
                    else if (reference) state="REFERENCE_ONLY";
                    else if (item.fragment) state="FRAGMENT_DEFINITION";
                    else if (item.inactiveVendor) state="INACTIVE_VENDOR";
                    else if (item.alreadyTarget) state="ALREADY_TARGET";
                }
                entry(new MigrationResult.Entry(path,item.id,state,safe,patch.ranges.subList(editIndex,editIndex+safe.size()),
                        hash,retain,item.sharedGroup,item.sqlUnits==0 && (item.fragment || !item.sharedGroup.isEmpty()),
                        item.sqlUnits,item.mapperPaths,item.javaPaths,reference,item.features,MigrationResult.Entry.ruleIds(item.edits),item.offset,item.sqlShapes,doc,
                        item.offset<0?null:doc.location(item.offset),item.scriptUnit,item.mapperRoots));
                editIndex+=safe.size();
                if (!item.diagnostic.isEmpty()) diagnostic(new Diagnostic(item.diagnostic,path,item.id,
                        doc.location(item.offset),item.subject,item.valueFlow,item.fragmentLocation,item.scriptUnit));
            }
        }

        private static String scriptId(ScriptPlanner.Item item,int index) {
            return item.unit.kind.name().toLowerCase(Locale.ROOT)+"-"+(index+1);
        }

        private String sql(String path,SourceDocument doc,String hash,boolean reference,ScriptPlanner scoped,
                           DialectProfile origin,FileResult file) {
            ScriptPlanner.Analysis result=scoped.inspect(doc.text,origin,req.to,
                    n->progress.foundSql(path,n,req.sql!=null),()->progress.processedSql(path),this::cancelled);
            if (result.statementCount()<0) progress.incompleteSql(path);
            SqlPlan plan=result.scriptOutcome();
            List<TextEdit> verified=result.verifiedEdits;
            PatchCheck patch=patchRanges(doc,verified);
            if (patch.rejected()) verified=Collections.emptyList();
            boolean retain=!analysis && !reference && retain(verified);
            boolean scriptBlocked=result.hasScriptDiagnostic() && result.statementCount()>=0 && verified.isEmpty();
            int editIndex=0, number=0;
            for (ScriptPlanner.Item item:result.items) {
                batchCheckpoint(number);
                String id=scriptId(item,number++);
                if (!item.allocationSources.isEmpty()) {
                    for (int producer:item.allocationSources)
                        file.allocationSources.computeIfAbsent(id,k->new ArrayList<>())
                                .add(scriptId(result.items.get(producer),producer));
                }
                SqlPlan part=item.result;
                List<TextEdit> safe=analysis||reference||verified.isEmpty()?Collections.emptyList():
                        verified.subList(editIndex,editIndex+part.edits.size());
                String state=part.status.name();
                // A successful local read is insufficient when the surrounding
                // script failed validation, even if it needed no token edits.
                if (patch.rejected() && part.diagnostic.isEmpty() && !part.edits.isEmpty()) {
                    state=issueStatus(patch.rejection);
                    diagnostic(new Diagnostic(patch.rejection,path,id,doc.location(item.unit.diagnosticOffset),"","","",!item.isStatement()));
                } else if (scriptBlocked && part.diagnostic.isEmpty() ||
                        part.status==SqlPlan.Status.READY_STATIC && !part.edits.isEmpty() && verified.isEmpty()) {
                    state="REVIEW_REQUIRED";
                    file.heldScriptEdits.add(id);
                }
                else if (reference && part.diagnostic.isEmpty()) state="REFERENCE_ONLY";
                entry(new MigrationResult.Entry(path,id,state,safe,patch.ranges.subList(editIndex,editIndex+safe.size()),hash,retain,
                        item.dependencyGroup,false,item.isStatement()?1:0,0,0,reference,item.features(),MigrationResult.Entry.ruleIds(part.edits),item.unit.span.start,part.sqlShapes,doc,
                        doc.location(item.unit.diagnosticOffset),!item.isStatement(),0));
                editIndex+=safe.size();
                if (!part.diagnostic.isEmpty()) {
                    diagnostic(new Diagnostic(part.diagnostic,path,id,doc.location(item.unit.span.start+part.offset),part.subject,part.valueFlow,"",!item.isStatement()));
                }
            }
            if (result.hasScriptDiagnostic()) {
                if (result.statementCount()<0 || plan.status==SqlPlan.Status.FAILED) {
                    if (plan.status==SqlPlan.Status.FAILED) progress.incompleteSql(path);
                    entry(new MigrationResult.Entry(path,"",plan.status.name(),hash));
                }
                diagnostic(new Diagnostic(plan.diagnostic,path,"",doc.location(plan.offset),plan.subject,plan.valueFlow));
            }
            if (result.items.isEmpty() && plan.diagnostic.isEmpty())
                entry(new MigrationResult.Entry(path,"","NO_SQL",hash));
            return analysis || patch.rejected() ? doc.text : plan.candidate;
        }
        private boolean retain(List<TextEdit> edits) {
            if (!retainPayload || edits.isEmpty()) return false;
            FileResult owner=current.get();
            if (owner==null) throw new IllegalStateException("PATCH_OWNER_INTERNAL_FAILURE");
            if (owner.aliased) return false;
            long count=0;
            int visited=0;
            for (TextEdit edit:edits) {
                batchCheckpoint(visited++);
                count+=64L+edit.original.length()+edit.replacement.length();
            }
            return reserve(owner,count);
        }
        void issue(String path,String code) {
            issue(path,code,"");
        }
        private void issue(String path,String code,String signature) {
            issue(path,new Diagnostic(code,path,"","",0,signature,""));
        }
        private void issue(String path,Diagnostic failure) {
            FileResult file=current.get();
            if (file!=null) discardPending(file);
            progress.incompleteSql(path);
            entry(new MigrationResult.Entry(path,"",issueStatus(failure.code),""));
            diagnostic(failure);
        }
        private static String issueStatus(String code) {
            return Diagnostic.sourceReadFailed(code) || code.endsWith("INTERNAL_FAILURE") ||
                    code.equals("PATCH_BYTE_MISMATCH") || code.equals("PATCH_COORDINATE_MISMATCH") ||
                    code.equals("PATCH_EVIDENCE_MISMATCH") || code.equals("PATCH_SOURCE_CONFLICT")?"FAILED":
                    code.equals("LOCAL_PATH_REQUIRED") || code.equals("SOURCE_NOT_FOUND") || code.equals("SOURCE_AUTHORITY_CONFLICT") ||
                    code.equals("ENCODING_RULE_CONFLICT") || code.startsWith("SOURCE_PROFILE_")?"INVALID_INPUT":"REVIEW_REQUIRED";
        }
    }
}
