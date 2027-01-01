package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import java.util.*;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.NullValue;
import net.sf.jsqlparser.expression.CastExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.statement.select.*;
import io.utililabs.jsm.sql.QueryContract.Column;

/** Source contract for ordered projections, their row source and a three-valued numeric filter. */
final class ProjectionContract {
    // Restrict emitted values only. A group's existence and a window frame's
    // emptiness are separate from the domain of their non-NULL contributors.
    private void temporalOutputs(List<Column> fields,Condition.Contributors contributors) {
        for (int i=0;i<fields.size();i++) {
            Column output=fields.get(i);
            if (output.type()==null || !output.type().temporal() ||
                    output.nullability==TypedValue.Nullability.NULL_ONLY) continue;
            TypedValue input=output.value;
            Condition local=null;
            Condition.Contributors population=contributors;
            if (input instanceof WindowValue) {
                population=contributors.windowInputs(grouping!=null);
                WindowValue window=(WindowValue)input;
                if (window.fallback!=null || grouping!=null && grouping.extended) continue;
                if (window.aggregate!=null) local=window.aggregate.filter;
                input=window.input;
            } else if (input instanceof AggregateValue) {
                AggregateValue aggregate=(AggregateValue)input;
                local=aggregate.filter;
                input=aggregate.input;
            } else if (grouping==null) continue;
            if (!(input instanceof Scalar) || local==null && (predicate==null || population!=contributors)) continue;
            Column source=population.column((Scalar)input,local);
            TypedValue.Nullability state=output.nullability;
            if (input==output.value && grouping!=null && !grouping.extended) state=source.nullability;
            fields.set(i,output.temporalProjection(source,state));
        }
    }

    final List<Column> columns;
    final long contributorBound;
    final RelationScope relations;
    final RowBounds.Constants inputConstants;
    final RowBounds.Constants joinedRows;
    final ExpressionReader expressions;
    final Condition predicate;
    final Span predicateSpan;
    final boolean distinct;
    final GroupingContract grouping;
    final GroupingContract.Domains groupDomains;
    final Span singletonFrom;
    final int fromEnd,groupStart;
    final RowLimit.TopClause top;
    final int rowLimitHeader;
    ProjectionContract(SqlSyntax syntax,Dialect target,SchemaCatalog schema) throws SqlProblem {
        this(plain(syntax),new QueryReader(syntax,target,schema),Collections.emptyMap(),null,0,QueryReader.Use.STATEMENT,false,-1);
        // Only closed, standalone projections use this entry point.
        SqlCursor cursor=expressions.cursor;
        if (cursor.at(";")) cursor.take();
        if (!cursor.allConsumed() || cursor.bindCount!=syntax.bindings.size()) throw cursor.problem("QUERY_CLAUSE_CONTRACT_REQUIRED");
    }

    private static PlainSelect plain(SqlSyntax syntax) throws SqlProblem {
        if (!(syntax.ast instanceof PlainSelect)) throw new SqlProblem("STATEMENT_CONTRACT_REQUIRED",0);
        return (PlainSelect)syntax.ast;
    }

