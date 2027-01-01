package io.utililabs.jsm.sql;

import java.util.*;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import io.utililabs.jsm.source.Span;
import net.sf.jsqlparser.statement.select.*;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.update.Update;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.merge.Merge;
import net.sf.jsqlparser.statement.create.table.CreateTable;
import net.sf.jsqlparser.statement.create.index.CreateIndex;
import net.sf.jsqlparser.statement.create.sequence.CreateSequence;
import net.sf.jsqlparser.statement.create.view.CreateView;
import net.sf.jsqlparser.statement.alter.Alter;
import net.sf.jsqlparser.statement.comment.Comment;

/** Reads a query graph against one cursor, so binds and owned spans keep statement-wide coordinates. */
final class QueryReader {
    static final class Cte {
        SchemaCatalog.Relation relation;
        int query;
        boolean referenced;
        boolean pendingSibling;
    }
    static final class Derived {
        final QueryContract.Node query;
        final int start,end;
        Derived(QueryContract.Node query,int start,int end) { this.query=query; this.start=start; this.end=end; }
    }

    // Per statement, shared by self-joins and correlated references. Never
    // cache destination names on a catalog reused by other migrations.
    private final Map<SchemaCatalog.Relation,Set<String>> foldedColumns=new IdentityHashMap<>();

    private final Map<SchemaCatalog.Relation,Set<String>> foldedSourceColumns=new IdentityHashMap<>();

    // The visible names grow during a sequential WITH. Index only the names
    // published so far, independently for every nested scope.
    private final Map<Map<String,Cte>,Set<String>> foldedCtes=new IdentityHashMap<>();

    boolean shadowsTable(Map<String,Cte> scope,String name,Dialect dialect) {
        if (scope.isEmpty()) return false;
        if (scope.containsKey(name)) return true;
        if (!RelationScope.reviewCase(dialect)) return false;
        return foldedCtes.computeIfAbsent(scope,visible->{
            Set<String> names=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            for (String alias:visible.keySet()) names.add(IdentifierRules.collisionKey(alias));
            return names;
        }).contains(IdentifierRules.collisionKey(name));
    }

    private void publish(Map<String,Cte> scope,String name,Cte definition) {
        scope.put(name,definition);
        Set<String> names=foldedCtes.get(scope);
        if (names!=null) names.add(IdentifierRules.collisionKey(name));
    }

    boolean exposesIgnoringCase(RelationScope.Binding binding,String label,boolean mapped) {
        if (binding.relation==null) return false;
        Map<SchemaCatalog.Relation,Set<String>> index=mapped?foldedColumns:foldedSourceColumns;
        return index.computeIfAbsent(binding.relation,relation->{
            Set<String> names=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            int visited=0;
            for (String name:relation.fields.keySet()) {
                if ((++visited&255)==0) SqlEngine.checkAnalysisCancellation();
                names.add(IdentifierRules.collisionKey(mapped?binding.mappedField(name):name));
            }
            return names;
        }).contains(IdentifierRules.collisionKey(label));
    }

    final SqlCursor cursor;
    final Dialect target;
    final Map<Select,RowLimit.OuterCap> outerCaps=new IdentityHashMap<>();
    final SchemaCatalog schema;
    final QueryContract contract;
    // A few wildcard tokens can otherwise multiply wide catalog rows across
    // every nested block. The budget belongs to this statement, never a worker.
    private int remainingOutputs=65536;
    private int remainingSetComparisons=65536;

    void reserveOutputs(int count,int at) throws SqlProblem {
        if (count<0 || count>remainingOutputs) throw new SqlProblem("PROJECTION_COLUMN_LIMIT",at);
        if (count>1 || (remainingOutputs&255)==0) SqlSyntax.checkpoint(at);
        remainingOutputs-=count;
    }

    QueryReader(SqlSyntax syntax,Dialect target,SchemaCatalog schema) {
        this(syntax,target,schema,ObjectMappings.empty());
    }

    final ObjectMappings mappings;

    private final Map<List<String>,String> mappingIssues;

    List<String> mappedTable(List<String> source) throws SqlProblem {
        List<String> destination=mappings.table(source);
        if (!mappingIssues.isEmpty()) {
            List<String> owner=destination;
            if (source.size()==1) {
                SchemaCatalog.Relation resolved=schema.lookup(source);
                if (resolved!=null) owner=mappings.table(resolved.name);
            }
            String conflict=mappingIssues.get(owner);
            if (conflict!=null) throw cursor.problem(conflict);
        }
        return destination;
    }

    private QueryReader(SqlSyntax syntax,Dialect target,SchemaCatalog schema,ObjectMappings mappings) {
        this(syntax,target,schema,mappings,Collections.emptyMap());
    }

    private QueryReader(SqlSyntax syntax,Dialect target,SchemaCatalog schema,ObjectMappings mappings,
                        Map<List<String>,String> mappingIssues) {
        this(syntax,target,schema,mappings,mappingIssues,false);
    }

    private QueryReader(SqlSyntax syntax,Dialect target,SchemaCatalog schema,ObjectMappings mappings,
                        Map<List<String>,String> mappingIssues,boolean argumentProjection) {
        contract=new QueryContract(syntax,target,schema,argumentProjection);
        this.mappingIssues=mappingIssues;
        cursor=new SqlCursor(syntax); this.target=target; this.schema=schema; this.mappings=mappings;
    }

    // A synthetic projection used for arguments has no client-visible column
    // metadata. The caller verifies each value against the receiving signature.
    static QueryContract readArguments(SqlSyntax syntax,Dialect target,SchemaCatalog schema) throws SqlProblem {
        if (syntax==null || target==null || schema==null || !(syntax.ast instanceof PlainSelect))
            throw new SqlProblem("PROCEDURE_CALL_CONTRACT_REQUIRED",0);
        QueryReader reader=new QueryReader(syntax,target,schema,ObjectMappings.empty(),Collections.emptyMap(),true);
        reader.query((Select)syntax.ast,Collections.emptyMap(),null,0,false);
        reader.finish();
        return reader.contract;
    }

    static QueryContract read(SqlSyntax syntax,Dialect target,SchemaCatalog schema) throws SqlProblem {
        return read(syntax,target,schema,ObjectMappings.empty());
    }

    static QueryContract read(SqlSyntax syntax,Dialect target,SchemaCatalog schema,ObjectMappings mappings) throws SqlProblem {
        return read(syntax,target,schema,mappings,mappings.ownerConflicts(schema));
    }

