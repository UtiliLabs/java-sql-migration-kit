package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.*;
import java.math.BigDecimal;
import java.util.Locale;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Aggregate semantics, including NULL, duplicates, empty input and count width. */
final class AggregateValue implements TypedValue {
    enum Operation { COUNT, MIN, MAX, SUM, AVG }
    final Operation operation;
    final TypedValue input;
    final boolean distinct;
    final Condition filter;
    final Span prefix,argument;
    final int guardEnd;

    // A FILTER operand moves into THEN. Fold approved type tokens into its
    // destination once, leaving every other edit subject to overlap checks.
    static void planFilters(SqlSyntax source,Dialect target,QueryContract contract,List<TextEdit> edits)
            throws SqlProblem {
        if (target==Dialect.POSTGRESQL) return;
        java.util.NavigableMap<Integer,AggregateValue> moves=new java.util.TreeMap<>();
        for (AggregateValue value:contract.aggregateSlots())
            if (value.prefix!=null) moves.put(value.argument.start,value);
        if (moves.isEmpty()) return;
        java.util.Map<AggregateValue,List<TextEdit>> nested=new java.util.IdentityHashMap<>();
        edits.removeIf(edit->{
            if (!edit.rule.equals(Rule.SIGNED_CAST.id) && !edit.rule.equals(Rule.EXACT_DECIMAL.id) &&
                    !edit.rule.equals(Rule.CHARACTER_CAST.id) && !edit.rule.equals(Rule.FIXED_CHARACTER_CAST.id))
                return false;
            java.util.Map.Entry<Integer,AggregateValue> entry=moves.floorEntry(edit.range.start);
            if (entry==null || edit.range.end>entry.getValue().argument.end || !contract.casts.containsKey(edit.range))
                return false;
            nested.computeIfAbsent(entry.getValue(),ignored->new ArrayList<>()).add(edit);
            return true;
        });
        for (AggregateValue value:moves.values()) edits.addAll(value.filterEdits(source,nested.get(value)));
    }

    // The guard remains in place so nested rewrites and bind coordinates are independent.
    private List<TextEdit> filterEdits(SqlSyntax source,List<TextEdit> nested) throws SqlProblem {
        String sql=source.sql,value=input==null?"1":argument.in(sql);
        if (nested!=null) {
            nested.sort(TextEdit.ORDER);
            int pos=argument.start;
            StringBuilder moved=new StringBuilder();
            for (TextEdit edit:nested) {
                if (pos>edit.range.start || input==null || !edit.range.in(sql).equals(edit.original))
                    throw new SqlProblem("PATCH_CONFLICT",edit.range.start);
                moved.append(sql,pos,edit.range.start).append(edit.replacement);
                pos=edit.range.end;
            }
            value=moved.append(sql,pos,argument.end).toString();
        }
        int where=source.activeIndexAt(prefix.end-"WHERE".length());
        if (where<3) throw new SqlProblem("AGGREGATE_FILTER_TRIVIA_REQUIRED",prefix.start);
        String style=source.active.get(where-2).span.in(sql);
        List<TextEdit> edits=new ArrayList<>(5);
        Span head=prefix;
        if (prefix.end-argument.end!=") FILTER (WHERE".length() || !Token.matches(sql,argument.end,") FILTER (WHERE")) {
            // Keep the gaps between the closing parenthesis, FILTER, ( and
            // WHERE in their original order immediately before the guard.
            // Keep a comment or line break after the argument in the guard gap.
            // Delete the closing token separately so its leading trivia stays put.
            Span close=source.active.get(where-3).span;
            boolean detached=argument.end!=close.start;
            head=new Span(prefix.start,detached?argument.end:close.end);
            for (int i=detached?where-3:where-2;i<=where;i++) {
                Span word=source.active.get(i).span;
                edits.add(new TextEdit(word,word.in(sql),"",Rule.AGGREGATE.id));
            }
        }
        edits.add(0,new TextEdit(head,head.in(sql),Token.styleKeywords(style,"CASE WHEN"),Rule.AGGREGATE.id));
        edits.add(new TextEdit(new Span(guardEnd,guardEnd),"",Token.styleKeywords(style," THEN ")+value+
                Token.styleKeywords(style," END"),Rule.AGGREGATE.id));
        return edits;
    }
    private final SqlType result;
    private final Nullability nullable;

    private final NumericRange range;
    private final long initialRows;

