package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.*;
import java.math.*;
import java.util.*;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.arithmetic.*;
import net.sf.jsqlparser.expression.operators.conditional.*;
import net.sf.jsqlparser.expression.operators.relational.*;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.create.table.ColDataType;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;

/** Resolves scalar expressions against their scope and records only the tokens a lowering rule can own. */
final class ExpressionReader {
    final List<JoinUsing> usingJoins=new ArrayList<>();
    final Map<Span,Condition> joinPredicates=new HashMap<>();
    final List<LateralJoin> lateralJoins=new ArrayList<>();
    final Map<Span,String> usingKeyQualifiers=new LinkedHashMap<>();
    final List<JoinUsing.MergedColumn> mergedJoinColumns=new ArrayList<>();
    final List<QueryContract.Wildcard> namedJoinWildcards=new ArrayList<>();
    final Map<Span,NullFallback> nullFallbacks=new LinkedHashMap<>();
    final Map<Span,SqlType> casts=new LinkedHashMap<>();
    final Map<Span,String> names=new LinkedHashMap<>();
    final Set<Span> tableAliases=new LinkedHashSet<>();
    final Set<Span> mappedNames=new LinkedHashSet<>();
    final Map<Span,List<String>> implicitOwners=new LinkedHashMap<>();
    final Map<Span,String> requiredOwners=new LinkedHashMap<>();
    final Map<Span,FunctionContracts.Invocation> functions=new LinkedHashMap<>();
    final Map<Span,FormattedTimestamp.Slot> formats=new LinkedHashMap<>();
    final Map<Span,TemporalValue> temporals=new LinkedHashMap<>();
    final List<CalendarField> calendarFields=new ArrayList<>();
    final List<TemporalDifference> differences=new ArrayList<>();
    final List<TemporalTruncation> truncations=new ArrayList<>();
    final List<TemporalShift> temporalShifts=new ArrayList<>();
    final List<DateInput> dateInputs=new ArrayList<>();
    final List<JsonPresence> jsonPredicates=new ArrayList<>();
    final List<JsonScalar> jsonScalars=new ArrayList<>();
    final List<BinaryValue> binaries=new ArrayList<>();
    final List<ClockValue> clocks=new ArrayList<>();
    final List<NumericRounding> roundings=new ArrayList<>();
    final List<NumericPower> powers=new ArrayList<>();
    final List<TextPattern.Predicate> patternPredicates=new ArrayList<>();
    final List<QueryContract.BitMask> bitMasks=new ArrayList<>();
    final List<QueryContract.TruthForm> truthForms=new ArrayList<>();
    final List<QueryContract.PredicateCast> predicateCasts=new ArrayList<>();
    final Map<Span,String> textLiterals=new LinkedHashMap<>();
    final List<NumericExtreme> extremes=new ArrayList<>();
    final List<NumericNullIf> nullGuards=new ArrayList<>();
    // Only folded calls lose their operands. Projected calls (including
    // a lowered FULL JOIN key) already participate in typed result comparison.
    final List<NullFallback> fallbackEvaluations=new ArrayList<>();
    final List<NumericDivision> divisions=new ArrayList<>();
    final List<TextJoin> textJoins=new ArrayList<>();
    final Map<Span,AggregateValue> aggregates=new LinkedHashMap<>();
    final List<StringAggregate> stringAggregates=new ArrayList<>();
    final Map<Span,GroupingContract.Indicator> indicators=new LinkedHashMap<>();
    final Map<Span,WindowValue> windows=new LinkedHashMap<>();
    final Map<Span,MappedFunction> mappedFunctions=new LinkedHashMap<>();
    final List<NullComparison> nullComparisons=new ArrayList<>();
    final Map<Span,Condition> comparisons=new LinkedHashMap<>();
    final Map<Span,Integer> slicePositions=new LinkedHashMap<>();
    final Map<Span,TextValue> characterCalls=new LinkedHashMap<>();
    final List<TextTrim> textTrims=new ArrayList<>();
    final Map<Span,NumericChoices<TextLength>> textLengths=new LinkedHashMap<>();
    final Map<Span,NumericChoices<TextSearch>> searches=new LinkedHashMap<>();
    final Set<Span> binaryCollations=new LinkedHashSet<>();
    final List<NumericDisplay> numericLocales=new ArrayList<>();
    final Map<Span,TextValue> decimalReplacements=new LinkedHashMap<>();
    final Map<Span,SequenceValue> sequenceCalls=new LinkedHashMap<>();
    final Set<Scalar> groupReferences=new LinkedHashSet<>();
    boolean aggregateContext=true;
    boolean windowContext=true;
    Map<Integer,List<Scalar>> pendingWindowKeys;
    private final List<AggregateCheck> pendingAggregates=new ArrayList<>();

    private static final class AggregateCheck {
        final AggregateValue aggregate;
        final int at;
        final long initial;
        final boolean window;
        AggregateCheck(AggregateValue aggregate,int at,long initial,boolean window) {
            this.aggregate=aggregate;
            this.at=at;
            this.initial=initial;
            this.window=window;
        }
    }

    final Map<AggregateValue,Long> contributorLimits=new IdentityHashMap<>();

    // Projection is visited before FROM/WHERE. Defer only checks which depend on contributor count.
    void finishAggregateChecks(Condition condition,GroupingContract grouping,GroupingContract.Domains groupDomains,
                               RowBounds.Constants rows,long bound,
                               QueryContract graph,List<QueryContract.Column> fields,
                               Condition.Contributors contributors) throws SqlProblem {
        if (aggregates.isEmpty() && pendingAggregates.isEmpty() && stringAggregates.isEmpty() && windows.isEmpty()) return;
        boolean empty=RowBounds.rejects(condition) || rows!=null && rows.isEmpty();
        // Before grouping, the input cardinality bounds the number of groups.
        // A bound per group applies only to ordinary aggregates within that group.
        long inputBound=bound;
        boolean singleton=!empty && bound==1;
        boolean onePerGroup=singleton;
        Set<Scalar> common=Collections.emptySet();
        if (!empty && !singleton && grouping!=null && !grouping.sets.isEmpty()) {
            common=new HashSet<>(grouping.sets.get(0));
            for (List<Scalar> set:grouping.sets) common.retainAll(set);
            // A key fixed by every grouping set also fixes its part of a composite IN domain.
            if (!common.isEmpty()) {
                long perGroup=relations.contributorBound(condition,graph,common);
                if (perGroup!=RowBounds.UNKNOWN) bound=bound==RowBounds.UNKNOWN?perGroup:Math.min(bound,perGroup);
                onePerGroup=bound==1 || relations.uniqueInputs(common,condition);
            }
        }
        Map<TypedValue,TypedValue> refined=windows.isEmpty() && stringAggregates.isEmpty()?
                Collections.emptyMap():new IdentityHashMap<>();
        if (!stringAggregates.isEmpty()) {
            long upper=empty?0:onePerGroup?1:bound;
            if (rows!=null) upper=upper==RowBounds.UNKNOWN?rows.size():Math.min(upper,rows.size());
            boolean guaranteedGroup=grouping!=null && !grouping.sets.isEmpty() &&
                    grouping.sets.stream().noneMatch(List::isEmpty);
            for (StringAggregate aggregate:stringAggregates) {
                aggregate.check(relations,condition,common,upper,contributors.column(aggregate.input,null),guaranteedGroup);
                refined.put(aggregate,aggregate);
            }
        }
        // Intersect row and partition limits before applying the physical frame.
        // check.initial already describes the original frame, not the partition.
        Map<AggregateValue,Long> frameLimits=new IdentityHashMap<>();
        Condition.Contributors windowInputs=contributors.windowInputs(grouping!=null);
        boolean ordinaryGroups=grouping!=null && !grouping.extended && !grouping.keys.isEmpty();
        if (!windows.isEmpty() && (grouping==null || ordinaryGroups) && !empty) {
            Map<List<Scalar>,Long> partitions=condition==null?initialPartitions:new HashMap<>();
            long filtered=rows==null?inputBound:minimumBound(inputBound,rows.size());
            Map<List<Scalar>,Long> grouped=new HashMap<>();
            for (Map.Entry<Span,WindowValue> entry:windows.entrySet()) {
                WindowValue window=entry.getValue();
                long limit=filtered;
                if (!singleton && !window.partitions.isEmpty()) {
                    long maximum=partitions.computeIfAbsent(window.partitions,
                            keys->relations.contributorBound(condition,graph,keys));
                    limit=minimumBound(limit,maximum);
                }
                if (ordinaryGroups) {
                    long groups=grouped.computeIfAbsent(window.partitions,keys->
                            RowBounds.groupCardinality(grouping.keys,groupDomains,groupDomains.canonical(keys),filtered));
                    limit=minimumBound(limit,groups);
                }
                TypedValue surviving=window.aggregate==null?windowInputs.surviving(window.input):
                        windowInputs.input(window.aggregate);
                TypedValue fallback=windowInputs.surviving(window.fallback);
                long contributionLimit=RowBounds.UNKNOWN;
                if (window.aggregate!=null) {
                    // FILTER can cap the accumulator without changing the rows
                    // visible to the frame, row selectors or neighbouring windows.
                    contributionLimit=contributorLimit(window.aggregate,surviving,
                            window.frame.maximumRows(limit),graph,window.partitions);
                    frameLimits.put(window.aggregate,contributionLimit);
                }
                WindowValue current=window.restricted(limit,from,surviving,fallback,contributionLimit);
                if (current!=window) {
                    refined.put(window,current);
                    entry.setValue(current);
                }
            }
        }
        // A column snapshots its value domain before contributor and frame
        // limits are known. Refresh it once before publishing derived fields.
        if (!refined.isEmpty()) for (int i=0;i<fields.size();i++) {
            QueryContract.Column column=fields.get(i);
            TypedValue current=refined.get(column.value);
            if (current!=null) fields.set(i,new QueryContract.Column(current,column.label,column.labelSpan));
        }
        for (Map.Entry<Span,WindowValue> entry:windows.entrySet())
            entry.getValue().verifyRankCapacity(entry.getKey().start,grouping!=null && !ordinaryGroups,from,to);
        long perGroup=empty?0:onePerGroup?1:bound;
        if (rows!=null) perGroup=minimumBound(perGroup,rows.size());
        for (AggregateValue value:aggregates.values()) {
            contributorLimits.put(value,contributorLimit(value,contributors.input(value),perGroup,graph,common));
        }
        for (AggregateCheck check:pendingAggregates) {
            AggregateValue value=check.aggregate;
            long upper=minimumBound(check.initial,check.window?inputBound:bound);
            if (check.window && grouping!=null && !ordinaryGroups) throw new SqlProblem("WINDOW_GROUPING_CONTRACT_REQUIRED",check.at);
            if (empty || RowBounds.rejects(value.filter)) upper=0;
            else if (check.window) upper=minimumBound(upper,frameLimits.getOrDefault(value,RowBounds.UNKNOWN));
            else upper=minimumBound(upper,contributorLimits.getOrDefault(value,perGroup));
            // The narrowed input must be in scope before the accumulator
            // runs. A window over grouped rows sees a different population.
            TypedValue input=(check.window?windowInputs:contributors).input(value);
            AggregateValue.checkExact(value.operation,input,value.distinct,value.type(),upper,from,to,check.at);
        }
        pendingAggregates.clear();
    }
    private long contributorLimit(AggregateValue value,TypedValue input,long rows,QueryContract graph,
                                  Collection<Scalar> fixed) {
        if (rows==0 || RowBounds.rejects(value.filter) ||
                input!=null && input.nullability()==TypedValue.Nullability.NULL_ONLY) return 0;
        if (value.filter!=null && rows!=1)
            rows=minimumBound(rows,relations.contributorBound(value.filter,graph,fixed));
        return value.boundedRows(rows);
    }

    private static long minimumBound(long first,long second) {
        if (first==RowBounds.UNKNOWN) return second;
        return second==RowBounds.UNKNOWN?first:Math.min(first,second);
    }

    private final Map<List<Scalar>,Long> initialPartitions=new HashMap<>();

    long partitionLimit(List<Scalar> keys) {
        if (keys.isEmpty()) return relations.inputRows;
        return initialPartitions.computeIfAbsent(keys,k->relations.contributorBound(null,queries.contract,k));
    }

    private boolean aggregateArgument,windowArgument;
    boolean nestedQuery;
    Set<String> clauseAliases=Collections.emptySet();
    enum Operation { ABSOLUTE, FIRST_NON_NULL }

    List<QueryContract.Node.Evaluation> evaluations=Collections.emptyList();
    private int recordedCalls;

    void finishEvaluations(QueryContract.Node.Site site,int owner,int at) {
        if (queries.contract.hasParameters())
            queries.contract.consumer(site,owner,at,cursor.previousEnd());
        int count=clocks.size()+sequenceCalls.size()+mappedFunctions.size()+extremes.size()+nullGuards.size()+fallbackEvaluations.size();
        if (count==recordedCalls) return;
        if (evaluations.isEmpty()) evaluations=new ArrayList<>();
        evaluations.add(new QueryContract.Node.Evaluation(this,site,owner,at));
        recordedCalls=count;
    }

    final SqlCursor cursor;
    private final SchemaCatalog schema;
    private final Dialect from,to;
    final RelationScope relations;
    final ValueFlow flow;
    private RowBounds.NumericInputs numericInputs;
    private boolean inputsChecked;
    private final QueryReader queries;

    void reserveOutputs(int count,int at) throws SqlProblem {
        queries.reserveOutputs(count,at);
    }
    private final Map<String,QueryReader.Cte> ctes;
    private final int queryDepth;
    private Set<String> assignmentReads;
    boolean joinedAssignment,readsJoinedSource;
    String matchQualifierIssue;
    String requiredQualifierIssue() {
        return joinedAssignment && assignmentReads!=null?"DML_UPDATE_MATCH_ASSIGNMENT_REQUIRED":matchQualifierIssue;
    }

    ExpressionReader(QueryReader queries,RelationScope relations,Map<String,QueryReader.Cte> ctes,int queryDepth) {
        this.queries=queries; this.ctes=ctes; this.queryDepth=queryDepth;
        this.cursor=queries.cursor; this.schema=queries.schema; this.relations=relations;
        from=cursor.syntax.dialect; to=queries.target;
        flow=new ValueFlow(cursor.syntax,to,relations,schema);
    }

    private RowBounds.NumericInputs numericInputs() {
        if (!inputsChecked) {
            numericInputs=RowBounds.NumericInputs.of(relations,queries.contract);
            inputsChecked=true;
        }
        return numericInputs;
    }

    RowBounds.Constants joinedRows() {
        RowBounds.Constants cached=numericInputs==null?null:numericInputs.exactJoin(relations);
        return cached!=null?cached:RowBounds.Constants.join(relations,queries.contract,false);
    }

    void replaceDerivedReferenceNames(Span range) throws SqlProblem { queries.replaceReferenceNames(range); }

    TypedValue resultValue(Expression expr) throws SqlProblem {
        if (expr==null) throw cursor.problem("AST_EXPRESSION_INCOMPLETE");
        try { return outputValue(expr); }
        catch (SqlProblem issue) { throw flow.explain(expr,issue); }
    }

    TypedValue outputValue(Expression expr) throws SqlProblem {
        if (expr instanceof ParenthesedSelect) return scalarQuery((ParenthesedSelect)expr,true);
        if (!(expr instanceof Column) || ClockValue.recognizes(expr,from)) return projection(expr);
        Column column=(Column)expr;
        NullFallback merged=relations.mergedColumn(column,this);
        if (merged!=null) return merged;
        int at=cursor.position();
        Scalar value=relations.column(column,this,at);
        requireOutputColumn(value,at);
        return value;
    }

    void requireOutputColumn(Scalar value,int at) throws SqlProblem {
        if (value==null || value.type==null) throw new SqlProblem("COLUMN_TYPE_OR_ORIGIN_REQUIRED",at);
        if (value.type==SqlType.UNRESOLVED_COLUMN) {
            recordColumn(value);
            return;
        }
        if (value.type.binaryCapacity()) {
            if (value.field==null || !value.field.plain || value.nullability()==TypedValue.Nullability.UNKNOWN ||
                    from!=to && (from==Dialect.ORACLE || to==Dialect.ORACLE))
                throw new SqlProblem("BINARY_COLUMN_DOMAIN_REQUIRED",at);
            recordColumn(value);
            return;
        }
        if (value.type.decodedBinary() || value.provenCastResult()) {
            recordColumn(value);
            return;
        }
        if (value.type.temporal()) {
            if (!value.provenCivilInput()) throw new SqlProblem("COLUMN_CIVIL_DOMAIN_REQUIRED",at);
            recordColumn(value);
            return;
        }
        if (value.type.family!=SqlType.Family.CHARACTER) {
            requireNumericColumn(value,at);
            return;
        }
        if (!value.type.verifiedVarchar() || cursor.syntax.profile.textWidth!=value.type.textWidth)
            throw new SqlProblem("COLUMN_CHARACTER_DOMAIN_REQUIRED",at);
        requireEmptySemantics(value,at);
        recordColumn(value);
    }

    private void requireEmptySemantics(TypedValue value,int at) throws SqlProblem {
        if (!value.excludesEmptyText() && value.nullability()!=TypedValue.Nullability.NULL_ONLY &&
                (from.has(Dialect.Feature.EMPTY_IS_NULL) || to.has(Dialect.Feature.EMPTY_IS_NULL)))
            throw new SqlProblem("CHARACTER_EMPTY_NULL_CONFLICT",at);
    }

    // Repeated prefix keys are already resolved in the grouping contract. Only the first list survives lowering.
    void consumeRollupReferences(Span tail) {
        if (!to.has(Dialect.Feature.ROLLUP_SUFFIX)) return;
        names.keySet().removeIf(s->s.start>=tail.start && s.end<=tail.end);
        mappedNames.removeIf(s->s.start>=tail.start && s.end<=tail.end);
        requiredOwners.keySet().removeIf(s->s.start>=tail.start && s.start<tail.end);
        implicitOwners.keySet().removeIf(s->s.start>=tail.start && s.start<tail.end);
    }

    Scalar orderedColumn(Column column,String issue) throws SqlProblem {
        TypedValue value=outputValue(column);
        if (!(value instanceof Scalar) || value.type()==null ||
                !value.type().knownNumericDomain(from) && !value.provenCivilInput() &&
                        !value.provenCastResult() && !value.portableBinaryOrder())
            throw cursor.problem(issue);
        return (Scalar)value;
    }

    private TypedValue projection(Expression expr) throws SqlProblem {
        cursor.enterProjection();
        try { return readProjection(expr); }
        finally { cursor.leaveProjection(); }
    }

    private TypedValue readProjection(Expression expr) throws SqlProblem {
        cursor.requireOperand(expr);
        if (expr instanceof CollateExpression) {
            int at=cursor.position();
            TextValue result=TextValue.alternatives(textChoices(expr),at);
            if (result.type()==null || !result.type().verifiedVarchar())
                throw new SqlProblem("TEXT_RETURN_WIDTH_CONTRACT_REQUIRED",at);
            return result;
        }
        if (expr instanceof Column) {
            NullFallback merged=relations.mergedColumn((Column)expr,this);
            if (merged!=null) return merged;
        }
        if (!(expr instanceof CastExpression) && ClockValue.recognizes(expr,from)) {
            if (to!=Dialect.POSTGRESQL && !to.has(Dialect.Feature.UTC_TIMESTAMP)) {
                cursor.syntax.observe(SqlPlan.Feature.CLOCK);
                throw cursor.problem("CLOCK_RETURN_TYPE_REQUIRED");
            }
            return clock(expr);
        }
        if (expr instanceof AnalyticExpression) {
            if (((AnalyticExpression)expr).getType()!=AnalyticType.FILTER_ONLY && !windowContext) throw cursor.problem("WINDOW_SCOPE_REQUIRED");
            return analytic((AnalyticExpression)expr,null);
        }
        if (expr instanceof ParenthesedSelect) return scalarQuery((ParenthesedSelect)expr,false);
        if (expr instanceof Function) {
            Function call=(Function)expr;
            List<MetadataInput.Routine> mapping=schema.approvedCandidates(call.getMultipartName(),from,cursor.position());
            if (mapping!=null) return mappedFunction(call,mapping);
            if (rangeFunction(call)) {
                int at=cursor.position();
                ArithmeticValue.Node tree=arithmeticExpression(call,1);
                return arithmeticResult(tree,tree.capacity,at);
            }
            if (BinaryValue.recognizes(call,from)) {
                BinaryValue value=BinaryValue.read(call,this,schema);
                binaries.add(value);
                return value;
            }
            if (DateInput.recognizes(call,from)) return dateInput(call);
            AggregateValue.Operation operation=FunctionContracts.aggregate(call,from);
            if (operation!=null) return aggregate(call,operation);
        }
        if (!(expr instanceof CastExpression)) return read(expr);
        CastExpression cast=(CastExpression)expr;
        SqlType projected=SqlType.declared(cast.getColDataType(),from);
        if (projected.binaryFloat()) return floatingCast(cast,projected);
        if (projected.family==SqlType.Family.LOGICAL) return logicalCast(cast,projected);
        if (StringAggregate.recognizes(cast.getLeftExpression(),from)) {
            if (!aggregateContext || aggregateArgument || windowArgument) throw cursor.problem("AGGREGATE_SCOPE_REQUIRED");
            aggregateArgument=true;
            try {
                StringAggregate value=StringAggregate.read(cast,this,schema,to);
                stringAggregates.add(value);
                return value;
            } finally { aggregateArgument=false; }
        }
        if (cast.getLeftExpression() instanceof AnalyticExpression &&
                ((AnalyticExpression)cast.getLeftExpression()).getType()==AnalyticType.FILTER_ONLY)
            return analytic((AnalyticExpression)cast.getLeftExpression(),cast);
        if (cast.getLeftExpression() instanceof AnalyticExpression) {
            if (!windowContext) throw cursor.problem("WINDOW_SCOPE_REQUIRED");
            cursor.openCast(cast);
            TypedValue window=analytic((AnalyticExpression)cast.getLeftExpression(),cast);
            cursor.castAs();
            Token type=cursor.take();
            if (window.type().verifiedVarchar()) {
                if (!SqlType.variableCharacterCast(from,type.span.in(cursor.syntax.sql)) ||
                        consumeCharacterWidth(cast)!=window.type().length)
                    throw cursor.problem("WINDOW_RESULT_TYPE_REQUIRED");
            } else if (temporalBranchType(cast,type.span)==null) {
                if (!from.decimalCast(type.span.in(cursor.syntax.sql))) throw cursor.problem("WINDOW_RESULT_TYPE_REQUIRED");
                consumeDecimalDomain(window.type());
            }
            casts.put(type.span,window.type());
            return window;
        }
        Expression operand=cast.getLeftExpression();
        if (operand instanceof CaseExpression) return caseValue(cast,(CaseExpression)operand);
        if (numericChoice(operand)) return numericChoiceValue((Function)operand,cast);
        if (operand instanceof Function && FunctionContracts.firstNonNull((Function)operand,from))
            return nullFallback(cast,(Function)operand);
        if (projected.temporal()) {
            if (operand instanceof JdbcParameter) {
                cursor.openCast(cast);
                int ordinal=cursor.bindOrdinal((JdbcParameter)operand);
                int at=cursor.expect("?").span.start;
                cursor.bindCount++;
                cursor.castAs();
                SqlType output=SqlType.declared(cast.getColDataType(),from);
                if (!TemporalValue.targetType(output,from,at).equals(output.nativeName))
                    throw new SqlProblem("BIND_CIVIL_RANGE_REQUIRED",at);
                Span type=cursor.expect(output.nativeName).span;
                TemporalValue.Bound bound=new TemporalValue.Bound(ordinal,cursor.syntax.bindings.get(ordinal-1),output,at);
                TemporalValue.consumePrecision(cursor,output);
                casts.put(type,output);
                return bound;
            }
            if (operand instanceof Function) {
                AggregateValue.Operation op=FunctionContracts.aggregate((Function)operand,from);
                if (op==AggregateValue.Operation.MIN || op==AggregateValue.Operation.MAX)
                    return aggregate((Function)operand,op,cast);
            }
            if (operand instanceof Function && TemporalTruncation.recognizes((Function)operand,from)) {
                TemporalTruncation result=TemporalTruncation.read(cast,(Function)operand,this,schema);
                truncations.add(result);
                return result;
            }
            if (ClockValue.recognizes(operand,from)) {
                return clock(cast);
            }
            if (DateInput.recognizes(operand,from)) {
                SqlType output=SqlType.declared(cast.getColDataType(),from);
                if (output.family!=SqlType.Family.DATE || cast.getColDataType().getArgumentsStringList()!=null &&
                        !cast.getColDataType().getArgumentsStringList().isEmpty())
                    throw cursor.problem("DATE_PARSE_RETURN_TYPE_REQUIRED");
                cursor.openCast(cast);
                DateInput value=dateInput((Function)operand);
                cursor.castAs(); cursor.expect("DATE"); cursor.closeCast();
                return value;
            }
            if (operand instanceof Column || operand instanceof CastExpression || operand instanceof Function &&
                    schema.approvedCandidates(((Function)operand).getMultipartName(),from,cursor.position())!=null) {
                cursor.openCast(cast);
                TypedValue input=outputValue(operand);
                cursor.castAs();
                Span name=cursor.take().span;
                SqlType output=temporalBranchType(cast,name);
                TemporalValue.Cast result=new TemporalValue.Cast(input,output,name.start);
                casts.put(name,output);
                return result;
            }
            if (!TemporalShift.recognizes(cast.getLeftExpression(),from)) return TemporalValue.read(cast,this);
            TemporalShift shift=TemporalShift.read(cast,this,schema);
            temporalShifts.add(shift);
            return shift;
        }
        if (cast.getColDataType()!=null) {
            String name=cast.getColDataType().getDataType();
            if (SqlType.fixedCharacterCast(from,name)) return textCast(cast,1,true);
            if (SqlType.variableCharacterCast(from,name)) {
                if (branches!=null) return textCast(cast,1,false);
                int position=cursor.position();
                branches=new TextBranches(true);
                try {
                    return TextValue.alternatives(branches.finish(textCast(cast,1,false),position),position);
                } finally {
                    branches=null;
                }
            }
        }
        if (operand instanceof ExtractExpression) return calendarField(cast,operand);
        if (operand instanceof Function) {
            Function call=(Function)operand;
            if (FunctionContracts.simple(call,"GROUPING") || FunctionContracts.simple(call,"GROUPING_ID")) return groupingIndicator(cast,call);
            if (TemporalDifference.name(from)!=null && (FunctionContracts.simple(call,TemporalDifference.name(from)) ||
                    from==Dialect.SQLSERVER && FunctionContracts.simple(call,"DATEDIFF_BIG")))
                return difference(cast,call);
            if (from==Dialect.SQLSERVER && FunctionContracts.simple(call,"DATEPART")) return calendarField(cast,call);
            AggregateValue.Operation aggregate=FunctionContracts.aggregate(call,from);
            if (aggregate!=null) return aggregate(call,aggregate,cast);
            NumericRounding.Operation rounding=FunctionContracts.rounding(call,from);
            if (rounding!=null) return rounding(cast,call,rounding);
            if (FunctionContracts.power(call,from)) return power(cast,call);
            TextLength.Unit unit=TextLength.unit(call,from);
            if (unit!=null) return textLength(cast,call,unit);
            TextSearch.Form form=TextSearch.recognize(call,from);
            if (form!=null) return textSearch(cast,call,form);
        }
        operand=cursor.syntax.ungroup(operand,cursor.position());
        if (cast.getColDataType()!=null && (SqlType.declared(cast.getColDataType(),from).knownNumericDomain(from) ||
                IntegerType.resolve(from,cast.getColDataType().getDataType())!=null) && numericTextInput(operand))
            return numericText(cast);
        if (operand instanceof Division || operand instanceof IntegerDivision || operand instanceof Modulo || operand instanceof Function &&
                FunctionContracts.remainder((Function)operand,from)) return division(cast);
        if (bitOperator(operand) || bitFunction(operand) || arithmeticOperator(operand)!=null || rangeFunction(operand)) {
            cursor.openCast(cast);
            ArithmeticValue.Node tree=arithmeticExpression(cast.getLeftExpression(),1);
            cursor.castAs();
            Token type=cursor.take();
            SqlType output=numericResult(cast,type.span,"ARITHMETIC_RESULT_DOMAIN_REQUIRED");
            casts.put(type.span,output);
            return arithmeticResult(tree,output,type.span.start);
        }
        return read(expr);
    }

