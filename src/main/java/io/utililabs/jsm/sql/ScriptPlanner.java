package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.*;
import java.util.*;

/** Unit plans are assembled only if all client boundaries remain valid in the target. */
public final class ScriptPlanner {
    private final SqlEngine engine;
    private final boolean scriptOwnsTransaction;
    public ScriptPlanner() { this(new SqlEngine()); }
    public ScriptPlanner(SqlEngine engine) { this(engine,false); }
    public ScriptPlanner(SqlEngine engine,boolean scriptOwnsTransaction) {
        if (engine==null) throw new IllegalArgumentException("SQL_ENGINE_CONFIGURATION_REQUIRED");
        this.engine=engine; this.scriptOwnsTransaction=scriptOwnsTransaction;
    }
    /** Apply the same output budget to the enclosing document and to each SQL unit. */
    public TextEdit.Preview preview(String source) { return new TextEdit.Preview(source,engine.limits.maxFileBytes); }

    public void checkBlockMarkers(String open,String close) {
        ParameterStyle style=engine.parameters();
        if (style!=null) {
            style.requireDistinctMarker(open);
            style.requireDistinctMarker(close);
        }
    }
    public SqlLexer blockLexer(String text,DialectProfile profile) {
        return new SqlLexer(text,profile,SqlLexer.Templates.NONE,engine.parameters(),false);
    }
    public ScriptPlanner withEngine(SqlEngine scoped) { return new ScriptPlanner(scoped,scriptOwnsTransaction); }

    public SqlPlan plan(String text, Dialect from, Dialect to) {
        if (from==null || to==null) return SqlPlan.invalidInput(text,"SQL_INPUT_REQUIRED");
        return plan(text,new DialectProfile(from,null),new DialectProfile(to,null));
    }
    public SqlPlan plan(String text, DialectProfile from, DialectProfile to) {
        return inspect(text,from,to).aggregate;
    }

    public static final class Item {
        public final ScriptLayout.Unit unit;
        public final SqlPlan result;
        public final String dependencyGroup;
        /** Earlier zero-based item indices required for sequence or identity allocation. */
        public final Set<Integer> allocationSources;
        private final boolean transactionMember;
        public boolean isStatement() { return statement(unit); }
        public Set<SqlPlan.Feature> features() {
            SqlPlan.Feature kind;
            switch (unit.kind) {
                case ROUTINE: kind=SqlPlan.Feature.ROUTINE; break;
                case BATCH: kind=SqlPlan.Feature.BATCH; break;
                case CLIENT_COMMAND: kind=SqlPlan.Feature.CLIENT_COMMAND; break;
                case SQL:
                    if (transactionMember) kind=SqlPlan.Feature.TRANSACTION;
                    else kind=null;
                    break;
                default: return result.features;
            }
            EnumSet<SqlPlan.Feature> features=EnumSet.noneOf(SqlPlan.Feature.class);
            if (kind!=null) features.add(kind);
            if (unit.kind==ScriptLayout.Kind.SQL) {
                switch (unit.keyword) {
                    case "CALL": case "EXEC": case "EXECUTE":
                        features.add(SqlPlan.Feature.ROUTINE); break;
                    case "PREPARE": case "DEALLOCATE": features.add(SqlPlan.Feature.DYNAMIC_SQL); break;
                    case "LOCK": case "UNLOCK": features.add(SqlPlan.Feature.LOCK); break;
                    default: break;
                }
                if (unit.changesProfile || unit.changesTransaction || result.diagnostic.equals("SESSION_PROFILE_CHANGE") ||
                        result.diagnostic.equals("TRANSACTION_SESSION_CONTRACT_REQUIRED"))
                    features.add(SqlPlan.Feature.SESSION_CHANGE);
                if (result.diagnostic.startsWith("DYNAMIC_")) features.add(SqlPlan.Feature.DYNAMIC_SQL);
            }
            if (features.isEmpty()) return result.features;
            features.addAll(result.features);
            return Collections.unmodifiableSet(features);
        }
        Item(ScriptLayout.Unit unit,SqlPlan result) { this(unit,result,"",false); }
        Item(ScriptLayout.Unit unit,SqlPlan result,String group,boolean transactionMember) {
            this(unit,result,group,transactionMember,Collections.emptySet());
        }
        private Item(ScriptLayout.Unit unit,SqlPlan result,String group,boolean transactionMember,Set<Integer> sources) {
            allocationSources=sources;
            this.unit=unit; this.result=result; dependencyGroup=group; this.transactionMember=transactionMember;
        }
    }