    static QueryContract read(SqlSyntax syntax,Dialect target,SchemaCatalog schema,ObjectMappings mappings,
                              Map<List<String>,String> mappingIssues) throws SqlProblem {
        boolean mapNames=syntax.ast instanceof Select || syntax.ast instanceof Insert ||
                syntax.ast instanceof Update || syntax.ast instanceof Delete || syntax.ast instanceof Merge ||
                syntax.ast instanceof CreateTable || syntax.ast instanceof CreateIndex ||
                syntax.ast instanceof Alter || syntax.ast instanceof Comment || syntax.ast instanceof net.sf.jsqlparser.statement.drop.Drop;
        if (!mapNames && !mappingIssues.isEmpty()) throw new SqlProblem(mappingIssues.values().iterator().next(),0);
        QueryReader reader=new QueryReader(syntax,target,schema,mapNames?mappings:ObjectMappings.empty(),mappingIssues);
        if (syntax.ast instanceof Select) reader.query((Select)syntax.ast,Collections.emptyMap(),null,0,false);
        else if (syntax.ast instanceof Insert) reader.contract.mutation=new MutationReader(reader).insert((Insert)syntax.ast);
        else if (syntax.ast instanceof Update) reader.contract.mutation=new MutationReader(reader).update((Update)syntax.ast);
        else if (syntax.ast instanceof Delete) reader.contract.mutation=new MutationReader(reader).delete((Delete)syntax.ast);
        else if (syntax.ast instanceof Merge) reader.contract.mutation=new MutationReader(reader).merge((Merge)syntax.ast);
        else if (syntax.ast instanceof net.sf.jsqlparser.statement.drop.Drop)
            reader.contract.definition=new DefinitionReader(reader).drop((net.sf.jsqlparser.statement.drop.Drop)syntax.ast);
        else if (syntax.ast instanceof CreateTable) reader.contract.definition=new DefinitionReader(reader).table((CreateTable)syntax.ast);
        else if (syntax.ast instanceof CreateIndex) reader.contract.definition=new DefinitionReader(reader).index((CreateIndex)syntax.ast);
        else if (syntax.ast instanceof CreateSequence) reader.contract.definition=new DefinitionReader(reader).sequence((CreateSequence)syntax.ast);
        else if (syntax.ast instanceof CreateView) reader.contract.definition=new DefinitionReader(reader).view((CreateView)syntax.ast);
        else if (syntax.ast instanceof Comment) reader.contract.definition=new DefinitionReader(reader).comment((Comment)syntax.ast);
        else if (syntax.ast instanceof Alter) reader.contract.definition=new DefinitionReader(reader).alter((Alter)syntax.ast);
        else throw new SqlProblem("STATEMENT_CONTRACT_REQUIRED",0);
        reader.finish();
        if (!mapNames && mappings.affectsWrite(reader.contract,schema))
            throw new SqlProblem("OBJECT_MAPPING_WRITE_REQUIRED",0);
        return reader.contract;
    }

    void finish() throws SqlProblem {
        if (cursor.at(";")) cursor.take();
        if (!cursor.allConsumed()) throw cursor.problem("QUERY_CLAUSE_CONTRACT_REQUIRED");
        schema.checkInstalledNamespace(contract,cursor.syntax.dialect);
        contract.castTokens.addAll(cursor.castTokens);
        if (target!=Dialect.POSTGRESQL) {
            contract.castSyntax.putAll(cursor.castSyntax);
            contract.postfixOpenings.putAll(cursor.postfixOpenings);
            contract.postfixClosings.addAll(cursor.postfixClosings);
        }
        if (cursor.bindCount!=cursor.syntax.bindings.size()) throw cursor.problem("BIND_COUNT_CONFLICT");
    }

    Derived derived(ParenthesedSelect group,Map<String,Cte> ctes,int depth,RelationScope correlation) throws SqlProblem {
        if (group.getPivot()!=null || group.getUnPivot()!=null || group.getOrderByElements()!=null ||
                group.getLimit()!=null || group.getLimitBy()!=null || group.getOffset()!=null || group.getFetch()!=null ||
                group.getIsolation()!=null || group.getForClause()!=null || group.getWithItemsList()!=null ||
                group.getASTNode()==null || group.getASTNode().jjtGetFirstToken()==null || group.getASTNode().jjtGetLastToken()==null)
            throw cursor.problem("DERIVED_QUERY_RANGE_REQUIRED");
        int from=cursor.indexAt(group.getASTNode().jjtGetFirstToken().absoluteBegin-1);
        int to=cursor.indexAt(group.getASTNode().jjtGetLastToken().absoluteBegin-1);
        if (group instanceof LateralSubSelect) from++;
        int resume=cursor.index();
        if (from<resume || to<=from) throw cursor.problem("DERIVED_QUERY_RANGE_REQUIRED");
        cursor.seek(from);
        try {
            cursor.expect("(");
            QueryContract.Node query=relationQuery(group.getSelect(),ctes,correlation,depth+1);
            if (cursor.index()!=to) throw cursor.problem("DERIVED_QUERY_RANGE_REQUIRED");
            cursor.expect(")");
            return new Derived(query,from,to+1);
        } finally { cursor.seek(resume); }
    }

    QueryContract.Node query(Select select,Map<String,Cte> inherited,RelationScope parent,int depth,boolean existence) throws SqlProblem {
        return query(select,inherited,parent,depth,existence,false);
    }

    QueryContract.Node matchingRows(PlainSelect sources,Expression condition,RelationScope parent,int start,String unresolved) throws SqlProblem {
        if (cursor.syntax.maxDepth<2) throw cursor.problem("PARSE_DEPTH_LIMIT");
        QueryContract.Node group=new QueryContract.Node(contract.nodes.size(),cursor.position());
        group.kind=QueryContract.Kind.GROUP;
        contract.nodes.add(group);
        QueryContract.Node node=new QueryContract.Node(contract.nodes.size(),cursor.position());
        contract.nodes.add(node);
        node.kind=QueryContract.Kind.BLOCK;
        RelationScope scope=new RelationScope(sources,this,parent,Collections.emptyMap(),2);
        if (scope.bindings.isEmpty() || parent.bindings.size()!=1) throw cursor.problem(unresolved);
        RelationScope.Binding outer=parent.bindings.get(0);
        for (RelationScope.Binding match:scope.bindings)
            if (match.relation==null || match.localName.equals(outer.localName) ||
                    match.mappedLocalName.equals(outer.mappedLocalName)) throw cursor.problem(unresolved);
        ExpressionReader expressions=new ExpressionReader(this,scope,Collections.emptyMap(),2);
        expressions.aggregateContext=false;
        expressions.windowContext=false;
        expressions.matchQualifierIssue=unresolved;
        int scopes=contract.nodes.size();
        scope.consumeSources(expressions);
        expressions.finishEvaluations(QueryContract.Node.Site.SOURCES,0,start);
        for (RelationScope.Binding binding:scope.bindings) {
            if (binding.condition!=null && !InsertRows.matchPredicate(binding.condition,scope.bindings.size()))
                throw cursor.problem(unresolved);
            node.relations.add(binding.contract());
        }
        if (condition!=null) {
            int where=cursor.expect("WHERE").span.start;
            node.predicate=expressions.predicate(condition);
            expressions.finishEvaluations(QueryContract.Node.Site.FILTER,0,where);
            if (!InsertRows.matchPredicate(node.predicate,scope.bindings.size()))
                throw new SqlProblem(unresolved,where);
            node.predicateSpan=new Span(where,cursor.previousEnd());
        }
        if (contract.nodes.size()!=scopes) throw cursor.problem(unresolved);
        node.columns=Collections.singletonList(new QueryContract.Column(
                Scalar.literal(java.math.BigDecimal.ONE,null),"",new Span(start,start)));
        node.inputRows=scope.inputRows;
        RowBounds.finish(node,contract);
        contract.relations.addAll(node.relations);
        node.captureEvaluations(expressions);
        contract.register(expressions);
        contract.completed.add(node);
        groupContents(group,node);
        group.inputRows=node.resultRows;
        RowBounds.finish(group,contract);
        contract.completed.add(group);
        return group;
    }