    private boolean numericTextInput(Expression expression) throws SqlProblem {
        if (expression instanceof Column) {
            // Probe only for dispatch. The text reader consumes and records the
            // physical reference once, with its original scope and spelling.
            Scalar field=relations.argumentColumn(expression,cursor.position());
            if (field==null || field.type()==null || !field.type().verifiedVarchar()) return false;
            TextBounds bounds=field.textBounds();
            return field.knownText()!=null || field.nullability()==TypedValue.Nullability.NULL_ONLY ||
                    bounds!=null && !bounds.alternatives.isEmpty();
        }
        if (expression instanceof JdbcParameter) {
            BindContract bind=cursor.syntax.binding((JdbcParameter)expression);
            return bind!=null && (bind.jdbc==java.sql.JDBCType.VARCHAR || bind.jdbc==java.sql.JDBCType.NVARCHAR);
        }
        if (expression instanceof StringValue || expression instanceof TrimFunction || expression instanceof Concat) return true;
        if (expression instanceof CastExpression) {
            ColDataType type=((CastExpression)expression).getColDataType();
            return type!=null && (SqlType.variableCharacterCast(from,type.getDataType()) ||
                    SqlType.fixedCharacterCast(from,type.getDataType()));
        }
        if (!(expression instanceof Function)) return false;
        Function call=(Function)expression;
        if (!FunctionContracts.validName(call.getMultipartName())) return false;
        String name=FunctionContracts.nativeName(call.getMultipartName(),from);
        return (FunctionContracts.substring(from,name) || TextTrim.directional(from,name)!=null ||
                Token.sameWord(name,FormattedTimestamp.functionName(from)) ||
                Token.sameWord(name,FunctionContracts.characterName(from,TextValue.Op.LPAD)) ||
                Token.sameWord(name,FunctionContracts.characterName(from,TextValue.Op.RPAD)) ||
                Token.sameWord(name,FunctionContracts.joinName(from,TextValue.Op.REPEAT)) ||
                Token.sameWord(name,FunctionContracts.numericDisplayName(from)) ||
                Token.sameWord(name,FunctionContracts.joinName(from,TextValue.Op.CONCATENATE)) ||
                Token.sameWord(name,FunctionContracts.replaceName(from)) || Token.sameWord(name,NumericDisplay.swapFunction(from)) ||
                Token.sameWord(name,FunctionContracts.joinName(from,TextValue.Op.CONCAT_WS)));
    }

    // Keep finite alternatives local to consumers that verify every outcome.
    private TextBranches branches;

    private static final class TextBranches {
        private final Map<TextValue,List<TextValue>> pending=new IdentityHashMap<>();
        private int remaining=1024;
        private final boolean allowCapacity;

        TextBranches() { this(false); }
        TextBranches(boolean allowCapacity) { this.allowCapacity=allowCapacity; }

        boolean needsCapacity(List<TextValue> inputs) {
            if (!allowCapacity) return false;
            int product=1;
            for (TextValue input:inputs) {
                List<TextValue> alternatives=pending.get(input);
                if (alternatives==null) continue;
                product*=alternatives.size();
                if (product>64 || product>remaining) return true;
            }
            return false;
        }

        TextValue start(BindContract contract,int ordinal,int at) throws SqlProblem {
            List<TextValue> values=new ArrayList<>();
            for (String literal:contract.textAlternatives("BIND_CHARACTER_DOMAIN_REQUIRED",at))
                values.add(TextValue.bound(BindContract.varchar(literal),ordinal));
            return register(values,at);
        }

        TextValue register(List<TextValue> values,int at) throws SqlProblem {
            remaining-=values.size();
            if (remaining<0 || values.isEmpty()) throw new SqlProblem("TEXT_BRANCH_LIMIT",at);
            if (values.size()>1) pending.put(values.get(0),values);
            return values.get(0);
        }

        List<List<TextValue>> combinations(List<TextValue> inputs,int at) throws SqlProblem {
            List<List<TextValue>> axes=new ArrayList<>(inputs.size());
            int count=1;
            for (TextValue input:inputs) {
                List<TextValue> axis=pending.remove(input);
                if (axis==null) axis=Collections.singletonList(input);
                if (axis.isEmpty() || axis.size()>Math.min(64,remaining)/count)
                    throw new SqlProblem("TEXT_BRANCH_LIMIT",at);
                count*=axis.size();
                axes.add(axis);
            }
            // Preserve lexical operand order and enumerate only complete tuples.
            // Each consumer retains the tuple as lineage, so rows must not alias.
            List<List<TextValue>> rows=new ArrayList<>(count);
            for (int ordinal=0;ordinal<count;ordinal++) {
                List<TextValue> row=new ArrayList<>(axes.size());
                int stride=count;
                for (List<TextValue> axis:axes) {
                    stride/=axis.size();
                    row.add(axis.get(ordinal/stride%axis.size()));
                }
                rows.add(row);
            }
            return rows;
        }

        List<TextValue> finish(TextValue result,int at) throws SqlProblem {
            List<TextValue> values=pending.remove(result);
            if (!pending.isEmpty()) throw new SqlProblem("BIND_CHARACTER_DOMAIN_REQUIRED",at);
            return values==null?Collections.singletonList(result):Collections.unmodifiableList(values);
        }
    }

    private TextValue transformText(TextValue input,TextTransform operation) throws SqlProblem {
        List<TextValue> values=branches==null?null:branches.pending.remove(input);
        if (values==null) return operation.apply(input);
        // Branches may be owned by a parsed function contract. Its immutable
        // outcomes must remain available for independent verification.
        List<TextValue> transformed=new ArrayList<>(values.size());
        for (TextValue value:values) transformed.add(operation.apply(value));
        return branches.register(transformed,cursor.previousEnd());
    }

    private interface TextCombination {
        TextValue apply(List<TextValue> values) throws SqlProblem;
    }

    // Only data operands may lose their exact alternatives. Search patterns,
    // format masks and replacement text must still be checked for every value.
    private List<TextValue> boundedOperands(List<TextValue> operands,int dataCount,int at) throws SqlProblem {
        if (branches.needsCapacity(operands)) {
            // Collapse each finite typed operand independently, retaining its
            // lineage and nullable lengths instead of multiplying unrelated rows.
            List<TextValue> bounded=new ArrayList<>(operands);
            for (int i=0;i<dataCount;i++) {
                TextValue input=bounded.get(i);
                List<TextValue> variants=branches.pending.get(input);
                if (variants==null) continue;
                if (input.op!=TextValue.Op.BIND) {
                    SqlType domain=input.type();
                    if (domain==null || !domain.verifiedVarchar() || variants.stream().anyMatch(v->
                            !domain.sameCharacterDomain(v.type()) || v.nullability()==TypedValue.Nullability.UNKNOWN)) continue;
                    if (!TypedValue.nonemptyAlternatives(variants) &&
                            (from.has(Dialect.Feature.EMPTY_IS_NULL) || to.has(Dialect.Feature.EMPTY_IS_NULL))) continue;
                    bounded.set(i,TextValue.alternatives(variants,at));
                    branches.pending.remove(input);
                    continue;
                }
                int ordinal=input.bindingOrdinal();
                if (ordinal<1 || ordinal>cursor.syntax.bindings.size()) throw new SqlProblem("BIND_CHARACTER_DOMAIN_REQUIRED",at);
                BindContract evidence=cursor.syntax.bindings.get(ordinal-1).characterCapacity();
                if (evidence==null) continue;
                if (evidence.mayBeEmpty) cursor.syntax.emptyInputIsNull(to,true,at);
                SqlType capacity=evidence.characterBound(cursor.syntax.profile.textWidth);
                if (capacity==null) continue;
                branches.pending.remove(input);
                bounded.set(i,TextValue.boundedBind(evidence,ordinal,capacity));
            }
            return bounded;
        }
        return operands;
    }

    private TextValue combineText(List<TextValue> operands,int dataCount,int at,TextCombination operation) throws SqlProblem {
        if (branches==null || operands.stream().noneMatch(branches.pending::containsKey))
            return operation.apply(operands);
        List<TextValue> results=new ArrayList<>();
        for (List<TextValue> row:branches.combinations(boundedOperands(operands,dataCount,at),at))
            results.add(operation.apply(row));
        return branches.register(results,at);
    }

    private interface IndexedText<T> {
        TextValue apply(List<TextValue> row,T value) throws SqlProblem;
    }

    private static final class SliceBounds {
        final int start,length;
        SliceBounds(int start,int length) { this.start=start; this.length=length; }
    }

    // One physical invocation owns every reachable tuple. Check the complete
    // product before allocating results, including the integer argument.
    private <T> TextValue indexedText(List<TextValue> operands,List<T> values,int at,IndexedText<T> operation)
            throws SqlProblem {
        if (values.size()==1) return combineText(operands,operands.size(),at,row->operation.apply(row,values.get(0)));
        if (branches==null || values.isEmpty()) throw new SqlProblem("TEXT_BRANCH_LIMIT",at);
        List<List<TextValue>> rows=branches.combinations(operands,at);
        if (rows.size()>Math.min(64,branches.remaining)/values.size()) throw new SqlProblem("TEXT_BRANCH_LIMIT",at);
        List<TextValue> results=new ArrayList<>(rows.size()*values.size());
        for (List<TextValue> row:rows) for (T value:values) results.add(operation.apply(row,value));
        return branches.register(results,at);
    }

    private interface TextTransform {
        TextValue apply(TextValue input) throws SqlProblem;
    }

    List<TextValue> textChoices(Expression expression) throws SqlProblem {
        return textChoices(expression,false);
    }

    private List<TextValue> textChoices(Expression expression,boolean lengthOnly) throws SqlProblem {
        int position=cursor.position();
        TextBranches outer=branches;
        branches=new TextBranches(lengthOnly);
        try {
            return branches.finish(text(expression,1,lengthOnly),position);
        } finally {
            branches=outer;
        }
    }

    private TypedValue numericText(CastExpression cast) throws SqlProblem {
        cursor.openCast(cast);
        int position=cursor.position();
        List<TextValue> input=textChoices(cast.getLeftExpression());
        cursor.castAs();
        Span name=cursor.take().span;
        SqlType output=numericResult(cast,name,"NUMERIC_TEXT_RETURN_TYPE_REQUIRED");
        casts.put(name,output);
        List<NumericParse> outcomes=new ArrayList<>(input.size());
        for (TextValue text:input) outcomes.add(new NumericParse(text,output,cursor.syntax.profile,position));
        return outcomes.size()==1?outcomes.get(0):new NumericChoices<>(outcomes,position);
    }

    private TypedValue groupingIndicator(CastExpression cast,Function call) throws SqlProblem {
        if (!aggregateContext || aggregateArgument || windowArgument) throw cursor.problem("GROUPING_ARGUMENT_REQUIRED");
        List<Expression> arguments=FunctionContracts.arguments(call,1,31,cursor.position(),"GROUPING_ARGUMENT_REQUIRED");
        cursor.syntax.observe(SqlPlan.Feature.GROUPING_INDICATOR);
        String function=GroupingContract.Indicator.spelling(cursor.syntax.profile,arguments.size(),cursor.position());
        if (!FunctionContracts.simple(call,function)) throw cursor.problem("GROUPING_FUNCTION_PROFILE_REQUIRED");
        cursor.openCast(cast);
        Span slot=cursor.expect(function).span;
        cursor.expect("(");
        List<Scalar> keys=new ArrayList<>();
        for (Expression argument:arguments) {
            if (!(argument instanceof Column)) throw cursor.problem("GROUPING_ARGUMENT_REQUIRED");
            if (!keys.isEmpty()) cursor.expect(",");
            keys.add(orderedColumn((Column)argument,"GROUPING_ARGUMENT_REQUIRED"));
        }
        cursor.expect(")");
        cursor.castAs();
        Span name=cursor.take().span;
        SqlType output=numericResult(cast,name,"GROUPING_RESULT_DOMAIN_REQUIRED");
        casts.put(name,output);
        GroupingContract.Indicator indicator=new GroupingContract.Indicator(keys,output,name.start);
        indicators.put(slot,indicator);
        return indicator;
    }

    private SqlType numericResult(CastExpression cast,Span span,String issue) throws SqlProblem {
        String name=span.in(cursor.syntax.sql);
        IntegerType signed=IntegerType.resolve(from,name);
        if (signed!=null) {
            cursor.closeCast();
            return SqlType.signed(signed);
        }
        SqlType declared=SqlType.declared(cast.getColDataType(),from);
        if (!from.decimalCast(name) || !declared.knownNumericDomain(from)) throw new SqlProblem(issue,span.start);
        consumeDecimalDomain(declared);
        return declared;
    }

    private SqlType temporalBranchType(CastExpression cast,Span span) throws SqlProblem {
        SqlType type=SqlType.declared(cast.getColDataType(),from);
        if (!type.temporal()) return null;
        if (type.zone!=SqlType.Zone.NONE || type.fractionDigits==null ||
                !Token.sameWord(TemporalValue.targetType(type,from,span.start),span.in(cursor.syntax.sql)))
            throw new SqlProblem("TIMESTAMP_RETURN_TYPE_REQUIRED",span.start);
        TemporalValue.consumePrecision(cursor,type);
        return type;
    }

    TypedValue routineInput(Expression input) throws SqlProblem {
        if (!(input instanceof CaseExpression)) return resultValue(input);
        cursor.enterProjection();
        try {
            cursor.requireOperand(input);
            return caseValue(null,(CaseExpression)input,true);
        } catch (SqlProblem issue) { throw flow.explain(input,issue); }
        finally { cursor.leaveProjection(); }
    }

    private CaseValue caseValue(CastExpression cast,CaseExpression choice) throws SqlProblem {
        return caseValue(cast,choice,false);
    }

    private CaseValue caseValue(CastExpression cast,CaseExpression choice,boolean routine) throws SqlProblem {
        if (cast!=null) cursor.openCast(cast);
        if (choice.getWhenClauses()==null || choice.getWhenClauses().isEmpty())
            throw cursor.problem("CASE_BRANCH_DOMAIN_REQUIRED");
        cursor.expect("CASE");
        Expression selector=choice.getSwitchExpression();
        int selectorStart=cursor.position();
        TypedValue selected=selector==null?null:comparisonValue(selector);
        if (selector!=null) argumentSince(selectorStart,QueryContract.ArgumentRole.CASE_SELECTOR);
        List<Condition> guards=new ArrayList<>();
        List<TypedValue> results=new ArrayList<>();
        for (int i=0;i<choice.getWhenClauses().size();i++) {
            WhenClause branch=cursor.branch(choice,i);
            cursor.expect("WHEN");
            int guardStart=cursor.position();
            if (selected==null) guards.add(predicate(branch.getWhenExpression()));
            else {
                List<TypedValue> pair=Arrays.asList(selected,comparisonValue(branch.getWhenExpression()));
                verifyComparable(pair,Arrays.asList(selector,branch.getWhenExpression()));
                guards.add(Condition.test(Condition.Op.EQ,pair.get(0),pair.get(1)));
            }
            queries.contract.arguments(guardStart,cursor.previousEnd(),QueryContract.ArgumentRole.CASE_WHEN,guards.size());
            cursor.expect("THEN");
            int resultStart=cursor.position();
            results.add(routine?routineInput(branch.getThenExpression()):outputValue(branch.getThenExpression()));
            queries.contract.arguments(resultStart,cursor.previousEnd(),QueryContract.ArgumentRole.CASE_THEN,results.size());
        }
        boolean implicit=choice.getElseExpression()==null;
        if (!implicit) {
            cursor.expect("ELSE");
            int otherwise=cursor.position();
            results.add(routine?routineInput(choice.getElseExpression()):outputValue(choice.getElseExpression()));
            argumentSince(otherwise,QueryContract.ArgumentRole.CASE_ELSE);
        }
        cursor.expect("END");
        if (cast==null) {
            // No outer cast fixes the CASE input of the receiving operation. Each branch,
            // even a statically unreachable one, participates in type selection.
            SqlType domain=null;
            for (TypedValue value:results) {
                if (Scalar.bareNull(value)) continue;
                SqlType input=value.type();
                if (input==null || domain!=null && !domain.sameDomain(input) ||
                        value instanceof Scalar && ((Scalar)value).rawBind)
                    throw cursor.problem("CASE_BRANCH_DOMAIN_REQUIRED");
                if (!input.knownNumericDomain(from)) {
                    if (!routine || input.temporal() && !value.canProjectCivil(input) ||
                            !input.temporal() && (!input.verifiedVarchar() || !input.admitsCharacterValue(value)) ||
                            value.nullability()==TypedValue.Nullability.UNKNOWN ||
                            domain!=null && !Objects.equals(domain.nativeName,input.nativeName))
                        throw cursor.problem("CASE_BRANCH_DOMAIN_REQUIRED");
                }
                domain=input;
            }
            if (domain==null) throw cursor.problem("CASE_BRANCH_DOMAIN_REQUIRED");
            if (implicit) results.add(Scalar.sqlNull(domain));
            return new CaseValue(guards,results,domain,selector!=null,implicit,numericInputs());
        }
        cursor.castAs();
        Token type=cursor.take();
        String spelling=type.span.in(cursor.syntax.sql);
        boolean character=SqlType.variableCharacterCast(from,spelling);
        SqlType output=temporalBranchType(cast,type.span);
        if (character) {
            output=SqlType.character(consumeCharacterWidth(cast),false,cursor.syntax.profile.textWidth);
            if (!output.verifiedVarchar()) throw cursor.problem("CASE_BRANCH_DOMAIN_REQUIRED");
        } else if (output==null) {
            output=numericResult(cast,type.span,"CASE_BRANCH_DOMAIN_REQUIRED");
        }
        SqlType branchType=SqlType.branchDomain(results,from,output);
        if (branchType==null) throw cursor.problem("CASE_BRANCH_DOMAIN_REQUIRED");
        int commonFraction=output.temporal()?TemporalValue.commonFraction(results,output,type.span.start,
                "CASE_BRANCH_DOMAIN_REQUIRED"):-1;
        if (implicit) results.add(Scalar.sqlNull(branchType));
        for (TypedValue value:results) {
            if (Scalar.bareNull(value)) continue;
            if (output.temporal()) {
                if (!value.canProjectCivil(output) || !TemporalValue.fitsFraction(value,commonFraction))
                    throw cursor.problem("CASE_BRANCH_DOMAIN_REQUIRED");
                continue;
            }
            if (character) {
                if (!output.admitsCharacterValue(value) ||
                        value.nullability()==TypedValue.Nullability.UNKNOWN)
                    throw cursor.problem("CASE_BRANCH_DOMAIN_REQUIRED");
                continue;
            }
            if (!output.admitsExact(value,from) ||
                    value instanceof Scalar && ((Scalar)value).rawBind)
                throw cursor.problem("CASE_BRANCH_DOMAIN_REQUIRED");
        }
        casts.put(type.span,output);
        CaseValue result=new CaseValue(guards,results,output,selector!=null,implicit,numericInputs());
        if (character) requireEmptySemantics(result,type.span.start);
        return result;
    }

    SequenceValue sequence(CastExpression cast,SequenceValue.Syntax syntax) throws SqlProblem {
        cursor.openCast(cast);
        cursor.syntax.observe(SqlPlan.Feature.SEQUENCE);
        SequenceValue.Reference reference=SequenceValue.read(cursor,syntax,cast.getLeftExpression());
        cursor.syntax.observe(reference.current?SqlPlan.Feature.SEQUENCE_CURRENT:SqlPlan.Feature.SEQUENCE_NEXT);
        cursor.castAs();
        Span type=cursor.take().span;
        SqlType output=SqlType.declared(cast.getColDataType(),from);
        if (!from.decimalCast(type.in(cursor.syntax.sql)) || !output.knownNumericDomain(from))
            throw new SqlProblem("SEQUENCE_RETURN_DOMAIN_REQUIRED",type.start);
        consumeDecimalDomain(output);
        casts.put(type,output);
        SequenceValue value=reference.resolve(schema,output);
        if (queries.mappings.changes(reference.identity,Collections.emptyList()))
            throw new SqlProblem("OBJECT_MAPPING_WRITE_REQUIRED",reference.range.start);
        sequenceCalls.put(value.range,value);
        return value;
    }

    private NullFallback nullFallback(CastExpression cast,Function call) throws SqlProblem {
        cursor.openCast(cast);
        Span name=functionName(call,cursor.position());
        List<Expression> arguments=FunctionContracts.arguments(call,2,FunctionContracts.simple(call,"COALESCE")?NullFallback.MAX_COALESCE_INPUTS:2,
                name.start,"NULL_CHOICE_SIGNATURE_REQUIRED");
        int arity=arguments.size();
        cursor.expect("(");
        List<TypedValue> inputs=new ArrayList<>(arity);
        List<SqlType> types=new ArrayList<>(arity);
        int[] positions=new int[arity];
        for (Expression argument:arguments) {
            if (!inputs.isEmpty()) cursor.expect(",");
            int begin=cursor.position();
            positions[inputs.size()]=begin;
            TypedValue input;
            try { input=outputValue(argument); }
            catch (SqlProblem failure) {
                throw failure.inArgument(failure.offset,"FALLBACK_INPUT",inputs.size()+1,"");
            }
            inputs.add(input); types.add(input.type());
            queries.contract.arguments(begin,cursor.previousEnd(),QueryContract.ArgumentRole.FALLBACK_INPUT,inputs.size());
        }
        cursor.expect(")");
        schema.requireBuiltin(call,from,types,name.start);
        cursor.castAs();
        Span type=cursor.take().span;
        String spelling=type.in(cursor.syntax.sql);
        SqlType output=temporalBranchType(cast,type);
        if (SqlType.variableCharacterCast(from,spelling)) {
            int length=consumeCharacterWidth(cast);
            output=SqlType.character(length,false,cursor.syntax.profile.textWidth);
        } else if (output==null) {
            output=numericResult(cast,type,"NULL_CHOICE_RETURN_DOMAIN_REQUIRED");
        }
        NullFallback fallback=new NullFallback(inputs,output,from,name.start,FunctionContracts.simple(call,"COALESCE"),numericInputs(),positions);
        if (output.verifiedVarchar()) requireEmptySemantics(fallback,name.start);
        casts.put(type,output);
        nullFallbacks.put(name,fallback);
        return fallback;
    }

    private TypedValue textSearch(CastExpression cast,Function call,TextSearch.Form form) throws SqlProblem {
        boolean position=form==TextSearch.Form.POSITION;
        List<? extends Expression> args=position?call.getNamedParameters():call.getParameters();
        if (args==null || args.size()!=2 && !(args.size()==3 && form.acceptsStart(from)) &&
                !(args.size()==4 && form.acceptsOccurrence(from)) ||
                call.isDistinct() || call.isAllColumns() || call.isEscaped() || call.isUnique() ||
                call.getAttribute()!=null || call.getOrderByElements()!=null)
            throw cursor.problem("TEXT_SEARCH_SIGNATURE_REQUIRED");
        cursor.openCast(cast);
        Span name=functionName(call,cursor.position());
        requireTextCallBoundary(name);
        int begin=cursor.position();
        List<TextValue> left=textChoices(SqlSyntax.astAt(args,0,Expression.class,cursor.position()));
        Span first=new Span(begin,cursor.previousEnd());
        Span separator=cursor.expect(position?"IN":",").span;
        begin=cursor.position();
        List<TextValue> right=textChoices(SqlSyntax.astAt(args,1,Expression.class,cursor.position()));
        Span second=new Span(begin,cursor.previousEnd());
        Span data=form.needleFirst?second:first,needle=form.needleFirst?first:second;
        queries.contract.arguments(data.start,data.end,QueryContract.ArgumentRole.SEARCH_DATA);
        queries.contract.arguments(needle.start,needle.end,QueryContract.ArgumentRole.SEARCH_NEEDLE);
        List<Integer> positions=Collections.singletonList(0);
        Span suffix=null,occurrence=null;
        List<SqlType> signature=new ArrayList<>(Arrays.asList(left.get(0).type(),right.get(0).type()));
        if (args.size()>=3) {
            int comma=cursor.expect(",").span.start;
            positions=textIntegers(SqlSyntax.astAt(args,2,Expression.class,cursor.position()),1,"TEXT_SEARCH_SIGNATURE_REQUIRED",QueryContract.ArgumentRole.SEARCH_POSITION,true);
            suffix=new Span(comma,cursor.previousEnd());
            signature.add(null);
        }
        if (args.size()==4) {
            int comma=cursor.expect(",").span.start;
            // Only a literal first occurrence may disappear. A bound 1
            // still owns a physical driver slot and cannot be elided.
            Expression ordinal=SqlSyntax.astAt(args,3,Expression.class,cursor.position());
            if (!(ordinal instanceof LongValue) || !BigInteger.ONE.equals(SqlSyntax.unsignedLiteral((LongValue)ordinal)))
                throw cursor.problem("TEXT_SEARCH_OCCURRENCE_REQUIRED");
            Token token=cursor.take();
            if (token.kind!=Token.Kind.NUMBER || !"1".equals(token.span.in(cursor.syntax.sql)))
                throw new SqlProblem("TEXT_SEARCH_SIGNATURE_REQUIRED",token.span.start);
            occurrence=new Span(comma,token.span.end);
            signature.add(null);
        }
        schema.requireBuiltin(call,from,signature,name.start);
        cursor.expect(")"); cursor.castAs();
        Span type=cursor.take().span;
        SqlType output=numericResult(cast,type,"TEXT_SEARCH_RETURN_TYPE_REQUIRED");
        casts.put(type,output);
        if ((long)left.size()*right.size()*positions.size()>64) throw new SqlProblem("TEXT_BRANCH_LIMIT",name.start);
        List<TextSearch> outcomes=new ArrayList<>();
        for (TextValue a:left) for (TextValue b:right) for (int positionValue:positions)
            outcomes.add(new TextSearch(form,name,separator,first,second,a,b,output,positionValue,suffix,occurrence));
        NumericChoices<TextSearch> search=new NumericChoices<>(outcomes,name.start);
        searches.put(name,search);
        return search;
    }

    private TypedValue textLength(CastExpression cast,Function call,TextLength.Unit unit) throws SqlProblem {
        if (call.getParameters()==null || call.getParameters().size()!=1)
            throw cursor.problem("TEXT_LENGTH_UNIT_SIGNATURE_REQUIRED");
        cursor.openCast(cast);
        Span name=functionName(call,cursor.position());
        requireTextCallBoundary(name);
        Expression argument=FunctionContracts.argument(call,0,cursor.position());
        List<? extends TypedValue> inputs;
        if (argument instanceof Column || argument instanceof ParenthesedSelect) {
            inputs=Collections.singletonList(outputValue(argument));
        } else if (argument instanceof JdbcParameter) {
            int ordinal=cursor.bindOrdinal((JdbcParameter)argument);
            BindContract contract=cursor.syntax.bindings.get(ordinal-1);
            SqlType capacity=contract.characterBound(cursor.syntax.profile.textWidth);
            inputs=capacity==null?textChoices(argument,true):
                    Collections.singletonList(TextValue.boundedBind(consumeTextBind(ordinal),ordinal,capacity));
        } else inputs=textChoices(argument,true);
        schema.requireBuiltin(call,from,Collections.singletonList(inputs.get(0).type()),name.start);
        cursor.expect(")"); cursor.castAs();
        Span type=cursor.take().span;
        SqlType output=SqlType.declared(cast.getColDataType(),from);
        if (!from.decimalCast(type.in(cursor.syntax.sql)) || !output.knownNumericDomain(from))
            throw new SqlProblem("TEXT_LENGTH_UNIT_RESULT_TYPE_REQUIRED",type.start);
        consumeDecimalDomain(output);
        casts.put(type,output);
        List<TextLength> outcomes=new ArrayList<>();
        for (TypedValue input:inputs) outcomes.add(new TextLength(input,unit,output,name,cursor.syntax.profile));
        NumericChoices<TextLength> length=new NumericChoices<>(outcomes,name.start);
        textLengths.put(name,length);
        return length;
    }