    public static final class Analysis {
        public final SqlPlan aggregate;
        // The file consumer reports each item separately, including the
        // failed one. Preserve the additional layout diagnostic for it.
        private final SqlPlan scriptOutcome;
        public SqlPlan scriptOutcome() { return scriptOutcome; }
        public final List<Item> items;
        public final List<TextEdit> verifiedEdits;
        private final boolean independent;
        private final boolean scriptDiagnostic;
        /** A layout or transaction diagnostic with no individual statement owner. */
        public boolean hasScriptDiagnostic() { return scriptDiagnostic; }
        private final int statements;
        public boolean independentRead() { return independent; }
        public int statementCount() { return statements; }
        Analysis(SqlPlan aggregate,List<Item> items) {
            this(aggregate,items,aggregate.edits);
        }
        Analysis(SqlPlan aggregate,List<Item> items,List<TextEdit> verifiedEdits) {
            this(aggregate,items,verifiedEdits,false);
        }
        private Analysis(SqlPlan aggregate,List<Item> items,List<TextEdit> verifiedEdits,boolean incomplete) {
            this(aggregate,items,verifiedEdits,incomplete,aggregate);
        }
        private Analysis(SqlPlan aggregate,List<Item> items,List<TextEdit> verifiedEdits,boolean incomplete,SqlPlan outcome) {
            boolean isolated=!incomplete && (aggregate.diagnostic.isEmpty() || !verifiedEdits.isEmpty());
            int count=0;
            long changes=0;
            Item failed=null;
            boolean owned=false;
            Set<SqlPlan.Feature> detected=EnumSet.noneOf(SqlPlan.Feature.class);
            detected.addAll(aggregate.features);
            Set<String> shapes=new LinkedHashSet<>(aggregate.sqlShapes);
            for (Item item:items) {
                detected.addAll(item.features());
                shapes.addAll(item.result.sqlShapes);
                if (failed==null && item.result.status==SqlPlan.Status.FAILED) failed=item;
                if (!item.result.diagnostic.isEmpty() && aggregate.diagnostic.equals(item.result.diagnostic) &&
                        aggregate.offset==item.unit.span.start+item.result.offset) owned=true;
                changes+=item.result.edits.size();
                if (statement(item.unit)) count++;
                if (item.unit.kind!=ScriptLayout.Kind.TRIVIA &&
                        (item.unit.kind!=ScriptLayout.Kind.SQL || !item.result.independentRead)) isolated=false;
            }
            // A blocked script can retain findings but no edits. A verified
            // script must have exactly one partition per reported owner.
            if ((!verifiedEdits.isEmpty() || aggregate.diagnostic.isEmpty()) && changes!=verifiedEdits.size())
                throw new IllegalStateException("SCRIPT_PATCH_COUNT_INTERNAL_FAILURE");
            statements=incomplete || items.isEmpty() && !aggregate.diagnostic.isEmpty()?-1:count;
            independent=isolated && count>0 && failed==null;
            SqlPlan combined=aggregate.withScriptEvidence(detected,shapes);
            scriptOutcome=outcome==aggregate?combined:outcome;
            scriptDiagnostic=(outcome!=aggregate || !owned) && !outcome.diagnostic.isEmpty();
            if (failed!=null && aggregate.status==SqlPlan.Status.REVIEW_REQUIRED &&
                    !"CANCELLED".equals(aggregate.diagnostic)) {
                // A malformed tail must not downgrade an internal failure
                // when a container consumes only the whole-script result.
                SqlPlan failure=failed.result;
                this.aggregate=new SqlPlan(SqlPlan.Status.FAILED,failure.diagnostic,failure.subject,failure.valueFlow,
                        failed.unit.span.start+failure.offset,aggregate.candidate,Collections.emptyList(),failure.inputYear)
                        .withScriptEvidence(detected,shapes);
            } else this.aggregate=combined;
            this.items=items.isEmpty()?Collections.emptyList():Collections.unmodifiableList(new ArrayList<>(items));
            this.verifiedEdits=failed!=null?Collections.emptyList():verifiedEdits==aggregate.edits?aggregate.edits:verifiedEdits.isEmpty()?
                    Collections.emptyList():Collections.unmodifiableList(new ArrayList<>(verifiedEdits));
        }
    }

    public Analysis inspect(String text, DialectProfile from, DialectProfile to) {
        return inspect(text,from,to,ignored->{},()->{});
    }

    public Analysis inspect(String text,DialectProfile from,DialectProfile to,java.util.function.IntConsumer discovered,Runnable processed) {
        return inspect(text,from,to,discovered,processed,()->false);
    }

    public Analysis inspect(String text,DialectProfile from,DialectProfile to,java.util.function.IntConsumer discovered,Runnable processed,
                            java.util.function.BooleanSupplier cancelled) {
        return SqlSyntax.scoped(()->analyzeScript(text,from,to,discovered,processed,cancelled),cancelled);
    }