    private static void groupContents(QueryContract.Node group,QueryContract.Node inner) {
        group.operands.add(inner.id);
        group.columns=inner.columns;
        group.groupedQueryUnique=inner.uniqueRows();
        group.projectedKey=inner.outputKey();
    }

    QueryContract.Node query(Select select,Map<String,Cte> inherited,RelationScope parent,int depth,
                             boolean existence,boolean discardLabels) throws SqlProblem {
        return query(select,inherited,parent,depth,existence?Use.EXISTS:Use.STATEMENT,discardLabels);
    }

    private QueryContract.Node relationQuery(Select select,Map<String,Cte> inherited,RelationScope parent,int depth)
            throws SqlProblem {
        return query(select,inherited,parent,depth,Use.RELATION,false);
    }

    enum Use { STATEMENT, SET_OPERAND, RELATION, SCALAR, EXISTS, MEMBERSHIP, ROUTINE_DEPENDENCY }

    private ParenthesedSelect membershipPage(Select select) throws SqlProblem {
        if (!(select instanceof PlainSelect) || !DialectGrammar.requiresMembershipTable(cursor.syntax.dialect) ||
                !DialectGrammar.requiresMembershipTable(target)) return null;
        PlainSelect outer=(PlainSelect)select;
        if (!(outer.getFromItem() instanceof ParenthesedSelect) || outer.getSelectItems()==null ||
                outer.getSelectItems().size()!=1) return null;
        SelectItem<?> projection=SqlSyntax.astAt(outer.getSelectItems(),0,SelectItem.class,cursor.position());
        if (projection.getAlias()!=null || !(projection.getExpression() instanceof AllColumns) ||
                projection.getExpression() instanceof AllTableColumns ||
                outer.getWithItemsList()!=null || outer.getHaving()!=null ||
                outer.getWhere()!=null || outer.getJoins()!=null || outer.getOrderByElements()!=null ||
                outer.getGroupBy()!=null || outer.getDistinct()!=null || outer.getLimit()!=null ||
                outer.getOffset()!=null || outer.getFetch()!=null || outer.getTop()!=null) return null;
        ParenthesedSelect page=(ParenthesedSelect)outer.getFromItem();
        Select inner=page.getSelect();
        if (page.getAlias()==null || !page.getAlias().isUseAs() || page.getAlias().getAliasColumns()!=null ||
                !Token.sameWord(page.getAlias().getName(),RowLimit.PAGE_ALIAS) || inner==null ||
                inner.getLimit()==null && inner.getFetch()==null) return null;
        cursor.syntax.observe(SqlPlan.Feature.LIMITED_IN_DERIVED_TABLE);
        return page;
    }

    QueryContract.Node query(Select select,Map<String,Cte> inherited,RelationScope parent,int depth,
                             Use use,boolean discardLabels) throws SqlProblem {
        if (depth>cursor.syntax.maxDepth) throw cursor.problem("PARSE_DEPTH_LIMIT");
        cursor.syntax.enterReader(cursor.position());
        try { return readQuery(select,inherited,parent,depth,use,discardLabels); }
        finally { cursor.syntax.leaveReader(); }
    }

    private QueryContract.Node readQuery(Select select,Map<String,Cte> inherited,RelationScope parent,int depth,
                                         Use use,boolean discardLabels) throws SqlProblem {
        if (select==null) throw cursor.problem("QUERY_BODY_REQUIRED");
        if (select.getIsolation()!=null) throw cursor.problem("TRANSACTION_ISOLATION_CONTRACT_REQUIRED");
        if (select instanceof PlainSelect) selectionEnvironment((PlainSelect)select);
        if (select.getLimitBy()!=null || select.getForClause()!=null || select.isOracleSiblings())
            throw cursor.problem("QUERY_CLAUSE_CONTRACT_REQUIRED");
        boolean nestedOrder=depth>0 && select.getOrderByElements()!=null && !select.getOrderByElements().isEmpty();
        if (nestedOrder && (use==Use.STATEMENT || use==Use.SET_OPERAND))
            throw cursor.problem("NESTED_ORDER_CONTRACT_REQUIRED");
        int bodyStart=cursor.position();
        long lookups=parent==null?0:parent.externalLookups();
        QueryContract.Node node=new QueryContract.Node(contract.nodes.size(),cursor.position());
        contract.nodes.add(node);
        RowLimit.TopClause top=null;
        int rowLimitHeader=-1;
        Map<String,Cte> ctes=readDefinitions(select,node,inherited,depth);
        ProjectionContract correlated=null;
        if (select instanceof PlainSelect) {
            node.kind=QueryContract.Kind.BLOCK;
            ProjectionContract block=new ProjectionContract((PlainSelect)select,this,ctes,parent,depth,use,discardLabels,node.id);
            top=block.top;
            rowLimitHeader=block.rowLimitHeader;
            node.columns=block.columns;
            node.distinct=block.distinct;
            node.predicate=block.predicate;
            node.predicateSpan=block.predicateSpan;
            node.grouping=block.grouping;
            node.groupStart=block.groupStart;
            if (node.grouping!=null)
                node.groupDomains=block.groupDomains;
            node.inputRows=block.contributorBound;
            RowBounds.Constants.project(block,node);
            if (parent!=null && node.constants==null && RowBounds.Probe.available(block))
                correlated=block;
            if (node.constants==null && block.predicate!=null && block.grouping==null)
                node.columns=block.predicate.filteredOutputs(node.columns,contract,cursor.syntax.profile.dialect);
            if (block.grouping!=null && block.grouping.orderSuppression!=null) nestedOrder=false;
            else node.ordering=OrderKey.read(select.getOrderByElements(),node.columns,this,block.expressions,
                        !block.distinct && block.grouping==null);
            node.singletonFrom=block.singletonFrom;
            node.fromEnd=block.fromEnd;
            for (RelationScope.Binding binding:block.relations.bindings) node.relations.add(binding.contract());
            node.captureProjectionKey();
            contract.relations.addAll(node.relations);
            node.captureEvaluations(block.expressions);
            contract.register(block.expressions);
        } else if (select instanceof ParenthesedSelect) {
            ParenthesedSelect group=(ParenthesedSelect)select;
            if (group.getAlias()!=null || group.getPivot()!=null || group.getUnPivot()!=null)
                throw cursor.problem("QUERY_GROUP_DECORATION_REQUIRED");
            node.kind=QueryContract.Kind.GROUP;
            cursor.expect("(");
            ParenthesedSelect page=use==Use.MEMBERSHIP?membershipPage(group.getSelect()):null;
            QueryContract.Node inner;
            if (page==null) inner=query(group.getSelect(),ctes,parent,depth+1,use,discardLabels);
            else {
                int pageStart=cursor.expect("SELECT").span.start;
                cursor.expect("*"); cursor.expect("FROM"); cursor.expect("(");
                Span opening=new Span(pageStart,cursor.previousEnd());
                inner=query(page.getSelect(),ctes,null,depth+2,Use.RELATION,discardLabels);
                int pageEnd=cursor.expect(")").span.start;
                cursor.expect("AS"); cursor.expect(RowLimit.PAGE_ALIAS);
                if (inner.columns.size()!=1 || inner.limit==null) throw cursor.problem("IN_SUBQUERY_LIMIT_UNAVAILABLE");
                contract.pageOpenings.put(inner.limit,opening);
                contract.pageClosings.put(inner.limit,new Span(pageEnd,cursor.previousEnd()));
            }
            cursor.expect(")");
            groupContents(node,inner);
        } else if (select instanceof SetOperationList) {
            readSet((SetOperationList)select,node,ctes,parent,depth,discardLabels);
        } else throw cursor.problem("STATEMENT_CONTRACT_REQUIRED");
        if (node.kind!=QueryContract.Kind.BLOCK) {
            if (node.constants!=null) node.columns=node.constants.refine(node.columns);
            node.reduceOutputKey();
            node.ordering=OrderKey.read(select.getOrderByElements(),node.columns,this,null,false);
            if (node.kind==QueryContract.Kind.GROUP) node.inputRows=groupInput(node).resultRows;
        }
        node.orderEnd=cursor.previousEnd();
        if (node.grouping!=null && node.grouping.implicitOrder)
            node.ordering=OrderKey.groupOrder(node.grouping,node.columns,cursor);
        else contract.ordering.addAll(node.ordering);
        node.captureOrder();
        node.limit=RowLimit.read(select,node,cursor,top,rowLimitHeader,schema);
        RowLimit.OuterCap cap=outerCaps.remove(select);
        if (cap!=null) node.limit=cap.attach(node,cursor,schema);
        if (use==Use.MEMBERSHIP && node.limit!=null) {
            if (DialectGrammar.requiresMembershipTable(cursor.syntax.dialect))
                throw new SqlProblem("IN_SUBQUERY_LIMIT_UNAVAILABLE",node.limit.span.start);
            if (DialectGrammar.requiresMembershipTable(target)) {
                if (parent==null || lookups!=parent.externalLookups() || node.columns.size()!=1 ||
                        node.kind==QueryContract.Kind.GROUP)
                    throw new SqlProblem("IN_SUBQUERY_LIMIT_UNAVAILABLE",node.limit.span.start);
                contract.membershipPages.put(node.limit,new Span(bodyStart,cursor.previousEnd()));
            }
        }
        if (correlated!=null) node.probe=new RowBounds.Probe(correlated,node,contract);
        if (nestedOrder && (node.limit==null || node.limit.count==null))
            throw cursor.problem("NESTED_ORDER_CONTRACT_REQUIRED");
        RowBounds.finish(node,contract);
        if (node.limit!=null) contract.limits.put(node.limit.span,node.limit);
        if (cursor.syntax.dialect==Dialect.ORACLE || target==Dialect.ORACLE)
            for (String name:node.declarations) if (!ctes.get(name).referenced) throw cursor.problem("CTE_UNUSED_DECLARATION");
        contract.completed.add(node);
        return node;
    }