    private DateInput dateInput(Function call) throws SqlProblem {
        DateInput parsed=DateInput.read(call,this,schema);
        dateInputs.add(parsed);
        return parsed;
    }

    void argumentSince(int start,QueryContract.ArgumentRole role) throws SqlProblem {
        queries.contract.arguments(start,cursor.previousEnd(),role);
    }

    private TemporalDifference difference(CastExpression outer,Function call) throws SqlProblem {
        if (call.getParameters()==null || call.getParameters().size()!=3 ||
                !(FunctionContracts.argument(call,0,cursor.position()) instanceof Column))
            throw cursor.problem("TEMPORAL_DIFFERENCE_FORM_REQUIRED");
        Column unit=(Column)FunctionContracts.argument(call,0,cursor.position());
        if (unit.getColumnName()==null || unit.getTable()!=null && unit.getTable().getName()!=null)
            throw cursor.problem("TEMPORAL_DIFFERENCE_FORM_REQUIRED");
        cursor.openCast(outer);
        boolean wide=from==Dialect.SQLSERVER && FunctionContracts.simple(call,"DATEDIFF_BIG");
        Span name=cursor.expect(wide?"DATEDIFF_BIG":TemporalDifference.name(from)).span;
        requireTextCallBoundary(name);
        Span field=cursor.expect(unit.getColumnName()).span;
        TemporalDifference.Unit part=TemporalDifference.Unit.read(unit.getColumnName(),from,field.start);
        cursor.expect(",");
        int first=cursor.position();
        TypedValue start=outputValue(FunctionContracts.argument(call,1,cursor.position()));
        argumentSince(first,QueryContract.ArgumentRole.DIFFERENCE_START);
        cursor.expect(",");
        int last=cursor.position();
        TypedValue end=outputValue(FunctionContracts.argument(call,2,cursor.position()));
        argumentSince(last,QueryContract.ArgumentRole.DIFFERENCE_END);
        schema.requireBuiltin(call,from,Arrays.asList(null,start.type(),end.type()),name.start);
        cursor.expect(")"); cursor.castAs();
        Span type=cursor.take().span;
        SqlType output=SqlType.declared(outer.getColDataType(),from);
        if (!from.decimalCast(type.in(cursor.syntax.sql)) || !output.knownNumericDomain(from))
            throw new SqlProblem("TEMPORAL_DIFFERENCE_RETURN_TYPE_REQUIRED",type.start);
        consumeDecimalDomain(output);
        casts.put(type,output);
        TemporalDifference result=new TemporalDifference(start,end,output,part,name,field,from,wide);
        differences.add(result);
        return result;
    }

    private CalendarField calendarField(CastExpression outer,Expression expression) throws SqlProblem {
        boolean datepart=expression instanceof Function;
        if (datepart!=(from==Dialect.SQLSERVER)) throw cursor.problem("TEMPORAL_FIELD_FORM_REQUIRED");
        Expression argument;
        String field;
        if (datepart) {
            Function function=(Function)expression;
            if (function.getParameters()==null || function.getParameters().size()!=2 ||
                    !(FunctionContracts.argument(function,0,cursor.position()) instanceof net.sf.jsqlparser.schema.Column))
                throw cursor.problem("TEMPORAL_FIELD_FORM_REQUIRED");
            net.sf.jsqlparser.schema.Column name=(net.sf.jsqlparser.schema.Column)FunctionContracts.argument(function,0,cursor.position());
            if (name.getTable()!=null && name.getTable().getName()!=null) throw cursor.problem("TEMPORAL_FIELD_FORM_REQUIRED");
            field=name.getColumnName(); argument=FunctionContracts.argument(function,1,cursor.position());
        } else {
            ExtractExpression extract=(ExtractExpression)expression;
            field=extract.getName(); argument=extract.getExpression();
        }
        if (!(argument instanceof CastExpression || argument instanceof Column || argument instanceof ParenthesedSelect))
            throw cursor.problem("TEMPORAL_FIELD_INPUT_TYPE_REQUIRED");
        cursor.openCast(outer);
        Span function=cursor.expect(datepart?"DATEPART":"EXTRACT").span;
        requireTextCallBoundary(function);
        Span unit=cursor.expect(field==null?"":field).span;
        CalendarField.Part part=CalendarField.part(field,from,unit.start);
        Span separator=cursor.expect(datepart?",":"FROM").span;
        int origin=cursor.position();
        TypedValue input=outputValue(argument);
        argumentSince(origin,QueryContract.ArgumentRole.TEMPORAL_FIELD);
        if (datepart) {
            schema.requireBuiltin((Function)expression,from,Arrays.asList(null,input.type()),function.start);
        }
        cursor.expect(")"); cursor.castAs();
        Span type=cursor.take().span;
        SqlType output=SqlType.declared(outer.getColDataType(),from);
        if (!from.decimalCast(type.in(cursor.syntax.sql)) || !output.knownNumericDomain(from))
            throw new SqlProblem("TEMPORAL_FIELD_RETURN_TYPE_REQUIRED",type.start);
        consumeDecimalDomain(output);
        casts.put(type,output);
        if (from==Dialect.POSTGRESQL) cursor.syntax.observe(SqlPlan.Feature.PG_EXACT_EXTRACT);
        CalendarField result=new CalendarField(part,input,output,function,unit,separator,cursor.syntax.profile);
        calendarFields.add(result);
        return result;
    }

    private NumericPower power(CastExpression cast,Function call) throws SqlProblem {
        ExpressionList<?> args=call.getParameters();
        Expression power=args!=null && args.size()==2?FunctionContracts.argument(call,1,cursor.position()):null;
        if (!(power instanceof LongValue || power instanceof JdbcParameter ||
                power instanceof SignedExpression && ((SignedExpression)power).getExpression() instanceof LongValue))
            throw cursor.problem("POWER_EXPONENT_REQUIRED");
        cursor.openCast(cast);
        Span name=functionName(call,cursor.position());
        Token open=cursor.expect("(");
        if (!cursor.functionBoundary(name,open.span.start))
            throw new SqlProblem("POWER_FUNCTION_SESSION_REQUIRED",name.end);
        int dataStart=cursor.position();
        TypedValue base=numericOperand(FunctionContracts.argument(call,0,cursor.position()));
        argumentSince(dataStart,QueryContract.ArgumentRole.POWER_BASE);
        cursor.expect(",");
        int exponent,slot=0;
        if (power instanceof JdbcParameter) {
            int at=cursor.position();
            Scalar bound=read(power);
            exponent=integerArgument(bound,-38,38,at,"POWER_EXPONENT_REQUIRED",QueryContract.ArgumentRole.POWER_EXPONENT);
            slot=bound.bind;
        } else exponent=smallIntegerLiteral(power,"POWER_EXPONENT_REQUIRED");
        cursor.expect(")");
        schema.requireBuiltin(call,from,Arrays.asList(base.type(),SqlType.signed(IntegerType.INTEGER)),name.start);
        cursor.castAs();
        Span type=cursor.take().span;
        SqlType output=SqlType.declared(cast.getColDataType(),from);
        if (!from.decimalCast(type.in(cursor.syntax.sql)) || !output.knownNumericDomain(from))
            throw new SqlProblem("POWER_RESULT_DOMAIN_REQUIRED",type.start);
        consumeDecimalDomain(output);
        casts.put(type,output);
        NumericPower value=new NumericPower(base,exponent,slot,name,output,from,to);
        powers.add(value);
        return value;
    }

    private NumericRounding rounding(CastExpression cast,Function call,NumericRounding.Operation operation) throws SqlProblem {
        ExpressionList<?> args=call.getParameters();
        if (args==null || !operation.accepts(from,args.size())) throw cursor.problem("ROUNDING_SIGNATURE_REQUIRED");
        cursor.openCast(cast);
        Span function=functionName(call,cursor.position());
        Token open=cursor.expect("(");
        if (!cursor.functionBoundary(function,open.span.start))
            throw new SqlProblem("ROUNDING_FUNCTION_SESSION_REQUIRED",function.end);
        int dataStart=cursor.position();
        TypedValue input=numericOperand(FunctionContracts.argument(call,0,cursor.position()));
        argumentSince(dataStart,QueryContract.ArgumentRole.ROUNDING_INPUT);
        List<SqlType> signature=new ArrayList<>(args.size());
        signature.add(input.type());
        int scale=0,scaleSlot=0;
        Span scaleArgument=null;
        if (args.size()>=2) {
            int start=cursor.expect(",").span.start;
            Expression digits=FunctionContracts.argument(call,1,cursor.position());
            if (digits instanceof JdbcParameter) {
                int offset=cursor.position();
                Scalar value=read(digits);
                scale=integerArgument(value,-38,38,offset,"ROUNDING_BIND_SCALE_REQUIRED",QueryContract.ArgumentRole.ROUNDING_SCALE);
                scaleSlot=value.bind;
            } else scale=smallIntegerLiteral(digits,"ROUNDING_SCALE_REQUIRED");
            signature.add(SqlType.signed(IntegerType.INTEGER));
            scaleArgument=new Span(start,cursor.previousEnd());
        }
        Span third=null;
        if (args.size()==3) {
            Token comma=cursor.expect(",");
            // The mode is an integer switch, independent of the scale.
            // A bind cannot be removed without changing the JDBC contract.
            int start=cursor.position();
            Scalar mode=read(FunctionContracts.argument(call,2,cursor.position()));
            String raw=cursor.syntax.sql.substring(start,cursor.previousEnd());
            if (!raw.matches("[+-]?[0-9]{1,10}") || mode.value==null ||
                    mode.value.abs().compareTo(BigDecimal.valueOf(Integer.MAX_VALUE))>0)
                throw new SqlProblem("ROUNDING_SIGNATURE_REQUIRED",start);
            if (mode.value.signum()!=0) operation=NumericRounding.Operation.TRUNC;
            third=new Span(comma.span.start,cursor.previousEnd());
            signature.add(SqlType.signed(IntegerType.INTEGER));
        }
        schema.requireBuiltin(call,from,signature,function.start);
        int closing=cursor.expect(")").span.start;
        cursor.castAs();
        Span name=cursor.take().span;
        SqlType output=SqlType.declared(cast.getColDataType(),from);
        if (!from.decimalCast(name.in(cursor.syntax.sql)) || !output.knownNumericDomain(from))
            throw new SqlProblem("ROUNDING_RESULT_TYPE_REQUIRED",name.start);
        consumeDecimalDomain(output);
        casts.put(name,output);
        if (operation==NumericRounding.Operation.ROUND || operation==NumericRounding.Operation.TRUNC)
            cursor.syntax.observe(SqlPlan.Feature.EXACT_ROUND_TRUNC);
        NumericRounding value=new NumericRounding(operation,input,scale,output,function,third,closing,scaleArgument,cursor.syntax.profile,to,scaleSlot);
        roundings.add(value);
        return value;
    }

    private int smallIntegerLiteral(Expression expression,String issue) throws SqlProblem {
        int start=cursor.position();
        Scalar scale=read(expression);
        String raw=cursor.syntax.sql.substring(start,cursor.previousEnd());
        if (!raw.matches("[+-]?[0-9]{1,2}") || scale.value==null || scale.value.abs().compareTo(BigDecimal.valueOf(38))>0)
            throw new SqlProblem(issue,start);
        return scale.value.intValueExact();
    }

    private static boolean numericChoice(Expression argument) {
        if (!(argument instanceof Function)) return false;
        Function call=(Function)argument;
        return FunctionContracts.simple(call,"NULLIF") || FunctionContracts.simple(call,"GREATEST") ||
                FunctionContracts.simple(call,"LEAST");
    }

    private ArithmeticValue arithmeticResult(ArithmeticValue.Node tree,SqlType output,int at) throws SqlProblem {
        if (from.has(Dialect.Feature.BIGINT_ARITHMETIC) || to.has(Dialect.Feature.BIGINT_ARITHMETIC))
            tree.verifyUnsigned(at,cursor.syntax.profile.unsignedSubtraction());
        return new ArithmeticValue(tree,output,at);
    }

    private TypedValue numericOperand(Expression argument) throws SqlProblem {
        int at=cursor.position();
        Expression inner=argument instanceof Parenthesis?cursor.syntax.groupedOperand(argument,at).value:argument;
        // Only nested numeric consumers can use the operator's own domain.
        // A selected expression still needs its independent result contract.
        if (arithmeticOperator(inner)!=null) {
            cursor.enterProjection();
            try {
                ArithmeticValue.Node tree=arithmeticExpression(argument,1);
                return arithmeticResult(tree,tree.capacity,at);
            } finally { cursor.leaveProjection(); }
        }
        if (!numericChoice(argument)) return projection(argument);
        cursor.enterProjection();
        try {
            cursor.requireOperand(argument);
            return numericChoiceValue((Function)argument,null);
        } finally { cursor.leaveProjection(); }
    }

    // An uncast intermediate carries the homogeneous argument domain only
    // inside a numeric consumer. It cannot certify a projected JDBC type.
    private TypedValue numericChoiceValue(Function call,CastExpression cast) throws SqlProblem {
        if (cast!=null) cursor.openCast(cast);
        int at=cursor.position();
        boolean guard=FunctionContracts.simple(call,"NULLIF");
        DialectGrammar.Production production=guard?DialectGrammar.Production.NUMERIC_NULLIF:
                DialectGrammar.Production.NUMERIC_EXTREME;
        if (!production.accepts(cursor.syntax.profile))
            throw cursor.problem(guard?"NULL_CHOICE_TYPE_OR_EVALUATION_REQUIRED":"NULL_CHOICE_VERSION_REQUIRED");
        List<Expression> arguments=openNumericChoice(call,at,guard?2:64);
        List<TypedValue> args=new ArrayList<>();
        List<SqlType> domains=new ArrayList<>();
        for (Expression expr:arguments) {
            if (!args.isEmpty()) cursor.expect(",");
            int start=cursor.position(),ordinal=args.size()+1;
            QueryContract.ArgumentRole role=!guard?QueryContract.ArgumentRole.EXTREME_INPUT:
                    ordinal==1?QueryContract.ArgumentRole.NULLIF_INPUT:QueryContract.ArgumentRole.NULLIF_EXCLUDED;
            TypedValue argument;
            SqlType declared;
            if (expr instanceof NullValue) {
                // Only a literal NULL can inherit the proven numeric context.
                // The first argument governs overload selection on some servers.
                SqlType context=domains.isEmpty()?null:domains.get(0);
                if (cast==null || context==null || !context.knownNumericDomain(from))
                    throw new SqlProblem("NULL_CHOICE_TYPE_OR_EVALUATION_REQUIRED",start)
                            .inArgument(start,role.name(),ordinal,"");
                cursor.expect("NULL");
                argument=Scalar.sqlNull(context);
                declared=context;
            } else {
                argument=numericOperand(expr,role,ordinal);
                declared=argument==null?null:argument.type();
                if (guard && ordinal==2 && integerToken(expr,argument)) {
                    // NULLIF compares the sentinel but returns the first operand.
                    // Do not change overload resolution or promote a narrow first operand.
                    SqlType context=domains.get(0);
                    if (context!=null && context.family==SqlType.Family.EXACT_DECIMAL) {
                        BigDecimal sentinel=comparisonNumber(context,argument);
                        if (sentinel!=null) argument=Scalar.literal(sentinel,context);
                    }
                }
                if (argument==null || argument.type()==null)
                    throw new SqlProblem("NULL_CHOICE_TYPE_OR_EVALUATION_REQUIRED",start)
                            .inArgument(start,role.name(),ordinal,"");
            }
            queries.contract.arguments(start,cursor.previousEnd(),role,ordinal);
            args.add(argument);
            domains.add(declared);
        }
        cursor.expect(")");
        SqlType output=null;
        if (cast!=null) {
            cursor.castAs();
            Span domain=cursor.take().span;
            output=numericResult(cast,domain,"NULL_CHOICE_RETURN_DOMAIN_REQUIRED");
            casts.put(domain,output);
        }
        schema.requireBuiltin(call,from,domains,at);
        if (guard) {
            NumericNullIf value=new NumericNullIf(args.get(0),args.get(1),output,from,at,numericInputs());
            nullGuards.add(value);
            return value;
        }
        if (output==null) {
            output=domains.get(0);
            if (output==null || output.integer!=null || !output.knownNumericDomain(from))
                throw new SqlProblem("NULL_CHOICE_RETURN_DOMAIN_REQUIRED",at);
        }
        NumericExtreme value=new NumericExtreme(args,FunctionContracts.simple(call,"GREATEST"),output,from,at,numericInputs());
        extremes.add(value);
        return value;
    }

    private List<Expression> openNumericChoice(Function call,int at,int limit) throws SqlProblem {
        List<Expression> arguments=FunctionContracts.arguments(call,2,limit,at,"NULL_CHOICE_TYPE_OR_EVALUATION_REQUIRED");
        if (call.isDistinct() ||
                call.isUnique() || call.isAllColumns() || call.isEscaped() || call.isIgnoreNulls() || call.getKeep()!=null ||
                call.getAttribute()!=null || call.getOrderByElements()!=null || call.getNamedParameters()!=null ||
                schema.approvedCandidates(call.getMultipartName(),from,at)!=null)
            throw cursor.problem("NULL_CHOICE_TYPE_OR_EVALUATION_REQUIRED");
        requireTextCallBoundary(functionName(call,at));
        return arguments;
    }

    private TypedValue numericOperand(Expression argument,QueryContract.ArgumentRole role,int ordinal) throws SqlProblem {
        try { return numericOperand(argument); }
        catch (SqlProblem invalid) { throw invalid.inArgument(invalid.offset,role.name(),ordinal,""); }
    }

    private NumericDivision division(CastExpression cast) throws SqlProblem {
        cursor.openCast(cast);
        int start=cursor.position();
        SqlSyntax.GroupedOperand operand=cursor.syntax.groupedOperand(cast.getLeftExpression(),start);
        Expression expression=operand.value;
        int groups=operand.depth;
        for (int i=0;i<groups;i++) start=cursor.expect("(").span.start;
        cursor.requireOperand(expression);
        TypedValue left,right;
        Span separator,function=null;
        int leftAt,rightAt;
        boolean div=expression instanceof IntegerDivision;
        boolean remainder=!div && !(expression instanceof Division);
        if (div && !from.has(Dialect.Feature.DIV_OPERATOR)) throw cursor.problem("DIVISION_INTEGER_SEMANTICS_REQUIRED");
        if (expression instanceof Function) {
            Function call=(Function)expression;
            if (call.getParameters()==null || call.getParameters().size()!=2) throw cursor.problem("DIVISION_SIGNATURE_REQUIRED");
            function=functionName(call,cursor.position());
            Token open=cursor.expect("(");
            if (!cursor.functionBoundary(function,open.span.start))
                throw new SqlProblem("DIVISION_FUNCTION_SESSION_REQUIRED",function.end);
            leftAt=cursor.position();
            left=numericOperand(FunctionContracts.argument(call,0,cursor.position()),QueryContract.ArgumentRole.DIVIDEND,1);
            separator=cursor.expect(",").span;
            rightAt=cursor.position();
            right=numericOperand(FunctionContracts.argument(call,1,cursor.position()),QueryContract.ArgumentRole.DIVISOR,2);
            schema.requireBuiltin(call,from,Arrays.asList(left.type(),right.type()),function.start);
            cursor.expect(")");
        } else {
            BinaryExpression operation=(BinaryExpression)expression;
            if (remainder && from.has(Dialect.Feature.MOD_FUNCTION_ONLY)) throw cursor.problem("DIVISION_SIGNATURE_REQUIRED");
            leftAt=cursor.position();
            left=numericOperand(operation.getLeftExpression(),QueryContract.ArgumentRole.DIVIDEND,1);
            separator=cursor.expect(remainder?"%":div?"DIV":"/").span;
            rightAt=cursor.position();
            right=numericOperand(operation.getRightExpression(),QueryContract.ArgumentRole.DIVISOR,2);
        }
        int end=cursor.previousEnd();
        queries.contract.arguments(start,separator.start,QueryContract.ArgumentRole.DIVIDEND);
        queries.contract.arguments(separator.end,end,QueryContract.ArgumentRole.DIVISOR);
        for (int i=0;i<groups;i++) cursor.expect(")");
        cursor.castAs();
        Span name=cursor.take().span;
        String spelling=name.in(cursor.syntax.sql);
        if (div && (left.type()==null || right.type()==null || left.type().integer==null || right.type().integer==null) ||
                !div && !remainder && from.has(Dialect.Feature.DIV_OPERATOR) && left.type()!=null && left.type().integer!=null)
            throw new SqlProblem("DIVISION_INTEGER_SEMANTICS_REQUIRED",separator.start);
        IntegerType integer=IntegerType.resolve(from,spelling);
        SqlType output;
        if (integer!=null) {
            output=SqlType.signed(integer);
            cursor.closeCast();
        } else {
            output=SqlType.declared(cast.getColDataType(),from);
            if (!from.decimalCast(spelling) || !output.knownNumericDomain(from))
                throw new SqlProblem("DIVISION_RESULT_DOMAIN_REQUIRED",name.start);
            consumeDecimalDomain(output);
        }
        casts.put(name,output);
        NumericDivision value;
        try {
            value=new NumericDivision(remainder,left,right,output,function,separator,start,end,groups>0,from,to,numericInputs());
        } catch (SqlProblem problem) {
            if ("DIVISOR_NONZERO_REQUIRED".equals(problem.getMessage()) || "DIVISOR".equals(problem.subject))
                throw problem.atOffset(rightAt);
            if ("DIVIDEND".equals(problem.subject)) throw problem.atOffset(leftAt);
            throw problem;
        }
        divisions.add(value);
        return value;
    }

    TypedValue writeInput(Expression expression,SchemaCatalog.Field field) throws SqlProblem {
        Mutation.requireColumn(field,cursor.position());
        if (expression==null) throw cursor.problem("AST_EXPRESSION_INCOMPLETE");
        if (expression instanceof JdbcParameter && field.type.binaryCapacity()) {
            int at=cursor.position();
            int ordinal=cursor.bindOrdinal((JdbcParameter)expression);
            BindContract contract=cursor.syntax.bindings.get(ordinal-1);
            if (cursor.syntax.inferredBindings || contract==null) throw cursor.problem("BIND_BINARY_DOMAIN_REQUIRED");
            contract.requireBinaryAssignment(field.type,at);
            cursor.expect("?");
            cursor.bindCount++;
            return Scalar.assignmentBind(contract,ordinal,field.type);
        }
        if (expression instanceof JdbcParameter && field.type.knownNumericDomain(from)) {
            if (cursor.syntax.inferredBindings) throw cursor.problem("BIND_SQL_CAST_CONTEXT_REQUIRED");
            int ordinal=cursor.bindOrdinal((JdbcParameter)expression);
            BindContract evidence=cursor.syntax.bindings.get(ordinal-1);
            if (evidence==null || evidence.jdbc==null) throw cursor.problem("BIND_TYPE_AND_NULLABILITY_REQUIRED");
            if (!evidence.nullDecimal() && (evidence.domain==null || !evidence.domain.knownNumericDomain(from) ||
                    evidence.range==null && evidence.nullability!=TypedValue.Nullability.NULL_ONLY))
                throw cursor.problem("BIND_VALUE_DOMAIN_REQUIRED");
            cursor.expect("?");
            cursor.bindCount++;
            return Scalar.assignmentBind(evidence,ordinal,field.type);
        }
        if (field.type.temporal() && expression instanceof JdbcParameter) {
            int at=cursor.position();
            int ordinal=cursor.bindOrdinal((JdbcParameter)expression);
            BindContract contract=cursor.syntax.bindings.get(ordinal-1);
            cursor.expect("?");
            cursor.bindCount++;
            return new TemporalValue.Bound(ordinal,contract,field.type,at);
        }
        if (field.type.verifiedVarchar()) {
            if (field.type.textWidth!=cursor.syntax.profile.textWidth)
                throw cursor.problem("COLUMN_CHARACTER_DOMAIN_REQUIRED");
            if (expression instanceof StringValue) return textLiteral((StringValue)expression,true);
            if (expression instanceof JdbcParameter) {
                int at=cursor.position();
                int ordinal=cursor.bindOrdinal((JdbcParameter)expression);
                BindContract evidence=consumeTextBind(ordinal).characterCapacity();
                if (evidence==null) throw new SqlProblem("BIND_CHARACTER_DOMAIN_REQUIRED",at);
                if (evidence.mayBeEmpty) {
                    if (field.excludesEmptyText) throw new SqlProblem("DML_ASSIGNMENT_CHARACTER_DOMAIN_REQUIRED",at);
                    cursor.syntax.emptyInputIsNull(to,true,at);
                }
                // A zero-width non-null bind keeps the destination JDBC capacity,
                // its own measured length and its physical marker.
                SqlType capacity=evidence.nullability==TypedValue.Nullability.NULL_ONLY || evidence.onlyEmptyText()?
                        field.type:evidence.characterBound(field.type.textWidth);
                if (capacity==null) throw new SqlProblem("BIND_CHARACTER_DOMAIN_REQUIRED",at);
                return TextValue.boundedBind(evidence,ordinal,capacity);
            }
        }
        return resultValue(expression);
    }

    TypedValue assignment(Expression expression,Set<String> precedingColumns,SchemaCatalog.Field field) throws SqlProblem {
        int at=cursor.position(),queriesBefore=queries.contract.nodes.size();
        assignmentReads=new HashSet<>();
        try {
            TypedValue result=writeInput(expression,field);
            if (joinedAssignment) {
                if (queriesBefore!=queries.contract.nodes.size()) throw new SqlProblem("DML_UPDATE_MATCH_ASSIGNMENT_REQUIRED",at);
                if (!InsertRows.localExpression(result,true)) {
                    if (relations.bindings.size()<2 || !InsertRows.assignmentInputs(result,relations.bindings.size()))
                        throw new SqlProblem("DML_UPDATE_MATCH_ASSIGNMENT_REQUIRED",at);
                    readsJoinedSource=true;
                }
            }
            if (!Collections.disjoint(assignmentReads,precedingColumns) ||
                    !precedingColumns.isEmpty() && queriesBefore!=queries.contract.nodes.size())
                throw new SqlProblem("DML_ASSIGNMENT_EVALUATION_REQUIRED",at);
            return result;
        } finally { assignmentReads=null; }
    }


    void requireTimestampFunction(Function call,SqlType argument,int at) throws SqlProblem {
        schema.requireBuiltin(call,from,Arrays.asList(argument,SqlType.text()),at);
    }

    private TextValue textCast(CastExpression cast,int depth,boolean fixed) throws SqlProblem {
        cursor.openCast(cast);
        if (fixed && (!(cast.getLeftExpression() instanceof StringValue) && !(cast.getLeftExpression() instanceof NullValue) ||
                to.has(Dialect.Feature.VARIABLE_CHAR_CAST))) throw cursor.problem("TEXT_FIXED_WIDTH_TARGET_REQUIRED");
        Expression operand=cast.getLeftExpression();
        TextValue input;
        if (operand instanceof JdbcParameter && !fixed) {
            int ordinal=cursor.bindOrdinal((JdbcParameter)operand);
            BindContract contract=cursor.syntax.bindings.get(ordinal-1);
            SqlType capacity=contract.characterBound(cursor.syntax.profile.textWidth);
            // Length evidence suffices only at a direct variable-width cast, never as a format mask.
            if (contract.mayBeEmpty && (from.has(Dialect.Feature.EMPTY_CAST_REVIEW) || to.has(Dialect.Feature.EMPTY_CAST_REVIEW)))
                throw cursor.problem("TEXT_EMPTY_RESULT_CONTRACT_REQUIRED");
            input=capacity==null?textBind(ordinal):TextValue.boundedBind(consumeTextBind(ordinal),ordinal,capacity);
        } else input=operand instanceof StringValue?textLiteral((StringValue)operand,true):text(operand,depth+1,true);
        cursor.castAs();
        Token type=cursor.take();
        String spelling=type.span.in(cursor.syntax.sql);
        if (fixed?!SqlType.fixedCharacterCast(from,spelling):!SqlType.variableCharacterCast(from,spelling))
            throw cursor.problem("TEXT_RETURN_TYPE_REQUIRED");
        int widthAt=cursor.position();
        int length=consumeCharacterWidth(cast);
        List<TextValue> candidates=branches==null?null:branches.pending.get(input);
        boolean singleByte=!fixed && cursor.syntax.profile.textWidth!=DialectProfile.TextWidth.UNCONFIRMED &&
                input.closedSingleByteScalar() && (candidates==null || candidates.stream().allMatch(TextValue::closedSingleByteScalar));
        TextValue result=transformText(input,v->{
            if ("".equals(v.value) && (from.has(Dialect.Feature.EMPTY_CAST_REVIEW) || to.has(Dialect.Feature.EMPTY_CAST_REVIEW)))
                throw new SqlProblem("TEXT_EMPTY_RESULT_CONTRACT_REQUIRED",widthAt);
            return v.cast(length,fixed,cursor.syntax.profile.textWidth,widthAt,singleByte);
        });
        casts.put(type.span,result.type());
        return result;
    }

