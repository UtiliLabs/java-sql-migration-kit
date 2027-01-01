package io.utililabs.jsm.sql;

import net.sf.jsqlparser.statement.select.OrderByElement;
import io.utililabs.jsm.source.Span;
import java.util.*;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.create.table.ColDataType;

/** Window evaluation over a typed partition and sort order. */
final class WindowValue implements TypedValue {
    enum Operation { AGGREGATE, RANK, DENSE_RANK, ROW_NUMBER, LAG, LEAD, FIRST_VALUE, LAST_VALUE }
    final Operation operation;
    final List<Scalar> partitions;
    private final BitSet binaryPartitions;
    final List<OrderKey> order;
    final TypedValue input;
    final TypedValue fallback;
    final List<Span> omittedDefault;
    final int offset;
    final Frame frame;
    private final SqlType output;
    final AggregateValue aggregate;
    private final long partitionLimit;
    private final TypedValue contributor,defaultValue;

    // A rank is injective only if its peer groups are singletons. Partition
    // resets prevent a global key even for ROW_NUMBER.
    boolean identifiesRow(List<QueryContract.Relation> inputs,Condition filter) {
        if (!partitions.isEmpty()) return false;
        if (operation==Operation.ROW_NUMBER) return true;
        if (operation!=Operation.RANK && operation!=Operation.DENSE_RANK) return false;
        List<Scalar> keys=new ArrayList<>(order.size());
        for (OrderKey key:order) {
            if (key.expression==null) return false;
            keys.add(key.expression);
        }
        return RelationScope.uniqueKeys(inputs,keys,filter);
    }
    private final boolean outside;
    private WindowValue(Operation operation,List<Scalar> partitions,BitSet binaryPartitions,List<OrderKey> order,TypedValue input,TypedValue fallback,
                        int offset,Frame frame,SqlType output,AggregateValue aggregate,long partitionLimit,List<Span> omittedDefault,
                        TypedValue contributor,TypedValue defaultValue) {
        this.defaultValue=defaultValue;
        this.contributor=contributor;
        this.omittedDefault=omittedDefault;
        this.aggregate=aggregate;
        this.partitionLimit=partitionLimit;
        this.binaryPartitions=binaryPartitions;
        outside=partitionLimit>0 && (operation==Operation.LAG || operation==Operation.LEAD?
                offset>=partitionLimit:frame!=null && frame.maximumRows(partitionLimit)==0);
        this.operation=operation; this.partitions=Collections.unmodifiableList(partitions); this.order=Collections.unmodifiableList(order);
        this.input=input; this.fallback=fallback; this.offset=offset; this.frame=frame; this.output=output;
    }
    /** Called after WHERE and join evidence is available. Never widen a
     * previously established partition bound or reuse a limit from another scope. */
    WindowValue restricted(long limit,Dialect dialect) {
        return restricted(limit,dialect,contributor,defaultValue,RowBounds.UNKNOWN);
    }

    WindowValue restricted(long limit,Dialect dialect,TypedValue surviving,TypedValue survivingDefault,
                           long contributionLimit) {
        if (limit==RowBounds.UNKNOWN || partitionLimit!=RowBounds.UNKNOWN && partitionLimit<=limit)
            limit=partitionLimit;
        AggregateValue narrowed=aggregate;
        if (aggregate!=null) {
            long frameRows=frame.maximumRows(limit);
            if (contributionLimit!=RowBounds.UNKNOWN)
                frameRows=frameRows==RowBounds.UNKNOWN?contributionLimit:Math.min(frameRows,contributionLimit);
            narrowed=aggregate.restrictRows(frameRows,dialect);
        }
        if (limit==partitionLimit && narrowed==aggregate && surviving==contributor && survivingDefault==defaultValue)
            return this;
        return new WindowValue(operation,partitions,binaryPartitions,order,input,fallback,offset,frame,output,narrowed,
                limit,omittedDefault,surviving,survivingDefault);
    }

    static boolean signedBigint(Dialect dialect) {
        return dialect==Dialect.POSTGRESQL || dialect==Dialect.SQLSERVER;
    }
    String spelling(Dialect dialect) {
        return dialect==Dialect.POSTGRESQL?"pg_catalog."+operation.name().toLowerCase(Locale.ROOT):operation.name();
    }
    Rule rule() {
        if (aggregate!=null) return Rule.WINDOW_AGGREGATE;
        if (input!=null) return Rule.WINDOW_VALUE;
        return output.integer==null?Rule.WINDOW_CAST_RANK:Rule.WINDOW_RANK;
    }