    AggregateValue(Operation operation,TypedValue input,boolean distinct,SqlType result,Dialect dialect,long rows,
                   Condition filter,Span prefix,Span argument,int guardEnd) {
        this.filter=filter; this.prefix=prefix; this.argument=argument; this.guardEnd=guardEnd;
        this.operation=operation; this.input=input; this.distinct=distinct; this.result=result;
        initialRows=rows;
        range=result.temporal()?null:bounds(rows);
        nullable=operation==Operation.COUNT?(dialect==Dialect.SQLSERVER?Nullability.UNKNOWN:Nullability.NOT_NULL):
                rows==0 || RowBounds.rejects(filter) || input!=null && input.nullability()==Nullability.NULL_ONLY?
                        Nullability.NULL_ONLY:Nullability.NULLABLE;
    }

    private static boolean constant(TypedValue input) {
        return input.nullability()==Nullability.NULL_ONLY ||
                input.nullability()==Nullability.NOT_NULL && input.knownNumber()!=null;
    }

    private static boolean rawParameter(TypedValue input) {
        return input instanceof Scalar && ((Scalar)input).rawBind;
    }

    private static long contributors(TypedValue input,boolean distinct,long rows) {
        if (input==null || rows==0) return rows;
        if (input.nullability()==Nullability.NULL_ONLY) return 0;
        if (!distinct) return rows;
        long domain=input.distinctNonNull();
        SqlType type=input.type();
        if (domain==RowBounds.UNKNOWN && type!=null && type.integer!=null)
            domain=type.integer.range().cardinalityBound();
        if (domain==RowBounds.UNKNOWN && type!=null && type.family==SqlType.Family.EXACT_DECIMAL &&
                type.scale!=null && type.precision!=null && type.precision>0 && type.precision<=18 &&
                input.numericRange()==null) domain=NumericRange.declared(type).cardinalityBound();
        if (domain<1) return rows;
        return rows==RowBounds.UNKNOWN?domain:Math.min(rows,domain);
    }

    long boundedRows(long rows) {
        if (initialRows==RowBounds.UNKNOWN) return rows;
        return rows==RowBounds.UNKNOWN?initialRows:Math.min(rows,initialRows);
    }

    AggregateValue restrictRows(long rows,Dialect dialect) {
        long count=boundedRows(rows);
        return count==initialRows?this:new AggregateValue(operation,input,distinct,result,dialect,count,
                filter,prefix,argument,guardEnd);
    }

    NumericRange projectionBounds(long rows,boolean guaranteedRow) {
        return projectionBounds(rows,guaranteedRow,input);
    }

    NumericRange projectionBounds(long rows,boolean guaranteedRow,TypedValue surviving) {
        if (result.temporal()) return null;
        rows=boundedRows(rows);
        NumericRange values=rows==initialRows && surviving==input?range:bounds(rows,surviving);
        if (operation!=Operation.COUNT || values==null || values.max.signum()==0 ||
                !guaranteedRow || filter!=null && filter.truth!=Condition.Truth.TRUE ||
                surviving!=null && surviving.nullability()!=Nullability.NOT_NULL) return values;
        return new NumericRange(BigDecimal.ONE,values.max,0);
    }

    private NumericRange bounds(long rows) { return bounds(rows,input); }

    private NumericRange bounds(long rows,TypedValue operandValue) {
        boolean allNull=operandValue!=null && operandValue.nullability()==Nullability.NULL_ONLY;
        if (allNull || rows==0 || RowBounds.rejects(filter)) return operation==Operation.COUNT?NumericRange.point(BigDecimal.ZERO):null;
        rows=contributors(operandValue,distinct,rows);
        if (operation==Operation.COUNT)
            return rows==RowBounds.UNKNOWN?null:new NumericRange(BigDecimal.ZERO,BigDecimal.valueOf(rows),0);
        NumericRange operand=NumericRange.projected(operandValue);
        if (operand==null) {
            if (operandValue.type()==null || operandValue.type().binaryFloat()) return null;
            operand=NumericRange.declared(operandValue.type());
        }
        if (rows==1) return operand.withChoiceType(result);
        if (operation!=Operation.SUM && operation!=Operation.AVG) return operand.withChoiceType(result);
        if (operation==Operation.SUM && rows==RowBounds.UNKNOWN) return null;
        // Keep validation independent of the optional discrete proof below.
        NumericRange envelope=operation==Operation.SUM?sumBounds(operand,distinct,rows):
                new NumericRange(operand.min,operand.max,operand.scale);
        if (rows<1 || rows>64 || result.scale==null || envelope.exact()!=null) return envelope;
        return discreteResults(operand,(int)rows,envelope);
    }