    int consumeCharacterWidth(CastExpression cast) throws SqlProblem {
        cursor.expect("(");
        Token width=cursor.take();
        String digits=width.span.in(cursor.syntax.sql);
        Integer size=SqlType.unsignedDigits(digits,0,digits.length(),3);
        if (size==null || digits.charAt(0)=='0' || size>TextValue.MAX_UNITS ||
                cast.getColDataType()==null || cast.getColDataType().getArgumentsStringList()==null ||
                !cast.getColDataType().getArgumentsStringList().equals(Collections.singletonList(digits)))
            throw new SqlProblem("TEXT_RETURN_WIDTH_CONTRACT_REQUIRED",width.span.start);
        cursor.expect(")"); cursor.closeCast();
        return size;
    }

    private TextValue text(Expression expression,int depth) throws SqlProblem {
        return text(expression,depth,false);
    }

    private TextValue text(Expression expression,int depth,boolean unicode) throws SqlProblem {
        cursor.syntax.enterReader(cursor.position());
        try { return checkedText(readText(expression,depth,unicode),unicode); }
        finally { cursor.syntax.leaveReader(); }
    }

    private TextValue checkedText(TextValue result,boolean unicode) throws SqlProblem {
        List<TextValue> alternatives=branches==null?null:branches.pending.get(result);
        if (alternatives==null) checkText(result,unicode);
        else for (TextValue value:alternatives) checkText(value,unicode);
        return result;
    }

    private void checkText(TextValue result,boolean unicode) throws SqlProblem {
        if ("".equals(result.value) && (result.op==TextValue.Op.TRIM || result.op==TextValue.Op.SUBSTRING)) {
            if (from.has(Dialect.Feature.EMPTY_CAST_REVIEW) || to.has(Dialect.Feature.EMPTY_CAST_REVIEW) ||
                    cursor.syntax.emptyInputIsNull(to,false,cursor.previousEnd()))
                throw new SqlProblem("TEXT_EMPTY_RESULT_CONTRACT_REQUIRED",cursor.previousEnd());
        }
        if (result.variable() && !result.excludesEmptyText() &&
                (from.has(Dialect.Feature.EMPTY_IS_NULL) || to.has(Dialect.Feature.EMPTY_IS_NULL)))
            throw new SqlProblem("TEXT_EMPTY_RESULT_CONTRACT_REQUIRED",cursor.previousEnd());
        if (result.value!=null && result.value.codePoints().anyMatch(cp->cp>126)) {
            if (!unicode) throw new SqlProblem("TEXT_FUNCTION_CHARACTER_UNIT_REQUIRED",cursor.previousEnd());
            if (cursor.syntax.profile.textWidth==DialectProfile.TextWidth.UNCONFIRMED ||
                    from==Dialect.TIBERO && result.value.codePoints().anyMatch(Character::isSupplementaryCodePoint))
                throw new SqlProblem("TEXT_UNICODE_PROFILE_REQUIRED",cursor.previousEnd());
        }
    }

    private TextValue projectedText(Expression expression,int at) throws SqlProblem {
        TextBranches outer=branches;
        TypedValue projected;
        branches=null;
        try {
            projected=expression instanceof ParenthesedSelect?scalarQuery((ParenthesedSelect)expression,false):projection(expression);
        } finally { branches=outer; }
        if (outer==null) return TextValue.derived(projected,cursor.syntax.profile,at);
        List<TextValue> choices=TextValue.derivedChoices(projected,cursor.syntax.profile,at);
        return choices.size()==1?choices.get(0):outer.register(choices,at);
    }

    private TextValue readText(Expression expression,int depth,boolean unicode) throws SqlProblem {
        cursor.checkOperand(expression,depth);
        if (expression instanceof Column) {
            int position=cursor.position();
            TextValue column=TextValue.column(outputValue(expression),cursor.syntax.profile,position);
            if (branches==null) return column;
            List<TextValue> choices=column.columnChoices();
            return choices.size()==1?choices.get(0):branches.register(choices,position);
        }
        int at=cursor.position();
        if (expression instanceof Parenthesis) {
            cursor.expect("(");
            TextValue result=text(((Parenthesis)expression).getExpression(),depth+1,unicode);
            cursor.expect(")");
            return result;
        }
        if (expression instanceof CollateExpression) return collatedOperand(expression,depth);
        if (expression instanceof StringValue) return textLiteral((StringValue)expression,unicode);
        if (expression instanceof JdbcParameter) return textBind(cursor.bindOrdinal((JdbcParameter)expression));
        if (expression instanceof NullValue) { cursor.expect("NULL"); return TextValue.literal(null); }
        if (expression instanceof ParenthesedSelect) return projectedText(expression,at);
        if (textOperator(expression)) return textJoin(expression,depth);
        if (expression instanceof CastExpression) {
            Expression operand=((CastExpression)expression).getLeftExpression();
            if (operand instanceof CaseExpression || operand instanceof AnalyticExpression || operand instanceof Function &&
                    FunctionContracts.firstNonNull((Function)operand,from)) {
                return projectedText(expression,at);
            }
            TextValue cast=textCast((CastExpression)expression,depth,false);
            return cast;
        }
        if (expression instanceof TrimFunction) {
            return trim((TrimFunction)expression,depth,at);
        }
        if (FormattedTimestamp.recognizes(expression,from,relations,schema,cursor.position()))
            return TextValue.timestamp(FormattedTimestamp.read((Function)expression,this,formats),cursor.syntax.profile.textWidth,at);
        if (expression instanceof Function) {
            Function call=(Function)expression;
            List<MetadataInput.Routine> mappings=schema.approvedCandidates(call.getMultipartName(),from,at);
            if (mappings!=null) return TextValue.derived(mappedFunction(call,mappings),cursor.syntax.profile,at);
            String spelling=FunctionContracts.nativeName(call.getMultipartName(),from);
            if (JsonScalar.recognizes(spelling,from)) {
                JsonScalar value=JsonScalar.read(call,this,schema);
                jsonScalars.add(value);
                if (value.outcomes.size()==1) return value.outcomes.get(0);
                if (branches==null) throw new SqlProblem("JSON_DOCUMENT_BIND_REQUIRED",at);
                return branches.register(value.outcomes,at);
            }
            if (Token.sameWord(spelling,FunctionContracts.joinName(from,TextValue.Op.CONCATENATE)))
                return textJoin(call,depth,at,TextValue.Op.CONCATENATE);
            if (Token.sameWord(spelling,FunctionContracts.joinName(from,TextValue.Op.CONCAT_WS)))
                return textJoin(call,depth,at,TextValue.Op.CONCAT_WS);
            if (Token.sameWord(spelling,FunctionContracts.joinName(from,TextValue.Op.REPEAT)))
                return textJoin(call,depth,at,TextValue.Op.REPEAT);
            if (Token.sameWord(FunctionContracts.characterName(from,TextValue.Op.LOWER),spelling))
                return caseText(call,depth,at,TextValue.Op.LOWER);
            if (Token.sameWord(FunctionContracts.characterName(from,TextValue.Op.UPPER),spelling))
                return caseText(call,depth,at,TextValue.Op.UPPER);
            if (Token.sameWord(spelling,FunctionContracts.characterName(from,TextValue.Op.LPAD)))
                return padding(call,depth,at,TextValue.Op.LPAD);
            if (Token.sameWord(spelling,FunctionContracts.characterName(from,TextValue.Op.RPAD)))
                return padding(call,depth,at,TextValue.Op.RPAD);
            TextTrim.Side trim=TextTrim.directional(from,spelling);
            if (trim!=null) return directionalTrim(call,depth,at,trim);
            String numericDisplay=FunctionContracts.numericDisplayName(from);
            if (numericDisplay!=null && Token.sameWord(numericDisplay,spelling) &&
                    call.getParameters()!=null && (call.getParameters().size()==2 ||
                            from==Dialect.ORACLE && call.getParameters().size()==3)) {
                Expression input=FunctionContracts.argument(call,0,cursor.position());
                SqlType inputType=relations.argumentType(input,at);
                if (FunctionContracts.temporalArgument(input,inputType))
                    throw FunctionContracts.unresolved(call,inputType,from,to,at);
                return numericText(call,at);
            }
            boolean swap=Token.sameWord(spelling,NumericDisplay.swapFunction(from));
            if (swap || Token.sameWord(FunctionContracts.replaceName(from),spelling))
                return replacement(call,depth,at,swap);
            if (FunctionContracts.substring(from,spelling) &&
                    call.getParameters()!=null && call.getParameters().size()==3) {
                Span name=functionName(call,at);
                requireTextCallBoundary(name);
                int begin=cursor.position();
                TextValue input=text(FunctionContracts.argument(call,0,cursor.position()),depth+1,true);
                argumentSince(begin,QueryContract.ArgumentRole.SLICE_INPUT);
                schema.requireBuiltin(call,from,Arrays.asList(input.type(),null,null),at);
                cursor.expect(",");
                List<Integer> starts=slicePosition(FunctionContracts.argument(call,1,cursor.position()),input);
                cursor.expect(",");
                List<Integer> lengths=textIndex(FunctionContracts.argument(call,2,cursor.position()),"TEXT_SUBSTRING_INDEX_CONTRACT_REQUIRED",QueryContract.ArgumentRole.SLICE_LENGTH);
                cursor.expect(")");
                if (starts.size()*lengths.size()>64) throw new SqlProblem("TEXT_BRANCH_LIMIT",at);
                List<SliceBounds> bounds=new ArrayList<>(starts.size()*lengths.size());
                for (int start:starts) for (int length:lengths) bounds.add(new SliceBounds(start,length));
                TextValue slice=indexedText(Collections.singletonList(input),bounds,at,(row,bound)->{
                    TextValue v=row.get(0);
                    boolean server=from==Dialect.SQLSERVER || to==Dialect.SQLSERVER;
                    if (v.variable() && !v.asciiOnly() && (server || from==Dialect.TIBERO || to==Dialect.TIBERO) ||
                            server && v.value!=null && v.value.codePoints().anyMatch(Character::isSupplementaryCodePoint))
                        throw new SqlProblem("TEXT_FUNCTION_CHARACTER_UNIT_REQUIRED",at);
                    return v.slice(bound.start<0?absoluteSlice(v,bound.start,at):bound.start,bound.length,at);
                });
                characterCalls.put(name,slice);
                return slice;
            }
        }
        throw cursor.problem("EXPRESSION_TYPE_REQUIRED");
    }

    private TextValue trim(TrimFunction call,int depth,int at) throws SqlProblem {
        Span name=cursor.expect("TRIM").span;
        requireTextCallBoundary(name);
        TrimFunction.TrimSpecification parsed=call.getTrimSpecification();
        cursor.syntax.observe(SqlPlan.Feature.SPACE_TRIM);
        if (!FunctionContracts.trimSpace(cursor.syntax.profile) || parsed!=null && from==Dialect.SQLSERVER)
            throw new SqlProblem("TEXT_TRIM_CONTRACT_REQUIRED",at);
        TextTrim.Side side=parsed==null?TextTrim.Side.BOTH:TextTrim.Side.valueOf(parsed.name());
        Span direction=parsed==null?null:cursor.expect(side.name()).span;
        Span literal=null,separator=null;
        char character=' ';
        Expression input=call.getExpression();
        if (call.isUsingFromKeyword()) {
            if (input!=null) {
                if (!(input instanceof StringValue)) throw cursor.problem("TEXT_TRIM_CHARACTER_REQUIRED");
                int first=cursor.position();
                TextValue value=textLiteral((StringValue)input,false);
                if (value.value==null || value.value.length()!=1 ||
                        !(value.value.charAt(0)==' ' || Character.isLetterOrDigit(value.value.charAt(0))))
                    throw new SqlProblem("TEXT_TRIM_CHARACTER_REQUIRED",first);
                character=value.value.charAt(0);
                literal=new Span(first,cursor.previousEnd());
            } else if (from==Dialect.SQLSERVER || from.has(Dialect.Feature.TRIM_DIRECTION) && direction==null) {
                throw cursor.problem("TEXT_TRIM_CHARACTER_REQUIRED");
            }
            separator=cursor.expect("FROM").span;
            input=call.getFromExpression();
        } else if (direction!=null) throw cursor.problem("TEXT_TRIM_CONTRACT_REQUIRED");
        TextValue source=text(input,depth+1,character==' ' && unicodeCharacterUnits());
        cursor.expect(")");
        TextTrim.Spec spec=new TextTrim.Spec(side,character);
        TextValue result=transformText(source,v->v.trim(spec,at));
        textTrims.add(new TextTrim(spec,result,name,direction,literal,separator,false));
        return result;
    }

    private TextValue directionalTrim(Function call,int depth,int at,TextTrim.Side side) throws SqlProblem {
        if (call.getParameters()==null || call.getParameters().size()!=1)
            throw cursor.problem("TEXT_TRIM_CONTRACT_REQUIRED");
        Span name=functionName(call,at);
        requireTextCallBoundary(name);
        TextValue argument=text(FunctionContracts.argument(call,0,cursor.position()),depth+1,unicodeCharacterUnits());
        schema.requireBuiltin(call,from,Collections.singletonList(argument.type()),at);
        cursor.expect(")");
        TextTrim.Spec spec=new TextTrim.Spec(side,' ');
        TextValue result=transformText(argument,v->v.trim(spec,at));
        textTrims.add(new TextTrim(spec,result,name,null,null,null,true));
        return result;
    }

    private TextValue textLiteral(StringValue expression,boolean projected) throws SqlProblem {
        Token token=cursor.take();
        String value=LiteralQuotes.read(token,cursor.syntax,expression.getValue(),"TEXT_LITERAL_CONTRACT_REQUIRED");
        int at=token.span.start;
        LiteralQuotes.requirePortableText(value,cursor.syntax.profile,projected,at,
                LiteralQuotes.alternative(token,cursor.syntax.sql,cursor.syntax.dialect));
        boolean sqlNull=value.isEmpty() && cursor.syntax.emptyInputIsNull(to,false,at);
        recordLiteral(token,value);
        return TextValue.literal(sqlNull?null:value);
    }

    void recordLiteral(Token token,String value) {
        textLiterals.put(token.span,value);
    }

    TextValue textBind(int ordinal) throws SqlProblem {
        int at=cursor.position();
        BindContract contract=consumeTextBind(ordinal);
        if (!contract.hasTextAlternatives()) {
            SqlType bound=contract.characterBound(cursor.syntax.profile.textWidth);
            if (bound==null) throw new SqlProblem("BIND_CHARACTER_DOMAIN_REQUIRED",at);
            if (contract.mayBeEmpty) cursor.syntax.emptyInputIsNull(to,true,at);
            return TextValue.boundedBind(contract,ordinal,bound);
        }
        if (contract.exactText()==null && contract.nullability!=TypedValue.Nullability.NULL_ONLY) {
            if (branches==null) throw new SqlProblem("BIND_CHARACTER_DOMAIN_REQUIRED",at);
            return branches.start(contract,ordinal,at);
        }
        return TextValue.bound(contract,ordinal);
    }

    // Discover only markers and column reads owned by this argument. The text reader still validates
    // signatures, scopes, collations and the full set of reachable output strings.
    static List<Expression> maskSources(Expression root,Dialect db,int at) throws SqlProblem {
        return maskSources(root,db,at,null);
    }

    static List<Expression> maskSources(Expression root,Dialect db,int at,Set<Expression> integers) throws SqlProblem {
        if (root==null) return Collections.emptyList();
        Deque<Expression> pending=new ArrayDeque<>();
        List<Expression> markers=new ArrayList<>();
        pending.push(root);
        int remaining=128;
        while (!pending.isEmpty()) {
            if (--remaining<0) return Collections.emptyList();
            Expression part=pending.pop();
            if (part instanceof JdbcParameter || part instanceof Column) { markers.add(part); continue; }
            if (part instanceof StringValue || part instanceof LongValue || negativeInteger(part)) continue;
            if (part instanceof Concat || db==Dialect.SQLSERVER && part instanceof Addition) {
                BinaryExpression pair=(BinaryExpression)part;
                if (pair.getLeftExpression()==null || pair.getRightExpression()==null) return Collections.emptyList();
                pending.push(pair.getRightExpression());
                pending.push(pair.getLeftExpression());
                continue;
            }
            if (part instanceof Function) {
                Function call=(Function)part;
                if (!FunctionContracts.validName(call.getMultipartName()) || call.getParameters()==null ||
                        call.getParameters().isEmpty() || call.getParameters().size()>8) return Collections.emptyList();
                String name=FunctionContracts.nativeName(call.getMultipartName(),db);
                if (!FunctionContracts.maskTransform(name,db)) return Collections.emptyList();
                for (int i=call.getParameters().size()-1;i>=0;i--) {
                    Expression child=FunctionContracts.argument(call,i,at);
                    if (FunctionContracts.maskInteger(name,db,i)) {
                        // Only peel lossless integer wrappers in an integer slot.
                        // The regular reader still consumes and verifies the cast.
                        while (child instanceof Parenthesis || child instanceof CastExpression) {
                            if (--remaining<0) return Collections.emptyList();
                            if (child instanceof Parenthesis) child=((Parenthesis)child).getExpression();
                            else {
                                CastExpression cast=(CastExpression)child;
                                SqlType type=SqlType.declared(cast.getColDataType(),db);
                                if (type==null || type.integer!=IntegerType.INTEGER) return Collections.emptyList();
                                child=cast.getLeftExpression();
                            }
                            if (child==null) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
                        }
                        if (integers!=null && child instanceof JdbcParameter) integers.add(child);
                    }
                    pending.push(child);
                }
                continue;
            }
            Expression nested=null;
            if (part instanceof Parenthesis) nested=((Parenthesis)part).getExpression();
            else if (part instanceof CastExpression) {
                CastExpression cast=(CastExpression)part;
                ColDataType type=cast.getColDataType();
                if (type==null || type.getDataType()==null ||
                        !SqlType.variableCharacterCast(db,type.getDataType())) return Collections.emptyList();
                nested=cast.getLeftExpression();
            } else if (part instanceof TrimFunction) {
                TrimFunction trim=(TrimFunction)part;
                nested=trim.isUsingFromKeyword()?trim.getFromExpression():trim.getExpression();
            }
            if (nested==null) return Collections.emptyList();
            pending.push(nested);
        }
        return markers;
    }

    // Only preflight the operand family here. textIntegers proves each
    // reachable offset, width and count against both dialects during reading.
    static boolean maskIntegerInput(BindContract bind) {
        return bind!=null && bind.jdbc==java.sql.JDBCType.INTEGER && bind.range!=null &&
                bind.nullability==TypedValue.Nullability.NOT_NULL;
    }

    List<TextValue> maskInputs(Expression expression,QueryContract.ArgumentRole role) throws SqlProblem {
        Set<Expression> integers=Collections.newSetFromMap(new IdentityHashMap<Expression,Boolean>());
        List<Expression> markers=maskSources(expression,from,cursor.position(),integers);
        if (markers.isEmpty()) throw cursor.problem("FORMAT_RUNTIME_MASK_DOMAIN_REQUIRED");
        int before=cursor.bindCount,start=cursor.position();
        JdbcParameter uncertain=null;
        int expectedBinds=0;
        for (Expression source:markers) {
            if (source instanceof Column) {
                int position=cursor.syntax.expressionOffset(source,start);
                if (relations==null || !relations.fixedTextColumn(source,position))
                    throw new SqlProblem("FORMAT_RUNTIME_MASK_DOMAIN_REQUIRED",position);
                continue;
            }
            JdbcParameter marker=(JdbcParameter)source;
            expectedBinds++;
            BindContract bind=cursor.syntax.binding(marker);
            if (integers.contains(marker) && maskIntegerInput(bind)) continue;
            if (bind==null || !bind.hasTextAlternatives())
                throw new SqlProblem("FORMAT_RUNTIME_MASK_DOMAIN_REQUIRED",cursor.syntax.markerOffset(marker,start));
            if (uncertain==null && bind.nullability!=TypedValue.Nullability.NOT_NULL) uncertain=marker;
        }
        List<TextValue> values=textChoices(expression);
        if (cursor.bindCount-before!=expectedBinds) throw new SqlProblem("BIND_CONTRACT_CHANGED",start);
        if (expectedBinds>0) queries.contract.arguments(start,cursor.previousEnd(),role);
        if (values==null || values.isEmpty()) throw new SqlProblem("FORMAT_BIND_VALUE_REQUIRED",start);
        for (TextValue value:values)
            if (value==null || value.nullability()!=TypedValue.Nullability.NOT_NULL || value.knownText()==null)
                throw new SqlProblem(expectedBinds==0?"FORMAT_RUNTIME_MASK_DOMAIN_REQUIRED":"FORMAT_BIND_VALUE_REQUIRED",
                        uncertain==null?start:cursor.syntax.markerOffset(uncertain,start));
        return values;
    }

    static List<String> maskChoices(List<TextValue> inputs) {
        Set<String> values=new LinkedHashSet<>();
        for (TextValue input:inputs) values.add(input.knownText());
        return Collections.unmodifiableList(new ArrayList<>(values));
    }

    BindContract consumeTextBind(int ordinal,QueryContract.ArgumentRole role) throws SqlProblem {
        queries.contract.argument(ordinal,role,cursor.position());
        return consumeTextBind(ordinal);
    }

    BindContract consumeTextBind(int ordinal) throws SqlProblem {
        if (ordinal<1 || ordinal>cursor.syntax.bindings.size()) throw cursor.problem("BIND_CHARACTER_DOMAIN_REQUIRED");
        BindContract contract=cursor.syntax.bindings.get(ordinal-1);
        if (contract!=null && contract.jdbc==java.sql.JDBCType.NVARCHAR)
            throw new SqlProblem("BIND_CHARACTER_DOMAIN_REQUIRED",cursor.position(),"NVARCHAR",
                    "BIND["+ordinal+"] NVARCHAR → NATIONAL_CHARACTER_DOMAIN");
        if (contract==null || contract.jdbc!=java.sql.JDBCType.VARCHAR)
            throw cursor.problem("BIND_CHARACTER_DOMAIN_REQUIRED");
        cursor.expect("?");
        cursor.bindCount++;
        return contract;
    }

    private TextValue caseText(Function call,int depth,int at,TextValue.Op op) throws SqlProblem {
        if (call.getParameters()==null || call.getParameters().size()!=1) throw cursor.problem("TEXT_CASE_SIGNATURE_REQUIRED");
        Span name=functionName(call,at);
        requireTextCallBoundary(name);
        TextValue argument=text(FunctionContracts.argument(call,0,cursor.position()),depth+1);
        schema.requireBuiltin(call,from,Collections.singletonList(argument.type()),at);
        cursor.expect(")");
        TextValue converted=transformText(argument,v->v.changeCase(op,at));
        characterCalls.put(name,converted);
        return converted;
    }

    private boolean textOperator(Expression expression) {
        return expression instanceof Concat || from==Dialect.SQLSERVER && expression instanceof Addition;
    }

    private static final class JoinFrame {
        final BinaryExpression expression;
        final int start;
        TextValue left;
        Span operator;
        JoinFrame(BinaryExpression expression,int start) {
            this.expression=expression;
            this.start=start;
        }
    }

    // Consume each operator between its operands. Flattening the tree here would
    // lose intermediate length, null and dialect checks as well as patch spans.
    private TextValue textJoin(Expression expression,int depth) throws SqlProblem {
        Deque<JoinFrame> stack=new ArrayDeque<>();
        while (true) {
            int level=depth+stack.size();
            if (textOperator(expression)) {
                cursor.checkOperand(expression,level);
                if (expression instanceof Concat && (from==Dialect.SQLSERVER || !cursor.syntax.profile.pipesConcatenate()))
                    throw cursor.problem("TEXT_CONCAT_SESSION_REQUIRED");
                BinaryExpression pair=(BinaryExpression)expression;
                stack.push(new JoinFrame(pair,cursor.position()));
                expression=pair.getLeftExpression();
                continue;
            }
            TextValue value=text(expression,level);
            while (true) {
                JoinFrame frame=stack.peek();
                if (!cursor.syntax.bindings.isEmpty()) {
                    // CONCAT(a,b), a || b and a + b share ordered operands.
                    // Record inner nodes first so nested associations stay visible.
                    boolean first=frame.left==null;
                    queries.contract.arguments(first?frame.start:frame.operator.end,cursor.previousEnd(),
                            QueryContract.ArgumentRole.CONCAT_INPUT,first?1:2);
                }
                if (frame.left==null) {
                    frame.left=value;
                    if (frame.expression instanceof Concat) {
                        Span left=cursor.expect("|").span,right=cursor.expect("|").span;
                        if (left.end!=right.start) throw new SqlProblem("TEXT_CONCAT_TRIVIA_REQUIRED",left.start);
                        frame.operator=new Span(left.start,right.end);
                    } else frame.operator=cursor.expect("+").span;
                    expression=frame.expression.getRightExpression();
                    break;
                }
                stack.pop();
                value=joinedText(Arrays.asList(frame.left,value),null,frame.operator,frame.start,TextValue.Op.CONCATENATE,Collections.singletonList(0));
                if (stack.isEmpty()) return value;
                checkedText(value,false);
            }
        }
    }

    private TextValue textJoin(Function call,int depth,int at,TextValue.Op operation) throws SqlProblem {
        List<Expression> arguments=FunctionContracts.arguments(call,operation==TextValue.Op.CONCAT_WS?3:2,
                operation==TextValue.Op.REPEAT?2:8,at,"TEXT_CONCAT_SIGNATURE_REQUIRED");
        if (operation==TextValue.Op.CONCAT_WS) SqlPlan.Feature.CONCAT_WS.require(cursor.syntax.profile,at);
        Span name=functionName(call,at);
        requireTextCallBoundary(name);
        Span separator=null;
        List<Integer> copies=Collections.singletonList(0);
        List<TextValue> operands=new ArrayList<>();
        for (Expression argument:arguments) {
            if (!operands.isEmpty()) separator=cursor.expect(",").span;
            if (operation==TextValue.Op.REPEAT && separator!=null)
                copies=textIndex(argument,"TEXT_REPEAT_COUNT_REQUIRED",QueryContract.ArgumentRole.REPEAT_COUNT);
            else {
                int begin=cursor.position();
                operands.add(text(argument,depth+1));
                if (operation==TextValue.Op.CONCAT_WS && operands.size()==1)
                    queries.contract.arguments(begin,cursor.previousEnd(),QueryContract.ArgumentRole.JOIN_SEPARATOR);
                else if (operation==TextValue.Op.REPEAT)
                    argumentSince(begin,QueryContract.ArgumentRole.REPEAT_INPUT);
                else queries.contract.arguments(begin,cursor.previousEnd(),
                        QueryContract.ArgumentRole.CONCAT_INPUT,operands.size());
            }
        }
        cursor.expect(")");
        List<SqlType> types=new ArrayList<>(Collections.nCopies(operands.size(),SqlType.text()));
        if (operation==TextValue.Op.REPEAT) types.add(null);
        schema.requireBuiltin(call,from,types,at);
        return joinedText(operands,name,separator,at,operation,copies);
    }

    private TextValue joinedText(List<TextValue> operands,Span name,Span separator,int at,TextValue.Op op,
                                 List<Integer> copies) throws SqlProblem {
        int end=cursor.previousEnd();
        int index=textJoins.size();
        return indexedText(operands,copies,at,(row,count)->{
            TextJoin join=new TextJoin(row,name,separator,at,end,from,op,count);
            if (textJoins.size()==index) textJoins.add(join);
            else textJoins.get(index).include(join);
            return join.result;
        });
    }