    void replaceReferenceNames(Span range) throws SqlProblem {
        for (int i=cursor.indexAt(range.start);i<cursor.syntax.active.size();i++) {
            Span token=cursor.syntax.active.get(i).span;
            if (token.end>range.end) break;
            contract.names.remove(token);
            contract.mappedNames.remove(token);
        }
    }

    // The AST establishes that this SELECT locks rows. Use its own token
    // level to locate the clause, without exposing identifiers or wait values.
    private SqlProblem rowLock(PlainSelect select) throws SqlProblem {
        String wait=select.isSkipLocked()?"SKIP_LOCKED":select.isNoWait()?"NOWAIT":
                select.getWait()!=null?"TIMED_WAIT":"DEFAULT_WAIT";
        List<Token> code=cursor.syntax.active;
        int at=cursor.position(),level=0,locks=0;
        String strength="UNKNOWN";
        boolean scoped=select.getForUpdateTable()!=null;
        for (int i=cursor.index();i<code.size();i++) {
            Token token=code.get(i);
            if ((i&1023)==0) SqlSyntax.checkpoint(token.span.start);
            if (cursor.syntax.is(token,"(")) { level++; continue; }
            if (cursor.syntax.is(token,")")) {
                if (level==0) break;
                level--;
                continue;
            }
            if (level!=0 || !cursor.syntax.is(token,"FOR")) continue;
            int j=i+1;
            String mode;
            if (lockToken(j,"UPDATE")) mode="UPDATE";
            else if (lockToken(j,"SHARE")) mode="SHARE";
            else if (lockToken(j,"KEY") && lockToken(j+1,"SHARE")) { mode="KEY_SHARE"; j++; }
            else if (lockToken(j,"NO") && lockToken(j+1,"KEY") && lockToken(j+2,"UPDATE")) {
                mode="NO_KEY_UPDATE";
                j+=2;
            } else continue;
            if (++locks==1) { at=token.span.start; strength=mode; }
            scoped|=lockToken(j+1,"OF");
        }
        if (locks>1) { strength="MULTIPLE"; wait="PER_CLAUSE"; }
        String scope=scoped?"EXPLICIT_SCOPE":"DEFAULT_SCOPE";
        String window=select.getLimit()!=null || select.getFetch()!=null || select.getOffset()!=null ||
                select.getTop()!=null?"PAGED":"UNPAGED";
        return new SqlProblem("TRANSACTION_ROW_LOCK_CONTRACT_REQUIRED",at,
                strength+"_"+wait+"_"+scope+"_"+window,"ROW_LOCK → "+strength+" → "+scope+" → "+wait+" → "+window);
    }

    private boolean lockToken(int index,String keyword) {
        List<Token> code=cursor.syntax.active;
        return index<code.size() && cursor.syntax.is(code.get(index),keyword);
    }

    private void selectionEnvironment(PlainSelect select) throws SqlProblem {
        RecursiveWalk.requireHierarchy(select,cursor);
        if (select.getForMode()!=null || select.getForUpdateTable()!=null || select.isSkipLocked() ||
                select.isNoWait() || select.getWait()!=null)
            throw rowLock(select);
        if (select.getIntoTempTable()!=null || select.getIntoTables()!=null && !select.getIntoTables().isEmpty())
            throw cursor.problem("QUERY_OUTPUT_STORAGE_CONTRACT_REQUIRED");
        if (select.getOracleHint()!=null || select.getOptimizeFor()!=null || select.getMySqlHintStraightJoin())
            throw new SqlProblem("HINT_TARGET_EVIDENCE_REQUIRED",cursor.position(),"QUERY_HINT");
    }

