package io.utililabs.jsm.sql;

import java.util.*;
import io.utililabs.jsm.source.*;

/** Pure statement-level planning. All offsets are relative to the supplied SQL. */
public final class SqlEngine {
    // SELECT plus one expression per key and a comma between adjacent expressions.
    public static final int MAX_KEY_COLUMNS=SqlLexer.TOKEN_LIMIT/2;
    private final transient SchemaCatalog sourceSchema;
    private final transient SchemaCatalog targetSchema;
    private final transient ObjectMappings mappings;
    private final transient ObjectMappings.Owners owners;
    private final ParameterStyle parameters;
    private final boolean hashReserved;
    public final io.utililabs.jsm.api.Limits limits;

    void verifyRoutineDependency(MappedFunction call,DialectProfile target,int at) throws SqlProblem {
        targetSchema.requireProfile(target);
        call.targetSignature(target.dialect,targetSchema,at);
    }

    QueryContract routineStatement(String sql,DialectProfile profile,java.util.function.Consumer<SqlProblem> report)
            throws SqlProblem {
        SchemaCatalog catalog=sourceSchema;
        SqlProblem unavailable=null;
        try { catalog.requireProfile(profile); }
        catch (SqlProblem issue) {
            issue.requireRetryable();
            if (!"SCHEMA_PARSING_PROFILE_MISMATCH".equals(issue.getMessage()) &&
                    !"SCHEMA_SNAPSHOT_EXPIRED".equals(issue.getMessage())) throw issue;
            // Retain the catalog diagnostic. Only an independent read may be
            // counted, without borrowing a single fact from this snapshot.
            report.accept(issue);
            unavailable=issue;
            catalog=SchemaCatalog.empty();
        }
        SqlSyntax syntax=new SqlSyntax(sql,profile,limits);
        if (syntax.ast instanceof net.sf.jsqlparser.statement.insert.Insert ||
                syntax.ast instanceof net.sf.jsqlparser.statement.update.Update ||
                syntax.ast instanceof net.sf.jsqlparser.statement.delete.Delete ||
                syntax.ast instanceof net.sf.jsqlparser.statement.merge.Merge) {
            if (unavailable!=null) throw unavailable;
            QueryContract write=QueryReader.read(syntax,profile.dialect,catalog);
            write.requireGrammar();
            if (write.mutation==null) throw new SqlProblem("ROUTINE_WRITE_CONTRACT_REQUIRED",0);
            return write;
        }
        if (!(syntax.ast instanceof net.sf.jsqlparser.statement.select.Select))
            throw new SqlProblem("ROUTINE_QUERY_REQUIRED",0);
        // Dependency evidence only. A routine's implicit output labels cannot authorize a rewrite.
        QueryReader reader=new QueryReader(syntax,profile.dialect,catalog);
        reader.query((net.sf.jsqlparser.statement.select.Select)syntax.ast,
                java.util.Collections.emptyMap(),null,0,QueryReader.Use.ROUTINE_DEPENDENCY,true);
        reader.finish();
        QueryContract contract=reader.contract;
        contract.requireGrammar();
        if (unavailable!=null && (!contract.closedRead() || !syntax.bindings.isEmpty())) throw unavailable;
        if (contract.nodes.isEmpty() || contract.mutation!=null || contract.definition!=null)
            throw new SqlProblem("ROUTINE_QUERY_REQUIRED",0);
        return contract;
    }
    public SqlEngine() { this(SchemaCatalog.empty(),SchemaCatalog.empty()); }
    public SqlEngine(SchemaCatalog sourceSchema,SchemaCatalog targetSchema) {
        this(sourceSchema,targetSchema,io.utililabs.jsm.api.Limits.builder().build());
    }
    public SqlEngine(SchemaCatalog sourceSchema,SchemaCatalog targetSchema,io.utililabs.jsm.api.Limits limits) {
        this(sourceSchema,targetSchema,limits,ObjectMappings.empty());
    }
    public SqlEngine(SchemaCatalog sourceSchema,SchemaCatalog targetSchema,io.utililabs.jsm.api.Limits limits,ObjectMappings mappings) {
        if (sourceSchema==null || targetSchema==null || limits==null || mappings==null)
            throw new IllegalArgumentException("SQL_ENGINE_CONFIGURATION_REQUIRED");
        sourceSchema.requireInput();
        targetSchema.requireInput();
        this.sourceSchema=sourceSchema;
        this.targetSchema=targetSchema;
        this.limits=limits;
        this.mappings=mappings;
        owners=mappings.new Owners(sourceSchema);
        this.parameters=null;
        this.hashReserved=false;
    }

    private SqlEngine(SqlEngine base,ParameterStyle parameters) {
        this(base,base.sourceSchema,base.targetSchema,Objects.requireNonNull(parameters));
    }

    private SqlEngine(SqlEngine base,SchemaCatalog source,SchemaCatalog target,ParameterStyle parameters) {
        this(base,source,target,parameters,base.hashReserved);
    }

    private SqlEngine(SqlEngine base,SchemaCatalog source,SchemaCatalog target,ParameterStyle parameters,boolean hashReserved) {
        this.hashReserved=hashReserved;
        this.sourceSchema=source;
        this.targetSchema=target;
        this.limits=base.limits;
        this.mappings=base.mappings;
        owners=base.owners;
        this.parameters=parameters;
    }

    /** The enclosing template consumes hash markers before server tokenization. */
    public SqlEngine reserveHashMarker() {
        return hashReserved?this:new SqlEngine(this,sourceSchema,targetSchema,parameters,true);
    }

    ParameterStyle parameters() { return parameters; }
    public SqlEngine withParameterStyle(ParameterStyle parameters) { return new SqlEngine(this,parameters); }
    public SqlPlan plan(String sql, Dialect from, Dialect to) {
        if (from==null || to==null) return SqlPlan.invalidInput(sql,"SQL_INPUT_REQUIRED");
        return plan(sql,new DialectProfile(from,null),new DialectProfile(to,null));
    }

    public SqlPlan plan(String sql, DialectProfile origin, DialectProfile destination) {
        return planScriptUnit(sql,origin,destination,false,null);
    }