    private TextValue numericText(Function call,int at) throws SqlProblem {
        Span name=functionName(call,at);
        requireTextCallBoundary(name);
        int inputStart=cursor.position();
        TypedValue input=numericOperand(FunctionContracts.argument(call,0,cursor.position()));
        boolean bound=cursor.syntax.hasBinding(inputStart,cursor.previousEnd());
        argumentSince(inputStart,QueryContract.ArgumentRole.NUMBER_OUTPUT_VALUE);
        if (input instanceof Scalar && ((Scalar)input).rawBind || input.type()==null || !input.type().knownNumericDomain(from))
            throw new SqlProblem("NUMERIC_FORMAT_INPUT_DOMAIN_REQUIRED",at);
        boolean explicit=call.getParameters().size()==3;
        List<SqlType> parameters=explicit?Arrays.asList(input.type(),SqlType.text(),SqlType.text()):Arrays.asList(input.type(),SqlType.text());
        schema.requireBuiltin(call,from,parameters,at);
        cursor.expect(",");
        Expression argument=FunctionContracts.argument(call,1,cursor.position());
        int maskAt=cursor.position();
        List<TextValue> maskInputs=Collections.emptyList();
        Span literalMask=null;
        String mask;
        List<String> choices=Collections.emptyList();
        if (!(argument instanceof StringValue)) {
            maskInputs=maskInputs(argument,QueryContract.ArgumentRole.NUMBER_OUTPUT_MASK);
            choices=maskChoices(maskInputs);
            if (choices.isEmpty() || choices.size()>1 && branches==null)
                throw new SqlProblem("FORMAT_BIND_BRANCH_CONTRACT_REQUIRED",maskAt);
            mask=choices.get(0);
            for (String variant:choices)
                if (!NumericFormat.sameLayout(mask,variant))
                    throw new SqlProblem("FORMAT_BIND_BRANCH_CONTRACT_REQUIRED",maskAt);
        } else {
            mask=LiteralQuotes.parsed((StringValue)argument,maskAt);
            Token token=cursor.take();
            if (token.kind!=Token.Kind.STRING || !token.span.in(cursor.syntax.sql).equals("'"+mask+"'"))
                throw new SqlProblem("NUMERIC_FORMAT_MODEL_UNRESOLVED",maskAt);
            literalMask=token.span;
        }
        int maskEnd=cursor.previousEnd();
        Span locale=null,literal=null;
        char decimal='\0';
        if (explicit) {
            int start=cursor.expect(",").span.start;
            if (!(FunctionContracts.argument(call,2,cursor.position()) instanceof StringValue)) throw cursor.problem("NUMERIC_FORMAT_LOCALE_REQUIRED");
            Token nls=cursor.take();
            String value=LiteralQuotes.parsed((StringValue)FunctionContracts.argument(call,2,cursor.position()),nls.span.start);
            java.util.regex.Matcher pattern=NUMERIC_CHARACTERS.matcher(value);
            if (nls.kind!=Token.Kind.STRING || !nls.span.in(cursor.syntax.sql).equals("'"+value+"'") ||
                    !pattern.matches() || pattern.group(1).equals(pattern.group(2)))
                throw new SqlProblem("NUMERIC_FORMAT_LOCALE_REQUIRED",nls.span.start);
            decimal=pattern.group(1).charAt(0);
            literal=nls.span; locale=new Span(start,literal.end);
        }
        int end=cursor.expect(")").span.end;
        NumericFormat format=NumericFormat.parse(mask,maskAt);
        if ((format.fill || format.brackets) && ((from!=Dialect.ORACLE && from!=Dialect.POSTGRESQL) ||
                (to!=Dialect.ORACLE && to!=Dialect.POSTGRESQL)))
            throw new SqlProblem("NUMERIC_PADDING_AND_SCALE_RULE_REQUIRED",maskAt);
        if (format.scientific && (locale!=null || NumericDisplay.exponentMarker(from)==0 ||
                NumericDisplay.exponentMarker(to)==0 || choices.size()>1))
            throw new SqlProblem("NUMERIC_EXPONENT_RENDERING_REQUIRED",maskAt);
        if (format.currency && (locale!=null || literalMask==null || NumericDisplay.exponentMarker(from)==0 ||
                NumericDisplay.exponentMarker(to)==0 || !mask.equals(format.currencyMask(from))))
            throw new SqlProblem("NUMERIC_FORMAT_LOCALE_REQUIRED",maskAt);
        String fixed=format.fixedMask(decimal,maskAt);
        if (!maskInputs.isEmpty() && !fixed.equals(mask) && from!=to)
            throw new SqlProblem("FORMAT_BIND_TARGET_CONTRACT_REQUIRED",maskAt);
        if (format.parts.stream().noneMatch(part->part.kind==NumericFormat.Element.LOCAL_DECIMAL ||
                part.kind==NumericFormat.Element.LOCAL_GROUP)) decimal='.';
        // A mask owns its compiled layout. Each candidate value still has
        // its own rendering, width, nullability and origin.
        List<NumericFormat> masks=new ArrayList<>();
        masks.add(fixed.equals(mask)?format:NumericFormat.parse(fixed,maskAt));
        for (int i=1;i<choices.size();i++) {
            if ((i&15)==0) SqlSyntax.checkpoint(maskAt);
            String variant=choices.get(i);
            NumericFormat parsed=NumericFormat.parse(variant,maskAt);
            String normalized=parsed.fixedMask(decimal,maskAt);
            if (!normalized.equals(variant) && from!=to)
                throw new SqlProblem("FORMAT_BIND_TARGET_CONTRACT_REQUIRED",maskAt);
            masks.add(normalized.equals(variant)?parsed:NumericFormat.parse(normalized,maskAt));
        }
        // Keep the producing expression in each result, including its bind identity and evaluation contract.
        NumericRange range=branches!=null && input.nullability()==TypedValue.Nullability.NOT_NULL?
                NumericRange.projected(input):null;
        List<TypedValue> points=range==null?Collections.emptyList():range.choices;
        int available=branches==null?1:Math.min(64,branches.remaining);
        if (masks.size()>available) throw new SqlProblem("TEXT_BRANCH_LIMIT",maskAt);
        if (points.size()>available/masks.size()) {
            // Keep each mask intact. Only the numeric axis may be represented by
            // its complete range, and only for a width-aware text consumer.
            if (branches==null || !branches.allowCapacity ||
                    cursor.syntax.profile.textWidth==DialectProfile.TextWidth.UNCONFIRMED)
                throw new SqlProblem("TEXT_BRANCH_LIMIT",maskAt);
            points=Collections.emptyList();
        }
        int size=masks.size()*Math.max(1,points.size());
        List<TextValue> results=new ArrayList<>(size);
        char point=decimal==','?',':'.';
        for (NumericFormat picture:masks) {
            if (picture.scientific) {
                java.math.BigDecimal exact=input.nullability()==TypedValue.Nullability.NOT_NULL?input.knownNumber():null;
                if (points.isEmpty()) results.add(TextValue.exponent(input,picture,from,maskAt,maskInputs,bound,exact));
                else for (TypedValue value:points)
                    results.add(TextValue.exponent(input,picture,from,maskAt,maskInputs,bound,value.knownNumber()));
            } else if (points.isEmpty()) results.add(TextValue.number(input,picture,point,cursor.syntax.profile.textWidth,
                    maskAt,maskInputs,bound,input.nullability()==TypedValue.Nullability.NOT_NULL?input.knownNumber():null));
            else for (TypedValue value:points) results.add(TextValue.number(input,picture,point,
                    cursor.syntax.profile.textWidth,maskAt,maskInputs,bound,value.knownNumber()));
        }
        TextValue display=results.size()==1?results.get(0):branches.register(results,maskAt);
        characterCalls.put(name,display);
        numericLocales.add(new NumericDisplay(new Span(at,end),literalMask,maskEnd,locale,literal,fixed,decimal,display));
        return display;
    }

    private static final java.util.regex.Pattern NUMERIC_CHARACTERS=java.util.regex.Pattern.compile(
            "(?i)[ \\t]*NLS_NUMERIC_CHARACTERS[ \\t]*=[ \\t]*''([.,])([.,])''[ \\t]*");

    private TextValue replacement(Function call,int depth,int at,boolean swap) throws SqlProblem {
        if (call.getParameters()==null || call.getParameters().size()!=3)
            throw cursor.problem("TEXT_REPLACE_SIGNATURE_REQUIRED");
        Span name=functionName(call,at);
        requireTextCallBoundary(name);
        int inputStart=cursor.position();
        TextValue input=text(FunctionContracts.argument(call,0,inputStart),depth+1);
        int inputEnd=cursor.previousEnd();
        cursor.expect(",");
        int searchStart=cursor.position();
        TextValue find=text(FunctionContracts.argument(call,1,cursor.position()),depth+1);
        queries.contract.arguments(searchStart,cursor.previousEnd(),QueryContract.ArgumentRole.REPLACE_FIND);
        cursor.expect(",");
        int replacementStart=cursor.position();
        TextValue substitute=text(FunctionContracts.argument(call,2,cursor.position()),depth+1);
        queries.contract.arguments(replacementStart,cursor.previousEnd(),QueryContract.ArgumentRole.REPLACE_WITH);
        schema.requireBuiltin(call,from,Arrays.asList(SqlType.text(),SqlType.text(),SqlType.text()),at);
        cursor.expect(")");
        if (!swap && input.op==TextValue.Op.NUMERIC_DISPLAY && find.op==TextValue.Op.LITERAL &&
                substitute.op==TextValue.Op.LITERAL && input.scientificDisplay() &&
                ("e".equals(find.value) && "E".equals(substitute.value) ||
                        "E".equals(find.value) && "e".equals(substitute.value))) {
            TextValue adjusted=combineText(Collections.singletonList(input),1,at,row->
                    row.get(0).exponentReplacement(find.value.charAt(0),substitute.value.charAt(0),at));
            decimalReplacements.put(name,adjusted);
            return adjusted;
        }
        if (input.op==TextValue.Op.NUMERIC_DISPLAY && find.op==TextValue.Op.LITERAL &&
                substitute.op==TextValue.Op.LITERAL && (swap?".,":".").equals(find.value) &&
                (swap?",.":",").equals(substitute.value)) {
            TextValue adjusted=combineText(Collections.singletonList(input),1,at,row->row.get(0).decimalReplacement(swap,at));
            decimalReplacements.put(name,adjusted);
            return adjusted;
        }
        if (swap) throw new SqlProblem("NUMERIC_FORMAT_DECIMAL_REPLACEMENT_REQUIRED",at);
        // A generated decimal-separator wrapper above is part of formatting,
        // not another application consumer of the formatted input.
        queries.contract.arguments(inputStart,inputEnd,QueryContract.ArgumentRole.REPLACE_INPUT);
        TextValue result=combineText(Arrays.asList(input,find,substitute),1,at,
                row->row.get(0).replace(row.get(1),row.get(2),from,to,at));
        characterCalls.put(name,result);
        return result;
    }

    void requireTextCallBoundary(Span name) throws SqlProblem {
        Token open=cursor.expect("(");
        if (!cursor.functionBoundary(name,open.span.start)) throw new SqlProblem("FUNCTION_NAME_SESSION_REQUIRED",name.end);
    }

    private boolean unicodeCharacterUnits() {
        return TextValue.characterPadding(from) && TextValue.characterPadding(to) &&
                cursor.syntax.profile.textWidth==DialectProfile.TextWidth.UTF8_CODE_POINTS;
    }

    private TextValue padding(Function call,int depth,int at,TextValue.Op side) throws SqlProblem {
        int arity=call.getParameters()==null?0:call.getParameters().size();
        if (arity!=3 && (arity!=2 || !FunctionContracts.spacePadding(cursor.syntax.profile)))
            throw new SqlProblem("TEXT_PADDING_DOMAIN_REQUIRED",at);
        Span name=functionName(call,at);
        requireTextCallBoundary(name);
        boolean unicode=unicodeCharacterUnits();
        int begin=cursor.position();
        TextValue input=text(FunctionContracts.argument(call,0,cursor.position()),depth+1,unicode);
        argumentSince(begin,QueryContract.ArgumentRole.PAD_INPUT);
        cursor.expect(",");
        List<Integer> widths=textIndex(FunctionContracts.argument(call,1,cursor.position()),"TEXT_PADDING_DOMAIN_REQUIRED",QueryContract.ArgumentRole.PAD_WIDTH);
        int separator=cursor.position();
        TextValue fill;
        if (arity==2) {
            fill=TextValue.literal(" ");
            queries.contract.paddingArguments.add(new Span(separator,separator));
        } else {
            cursor.expect(",");
            int fillStart=cursor.position();
            fill=text(FunctionContracts.argument(call,2,cursor.position()),depth+1,unicode);
            queries.contract.arguments(fillStart,cursor.previousEnd(),QueryContract.ArgumentRole.PAD_FILL);
            queries.contract.paddingArguments.add(new Span(separator,cursor.previousEnd()));
        }
        cursor.expect(")");
        schema.requireBuiltin(call,from,arity==2?Arrays.asList(input.type(),null):
                Arrays.asList(input.type(),null,fill.type()),at);
        TextValue result=indexedText(Arrays.asList(input,fill),widths,at,
                (row,width)->row.get(0).pad(side,width,row.get(1),at,from,to));
        characterCalls.put(name,result);
        return result;
    }

    private static boolean negativeInteger(Expression expression) {
        return expression instanceof SignedExpression && ((SignedExpression)expression).getSign()=='-' &&
                ((SignedExpression)expression).getExpression() instanceof LongValue;
    }

    private static int absoluteSlice(TextValue input,int relative,int at) throws SqlProblem {
        NumericRange characters=input.boundLength(false);
        if (characters==null || characters.exact()==null)
            throw new SqlProblem("TEXT_SUBSTRING_INDEX_CONTRACT_REQUIRED",at);
        long normalized=characters.exact().longValueExact()+relative+1L;
        if (normalized<1 || normalized>TextValue.MAX_UNITS)
            throw new SqlProblem("TEXT_SUBSTRING_INDEX_CONTRACT_REQUIRED",at);
        return (int)normalized;
    }

    private int integerArgument(Scalar value,int low,int high,int offset,String issue,QueryContract.ArgumentRole role) throws SqlProblem {
        NumericRange bounds=value.numericRange();
        BigDecimal exact=bounds==null?null:bounds.exact();
        if (value.type==null || value.type.integer!=IntegerType.INTEGER ||
                value.nullability()!=TypedValue.Nullability.NOT_NULL || exact==null ||
                exact.compareTo(BigDecimal.valueOf(low))<0 || exact.compareTo(BigDecimal.valueOf(high))>0 ||
                !IntegerType.integral(exact))
            throw new SqlProblem(issue,offset,"","BIND["+value.bind+"] → "+role);
        queries.contract.argument(value.bind,role,offset);
        return exact.intValueExact();
    }

    private List<Integer> slicePosition(Expression expression,TextValue input) throws SqlProblem {
        int at=cursor.position();
        String issue="TEXT_SUBSTRING_INDEX_CONTRACT_REQUIRED";
        // Only a bare literal can be rewritten. A cast, grouped argument or
        // marker keeps its syntax and must mean the same thing in both profiles.
        if (!(expression instanceof LongValue) && !negativeInteger(expression)) {
            boolean relative=from.has(Dialect.Feature.END_RELATIVE_SLICE) && to.has(Dialect.Feature.END_RELATIVE_SLICE);
            boolean zero=from.has(Dialect.Feature.ZERO_SLICE_FIRST) && to.has(Dialect.Feature.ZERO_SLICE_FIRST);
            // Moving a window requires a confirmed character unit for every
            // possible start. Both parsers check their own input profile.
            boolean multiple=branches!=null && cursor.syntax.profile.textWidth!=DialectProfile.TextWidth.UNCONFIRMED;
            List<Integer> values=textIntegers(expression,relative?-TextValue.MAX_UNITS:zero?0:1,
                    issue,QueryContract.ArgumentRole.SLICE_POSITION,multiple);
            if (!values.contains(0)) return values;
            if (!zero) throw new SqlProblem(issue,at);
            List<Integer> normalized=new ArrayList<>(values);
            Collections.replaceAll(normalized,0,1);
            return normalized;
        }
        BigDecimal index=read(expression).value;
        Span span=new Span(at,cursor.previousEnd());
        if (index==null || index.abs().compareTo(BigDecimal.valueOf(TextValue.MAX_UNITS))>0 ||
                !span.in(cursor.syntax.sql).matches("-?[0-9]+")) throw new SqlProblem(issue,at);
        int start=index.intValueExact();
        if (start==0) {
            if (!from.has(Dialect.Feature.ZERO_SLICE_FIRST)) throw new SqlProblem(issue,at);
            start=1;
        } else if (start<0) {
            if (!from.has(Dialect.Feature.END_RELATIVE_SLICE)) throw new SqlProblem(issue,at);
            // Native relative positions remain relative for each reachable input.
            // A rewritten literal, however, must be valid for every caller.
            if (to.has(Dialect.Feature.END_RELATIVE_SLICE)) return Collections.singletonList(start);
            List<TextValue> variants=branches==null?null:branches.pending.get(input);
            int position=absoluteSlice(input,start,at);
            if (variants!=null) for (TextValue variant:variants)
                if (absoluteSlice(variant,start,at)!=position) throw new SqlProblem(issue,at);
            start=position;
        }
        slicePositions.put(span,start);
        return Collections.singletonList(start);
    }

    private List<Integer> textIndex(Expression expression,String issue,QueryContract.ArgumentRole role) throws SqlProblem {
        return textIntegers(expression,1,issue,role,branches!=null);
    }

    private List<Integer> textIntegers(Expression expression,int low,String issue,QueryContract.ArgumentRole role,
                                       boolean alternatives) throws SqlProblem {
        int at=cursor.position();
        Expression direct=cursor.syntax.ungroup(expression,at);
        if (direct==null) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        if (!(direct instanceof JdbcParameter || direct instanceof LongValue || direct instanceof CastExpression ||
                direct instanceof SignedExpression && ((SignedExpression)direct).getExpression() instanceof LongValue))
            throw new SqlProblem(issue,at);
        Scalar value=read(expression);
        if (value.bind>0) {
            NumericRange domain=value.numericRange();
            if (!alternatives || domain==null || domain.exact()!=null)
                return Collections.singletonList(integerArgument(value,low,TextValue.MAX_UNITS,at,issue,role));
            // One physical marker has one role even when callers supply
            // different offsets. Never approximate the intermediate matches
            // by evaluating the endpoints of a range.
            String flow="BIND["+value.bind+"] → "+role;
            if (value.type==null || value.type.integer!=IntegerType.INTEGER ||
                    value.nullability()!=TypedValue.Nullability.NOT_NULL || domain.scale!=0 ||
                    domain.min.compareTo(BigDecimal.valueOf(low))<0 ||
                    domain.max.compareTo(BigDecimal.valueOf(TextValue.MAX_UNITS))>0)
                throw new SqlProblem(issue,at,"",flow);
            List<TypedValue> points=domain.discrete(value.type).choices;
            if (points.isEmpty() || points.size()>64) throw new SqlProblem("TEXT_BRANCH_LIMIT",at,"",flow);
            List<Integer> values=new ArrayList<>(points.size());
            for (TypedValue point:points) {
                BigDecimal exact=point.knownNumber();
                if (exact==null || !IntegerType.integral(exact)) throw new SqlProblem(issue,at,"",flow);
                values.add(exact.intValueExact());
            }
            queries.contract.argument(value.bind,role,at);
            return values;
        }
        if (!value.constant() || value.value==null ||
                direct instanceof CastExpression && (value.type==null || value.type.integer!=IntegerType.INTEGER) ||
                value.value.compareTo(BigDecimal.valueOf(low))<0 ||
                value.value.compareTo(BigDecimal.valueOf(TextValue.MAX_UNITS))>0 ||
                !IntegerType.integral(value.value)) throw new SqlProblem(issue,at);
        return Collections.singletonList(value.value.intValueExact());
    }

    private MappedFunction mappedFunction(Function call,List<MetadataInput.Routine> candidates) throws SqlProblem {
        List<String> parts=FunctionContracts.requireName(call,cursor.position());
        if (parts.size()<2 || parts.size()>3) throw cursor.problem("FUNCTION_QUALIFIER_REQUIRED");
        List<Span> names=new ArrayList<>(parts.size());
        for (String part:parts) {
            if (!names.isEmpty()) cursor.expect(".");
            Span component=cursor.expect(part).span;
            IdentifierRules.validate(component.in(cursor.syntax.sql),cursor.syntax.profile,names.isEmpty()?
                    IdentifierRules.Position.NAME:IdentifierRules.Position.AFTER_DOT,component.start);
            names.add(component);
        }
        Span name=new Span(names.get(0).start,names.get(names.size()-1).end);
        cursor.expect("(");
        List<TypedValue> args=new ArrayList<>();
        List<Integer> offsets=new ArrayList<>();
        for (Expression arg:FunctionContracts.arguments(call,name.start)) {
            if (!args.isEmpty()) cursor.expect(",");
            offsets.add(cursor.position());
            try {
                args.add(routineInput(arg));
                queries.contract.arguments(offsets.get(args.size()-1),cursor.previousEnd(),
                        QueryContract.ArgumentRole.ROUTINE_INPUT,args.size());
            }
            catch (SqlProblem issue) {
                issue.requireRetryable();
                throw MappedFunction.argumentIssue(issue,offsets.size(),issue.offset,"");
            }
        }
        cursor.expect(")");
        MetadataInput.Routine signature;
        try {
            signature=SchemaCatalog.resolveRoutine(candidates,args,from,name.start);
        } catch (SqlProblem rejected) {
            rejected.requireRetryable();
            if (!rejected.subject.isEmpty()) throw rejected;
            List<SqlType> types=new ArrayList<>(args.size());
            for (TypedValue arg:args) types.add(arg.type());
            String key=SchemaCatalog.routineSubject(parts,from,types);
            throw new SqlProblem(rejected.getMessage(),rejected.offset,key,rejected.flow);
        }
        MappedFunction value=new MappedFunction(signature,names,args,offsets,from,name.start);
        if (args.size()<signature.arguments.size()) cursor.syntax.observe(SqlPlan.Feature.FUNCTION_DEFAULTS);
        mappedFunctions.put(name,value);
        return value;
    }

    TypedValue windowDefault(Expression argument) throws SqlProblem {
        if (argument==null) throw cursor.problem("WINDOW_DEFAULT_DOMAIN_REQUIRED");
        boolean outer=windowContext,prior=windowArgument;
        windowContext=false;
        windowArgument=true;
        try { return resultValue(argument); }
        finally { windowContext=outer; windowArgument=prior; }
    }

    TypedValue functionOperand(Expression argument,boolean aggregate,AggregateValue.Operation operation,String issue)
            throws SqlProblem {
        boolean count=operation==AggregateValue.Operation.COUNT;
        cursor.requireOperand(argument);
        // Resolve computed inputs in the same typed projection pipeline as SELECT.
        // Nested queries change the row scope and need a separate correlation proof.
        if (argument instanceof ParenthesedSelect) throw cursor.problem(issue);
        boolean priorAggregate=aggregateArgument,priorWindow=windowContext,priorArgument=windowArgument;
        aggregateArgument=aggregate;
        windowArgument=!aggregate;
        windowContext=false;
        try {
            TypedValue value;
            if (argument instanceof CaseExpression) value=caseValue(null,(CaseExpression)argument);
            else if (operation!=null && !(argument instanceof Column)) value=numericOperand(argument);
            else value=outputValue(argument);
            if (value==null || value.type()==null || value instanceof Scalar && ((Scalar)value).rawBind)
                throw cursor.problem(issue);
            if (!(argument instanceof Column || argument instanceof CastExpression ||
                    aggregate && (argument instanceof CaseExpression || argument instanceof Parenthesis ||
                            argument instanceof SignedExpression || argument instanceof LongValue)) && !value.safeToRepeat())
                throw cursor.problem(issue);
            // COUNT observes presence, not a numeric magnitude. DISTINCT also
            // needs equality evidence, checked in the shared aggregate contract.
            if (value.provenCastResult() && (count || !aggregate || value.type().binaryFloat())) return value;
            if (count && (value.type().verifiedVarchar() || value.type().decodedBinary() || value.type().binaryCapacity())) {
                if (value.nullability()==TypedValue.Nullability.UNKNOWN) throw cursor.problem(issue);
                if (value.type().verifiedVarchar()) requireEmptySemantics(value,cursor.position());
                return value;
            }
            if (!value.type().knownNumericDomain(from) && !value.provenCivilInput() &&
                            (aggregate || !value.type().verifiedVarchar() || !value.excludesEmptyText()))
                throw cursor.problem(issue);
            return value;
        } finally {
            aggregateArgument=priorAggregate;
            windowContext=priorWindow;
            windowArgument=priorArgument;
        }
    }

    static final class AggregateOperand {
        final TypedValue input;
        final Condition guard;
        final Span prefix,argument;
        final int guardEnd;
        AggregateOperand(TypedValue input,Condition guard,Span prefix,Span argument,int guardEnd) {
            this.input=input; this.guard=guard; this.prefix=prefix; this.argument=argument; this.guardEnd=guardEnd;
        }
    }

    // FILTER belongs to a single aggregate, never to WHERE or the window
    // partition. Read its equivalent conditional operand on the target too.
    AggregateOperand aggregateOperand(AggregateValue.Operation operation,boolean star,boolean distinct,
                                      Expression argument,Expression filter,boolean window) throws SqlProblem {
        Condition guard=null;
        int begin=cursor.position(),guardEnd=-1;
        Span prefix=null,operand=null;
        CaseExpression choice=argument instanceof CaseExpression?(CaseExpression)argument:null;
        boolean conditional=choice!=null && filter==null && choice.getSwitchExpression()==null &&
                (choice.getElseExpression()==null || choice.getElseExpression() instanceof NullValue) &&
                choice.getWhenClauses()!=null && choice.getWhenClauses().size()==1;
        if (conditional) {
            WhenClause branch=cursor.branch(choice,0);
            cursor.expect("CASE"); cursor.expect("WHEN");
            guard=aggregateGuard(branch.getWhenExpression(),window);
            guardEnd=cursor.previousEnd();
            cursor.expect("THEN");
            argument=branch.getThenExpression();
            star=operation==AggregateValue.Operation.COUNT && !distinct && argument instanceof LongValue && cursor.at("1");
        }
        int beforeOperand=cursor.bindCount,operandStart=cursor.position();
        boolean countedOne=filter!=null && operation==AggregateValue.Operation.COUNT &&
                !distinct && argument instanceof LongValue && cursor.at("1");
        TypedValue input=null;
        if (star || countedOne) {
            if (operation!=AggregateValue.Operation.COUNT || distinct) throw cursor.problem("AGGREGATE_INPUT_DOMAIN_REQUIRED");
            cursor.expect(conditional || countedOne?"1":"*");
        } else input=functionOperand(argument,!window,operation,
                window?"WINDOW_INPUT_DOMAIN_REQUIRED":"AGGREGATE_INPUT_DOMAIN_REQUIRED");
        argumentSince(operandStart,window?QueryContract.ArgumentRole.WINDOW_INPUT:QueryContract.ArgumentRole.AGGREGATE_INPUT);
        if (conditional) {
            if (choice.getElseExpression()!=null) { cursor.expect("ELSE"); cursor.expect("NULL"); }
            cursor.expect("END");
        }
        operand=new Span(begin,cursor.previousEnd());
        cursor.expect(")");
        if (filter!=null) {
            // CASE moves the operand behind the guard. No bind or evaluation-sensitive operation may cross it.
            if (cursor.bindCount!=beforeOperand || input!=null && !input.safeToRepeat())
                throw new SqlProblem("AGGREGATE_FILTER_INPUT_REQUIRED",begin);
            cursor.syntax.observe(SqlPlan.Feature.AGGREGATE_FILTER);
            SqlPlan.Feature.AGGREGATE_FILTER.require(cursor.syntax.profile,cursor.position());
            cursor.expect("FILTER"); cursor.expect("(");
            prefix=new Span(begin,cursor.expect("WHERE").span.end);
            guard=aggregateGuard(filter,window);
            guardEnd=cursor.previousEnd();
            cursor.expect(")");
        }
        return new AggregateOperand(input,guard,prefix,operand,guardEnd);
    }