    private Map<String,Cte> readDefinitions(Select select,QueryContract.Node node,Map<String,Cte> inherited,int depth) throws SqlProblem {
        List<WithItem> definitions=select.getWithItemsList();
        if (definitions!=null) definitions=SqlSyntax.astSnapshot(definitions,WithItem.class,cursor.position());
        if (definitions==null || definitions.isEmpty()) return inherited;
        if (depth>0 && !cursor.syntax.dialect.has(Dialect.Feature.NESTED_WITH))
            throw cursor.problem("NESTED_CTE_PROFILE_REQUIRED");
        if (cursor.syntax.dialect==Dialect.MYSQL) cursor.syntax.observe(SqlPlan.Feature.MYSQL_CTE);
        cursor.syntax.observe(SqlPlan.Feature.QUERY_CTE);
        SqlPlan.Feature.QUERY_CTE.require(cursor.syntax.profile,cursor.position());
        Token with=cursor.expect("WITH");
        boolean recursiveKeyword=cursor.at("RECURSIVE");
        if (recursiveKeyword && RecursiveWalk.explicit(cursor.syntax.dialect)) {
            cursor.syntax.observe(SqlPlan.Feature.EXPLICIT_RECURSIVE_CTE);
            SqlPlan.Feature.EXPLICIT_RECURSIVE_CTE.require(cursor.syntax.profile,cursor.position());
        }
        if (recursiveKeyword && !RecursiveWalk.explicit(cursor.syntax.dialect))
            throw cursor.problem("RECURSION_KEYWORD_PROFILE_REQUIRED");
        node.recursiveKeyword=new Span(with.span.end,recursiveKeyword?cursor.take().span.end:with.span.end);
        Map<String,Cte> ctes=new LinkedHashMap<>(inherited);
        // Nonrecursive definitions see earlier siblings and then the outer block.
        // Reserve unresolved names only when a symbolic table would mask a cycle.
        boolean sequential=!recursiveKeyword && cursor.syntax.dialect.has(Dialect.Feature.NESTED_WITH);
        boolean uncertainCase=RelationScope.reviewCase(cursor.syntax.dialect) || RelationScope.reviewCase(target);
        Set<String> declaredHere=uncertainCase?new TreeSet<>(String.CASE_INSENSITIVE_ORDER):new HashSet<>();
        for (WithItem item:definitions) {
            if (item.getAlias()==null || item.getAlias().getName()==null) throw cursor.problem("CTE_NAME_REQUIRED");
            String name=SchemaCatalog.identifier(item.getAlias().getName(),cursor.syntax.dialect);
            if (!declaredHere.add(uncertainCase?IdentifierRules.collisionKey(name):name)) throw cursor.problem("CTE_NAME_CONFLICT");
            if (!inherited.containsKey(name) && (shadowsTable(inherited,name,cursor.syntax.dialect) ||
                    shadowsTable(inherited,name,target))) throw cursor.problem("CTE_CASE_RESOLUTION_REQUIRED");
            if (!sequential) publish(ctes,name,new Cte());
            else if (!schema.hasRelationInventory() && !ctes.containsKey(name)) {
                Cte pending=new Cte();
                pending.pendingSibling=true;
                publish(ctes,name,pending);
            }
            node.declarations.add(name);
        }
        for (int i=0;i<definitions.size();i++) {
            if (i>0) cursor.expect(",");
            WithItem item=definitions.get(i);
            String name=name(item.getAlias().getName());
            List<String> aliases=new ArrayList<>();
            if (item.getWithItemList()!=null && !item.getWithItemList().isEmpty()) {
                cursor.expect("(");
                for (SelectItem<?> alias:SqlSyntax.astSnapshot(item.getWithItemList(),SelectItem.class,cursor.position())) {
                    if (alias.getAlias()!=null || !(alias.getExpression() instanceof Column) ||
                            ((Column)alias.getExpression()).getTable()!=null) throw cursor.problem("CTE_COLUMN_SHAPE_REQUIRED");
                    if (!aliases.isEmpty()) cursor.expect(",");
                    aliases.add(name(((Column)alias.getExpression()).getColumnName()));
                }
                cursor.expect(")");
            }
            cursor.expect("AS");
            Select child=item.getSelect();
            if (child==null || child instanceof ParenthesedSelect && ((ParenthesedSelect)child).getSelect()==null)
                throw cursor.problem("CTE_QUERY_REQUIRED");
            Cte entry=sequential?new Cte():ctes.get(name);
            SetOperationList recursive=recursiveDefinition(child,name);
            if (sequential && recursive!=null && (inherited.containsKey(name) ||
                    schema.lookup(Collections.singletonList(name))!=null)) recursive=null;
            // JSqlParser represents the defining parentheses as a grouped select.
            QueryContract.Node defined;
            if (recursive!=null) {
                if (RecursiveWalk.explicit(cursor.syntax.dialect) && !recursiveKeyword)
                    throw cursor.problem("RECURSION_KEYWORD_PROFILE_REQUIRED");
                defined=readRecursive(recursive,name,aliases,entry,ctes,depth+1);
                node.recursive=true;
            } else if (child instanceof ParenthesedSelect) defined=relationQuery(child,ctes,null,depth+1);
            else {
                cursor.expect("(");
                defined=relationQuery(child,ctes,null,depth+1);
                cursor.expect(")");
            }
            node.definitions.add(defined.id);
            if (!aliases.isEmpty() && aliases.size()!=defined.columns.size()) throw cursor.problem("CTE_COLUMN_COUNT_MISMATCH");
            entry.query=defined.id;
            if (recursive==null) entry.relation=rowShape(name,defined,aliases);
            if (sequential) publish(ctes,name,entry);
        }
        return ctes;
    }

    private SetOperationList recursiveDefinition(Select definition,String name) throws SqlProblem {
        Select body=definition instanceof ParenthesedSelect?((ParenthesedSelect)definition).getSelect():definition;
        if (!(body instanceof SetOperationList)) return null;
        SetOperationList set=(SetOperationList)body;
        if (set.getSelects()==null || set.getSelects().size()!=2) return null;
        Select second=SqlSyntax.astAt(set.getSelects(),1,Select.class,cursor.position());
        if (!(second instanceof PlainSelect)) return null;
        PlainSelect member=(PlainSelect)second;
        if (!(member.getFromItem() instanceof Table)) return null;
        List<String> identity=SchemaCatalog.tableName((Table)member.getFromItem(),cursor.syntax.dialect);
        return identity.size()==1 && identity.get(0).equals(name)?set:null;
    }