    /** Validates both mapper key queries using the catalogs employed by SQL planning. */
    public void requireSingleKeyPair(String original,String candidate,DialectProfile from,DialectProfile to,
                                     java.sql.JDBCType jdbcType,String label) throws SqlProblem {
        if (original==null || candidate==null || from==null || to==null) throw new SqlProblem("SQL_INPUT_REQUIRED",0);
        if (jdbcType==null) throw new SqlProblem("SELECT_KEY_RETURN_CONTRACT_REQUIRED",0);
        if (oversized(candidate)) throw new SqlProblem("SQL_SIZE_LIMIT",0);
        SqlPlan checked=planPrepared(original,from,to,Collections.emptyList(),false,false,false,null,
                new SelectKeyContract(jdbcType,label,candidate));
        if (!checked.diagnostic.isEmpty())
            throw new SqlProblem(checked.diagnostic,checked.offset,checked.subject,checked.valueFlow,checked.inputYear);
        if (checked.generatedKeys.size()!=1) throw new SqlProblem("SELECT_KEY_QUERY_CONTRACT_REQUIRED",0);
    }

    public SqlPlan planSelectKey(String sql,DialectProfile from,DialectProfile to,java.sql.JDBCType type,String label) {
        if (type==null) return SqlPlan.invalidInput(sql,"SELECT_KEY_RETURN_CONTRACT_REQUIRED");
        return planPrepared(sql,from,to,Collections.emptyList(),false,false,false,null,new SelectKeyContract(type,label));
    }

    private static List<String> keyLabels(String sql,List<String> labels) {
        if (sql==null) return null;
        List<String> keys=BindContract.copySlots(labels,String.class,Math.min(MAX_KEY_COLUMNS,sql.length()),
                java.util.function.Function.identity());
        // A single typed scalar can be consumed positionally. Composite keys require names.
        return keys!=null && keys.size()>1 && keys.contains(null)?null:keys;
    }

    public SqlPlan planSelectKey(String sql,DialectProfile from,DialectProfile to,List<String> labels) {
        List<String> keys=keyLabels(sql,labels);
        if (keys==null || keys.size()<2) return SqlPlan.invalidInput(sql,"SELECT_KEY_RETURN_CONTRACT_REQUIRED");
        return planPrepared(sql,from,to,Collections.emptyList(),false,false,false,null,new SelectKeyContract(keys));
    }

    /** Prepared mapper key lookup. Inputs are physical markers, labels follow keyProperty order. */
    public SqlPlan planBoundSelectKey(String sql,DialectProfile from,DialectProfile to,List<BindContract> inputs,
                                      java.sql.JDBCType type,List<String> labels) {
        List<String> keys=keyLabels(sql,labels);
        if (keys==null || keys.isEmpty() || (keys.size()==1)!=(type!=null))
            return SqlPlan.invalidInput(sql,"SELECT_KEY_RETURN_CONTRACT_REQUIRED");
        SelectKeyContract result=keys.size()==1?new SelectKeyContract(type,keys.get(0)):new SelectKeyContract(keys);
        return planPrepared(sql,from,to,inputs,false,false,true,null,result);
    }

    /** JDBC setter types at a proved execution site, in parameter order. Values are never substituted. */
    public SqlPlan planPrepared(String sql,DialectProfile origin,DialectProfile destination,List<java.sql.JDBCType> setterTypes) {
        return planPrepared(sql,origin,destination,setterTypes,false);
    }

    /** Application value types do not prove the JDBC setter selected by a provider. Require SQL type context as well. */
    public SqlPlan planInferredBindings(String sql,DialectProfile origin,DialectProfile destination,List<java.sql.JDBCType> valueTypes) {
        return planPrepared(sql,origin,destination,valueTypes,true);
    }

    private SqlPlan planPrepared(String sql,DialectProfile origin,DialectProfile destination,List<java.sql.JDBCType> setterTypes,
                                 boolean inferredBindings) {
        if (sql==null || origin==null || destination==null) return SqlPlan.invalidInput(sql,"SQL_INPUT_REQUIRED");
        if (oversized(sql)) return SqlPlan.invalidInput(sql,"SQL_SIZE_LIMIT");
        List<BindContract> typed;
        try { typed=BindContract.statementSlots(sql,setterTypes,true); }
        catch (SqlProblem issue) { return SqlPlan.unresolved(sql,issue,false); }
        catch (RuntimeException defect) { return SqlPlan.internalFailure(sql,defect,0); }
        if (setterTypes!=null && typed==null) return SqlPlan.invalidInput(sql,"BIND_TYPE_AND_NULLABILITY_REQUIRED");
        return planBindings(sql,origin,destination,typed,inferredBindings);
    }

    private void requireCatalogs(DialectProfile source,DialectProfile target) throws SqlProblem {
        sourceSchema.requireProfile(source);
        targetSchema.requireProfile(target);
    }

    /** Necessary evidence only. The verified mutation must still match the actual owner and request. */
    public boolean hasDriverKeyRequest(String column) {
        return sourceSchema.hasDriverKeyRequest(column) && targetSchema.hasDriverKeyRequest(column);
    }

    private void requireConsistentMappings(DialectProfile target) throws SqlProblem {
        Map<List<String>,String> mappingIssues=owners.issues(target);
        if (!mappingIssues.isEmpty()) throw new SqlProblem(mappingIssues.values().iterator().next(),0);
    }

    public SqlPlan planCall(String sql,DialectProfile from,DialectProfile to,List<BindContract> inputs,
                            List<java.sql.JDBCType> outputs) throws SqlProblem {
        return planCall(sql,from,to,inputs,outputs,Collections.emptyMap());
    }

    /** JDBC output scales are keyed by physical one-based parameter index. */
    public SqlPlan planCall(String sql,DialectProfile from,DialectProfile to,List<BindContract> inputs,
                            List<java.sql.JDBCType> outputs,Map<Integer,Integer> outputScales) throws SqlProblem {
        requireCallContext(sql,from,to);
        List<BindContract> in=BindContract.snapshot(inputs,ProcedureCall.MAX_ARGUMENTS);
        List<java.sql.JDBCType> out=BindContract.copySlots(outputs,java.sql.JDBCType.class,ProcedureCall.MAX_ARGUMENTS,
                java.util.function.Function.identity());
        if (in==null || out==null || in.size()!=out.size())
            throw new SqlProblem("PROCEDURE_CALL_CONTRACT_REQUIRED",0);
        return ProcedureCall.plan(sql,from,to,sourceSchema,targetSchema,in,out,false,null,outputScales,limits);
    }

    private void requireCallContext(String sql,DialectProfile from,DialectProfile to) throws SqlProblem {
        if (sql==null || from==null || to==null) throw new SqlProblem("SQL_INPUT_REQUIRED",0);
        if (oversized(sql)) throw new SqlProblem("SQL_SIZE_LIMIT",0);
        requireCatalogs(from,to);
        requireConsistentMappings(to);
    }