    AggregateValue windowAggregate(List<String> name,AggregateValue.Operation operation,AggregateOperand operand,
                                   SqlType type,long rows,int at) throws SqlProblem {
        return checkedAggregate(name,operation,operand.input,false,type,rows,at,
                operand.guard,operand.prefix,operand.argument,operand.guardEnd,true);
    }

    private AggregateValue checkedAggregate(List<String> name,AggregateValue.Operation operation,TypedValue input,
            boolean distinct,SqlType type,long rows,int at,Condition filter,Span prefix,Span argument,int guardEnd,
            boolean window) throws SqlProblem {
        if (operation==AggregateValue.Operation.COUNT && distinct && input!=null && input.type()!=null &&
                input.nullability()!=TypedValue.Nullability.NULL_ONLY) {
            if (input.type().verifiedVarchar() && input.knownText()==null &&
                    !(input.portableBinaryOrder() && input.printableKey()))
                throw new SqlProblem("TEXT_DISTINCT_COLLATION_REQUIRED",at);
            if (input.type().binaryCapacity() && !input.type().decodedBinary())
                throw new SqlProblem("BINARY_COLUMN_DOMAIN_REQUIRED",at);
        }
        if (RowBounds.rejects(filter)) rows=0;
        if (type==null && input!=null && input.type()!=null && input.type().temporal() &&
                (operation==AggregateValue.Operation.MIN || operation==AggregateValue.Operation.MAX)) {
            // MIN/MAX select an existing value. Validate the native result on
            // both sides before the candidate is reparsed against its schema.
            type=input.type();
            TemporalValue.targetType(type,from,at);
            TemporalValue.targetType(type,to,at);
        }
        boolean defer=type!=null && pendingWindowKeys!=null &&
                (rows==RowBounds.UNKNOWN || rows>1 || rows==1 && input instanceof Scalar && ((Scalar)input).localColumnRead()) &&
                (operation==AggregateValue.Operation.COUNT || operation==AggregateValue.Operation.SUM ||
                        operation==AggregateValue.Operation.AVG);
        if (type!=null) {
            if (!defer) AggregateValue.checkExact(operation,input,distinct,type,rows,from,to,at);
            else if (type.temporal() || operation!=AggregateValue.Operation.COUNT &&
                    !AggregateValue.exactInput(operation,input,from))
                throw new SqlProblem("AGGREGATE_EXACT_INPUT_REQUIRED",at);
        }
        else type=FunctionContracts.aggregateResult(operation,from,name.get(name.size()-1),input,at);
        schema.requireBuiltin(name,from,input==null?Collections.emptyList():Collections.singletonList(input.type()),at);
        if (operation==AggregateValue.Operation.COUNT && (from==Dialect.SQLSERVER)!=(to==Dialect.SQLSERVER))
            throw new SqlProblem("FUNCTION_RESULT_NULLABILITY_REQUIRED",at);
        AggregateValue value=new AggregateValue(operation,input,distinct,type,from,rows,
                filter,prefix,argument,guardEnd);
        if (defer) pendingAggregates.add(new AggregateCheck(value,at,rows,window));
        return value;
    }

    private AggregateValue aggregate(Function call,AggregateValue.Operation operation) throws SqlProblem {
        return aggregate(call,operation,null);
    }

    private TypedValue analytic(AnalyticExpression ast,CastExpression cast) throws SqlProblem {
        if (ast.getType()!=AnalyticType.FILTER_ONLY)
            return WindowValue.read(ast,this,cast==null?null:cast.getColDataType(),to);
        if (from!=Dialect.POSTGRESQL || ast.getName()==null || ast.getFilterExpression()==null ||
                ast.getOffset()!=null || ast.getDefaultValue()!=null || ast.getKeep()!=null ||
                ast.getWindowElement()!=null || ast.getFuncOrderBy()!=null || ast.isUnique() ||
                ast.isIgnoreNulls() || ast.isIgnoreNullsOutside()) throw cursor.problem("AGGREGATE_MODIFIER_REQUIRED");
        List<String> names=Arrays.asList(ast.getName().split("\\.",-1));
        AggregateValue.Operation operation=FunctionContracts.aggregate(names,from);
        if (operation==null) throw cursor.problem("AGGREGATE_FUNCTION_CONTRACT_REQUIRED");
        Expression arg=ast.getExpression();
        boolean star=ast.isAllColumns() || arg instanceof net.sf.jsqlparser.statement.select.AllColumns;
        return aggregate(names,operation,cast,star,ast.isDistinct(),arg,ast.getFilterExpression());
    }

    private AggregateValue aggregate(Function call,AggregateValue.Operation operation,CastExpression cast) throws SqlProblem {
        if (call.isUnique() || call.isEscaped() || call.isIgnoreNulls() || call.getKeep()!=null ||
                call.getAttribute()!=null || call.getOrderByElements()!=null || call.getNamedParameters()!=null)
            throw cursor.problem("AGGREGATE_MODIFIER_REQUIRED");
        List<? extends Expression> args=call.getParameters()==null?Collections.emptyList():call.getParameters();
        Expression input=args.size()==1?FunctionContracts.argument(call,0,cursor.position()):null;
        boolean wildcard=input!=null && input.getClass()==net.sf.jsqlparser.statement.select.AllColumns.class;
        if (call.isAllColumns() && (!args.isEmpty() && !wildcard))
            throw cursor.problem("AST_EXPRESSION_INCOMPLETE");
        boolean star=call.isAllColumns() || wildcard;
        if (!star && input==null) throw cursor.problem("AGGREGATE_INPUT_DOMAIN_REQUIRED");
        return aggregate(call.getMultipartName(),operation,cast,star,call.isDistinct(),star?null:input,null);
    }

    private Condition aggregateGuard(Expression expression,boolean window) throws SqlProblem {
        // Window predicates see grouped output rows. A guard column must
        // satisfy GROUP BY just like the argument or partition key.
        boolean previous=windowContext,priorWindow=windowArgument,priorAggregate=aggregateArgument;
        windowContext=false;
        windowArgument=window;
        aggregateArgument=!window;
        try {
            int at=cursor.position();
            Condition condition=predicate(expression);
            argumentSince(at,QueryContract.ArgumentRole.AGGREGATE_FILTER);
            return condition;
        } finally {
            aggregateArgument=priorAggregate;
            windowArgument=priorWindow;
            windowContext=previous;
        }
    }

    private AggregateValue aggregate(List<String> names,AggregateValue.Operation operation,CastExpression cast,
                                     boolean star,boolean distinct,Expression argument,Expression filter) throws SqlProblem {
        if (operation==null || names==null || names.isEmpty() || names.size()>2 ||
                names.stream().anyMatch(n->n==null || n.isEmpty()) || !star && argument==null)
            throw cursor.problem("AST_EXPRESSION_INCOMPLETE");
        boolean exact=operation==AggregateValue.Operation.SUM || operation==AggregateValue.Operation.AVG;
        if (exact && cast==null) throw cursor.problem("AGGREGATE_EXPLICIT_RESULT_REQUIRED");
        if (cast!=null) { cursor.openCast(cast); }
        int at=cursor.position();
        if (!aggregateContext || aggregateArgument || windowArgument) throw cursor.problem("AGGREGATE_SCOPE_REQUIRED");
        Token name=cursor.expect(names.get(0));
        if (names.size()==2) { cursor.expect("."); name=cursor.expect(names.get(1)); }
        Span slot=new Span(at,name.span.end);
        if (slot.end-slot.start!=String.join(".",names).length()) throw cursor.problem("FUNCTION_QUALIFIER_TRIVIA_REQUIRED");
        Token open=cursor.expect("(");
        if (!cursor.functionBoundary(name.span,open.span.start)) throw cursor.problem("FUNCTION_NAME_SESSION_REQUIRED");
        if (distinct) cursor.expect("DISTINCT");
        AggregateOperand operand=aggregateOperand(operation,star,distinct,argument,filter,false);
        SqlType type;
        if (cast!=null) {
            cursor.castAs();
            Span output=cursor.take().span;
            type=temporalBranchType(cast,output);
            if (type==null) {
                type=numericResult(cast,output,"AGGREGATE_RESULT_DOMAIN_REQUIRED");
            }
            casts.put(output,type);
        } else type=null;
        AggregateValue aggregate=checkedAggregate(names,operation,operand.input,distinct,type,relations.inputRows,at,
                operand.guard,operand.prefix,operand.argument,operand.guardEnd,false);
        aggregates.put(slot,aggregate);
        return aggregate;
    }

    private static boolean bitOperator(Expression e) {
        return e instanceof BitwiseAnd || e instanceof BitwiseOr || e instanceof BitwiseXor;
    }

    private boolean bitFunction(Expression e) {
        if (!(e instanceof Function) || from!=Dialect.ORACLE) return false;
        Function call=(Function)e;
        return FunctionContracts.simple(call,"BITAND");
    }

    private static final class ArithmeticFrame {
        final Expression owner,first,second;
        final ArithmeticValue.Op op;
        final int at;
        ArithmeticValue.Node left;
        Span name,separator;
        int opening=-1;

        ArithmeticFrame(Expression owner,ArithmeticValue.Op op,int at,Expression first,Expression second) {
            this.owner=owner;
            this.op=op;
            this.at=at;
            this.first=first;
            this.second=second;
        }
    }

    private ArithmeticFrame bitOperation(Expression expression,int at) throws SqlProblem {
        boolean function=bitFunction(expression);
        ArithmeticValue.Op op=expression instanceof BitwiseXor?ArithmeticValue.Op.BIT_XOR:
                expression instanceof BitwiseOr?ArithmeticValue.Op.BIT_OR:ArithmeticValue.Op.BIT_AND;
        boolean and=op==ArithmeticValue.Op.BIT_AND;
        if (!Rule.bitDialect(from) || !Rule.bitDialect(to) ||
                !and && (from==Dialect.ORACLE || to==Dialect.ORACLE) || from==Dialect.ORACLE && !function)
            throw cursor.problem("BITWISE_DIALECT_REQUIRED");
        Expression a,b;
        Span name=null;
        int opening=-1;
        if (function) {
            Function call=(Function)expression;
            if (call.getParameters()==null || call.getParameters().size()!=2) throw cursor.problem("BITWISE_ARGUMENT_REQUIRED");
            name=functionName(call,at);
            opening=cursor.expect("(").span.start;
            a=FunctionContracts.argument(call,0,cursor.position());
            b=FunctionContracts.argument(call,1,cursor.position());
        } else {
            if (cursor.index()>0) {
                Token prior=cursor.syntax.active.get(cursor.index()-1);
                if (cursor.syntax.is(prior,"(")) opening=prior.span.start;
            }
            BinaryExpression binary=(BinaryExpression)expression;
            a=binary.getLeftExpression();
            b=binary.getRightExpression();
        }
        // Compound operands require explicit grouping across precedence tables.
        if (a instanceof BinaryExpression || b instanceof BinaryExpression)
            throw cursor.problem("BITWISE_GROUPING_REQUIRED");
        if (a==null || b==null) throw cursor.problem("AST_EXPRESSION_INCOMPLETE");
        ArithmeticFrame frame=new ArithmeticFrame(expression,op,at,a,b);
        frame.name=name;
        frame.opening=opening;
        return frame;
    }

    // A selected ABS over a column or typed marker needs the operand's
    // provenance, not a folded constant. Use the same operator tree as an
    // enclosing arithmetic expression, preserving its intermediate checks.
    private boolean rangeFunction(Expression expression) throws SqlProblem {
        if (!(expression instanceof Function)) return false;
        Function call=(Function)expression;
        if (!FunctionContracts.isAbsolute(call,from) || call.getParameters()==null ||
                call.getParameters().size()!=1) return false;
        Expression input=cursor.syntax.ungroup(FunctionContracts.argument(call,0,cursor.position()),cursor.position());
        if (input instanceof CastExpression) {
            input=cursor.syntax.ungroup(((CastExpression)input).getLeftExpression(),cursor.position());
            if (input instanceof JdbcParameter) return true;
        }
        return input instanceof Column || arithmeticOperator(input)!=null || numericChoice(input) ||
                input instanceof Function && FunctionContracts.isAbsolute((Function)input,from);
    }

    private static ArithmeticValue.Op arithmeticOperator(Expression e) {
        if (e instanceof Addition) return ArithmeticValue.Op.ADD;
        if (e instanceof Subtraction) return ArithmeticValue.Op.SUBTRACT;
        if (e instanceof Multiplication) return ArithmeticValue.Op.MULTIPLY;
        return null;
    }
    private ArithmeticFrame arithmeticFrame(Expression expr,int at) throws SqlProblem {
        if (expr instanceof Parenthesis) {
            cursor.expect("(");
            return new ArithmeticFrame(expr,null,at,((Parenthesis)expr).getExpression(),null);
        }
        if (expr instanceof SignedExpression) {
            SignedExpression signed=(SignedExpression)expr;
            if (signed.getSign()!='-' && signed.getSign()!='+') throw cursor.problem("SIGNED_VALUE_RANGE_REQUIRED");
            boolean negative=signed.getSign()=='-';
            cursor.expect(negative?"-":"+");
            return new ArithmeticFrame(expr,negative?ArithmeticValue.Op.NEGATIVE:ArithmeticValue.Op.POSITIVE,
                    at,signed.getExpression(),null);
        }
        if (bitOperator(expr) || bitFunction(expr)) return bitOperation(expr,at);
        if (expr instanceof Function && FunctionContracts.isAbsolute((Function)expr,from)) {
            Function call=(Function)expr;
            if (call.getParameters()==null || call.getParameters().size()!=1)
                throw cursor.problem("FUNCTION_OVERLOAD_EVIDENCE_REQUIRED");
            ArithmeticFrame frame=new ArithmeticFrame(call,ArithmeticValue.Op.ABSOLUTE,at,FunctionContracts.argument(call,0,cursor.position()),null);
            frame.name=functionName(call,at);
            cursor.expect("(");
            frame.opening=cursor.position();
            return frame;
        }
        ArithmeticValue.Op op=arithmeticOperator(expr);
        if (op==null) return null;
        BinaryExpression e=(BinaryExpression)expr;
        if (e.getLeftExpression()==null || e.getRightExpression()==null) throw cursor.problem("AST_EXPRESSION_INCOMPLETE");
        if (bitOperator(e.getLeftExpression()) || bitOperator(e.getRightExpression()))
            throw cursor.problem("BITWISE_GROUPING_REQUIRED");
        return new ArithmeticFrame(expr,op,at,e.getLeftExpression(),e.getRightExpression());
    }

    private ArithmeticValue.Node arithmeticLeaf(Expression expr,int at) throws SqlProblem {
        if (expr instanceof LongValue)
            return ArithmeticValue.Node.input(Scalar.literal(read(expr).value,null),SqlType.signed(IntegerType.INTEGER),from,at);
        if (expr instanceof DoubleValue) {
            Scalar decimal=read(expr);
            int scale=decimal.value.scale(),precision=Math.max(scale,decimal.value.precision());
            return ArithmeticValue.Node.input(decimal,SqlType.decimal(from.decimalCast,precision,scale),from,at);
        }
        if (expr instanceof Column || expr instanceof CastExpression || expr instanceof ParenthesedSelect || numericChoice(expr)) {
            TypedValue input=numericOperand(expr);
            return ArithmeticValue.Node.input(input,input.type(),from,at);
        }
        throw cursor.problem("ARITHMETIC_OPERAND_DOMAIN_REQUIRED");
    }

    private ArithmeticValue.Node finishArithmetic(ArithmeticFrame frame,ArithmeticValue.Node value) throws SqlProblem {
        if (frame.owner instanceof Parenthesis) {
            cursor.expect(")");
            return value;
        }
        if (frame.owner instanceof Function) {
            if (frame.op==ArithmeticValue.Op.ABSOLUTE)
                queries.contract.arguments(frame.opening,cursor.previousEnd(),QueryContract.ArgumentRole.ABSOLUTE_INPUT,1);
            cursor.expect(")");
            List<SqlType> types=frame.left==null?Collections.singletonList(value.capacity):
                    Arrays.asList(frame.left.capacity,value.capacity);
            schema.requireBuiltin((Function)frame.owner,from,types,frame.at);
        }
        if (frame.second==null) {
            SqlType output=value.capacity;
            if (frame.op==ArithmeticValue.Op.ABSOLUTE) {
                if (output.integer==null) throw cursor.problem("FUNCTION_OVERLOAD_EVIDENCE_REQUIRED");
                output=SqlType.signed(FunctionContracts.absoluteType(from,output.integer,frame.at));
            }
            ArithmeticValue.Node unary=ArithmeticValue.Node.unary(frame.op,value,output,frame.at);
            if (frame.op==ArithmeticValue.Op.ABSOLUTE)
                functions.put(frame.name,new FunctionContracts.Invocation(Operation.ABSOLUTE,
                        Collections.singletonList(value.capacity),unary.capacity,unary.nulls));
            return unary;
        }
        ArithmeticValue.Node result=ArithmeticValue.Node.binary(frame.op,frame.left,value,from,frame.at,
                numericInputs(),cursor.syntax.profile.unsignedSubtraction());
        if (frame.op.bitwise()) bitMasks.add(new QueryContract.BitMask(result,frame.name,frame.separator,
                frame.at,cursor.previousEnd(),frame.opening));
        return result;
    }

    // Consume the original token order. Each pending operator owns its left
    // operand and separator until its right subtree is complete.
    private ArithmeticValue.Node arithmeticExpression(Expression expr,int depth) throws SqlProblem {
        Deque<ArithmeticFrame> pending=new ArrayDeque<>();
        for (;;) {
            cursor.checkOperand(expr,depth+pending.size());
            int at=cursor.position();
            ArithmeticFrame frame=arithmeticFrame(expr,at);
            if (frame!=null) {
                pending.push(frame);
                expr=frame.first;
                continue;
            }
            ArithmeticValue.Node value=arithmeticLeaf(expr,at);
            for (;;) {
                if (pending.isEmpty()) return value;
                frame=pending.peek();
                if (frame.second!=null && frame.left==null) {
                    frame.left=value;
                    String operator=frame.name!=null?",":frame.op.bitwise()?frame.op.operator(from):
                            ((BinaryExpression)frame.owner).getStringExpression();
                    frame.separator=cursor.expect(operator).span;
                    expr=frame.second;
                    break;
                }
                pending.pop();
                if ((pending.size()&63)==0) SqlSyntax.checkpoint(frame.at);
                value=finishArithmetic(frame,value);
            }
        }
    }

    Condition predicate(Expression expr) throws SqlProblem {
        if (expr==null) throw cursor.problem("AST_EXPRESSION_INCOMPLETE");
        flow.checkPredicateInputs(expr);
        try { return condition(expr,1,true); }
        catch (SqlProblem issue) { throw flow.explain(expr,issue); }
    }

    private Condition condition(Expression expr,int depth) throws SqlProblem {
        return condition(expr,depth,false);
    }

    private static final class PredicateFrame {
        final BinaryExpression binary;
        final int start;
        Condition left;
        final boolean acceptsTrue,negated;
        final int comparison,openingEnd;
        PredicateFrame(Expression expression,int start,boolean acceptsTrue,int comparison,int openingEnd) {
            this.binary=expression instanceof BinaryExpression?(BinaryExpression)expression:null;
            this.start=start;
            this.acceptsTrue=acceptsTrue;
            negated=expression instanceof NotExpression;
            this.comparison=comparison;
            this.openingEnd=openingEnd;
        }
        Condition.Op operation() { return binary instanceof AndExpression?Condition.Op.AND:Condition.Op.OR; }
    }

    // AND, OR and grouping preserve the enclosing truth context. Retain the
    // exact tree and evaluation order without using a Java frame per operator.
    private Condition condition(Expression expr,int depth,boolean acceptsTrue) throws SqlProblem {
        Deque<PredicateFrame> pending=null;
        for (;;) {
            cursor.checkOperand(expr,depth);
            int start=cursor.position();
            if (expr instanceof AndExpression || expr instanceof OrExpression ||
                    expr instanceof Parenthesis || expr instanceof NotExpression) {
                if (pending==null) pending=new ArrayDeque<>();
                Expression owner=expr;
                int openingEnd=-1;
                if (expr instanceof Parenthesis) {
                    cursor.expect("(");
                    expr=((Parenthesis)expr).getExpression();
                } else if (expr instanceof NotExpression) {
                    cursor.expect("NOT");
                    expr=((NotExpression)expr).getExpression();
                    if (from.has(Dialect.Feature.NULL_SAFE_EQUAL) && expr instanceof Parenthesis) {
                        openingEnd=cursor.expect("(").span.end;
                        expr=((Parenthesis)expr).getExpression();
                    }
                } else expr=((BinaryExpression)expr).getLeftExpression();
                pending.push(new PredicateFrame(owner,start,acceptsTrue,nullComparisons.size(),openingEnd));
                // NOT distinguishes UNKNOWN from FALSE even under WHERE.
                if (owner instanceof NotExpression) acceptsTrue=false;
                depth++;
                continue;
            }
            Condition result=readCondition(expr,depth,acceptsTrue).located(start);
            while (pending!=null && !pending.isEmpty()) {
                PredicateFrame frame=pending.peek();
                acceptsTrue=frame.acceptsTrue;
                if (frame.negated) result=negated(frame,result).located(frame.start);
                else if (frame.binary==null) cursor.expect(")");
                else if (frame.left==null) {
                    frame.left=result;
                    cursor.expect(frame.operation().name());
                    expr=frame.binary.getRightExpression();
                    break;
                } else result=Condition.logical(frame.operation(),frame.left,result).located(frame.start);
                pending.pop();
                depth--;
            }
            if (pending==null || pending.isEmpty()) return result;
        }
    }

    private Condition readCondition(Expression expr,int depth,boolean acceptsTrue) throws SqlProblem {
        if (expr instanceof ExistsExpression) {
            ExistsExpression exists=(ExistsExpression)expr;
            if (!(exists.getRightExpression() instanceof ParenthesedSelect)) throw cursor.problem("EXISTS_QUERY_REQUIRED");
            if (exists.isNot()) cursor.expect("NOT");
            cursor.expect("EXISTS");
            QueryContract.Node query=subquery((ParenthesedSelect)exists.getRightExpression(),QueryReader.Use.EXISTS);
            return Condition.subquery(Condition.Op.EXISTS,null,query,exists.isNot());
        }
        if (expr instanceof IsBooleanExpression)
            return truthTest((IsBooleanExpression)expr,depth);
        if (expr instanceof IsNullExpression) {
            IsNullExpression test=(IsNullExpression)expr;
            Expression operand=test.getLeftExpression();
            Condition condition;
            if (FormattedTimestamp.recognizes(operand,from,relations,schema,cursor.position())) {
                int before=columnReads;
                condition=Condition.formattedNullTest(test.isNot(),FormattedTimestamp.read((Function)operand,this,formats));
                observeAccess(operand,before);
            } else {
                TypedValue input=predicateValue(operand);
                if (input.type()==SqlType.UNRESOLVED_COLUMN &&
                        (from.has(Dialect.Feature.EMPTY_IS_NULL)!=to.has(Dialect.Feature.EMPTY_IS_NULL) ||
                         from!=to && (from==Dialect.MARIADB || to==Dialect.MARIADB)))
                    throw cursor.problem("COLUMN_TYPE_OR_ORIGIN_REQUIRED");
                condition=Condition.test(test.isNot()?Condition.Op.IS_NOT_NULL:Condition.Op.IS_NULL,input,null);
            }
            cursor.expect("IS"); if (test.isNot()) cursor.expect("NOT"); cursor.expect("NULL");
            return condition;
        }
        if (expr instanceof Between) {
            Between range=(Between)expr;
            boolean binary=explicitCollation(range.getLeftExpression());
            TypedValue value=predicateOperand(range.getLeftExpression(),depth,binary,QueryContract.ArgumentRole.BETWEEN_INPUT,0);
            if (range.isNot()) cursor.expect("NOT");
            cursor.expect("BETWEEN");
            TypedValue lower=predicateOperand(range.getBetweenExpressionStart(),depth,binary,QueryContract.ArgumentRole.BETWEEN_LOWER,0);
            cursor.expect("AND");
            TypedValue upper=predicateOperand(range.getBetweenExpressionEnd(),depth,binary,QueryContract.ArgumentRole.BETWEEN_UPPER,0);
            List<TypedValue> operands=Arrays.asList(value,lower,upper);
            if (!binary) verifyComparable(operands,Arrays.asList(range.getLeftExpression(),range.getBetweenExpressionStart(),range.getBetweenExpressionEnd()));
            return Condition.compareMany(Condition.Op.BETWEEN,operands.get(0),operands.subList(1,3),range.isNot());
        }
        JsonPresence presence=JsonPresence.read(expr,this,schema);
        if (presence!=null) {
            jsonPredicates.add(presence);
            return Condition.presence(presence);
        }
        if (expr instanceof LikeExpression) return like((LikeExpression)expr,depth);
        if (expr instanceof InExpression) {
            InExpression list=(InExpression)expr;
            if (list.isGlobal()) throw cursor.problem("IN_RELATION_CONTRACT_REQUIRED");
            if (list.getRightExpression() instanceof ParenthesedSelect) {
                TypedValue input=predicateOperand(list.getLeftExpression(),depth,false,QueryContract.ArgumentRole.IN_INPUT,0);
                if (list.isNot()) cursor.expect("NOT");
                cursor.expect("IN");
                QueryContract.Node query=subquery((ParenthesedSelect)list.getRightExpression(),QueryReader.Use.MEMBERSHIP);
                QueryContract.Column projected=QueryContract.singleProjection(query);
                if (input.type()!=null && input.type().verifiedVarchar()) {
                    // Independent SELECT scopes: neither an outer collation nor
                    // an equal spelling can certify the inner projection.
                    for (TypedValue value:Arrays.asList(input,projected))
                        if (!value.portableBinaryOrder() || !value.printableKey() ||
                                value.nullability()==TypedValue.Nullability.UNKNOWN)
                            throw cursor.problem("TEXT_COMPARISON_COLLATION_REQUIRED");
                    requireComparable(Arrays.asList(input,projected));
                } else if (input.type()!=null && (input.type().temporal() || input.type().decodedBinary()) ||
                        input.provenCastResult() && projected.provenCastResult())
                    requireComparable(Arrays.asList(input,projected));
                else {
                    numericProjection(projected);
                    requireComparable(Arrays.asList(input,projected),false,false,"IN_QUERY_TYPE_PROMOTION_REQUIRED");
                }
                return Condition.subquery(Condition.Op.IN_QUERY,input,query,list.isNot());
            }
            if (!(list.getRightExpression() instanceof ParenthesedExpressionList<?>)) throw cursor.problem("IN_RELATION_CONTRACT_REQUIRED");
            ParenthesedExpressionList<?> values=(ParenthesedExpressionList<?>)list.getRightExpression();
            if (values.isEmpty()) throw cursor.problem("IN_EMPTY_LIST");
            if (values.size()>1000 && (from==Dialect.ORACLE || to==Dialect.ORACLE || from==Dialect.TIBERO || to==Dialect.TIBERO))
                throw cursor.problem("IN_CAPACITY_PROFILE_REQUIRED");
            List<Expression> expressions=new ArrayList<>();
            expressions.add(list.getLeftExpression());
            List<TypedValue> operands=new ArrayList<>();
            boolean binary=explicitCollation(list.getLeftExpression());
            operands.add(predicateOperand(list.getLeftExpression(),depth,binary,QueryContract.ArgumentRole.IN_INPUT,0));
            if (list.isNot()) cursor.expect("NOT");
            cursor.expect("IN"); cursor.expect("(");
            for (Object item:values) {
                if (operands.size()>1) cursor.expect(",");
                Expression candidate=SqlSyntax.astPart(item,Expression.class,cursor.position());
                expressions.add(candidate);
                operands.add(predicateOperand(candidate,depth,binary,QueryContract.ArgumentRole.IN_MEMBER,operands.size()));
            }
            cursor.expect(")");
            // NULL in a positive membership list cannot match a known non-null key.
            boolean membership=acceptsTrue && !list.isNot() &&
                    operands.get(0).nullability()==TypedValue.Nullability.NOT_NULL;
            if (!binary) verifyComparable(operands,expressions,membership);
            return Condition.compareMany(Condition.Op.IN,operands.get(0),operands.subList(1,operands.size()),list.isNot());
        }
        if (expr instanceof IsDistinctExpression) return distinct((IsDistinctExpression)expr);
        if (!(expr instanceof ComparisonOperator)) throw cursor.problem("PREDICATE_RULE_REQUIRED");
        ComparisonOperator cmp=(ComparisonOperator)expr;
        String operator=cmp.getStringExpression();
        Condition.Op op;
        switch (operator) {
            case "=": op=Condition.Op.EQ; break;
            case "!=": case "<>": op=Condition.Op.NE; break;
            case "<": op=Condition.Op.LT; break;
            case "<=": op=Condition.Op.LE; break;
            case ">": op=Condition.Op.GT; break;
            case ">=": op=Condition.Op.GE; break;
            default: throw cursor.problem("COMPARISON_RULE_REQUIRED");
        }
        boolean reversed=cmp.getLeftExpression() instanceof LongValue;
        Expression branch=reversed?cmp.getRightExpression():cmp.getLeftExpression();
        Expression threshold=reversed?cmp.getLeftExpression():cmp.getRightExpression();
        if (threshold instanceof LongValue) {
            if (from.has(Dialect.Feature.DECODE) && branch instanceof Function) {
                Function call=(Function)branch;
                if (FunctionContracts.simple(call,"DECODE") && call.getParameters()!=null && call.getParameters().size()==4)
                    return decode(call,branchTest(FunctionContracts.argument(call,2,cursor.position()),FunctionContracts.argument(call,3,cursor.position()),
                            (LongValue)threshold,op,operator,reversed));
            } else if (branch instanceof CaseExpression) {
                CaseExpression choice=(CaseExpression)branch;
                if (choice.getSwitchExpression()==null && choice.getWhenClauses()!=null && choice.getWhenClauses().size()==1) {
                    WhenClause clause=cursor.branch(choice,0);
                    BranchTest test=branchTest(clause.getThenExpression(),
                            choice.getElseExpression(),(LongValue)threshold,op,operator,reversed);
                    if (test!=null) return caseTruth(clause,test,depth);
                }
            }
        }
        int leftStart=cursor.position();
        int leftIndex=cursor.index();
        boolean binary=explicitCollation(cmp.getLeftExpression()) || explicitCollation(cmp.getRightExpression());
        TypedValue left=comparisonOperand(cmp.getLeftExpression(),depth,binary);
        int leftEnd=cursor.index();
        if (cmp.getOldOracleJoinSyntax()==SupportsOldOracleJoinSyntax.ORACLE_JOIN_RIGHT) {
            if (relations==null) throw cursor.problem("LEGACY_JOIN_SCOPE_REQUIRED");
            relations.outerMarker(cursor,left);
        }
        int start=cursor.position();
        if (op==Condition.Op.EQ && from.has(Dialect.Feature.NULL_SAFE_EQUAL) && cursor.at("<") && cursor.syntax.sql.startsWith("<=>",start)) {
            cursor.expect("<"); cursor.expect("="); cursor.expect(">");
            Span marker=new Span(start,cursor.previousEnd());
            considerIdentityCast(cmp.getLeftExpression(),left,leftIndex,leftEnd);
            TypedValue right=predicateValue(cmp.getRightExpression());
            return nullComparison(cmp,left,right,false,NullComparison.Style.SPACESHIP,empty(leftStart),marker,empty(cursor.previousEnd()));
        }
        cursor.comparisonOperator(operator);
        int rightStart=cursor.index();
        TypedValue right=comparisonOperand(cmp.getRightExpression(),depth,binary);
        if (cmp.getOldOracleJoinSyntax()==SupportsOldOracleJoinSyntax.ORACLE_JOIN_LEFT) {
            if (relations==null) throw cursor.problem("LEGACY_JOIN_SCOPE_REQUIRED");
            relations.outerMarker(cursor,right);
        }
        List<TypedValue> operands=Arrays.asList(left,right);
        if (!binary && !normalizeComparison(operands,Arrays.asList(cmp.getLeftExpression(),cmp.getRightExpression())))
            requireComparable(operands,acceptsTrue && op==Condition.Op.EQ &&
                (left.nullability()==TypedValue.Nullability.NOT_NULL || right.nullability()==TypedValue.Nullability.NOT_NULL),true);
        considerIdentityCast(cmp.getLeftExpression(),left,leftIndex,leftEnd);
        considerIdentityCast(cmp.getRightExpression(),right,rightStart,cursor.index());
        Condition comparison=Condition.test(op,operands.get(0),operands.get(1));
        comparisons.put(new Span(start,start+operator.length()),comparison);
        return comparison;
    }