    // A missing owner cannot supply a value or a plan. Consume only the
    // remaining direct unqualified fields and the actual FROM tree to prove
    // that the error is local. No invented column, retry or discarded suffix.
    private boolean readRemainder(QueryReader reader,List<?> projections,int first) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        try {
            for (int i=first;i<projections.size();i++) {
                if (!(projections.get(i) instanceof SelectItem<?>)) return false;
                SelectItem<?> item=(SelectItem<?>)projections.get(i);
                if (!(item.getExpression() instanceof net.sf.jsqlparser.schema.Column)) return false;
                net.sf.jsqlparser.schema.Column field=(net.sf.jsqlparser.schema.Column)item.getExpression();
                if (field.getTable()!=null || ClockValue.recognizes(field,cursor.syntax.dialect)) return false;
                if (i!=first) cursor.expect(",");
                expressions.name(field.getColumnName());
                if (item.getAlias()!=null) {
                    if (cursor.at("AS")) cursor.take();
                    expressions.name(item.getAlias().getName());
                }
            }
            relations.consume(expressions);
            if (cursor.at(";")) cursor.take();
            return cursor.allConsumed() && expressions.clocks.isEmpty() && expressions.mappedFunctions.isEmpty() &&
                    expressions.sequenceCalls.isEmpty() && reader.contract.independentSelect();
        } catch (SqlProblem uncertain) {
            uncertain.requireRetryable();
            return false;
        }
    }

    ProjectionContract(PlainSelect select,QueryReader reader,Map<String,QueryReader.Cte> ctes,RelationScope parent,
                       int depth,QueryReader.Use use,boolean discardLabels,int blockId) throws SqlProblem {
        boolean existence=use==QueryReader.Use.EXISTS;
        SqlCursor cursor=reader.cursor;
        SqlSyntax syntax=cursor.syntax;
        RowLimit.OuterCap cap=RowLimit.OuterCap.recognize(select,syntax);
        if (cap!=null) reader.outerCaps.put(((ParenthesedSelect)select.getFromItem()).getSelect(),cap);
        relations=new RelationScope(select,reader,parent,ctes,depth);
        expressions=new ExpressionReader(reader,relations,ctes,depth);
        expressions.pendingWindowKeys=new LinkedHashMap<>();
        // JOIN conditions have their own evaluation site. Only the residual
        // WHERE can constrain the projected rows of a marked outer join.
        expressions.flow.checkPredicateInputs(relations.legacy==null?select.getWhere():relations.legacy.filter);
        cursor.expect("SELECT");
        distinct=select.getDistinct()!=null;
        if (distinct) cursor.expect("DISTINCT");
        rowLimitHeader=cursor.previousEnd();
        top=RowLimit.readTop(select.getTop(),cursor);
        List<Column> fields=new ArrayList<>();
        Set<String> aliases=new HashSet<>();
        if (select.getSelectItems()==null || select.getSelectItems().isEmpty())
            throw cursor.problem("AST_PROJECTION_INCOMPLETE");
        List<?> projections=SqlSyntax.astSnapshot(select.getSelectItems(),Object.class,cursor.position());
        for (int itemIndex=0;itemIndex<projections.size();itemIndex++) {
            Object element=projections.get(itemIndex);
            if (!(element instanceof SelectItem<?>)) throw cursor.problem("AST_PROJECTION_INCOMPLETE");
            SelectItem<?> item=(SelectItem<?>)element;
            if (!fields.isEmpty()) cursor.expect(",");
            int start=cursor.position();
            if (item.getExpression() instanceof AllColumns) {
                boolean mixed=!(item.getExpression() instanceof AllTableColumns) && projections.size()>1;
                if (item.getAlias()!=null || mixed && !syntax.dialect.has(Dialect.Feature.MIXED_WILDCARD))
                    throw cursor.problem("WILDCARD_CONTRACT_REQUIRED");
                int ordinal=fields.size();
                fields.addAll(relations.wildcard((AllColumns)item.getExpression(),expressions,
                        mixed && !reader.target.has(Dialect.Feature.MIXED_WILDCARD)));
                for (int i=ordinal;i<fields.size();i++)
                    IdentifierRules.requireLabel(fields.get(i).label,syntax.profile,start);
                if (fields.size()>ordinal) {
                    QueryContract.OutputSite site=new QueryContract.OutputSite(blockId,ordinal,fields.size());
                    reader.contract.outputSites.put(new Span(start,cursor.previousEnd()),site);
                    reader.contract.outputSites.put(syntax.active.get(cursor.index()-1).span,site);
                }
                continue;
            }
            reader.reserveOutputs(1,start);
            TypedValue value;
            Expression expression=SqlSyntax.astPart(item.getExpression(),Expression.class,start);
            CastExpression cast=expression instanceof CastExpression?(CastExpression)expression:null;
            SequenceValue.Syntax generator=SequenceValue.syntax(cast==null?expression:cast.getLeftExpression(),syntax.dialect);
            if (generator!=null && (cast==null || existence || depth!=0 || distinct || !ctes.isEmpty() ||
                    !relations.isEmpty() || select.getWhere()!=null ||
                    select.getGroupBy()!=null || select.getHaving()!=null || select.getTop()!=null ||
                    select.getLimit()!=null || select.getOffset()!=null || select.getFetch()!=null ||
                    select.getOrderByElements()!=null && !select.getOrderByElements().isEmpty()))
                throw cursor.problem("SEQUENCE_EVALUATION_COUNT_REQUIRED");
            String root=select.getOracleHierarchical()==null?null:RecursiveWalk.rootConstant(cast);
            try {
                value=root!=null?expressions.rootConstant(cast,root,reader.contract):
                        generator!=null?expressions.sequence(cast,generator):
                        reader.contract.argumentProjection && depth==0?expressions.routineInput(expression):expressions.resultValue(expression);
            } catch (SqlProblem issue) {
                if (depth==0 && syntax.ast==select && syntax.bindings.isEmpty() && cursor.position()==start &&
                        ("RELATION_CONTRACT_REQUIRED".equals(issue.getMessage()) ||
                         "COLUMN_SCOPE_AMBIGUOUS".equals(issue.getMessage()) ||
                         "COLUMN_TYPE_OR_ORIGIN_REQUIRED".equals(issue.getMessage())) &&
                        readRemainder(reader,projections,itemIndex)) syntax.isolatedProjection=issue;
                throw issue;
            }
            expressions.finishEvaluations(QueryContract.Node.Site.PROJECTION,fields.size(),start);
            if (value instanceof SequenceValue && projections.size()>1 && !((SequenceValue)value).current)
                throw new SqlProblem("SEQUENCE_EVALUATION_COUNT_REQUIRED",((SequenceValue)value).range.start);
            boolean latentLiteral=existence && (item.getExpression() instanceof LongValue || item.getExpression() instanceof NullValue);
            if (latentLiteral && value instanceof Scalar && ((Scalar)value).value!=null)
                value=Scalar.literal(((Scalar)value).value,null);
            // Only a protected routine body can record a read without
            // promising the caller a portable output type for a literal.
            boolean dependencyLiteral=use==QueryReader.Use.ROUTINE_DEPENDENCY && value instanceof Scalar &&
                    (((Scalar)value).constant() || ((Scalar)value).origin==Scalar.Origin.SQL_NULL);
            if (value==null || !latentLiteral && !dependencyLiteral)
                TypedValue.requireOutput(value,fields.size()+1,start);
            if (value instanceof Scalar && ((Scalar)value).rawBind) throw new SqlProblem("BIND_RESULT_TYPE_CONTEXT_REQUIRED",start);
            String label;
            Span span;
            QueryContract.OutputSite site=new QueryContract.OutputSite(blockId,fields.size(),fields.size()+1);
            if (value instanceof ExpressionReader.LogicalCast) {
                ExpressionReader.LogicalCast logical=(ExpressionReader.LogicalCast)value;
                reader.contract.outputSites.put(logical.name,site);
                if (logical.truth!=null) reader.contract.outputSites.put(logical.operand,site);
            }
            if (expression instanceof net.sf.jsqlparser.schema.Column && cursor.index()>0)
                reader.contract.outputSites.put(syntax.active.get(cursor.index()-1).span,site);
            if (reader.contract.argumentProjection && depth==0) {
                // ProcedureCall supplies positional sentinels, not DB result
                // labels. They have no identifier folding or mapping rules.
                cursor.expect("AS");
                Token marker=cursor.take();
                if (item.getAlias()==null || marker.kind!=Token.Kind.WORD)
                    throw cursor.problem("PROCEDURE_CALL_CONTRACT_REQUIRED");
                span=marker.span;
                label=span.in(syntax.sql);
            } else if (item.getAlias()!=null) {
                boolean explicit=cursor.at("AS");
                if (explicit) cursor.take();
                Token token=expressions.name(item.getAlias().getName());
                reader.contract.namePositions.put(token.span,explicit?
                        IdentifierRules.Position.AS_LABEL:IdentifierRules.Position.LABEL);
                label=expressions.names.get(token.span);
                aliases.add(label);
                span=token.span;
                reader.contract.outputSites.put(span,site);
            } else if (item.getExpression() instanceof net.sf.jsqlparser.schema.Column && value instanceof Scalar && ((Scalar)value).field!=null) {
                net.sf.jsqlparser.schema.Column column=(net.sf.jsqlparser.schema.Column)item.getExpression();
                label=SchemaCatalog.identifier(column.getColumnName(),syntax.dialect);
                span=new Span(start,start);
                if (!label.equals(((Scalar)value).field.name)) {
                    int aliasAt=cursor.previousEnd();
                    Span insertion=new Span(aliasAt,aliasAt);
                    reader.contract.labelAliases.put(insertion,label);
                    reader.contract.outputSites.put(insertion,site);
                    aliases.add(label);
                }
            } else if (item.getExpression() instanceof net.sf.jsqlparser.schema.Column && value instanceof NullFallback) {
                net.sf.jsqlparser.schema.Column column=(net.sf.jsqlparser.schema.Column)item.getExpression();
                label=SchemaCatalog.identifier(column.getColumnName(),syntax.dialect);
                span=new Span(start,start);
                if (reader.target==Dialect.SQLSERVER) {
                    int aliasAt=cursor.previousEnd();
                    Span insertion=new Span(aliasAt,aliasAt);
                    reader.contract.labelAliases.put(insertion,label);
                    reader.contract.outputSites.put(insertion,site);
                }
            } else if (latentLiteral || discardLabels) { label=""; span=new Span(start,start); }
            else throw new SqlProblem("IMPLICIT_LABEL_CONTRACT_REQUIRED",start);
            if (label==null || !label.isEmpty() || item.getAlias()!=null || !latentLiteral && !discardLabels)
                IdentifierRules.requireLabel(label,syntax.profile,span.start);
            fields.add(new Column(value,label,span));
        }
        if (!expressions.sequenceCalls.isEmpty() && fields.size()>1) {
            // NEXTVAL stays a single-item projection. Reading an initialized value may
            // accompany closed constants, never another source of session state or failure.
            for (Column field:fields) {
                if (field.value instanceof SequenceValue && ((SequenceValue)field.value).current) continue;
                if (field.value instanceof Scalar && ((Scalar)field.value).constant()) continue;
                if (field.value instanceof TemporalValue ||
                        field.value instanceof BinaryValue && field.value.safeToRepeat() &&
                                field.value.binaryDomain().size()==1) continue;
                throw new SqlProblem("SEQUENCE_EVALUATION_COUNT_REQUIRED",field.labelOffset(cursor.position()));
            }
        }
        if (distinct && fields.stream().anyMatch(field->field.type()==SqlType.UNRESOLVED_COLUMN))
            throw cursor.problem("COLUMN_TYPE_OR_ORIGIN_REQUIRED");
        if (distinct && fields.stream().anyMatch(field->field.type()!=null &&
                field.type().family==SqlType.Family.CHARACTER && field.nullability()!=TypedValue.Nullability.NULL_ONLY &&
                field.value.knownText()==null && !field.binaryOrder)) throw cursor.problem("TEXT_DISTINCT_COLLATION_REQUIRED");
        if (syntax.dialect != reader.target && expressions.functions.values().stream()
                .anyMatch(call->call.operation==ExpressionReader.Operation.FIRST_NON_NULL))
            throw cursor.problem("FUNCTION_RESULT_NULLABILITY_REQUIRED");
        expressions.aggregateContext=false;
        expressions.windowContext=false;
        int sourcesAt=cursor.position();
        // A synthetic argument list is not a SELECT statement. Do not
        // advertise a FROM-less query or create a DUAL insertion point.
        if (reader.contract.argumentProjection && depth==0) {
            if (select.getFromItem()!=null || select.getJoins()!=null && !select.getJoins().isEmpty())
                throw cursor.problem("PROCEDURE_CALL_CONTRACT_REQUIRED");
            singletonFrom=null;
        } else singletonFrom=relations.consume(expressions);
        expressions.finishEvaluations(QueryContract.Node.Site.SOURCES,0,sourcesAt);
        fromEnd=cursor.previousEnd();
        if (cap!=null) {
            if (relations.bindings.size()!=1 || relations.bindings.get(0).derived==null)
                throw cursor.problem("ROW_LIMIT_DOMAIN_REQUIRED");
            QueryContract.Node inner=relations.bindings.get(0).derived.query;
            if (inner==null || inner.limit==null || inner.limit.syntax!=RowLimit.Syntax.ROWNUM)
                throw cursor.problem("ROW_LIMIT_DOMAIN_REQUIRED");
            reader.contract.outerCaps.put(inner.limit,cap.consume(cursor));
            predicate=null;
            predicateSpan=null;
        } else if (select.getOracleHierarchical()!=null) {
            int at=cursor.position();
            predicate=RecursiveWalk.roots(select,expressions,cursor,reader.contract);
            expressions.finishEvaluations(QueryContract.Node.Site.FILTER,0,at);
            predicateSpan=predicate==null?null:new Span(at,cursor.previousEnd());
        } else if (relations.legacy!=null) {
            if (relations.legacy.filter==null) {
                predicate=null;
                predicateSpan=null;
            } else {
                Span boundary=cursor.expect("AND").span;
                relations.legacy.boundary=boundary;
                predicate=expressions.predicate(relations.legacy.filter);
                expressions.finishEvaluations(QueryContract.Node.Site.FILTER,0,boundary.start);
                predicateSpan=new Span(boundary.start,cursor.previousEnd());
            }
        } else if (select.getWhere()!=null) {
            int at=cursor.expect("WHERE").span.start;
            predicate=expressions.predicate(select.getWhere());
            expressions.finishEvaluations(QueryContract.Node.Site.FILTER,0,at);
            predicateSpan=new Span(at,cursor.previousEnd());
        } else { predicate=null; predicateSpan=null; }
        joinedRows=expressions.joinedRows();
        inputConstants=joinedRows==null?null:joinedRows.filter(relations,predicate);
        groupStart=cursor.position();
        grouping=GroupingContract.read(select,expressions,aliases,use);
        expressions.finishEvaluations(QueryContract.Node.Site.GROUPS,0,groupStart);
        groupDomains=grouping==null?GroupingContract.Domains.EMPTY:grouping.domains(predicate,reader.contract,syntax.dialect);
        contributorBound=relations.contributorBound(predicate,reader.contract);
        Condition.Contributors contributors=new Condition.Contributors(predicate,reader.contract,syntax.dialect);
        expressions.finishAggregateChecks(predicate,grouping,groupDomains,inputConstants,contributorBound,reader.contract,fields,contributors);
        Set<Scalar> varying=grouping==null || expressions.pendingWindowKeys.isEmpty()?
                Collections.emptySet():grouping.varyingKeys(groupDomains);
        for (Map.Entry<Integer,List<Scalar>> required:expressions.pendingWindowKeys.entrySet()) {
            if (grouping!=null && !grouping.extended && groupDomains.canonical(required.getValue()).containsAll(varying)) continue;
            if (!relations.uniqueWindowKeys(required.getValue(),predicate) &&
                    (grouping!=null || inputConstants==null || !inputConstants.uniqueKeys(relations,required.getValue())))
                throw reader.schema.missingOrderProof("WINDOW_TIE_CONTRACT_REQUIRED",required.getKey(),
                        grouping==null && relations.bindings.stream().anyMatch(b->b.sourceQuery<0 && b.relation!=null));
        }
        if (grouping!=null) {
            boolean empty=inputConstants!=null?inputConstants.isEmpty():relations.inputRows==0 || RowBounds.rejects(predicate);
            boolean nonemptyGroups=grouping.sets.stream().noneMatch(List::isEmpty);
            RowBounds.Constants constants=grouping.sets.size()==1 && grouping.sets.get(0).isEmpty()?inputConstants:null;
            for (int i=0;i<fields.size();i++) {
                Column column=fields.get(i);
                if (!(column.value instanceof AggregateValue)) continue;
                AggregateValue aggregate=(AggregateValue)column.value;
                if (constants!=null) {
                    Column exact=constants.aggregate(column,relations);
                    if (exact!=null) { fields.set(i,exact); continue; }
                }
                long limit=empty || RowBounds.rejects(aggregate.filter)?0:expressions.contributorLimits.getOrDefault(aggregate,contributorBound);
                TypedValue input=limit==0?aggregate.input:contributors.input(aggregate);
                TypedValue.Nullability state=column.nullability;
                if (aggregate.operation!=AggregateValue.Operation.COUNT && input!=null) {
                    if (limit==0 || input.nullability()==TypedValue.Nullability.NULL_ONLY)
                        state=TypedValue.Nullability.NULL_ONLY;
                    else if (nonemptyGroups && input.nullability()==TypedValue.Nullability.NOT_NULL &&
                            (aggregate.filter==null || aggregate.filter.truth==Condition.Truth.TRUE))
                        state=TypedValue.Nullability.NOT_NULL;
                }
                fields.set(i,new Column(aggregate,column.label,column.labelSpan,state,false,
                        aggregate.projectionBounds(limit,nonemptyGroups,input)));
            }
        }
        if (grouping!=null && grouping.extended) {
            for (Column column:fields) {
                if (!(column.value instanceof Scalar) && !(column.value instanceof AggregateValue) &&
                        !(column.value instanceof GroupingContract.Indicator))
                    throw new SqlProblem("GROUPING_PROJECTION_EXPRESSION_REQUIRED",
                            column.labelOffset(cursor.position()));
            }
            grouping.projectSubtotals(fields,inputConstants!=null?inputConstants.isEmpty():
                    relations.inputRows==0 || RowBounds.rejects(predicate));
        }
        if (grouping==null && (predicate!=null || inputConstants!=null && relations.bindings.size()>1)) {
            RowBounds.NumericInputs survivors=null;
            for (int i=0;i<fields.size();i++) {
                Column column=fields.get(i);
                TypedValue value=column.value,selected;
                if (!(value instanceof CaseValue) && !(value instanceof NullFallback)) continue;
                if (inputConstants!=null) {
                    if (survivors==null) survivors=RowBounds.NumericInputs.bounded(relations,inputConstants);
                    if (survivors==null) break;
                    selected=value instanceof CaseValue?((CaseValue)value).restrict(survivors):
                            ((NullFallback)value).restrict(survivors);
                } else {
                    selected=value instanceof CaseValue?contributors.select((CaseValue)value):
                            ((NullFallback)value).restrict(contributors);
                }
                if (selected!=value) fields.set(i,new Column(selected,column.label,column.labelSpan));
            }
        }
        if (grouping!=null || !expressions.windows.isEmpty())
            temporalOutputs(fields,contributors);
        if (!groupDomains.outputs.isEmpty()) for (int i=0;i<fields.size();i++) {
            Column column=fields.get(i);
            if (!(column.value instanceof Scalar)) continue;
            Column evidence=groupDomains.outputs.get((Scalar)column.value);
            if (evidence!=null) fields.set(i,column.groupedOutput(evidence));
        }
        columns=Collections.unmodifiableList(fields);
    }

}