    /** For each contributing count retain unique partial sums. Descending count
     * excludes reuse under DISTINCT. NULL rows do not increment the count. */
    private NumericRange discreteResults(NumericRange operand,int rows,NumericRange envelope) {
        if (operand.choices.isEmpty() && operand.exact()==null) return envelope;
        List<Set<BigDecimal>> sums=new ArrayList<>(rows+1);
        for (int i=0;i<=rows;i++) sums.add(new TreeSet<>());
        sums.get(0).add(BigDecimal.ZERO);
        NumericRange.Outcomes outputs=new NumericRange.Outcomes();
        int budget=4096;
        int size=operand.choices.isEmpty()?1:operand.choices.size();
        for (int i=0;i<size;i++) {
            SqlEngine.checkAnalysisCancellation();
            BigDecimal addend=operand.choices.isEmpty()?operand.min:operand.choices.get(i).knownNumber();
            int limit=distinct?Math.min(rows,i+1):rows;
            for (int j=1;j<=limit;j++) {
                int count=distinct?limit+1-j:j;
                Set<BigDecimal> next=sums.get(count);
                for (BigDecimal previous:sums.get(count-1)) {
                    if (--budget<0) return envelope;
                    BigDecimal sum=previous.add(addend);
                    if (!next.add(sum)) continue;
                    if (next.size()>64) return envelope;
                    BigDecimal value=sum;
                    if (operation==Operation.AVG) {
                        try { value=sum.divide(BigDecimal.valueOf(count),result.scale,java.math.RoundingMode.UNNECESSARY); }
                        catch (ArithmeticException inexact) { return envelope; }
                    }
                    outputs.add(NumericRange.point(value));
                }
            }
        }
        NumericRange domain=outputs.domain(result);
        return domain==null || !domain.fits(result)?envelope:domain;
    }

    /** Enclose every nonempty subset, including intermediate partial sums.
     * Nonzero addends with opposite signs may cancel. Multiplying an input
     * by a positive row count would incorrectly carry its zero exclusion. */
    private static NumericRange sumBounds(NumericRange values,boolean distinct,long rows) {
        if (rows==1) return values;
        BigDecimal min=values.min,max=values.max;
        if (distinct && !values.choices.isEmpty()) {
            int size=values.choices.size();
            for (int i=1;i<size && i<rows;i++) {
                BigDecimal low=values.choices.get(i).knownNumber();
                BigDecimal high=values.choices.get(size-i-1).knownNumber();
                if (low.signum()<0) min=min.add(low);
                if (high.signum()>0) max=max.add(high);
            }
        } else if (distinct && values.scale>=0 && values.scale<=128) {
            // At most one copy of each representable value can contribute.
            // Each subsequent positive (negative) term is at least one unit
            // closer to zero. The two sides bound every accumulation order.
            if (min.signum()<0) min=distinctMagnitude(min.negate(),values.scale,rows).negate();
            if (max.signum()>0) max=distinctMagnitude(max,values.scale,rows);
        } else {
            BigDecimal count=BigDecimal.valueOf(rows);
            if (min.signum()<0) min=min.multiply(count);
            if (max.signum()>0) max=max.multiply(count);
        }
        return new NumericRange(min,max,values.scale);
    }

    private static BigDecimal distinctMagnitude(BigDecimal edge,int scale,long rows) {
        BigDecimal unit=BigDecimal.ONE.scaleByPowerOfTen(-scale);
        BigDecimal count=BigDecimal.valueOf(rows);
        if (unit.multiply(count).compareTo(edge)>0)
            count=edge.divide(unit,0,java.math.RoundingMode.CEILING);
        BigDecimal gaps=count.multiply(count.subtract(BigDecimal.ONE)).divide(BigDecimal.valueOf(2));
        return edge.multiply(count).subtract(unit.multiply(gaps));
    }
    @Override public NumericRange numericRange() { return range; }
    @Override public java.time.LocalTime timeBound(boolean upper) {
        return result.family==SqlType.Family.TIME && input!=null?input.timeBound(upper):null;
    }
    @Override public MetadataInput.CivilRange civilRange() {
        return result.temporal()?input.civilRange():null;
    }

    static boolean exactInput(Operation operation,TypedValue input,Dialect db) {
        if (input==null || input.type()==null || rawParameter(input) || !input.type().knownNumericDomain(db))
            return false;
        return input.type().family==SqlType.Family.EXACT_DECIMAL ||
                (operation==Operation.SUM || operation==Operation.AVG) &&
                        input.type().integer!=null && !input.type().integer.unsigned;
    }