    private Condition truthTest(IsBooleanExpression test,int depth) throws SqlProblem {
        cursor.syntax.observe(SqlPlan.Feature.NATIVE_TRUTH_TEST);
        if (!DialectGrammar.nativeTruthTest(from)) throw cursor.problem("BOOLEAN_TEST_PROFILE_REQUIRED");
        int start=cursor.position();
        Condition operand=condition(test.getLeftExpression(),depth+1);
        Token is=cursor.expect("IS");
        if (test.isNot()) cursor.expect("NOT");
        Token value=cursor.expect(test.isTrue()?"TRUE":"FALSE");
        Span suffix=new Span(is.span.start,value.span.end);
        truthForms.add(new QueryContract.TruthForm(start,value.span.end,suffix,test.isTrue(),test.isNot()));
        if (!test.isTrue()) operand=Condition.logical(Condition.Op.NOT,operand,null);
        return Condition.logical(test.isNot()?Condition.Op.IS_NOT_TRUE:Condition.Op.IS_TRUE,operand,null);
    }

    private ClockValue clock(Expression input) throws SqlProblem {
        cursor.syntax.observe(SqlPlan.Feature.CLOCK);
        ClockValue value=ClockValue.read(input,this,schema);
        clocks.add(value);
        return value;
    }

    // The two possible numeric outcomes must partition the predicate into opposite
    // truth values. Neither the marker values nor their ordering imply polarity.
    private static final class BranchTest {
        final String match,other,threshold,operator;
        final boolean reversed,negated;

        BranchTest(LongValue match,LongValue other,LongValue threshold,String operator,boolean reversed,boolean negated) {
            this.match=match.getStringValue(); this.other=other.getStringValue();
            this.threshold=threshold.getStringValue(); this.operator=operator;
            this.reversed=reversed; this.negated=negated;
        }
    }

    private static BranchTest branchTest(Expression match,Expression other,LongValue threshold,
                                         Condition.Op op,String operator,boolean reversed) {
        if (!(match instanceof LongValue) || !(other instanceof LongValue)) return null;
        BigInteger yes=SqlSyntax.unsignedLiteral((LongValue)match),no=SqlSyntax.unsignedLiteral((LongValue)other);
        BigInteger limit=SqlSyntax.unsignedLiteral(threshold);
        if (yes==null || no==null || limit==null || yes.bitLength()>31 || no.bitLength()>31 || limit.bitLength()>31)
            return null;
        Scalar a=Scalar.literal(new BigDecimal(yes),null),b=Scalar.literal(new BigDecimal(no),null);
        Scalar value=Scalar.literal(new BigDecimal(limit),null);
        Condition.Truth onMatch=reversed?Condition.compare(op,value,a):Condition.compare(op,a,value);
        Condition.Truth otherwise=reversed?Condition.compare(op,value,b):Condition.compare(op,b,value);
        if (!(onMatch==Condition.Truth.TRUE && otherwise==Condition.Truth.FALSE ||
              onMatch==Condition.Truth.FALSE && otherwise==Condition.Truth.TRUE)) return null;
        return new BranchTest((LongValue)match,(LongValue)other,threshold,operator,reversed,onMatch==Condition.Truth.FALSE);
    }

    private void branchBoundary(BranchTest test,boolean before) throws SqlProblem {
        if (test.reversed!=before) return;
        if (before) cursor.expect(test.threshold);
        cursor.comparisonOperator(test.operator);
        if (!before) cursor.expect(test.threshold);
    }

    private Condition caseTruth(WhenClause clause,BranchTest test,int depth) throws SqlProblem {
        int start=cursor.position();
        branchBoundary(test,true);
        cursor.expect("CASE"); cursor.expect("WHEN");
        Condition condition=condition(clause.getWhenExpression(),depth+1);
        cursor.expect("THEN"); cursor.expect(test.match); cursor.expect("ELSE"); cursor.expect(test.other); cursor.expect("END");
        branchBoundary(test,false);
        truthForms.add(new QueryContract.TruthForm(start,cursor.previousEnd(),null,true,test.negated));
        return Condition.logical(test.negated?Condition.Op.IS_NOT_TRUE:Condition.Op.IS_TRUE,condition,null);
    }

    private TypedValue predicateOperand(Expression expression,int depth,boolean binary,
                                        QueryContract.ArgumentRole role,int ordinal) throws SqlProblem {
        int start=cursor.position();
        TypedValue operand=binary?comparisonOperand(expression,depth,true):predicateValue(expression);
        if (!cursor.syntax.bindings.isEmpty()) queries.contract.arguments(start,cursor.previousEnd(),role,ordinal);
        return operand;
    }

    private TypedValue comparisonValue(Expression expression) throws SqlProblem {
        // Comparisons consume an intermediate value, not a projected
        // JDBC result. Validate the complete operator tree (including
        // intermediate overflow) before applying comparison promotion.
        Expression inner=expression instanceof Parenthesis?
                cursor.syntax.groupedOperand(expression,cursor.position()).value:expression;
        return arithmeticOperator(inner)!=null || numericChoice(expression)?
                numericOperand(expression):outputValue(expression);
    }

    private TypedValue predicateValue(Expression expression) throws SqlProblem {
        int first=cursor.index();
        TypedValue result=comparisonOperand(expression,0,false);
        considerIdentityCast(expression,result,first,cursor.index());
        return result;
    }

    private void considerIdentityCast(Expression expression,TypedValue result,int first,int end) {
        if (from==to || !(result instanceof Scalar) ||
                !(expression instanceof CastExpression || expression instanceof Parenthesis)) return;
        List<Token> tokens=cursor.syntax.active;
        if (first<0 || end>tokens.size()) return;
        Scalar scalar=(Scalar)result;
        if (scalar.field==null || scalar.type==null || !scalar.type.sameNumericDomain(scalar.field.type) ||
                scalar.nullability()!=scalar.field.nullability) return;
        // Resolve the entire chain before dropping any layer. A narrowing cast
        // followed by a widening cast may end in the original domain.
        List<int[]> layers=new ArrayList<>();
        while (true) {
            while (expression instanceof Parenthesis && end-first>=3 && cursor.syntax.is(tokens.get(first),"(")
                    && cursor.syntax.is(tokens.get(end-1),")")) {
                first++; end--;
                expression=((Parenthesis)expression).getExpression();
            }
            if (!(expression instanceof CastExpression)) break;
            CastExpression cast=(CastExpression)expression;
            boolean postfix=!cast.isUseCastKeyword();
            if (end-first<(postfix?3:6) || postfix && from!=Dialect.POSTGRESQL) return;
            int as=end-(postfix?2:3);
            int operand=first+(postfix?0:2);
            while (as>operand && !cursor.syntax.is(tokens.get(as),postfix?"::":"AS")) as--;
            if (as<=operand) return;
            SqlType type=casts.get(tokens.get(as+1).span);
            if (type==null || !type.sameNumericDomain(scalar.field.type)) return;
            layers.add(new int[]{first,as,end,postfix?1:0});
            first=operand;
            end=as;
            expression=cast.getLeftExpression();
        }
        if (!(expression instanceof Column)) return;
        // Domain equality was proved for every layer. A retained wrapper
        // (portable syntax or attached trivia) does not own the operand.
        for (int[] layer:layers)
            omitIdentityLayer(tokens,scalar,layer[0],layer[1],layer[2],layer[3]!=0);
    }

    private void omitIdentityLayer(List<Token> tokens,Scalar scalar,int first,int as,int end,boolean postfix) {
        Span typeToken=tokens.get(as+1).span;
        SqlType castType=casts.get(typeToken);
        String sql=cursor.syntax.sql,type=typeToken.in(sql);
        if (!postfix && (castType.integer==null?to.decimalCast(type):IntegerType.resolve(to,type)==castType.integer)) return;
        int start=tokens.get(first).span.start,finish=tokens.get(end-1).span.end;
        if (finish<sql.length() && Character.isJavaIdentifierPart(sql.codePointAt(finish))) return;
        // Only discard horizontal whitespace between the tokens consumed by this cast.
        for (int i=as+1;i<end;i++)
            if (!horizontalGap(sql,tokens.get(i-1).span.end,tokens.get(i).span.start)) return;
        Span prefix=new Span(start,postfix?start:tokens.get(first+1).span.end);
        Span separator=tokens.get(as).span;
        Span close=postfix?new Span(finish,finish):tokens.get(end-1).span;
        if (postfix) {
            if (!cursor.omitPostfix(prefix,separator,close)) return;
        } else if (!horizontalGap(sql,tokens.get(first).span.end,tokens.get(first+1).span.start)) return;
        casts.remove(typeToken);
        predicateCasts.add(new QueryContract.PredicateCast(prefix,separator,typeToken,close,scalar,castType));
    }

    private static boolean horizontalGap(String sql,int start,int end) {
        for (int i=start;i<end;i++) if (sql.charAt(i)!=' ' && sql.charAt(i)!='\t') return false;
        return true;
    }

    private Condition negated(PredicateFrame frame,Condition child) throws SqlProblem {
        if (frame.openingEnd>=0) {
            Token close=cursor.expect(")");
            int index=frame.comparison;
            if (nullComparisons.size()==index+1 && child==nullComparisons.get(index).equality) {
                NullComparison comparison=nullComparisons.get(index);
                NullComparison negation=new NullComparison(child,true,comparison.style,new Span(frame.start,frame.openingEnd),
                        comparison.operator,close.span);
                nullComparisons.set(index,negation);
                return negation.condition();
            }
        }
        return Condition.logical(Condition.Op.NOT,child,null);
    }

    private Condition distinct(IsDistinctExpression expression) throws SqlProblem {
        int first=cursor.position();
        if (NullComparison.style(cursor.syntax.profile,first)!=NullComparison.Style.DISTINCT)
            throw cursor.problem("NULL_COMPARISON_PROFILE_REQUIRED");
        TypedValue left=predicateValue(expression.getLeftExpression());
        int start=cursor.expect("IS").span.start;
        if (expression.isNot()) cursor.expect("NOT");
        cursor.expect("DISTINCT");
        Span marker=new Span(start,cursor.expect("FROM").span.end);
        TypedValue right=predicateValue(expression.getRightExpression());
        return nullComparison(expression,left,right,!expression.isNot(),NullComparison.Style.DISTINCT,empty(first),marker,empty(cursor.previousEnd()));
    }

    private Condition decode(Function call,BranchTest test) throws SqlProblem {
        int first=cursor.position();
        if (NullComparison.style(cursor.syntax.profile,first)!=NullComparison.Style.DECODE)
            throw cursor.problem("NULL_COMPARISON_PROFILE_REQUIRED");
        if (test==null) throw cursor.problem("NULL_COMPARISON_DECODE_REQUIRED");
        branchBoundary(test,true);
        cursor.expect("DECODE");
        Span prefix=new Span(first,cursor.expect("(").span.end);
        Expression firstInput=FunctionContracts.argument(call,0,cursor.position());
        TypedValue left=predicateValue(firstInput);
        Span marker=cursor.expect(",").span;
        Expression secondInput=FunctionContracts.argument(call,1,cursor.position());
        TypedValue right=predicateValue(secondInput);
        int end=cursor.expect(",").span.start;
        cursor.expect(test.match); cursor.expect(","); cursor.expect(test.other); cursor.expect(")");
        branchBoundary(test,false);
        Span suffix=new Span(end,cursor.previousEnd());
        return recordNullComparison(left,right,firstInput,secondInput,test.negated,NullComparison.Style.DECODE,prefix,marker,suffix);
    }

    private boolean explicitCollation(Expression expression) throws SqlProblem {
        expression=cursor.syntax.ungroup(expression,cursor.position());
        return expression instanceof CollateExpression;
    }

    private TypedValue comparisonOperand(Expression expression,int depth,boolean binary) throws SqlProblem {
        int before=columnReads;
        TypedValue result=binary?binaryComparisonOperand(expression,depth):comparisonValue(expression);
        observeAccess(expression,before);
        return result;
    }

    // Source access advice only. A wrapper around a literal or bind does not
    // transform a column. Each subquery owns its own expression reader.
    private void observeAccess(Expression expression,int before) throws SqlProblem {
        if (before!=columnReads && !(cursor.syntax.ungroup(expression,cursor.position()) instanceof Column))
            cursor.syntax.observe(SqlPlan.Feature.COLUMN_EXPRESSION_PREDICATE);
    }

    private TypedValue binaryComparisonOperand(Expression expression,int depth) throws SqlProblem {
        int at=cursor.position();
        TextBranches outer=branches;
        branches=new TextBranches();
        try {
            List<TextValue> choices=branches.finish(collatedOperand(expression,depth+1),at);
            for (TextValue value:choices) requireBinaryOrder(value,at);
            return TextValue.comparisonChoices(choices);
        } finally {
            branches=outer;
        }
    }

    private void requireBinaryOrder(TextValue operand,int at) throws SqlProblem {
        if (operand.nullability()==TypedValue.Nullability.NULL_ONLY || operand.printableKey()) return;
        // UTF-8 byte order agrees with scalar order. PAD SPACE also requires every
        // continuation of a shorter prefix to sort at or above the padding character.
        boolean ascii=from==Dialect.SQLSERVER || to==Dialect.SQLSERVER;
        if (operand.value==null || operand.value.endsWith(" ") ||
                operand.value.codePoints().anyMatch(c->c<32 || ascii && c>126))
            throw new SqlProblem("TEXT_COMPARISON_COLLATION_REQUIRED",at);
    }

    private TextValue collatedOperand(Expression operand,int depth) throws SqlProblem {
        cursor.checkOperand(operand,depth);
        if (operand instanceof Parenthesis) {
            cursor.expect("(");
            TextValue value=collatedOperand(((Parenthesis)operand).getExpression(),depth+1);
            cursor.expect(")");
            return value;
        }
        if (!(operand instanceof CollateExpression)) return text(operand,depth,true);
        CollateExpression collate=(CollateExpression)operand;
        TextValue value=text(collate.getLeftExpression(),depth+1,true);
        cursor.expect("COLLATE");
        Token token=cursor.take();
        String raw=token.span.in(cursor.syntax.sql);
        if (!cursor.syntax.parserCollationName(raw).equals(collate.getCollate()) ||
                !FunctionContracts.isBinaryCollation(raw,from) &&
                        !raw.equals(FunctionContracts.patternCollation(cursor.syntax.profile)))
            throw new SqlProblem("TEXT_COLLATION_EVIDENCE_REQUIRED",token.span.start);
        if (FunctionContracts.binaryCollation(to)==null && !FunctionContracts.utf8PatternDialect(to))
            throw new SqlProblem("TEXT_COLLATION_TARGET_REQUIRED",token.span.start);
        if ((FunctionContracts.utf8PatternDialect(from) || FunctionContracts.utf8PatternDialect(to)) &&
                value.op!=TextValue.Op.LITERAL && !value.printableKey())
            throw new SqlProblem("LIKE_COLLATION_EVIDENCE_REQUIRED",token.span.start);
        binaryCollations.add(token.span);
        return transformText(value,TextValue::withBinaryCollation);
    }

    private Condition like(LikeExpression like,int depth) throws SqlProblem {
        int at=cursor.position();
        if (like.getLikeKeyWord()==LikeExpression.KeyWord.ILIKE || like.isUseBinary())
            throw cursor.problem("LIKE_COLLATION_EVIDENCE_REQUIRED");
        TextBranches outer=branches;
        branches=new TextBranches();
        try {
            return likeBranches(like,depth,at);
        } finally {
            branches=outer;
        }
    }

    private Condition likeBranches(LikeExpression like,int depth,int at) throws SqlProblem {
        int operandStart=cursor.position();
        TextValue input=collatedOperand(like.getLeftExpression(),depth+1);
        argumentSince(operandStart,QueryContract.ArgumentRole.LIKE_INPUT);
        if (like.isNot()) cursor.expect("NOT");
        LikeExpression.KeyWord keyword=like.getLikeKeyWord();
        boolean regex=keyword==LikeExpression.KeyWord.REGEXP || keyword==LikeExpression.KeyWord.RLIKE;
        if (regex && (from!=Dialect.MYSQL && from!=Dialect.MARIADB ||
                !(like.getRightExpression() instanceof StringValue) || like.getEscape()!=null))
            throw cursor.problem("REGEXP_PATTERN_DOMAIN_REQUIRED");
        Span operator=cursor.expect(regex?keyword.name():"LIKE").span;
        int patternStart=cursor.position();
        TextValue expression=collatedOperand(like.getRightExpression(),depth+1);
        Span pattern=new Span(patternStart,cursor.previousEnd());
        TextValue physicalPattern=expression;
        String translated=null;
        TextPattern.DigitSearch sourceRegex=null;
        if (regex) {
            if (expression.op!=TextValue.Op.LITERAL || !pattern.in(cursor.syntax.sql).equals("'"+expression.value+"'"))
                throw new SqlProblem("REGEXP_PATTERN_DOMAIN_REQUIRED",patternStart);
            sourceRegex=new TextPattern.DigitSearch(expression.value,patternStart);
            translated=sourceRegex.like();
            expression=TextValue.literal(translated);
        }
        patternPredicates.add(new TextPattern.Predicate(operator,pattern,translated,input,physicalPattern));
        queries.contract.arguments(patternStart,cursor.previousEnd(),QueryContract.ArgumentRole.LIKE_PATTERN);
        Character escape=null;
        if (like.getEscape()!=null) {
            cursor.expect("ESCAPE");
            int escapeAt=cursor.position();
            TextValue marker=text(like.getEscape(),depth+1);
            if (marker.op!=TextValue.Op.LITERAL || marker.value==null || !marker.value.matches("[!~^#]"))
                throw new SqlProblem("LIKE_ESCAPE_CONTRACT_REQUIRED",escapeAt);
            escape=marker.value.charAt(0);
        }
        List<List<TextValue>> rows=branches.combinations(Arrays.asList(input,expression),at);
        if (!branches.pending.isEmpty()) throw new SqlProblem("BIND_CHARACTER_DOMAIN_REQUIRED",at);
        return Condition.like(rows,escape,from,to,at,like.isNot(),sourceRegex);
    }

    private Condition nullComparison(BinaryExpression expr,TypedValue left,TypedValue right,boolean negated,NullComparison.Style style,
                                     Span prefix,Span marker,Span suffix) throws SqlProblem {
        return recordNullComparison(left,right,expr.getLeftExpression(),expr.getRightExpression(),negated,style,prefix,marker,suffix);
    }

    private Condition recordNullComparison(TypedValue a,TypedValue b,Expression leftExpr,Expression rightExpr,
                                           boolean negated,NullComparison.Style style,Span prefix,Span marker,Span suffix) throws SqlProblem {
        List<TypedValue> operands=Arrays.asList(a,b);
        if (!normalizeComparison(operands,Arrays.asList(leftExpr,rightExpr))) {
            a=operands.get(0);
            b=operands.get(1);
            SqlType type=a.type();
            if (type==null || !type.sameDomain(b.type()) || !a.safeToRepeat() || !b.safeToRepeat())
                throw cursor.problem("NULL_COMPARISON_OPERAND_REQUIRED");
            if (type.temporal()) {
                for (TypedValue value:Arrays.asList(a,b))
                    if (type.zone!=SqlType.Zone.NONE ||
                            !value.provenCivilInput())
                        throw cursor.problem("NULL_COMPARISON_OPERAND_REQUIRED");
            } else if (type.family==SqlType.Family.CHARACTER) {
                if (!type.verifiedVarchar() || !textEqualityIndependent(a,b) &&
                        !(a.portableBinaryOrder() && b.portableBinaryOrder()))
                    throw cursor.problem("TEXT_COMPARISON_COLLATION_REQUIRED");
            } else if (!type.knownNumericDomain(from)) throw cursor.problem("NULL_COMPARISON_OPERAND_REQUIRED");
        }
        NullComparison comparison=new NullComparison(Condition.nullSafeEqual(operands.get(0),operands.get(1)),negated,style,prefix,marker,suffix);
        nullComparisons.add(comparison);
        return comparison.condition();
    }

    private static boolean textEqualityIndependent(TypedValue a,TypedValue b) {
        // Distinct spellings may compare equal under case, accent or space folding.
        // Only compare relation ordinals inside a single predicate scope.
        if (a instanceof Scalar && b instanceof Scalar && ((Scalar)a).origin==Scalar.Origin.COLUMN &&
                ((Scalar)a).same((Scalar)b)) return true;
        return a.nullability()==TypedValue.Nullability.NULL_ONLY || b.nullability()==TypedValue.Nullability.NULL_ONLY ||
                a.knownText()!=null && a.knownText().equals(b.knownText());
    }

    private static Span empty(int offset) { return new Span(offset,offset); }

    private QueryContract.Node subquery(ParenthesedSelect select,QueryReader.Use use) throws SqlProblem {
        if (aggregateContext) nestedQuery=true;
        return queries.query(select,ctes,relations,queryDepth+1,use,false);
    }
    private SubqueryValue scalarQuery(ParenthesedSelect select,boolean output) throws SqlProblem {
        QueryContract.Node node=subquery(select,QueryReader.Use.SCALAR);
        SubqueryValue result=new SubqueryValue(node,queries);
        // A projection can describe a possible multiple-row failure. A
        // consuming expression instead needs the scalar's post-read domain:
        // an empty subquery contributes SQL NULL, never its projected literal.
        TypedValue domain=output?result.output:result;
        if (!result.type().decodedBinary() && !domain.provenNonNumericColumn() && !domain.provenCastResult())
            numericProjection(result.output);
        return result;
    }

    private void numericProjection(QueryContract.Column projected) throws SqlProblem {
        SqlType type=projected.type();
        if (type==null || !type.knownNumericDomain(from)) throw cursor.problem("SUBQUERY_TYPE_EVIDENCE_REQUIRED");
    }

    private void requireComparable(List<? extends TypedValue> values) throws SqlProblem {
        requireComparable(values,false);
    }
    private void requireComparable(List<? extends TypedValue> values,boolean nullCannotMatch) throws SqlProblem {
        requireComparable(values,nullCannotMatch,false);
    }
    private void requireComparable(List<? extends TypedValue> values,boolean nullCannotMatch,
                                   boolean directComparison) throws SqlProblem {
        requireComparable(values,nullCannotMatch,directComparison,"COMPARISON_TYPE_OR_NULL_REQUIRED");
    }