    String lowerName(String original,DialectProfile target,int at) throws SqlProblem {
        operationFeature().require(target,at);
        if (frame!=null && frame.valueDistance()) {
            SqlPlan.Feature.WINDOW_NUMERIC_RANGE.require(target,at);
            frame.requireDistance(order,target.dialect,at);
        }
        if (aggregate==null && input==null) return spelling(target.dialect);
        if (aggregate!=null) return aggregate.spelling(target.dialect);
        if (target.dialect==Dialect.MARIADB && fallback!=null) throw new SqlProblem("WINDOW_DEFAULT_SYNTAX_UNAVAILABLE",at);
        String local=FunctionContracts.localSpelling(original);
        return target.dialect==Dialect.POSTGRESQL?"pg_catalog."+local:local;
    }

    static SqlPlan.Feature ranking(boolean explicitDecimal) {
        return explicitDecimal?SqlPlan.Feature.WINDOW_CAST_RANK:SqlPlan.Feature.WINDOW_RANK;
    }
    SqlPlan.Feature operationFeature() {
        return aggregate==null && input==null?ranking(output.integer==null):SqlPlan.Feature.WINDOW_VALUE;
    }

    static boolean supportsValue(DialectProfile profile) {
        return DialectGrammar.Production.WINDOW_VALUE.accepts(profile);
    }