    private Analysis analyzeScript(String text,DialectProfile from,DialectProfile to,java.util.function.IntConsumer discovered,
                                   Runnable processed,java.util.function.BooleanSupplier cancelled) {
        if (text==null || from==null || to==null || discovered==null || processed==null || cancelled==null)
            return new Analysis(SqlPlan.invalidInput(text,"SQL_INPUT_REQUIRED"),Collections.emptyList());
        if (engine.oversized(text))
            return new Analysis(SqlPlan.invalidInput(text,"SQL_SIZE_LIMIT"),Collections.emptyList());
        List<TextEdit> edits = new ArrayList<>();
        List<Item> findings=new ArrayList<>();
        SqlProblem firstProblem=null;
        TextEdit.Preview output=preview(text);
        long produced=0;
        int overflow=-1;
        TransactionCommand.Flow transaction=new TransactionCommand.Flow(scriptOwnsTransaction);
        SequenceValue.Session sequences=new SequenceValue.Session(scriptOwnsTransaction);
        boolean analyzed=false;
        try {
            ScriptLayout layout=ScriptLayout.inspect(text,from,engine.parameters(),to.dialect);
            List<ScriptLayout.Unit> units=layout.completed();
            int[] outputEnds=new int[units.size()];
            boolean independent=true;
            boolean readBatches=from.dialect!=to.dialect && layout.failure()==null;
            boolean hasBatch=false,convertedBatch=false,readInBatch=false;
            String sessionGroup="";
            boolean clientExit=false;
            String transactionGroup="";
            String schemaGroup="";
            int statements=0;
            int schemaEnd=text.length();
            boolean declares=false,writes=false;
            int inspected=0;
            for (ScriptLayout.Unit unit:units) {
                if ((++inspected&1023)==0) SqlSyntax.checkpoint(unit.span.start);
                if (statement(unit)) statements++;
                if (unit.kind==ScriptLayout.Kind.TRIVIA || unit.kind==ScriptLayout.Kind.TERMINATOR) continue;
                if (clientBoundary(unit)) {
                    hasBatch=true;
                    if (!"GO".equals(unit.keyword) && !"SEND".equals(unit.keyword)) readBatches=false;
                } else if (unit.kind!=ScriptLayout.Kind.SQL || !("SELECT".equals(unit.keyword) || "WITH".equals(unit.keyword)))
                    readBatches=false;
                // A later boundary cannot invalidate the already closed prefix.
                if (unit.span.start>=schemaEnd) continue;
                if (unit.kind!=ScriptLayout.Kind.SQL || unit.changesProfile || unit.changesTransaction)
                    schemaEnd=unit.span.start;
                // With persistent DDL committed on both ends, a verified
                // transaction control cannot roll back an installed schema.
                // A failed control still expires the overlay in the planning pass.
                else if (scriptOwnsTransaction && from.dialect.has(Dialect.Feature.DDL_COMMIT) &&
                        to.dialect.has(Dialect.Feature.DDL_COMMIT) &&
                        TransactionCommand.recognizes(unit.keyword,from.dialect)) continue;
                else if ("INSERT".equals(unit.keyword) || "UPDATE".equals(unit.keyword) ||
                        "DELETE".equals(unit.keyword) || "MERGE".equals(unit.keyword)) writes=true;
                else if ("CREATE".equals(unit.keyword) || "ALTER".equals(unit.keyword)) {
                    // Do not assume a DDL after a write preserves transaction state.
                    if (writes) schemaEnd=unit.span.start;
                    else declares=true;
                }
                else if (!"COMMENT".equals(unit.keyword) &&
                        !"SELECT".equals(unit.keyword) && !"WITH".equals(unit.keyword)) schemaEnd=unit.span.start;
            }
            // Removal of a client boundary couples both neighboring statements.
            // Carry the same component into partial-apply and reference analysis.
            String readGroup=hasBatch && readBatches?"read-batches":"";
            SqlEngine.ScriptTables tables=declares && statements>1?engine.scriptTables(from,to):null;
            if (layout.failure()==null) discovered.accept(statements);
            for (int index=0;index<units.size();index++) {
                ScriptLayout.Unit unit=units.get(index);
                // Layout checks the first token and long lexical runs with this same scope.
                if (index>0) SqlSyntax.checkpoint(unit.span.start);
                if (tables!=null && unit.span.start>=schemaEnd) tables=tables.invalidate();
                String raw = unit.span.in(text);
                switch (unit.kind) {
                    case TERMINATOR:
                        boolean mergeEnd="MERGE".equals(unit.keyword);
                        if (!raw.isEmpty() || !mergeEnd && to.dialect.has(Dialect.Feature.TSQL_BATCH_BODY)) {
                            produced+=raw.length();
                            break;
                        }
                        // No isolated apply for either half of an implicit batch.
                        independent=false;
                        if (mergeEnd) {
                            if (index==0 || !"MERGE".equals(units.get(index-1).keyword) ||
                                    !DialectGrammar.requiresMergeTerminator(from.dialect,to.dialect))
                                throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",unit.span.start);
                        } else if (!from.dialect.has(Dialect.Feature.TSQL_BATCH_BODY) || index==0 || index+1>=units.size() ||
                                !statement(units.get(index-1)) || !statement(units.get(index+1)))
                            throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",unit.span.start);
                        if (firstProblem!=null) break;
                        TextEdit delimiter=new TextEdit(new Span(0,0),"",";",Rule.STATEMENT_TERMINATOR.id)
                                .withEvidence(from.dialect.id()+"@"+from.version,to.dialect.id()+"@"+to.version);
                        TextEdit inserted=delimiter.remap(unit.span,"",";");
                        if (!output.append(inserted)) throw new SqlProblem("PATCH_CONFLICT",unit.span.start);
                        edits.add(inserted);
                        findings.add(new Item(unit,new SqlPlan(SqlPlan.Status.READY_STATIC,"",0,";",
                                Collections.singletonList(delimiter)),findings.get(findings.size()-1).dependencyGroup,false));
                        produced++;
                        break;
                    case ROUTINE:
                    case CLIENT_COMMAND:
                    case BATCH:
                    case SQL:
                    case TRIVIA:
                        sequences.beginStatement(findings.size());
                        boolean semicolon=unit.kind==ScriptLayout.Kind.SQL && index+1<units.size() &&
                                units.get(index+1).kind==ScriptLayout.Kind.TERMINATOR &&
                                (";".equals(units.get(index+1).span.in(text)) || "MERGE".equals(units.get(index+1).keyword));
                        boolean submit=readBatches && readInBatch && clientBoundary(unit);
                        SqlPlan item;
                        try {
                            item=unit.limitOffset>=0?unresolved(raw,new SqlProblem("TOKEN_LIMIT",unit.limitOffset)):
                                    submit?submission(raw,units.get(index-1).kind==ScriptLayout.Kind.SQL,from,to):
                                    unit.nesting>engine.limits.maxParseDepth?
                                    unresolved(raw,new SqlProblem("PARSE_DEPTH_LIMIT",unit.nestingOffset)):
                                    unit.conditional && statement(unit)?
                                    unresolved(raw,new SqlProblem("CLIENT_CONDITIONAL_PATH_REQUIRED",unit.diagnosticOffset-unit.span.start)):
                                    clientExit && statement(unit)?
                                    unresolved(raw,new SqlProblem("CLIENT_TERMINATION_PATH_REQUIRED",unit.diagnosticOffset-unit.span.start)):
                                    (unit.changesProfile || !sessionGroup.isEmpty()) && statement(unit)?
                                    unresolved(raw,new SqlProblem("SESSION_PROFILE_CHANGE",unit.diagnosticOffset-unit.span.start,
                                            unit.changesProfile?"SESSION_COMMAND":"SESSION_DEPENDENT")):
                                    (statements!=1 || layout.failure()!=null) && unit.kind==ScriptLayout.Kind.SQL && "DROP".equals(unit.keyword)?
                                    unresolved(raw,new SqlProblem("DDL_DROP_STANDALONE_REQUIRED",unit.diagnosticOffset-unit.span.start)):
                                    planUnit(unit,raw,from,to,semicolon,transaction,sequences,cancelled,tables);
                            // A produced prefix cannot shrink when later units are appended.
                            // Drop oversized expansions before keeping a candidate or publishing
                            // its schema effects. Independent units still receive diagnostics.
                            if (item.diagnostic.isEmpty() && item.candidate.length()>raw.length() &&
                                    produced+item.candidate.length()>engine.limits.maxFileBytes) {
                                if (overflow<0) overflow=unit.span.start;
                                throw new SqlProblem("PATCH_SIZE_LIMIT",0);
                            }
                            // The standalone parser cannot see a terminator just outside its slice.
                            if (item.diagnostic.isEmpty()) CommentRules.verifyContainerEnd(text,unit,item.edits,to.dialect);
                            if (tables!=null && unit.kind==ScriptLayout.Kind.SQL && item.diagnostic.isEmpty()) {
                                tables.accept(from.dialect,to.dialect);
                                if (tables.active() && schemaGroup.isEmpty())
                                    schemaGroup=transactionGroup.isEmpty()?"schema-"+unit.span.start:transactionGroup;
                            }
                            if (unit.kind==ScriptLayout.Kind.SQL) transaction.acceptBody(item,to.dialect);
                        } catch (SqlProblem boundary) {
                            item=unresolved(raw,boundary);
                        } catch (RuntimeException defect) {
                            item=SqlPlan.internalFailure(raw,defect,0);
                        }
                        if (!item.diagnostic.isEmpty()) {
                            if (tables!=null && (item.status==SqlPlan.Status.FAILED ||
                                    !"SELECT".equals(unit.keyword) && !"WITH".equals(unit.keyword)))
                                tables=tables.invalidate();
                            sequences.clear();
                            if (unit.changesTransaction || transaction.needsClosedBody() || unit.kind==ScriptLayout.Kind.BATCH ||
                                    unit.kind==ScriptLayout.Kind.CLIENT_COMMAND || unit.kind==ScriptLayout.Kind.ROUTINE ||
                                    TransactionCommand.recognizes(unit.keyword,from.dialect) ||
                                    item.diagnostic.equals("TRANSACTION_SESSION_CONTRACT_REQUIRED"))
                                transaction.invalidate(item.diagnostic);
                        }
                        if (item.diagnostic.equals("CANCELLED")) throw new SqlProblem("CANCELLED",unit.span.start+item.offset);
                        if (unit.kind==ScriptLayout.Kind.SQL) {
                            readInBatch=true;
                            readBatches&=item.closedRead && item.diagnostic.isEmpty();
                        } else if (clientBoundary(unit)) {
                            readInBatch=false;
                            convertedBatch|=submit;
                            readBatches&=submit;
                            independent=false;
                        }
                        independent&=unit.kind==ScriptLayout.Kind.SQL?item.independentRead:item.diagnostic.isEmpty();
                        // Keep the closing command in the same component. A chained
                        // completion owns both boundaries, so its successor stays coupled.
                        boolean control=unit.kind==ScriptLayout.Kind.SQL && TransactionCommand.recognizes(unit.keyword,from.dialect);
                        if (transactionGroup.isEmpty() && (transaction.needsClosedBody() || unit.changesTransaction ||
                                control && transaction.uncertain()))
                            transactionGroup="transaction-"+unit.span.start;
                        String group=schemaGroup.isEmpty()?transactionGroup:schemaGroup;
                        // A session change after an implicit boundary shares
                        // the preceding separator and owns the entire suffix.
                        if (group.isEmpty() && index>0 && implicit(units.get(index-1)) && !findings.isEmpty() &&
                                from.dialect.has(Dialect.Feature.TSQL_BATCH_BODY) && !to.dialect.has(Dialect.Feature.TSQL_BATCH_BODY))
                            group=findings.get(findings.size()-1).dependencyGroup;
                        if (unit.kind==ScriptLayout.Kind.CLIENT_COMMAND && "EXIT".equals(unit.keyword))
                            clientExit=true;
                        if (sessionGroup.isEmpty() && (unit.changesProfile || "SESSION_PROFILE_CHANGE".equals(item.diagnostic)))
                            sessionGroup=group.isEmpty()?"session-"+unit.span.start:group;
                        if (!sessionGroup.isEmpty()) group=sessionGroup;
                        if (!readGroup.isEmpty()) group=readGroup;
                        if (group.isEmpty() && semicolon && "MERGE".equals(units.get(index+1).keyword))
                            group="merge-"+unit.span.start;
                        if (group.isEmpty() && unit.kind==ScriptLayout.Kind.SQL && from.dialect.has(Dialect.Feature.TSQL_BATCH_BODY) &&
                                !to.dialect.has(Dialect.Feature.TSQL_BATCH_BODY)) {
                            // An inserted separator belongs to both adjacent statements.
                            // Carry its component through a chain, ending at the next
                            // explicit separator. Existing session/transaction owners win.
                            if (index+1<units.size() && implicit(units.get(index+1)))
                                group="implicit-"+unit.span.start;
                        }
                        if (unit.kind!=ScriptLayout.Kind.TRIVIA || !item.edits.isEmpty() || !item.diagnostic.isEmpty())
                            // Schema dependencies can outlive the transaction which installed them.
                            findings.add(new Item(unit,item,group,control || !transactionGroup.isEmpty(),sequences.dependencies()));
                        if (!transaction.needsClosedBody() && !transaction.uncertain()) transactionGroup="";
                        if (!item.diagnostic.isEmpty() && (firstProblem==null ||
                                item.status==SqlPlan.Status.FAILED && !firstProblem.getMessage().endsWith("INTERNAL_FAILURE")))
                            firstProblem=new SqlProblem(item.diagnostic,unit.span.start+item.offset,item.subject,item.valueFlow,item.inputYear);
                        for (TextEdit edit : item.edits) {
                            Span absolute = new Span(unit.span.start + edit.range.start, unit.span.start + edit.range.end);
                            TextEdit mapped=edit.remap(absolute,edit.original,edit.replacement);
                            if (!output.append(mapped)) throw new SqlProblem("PATCH_CONFLICT",absolute.start);
                            edits.add(mapped);
                        }
                        produced+=item.candidate.length();
                        break;
                    default: produced+=raw.length();
                }
                if (produced>engine.limits.maxFileBytes) {
                    if (overflow<0) overflow=unit.span.start;
                } else outputEnds[index]=(int)produced;
                if (statement(unit)) processed.run();
            }
            // The last progress callback can cancel a job even when a broken
            // suffix prevented discovery of the final statement count.
            SqlSyntax.checkpoint(layout.failure()==null?text.length():layout.failure().offset);
            if (layout.failure()!=null)
                return new Analysis(unresolved(text,layout.failure()),findings,Collections.emptyList(),true);
            analyzed=true;
            if (transaction.needsClosedBody() && !transaction.uncertain()) {
                SqlProblem open=new SqlProblem("TRANSACTION_UNCLOSED",text.length());
                // The earlier statement owns its own diagnostic. Report the
                // missing transaction boundary separately at EOF, without
                // changing the primary error consumed by embedded containers.
                if (firstProblem!=null)
                    return new Analysis(unresolved(text,firstProblem),findings,Collections.emptyList(),false,unresolved(text,open));
                firstProblem=open;
            }
            if (convertedBatch && !readBatches && firstProblem==null)
                throw new SqlProblem("CLIENT_CONTEXT_REQUIRED",0);
            if (firstProblem!=null && (!independent || edits.isEmpty())) throw firstProblem;
            if (overflow>=0 || output.oversized()) throw new SqlProblem("PATCH_SIZE_LIMIT",Math.max(0,overflow));
            String candidate=output.finish();
            if (candidate.length()!=produced) throw new SqlProblem("PATCH_CANDIDATE_MISMATCH",0);
            List<ScriptLayout.Unit> target=ScriptLayout.splitCandidate(text,candidate,to,engine.parameters(),edits);
            inspected=0;
            for (ScriptLayout.Unit after:target) {
                if ((++inspected&1023)==0) SqlSyntax.checkpoint(Math.min(text.length(),after.span.start));
                if (after.nesting>engine.limits.maxParseDepth)
                    throw new SqlProblem("PARSE_DEPTH_LIMIT",TextEdit.originalOffset(after.span.start+after.nestingOffset,edits));
            }
            if (convertedBatch) verifyReadBatches(from.dialect,text,units,outputEnds,candidate,target,to);
            int finding=0,mappedIndex=0,consumed=0;
            for (int i=0,start=0;i<units.size();i++) {
                ScriptLayout.Unit sourceUnit=units.get(i);
                if ((i&1023)==1023) SqlSyntax.checkpoint(consumed);
                requireExtent(sourceUnit,consumed,text.length());
                consumed=sourceUnit.span.end;
                if (finding<findings.size() && findings.get(finding).unit==units.get(i)) {
                    Item item=findings.get(finding++);
                    // Consumers slice the verified file list by statement. Require
                    // a one-to-one ordered match before publishing any of it.
                    for (TextEdit local:item.result.edits) {
                        if (mappedIndex>=edits.size() || !local.sameOperationAt(edits.get(mappedIndex++),item.unit.span.start))
                            throw new SqlProblem("SCRIPT_PATCH_MAPPING_INTERNAL_FAILURE",item.unit.span.start);
                    }
                    String expected=item.result.candidate;
                    if (outputEnds[i]-start!=expected.length() || !candidate.startsWith(expected,start))
                        throw new SqlProblem("PATCH_CANDIDATE_MISMATCH",units.get(i).span.start);
                }
                if (convertedBatch) {
                    start=outputEnds[i];
                    continue;
                }
                if (i>=target.size()) throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",units.get(i).span.start);
                ScriptLayout.Unit after=target.get(i);
                if (units.get(i).changesProfile!=after.changesProfile)
                    throw new SqlProblem("SESSION_PROFILE_CHANGE",units.get(i).diagnosticOffset,"SESSION_CANDIDATE");
                if (units.get(i).changesTransaction!=after.changesTransaction ||
                        !units.get(i).transactionContract.equals(after.transactionContract))
                    throw new SqlProblem("TRANSACTION_SESSION_CONTRACT_REQUIRED",units.get(i).span.start);
                if (units.get(i).conditional!=after.conditional)
                    throw new SqlProblem("CLIENT_CONDITIONAL_PATH_REQUIRED",units.get(i).span.start);
                if (units.get(i).kind!=after.kind || after.span.start!=start || after.span.end!=outputEnds[i])
                    throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",units.get(i).span.start);
                start=outputEnds[i];
            }
            if (consumed!=text.length() || (outputEnds.length==0?0:outputEnds[outputEnds.length-1])!=candidate.length())
                throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",consumed);
            if (finding!=findings.size() || mappedIndex!=edits.size())
                throw new SqlProblem("SCRIPT_PATCH_COUNT_INTERNAL_FAILURE",text.length());
            if (!convertedBatch && target.size()>units.size())
                throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",TextEdit.originalOffset(target.get(units.size()).span.start,edits));
            SqlSyntax.checkpoint(text.length());
            if (firstProblem!=null) return new Analysis(unresolved(text,firstProblem),findings,edits);
            return new Analysis(new SqlPlan(edits.isEmpty() ? SqlPlan.Status.UNCHANGED : SqlPlan.Status.READY_STATIC, "", 0, candidate, edits),findings);
        } catch (SqlProblem problem) {
            return new Analysis(unresolved(text,problem),findings,Collections.emptyList(),!analyzed);
        } catch (java.util.concurrent.CancellationException cancelledTask) {
            return new Analysis(unresolved(text,new SqlProblem("CANCELLED",0)),findings,Collections.emptyList(),!analyzed);
        } catch (RuntimeException defect) {
            return new Analysis(SqlPlan.internalFailure(text,defect,0),findings,Collections.emptyList(),!analyzed);
        }
    }
    private static SqlProblem transactionBody(String keyword) {
        String effect;
        switch (keyword) {
            case "CREATE": case "DROP": case "ALTER": case "TRUNCATE": case "RENAME":
            case "GRANT": case "REVOKE": case "COMMENT":
                effect="DDL_COMMIT_BOUNDARY"; break;
            case "UPDATE": case "DELETE": case "INSERT": case "MERGE": case "REPLACE":
                effect="WRITE_ROLLBACK"; break;
            case "EXEC": case "EXECUTE": case "CALL":
                effect="ROUTINE_SIDE_EFFECTS"; break;
            default: effect="READ_OR_EFFECT_UNCONFIRMED";
        }
        return new SqlProblem("TRANSACTION_BODY_CONTRACT_REQUIRED",0,effect,
                "TRANSACTION_CONTEXT → "+effect+" → COMPLETION");
    }