    private void requireComparable(List<? extends TypedValue> values,boolean nullCannotMatch,
                                   boolean directComparison,String incompatible) throws SqlProblem {
        if (values.size()<2 || values.stream().anyMatch(Objects::isNull))
            throw cursor.problem("AST_EXPRESSION_INCOMPLETE");
        SqlType first=values.get(0).type();
        if (first!=null && first.family==SqlType.Family.CHARACTER &&
                !(first.verifiedVarchar() && values.stream().allMatch(TypedValue::portableBinaryOrder)) &&
                !(directComparison && first.verifiedVarchar() && values.size()==2 &&
                        textEqualityIndependent(values.get(0),values.get(1))))
            throw cursor.problem("TEXT_COMPARISON_COLLATION_REQUIRED");
        // Identical domains need no promotion. Mixed comparisons, including
        // BETWEEN and IN, must have an exact envelope on both directed ends.
        if (first==null) throw cursor.problem(incompatible);
        boolean same=values.stream().allMatch(v->first.sameDomain(v.type()) &&
                (!first.temporal() || v.provenCivilInput()));
        if (!same && !SqlType.exactComparison(values,from,to)) throw cursor.problem(incompatible);
        if (!nullCannotMatch && !cursor.syntax.standardNullComparison(to) &&
                values.stream().anyMatch(v->v.nullability()==TypedValue.Nullability.NULL_ONLY ||
                        v instanceof Scalar && ((Scalar)v).rawBind && v.nullability()!=TypedValue.Nullability.NOT_NULL))
            throw cursor.problem("COMPARISON_NULL_SESSION_REQUIRED");
    }
    private void verifyComparable(List<TypedValue> values,List<Expression> expressions) throws SqlProblem {
        verifyComparable(values,expressions,false);
    }
    private void verifyComparable(List<TypedValue> values,List<Expression> expressions,boolean nullCannotMatch) throws SqlProblem {
        // Bare NULL participates in three-valued evaluation, but contributes
        // no numeric width. Keep its original slot in the condition and IR.
        if (values.size()==expressions.size() && values.stream().anyMatch(Scalar::bareNull)) {
            List<TypedValue> payload=new ArrayList<>();
            List<Expression> terms=new ArrayList<>();
            boolean literals=true;
            for (int i=0;i<values.size();i++) {
                TypedValue value=values.get(i);
                Expression term=expressions.get(i);
                if (value==null) throw cursor.problem("AST_EXPRESSION_INCOMPLETE");
                if (Scalar.bareNull(value) && cursor.syntax.ungroup(term,cursor.position()) instanceof NullValue) continue;
                if (!integerToken(term,value)) {
                    literals=false;
                    if (value.type()==null || !value.type().knownNumericDomain(from) ||
                            !value.type().knownNumericDomain(to)) throw cursor.problem("COMPARISON_TYPE_OR_NULL_REQUIRED");
                }
                payload.add(value);
                terms.add(term);
            }
            if (payload.isEmpty()) throw cursor.problem("COMPARISON_TYPE_OR_NULL_REQUIRED");
            if (!cursor.syntax.standardNullComparison(to))
                throw cursor.problem("COMPARISON_NULL_SESSION_REQUIRED");
            if (literals) payload.replaceAll(v->Scalar.literal(v.knownNumber(),null));
            else if (payload.size()>1 && !normalizeComparison(payload,terms)) requireComparable(payload);
            for (int i=0,j=0;i<values.size();i++)
                if (!Scalar.bareNull(values.get(i))) values.set(i,payload.get(j++));
            return;
        }
        if (!normalizeComparison(values,expressions)) requireComparable(values,nullCannotMatch);
    }

    private boolean integerToken(Expression expression,TypedValue value) throws SqlProblem {
        if (expression instanceof Parenthesis) expression=cursor.syntax.ungroup(expression,cursor.position());
        if (!(expression instanceof LongValue || negativeInteger(expression)) ||
                !(value instanceof Scalar) || !((Scalar)value).constant()) return false;
        BigDecimal number=value.knownNumber();
        return number!=null && number.scale()==0 && number.precision()<=9;
    }

    private BigDecimal comparisonNumber(SqlType domain,TypedValue literal) {
        if (domain.integer!=null) return domain.integer.unsigned?null:domain.exactNumber(literal.knownNumber());
        if (domain.family!=SqlType.Family.EXACT_DECIMAL || !domain.knownNumericDomain(from) ||
                !domain.knownNumericDomain(to)) return null;
        // Require space for the whole integer promotion, even if the token is zero.
        int digits=Math.max(domain.precision-domain.scale,10)+domain.scale;
        if (!from.exactDecimal(digits,domain.scale) || !to.exactDecimal(digits,domain.scale)) return null;
        return domain.exactNumber(literal.knownNumber());
    }

    // Only an all-literal comparison skips subsequent domain checks. The standalone
    // SQL/JDBC return type of an integer token is never inferred from its peers.
    private boolean normalizeComparison(List<TypedValue> values,List<Expression> expressions) throws SqlProblem {
        if (values.size()!=expressions.size() || values.isEmpty()) return false;
        BitSet literals=new BitSet();
        SqlType domain=null;
        boolean mixed=false;
        for (int i=0;i<values.size();i++) {
            TypedValue value=values.get(i);
            if (value==null) return false;
            if (integerToken(expressions.get(i),value)) literals.set(i);
            else {
                SqlType type=value.type();
                if (type==null || !type.knownNumericDomain(from)) return false;
                if (domain!=null && !domain.sameNumericDomain(type)) mixed=true;
                domain=type;
            }
        }
        if (literals.isEmpty()) return false;
        if (domain==null) {
            values.replaceAll(v->Scalar.literal(v.knownNumber(),null));
            return true;
        }
        if (mixed) {
            // Retain each declared operand type. Only the otherwise untyped
            // integers use the common exact envelope of the other operands.
            List<TypedValue> typed=new ArrayList<>(values.size()-literals.cardinality());
            for (int i=0;i<values.size();i++) if (!literals.get(i)) typed.add(values.get(i));
            domain=SqlType.exactEnvelope(typed,from);
            if (domain==null || from!=to && !domain.sameNumericDomain(SqlType.exactEnvelope(typed,to))) return false;
        }
        List<Scalar> contextual=new ArrayList<>(literals.cardinality());
        for (int i=literals.nextSetBit(0);i>=0;i=literals.nextSetBit(i+1)) {
            BigDecimal number=comparisonNumber(domain,values.get(i));
            if (number==null) return false;
            contextual.add(Scalar.literal(number,domain));
        }
        int next=0;
        for (int i=literals.nextSetBit(0);i>=0;i=literals.nextSetBit(i+1)) values.set(i,contextual.get(next++));
        return false;
    }

    private void consumeDecimalDomain(SqlType domain) throws SqlProblem {
        cursor.decimalModifiers(domain);
        cursor.closeCast();
    }

    private Scalar exactCast(Scalar input,SqlType domain,int position) throws SqlProblem {
        boolean integer=domain!=null && domain.integer!=null;
        String missing=integer?"CAST_RANGE_OR_TYPE_REQUIRED":"CAST_VALUE_DOMAIN_REQUIRED";
        if (domain==null) throw NumericRange.castFailure("CAST_RANGE_OR_TYPE_REQUIRED",null,position,"TYPE");
        if (!input.constant() && input.nullability()!=TypedValue.Nullability.NULL_ONLY &&
                !domain.coversExact(input.type,from) && !input.fitsNumericRange(domain))
            throw NumericRange.castFailure(missing,domain,position,"DOMAIN");
        BigDecimal converted=null;
        if (input.value!=null) {
            try { converted=domain.exactNumber(input.value); }
            catch (ArithmeticException inexact) {
                throw NumericRange.castFailure(integer?missing:"DECIMAL_ROUNDING_REQUIRED",domain,position,"SCALE");
            }
            if (converted==null)
                throw NumericRange.castFailure(integer?missing:"DECIMAL_PRECISION_OVERFLOW",domain,position,
                        integer?"RANGE":"PRECISION");
        }
        return input.cast(domain,converted);
    }

    private static final class ScalarFrame {
        final Expression owner;
        final int at;
        final Operation operation;
        final List<Scalar> arguments;
        final int[] positions;
        int begin;
        boolean decimalConsumer;
        final Span name;
        ScalarFrame(Expression owner,int at,Operation operation,Span name) {
            this.name=name;
            this.owner=owner;
            this.at=at;
            this.operation=operation;
            arguments=operation==null?null:new ArrayList<>();
            positions=operation==null?null:new int[((Function)owner).getParameters().size()];
        }
    }

    // Consume unary wrappers and nested function arguments without borrowing
    // the JVM call stack. Each child uses the same statement depth budget.
    Scalar read(Expression expression) throws SqlProblem {
        Deque<ScalarFrame> stack=null;
        boolean bindCast=false;
        for (;;) {
            // A leaf does not add a nesting level.
            if (stack==null) cursor.requireOperand(expression);
            else cursor.checkOperand(expression,stack.size());
            int at=cursor.position();
            if (expression instanceof Parenthesis || expression instanceof SignedExpression ||
                    expression instanceof CastExpression || expression instanceof Function) {
                if (stack==null) stack=new ArrayDeque<>();
                ScalarFrame frame=expression instanceof Function?openScalarCall((Function)expression,at):
                        new ScalarFrame(expression,at,null,null);
                if (from==Dialect.SQLSERVER && expression instanceof CastExpression && !stack.isEmpty() &&
                        stack.peek().owner instanceof CastExpression) {
                    CastExpression parent=(CastExpression)stack.peek().owner;
                    frame.decimalConsumer=parent.getColDataType()!=null && from.decimalCast(parent.getColDataType().getDataType());
                }
                stack.push(frame);
                if (expression instanceof Parenthesis) {
                    cursor.expect("(");
                    expression=((Parenthesis)expression).getExpression();
                } else if (expression instanceof SignedExpression) {
                    SignedExpression signed=(SignedExpression)expression;
                    if (signed.getSign()!='+' && signed.getSign()!='-') throw cursor.problem("SIGNED_VALUE_RANGE_REQUIRED");
                    cursor.expect(Character.toString(signed.getSign()));
                    expression=signed.getExpression();
                    bindCast=false;
                } else if (expression instanceof CastExpression) {
                    CastExpression cast=(CastExpression)expression;
                    cursor.openCast(cast);
                    frame.begin=cursor.position();
                    expression=cast.getLeftExpression();
                    bindCast=true;
                } else {
                    frame.begin=cursor.position();
                    expression=SqlSyntax.astAt(((Function)expression).getParameters(),0,Expression.class,frame.begin);
                    bindCast=false;
                }
                continue;
            }
            Scalar value=scalarLeaf(expression,at,bindCast);
            while (stack!=null && !stack.isEmpty()) {
                ScalarFrame frame=stack.peek();
                if (frame.owner instanceof Parenthesis) cursor.expect(")");
                else if (frame.owner instanceof SignedExpression)
                    value=signedValue((SignedExpression)frame.owner,value,frame.at);
                else if (frame.owner instanceof CastExpression)
                    value=closeScalarCast(frame,value);
                else {
                    Function call=(Function)frame.owner;
                    frame.positions[frame.arguments.size()]=frame.begin;
                    frame.arguments.add(value);
                    int ordinal=frame.arguments.size();
                    queries.contract.arguments(frame.begin,cursor.previousEnd(),frame.operation==Operation.ABSOLUTE?
                            QueryContract.ArgumentRole.ABSOLUTE_INPUT:QueryContract.ArgumentRole.FALLBACK_INPUT,ordinal);
                    if (ordinal<call.getParameters().size()) {
                        cursor.expect(",");
                        frame.begin=cursor.position();
                        expression=SqlSyntax.astAt(call.getParameters(),ordinal,Expression.class,frame.begin);
                        bindCast=false;
                        break;
                    }
                    cursor.expect(")");
                    value=closeScalarCall(call,frame);
                }
                stack.pop();
            }
            if (stack==null || stack.isEmpty()) return value;
        }
    }

    private static Scalar signedValue(SignedExpression signed,Scalar operand,int position) throws SqlProblem {
        if (!operand.constant() || operand.value==null) throw new SqlProblem("SIGNED_VALUE_RANGE_REQUIRED",position);
        BigDecimal number=signed.getSign()=='-'?operand.value.negate():operand.value;
        if (operand.type!=null && operand.type.integer!=null &&
                !operand.type.integer.accepts(number))
            throw new SqlProblem("INTEGER_OVERFLOW",position);
        return Scalar.literal(number,operand.type);
    }

    static final class LogicalCast implements TypedValue {
        final SqlType domain;
        final Boolean truth;
        final Span operand,name;
        LogicalCast(SqlType domain,Boolean truth,Span operand,Span name) {
            this.domain=domain;
            this.truth=truth;
            this.operand=operand;
            this.name=name;
        }
        @Override public SqlType type() { return domain; }
        @Override public Nullability nullability() { return truth==null?Nullability.NULL_ONLY:Nullability.NOT_NULL; }
        @Override public boolean safeToRepeat() { return true; }
        @Override public boolean sameValue(TypedValue other) {
            return other instanceof LogicalCast && Objects.equals(truth,((LogicalCast)other).truth);
        }
    }

    private LogicalCast logicalCast(CastExpression cast,SqlType domain) throws SqlProblem {
        if (SqlType.logicalResult(to)==null) throw cursor.problem("LOGICAL_RESULT_TARGET_REQUIRED");
        cursor.openCast(cast);
        Expression value=cast.getLeftExpression();
        cursor.requireOperand(value);
        Token token=cursor.take();
        String raw=token.span.in(cursor.syntax.sql);
        Boolean truth;
        if (value instanceof NullValue && Token.sameWord(raw,"NULL")) truth=null;
        else if (from==Dialect.SQLSERVER && value instanceof LongValue && ("0".equals(raw) || "1".equals(raw)))
            truth="1".equals(raw);
        else if (from==Dialect.POSTGRESQL && value instanceof Column && ((Column)value).getTable()==null &&
                (Token.sameWord(raw,"TRUE") || Token.sameWord(raw,"FALSE")))
            truth=Token.sameWord(raw,"TRUE");
        else throw new SqlProblem("LOGICAL_LITERAL_REQUIRED",token.span.start);
        cursor.castAs();
        Span name=cursor.expect(domain.nativeName).span;
        cursor.closeCast();
        LogicalCast result=new LogicalCast(domain,truth,token.span,name);
        queries.contract.logicalCasts.put(name,result);
        if (truth!=null) queries.contract.logicalCasts.put(token.span,result);
        return result;
    }

    // Recognize special values only in a floating CAST operand. Never
    // interpret arbitrary string data, column names or application binds.
    private static String exceptionalFloat(Expression value) {
        if (!(value instanceof StringValue)) return null;
        String literal=((StringValue)value).getValue();
        if (literal==null || literal.length()>64) return null;
        String text=literal.trim();
        int begin=text.startsWith("+") || text.startsWith("-")?1:0;
        String magnitude=text.substring(begin);
        if (Token.sameWord(magnitude,"NaN")) return "NAN";
        if (Token.sameWord(magnitude,"Infinity") || Token.sameWord(magnitude,"Inf"))
            return text.startsWith("-")?"NEGATIVE_INFINITY":"POSITIVE_INFINITY";
        return null;
    }

    private Scalar floatingCast(CastExpression cast,SqlType output) throws SqlProblem {
        cursor.openCast(cast);
        int at=cursor.position();
        Expression operand=cast.getLeftExpression();
        String exceptional=exceptionalFloat(operand);
        if (exceptional!=null)
            throw new SqlProblem("FLOAT_NONFINITE_CONTRACT_REQUIRED",at,exceptional,
                    "NONFINITE → CAST "+SqlType.evidence(output));
        Expression magnitude=operand instanceof SignedExpression?((SignedExpression)operand).getExpression():operand;
        Scalar input;
        if (operand instanceof JdbcParameter || operand instanceof Column)
            input=scalarLeaf(operand,at,true);
        else if (magnitude instanceof LongValue || magnitude instanceof DoubleValue || operand instanceof NullValue)
            input=read(operand);
        else throw cursor.problem("FLOAT_EXACT_INPUT_REQUIRED");
        if (input.nullability()!=TypedValue.Nullability.NULL_ONLY) {
            NumericRange range=input.exactInputRange(from);
            if (range!=null && operand instanceof SignedExpression && ((SignedExpression)operand).getSign()=='-' &&
                    range.exact()!=null && range.min.signum()==0)
                throw new SqlProblem("FLOAT_SIGNED_ZERO_REQUIRED",at,"NEGATIVE_ZERO",
                        input.inputEvidence()+" → CAST "+SqlType.evidence(output));
            if (range==null || !range.exactInBinary(output.precision==24))
                throw new SqlProblem("FLOAT_EXACT_INPUT_REQUIRED",at,"BINARY"+output.precision,
                        input.inputEvidence()+" → CAST "+SqlType.evidence(output));
        }
        cursor.castAs();
        if ("DOUBLE PRECISION".equals(output.nativeName)) {
            cursor.expect("DOUBLE");
            cursor.expect("PRECISION");
            if (!SqlType.binaryFloatProfile(to)) throw new SqlProblem("FLOAT_TARGET_DOMAIN_REQUIRED",at);
        } else {
            Span name=cursor.expect(output.nativeName).span;
            casts.put(name,output);
            Integer modifier=SqlType.floatModifier(cast.getColDataType());
            if (modifier!=null) {
                cursor.expect("(");
                if (!SqlType.modifier(cursor.take(),cursor.syntax.sql,modifier))
                    throw cursor.problem("FLOAT_PRECISION_REQUIRED");
                cursor.expect(")");
            }
        }
        cursor.closeCast();
        return input.cast(output,input.value);
    }

    Scalar rootConstant(CastExpression cast,String name,QueryContract contract) throws SqlProblem {
        ScalarFrame frame=new ScalarFrame(cast,cursor.position(),null,null);
        cursor.openCast(cast);
        frame.begin=cursor.position();
        Token token=cursor.expect(name);
        if (token.kind!=Token.Kind.WORD || token.span.start!=cursor.syntax.expressionOffset(cast.getLeftExpression(),-1))
            throw cursor.problem("HIERARCHY_RETURN_CONTRACT_REQUIRED");
        contract.rootConstants.add(token.span);
        return closeScalarCast(frame,Scalar.literal(BigDecimal.ONE,SqlType.signed(null)));
    }

    private Scalar closeScalarCast(ScalarFrame frame,Scalar input) throws SqlProblem {
        CastExpression cast=(CastExpression)frame.owner;
        int position=frame.at;
        cursor.castAs();
        Token nativeType=cursor.take();
        String spelling=nativeType.span.in(cursor.syntax.sql);
        SqlType.BoundedNumber bounded=SqlType.BoundedNumber.identify(spelling,from);
        if (bounded!=null) {
            if (!frame.decimalConsumer) throw new SqlProblem("BOUNDED_NUMBER_CONSUMER_REQUIRED",position);
            if (!bounded.contains(input,from))
                throw new SqlProblem("BOUNDED_NUMBER_EXACT_INPUT_REQUIRED",frame.begin,bounded.name(),
                        input.inputEvidence()+" → CAST "+bounded.name());
            cursor.closeCast();
            casts.put(nativeType.span,bounded.envelope);
            return exactCast(input,bounded.envelope,position);
        }
        if (from.decimalCast(spelling)) {
            SqlType domain=SqlType.declared(cast.getColDataType(),from);
            if (!domain.knownNumericDomain(from)) throw new SqlProblem("EXPLICIT_DECIMAL_DOMAIN_REQUIRED",position);
            consumeDecimalDomain(domain);
            casts.put(nativeType.span,domain);
            return exactCast(input,domain,position);
        }
        SqlType domain=SqlType.signed(IntegerType.resolve(from,spelling));
        Scalar converted=exactCast(input,domain,position);
        cursor.closeCast();
        casts.put(nativeType.span,domain);
        return converted;
    }

    private Scalar scalarLeaf(Expression expression,int position,boolean bindCast) throws SqlProblem {
        if (expression instanceof JdbcParameter && cursor.at("?")) {
            if (cursor.syntax.inferredBindings && !bindCast) throw cursor.problem("BIND_SQL_CAST_CONTEXT_REQUIRED");
            int ordinal=cursor.bindOrdinal((JdbcParameter)expression);
            BindContract contract=cursor.syntax.bindings.get(ordinal-1);
            if (contract==null || contract.jdbc==null) throw cursor.problem("BIND_TYPE_AND_NULLABILITY_REQUIRED");
            if (!(bindCast && contract.nullDecimal()) && (contract.domain==null || !contract.domain.knownNumericDomain(from) ||
                    !bindCast && (BindContract.fixedPoint(contract.jdbc) || contract.jdbc==java.sql.JDBCType.TINYINT)))
                throw cursor.problem("BIND_VALUE_DOMAIN_REQUIRED");
            cursor.take();
            cursor.bindCount++;
            return Scalar.bound(contract,ordinal);
        }
        if (expression instanceof NullValue) { cursor.expect("NULL"); return Scalar.sqlNull(null); }
        if (expression instanceof LongValue) {
            Token token=cursor.take();
            String digits=token.span.in(cursor.syntax.sql);
            if (token.kind!=Token.Kind.NUMBER || !digits.matches("[0-9]{1,20}")) throw new SqlProblem("INTEGER_VALUE_CONTRACT_REQUIRED",position);
            BigInteger n=new BigInteger(digits);
            if (!n.equals(SqlSyntax.unsignedLiteral((LongValue)expression))) throw new SqlProblem("LITERAL_SOURCE_MISMATCH",position);
            IntegerType type=null;
            if (from==Dialect.POSTGRESQL || from==Dialect.SQLSERVER) {
                if (IntegerType.INTEGER.contains(n)) type=IntegerType.INTEGER;
                else if (from==Dialect.POSTGRESQL && IntegerType.BIGINT.contains(n)) type=IntegerType.BIGINT;
            }
            return Scalar.literal(new BigDecimal(n),SqlType.signed(type));
        }
        if (expression instanceof DoubleValue) {
            Token token=cursor.take();
            String digits=token.span.in(cursor.syntax.sql);
            if (token.kind!=Token.Kind.NUMBER || !digits.matches("[0-9]{1,38}\\.[0-9]{1,38}"))
                throw cursor.problem("DECIMAL_LITERAL_PROFILE_REQUIRED");
            BigDecimal value=new BigDecimal(digits);
            if (value.precision()>38 || digits.length()-1>38) throw cursor.problem("DECIMAL_LITERAL_PROFILE_REQUIRED");
            return Scalar.literal(value,null);
        }
        if (expression instanceof net.sf.jsqlparser.schema.Column) {
            net.sf.jsqlparser.schema.Column column=(net.sf.jsqlparser.schema.Column)expression;
            if (column.getTable()==null && !clauseAliases.isEmpty() &&
                    clauseAliases.contains(SchemaCatalog.identifier(column.getColumnName(),from)))
                throw cursor.problem("GROUP_ALIAS_CONTEXT_REQUIRED");
            Scalar value=relations.column(column,this,position);
            requireNumericColumn(value,position);
            return value;
        }
        throw new SqlProblem("EXPRESSION_TYPE_REQUIRED",position);
    }

    void requireNumericColumn(Scalar value,int position) throws SqlProblem {
        if (value==null || value.type==null || !value.type.knownNumericDomain(from))
            throw new SqlProblem("COLUMN_TYPE_RULE_MISSING",position);
        if (from!=to && value.type.needsFiniteEvidence(from) &&
                relations.physical(value,position) && !value.field.finite)
            throw new SqlProblem("NUMERIC_FINITE_DOMAIN_REQUIRED",position);
        recordColumn(value);
    }

    private int columnReads;

    private void recordColumn(Scalar value) {
        columnReads++;
        if (aggregateContext && !aggregateArgument) groupReferences.add(value);
        if (assignmentReads!=null && value.field!=null && (!joinedAssignment || value.relation==0))
            assignmentReads.add(value.field.name);
    }

    Token name(String spelling) throws SqlProblem {
        Token token=cursor.take();
        String raw=token.span.in(cursor.syntax.sql);
        if (!raw.equals(spelling)) throw new SqlProblem("IDENTIFIER_SOURCE_MISMATCH",token.span.start);
        names.put(token.span,SchemaCatalog.identifier(raw,from));
        return token;
    }

    void relationName(net.sf.jsqlparser.schema.Table table,List<String> identity) throws SqlProblem {
        if (table.getSchemaName()!=null) {
            objectName(table.getSchemaName(),identity.get(0));
            cursor.expect(".");
        } else if (identity.size()==2) {
            int start=cursor.position();
            Span insertion=new Span(start,start);
            if (queries.shadowsTable(ctes,identity.get(1),to)) requiredOwners.put(insertion,identity.get(0));
            else implicitOwners.put(insertion,identity);
        }
        objectName(table.getName(),identity.get(identity.size()-1));
    }

    void tableAlias(String spelling) throws SqlProblem {
        tableAliases.add(name(spelling).span);
    }

    void objectName(String spelling,String mapped) throws SqlProblem {
        Token token=name(spelling);
        if (!mapped.equals(names.put(token.span,mapped))) mappedNames.add(token.span);
    }

    private ScalarFrame openScalarCall(Function call,int position) throws SqlProblem {
        List<String> parts=FunctionContracts.requireName(call,position);
        Operation op=null;
        if (FunctionContracts.isAbsolute(call,from)) op=Operation.ABSOLUTE;
        if (FunctionContracts.firstNonNull(call,from)) op=Operation.FIRST_NON_NULL;
        if (op==null) {
            List<SqlType> parameters=new ArrayList<>();
            for (Expression expression:FunctionContracts.arguments(call,position))
                parameters.add(relations.argumentType(expression,position));
            SqlType argument=parameters.isEmpty()?null:parameters.get(0);
            String routine=schema.routineIssue(call,from,parameters);
            SqlProblem reason=routine.isEmpty()?FunctionContracts.unresolved(call,argument,from,to,position):new SqlProblem(routine,position);
            throw new SqlProblem(reason.getMessage(),position,SchemaCatalog.routineSubject(parts,from,parameters),reason.flow);
        }
        Span name=functionName(call,position);
        cursor.expect("(");
        if (call.getParameters()==null || call.getParameters().isEmpty()) throw cursor.problem("FUNCTION_OVERLOAD_EVIDENCE_REQUIRED");
        return new ScalarFrame(call,position,op,name);
    }

    private Scalar closeScalarCall(Function call,ScalarFrame frame) throws SqlProblem {
        List<Scalar> args=frame.arguments;
        int position=frame.at;
        List<SqlType> types=new ArrayList<>(args.size());
        for (Scalar value:args) types.add(value.type);
        schema.requireBuiltin(call,from,types,position);
        Scalar result=evaluateScalarCall(call,frame,args,position);
        functions.put(frame.name,new FunctionContracts.Invocation(frame.operation,types,result.type,result.nullability()));
        return result;
    }

    private Scalar evaluateScalarCall(Function call,ScalarFrame frame,List<Scalar> args,int position) throws SqlProblem {
        Scalar first=args.get(0);
        if (frame.operation==Operation.ABSOLUTE) {
            if (args.size()!=1 || first.type==null || first.type.integer==null || !first.constant())
                throw new SqlProblem("FUNCTION_OVERLOAD_EVIDENCE_REQUIRED",position);
            IntegerType type=FunctionContracts.absoluteType(from,first.type.integer,position);
            if (first.origin==Scalar.Origin.SQL_NULL) return Scalar.sqlNull(SqlType.signed(type));
            BigInteger value=FunctionContracts.absoluteValue(first.value.toBigIntegerExact(),type,position);
            return Scalar.literal(new BigDecimal(value),SqlType.signed(type));
        }
        boolean coalesce=FunctionContracts.simple(call,"COALESCE");
        SqlType output=coalesce?SqlType.exactEnvelope(args,from):first.type;
        if (args.size()<2 || !coalesce && args.size()!=2 || output==null || output.integer==null)
            throw new SqlProblem("FUNCTION_OVERLOAD_EVIDENCE_REQUIRED",position);
        for (int i=0;i<args.size();i++) {
            Scalar value=args.get(i);
            // Without an outer cast no widening or implicit result type is assumed.
            if (!value.constant() || !Scalar.bareNull(value) && !output.sameNumericDomain(value.type)) {
                int at=frame.positions[i];
                throw new SqlProblem("NULL_CHOICE_TYPE_OR_EVALUATION_REQUIRED",at)
                        .inArgument(at,"FALLBACK_INPUT",i+1,"");
            }
        }
        NullFallback selected=new NullFallback(args,output,from,position,coalesce,null,frame.positions);
        // Preserve the operands even when the consumer sees a folded literal.
        fallbackEvaluations.add(selected);
        if (selected.nullability()==TypedValue.Nullability.NULL_ONLY) return Scalar.sqlNull(output);
        if (selected.knownNumber()==null) throw new SqlProblem("NULL_CHOICE_RETURN_DOMAIN_REQUIRED",position);
        return Scalar.literal(selected.knownNumber(),output);
    }

    Span functionName(Function call,int position) throws SqlProblem {
        List<String> parts=FunctionContracts.requireName(call,position);
        if (parts.size()>3) throw cursor.problem("FUNCTION_QUALIFIER_REQUIRED");
        Token name=cursor.expect(parts.get(0));
        for (int i=1;i<parts.size();i++) { cursor.expect("."); name=cursor.expect(parts.get(i)); }
        Span span=new Span(position,name.span.end);
        if (span.end-span.start!=String.join(".",parts).length())
            throw new SqlProblem("FUNCTION_QUALIFIER_TRIVIA_REQUIRED",position);
        return span;
    }
}