    static void checkExact(Operation operation,TypedValue input,boolean distinct,SqlType output,long rows,
                           Dialect from,Dialect to,int at) throws SqlProblem {
        try {
            validate(operation,input,distinct,output,rows,from,to,at);
        } catch (SqlProblem problem) {
            if (!problem.getMessage().startsWith("AGGREGATE_") || !problem.flow.isEmpty()) throw problem;
            String role=operation.name()+(distinct?"_DISTINCT":"");
            String type=input==null?"*":SqlType.evidence(input.type());
            String bound=rows==RowBounds.UNKNOWN?"UNKNOWN":"BOUNDED";
            throw new SqlProblem(problem.getMessage(),problem.offset,role,
                    role+"("+type+") → "+SqlType.evidence(output)+" ROWS "+bound);
        }
    }

    private static void validate(Operation operation,TypedValue input,boolean distinct,SqlType output,long rows,
                                 Dialect from,Dialect to,int at) throws SqlProblem {
        if (operation==null || output==null || from==null || to==null)
            throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        if (output.temporal()) {
            if ((operation!=Operation.MIN && operation!=Operation.MAX) || input==null || !input.provenCivilInput() ||
                    !output.admitsCivilCast(input.type()))
                throw new SqlProblem("AGGREGATE_RESULT_DOMAIN_REQUIRED",at);
            return;
        }
        if (operation==Operation.COUNT) {
            rows=contributors(input,distinct,rows);
            if (rows==RowBounds.UNKNOWN) throw new SqlProblem("AGGREGATE_INPUT_BOUND_REQUIRED",at);
            if ((from==Dialect.SQLSERVER || to==Dialect.SQLSERVER) && rows>Integer.MAX_VALUE)
                throw new SqlProblem("AGGREGATE_COUNT_OVERFLOW_PROFILE_REQUIRED",at);
            fits(output,BigDecimal.valueOf(rows),"AGGREGATE_RESULT_DOMAIN_REQUIRED",at);
            return;
        }
        if (operation==Operation.MIN || operation==Operation.MAX) {
            if (input==null || rawParameter(input) || !output.admitsExact(input,from))
                throw new SqlProblem("AGGREGATE_RESULT_DOMAIN_REQUIRED",at);
            return;
        }
        if (!exactInput(operation,input,from))
            throw new SqlProblem("AGGREGATE_EXACT_INPUT_REQUIRED",at);
        if (input.nullability()==Nullability.NULL_ONLY || rows==0) return;
        long contributors=contributors(input,distinct,rows);
        // SUM uses a closed-form bound. Its cost depends on the number of
        // distinct proven alternatives, never on the cardinality of the table.
        // AVG also needs an independent proof for its counting accumulator.
        if (contributors<0 || operation==Operation.AVG && contributors>1_000_000)
            throw new SqlProblem("AGGREGATE_INPUT_BOUND_REQUIRED",at);
        if (operation==Operation.AVG && contributors>1 && !constant(input) && !exactMeans(input,contributors,distinct,output))
            throw new SqlProblem("AGGREGATE_AVERAGE_DIVISIBILITY_REQUIRED",at);
        NumericRange range=NumericRange.projected(input);
        if (range==null) range=NumericRange.declared(input.type());
        if (!range.fits(output)) throw new SqlProblem("AGGREGATE_RESULT_DOMAIN_REQUIRED",at);
        BigDecimal magnitude=range.min.abs().max(range.max.abs());
        NumericRange sums=contributors==0?NumericRange.point(BigDecimal.ZERO):sumBounds(range,distinct,contributors);
        if (input.type().integer!=null) {
            if (operation==Operation.SUM && !sums.fits(output)) throw new SqlProblem("AGGREGATE_RESULT_DOMAIN_REQUIRED",at);
            integerAccumulator(input.type().integer,sums,from,at);
            integerAccumulator(input.type().integer,sums,to,at);
            return;
        }
        BigDecimal total=sums.min.abs().max(sums.max.abs());
        fits(output,magnitude,"AGGREGATE_RESULT_DOMAIN_REQUIRED",at);
        if (operation==Operation.SUM) fits(output,total,"AGGREGATE_RESULT_DOMAIN_REQUIRED",at);
        intermediate(operation,input,total,from,at);
        intermediate(operation,input,total,to,at);
    }