    private static SqlPlan unresolved(String text,SqlProblem problem) {
        return SqlPlan.unresolved(text,problem,false);
    }
    private static boolean implicit(ScriptLayout.Unit unit) {
        return unit.kind==ScriptLayout.Kind.TERMINATOR && unit.span.start==unit.span.end &&
                !"MERGE".equals(unit.keyword);
    }

    private static boolean clientBoundary(ScriptLayout.Unit unit) {
        return unit.kind==ScriptLayout.Kind.BATCH || unit.kind==ScriptLayout.Kind.CLIENT_COMMAND;
    }

    private static SqlPlan submission(String raw,boolean terminate,DialectProfile from,DialectProfile to) {
        List<TextEdit> edits=new ArrayList<>(2);
        String left=from.dialect.id()+"@"+from.version,right=to.dialect.id()+"@"+to.version;
        String separator=terminate?";":"";
        int width=raw.startsWith("/")?1:2;
        edits.add(new TextEdit(new Span(0,width),raw.substring(0,width),separator,Rule.CLIENT_SUBMISSION.id)
                .withEvidence(left,right));
        int count=width;
        while (count<raw.length() && (raw.charAt(count)==' ' || raw.charAt(count)=='\t')) count++;
        if (count==raw.length() || raw.charAt(count)!='1') count=-1;
        if (count>=0) edits.add(new TextEdit(new Span(count,count+1),"1","",Rule.CLIENT_SUBMISSION.id)
                .withEvidence(left,right));
        String suffix=count<0?raw.substring(width):raw.substring(width,count)+raw.substring(count+1);
        int edge=raw.indexOf("--",width);
        if (edge>=0 && (!to.dialect.dashComment(raw,edge+2) ||
                to.dialect.has(Dialect.Feature.LINE_HINT) && raw.startsWith("--+",edge))) {
            // Keep the payload following the batch command inactive. Reserve
            // hash syntax for enclosing formats and change only the delimiter.
            edits.add(new TextEdit(new Span(edge,edge+2),"--","-- ",Rule.COMMENT_DELIMITER.id)
                    .withEvidence(left,right));
            int payload=edge+2-width-(count<0?0:1);
            suffix=suffix.substring(0,payload)+" "+suffix.substring(payload);
        }
        return new SqlPlan(SqlPlan.Status.READY_STATIC,"",0,separator+suffix,edits);
    }