    SqlPlan planNativeCall(String sql,DialectProfile from,DialectProfile to) throws SqlProblem {
        requireCallContext(sql,from,to);
        return ProcedureCall.plan(sql,from,to,sourceSchema,targetSchema,Collections.emptyList(),Collections.emptyList(),
                true,parameters,Collections.emptyMap(),limits);
    }

    /** With a custom style, supply every physical slot, including each repeated named occurrence. */
    public SqlPlan planBindings(String sql,DialectProfile origin,DialectProfile destination,
                                List<BindContract> contracts,boolean inferredBindings) {
        return planPrepared(sql,origin,destination,contracts,inferredBindings,false,true,null,null);
    }

    SqlPlan planScriptUnit(String sql,DialectProfile origin,DialectProfile destination,boolean trailingSemicolon,
                           SequenceValue.Session session) {
        return planPrepared(sql,origin,destination,Collections.emptyList(),false,trailingSemicolon,false,session,null);
    }

    static final class ScriptTables {
        private final SchemaCatalog.Declarations before,after;
        private final SqlEngine base;
        private final SqlEngine scoped;
        private boolean active;
        private QueryContract original,candidate;

        private final DialectProfile targetProfile;
        private ScriptTables(SqlEngine base,DialectProfile from,DialectProfile to) {
            targetProfile=to;
            this.base=base;
            before=new SchemaCatalog.Declarations(base.sourceSchema,from);
            after=new SchemaCatalog.Declarations(base.targetSchema,to);
            scoped=new SqlEngine(base,before.catalog,after.catalog,base.parameters);
        }

        SqlPlan plan(String sql,DialectProfile from,DialectProfile to,boolean semicolon,SequenceValue.Session session) {
            original=null;
            candidate=null;
            return SqlSyntax.scoped(()->(active?scoped:base).analyzePrepared(sql,from,to,Collections.emptyList(),false,
                    semicolon,false,session,null,this));
        }

        boolean active() { return active; }

        private boolean expired;
        void expire() {
            original=null;
            candidate=null;
            expired=true;
            before.expire();
            after.expire();
        }

        // Previously published declarations shadow the baseline even after
        // a fault. Forgetting them would silently revive obsolete metadata.
        ScriptTables invalidate() {
            expire();
            return active?this:null;
        }

        void accept(Dialect from,Dialect to) throws SqlProblem {
            if (original==null || candidate==null) return;
            boolean creates=original.definition.kind==Definition.Kind.TABLE || original.definition.kind==Definition.Kind.VIEW;
            boolean changesSchema=creates || original.definition.kind==Definition.Kind.ADD_COLUMN ||
                    original.definition.kind==Definition.Kind.INDEX || original.definition.kind==Definition.Kind.SEQUENCE;
            if (expired && changesSchema)
                throw new SqlProblem("DDL_SCRIPT_SCOPE_REQUIRED",0);
            if (creates && base.owners.contains(candidate.definition.name,targetProfile))
                throw new SqlProblem("OBJECT_MAPPING_TABLE_COLLISION",0);
            // Validate both new relations before publishing either schema.
            Runnable left=before.prepare(original,from);
            Runnable right=after.prepare(candidate,to);
            left.run();
            right.run();
            active|=changesSchema;
            original=null;
            candidate=null;
        }
    }

    ScriptTables scriptTables(DialectProfile from,DialectProfile to) {
        return new ScriptTables(this,from,to);
    }

    /** Shared cooperative checkpoint for container expansion outside the SQL parser. */
    public static void checkAnalysisCancellation() {
        if (SqlSyntax.cancellationRequested()) throw new java.util.concurrent.CancellationException();
    }

    /** Keep cancellation observable while a container parser consumes one large token. */
    public static java.io.Reader analysisReader(String text) {
        if (text==null) throw new IllegalArgumentException("SQL_INPUT_REQUIRED");
        return new java.io.StringReader(text) {
            private int remaining;
            private void checkpoint() {
                if (remaining<=0) {
                    checkAnalysisCancellation();
                    remaining=8192;
                }
            }
            @Override public long skip(long count) throws java.io.IOException {
                checkAnalysisCancellation();
                // StringReader allows a negative skip. A rewind must not replenish
                // the checkpoint budget of a parser repeatedly scanning one token.
                return super.skip(count);
            }
            @Override public int read() throws java.io.IOException {
                checkpoint();
                remaining--;
                return super.read();
            }
            @Override public int read(char[] dst,int start,int count) throws java.io.IOException {
                if (start<0 || count<0 || count>dst.length-start) throw new IndexOutOfBoundsException();
                checkpoint();
                int read=super.read(dst,start,Math.min(count,remaining));
                if (read>0) remaining-=read;
                return read;
            }
        };
    }

    /** Scope the parser thread to the lifetime of one file-analysis worker. */
    public static Runnable analysisWorker(Runnable task) {
        return analysisWorker(task,null);
    }

    /** A slow parse observes the run's cancellation signal without resetting the statement deadline. */
    public static Runnable analysisWorker(Runnable task,java.util.function.BooleanSupplier cancelled) {
        if (task==null) throw new IllegalArgumentException("ANALYSIS_TASK_REQUIRED");
        return ()->SqlSyntax.scoped(()->{ task.run(); return null; },cancelled);
    }

    boolean oversized(String sql) { return sql.length()>limits.maxFileBytes; }

    private SqlPlan planPrepared(String sql,DialectProfile origin,DialectProfile destination,List<BindContract> setterTypes,
                                 boolean inferredBindings,boolean trailingSemicolon,boolean prepared,SequenceValue.Session session,
                                 SelectKeyContract keyContract) {
        return SqlSyntax.scoped(()->analyzePrepared(sql,origin,destination,setterTypes,inferredBindings,
                trailingSemicolon,prepared,session,keyContract,null));
    }

    private SqlPlan analyzePrepared(String sql,DialectProfile origin,DialectProfile destination,List<BindContract> setterTypes,
                                    boolean inferredBindings,boolean trailingSemicolon,boolean prepared,SequenceValue.Session session,
                                    SelectKeyContract keyContract,ScriptTables tables) {
        if (sql==null || origin==null || destination==null)
            return SqlPlan.invalidInput(sql,"SQL_INPUT_REQUIRED");
        if (oversized(sql)) return SqlPlan.invalidInput(sql,"SQL_SIZE_LIMIT");
        if (setterTypes==null)
            return new SqlPlan(SqlPlan.Status.REVIEW_REQUIRED,"BIND_TYPE_AND_NULLABILITY_REQUIRED",0,sql,Collections.emptyList());
        try (SqlSyntax.Deadline budget=new SqlSyntax.Deadline(limits)) {
            return analyzeStatement(sql,origin,destination,setterTypes,inferredBindings,trailingSemicolon,
                    prepared,session,keyContract,tables);
        } catch (RuntimeException defect) {
            return SqlPlan.internalFailure(sql,defect,0);
        }
    }