    private QueryContract.Node readRecursive(SetOperationList set,String name,List<String> aliases,Cte entry,
                                             Map<String,Cte> ctes,int depth) throws SqlProblem {
        int at=cursor.position();
        if (aliases.isEmpty() || set.getOperations()==null || set.getOperations().size()!=1)
            throw new SqlProblem("RECURSION_ANCHOR_REQUIRED",at);
        SetOperation operation=SqlSyntax.astAt(set.getOperations(),0,SetOperation.class,at);
        Select startQuery=SqlSyntax.astAt(set.getSelects(),0,Select.class,at);
        PlainSelect stepQuery=SqlSyntax.astAt(set.getSelects(),1,PlainSelect.class,at);
        if (!(operation instanceof UnionOp) || !((UnionOp)operation).isAll())
            throw new SqlProblem("RECURSION_ANCHOR_REQUIRED",at);
        cursor.expect("(");
        QueryContract.Node node=new QueryContract.Node(contract.nodes.size(),cursor.position());
        node.kind=QueryContract.Kind.RECURSIVE;
        contract.nodes.add(node);
        QueryContract.Node anchor=query(startQuery,ctes,null,depth+1,false,true);
        if (anchor.kind!=QueryContract.Kind.BLOCK || anchor.columns.size()!=aliases.size() || anchor.predicate!=null ||
                !anchor.relations.isEmpty() || anchor.grouping!=null || anchor.limit!=null || anchor.distinct)
            throw new SqlProblem("RECURSION_ANCHOR_REQUIRED",at);
        if (new HashSet<>(aliases).size()!=aliases.size()) throw cursor.problem("QUERY_COLUMN_NAME_CONFLICT");
        RecursiveWalk walk=RecursiveWalk.discover(anchor,stepQuery,aliases,cursor.syntax,at);
        cursor.syntax.profile.requireRecursion(walk.rows,at);
        node.recursion=walk;
        SchemaCatalog.Relation output=walk.relation(name,aliases,anchor,false,at);
        List<QueryContract.Column> results=new ArrayList<>();
        for (int i=0;i<aliases.size();i++) {
            QueryContract.Column start=anchor.columns.get(i);
            String label=aliases.get(i);
            NumericRange range=output.fields.get(label).range;
            results.add(new QueryContract.Column(start.value,label,start.labelSpan,TypedValue.Nullability.NOT_NULL,
                    range.exact()!=null,range));
        }
        node.columns=Collections.unmodifiableList(results);
        node.inputRows=node.resultRows=walk.rows;
        node.operands.add(anchor.id);
        entry.query=node.id;
        entry.relation=walk.relation(name,aliases,anchor,true,at);
        readSetOperator(operation,node);
        QueryContract.Node member=query(stepQuery,ctes,null,depth+1,false,true);
        walk.verifyMember(member,node.id,aliases,anchor,at);
        node.operands.add(member.id);
        cursor.expect(")");
        // Publish complete rows only after binding the recursive member against its input domain.
        node.minimumRows=walk.rows;
        node.constants=RowBounds.Constants.recursive(walk);
        entry.relation=output;
        entry.referenced=false;
        contract.completed.add(node);
        return node;
    }

    QueryContract.Node groupInput(QueryContract.Node group) throws SqlProblem {
        Integer index=group.operands.size()==1?group.operands.get(0):null;
        return inputNode(group,index);
    }

    QueryContract.Node inputNode(QueryContract.Node owner,Integer index) throws SqlProblem {
        if (index==null || index<0 || index>=contract.nodes.size())
            throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",owner.sourceStart);
        QueryContract.Node input=contract.nodes.get(index);
        if (input==null || input==owner || input.id!=index)
            throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",owner.sourceStart);
        return input;
    }

    SchemaCatalog.Relation rowShape(String name,QueryContract.Node defined,List<String> aliases) throws SqlProblem {
        return rowShape(Collections.singletonList(name),defined,aliases);
    }

    SchemaCatalog.Relation rowShape(List<String> name,QueryContract.Node defined,List<String> aliases) throws SqlProblem {
        if (!aliases.isEmpty() && aliases.size()!=defined.columns.size())
            throw cursor.problem("DDL_VIEW_COLUMN_COUNT_REQUIRED");
        Map<String,SchemaCatalog.Field> fields=new LinkedHashMap<>();
        QueryContract.Node source=defined;
        for (int depth=0;source.kind==QueryContract.Kind.GROUP;depth++) {
            if (depth>=cursor.syntax.maxDepth) throw new SqlProblem("PARSE_DEPTH_LIMIT",source.sourceStart);
            source=groupInput(source);
        }
        boolean traceKeys=source.kind==QueryContract.Kind.BLOCK && source.grouping==null;
        Map<Integer,Map<String,String>> outputs=new LinkedHashMap<>();
        for (int column=0;column<defined.columns.size();column++) {
            QueryContract.Column value=defined.columns.get(column);
            String label=aliases.isEmpty()?value.label:aliases.get(column);
            TypedValue.requireOutput(value.value,column+1,value.labelOffset(defined.sourceStart));
            SchemaCatalog.Field field=SchemaCatalog.Field.projected(label,value);
            if (fields.put(label,field)!=null) throw cursor.problem("QUERY_COLUMN_NAME_CONFLICT");
            if (traceKeys && field.notNull && value.value instanceof Scalar) {
                Scalar input=(Scalar)value.value;
                if (input.directKey() && input.relation>=0 && input.relation<source.relations.size())
                    outputs.computeIfAbsent(input.relation,k->new LinkedHashMap<>()).putIfAbsent(input.field.name,label);
            }
        }
        List<Set<String>> projected=new ArrayList<>();
        for (Map.Entry<Integer,Map<String,String>> entry:outputs.entrySet()) {
            int index=entry.getKey();
            Map<String,String> outputKey=entry.getValue();
            QueryContract.Relation input=source.relations.get(index);
            if (!RelationScope.coversKey(input,outputKey.keySet()) ||
                    !RelationScope.preservesRow(source.relations,source.predicate,index)) continue;
            for (Set<String> key:input.candidateKeys) if (outputKey.keySet().containsAll(key)) {
                Set<String> names=new LinkedHashSet<>();
                for (String part:key) names.add(outputKey.get(part));
                projected.add(names);
            }
        }
        if (defined.projectedKey!=null && !defined.projectedKey.isEmpty() && defined.projectedKey.cardinality()<fields.size()) {
            Set<String> key=new LinkedHashSet<>();
            int position=0;
            for (String field:fields.keySet()) if (defined.projectedKey.get(++position)) key.add(field);
            if (!projected.contains(key)) projected.add(key);
        }
        if (defined.uniqueRows() && !fields.isEmpty() && !projected.contains(fields.keySet())) projected.add(fields.keySet());
        return SchemaCatalog.Relation.derived(name,fields,projected);
    }

    private String name(String spelling) throws SqlProblem {
        if (spelling==null || spelling.isEmpty()) throw cursor.problem("AST_EXPRESSION_INCOMPLETE");
        Token token=cursor.take();
        if (!spelling.equals(token.span.in(cursor.syntax.sql))) throw cursor.problem("IDENTIFIER_SOURCE_MISMATCH");
        String value=SchemaCatalog.identifier(spelling,cursor.syntax.dialect);
        contract.names.put(token.span,value);
        return value;
    }