    private static void requireExtent(ScriptLayout.Unit unit,int start,int length) throws SqlProblem {
        SqlSyntax.checkpoint(start);
        if (unit==null || unit.kind==null || unit.span.start!=start || unit.span.end>length ||
                unit.span.end==start && unit.kind!=ScriptLayout.Kind.TERMINATOR)
            throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",start);
    }

    private static boolean whitespace(String text,int start,int end) throws SqlProblem {
        for (int i=start;i<end;i++) {
            if ((i&4095)==0) SqlSyntax.checkpoint(i);
            if (!Character.isWhitespace(text.charAt(i))) return false;
        }
        return true;
    }

    // Removing a GO after an existing semicolon joins two trivia runs. Match
    // the re-lexed statement ends and every delimiter. Only verified trivia
    // may become the next statement's prefix. Never infer execution count from
    // the generated edit list.
    static void verifyReadBatches(Dialect dialect,String source,List<ScriptLayout.Unit> units,int[] ends,String candidate,
                                  List<ScriptLayout.Unit> target) throws SqlProblem {
        verifyReadBatches(dialect,source,units,ends,candidate,target,null);
    }

    private static void verifyReadBatches(Dialect dialect,String source,List<ScriptLayout.Unit> units,int[] ends,
                                          String candidate,List<ScriptLayout.Unit> target,DialectProfile destination) throws SqlProblem {
        int cursor=0,start=0,consumed=0,commentEnd=0;
        // An explicit semicolon closes a statement, but only a submission
        // consumes the batch. A second GO cannot reuse an earlier read.
        boolean pending=false,hasRead=false;
        if (dialect==null || source==null || units==null || ends==null || candidate==null || target==null ||
                ends.length!=units.size()) throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",0);
        for (int i=0;i<units.size();i++) {
            ScriptLayout.Unit unit=units.get(i);
            if ((i&1023)==1023) SqlSyntax.checkpoint(consumed);
            requireExtent(unit,consumed,source.length());
            int at=consumed,end=ends[i];
            consumed=unit.span.end;
            if (unit.changesProfile || unit.changesTransaction || unit.conditional)
                throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",at);
            if (end<(i==0?0:ends[i-1]) || end>candidate.length())
                throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",at);
            ScriptLayout.Kind expected=unit.kind;
            if (clientBoundary(unit)) {
                String line=unit.span.in(source);
                int comment=line.indexOf("--");
                String command=(comment<0?line:line.substring(0,comment)).trim();
                boolean go=dialect.has(Dialect.Feature.SQLCMD_BATCH) &&
                        (Token.sameWord(command,"GO") || command.matches("(?i)GO[ \\t]+1"));
                int commentWidth=0;
                if (comment>=0) {
                    if (!go || destination==null || comment==0 ||
                            line.charAt(comment-1)!=' ' && line.charAt(comment-1)!='\t')
                        throw new SqlProblem("CLIENT_CONTEXT_REQUIRED",at);
                    String body=line.substring(comment);
                    // Match original bytes first. A single additional space
                    // is owned only if the unmodified prefix loses its role.
                    if (!candidate.startsWith(body,end-body.length()) &&
                            (!destination.dialect.dashComment(body,2) ||
                            destination.dialect.has(Dialect.Feature.LINE_HINT) && body.startsWith("--+")))
                        body="-- "+body.substring(2);
                    CommentRules.verifySubmission(body,candidate,end,destination,at+comment);
                    commentWidth=body.length();
                    int newline=consumed==source.length()?0:source.startsWith("\r\n",consumed)?2:1;
                    if (newline==0?end!=candidate.length():
                            !candidate.regionMatches(end,source,consumed,newline))
                        throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",at);
                    commentEnd=end;
                }
                boolean send=pending && (dialect.has(Dialect.Feature.SLASH_COMMAND) && command.equals("/") ||
                        (dialect.has(Dialect.Feature.PSQL_COMMANDS) || dialect.has(Dialect.Feature.CLIENT_BACKSLASH_SEND)) &&
                                command.equals("\\g"));
                if (!hasRead || !go && !send) throw new SqlProblem("CLIENT_CONTEXT_REQUIRED",at);
                hasRead=false;
                int original=go || command.startsWith("\\")?2:1;
                int out=i==0?0:ends[i-1];
                if (pending && (out!=start || out>=end || candidate.charAt(out++)!=';'))
                    throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",at);
                // The command name and its explicit count are the only owned
                // tokens. Preserve every intervening and trailing space.
                int commandEnd=comment<0?unit.span.end:at+comment;
                for (int j=at+original;j<commandEnd;j++) {
                    char c=source.charAt(j);
                    if (go && c=='1') continue;
                    if ((c!=' ' && c!='\t') || out>=end || candidate.charAt(out++)!=c)
                        throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",at);
                }
                if (end-out!=commentWidth) throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",at);
                if (!pending) continue;
                expected=ScriptLayout.Kind.TERMINATOR;
                end=start+1;
            } else if (expected==ScriptLayout.Kind.TRIVIA) {
                String trivia=unit.span.in(source);
                if (!whitespace(source,at,consumed)) throw new SqlProblem("CLIENT_CONTEXT_REQUIRED",at);
                int offset=i==0?0:ends[i-1];
                if (end-offset!=trivia.length() || !candidate.startsWith(trivia,offset))
                    throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",at);
                continue;
            }
            if (cursor>=target.size()) throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",at);
            ScriptLayout.Unit after=target.get(cursor++);
            requireExtent(after,start,candidate.length());
            if (after.kind!=expected || after.span.end!=end ||
                    after.changesProfile || after.changesTransaction || after.conditional)
                throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",at);
            if (expected==ScriptLayout.Kind.SQL) {
                if (!"SELECT".equals(unit.keyword) && !"WITH".equals(unit.keyword))
                    throw new SqlProblem("CLIENT_CONTEXT_REQUIRED",at);
                if (pending || !unit.keyword.equals(after.keyword)) throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",at);
                hasRead=true;
                pending=true;
            } else if (expected==ScriptLayout.Kind.TERMINATOR && ";".equals(after.span.in(candidate))) pending=false;
            else throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",at);
            start=end;
        }
        if (cursor<target.size()) {
            ScriptLayout.Unit tail=target.get(cursor++);
            requireExtent(tail,start,candidate.length());
            if (tail.kind!=ScriptLayout.Kind.TRIVIA || commentEnd>tail.span.end ||
                    !whitespace(candidate,Math.max(start,commentEnd),tail.span.end))
                throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",source.length());
            start=tail.span.end;
        }
        if (consumed!=source.length() || start!=candidate.length() || cursor!=target.size() ||
                ends.length==0 || ends[ends.length-1]!=candidate.length())
            throw new SqlProblem("SCRIPT_BOUNDARIES_CHANGED",source.length());
    }