    // Keep the original deadline and failure boundary through the lexical
    // comparison used to decide if a rejected statement is independent.
    private SqlPlan analyzeStatement(String sql,DialectProfile origin,DialectProfile destination,List<BindContract> setterTypes,
                                    boolean inferredBindings,boolean trailingSemicolon,boolean prepared,SequenceValue.Session session,
                                    SelectKeyContract keyContract,ScriptTables tables) {
        Dialect from=origin.dialect, to=destination.dialect;
        List<TextEdit> edits = new ArrayList<>();
        boolean closedRead=false;
        SqlSyntax source=null;
        java.util.EnumSet<SqlPlan.Feature> observed=java.util.EnumSet.noneOf(SqlPlan.Feature.class);
        QueryContract contract=null;
        try {
            SqlSyntax.checkpoint(0);
            requireCatalogs(origin,destination);
            List<BindContract> bindings=BindContract.statementSlots(sql,setterTypes,false);
            if (bindings==null) return SqlPlan.invalidInput(sql,"BIND_TYPE_AND_NULLABILITY_REQUIRED");
            source=new SqlSyntax(sql,origin,limits,bindings,inferredBindings,trailingSemicolon,prepared,parameters,destination,observed);
            if (source.ast==null) requireConsistentMappings(destination);
            CommentRules.plan(source,destination,edits,hashReserved);
            if (source.ast != null) {
                contract = QueryReader.read(source,to,sourceSchema,mappings,owners.issues(destination));
                if (session!=null) session.observeInputs(contract);
                if (!contract.mappedFunctions.isEmpty()) requireConsistentMappings(destination);
                contract.requireGrammar();
                closedRead=source.bindings.isEmpty() && contract.closedRead();
                DialectGrammar.requireOperations(destination,contract);
                for (QueryContract.Node node:contract.nodes) {
                    TextEdit recursion=RecursiveWalk.keyword(source,to,node.recursiveKeyword,node.recursive);
                    if (recursion!=null) edits.add(recursion);
                }
                if (contract.definition!=null) edits.addAll(contract.definition.edits(source,destination));
                if (contract.mutation!=null && contract.mutation.insertRows!=null)
                    edits.addAll(contract.mutation.insertRows.lower(source,destination));
                if (contract.mutationJoin!=null) edits.addAll(contract.mutationJoin.edits(source,destination.dialect));
                if (contract.mutation!=null && contract.mutation.result!=null) {
                    Mutation mutation=contract.mutation;
                    edits.addAll(mutation.result.edits(source,destination,mutation.kind,mutation.effects,
                            targetSchema.writeContract(mutation.table.name)));
                }
                if (contract.mutation!=null && contract.mutation.upsert!=null) {
                    Mutation mutation=contract.mutation;
                    TextEdit edit=mutation.upsert.edit(source,destination,targetSchema.writeContract(mutation.table.name));
                    if (edit!=null) edits.add(edit);
                    mutation.upsert.lowerInputs(source,destination,edits);
                }
                for (JoinUsing join:contract.usingJoins) edits.addAll(join.edits(source,to));
                if (to!=Dialect.ORACLE)
                    for (LegacyOuterJoin join:contract.legacyJoins) join.emit(source,edits);
                for (LateralJoin join:contract.lateralJoins) edits.addAll(join.edits(source,destination));
                for (JoinUsing.MergedColumn key:contract.mergedJoinColumns) edits.add(key.edit(source,to));
                JoinUsing.expand(contract.namedJoinWildcards,destination,limits.maxFileBytes,edits);
                if (to==Dialect.SQLSERVER) for (Map.Entry<Span,String> key:contract.usingKeyQualifiers.entrySet())
                    edits.add(qualifier(contract,key.getKey(),key.getValue(),to,Rule.JOIN_KEY_QUALIFIER));
                for (QueryContract.Node node:contract.nodes) {
                    TextEdit edit=DialectGrammar.singletonEdit(source,node.singletonFrom,destination);
                    if (edit!=null) edits.add(edit);
                    if (node.grouping!=null) edits.addAll(node.grouping.edits(source,destination,node.ordering));
                }
                for (OrderKey key:contract.ordering) key.lower(sql,to,edits);
                edits.addAll(contract.limitEdits(source,destination));
                for (NullComparison comparison:contract.nullComparisons) comparison.lower(source,destination,edits);
                if (from==Dialect.POSTGRESQL && to!=Dialect.POSTGRESQL)
                    for (QueryContract.Relation binding:contract.relations) if (binding.partialAliases()) {
                        StringBuilder suffix=new StringBuilder();
                        for (int i=binding.aliasColumnCount;i<binding.sourceColumns.size();i++)
                            suffix.append(", ").append(SchemaCatalog.quoteIdentifier(binding.sourceColumns.get(i),to));
                        edits.add(new TextEdit(binding.aliasTail,"",suffix.toString(),Rule.DERIVED_COLUMNS.id));
                    }
                if (DialectGrammar.tableAliasAs(destination)==DialectGrammar.Support.FORBIDDEN)
                    for (QueryContract.Relation binding:contract.relations) if (binding.aliasAs!=null)
                        edits.add(new TextEdit(binding.aliasAs,binding.aliasAs.in(sql),"",Rule.TABLE_ALIAS.id));
                if (to!=Dialect.ORACLE) for (Span root:contract.rootConstants)
                    edits.add(new TextEdit(root,root.in(sql),"1",Rule.HIERARCHY_ROOT.id));
                if (to!=Dialect.ORACLE) for (Map.Entry<Span,Boolean> part:contract.rootKeywords.entrySet()) {
                    Span span=part.getKey();
                    String text=span.in(sql);
                    edits.add(new TextEdit(span,text,part.getValue()?Token.styleKeywords(text,"WHERE"):"",
                            Rule.HIERARCHY_ROOT.id));
                }
                for (Span span:contract.setKeywords.keySet()) {
                    String before=span.in(sql);
                    boolean minus=Token.sameWord(before,"MINUS");
                    if (DialectGrammar.differenceKeyword(destination,minus)) continue;
                    SqlPlan.Feature.SET_DISTINCT.require(destination,span.start);
                    String after=DialectGrammar.usesMinus(to)?"MINUS":"EXCEPT";
                    after=FunctionContracts.builtinCase(before,after);
                    edits.add(new TextEdit(span,before,after,Rule.SET_DIFFERENCE.id));
                }
                for (Map.Entry<Span,QueryContract.SetKind> modifier:contract.distinctModifiers.entrySet()) {
                    if (DialectGrammar.explicitDistinct(destination,modifier.getValue())) continue;
                    Span span=modifier.getKey();
                    edits.add(new TextEdit(span,span.in(sql),"",Rule.SET_MULTIPLICITY.id));
                }
                if (!DialectGrammar.setAll(destination)) for (Map.Entry<Span,Boolean> all:contract.setAllModifiers.entrySet()) {
                    Span span=all.getKey();
                    if (!all.getValue()) throw new SqlProblem("SET_MULTIPLICITY_PROOF_REQUIRED",span.start);
                    edits.add(new TextEdit(span,span.in(sql),"",Rule.SET_MULTIPLICITY.id));
                }
                for (Map.Entry<Span,GroupingContract.Indicator> entry:contract.indicators.entrySet()) {
                    Span span=entry.getKey();
                    String current=span.in(sql);
                    String desired=GroupingContract.Indicator.spelling(destination,entry.getValue().arguments.size(),span.start);
                    if (FunctionContracts.sameNativeSpelling(current,desired)) continue;
                    desired=FunctionContracts.builtinCase(current,desired);
                    edits.add(new TextEdit(span,current,desired,Rule.AGGREGATE.id));
                }
                for (StringAggregate aggregate:contract.stringAggregates) aggregate.plan(source,to,edits);
                for (Map.Entry<Span,AggregateValue> entry:contract.aggregates.entrySet()) {
                    Span span=entry.getKey();
                    String current=span.in(sql),desired=entry.getValue().spelling(to);
                    if (FunctionContracts.sameNativeSpelling(current,desired)) continue;
                    desired=FunctionContracts.builtinCase(current,desired);
                    edits.add(new TextEdit(span,current,desired,Rule.AGGREGATE.id));
                }
                for (Map.Entry<Span,WindowValue> entry:contract.windows.entrySet()) {
                    for (Span token:entry.getValue().omittedDefault)
                        edits.add(new TextEdit(token,token.in(sql),"",Rule.WINDOW_VALUE.id));
                    Span span=entry.getKey();
                    String current=span.in(sql),desired=entry.getValue().lowerName(current,destination,span.start);
                    if (!FunctionContracts.sameNativeSpelling(current,desired)) edits.add(new TextEdit(span,current,desired,entry.getValue().rule().id));
                }
                scalarEdits(source,destination,targetSchema,contract,edits);
                AggregateValue.planFilters(source,to,contract,edits);
                for (SequenceValue sequence:contract.sequenceCalls.values()) {
                    TextEdit edit=sequence.edit(source,destination,targetSchema,session);
                    if (edit!=null) edits.add(edit);
                }
                Set<Integer> qualifiedStarts=new HashSet<>();
                for (Map.Entry<Span,String> entry:contract.requiredOwners.entrySet()) {
                    edits.add(qualifier(contract,entry.getKey(),entry.getValue(),to,Rule.MAPPED_OBJECT));
                    qualifiedStarts.add(entry.getKey().start);
                }
                for (Map.Entry<Span,List<String>> entry:contract.implicitOwners.entrySet()) {
                    List<String> physical=entry.getValue();
                    if (targetSchema.requiresQualification(physical)) {
                        Span at=entry.getKey();
                        edits.add(qualifier(contract,at,physical.get(0),to,Rule.MAPPED_OBJECT));
                        qualifiedStarts.add(at.start);
                    }
                }
                for (Map.Entry<Span,String> identifier:contract.names.entrySet()) {
                    Span range=identifier.getKey();
                    String raw=range.in(sql),spelling;
                    try {
                        spelling=SchemaCatalog.identifierSpelling(raw,identifier.getValue(),to,
                                destination,qualifiedStarts.contains(range.start)?
                                        IdentifierRules.Position.AFTER_DOT:contract.namePosition(range));
                    } catch (SqlProblem problem) { throw problem.atOffset(range.start); }
                    Rule rule=contract.mappedNames.contains(range)?Rule.MAPPED_OBJECT:Rule.IDENTIFIER;
                    if (!raw.equals(spelling)) edits.add(new TextEdit(range,raw,spelling,rule.id));
                }
                for (Map.Entry<Span,String> alias:contract.labelAliases.entrySet()) {
                    Span at=alias.getKey();
                    IdentifierRules.requireLabel(alias.getValue(),destination,at.start);
                    String text=" AS "+SchemaCatalog.quoteIdentifier(alias.getValue(),to);
                    edits.add(contract.postfixClosings.contains(at)?
                            TextEdit.insertion(at.start,text,Rule.PROJECTION_LABEL.id,Rule.POSTFIX_CAST.id):
                            new TextEdit(at,"",text,Rule.PROJECTION_LABEL.id));
                }
            }
            SqlSyntax.checkpoint(0);
            edits.sort(TextEdit.ORDER);
            TextEdit.Preview output=new TextEdit.Preview(sql,limits.maxFileBytes);
            for (TextEdit edit : edits) {
                SqlSyntax.checkpoint(edit.range.start);
                if (!output.append(edit)) throw new SqlProblem("PATCH_CONFLICT",edit.range.start);
            }
            if (output.oversized()) throw new SqlProblem("PATCH_SIZE_LIMIT",0);
            // External mapper candidates go through the same independent
            // target parser and patch ownership checks as generated text.
            String candidate=keyContract!=null && keyContract.suppliedCandidate!=null?
                    keyContract.suppliedCandidate:output.finish();
            List<BindContract> generatedKeys=keyContract==null?Collections.emptyList():keyContract.binding(source,contract);
            SqlSyntax parsedTarget;
            try {
                parsedTarget=new SqlSyntax(candidate,destination,limits,bindings,inferredBindings,trailingSemicolon,prepared,parameters,origin);
            } catch (SqlProblem problem) {
                throw SqlVerifier.rejectedTarget(problem,sql,candidate,edits,null);
            }
            QueryContract verified=SqlVerifier.verify(source,contract,parsedTarget,targetSchema,edits,session);
            if (keyContract!=null) {
                List<BindContract> targetKeys=keyContract.binding(parsedTarget,verified);
                if (!generatedKeys.equals(targetKeys)) throw new SqlProblem("SELECT_KEY_RETURN_CONTRACT_REQUIRED",0);
            }
            String before=from.id()+"@"+origin.version,after=to.id()+"@"+destination.version;
            Map<Span,Integer> fields=contract!=null && contract.definition!=null && verified!=null &&
                    verified.definition!=null?contract.definition.fieldOrigins():Collections.emptyMap();
            int delta=0;
            for (int i=0;i<edits.size();i++) {
                TextEdit edit=edits.get(i);
                if ((i&127)==0) SqlSyntax.checkpoint(edit.range.start);
                int start=edit.range.start+delta;
                Span changed=new Span(start,start+edit.replacement.length());
                Integer field=fields.get(edit.range);
                QueryContract.OutputSite site=contract==null?null:contract.outputSite(edit);
                if (Rule.DML_RETURN_ROWS.id.equals(edit.rule) && contract!=null && verified!=null &&
                        contract.mutation!=null && verified.mutation!=null &&
                        contract.mutation.result!=null && verified.mutation.result!=null) {
                    edits.set(i,edit.withEvidence(contract.mutation.result.evidence(before),
                            verified.mutation.result.evidence(after)));
                } else if (site!=null && verified!=null) {
                    edits.set(i,edit.withEvidence(site.evidence(contract,before),site.evidence(verified,after)));
                } else if (Rule.DDL_INDEX.id.equals(edit.rule) && contract!=null && contract.definition!=null &&
                        contract.definition.index!=null && verified!=null && verified.definition!=null &&
                        verified.definition.index!=null) {
                    edits.set(i,edit.withEvidence(before+" "+contract.definition.index.evidence(),
                            after+" "+verified.definition.index.evidence()));
                } else if (field!=null && (Rule.DDL_TYPE.id.equals(edit.rule) || Rule.DDL_FINITE.id.equals(edit.rule) ||
                        Rule.DDL_NULLABILITY.id.equals(edit.rule))) {
                    edits.set(i,edit.withEvidence(contract.definition.fieldEvidence(field,before),
                            verified.definition.fieldEvidence(field,after)));
                } else {
                    edits.set(i,edit.withEvidence(
                            contract==null?before:contract.evidence(edit.range,before),
                            verified==null?after:verified.evidence(changed,after)));
                }
                delta=changed.end-edit.range.end;
            }
            SqlSyntax.checkpoint(0);
            if (session!=null) {
                session.allocate(contract,verified);
                session.accept(verified,origin,destination);
            }
            if (tables!=null && contract!=null && contract.definition!=null && verified!=null && verified.definition!=null) {
                tables.original=contract;
                tables.candidate=verified;
            }
            return new SqlPlan(edits.isEmpty() ? SqlPlan.Status.UNCHANGED : SqlPlan.Status.READY_STATIC,
                    "","","",0,candidate,edits,TemporalFormat.YearBasis.UNKNOWN,
                    closedRead,generatedKeys,contract==null || contract.mutation==null || verified==null?null:
                            contract.mutation.verifiedDriverKey(verified.mutation),verified,contract,source);
        } catch (SqlProblem problem) {
            try {
                problem.requireRetryable();
                boolean isolated=closedRead && source!=null && CommentRules.unchangedLexicalRoles(source,destination);
                boolean local=source!=null && source.isolatedProjection==problem &&
                        CommentRules.unchangedLexicalRoles(source,destination);
                return SqlPlan.unresolved(sql,problem,isolated,contract,source,observed,local);
            } catch (SqlProblem stopped) {
                return SqlPlan.unresolved(sql,stopped,false);
            }
        }
    }