    private void readSet(SetOperationList set,QueryContract.Node node,Map<String,Cte> ctes,RelationScope parent,int depth,
                         boolean discardLabels) throws SqlProblem {
        if (set.getSelects()==null || set.getOperations()==null) throw cursor.problem("SET_OPERANDS_REQUIRED");
        List<Select> arms=SqlSyntax.astSnapshot(set.getSelects(),Select.class,cursor.position());
        List<SetOperation> operators=SqlSyntax.astSnapshot(set.getOperations(),SetOperation.class,cursor.position());
        if (operators.isEmpty() || arms.size()!=operators.size()+1) throw cursor.problem("SET_OPERANDS_REQUIRED");
        node.kind=QueryContract.Kind.SET;
        boolean unique=false;
        for (int i=0;i<arms.size();i++) {
            Span all=i==0?null:readSetOperator(operators.get(i-1),node);
            Select operand=arms.get(i);
            if (operand==set) throw cursor.problem("AST_EXPRESSION_INCOMPLETE");
            QueryContract.Node arm=query(operand,ctes,parent,depth+1,Use.SET_OPERAND,discardLabels);
            node.operands.add(arm.id);
            RowBounds.Constants rows=RowBounds.Constants.read(arm);
            if (i==0) {
                node.constants=rows;
                node.columns=arm.columns;
                node.inputRows=arm.resultRows;
                node.minimumRows=arm.minimumRows;
                unique=arm.uniqueRows();
                node.projectedKey=arm.outputKey();
            } else {
                QueryContract.SetKind operation=node.operators.get(i-1);
                List<QueryContract.Column> combined=combine(node.columns,arm.columns,operation);
                int separator=RowBounds.separatingColumn(node,arm);
                // A tuple proof can separate branches with overlapping marginal
                // ranges. Do not attribute this evidence to a single ordering key.
                boolean separate=separator>=0 || node.constants!=null && node.constants.disjoint(rows);
                BitSet separators=null;
                if (!separate && (i>1 || expandable(arm) || expandable(inputNode(node,node.operands.get(0)))) &&
                        (operation!=QueryContract.SetKind.UNION_ALL || unique && arm.uniqueRows())) {
                    separators=separatePrefix(node,arm);
                    separate=separators!=null;
                }
                long upper=RowBounds.setRows(node.inputRows,arm.resultRows,operation,separate,combined);
                if (all!=null) {
                    // A one-row EXCEPT ALL result does not imply a unique left input.
                    boolean redundant=unique || operation.intersection() && (upper==0 || arm.uniqueRows());
                    // Check the raw ALL counts before normalizing the operator.
                    // A matching output alone cannot establish input uniqueness.
                    if (redundant && node.constants!=null && rows!=null)
                        redundant=node.constants.sameDistinctResult(rows,operation);
                    contract.setAllModifiers.put(all,redundant);
                    if (redundant) {
                        operation=operation.intersection()?QueryContract.SetKind.INTERSECT:QueryContract.SetKind.DIFFERENCE;
                        node.operators.set(i-1,operation);
                        upper=RowBounds.setRows(node.inputRows,arm.resultRows,operation,separate,combined);
                    }
                }
                node.constants=node.constants==null || rows==null?null:node.constants.combine(rows,operation);
                long copies=node.constants!=null?node.constants.size():
                        separate?RowBounds.UNKNOWN:RowBounds.repeatedTupleRows(node,arm,operation);
                if (copies!=RowBounds.UNKNOWN) upper=copies;
                node.minimumRows=copies!=RowBounds.UNKNOWN?copies:
                        RowBounds.setMinimum(node.minimumRows,unique,separate,operation,arm);
                node.projectedKey=setKey(node,arm,operation,upper,separator,separators,unique);
                node.inputRows=upper;
                // Only the accumulated prefix feeds the next operator. Never use
                // its output uniqueness to justify rewriting its own quantifier.
                node.columns=node.constants!=null && i+1<arms.size()?
                        node.constants.refine(combined):combined;
                unique=node.projectedKey!=null || operation.removesDuplicates() || upper!=RowBounds.UNKNOWN && upper<=1 ||
                        node.constants!=null && node.constants.unique() ||
                        operation==QueryContract.SetKind.UNION_ALL && separate && unique && arm.uniqueRows();
                // A later UNION can vary a column that is constant across this
                // prefix. Minimize its key now, while the proof still holds.
                if (unique && i+1<arms.size()) {
                    node.reduceUniqueKey();
                    node.inputRows=RowBounds.boundUniqueRows(node,upper);
                }
            }
        }
        node.groupedQueryUnique=unique;
    }

    // A prefix may be disjoint from the next operand even though each
    // individual column overlaps. Keep all positions used by the proof.
    private BitSet separatePrefix(QueryContract.Node prefix,QueryContract.Node right) throws SqlProblem {
        int count=prefix.operands.size()-1;
        BitSet positions=new BitSet();
        return separateInputs(prefix,count,right,positions,0) && !positions.isEmpty()?positions:null;
    }

    private static boolean expandable(QueryContract.Node node) {
        return node.kind==QueryContract.Kind.GROUP || node.kind==QueryContract.Kind.SET;
    }

    // A group only restricts rows and preserves output positions. For a set,
    // every tuple originates in the first arm or a later UNION arm. Expand
    // only pairs whose combined ranges overlap, never a Cartesian list.
    private boolean separateInputs(QueryContract.Node node,int count,QueryContract.Node other,
                                   BitSet positions,int depth) throws SqlProblem {
        int width=other.columns.size();
        long cost=(long)count*Math.max(1,width);
        if (depth>=32 || count<1 || cost>remainingSetComparisons) return false;
        remainingSetComparisons-=(int)cost;
        for (int i=0;i<count;i++) {
            if ((i&127)==0) SqlSyntax.checkpoint(cursor.position());
            if (i>0) {
                QueryContract.SetKind op=node.operators.get(i-1);
                if (op!=QueryContract.SetKind.UNION && op!=QueryContract.SetKind.UNION_ALL) continue;
            }
            QueryContract.Node arm=inputNode(node,node.operands.get(i));
            if (arm.resultRows==0 || other.resultRows==0) continue;
            if (width!=arm.columns.size()) return false;
            int position=RowBounds.separatingOutput(arm,other);
            if (position>0) positions.set(position);
            else if (expandable(arm)) {
                if (!separateInputs(arm,arm.operands.size(),other,positions,depth+1)) return false;
            } else if (!expandable(other) ||
                    !separateInputs(other,other.operands.size(),arm,positions,depth+1)) return false;
        }
        return true;
    }

    private static BitSet setKey(QueryContract.Node left,QueryContract.Node right,
                                 QueryContract.SetKind operation,long upper,int separator,BitSet separators,boolean leftUnique) {
        if (upper==0 || upper==1) return new BitSet();
        BitSet key=left.projectedKey;
        if (operation.difference()) return key;
        if (operation.intersection()) {
            // Each output tuple occurs at most as often as in either operand, even for ALL.
            BitSet alternative=right.outputKey();
            return alternative!=null && (key==null || alternative.cardinality()<key.cardinality())?alternative:key;
        }
        if (left.inputRows==0) return right.outputKey();
        if (right.resultRows==0) return key;
        if (separator<1 && separators==null || !leftUnique || !right.uniqueRows()) return null;
        if (key==null) {
            key=new BitSet();
            key.set(1,left.columns.size()+1);
        }
        key.or(right.outputKey());
        if (separators!=null) key.or(separators);
        else key.set(separator);
        return key;
    }