    private static boolean statement(ScriptLayout.Unit unit) {
        return unit.kind==ScriptLayout.Kind.SQL || unit.kind==ScriptLayout.Kind.ROUTINE;
    }
    private SqlPlan planUnit(ScriptLayout.Unit unit,String input,DialectProfile from,DialectProfile to,boolean semicolon,
                             TransactionCommand.Flow transaction,SequenceValue.Session sequences,
                             java.util.function.BooleanSupplier cancelled,SqlEngine.ScriptTables tables) {
        try (SqlSyntax.Deadline budget=new SqlSyntax.Deadline(engine.limits)) {
            SqlSyntax.checkpoint(0);
            if (unit.kind==ScriptLayout.Kind.ROUTINE)
                throw RoutineBody.inspect(input,unit,from,to,engine,cancelled);
            if (unit.kind==ScriptLayout.Kind.CLIENT_COMMAND || unit.kind==ScriptLayout.Kind.BATCH)
                throw new SqlProblem("CLIENT_CONTEXT_REQUIRED",0);
            if (unit.kind==ScriptLayout.Kind.SQL) switch (unit.keyword) {
                case "CALL": case "EXEC": case "EXECUTE":
                    sequences.clear();
                    transaction.requireContext(0,"PROCEDURE_CALL");
                    if (transaction.needsClosedBody()) throw transactionBody(unit.keyword);
                    try {
                        return engine.planNativeCall(input,from,to);
                    } catch (SqlProblem problem) {
                        if (!"DYNAMIC_EXECUTION_CONTRACT_REQUIRED".equals(problem.getMessage()) ||
                                "CALL".equals(unit.keyword)) throw problem;
                        throw RoutineBody.dynamicCommand(input,from,to,engine,cancelled);
                    }
                case "PREPARE":
                    throw RoutineBody.dynamicCommand(input,from,to,engine,cancelled);
                case "DEALLOCATE":
                    throw new SqlProblem("DYNAMIC_EXECUTION_CONTRACT_REQUIRED",0);
                default: break;
            }
            if (unit.kind==ScriptLayout.Kind.SQL && TransactionCommand.recognizes(unit.keyword,from.dialect))
                return transaction.plan(input,from,to);
            if (unit.kind==ScriptLayout.Kind.SQL) {
                if (unit.changesTransaction) {
                    String contract=unit.transactionContract.isEmpty()?"SESSION_MODE":unit.transactionContract;
                    throw new SqlProblem("TRANSACTION_SESSION_CONTRACT_REQUIRED",unit.transactionOffset,contract,
                            "SESSION → "+contract+" → TRANSACTION_CONTEXT");
                }
            }
            SqlPlan plan=tables==null?engine.planScriptUnit(input,from,to,semicolon,sequences):
                    tables.plan(input,from,to,semicolon,sequences);
            if (unit.kind==ScriptLayout.Kind.SQL && plan.diagnostic.isEmpty() && !plan.closedRead) {
                // Keep analyzing closed reads for independent diagnostics. A
                // write or lock cannot inherit an unverified transaction mode.
                transaction.requireContext(0,"STATEMENT");
                if (transaction.needsClosedBody() && from.dialect!=to.dialect &&
                        !transaction.commitsBody(plan,to.dialect))
                    throw transactionBody(unit.keyword);
            }
            return plan;
        } catch (SqlProblem problem) {
            return unresolved(input,problem);
        }
    }
}