    private static TextEdit qualifier(QueryContract contract,Span at,String owner,Dialect target,Rule rule)
            throws SqlProblem {
        String prefix=SchemaCatalog.quoteIdentifier(owner,target)+".";
        return contract.postfixOpenings.containsKey(at)?
                TextEdit.insertion(at.start,prefix,rule.id,Rule.POSTFIX_CAST.id):new TextEdit(at,"",prefix,rule.id);
    }

    static void scalarEdits(SqlSyntax source,DialectProfile destination,SchemaCatalog targetSchema,
                            QueryContract contract,List<TextEdit> edits) throws SqlProblem {
        String sql=source.sql;
        Dialect from=source.dialect,to=destination.dialect;
        for (Map.Entry<Span,FormattedTimestamp.Slot> entry:contract.formats.entrySet()) {
            Span span=entry.getKey();
            String current=span.in(sql),desired=entry.getValue().lower(current,source.profile,destination,span.start);
            if (!desired.equals(current)) edits.add(new TextEdit(span,current,desired,Rule.TIMESTAMP_FORMAT.id));
        }
        for (MappedFunction call:contract.mappedFunctions.values()) call.plan(sql,destination,targetSchema,edits);
        for (TextTrim trim:contract.textTrims) edits.addAll(trim.edits(source,destination));
        for (Map.Entry<Span,Integer> position:contract.slicePositions.entrySet()) {
            String raw=position.getKey().in(sql);
            if (FunctionContracts.rewriteSlicePosition(raw,to))
                edits.add(new TextEdit(position.getKey(),raw,position.getValue().toString(),Rule.STRING_SLICE.id));
        }
        if (!FunctionContracts.spacePadding(destination))
            for (Span slot:contract.paddingArguments) if (slot.start==slot.end)
                edits.add(new TextEdit(slot,"",", ' '",Rule.STRING_PAD.id));
        for (Map.Entry<Span,TextValue> call:contract.characterCalls.entrySet()) {
            Span span=call.getKey();
            String current=span.in(sql);
            TextValue.Op operation=call.getValue().op;
            Rule rule=FunctionContracts.characterRule(operation);
            if (rule==null) throw new SqlProblem("TEXT_FUNCTION_CHARACTER_UNIT_REQUIRED",span.start);
            if (operation==TextValue.Op.SUBSTRING && FunctionContracts.substring(to,current)) continue;
            String desired=FunctionContracts.characterSpelling(to,operation);
            if (desired==null) throw new SqlProblem(rule==Rule.STRING_PAD?
                    "TEXT_PADDING_TARGET_REQUIRED":"NUMERIC_FORMAT_TARGET_REQUIRED",span.start);
            if (FunctionContracts.sameNativeSpelling(current,desired)) continue;
            desired=FunctionContracts.builtinCase(current,desired);
            edits.add(new TextEdit(span,current,desired,rule.id));
        }
        for (Span span:contract.binaryCollations) {
            String current=span.in(sql),desired=FunctionContracts.patternCollation(destination);
            if (desired==null) throw new SqlProblem("TEXT_COLLATION_TARGET_REQUIRED",span.start);
            if (!current.equals(desired) && !FunctionContracts.isBinaryCollation(current,to))
                edits.add(new TextEdit(span,current,desired,Rule.BINARY_COLLATION.id));
        }
        for (NumericDisplay display:contract.numericLocales) edits.addAll(display.edits(source,to));
        for (Span span:contract.decimalReplacements.keySet()) {
            String current=span.in(sql);
            String desired=FunctionContracts.sameNativeSpelling(current,NumericDisplay.swapFunction(from))?
                    NumericDisplay.swapFunction(to):NumericDisplay.replacementFunction(to);
            if (desired==null) throw new SqlProblem("NUMERIC_FORMAT_TARGET_REQUIRED",span.start);
            if (!FunctionContracts.sameNativeSpelling(current,desired))
                edits.add(new TextEdit(span,current,FunctionContracts.builtinCase(current,desired),Rule.NUMERIC_DECIMAL_WRAPPER.id));
        }
        for (Map.Entry<Span,FunctionContracts.Invocation> entry : contract.functions.entrySet()) {
            Span span = entry.getKey();
            String current=span.in(sql);
            String desired = current;
            Rule rule;
            if (entry.getValue().operation == ExpressionReader.Operation.ABSOLUTE) {
                rule = Rule.ABSOLUTE;
                if (to != Dialect.POSTGRESQL && to != Dialect.SQLSERVER)
                    throw new SqlProblem("FUNCTION_OVERLOAD_EVIDENCE_REQUIRED", span.start);
                String local = FunctionContracts.localSpelling(current);
                if (to == Dialect.POSTGRESQL && !current.contains(".")) desired = "pg_catalog." + local;
                if (to == Dialect.SQLSERVER) desired = local;
            } else {
                rule = Rule.FIRST_NON_NULL;
                desired=FunctionContracts.nullFallbackName(current,to);
            }
            if (!desired.equals(current)) edits.add(new TextEdit(span,current,desired,rule.id));
        }
        for (Span span:contract.nullFallbacks.keySet()) {
            String current=span.in(sql),desired=FunctionContracts.nullFallbackName(current,to);
            if (!current.equals(desired)) edits.add(new TextEdit(span,current,desired,Rule.FIRST_NON_NULL.id));
        }
        for (Map.Entry<Span,TemporalValue> literal:contract.temporals.entrySet()) {
            Span span=literal.getKey();
            String raw=span.in(sql),nativeInput=literal.getValue().lowerInput(source,to);
            if (!raw.equals(nativeInput)) edits.add(new TextEdit(span,raw,nativeInput,Rule.TEMPORAL_INPUT.id));
        }
        for (NumericRounding rounding:contract.roundings) edits.addAll(rounding.edits(source,destination));
        for (NumericPower power:contract.powers) {
            String original=power.function.in(sql);
            String name=FunctionContracts.localSpelling(original);
            String nativeName=to==Dialect.POSTGRESQL?"pg_catalog."+name:name;
            if (from!=to && !Token.sameWord(original,nativeName))
                edits.add(new TextEdit(power.function,original,nativeName,Rule.NUMERIC_POWER.id));
        }
        for (CalendarField field:contract.calendarFields) edits.addAll(field.edits(source,destination));
        for (TemporalDifference difference:contract.differences) difference.plan(source,to,edits);
        for (TemporalTruncation truncation:contract.truncations) truncation.plan(source,destination,edits);
        for (TemporalShift shift:contract.temporalShifts) edits.addAll(shift.edits(source,to));
        for (DateInput date:contract.dateInputs) edits.addAll(date.edits(source,to));
        for (JsonPresence predicate:contract.jsonPredicates) edits.addAll(predicate.edits(source,destination));
        for (JsonScalar json:contract.jsonScalars) edits.addAll(json.edits(source,destination));
        for (BinaryValue binary:contract.binaries) edits.addAll(binary.edits(source,to));
        for (ClockValue clock:contract.clocks) edits.addAll(clock.edits(source,destination));
        expressionEdits(source,to,contract,edits);
        for (QueryContract.PredicateCast cast:contract.predicateCasts) {
            Span suffix=new Span(cast.separator.start,cast.closing.end);
            if (cast.opening.start<cast.opening.end)
                edits.add(new TextEdit(cast.opening,cast.opening.in(sql),"",Rule.DROP_IDENTITY_CAST.id));
            edits.add(new TextEdit(suffix,suffix.in(sql),"",Rule.DROP_IDENTITY_CAST.id));
        }
        for (Map.Entry<Span,String> cast:contract.castSyntax.entrySet())
            edits.add(new TextEdit(cast.getKey(),cast.getKey().in(sql),cast.getValue(),Rule.POSTFIX_CAST.id));
        for (NumericDivision division:contract.divisions) edits.addAll(division.edits(source,to));
        edits.addAll(TextJoin.edits(contract.textJoins,source,destination).values());
        // Search syntax depends on physical operand order, shared by every branch.
        for (NumericChoices<TextSearch> search:contract.searches.values())
            edits.addAll(search.values.get(0).edits(source,to));
        for (NumericChoices<TextLength> length:contract.textLengths.values()) {
            TextEdit edit=TextLength.edit(length.values,source,destination);
            if (edit!=null) edits.add(edit);
        }
        if (from!=to) for (Map.Entry<Span,ExpressionReader.LogicalCast> slot:contract.logicalCasts.entrySet()) {
            Span span=slot.getKey();
            ExpressionReader.LogicalCast value=slot.getValue();
            String original=span.in(sql);
            String replacement=span.equals(value.name)?
                    FunctionContracts.builtinCase(original,SqlType.logicalResult(to).nativeName):
                    to==Dialect.POSTGRESQL?(value.truth?"TRUE":"FALSE"):(value.truth?"1":"0");
            edits.add(new TextEdit(span,original,replacement,Rule.LOGICAL_CAST.id));
        }
        for (Map.Entry<Span,SqlType> cast : contract.casts.entrySet()) {
            Span span = cast.getKey();
            SqlType domain=cast.getValue();
            String originalType = span.in(sql);
            String nativeType;
            Rule rule;
            if (SqlType.BoundedNumber.identify(originalType,from)!=null) {
                if (from==to) continue;
                if (!domain.knownNumericDomain(to)) throw new SqlProblem("TARGET_DECIMAL_DOMAIN_LOSS",span.start);
                nativeType=to.decimalCast+"("+domain.precision+","+domain.scale+")";
                rule=Rule.BOUNDED_NUMBER_CAST;
            } else if (domain.binaryFloat()) {
                rule=Rule.BINARY_FLOAT_CAST;
                nativeType=domain.floatCast(to);
                if (nativeType==null) throw new SqlProblem("FLOAT_TARGET_DOMAIN_REQUIRED",span.start);
                if (Token.sameWord(nativeType,originalType)) continue;
            } else if (domain.family==SqlType.Family.CHARACTER) {
                rule=domain.fixedWidth?Rule.FIXED_CHARACTER_CAST:Rule.CHARACTER_CAST;
                if (domain.textWidth!=DialectProfile.TextWidth.UNCONFIRMED && domain.textWidth!=destination.textWidth &&
                        (!domain.singleByteResult || destination.textWidth==DialectProfile.TextWidth.UNCONFIRMED))
                    throw new SqlProblem("TEXT_UNICODE_WIDTH_REQUIRED",span.start);
                if (domain.fixedWidth) {
                    if (SqlType.fixedCharacterCast(to,originalType)) continue;
                    if (to.has(Dialect.Feature.VARIABLE_CHAR_CAST)) throw new SqlProblem("TEXT_FIXED_WIDTH_TARGET_REQUIRED",span.start);
                    nativeType="CHAR";
                } else {
                    if (SqlType.variableCharacterCast(to,originalType)) continue;
                    nativeType=SqlType.characterCastName(to);
                }
            } else if (domain.temporal()) {
                rule=Rule.TIMESTAMP_CAST;
                nativeType=TemporalValue.targetType(domain,to,span.start);
                if (from!=to && domain.implicitFraction && !domain.fractionDigits.equals(to.implicitFraction(nativeType)))
                    nativeType+="("+domain.fractionDigits+")";
                if (Token.sameWord(nativeType,originalType)) continue;
            } else if (domain.integer!=null) {
                rule=Rule.SIGNED_CAST;
                if (IntegerType.resolve(to,originalType)==domain.integer) continue;
                nativeType=domain.integer.spelling(to);
            } else {
                rule=Rule.EXACT_DECIMAL;
                if (!domain.knownNumericDomain(to)) throw new SqlProblem("TARGET_DECIMAL_DOMAIN_LOSS",span.start);
                if (to.decimalCast(originalType)) continue;
                nativeType=to.decimalCast;
            }
            if (nativeType == null) throw new SqlProblem("TARGET_TYPE_EVIDENCE_REQUIRED", span.start);
            edits.add(new TextEdit(span,originalType,FunctionContracts.builtinCase(originalType,nativeType),rule.id));
        }
    }