    static WindowValue read(AnalyticExpression ast,ExpressionReader reader,ColDataType cast,Dialect target) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        Dialect dialect=cursor.syntax.dialect;
        String name=ast.getName();
        if (name==null) throw cursor.problem("WINDOW_FUNCTION_IDENTITY_REQUIRED");
        String[] parts=name.split("\\.",-1);
        List<String> names=Arrays.asList(parts);
        String functionKey=FunctionContracts.nativeKey(names,dialect);
        if (functionKey.isEmpty()) throw cursor.problem("WINDOW_FUNCTION_IDENTITY_REQUIRED");
        AggregateValue.Operation functionKind=FunctionContracts.aggregate(names,dialect);
        boolean aggregates=functionKind!=null;
        Operation operation;
        switch (functionKey) {
            case "RANK": operation=Operation.RANK; break;
            case "DENSE_RANK": operation=Operation.DENSE_RANK; break;
            case "ROW_NUMBER": operation=Operation.ROW_NUMBER; break;
            case "LAG": operation=Operation.LAG; break;
            case "LEAD": operation=Operation.LEAD; break;
            case "FIRST_VALUE": operation=Operation.FIRST_VALUE; break;
            case "LAST_VALUE": operation=Operation.LAST_VALUE; break;
            default:
                if (!aggregates) throw cursor.problem("WINDOW_FUNCTION_CONTRACT_REQUIRED");
                operation=Operation.AGGREGATE;
        }
        boolean looksBack=operation==Operation.LAG || operation==Operation.LEAD;
        boolean framed=aggregates || operation==Operation.FIRST_VALUE || operation==Operation.LAST_VALUE;
        boolean selects=looksBack || framed;
        (selects?SqlPlan.Feature.WINDOW_VALUE:ranking(cast!=null)).require(cursor.syntax.profile,cursor.position());
        boolean star=ast.isAllColumns() || ast.getExpression()!=null &&
                ast.getExpression().getClass()==net.sf.jsqlparser.statement.select.AllColumns.class;
        if (star && functionKind!=AggregateValue.Operation.COUNT) throw cursor.problem("AGGREGATE_INPUT_DOMAIN_REQUIRED");
        if (ast.getType()!=AnalyticType.OVER || !star && selects!=(ast.getExpression()!=null) ||
                !looksBack && (ast.getOffset()!=null || ast.getDefaultValue()!=null) ||
                ast.getWindowName()!=null || !framed && ast.getWindowElement()!=null || ast.getFilterExpression()!=null && (!aggregates || dialect!=Dialect.POSTGRESQL) || ast.getKeep()!=null ||
                ast.isDistinct() || ast.isUnique() || ast.isPartitionByBrackets() ||
                ast.isIgnoreNulls() || ast.isIgnoreNullsOutside() || ast.getFuncOrderBy()!=null)
            throw cursor.problem("WINDOW_FRAME_OR_MODIFIER_REQUIRED");
        boolean ordered=ast.getOrderByElements()!=null && !ast.getOrderByElements().isEmpty();
        if (!ordered && (!aggregates || ast.getWindowElement()!=null)) throw cursor.problem("WINDOW_ORDER_KEY_REQUIRED");
        int start=cursor.position();
        Token function=cursor.expect(parts[0]);
        if (parts.length==2) { cursor.expect("."); function=cursor.expect(parts[1]); }
        Span sourceName=new Span(start,function.span.end);
        if (sourceName.end-sourceName.start!=name.length()) throw cursor.problem("FUNCTION_QUALIFIER_TRIVIA_REQUIRED");
        Token open=cursor.expect("(");
        if (!cursor.functionBoundary(function.span,open.span.start)) throw cursor.problem("FUNCTION_NAME_SESSION_REQUIRED");
        TypedValue input=null;
        TypedValue fallback=null;
        List<Span> omittedDefault=Collections.emptyList();
        int offset=1;
        SqlType output=SqlType.signed(IntegerType.BIGINT);
        ExpressionReader.AggregateOperand operand=null;
        if (aggregates) {
            operand=reader.aggregateOperand(functionKind,star,false,star?null:ast.getExpression(),ast.getFilterExpression(),true);
            input=operand.input;
            if (input!=null && input.type()==null) throw cursor.problem("WINDOW_INPUT_DOMAIN_REQUIRED");
        } else if (selects) {
            int inputAt=cursor.position();
            input=reader.functionOperand(ast.getExpression(),false,null,"WINDOW_INPUT_DOMAIN_REQUIRED");
            reader.argumentSince(inputAt,QueryContract.ArgumentRole.WINDOW_INPUT);
            if (input==null || input.type()==null) throw cursor.problem("WINDOW_INPUT_DOMAIN_REQUIRED");
            if (ast.getOffset()!=null) {
                cursor.expect(",");
                offset=positiveInteger(ast.getOffset(),cursor,"WINDOW_OFFSET_REQUIRED");
            }
            if (ast.getDefaultValue()!=null) {
                if (dialect==Dialect.MARIADB) throw cursor.problem("WINDOW_DEFAULT_SYNTAX_UNAVAILABLE");
                Span separator=cursor.expect(",").span;
                // Omission yields NULL only for a missing row. Keep every trivia gap.
                if (target==Dialect.MARIADB && ast.getOffset()!=null && ast.getDefaultValue() instanceof NullValue &&
                        (operation==Operation.LAG || operation==Operation.LEAD)) {
                    omittedDefault=Arrays.asList(separator,cursor.expect("NULL").span);
                } else {
                    int defaultAt=cursor.position();
                    fallback=reader.windowDefault(ast.getDefaultValue());
                    reader.argumentSince(defaultAt,QueryContract.ArgumentRole.WINDOW_DEFAULT);
                    if (!validDefault(input.type(),fallback)) throw cursor.problem("WINDOW_DEFAULT_DOMAIN_REQUIRED");
                }
            }
            output=cast==null?input.type():SqlType.declared(cast,dialect);
            if (output==null) throw cursor.problem("WINDOW_RESULT_TYPE_REQUIRED");
            if (input.type().verifiedVarchar()) {
                if (cast==null || !SqlType.variableCharacterCast(dialect,cast.getDataType()) ||
                        output.length==null || output.length>TextValue.MAX_UNITS)
                    throw cursor.problem("WINDOW_RESULT_TYPE_REQUIRED");
                output=SqlType.character(output.length,false,cursor.syntax.profile.textWidth);
                if (!output.admitsCharacterValue(input) || fallback!=null && !output.admitsCharacterValue(fallback))
                    throw cursor.problem("WINDOW_RESULT_TYPE_REQUIRED");
            } else if (input.provenCastResult()) {
                if (cast!=null || fallback!=null && fallback.nullability()!=Nullability.NULL_ONLY &&
                        !fallback.provenCastResult()) throw cursor.problem("WINDOW_RESULT_TYPE_REQUIRED");
            } else if (input.type().temporal()) {
                if (cast==null || !output.admitsCivilCast(input.type())) throw cursor.problem("WINDOW_RESULT_TYPE_REQUIRED");
            } else if (cast==null && (!signedBigint(dialect) || input.type().integer==null) ||
                    cast!=null && (output.integer!=null || !output.admitsExact(input,dialect) ||
                                fallback!=null && !output.admitsExact(fallback,dialect)))
                throw cursor.problem("WINDOW_RESULT_TYPE_REQUIRED");
        }
        if (!aggregates) cursor.expect(")");
        cursor.expect("OVER"); cursor.expect("(");
        List<Scalar> partition=new ArrayList<>();
        BitSet binary=new BitSet();
        if (ast.getPartitionExpressionList()!=null && !ast.getPartitionExpressionList().isEmpty()) {
            cursor.expect("PARTITION"); cursor.expect("BY");
            for (Object key:SqlSyntax.astSnapshot(ast.getPartitionExpressionList(),Object.class,cursor.position())) {
                if (!partition.isEmpty()) cursor.expect(",");
                if (key instanceof CollateExpression) {
                    // Use only direct columns with proved binary equality.
                    // Keep the explicit collation role on this partition slot.
                    TypedValue value=reader.resultValue((CollateExpression)key);
                    Scalar column=value instanceof TextValue?((TextValue)value).binaryOrderColumn():null;
                    if (column==null) throw cursor.problem("WINDOW_PARTITION_KEY_REQUIRED");
                    binary.set(partition.size());
                    partition.add(column);
                } else if (key instanceof Column) {
                    partition.add(reader.orderedColumn((Column)key,"WINDOW_PARTITION_KEY_REQUIRED"));
                } else throw cursor.problem("WINDOW_PARTITION_KEY_REQUIRED");
            }
        }
        List<OrderKey> order=new ArrayList<>();
        if (ordered) {
            cursor.expect("ORDER"); cursor.expect("BY");
            Iterator<OrderByElement> entries=OrderKey.entries(ast.getOrderByElements(),cursor);
            while (entries.hasNext()) {
                if (!order.isEmpty()) cursor.expect(",");
                order.add(OrderKey.analytic(entries,reader,target));
            }
        }
        Frame frame=framed?Frame.read(ast.getWindowElement(),cursor,ordered):null;
        if (frame!=null && frame.valueDistance()) {
            cursor.syntax.observe(SqlPlan.Feature.WINDOW_NUMERIC_RANGE);
            SqlPlan.Feature.WINDOW_NUMERIC_RANGE.require(cursor.syntax.profile,start);
            frame.requireDistance(order,dialect,start);
        }
        if (dialect==Dialect.TIBERO && ast.getWindowElement()!=null && frame!=null &&
                frame.unit==WindowElement.Type.RANGE && ast.getOrderByElements()!=null && ast.getOrderByElements().size()>1)
            throw cursor.problem("WINDOW_FRAME_PROFILE_REQUIRED");
        cursor.expect(")");
        if (selects && (!aggregates || frame.unit==WindowElement.Type.ROWS) || operation==Operation.ROW_NUMBER) {
            List<Scalar> keys=new ArrayList<>(partition);
            for (OrderKey key:order) keys.add(key.expression);
            // JOIN and WHERE evidence is available only after projection binding.
            if (reader.pendingWindowKeys!=null) reader.pendingWindowKeys.put(start,keys);
            else if (!reader.relations.uniqueWindowKeys(keys,null))
                throw cursor.problem("WINDOW_TIE_CONTRACT_REQUIRED");
        }
        long partitionLimit=reader.partitionLimit(partition);
        AggregateValue aggregate=null;
        if (!selects && cast!=null) {
            output=SqlType.declared(cast,dialect);
            if (output==null || output.integer!=null || !output.knownNumericDomain(dialect) ||
                    reader.pendingWindowKeys==null && !rankBounds(partitionLimit).fits(output))
                throw new SqlProblem("WINDOW_RESULT_TYPE_REQUIRED",start);
        }
        if (aggregates) {
            boolean nativeFloat=cast==null && input!=null && input.provenCastResult() && input.type().binaryFloat();
            if (cast==null && (input==null || input.type()==null || !input.type().temporal() && !nativeFloat ||
                    functionKind!=AggregateValue.Operation.MIN && functionKind!=AggregateValue.Operation.MAX))
                throw cursor.problem("AGGREGATE_EXPLICIT_RESULT_REQUIRED");
            output=cast==null?input.type():SqlType.declared(cast,dialect);
            if (output==null || !nativeFloat && !output.temporal() && (output.integer!=null || !output.knownNumericDomain(dialect)))
                throw cursor.problem("WINDOW_RESULT_TYPE_REQUIRED");
            aggregate=reader.windowAggregate(names,functionKind,operand,cast==null?null:output,
                    frame.maximumRows(partitionLimit),start);
        }
        WindowValue value=new WindowValue(operation,partition,binary,order,input,fallback,offset,frame,output,aggregate,partitionLimit,omittedDefault,input,fallback);
        reader.windows.put(sourceName,value);
        return value;
    }


    // LAG/LEAD defaults are expressions in the current row. A rewrite must not
    // introduce a volatile call, an implicit promotion, or an extra placeholder.
    private static boolean validDefault(SqlType domain,TypedValue value) {
        if (value.type()==null) return value instanceof Scalar && value.nullability()==Nullability.NULL_ONLY;
        if (!domain.sameDomain(value.type())) return false;
        if (value instanceof TemporalValue.Bound) return true;
        if (!value.safeToRepeat()) return false;
        if (value.nullability()==Nullability.NULL_ONLY) return true;
        if (domain.verifiedVarchar()) return value.excludesEmptyText();
        if (domain.temporal()) return value.provenCivilInput();
        if (domain.binaryFloat() || domain.family==SqlType.Family.LOGICAL) return value.provenCastResult();
        return value instanceof Scalar || value.numericRange()!=null && value.fitsNumericRange(domain);
    }

    private static int positiveInteger(Expression ast,SqlCursor cursor,String code) throws SqlProblem {
        if (!(ast instanceof LongValue)) throw cursor.problem(code);
        return cursor.positiveInteger(cursor.take(),ast,9,code);
    }

    static final class Frame {
        final WindowElement.Type unit;
        final long start,end;
        Frame(WindowElement.Type unit,long start,long end) { this.unit=unit; this.start=start; this.end=end; }

        static Frame read(WindowElement ast,SqlCursor cursor,boolean ordered) throws SqlProblem {
            // Preserve the distinction between an entire partition and a running aggregate.
            if (ast==null) return new Frame(WindowElement.Type.RANGE,Long.MIN_VALUE,ordered?0:Long.MAX_VALUE);
            WindowElement.Type unit=ast.getType();
            if (unit==null) throw cursor.problem("WINDOW_FRAME_OR_MODIFIER_REQUIRED");
            cursor.expect(unit.name());
            long start,end=0;
            if (ast.getRange()==null) start=bound(ast.getOffset(),unit,cursor);
            else {
                cursor.expect("BETWEEN");
                start=bound(ast.getRange().getStart(),unit,cursor);
                cursor.expect("AND");
                end=bound(ast.getRange().getEnd(),unit,cursor);
            }
            if (start==Long.MAX_VALUE || end==Long.MIN_VALUE || start>end) throw cursor.problem("WINDOW_FRAME_BOUND_REQUIRED");
            return new Frame(unit,start,end);
        }

        private static long bound(WindowOffset ast,WindowElement.Type unit,SqlCursor cursor) throws SqlProblem {
            if (ast==null || ast.getType()==null || ast.getType()==WindowOffset.Type.EXPR)
                throw cursor.problem("WINDOW_FRAME_BOUND_REQUIRED");
            if (ast.getType()==WindowOffset.Type.CURRENT) {
                cursor.expect("CURRENT"); cursor.expect("ROW");
                return 0;
            }
            boolean preceding=ast.getType()==WindowOffset.Type.PRECEDING;
            long value;
            if (ast.getExpression()==null) { cursor.expect("UNBOUNDED"); value=Long.MAX_VALUE; }
            else {
                if (unit!=WindowElement.Type.ROWS && unit!=WindowElement.Type.RANGE)
                    throw cursor.problem("WINDOW_FRAME_PROFILE_REQUIRED");
                value=positiveInteger(ast.getExpression(),cursor,"WINDOW_FRAME_BOUND_REQUIRED");
            }
            cursor.expect(ast.getType().name());
            return value==Long.MAX_VALUE && preceding?Long.MIN_VALUE:preceding?-value:value;
        }

        long maximumRows(long partitionLimit) {
            // Distances in RANGE are values, not row counts. A strictly
            // preceding/following frame excludes at least the current row,
            // including when the partition consists of a single peer group.
            if (unit==WindowElement.Type.RANGE) {
                if (partitionLimit<=0 || start<=0 && end>=0) return partitionLimit;
                return partitionLimit-1;
            }
            boolean bounded=start!=Long.MIN_VALUE && end!=Long.MAX_VALUE;
            if (partitionLimit==RowBounds.UNKNOWN) return bounded?end-start+1:RowBounds.UNKNOWN;
            // A frame wholly before/after the current row cannot contain the
            // intervening rows, even if its far boundary is unbounded.
            long distance=start>0?start:end<0?-end:0;
            long available=Math.max(0,partitionLimit-distance);
            return bounded?Math.min(end-start+1,available):available;
        }

        void requireDistance(List<OrderKey> order,Dialect db,int at) throws SqlProblem {
            Scalar key=order.size()==1?order.get(0).expression:null;
            SqlType domain=key==null?null:key.type();
            // A finite offset needs a single exact, non-null key. Preserve
            // every fractional digit and reserve a carry in either direction.
            if (domain==null || domain.family!=SqlType.Family.EXACT_DECIMAL ||
                    !domain.knownNumericDomain(db) || key.nullability()!=Nullability.NOT_NULL)
                throw new SqlProblem("WINDOW_FRAME_BOUND_REQUIRED",at);
            long magnitude=Math.max(start==Long.MIN_VALUE?0:Math.abs(start),
                    end==Long.MAX_VALUE?0:Math.abs(end));
            int width=Math.max(domain.precision,Long.toString(magnitude).length()+domain.scale)+1;
            if (!db.exactDecimal(width,domain.scale)) throw new SqlProblem("WINDOW_FRAME_BOUND_REQUIRED",at);
        }

        boolean valueDistance() {
            return unit==WindowElement.Type.RANGE && (start!=Long.MIN_VALUE && start!=0 ||
                    end!=Long.MAX_VALUE && end!=0);
        }

        boolean entirePartition() { return start==Long.MIN_VALUE && end==Long.MAX_VALUE; }

        boolean sharedByPeers() { return unit==WindowElement.Type.RANGE || entirePartition(); }

        int first(int position,int firstPeer,int size) {
            if (start==Long.MIN_VALUE) return 0;
            return start==0 && unit==WindowElement.Type.RANGE?firstPeer:(int)Math.max(0,Math.min(size,position+start));
        }

        int after(int position,int afterPeer,int size) {
            if (end==Long.MAX_VALUE) return size;
            return end==0 && unit==WindowElement.Type.RANGE?afterPeer:(int)Math.max(0,Math.min(size,position+end+1));
        }

        boolean same(Frame target) { return target!=null && unit==target.unit && start==target.start && end==target.end; }
    }

    String inputEvidence() {
        if (aggregate!=null) return aggregate.inputEvidence();
        return input==null?operation.name():operation.name()+"("+SqlType.evidence(input.type())+
                (fallback==null?"":","+SqlType.evidence(fallback.type()))+")";
    }
    @Override public SqlType type() { return output; }
    // Non-aggregate value sources. Missing frame rows introduce an implicit
    // SQL NULL through nullability(), not a fabricated argument or bind.
    List<TypedValue> reachable() {
        if (aggregate!=null || contributor==null) return Collections.emptyList();
        if (outside) return defaultValue==null?Collections.emptyList():Collections.singletonList(defaultValue);
        return defaultValue==null?Collections.singletonList(contributor):Arrays.asList(contributor,defaultValue);
    }
    @Override public boolean printableKey() {
        return output.verifiedVarchar() && TypedValue.allNonNull(reachable(),TypedValue::printableKey);
    }
    @Override public TextBounds textBounds() {
        if (!output.verifiedVarchar()) return null;
        return TextBounds.alternatives(reachable());
    }
    @Override public boolean excludesEmptyText() {
        return output.verifiedVarchar() && TypedValue.nonemptyAlternatives(reachable());
    }
    @Override public java.time.LocalTime timeBound(boolean upper) {
        if (output.family!=SqlType.Family.TIME) return null;
        if (aggregate!=null) return outside || contributor==null?null:contributor.timeBound(upper);
        return TemporalValue.timeBound(reachable(),upper);
    }
    @Override public MetadataInput.CivilRange civilRange() {
        if (!output.temporal()) return null;
        if (aggregate!=null) return outside || contributor==null?null:contributor.civilRange();
        return MetadataInput.CivilRange.alternatives(reachable());
    }
    @Override public List<? extends TypedValue> numericAlternatives() {
        if (aggregate!=null) return TypedValue.super.numericAlternatives();
        return output.integer!=null || output.family==SqlType.Family.EXACT_DECIMAL?reachable():Collections.emptyList();
    }
    void verifyRankCapacity(int at,boolean grouped,Dialect from,Dialect to) throws SqlProblem {
        if (aggregate!=null || contributor!=null || output.integer!=null) return;
        long limit=grouped?RowBounds.UNKNOWN:partitionLimit;
        // A signed BIGINT ceiling is not portable evidence for another native
        // rank type. A proven row bound is independent of that representation.
        if (limit==RowBounds.UNKNOWN && (!signedBigint(from) || !signedBigint(to)) ||
                !rankBounds(limit).fits(output)) throw new SqlProblem("WINDOW_RESULT_TYPE_REQUIRED",at);
    }

    // A ranking result is positive and cannot exceed the partition cardinality.
    // An unknown upper bound must admit every positive signed BIGINT.
    private static NumericRange rankBounds(long limit) {
        return new NumericRange(java.math.BigDecimal.ONE,
                java.math.BigDecimal.valueOf(limit>0?limit:Long.MAX_VALUE),0);
    }

    @Override public NumericRange numericRange() {
        if (aggregate!=null) return aggregate.projectionBounds(frame.maximumRows(partitionLimit),
                frame.start<=0 && frame.end>=0,contributor);
        if (outside) return defaultValue==null?null:defaultValue.numericRange();
        if (contributor==null) return rankBounds(partitionLimit);
        return defaultValue==null?contributor.numericRange():NumericRange.alternatives(Arrays.asList(contributor,defaultValue),output);
    }
    @Override public java.math.BigDecimal knownNumber() {
        if (nullability()!=Nullability.NOT_NULL) return null;
        NumericRange bounds=numericRange();
        return output.knownResult(bounds,Nullability.NOT_NULL);
    }
    @Override public String knownText() {
        if (!output.verifiedVarchar() || nullability()!=Nullability.NOT_NULL) return null;
        String text=null;
        for (TypedValue arm:reachable()) {
            if (arm.nullability()==Nullability.NULL_ONLY) continue;
            String current=arm.knownText();
            if (current==null || text!=null && !text.equals(current)) return null;
            text=current;
        }
        return text;
    }
    @Override public Nullability nullability() {
        if (aggregate!=null && (aggregate.operation==AggregateValue.Operation.COUNT ||
                aggregate.nullability()==Nullability.NULL_ONLY)) return aggregate.nullability();
        if (outside) return defaultValue==null?Nullability.NULL_ONLY:defaultValue.nullability();
        if (contributor==null) return Nullability.NOT_NULL;
        if (frame==null && defaultValue!=null)
            return TypedValue.alternativeNullability(Arrays.asList(contributor,defaultValue));
        if (contributor.nullability()==Nullability.NULL_ONLY) return Nullability.NULL_ONLY;
        if (frame!=null && frame.start<=0 && frame.end>=0 && contributor.nullability()==Nullability.NOT_NULL &&
                (aggregate==null || aggregate.filter==null || aggregate.filter.truth==Condition.Truth.TRUE))
            return Nullability.NOT_NULL;
        return Nullability.NULLABLE;
    }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof WindowValue)) return false;
        WindowValue target=(WindowValue)other;
        if (outside!=target.outside || partitionLimit!=target.partitionLimit || operation!=target.operation || !TypedValue.sameOptional(aggregate,target.aggregate) || !partitions.equals(target.partitions) ||
                !binaryPartitions.equals(target.binaryPartitions) || order.size()!=target.order.size() ||
                !output.sameDomain(target.output) || !TypedValue.sameOptional(input,target.input) ||
                !TypedValue.sameOptional(fallback,target.fallback) ||
                (contributor!=input || target.contributor!=target.input) &&
                        !TypedValue.sameOptional(contributor,target.contributor) ||
                (defaultValue!=fallback || target.defaultValue!=target.fallback) &&
                        !TypedValue.sameOptional(defaultValue,target.defaultValue) ||
                offset!=target.offset || (frame==null?target.frame!=null:!frame.same(target.frame))) return false;
        for (int i=0;i<order.size();i++) if (!order.get(i).sameOrder(target.order.get(i))) return false;
        return true;
    }
}