    private Span readSetOperator(SetOperation op,QueryContract.Node node) throws SqlProblem {
        int operatorOffset=cursor.position();
        QueryContract.SetKind kind;
        Span all=null;
        if (op instanceof UnionOp) {
            UnionOp union=(UnionOp)op;
            cursor.expect("UNION");
            if (union.isDistinct() && !cursor.at("DISTINCT")) throw cursor.problem("SET_DISTINCT_SYNTAX_REQUIRED");
            if (union.isAll()) cursor.expect("ALL");
            kind=union.isAll()?QueryContract.SetKind.UNION_ALL:QueryContract.SetKind.UNION;
        } else if (op instanceof IntersectOp) {
            cursor.expect("INTERSECT");
            if (cursor.at("ALL")) all=cursor.take().span;
            kind=all==null?QueryContract.SetKind.INTERSECT:QueryContract.SetKind.INTERSECT_ALL;
        } else if (op instanceof MinusOp || op instanceof ExceptOp) {
            Token token=cursor.expect(op instanceof MinusOp?"MINUS":"EXCEPT");
            if (cursor.at("ALL")) all=cursor.take().span;
            kind=all==null?QueryContract.SetKind.DIFFERENCE:QueryContract.SetKind.DIFFERENCE_ALL;
            contract.setKeywords.put(token.span,QueryContract.SetKind.DIFFERENCE);
        } else throw cursor.problem("SET_OPERATOR_REQUIRED");
        DialectGrammar.validateSet(cursor.syntax.profile,kind,op instanceof MinusOp,cursor.position());
        if (cursor.at("DISTINCT")) {
            if (!kind.removesDuplicates() || !DialectGrammar.explicitDistinct(cursor.syntax.profile,kind))
                throw cursor.problem("SET_DISTINCT_SYNTAX_REQUIRED");
            contract.distinctModifiers.put(cursor.take().span,kind);
        }
        if (!node.operators.isEmpty()) {
            QueryContract.SetKind prior=node.operators.get(node.operators.size()-1);
            if (!DialectGrammar.leftFoldTransition(cursor.syntax.dialect,prior,kind) ||
                    !DialectGrammar.leftFoldTransition(target,prior,kind))
                throw new SqlProblem("SET_OPERATOR_PRECEDENCE_REQUIRED",operatorOffset,"SET_OPERATOR",
                        "SET["+node.operators.size()+"] "+prior+" -> "+kind);
        }
        node.operators.add(kind);
        node.operatorOffsets.add(operatorOffset);
        return all;
    }

    private List<QueryContract.Column> combine(List<QueryContract.Column> left,List<QueryContract.Column> right,
                                                     QueryContract.SetKind operation) throws SqlProblem {
        if (left.size()!=right.size()) throw cursor.problem("SET_COLUMN_COUNT_MISMATCH");
        List<QueryContract.Column> columns=new ArrayList<>();
        for (int i=0;i<left.size();i++) {
            QueryContract.Column a=left.get(i),b=right.get(i);
            SqlType type=a.type();
            if (type==null || !type.sameDomain(b.type()))
                throw cursor.problem("SET_TYPE_PROMOTION_REQUIRED");
            TypedValue.Nullability nullable=a.nullability;
            if (!operation.difference()) {
                nullable=TypedValue.alternativeNullability(Arrays.asList(a,b));
                if (operation.intersection()) {
                    if (a.nullability==TypedValue.Nullability.NOT_NULL || b.nullability==TypedValue.Nullability.NOT_NULL)
                        nullable=TypedValue.Nullability.NOT_NULL;
                    else if (a.nullability==TypedValue.Nullability.NULL_ONLY || b.nullability==TypedValue.Nullability.NULL_ONLY)
                        nullable=TypedValue.Nullability.NULL_ONLY;
                }
            }
            if (type.decodedBinary() || type.binaryCapacity()) {
                if (type.binaryCapacity() && operation!=QueryContract.SetKind.UNION_ALL)
                    throw cursor.problem("BINARY_COMPARISON_DOMAIN_REQUIRED");
                if (a.nullability==TypedValue.Nullability.UNKNOWN || b.nullability==TypedValue.Nullability.UNKNOWN)
                    throw cursor.problem("BINARY_BIND_DOMAIN_REQUIRED");
                columns.add(a.combineBytes(b,operation,nullable));
                continue;
            }
            if (type.family==SqlType.Family.LOGICAL || type.binaryFloat()) {
                // SELECT operands have already proved the same native domain.
                // No implicit integer/bit promotion or floating arithmetic is
                // allowed here. Keep sparse witnesses from both sides.
                if (!a.provenCastResult() || !b.provenCastResult())
                    throw cursor.problem("SET_TYPE_PROMOTION_REQUIRED");
                columns.add(a.combineNumeric(b,operation,nullable));
                continue;
            }
            if (!type.sameNumericDomain(b.type())) {
                // A repeated exact CHAR value compares equal under any
                // collation. Different values require a non-comparing union.
                if (a.fullWidthLiterals() && b.fullWidthLiterals() &&
                        (operation==QueryContract.SetKind.UNION_ALL ||
                                a.knownText()!=null && a.knownText().equals(b.knownText()))) {
                    boolean present=nullable!=TypedValue.Nullability.NULL_ONLY;
                    columns.add(new QueryContract.Column(a.value,a.label,a.labelSpan,nullable,false,null,present,null,
                            a.binaryOrder && b.binaryOrder,present,TextBounds.set(operation,a,b),
                            TextBounds.setValue(operation,a,b)));
                    continue;
                }
                // UNION ALL does not compare text. Duplicate removal also needs collation evidence.
                boolean text=type.verifiedVarchar();
                if (text && operation!=QueryContract.SetKind.UNION_ALL && !(a.binaryOrder && b.binaryOrder) ||
                        !a.provenNonNumericColumn() || !b.provenNonNumericColumn())
                    throw cursor.problem("SET_TYPE_PROMOTION_REQUIRED");
                if (type.family==SqlType.Family.TIME) {
                    columns.add(a.combineTimes(b,operation,nullable));
                    continue;
                }
                if (text && operation.intersection() && nullable!=TypedValue.Nullability.NOT_NULL &&
                        TextBounds.disjoint(a,b)) nullable=TypedValue.Nullability.NULL_ONLY;
                MetadataInput.CivilRange civil=null;
                if (!text && nullable!=TypedValue.Nullability.NULL_ONLY) {
                    if (operation.difference()) civil=a.civilRange();
                    else if (operation.intersection()) {
                        civil=a.civilRange()==null?b.civilRange():b.civilRange()==null?a.civilRange():
                                a.civilRange().intersection(b.civilRange());
                        if (civil==null && a.civilRange()!=null && b.civilRange()!=null &&
                                nullable!=TypedValue.Nullability.NOT_NULL) nullable=TypedValue.Nullability.NULL_ONLY;
                    } else civil=MetadataInput.CivilRange.alternatives(Arrays.asList(a,b));
                }
                TextBounds lengths=text?TextBounds.set(operation,a,b):null;
                columns.add(new QueryContract.Column(a.value,a.label,a.labelSpan,nullable,false,null,
                        text && nullable!=TypedValue.Nullability.NULL_ONLY && operation.preservesConstraint(
                                a.nullability==TypedValue.Nullability.NULL_ONLY || a.excludesEmptyText(),
                                b.nullability==TypedValue.Nullability.NULL_ONLY || b.excludesEmptyText()),civil,
                        text && a.binaryOrder && b.binaryOrder,
                        text && operation.preservesConstraint(a.nullability==TypedValue.Nullability.NULL_ONLY || a.printableKey(),
                                b.nullability==TypedValue.Nullability.NULL_ONLY || b.printableKey()),
                        lengths,!text?null:operation.intersection()?TextBounds.intersectionValue(a,b,lengths):
                                TextBounds.setValue(operation,a,b)));
                continue;
            }
            columns.add(a.combineNumeric(b,operation,nullable));
        }
        return Collections.unmodifiableList(columns);
    }
}