    private static void expressionEdits(SqlSyntax source,Dialect to,QueryContract contract,List<TextEdit> edits)
            throws SqlProblem {
        String sql=source.sql;
        Dialect from=source.dialect;
        if (from==to) return;
        if (Rule.DIGIT_PATTERN.applicable(from,to)) for (TextPattern.Predicate test:contract.patternPredicates) {
            if (test.translated==null) continue;
            String keyword=test.operator.in(sql);
            edits.add(new TextEdit(test.operator,keyword,FunctionContracts.builtinCase(keyword,"LIKE"),Rule.DIGIT_PATTERN.id));
            edits.add(new TextEdit(test.literal,test.literal.in(sql),"'"+test.translated+"'",Rule.DIGIT_PATTERN.id));
        }
        for (QueryContract.BitMask mask:contract.bitMasks) {
            if (from!=Dialect.ORACLE && to!=Dialect.ORACLE) {
                String operator=mask.operation.operator(to);
                if (!operator.equals(mask.separator.in(sql))) {
                    // PostgreSQL tokenizes an adjacent sign as part of an operator (#- is JSON deletion).
                    if (to==Dialect.POSTGRESQL && mask.separator.end<sql.length() &&
                            "+-".indexOf(sql.charAt(mask.separator.end))>=0) operator+=" ";
                    edits.add(new TextEdit(mask.separator,mask.separator.in(sql),operator,Rule.BITWISE.id));
                }
                continue;
            }
            String token;
            if (mask.name!=null) {
                edits.add(new TextEdit(mask.name,mask.name.in(sql),"",Rule.BITWISE.id));
                token=mask.separator.end<sql.length() && "+-".indexOf(sql.charAt(mask.separator.end))>=0?"& ":"&";
            } else {
                edits.add(new TextEdit(new Span(mask.start,mask.start),"","BITAND(",Rule.BITWISE.id));
                edits.add(new TextEdit(new Span(mask.end,mask.end),"",")",Rule.BITWISE.id));
                token=",";
            }
            edits.add(new TextEdit(mask.separator,mask.separator.in(sql),token,Rule.BITWISE.id));
        }
        for (Map.Entry<Span,String> literal:contract.textLiterals.entrySet()) {
            Span span=literal.getKey();
            if (sql.charAt(span.start)!='\'')
                edits.add(new TextEdit(span,span.in(sql),LiteralQuotes.ordinary(literal.getValue()),Rule.STRING_QUOTE.id));
        }
        if (contract.truthForms.isEmpty() || DialectGrammar.nativeTruthTest(to)) return;
        for (QueryContract.TruthForm form:contract.truthForms) {
            if (form.suffix==null) continue;
            int first=source.activeIndexAt(form.suffix.start),last=first+(form.negated?2:1);
            if (last>=source.active.size() || source.active.get(last).span.end!=form.suffix.end)
                throw new SqlProblem("QUERY_SOURCE_RANGE_REQUIRED",form.suffix.start);
            // Only own the keywords. Every original gap, including a line
            // comment's terminator, stays between two active SQL tokens.
            Span is=source.active.get(first).span;
            String style=is.in(sql);
            String prefix=form.positive?"(CASE WHEN (":"(CASE WHEN NOT (";
            edits.add(new TextEdit(new Span(form.start,form.start),"",
                    Token.styleKeywords(style,prefix),Rule.BOOLEAN_TEST.id));
            for (int i=first;i<=last;i++) {
                Span token=source.active.get(i).span;
                String part=i==last?"0 END = "+(form.negated?"0)":"1)"):
                        i!=first?"1 ELSE":form.negated?") THEN":") THEN 1 ELSE";
                edits.add(new TextEdit(token,token.in(sql),Token.styleKeywords(style,part),Rule.BOOLEAN_TEST.id));
            }
        }
    }
}