    /** Check the native accumulator and the outer cast. For DISTINCT, a group
     * containing the entire finite domain has only one possible sum. */
    private static boolean exactMeans(TypedValue input,long rows,boolean distinct,SqlType output) {
        // A NULL contributes neither a term nor a divisor. The zero-term
        // result is SQL NULL and every other count is checked below.
        if (input.nullability()==Nullability.UNKNOWN || input.type().scale==null || output.scale==null) return false;
        NumericRange range=NumericRange.projected(input);
        if (range==null || !range.fits(input.type())) return false;
        if (range.exact()!=null) return true;
        int scale=Math.min(input.type().scale,output.scale);
        if (!range.exactAtScale(scale)) return false;
        if (range.choices.isEmpty()) range=range.discrete(input.type());
        if (range.choices.isEmpty()) return false;
        java.math.BigInteger stride=java.math.BigInteger.ZERO,total=java.math.BigInteger.ZERO;
        java.math.BigInteger first=null;
        for (TypedValue value:range.choices) {
            java.math.BigInteger units=value.knownNumber().setScale(scale).unscaledValue();
            if (first==null) first=units;
            stride=stride.gcd(units.subtract(first));
            total=total.add(units);
        }
        // A nonzero stride divisible by every count through n is at least
        // lcm(1..n) >= 2^(n-1). Avoid scanning a large relation bound.
        if (rows>stride.bitLength()+1L) return false;
        for (int n=2;n<=rows;n++) {
            java.math.BigInteger proof=distinct && n==range.choices.size()?total:stride;
            if (proof.remainder(java.math.BigInteger.valueOf(n)).signum()!=0) return false;
        }
        return true;
    }

    // Keep signed extrema separate. A final DECIMAL cast cannot repair
    // overflow inside SUM or the numerator of AVG, even if later rows cancel it.
    private static void integerAccumulator(IntegerType input,NumericRange sums,Dialect db,int at) throws SqlProblem {
        boolean fits;
        switch (db) {
            case SQLSERVER:
                fits=(input==IntegerType.BIGINT?IntegerType.BIGINT:IntegerType.INTEGER).encloses(sums);
                break;
            case POSTGRESQL:
                fits=input==IntegerType.BIGINT || IntegerType.BIGINT.encloses(sums);
                break;
            case MYSQL: case MARIADB:
                fits=sums.fits(SqlType.decimal("DECIMAL",38,0));
                break;
            default:
                fits=false;
        }
        if (!fits) throw new SqlProblem("AGGREGATE_INTERMEDIATE_RANGE_REQUIRED",at);
    }

    private static void intermediate(Operation operation,TypedValue input,BigDecimal total,Dialect dialect,int at)
            throws SqlProblem {
        if (dialect==Dialect.POSTGRESQL) return;
        int scale=input.type().scale;
        if (operation==Operation.AVG && dialect==Dialect.SQLSERVER) scale=Math.max(6,scale);
        if (scale>38) throw new SqlProblem("AGGREGATE_INTERMEDIATE_RANGE_REQUIRED",at);
        fits(SqlType.decimal("DECIMAL",38,scale),total,"AGGREGATE_INTERMEDIATE_RANGE_REQUIRED",at);
    }

    private static void fits(SqlType type,BigDecimal value,String code,int at) throws SqlProblem {
        try { if (type.exactNumber(value)!=null) return; }
        catch (ArithmeticException inexact) { throw new SqlProblem(code,at); }
        throw new SqlProblem(code,at);
    }
    String spelling(Dialect target) throws SqlProblem {
        if (operation==Operation.COUNT && result.integer!=null && (target==Dialect.ORACLE || target==Dialect.TIBERO))
            throw new SqlProblem("AGGREGATE_COUNT_DOMAIN_REQUIRED",0);
        String name=operation==Operation.COUNT && target==Dialect.SQLSERVER?
                result.integer==IntegerType.BIGINT?"COUNT_BIG":"COUNT":operation.name();
        return target==Dialect.POSTGRESQL?"pg_catalog."+name.toLowerCase(Locale.ROOT):name;
    }
    @Override public String operationEvidence() { return inputEvidence(); }
    String inputEvidence() {
        return operation.name()+"("+(distinct?"DISTINCT ":"")+(input==null?"*":SqlType.evidence(input.type()))+")";
    }
    @Override public SqlType type() { return result; }
    // SQL Server may report COUNT as nullable in result metadata despite the usual non-null value.
    @Override public Nullability nullability() { return nullable; }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof AggregateValue)) return false;
        AggregateValue value=(AggregateValue)other;
        return operation==value.operation && distinct==value.distinct && java.util.Objects.equals(filter,value.filter) &&
                TypedValue.sameOptional(input,value.input) &&
                result.sameDomain(value.result) && nullable==value.nullable && java.util.Objects.equals(range,value.range);
    }
}
