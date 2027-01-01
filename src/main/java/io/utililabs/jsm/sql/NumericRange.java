package io.utililabs.jsm.sql;

import java.math.BigDecimal;
import java.util.*;

/** Inclusive bounds and required fractional precision at one point in an exact numeric expression. */
final class NumericRange {
    final BigDecimal min,max;
    final int scale;
    final List<TypedValue> choices;
    // Preserve a proved exclusion across projections even for domains too wide to enumerate.
    final boolean excludesZero;

    NumericRange(BigDecimal min,BigDecimal max,int scale) {
        this(min,max,scale,Collections.emptyList());
    }
    private NumericRange(BigDecimal min,BigDecimal max,int scale,List<TypedValue> choices) {
        this(min,max,scale,choices,false);
    }
    private NumericRange(BigDecimal min,BigDecimal max,int scale,List<TypedValue> choices,boolean nonzero) {
        this.min=min; this.max=max; this.scale=scale; this.choices=choices;
        excludesZero=min.signum()>0 || max.signum()<0 || nonzero ||
                !choices.isEmpty() && choices.stream().noneMatch(v->v.knownNumber().signum()==0);
    }

    NumericRange provenNonzero() {
        if (excludesZero || exact()!=null) return this;
        if (!choices.isEmpty()) {
            // A later sign change must not bring back an excluded point.
            List<TypedValue> kept=new ArrayList<>(choices.size());
            for (TypedValue choice:choices) if (choice.knownNumber().signum()!=0) kept.add(choice);
            if (kept.isEmpty()) return this;
            return retained(kept,scale);
        }
        return new NumericRange(min,max,scale,choices,true);
    }

    static NumericRange projected(TypedValue value) {
        NumericRange range=value.numericRange();
        return range==null?null:range.withAlternatives(value);
    }

    NumericRange withAlternatives(TypedValue value) {
        if (!choices.isEmpty() || exact()!=null) return this;
        return withPoints(exactChoices(value),value.type());
    }

    NumericRange withPoints(List<NumericRange> points,SqlType type) {
        if (points.size()<2 || exact()!=null || type==null ||
                type.family!=SqlType.Family.EXACT_DECIMAL && type.integer==null && !type.binaryFloat()) return this;
        List<TypedValue> exact=typedChoices(points,type);
        return exact.isEmpty()?this:new NumericRange(min,max,scale,exact);
    }

    NumericRange withChoiceType(SqlType type) {
        if (choices.isEmpty() || type!=null && type.sameDomain(choices.get(0).type())) return this;
        boolean representable=type!=null && (type.binaryFloat()?exactInBinary(type.precision==24):fits(type));
        if (!representable)
            return new NumericRange(min,max,scale,Collections.emptyList(),excludesZero);
        List<NumericRange> points=new ArrayList<>(choices.size());
        for (TypedValue choice:choices) points.add(choice.numericRange());
        return withPoints(points,type);
    }

    NumericRange unionRows(NumericRange other,SqlType type) {
        if (!enumerable() || !other.enumerable()) return union(other);
        Outcomes outcomes=new Outcomes();
        outcomes.add(discrete(type));
        outcomes.add(other.discrete(type));
        return outcomes.domain(type);
    }
    private boolean enumerable() {
        if (!choices.isEmpty() || exact()!=null) return true;
        long count=cardinalityBound();
        return count>0 && count<=64;
    }

    static NumericRange point(BigDecimal value) {
        // A nonpositive scale already proves an integer. Stripping another
        // trailing zero at Integer.MIN_VALUE would underflow BigDecimal.scale.
        int fractional=value.scale()<=0?0:Math.max(0,value.stripTrailingZeros().scale());
        return new NumericRange(value,value,fractional);
    }
    private static boolean boundedScale(BigDecimal value) {
        return Math.abs((long)value.scale())<=Dialect.MAX_EXACT_PRECISION;
    }

    /** Non-null discrete values representable between the two inclusive endpoints. */
    long cardinalityBound() {
        if (!choices.isEmpty()) return choices.size();
        if (min.compareTo(max)==0) return 1;
        if (scale<0 || scale>Dialect.MAX_EXACT_PRECISION || min.compareTo(max)>0 ||
                !boundedScale(min) || !boundedScale(max)) return RowBounds.UNKNOWN;
        BigDecimal steps=max.subtract(min).movePointRight(scale);
        if (steps.compareTo(BigDecimal.valueOf(Long.MAX_VALUE))>=0) return RowBounds.UNKNOWN;
        return steps.longValue()+(excludesZero && min.signum()<0 && max.signum()>0?0:1);
    }

    static NumericRange choiceDomain(TypedValue value,SqlType type,Dialect db,int at) throws SqlProblem {
        if (value==null || type==null || db==null || !type.knownNumericDomain(db))
            throw new SqlProblem("NULL_CHOICE_TYPE_OR_EVALUATION_REQUIRED",at);
        if (value.nullability()==TypedValue.Nullability.NULL_ONLY) return null;
        NumericRange range=NumericRange.projected(value);
        if (range==null) {
            if (type.needsFiniteEvidence(db) && (!(value instanceof Scalar) ||
                    ((Scalar)value).field==null || !((Scalar)value).field.finite))
                throw new SqlProblem("NULL_CHOICE_TYPE_OR_EVALUATION_REQUIRED",at);
            range=NumericRange.declared(type);
        }
        if (!range.fits(type)) throw new SqlProblem("NULL_CHOICE_TYPE_OR_EVALUATION_REQUIRED",at);
        return range;
    }

    static NumericRange declared(SqlType type) {
        if (type.integer!=null) return type.integer.range();
        return type.decimalRange();
    }
    // Value precision is separate from the declared SQL/JDBC result scale.
    boolean exactAtScale(int digits) {
        if (scale<=digits) return true;
        if (exact()!=null) return min.scale()<=digits || min.stripTrailingZeros().scale()<=digits;
        if (choices.isEmpty()) return false;
        for (TypedValue choice:choices) {
            BigDecimal value=choice.knownNumber();
            if (value==null || value.scale()>digits && value.stripTrailingZeros().scale()>digits) return false;
        }
        return true;
    }

    private static final BigDecimal FLOAT_INTEGER_LIMIT=BigDecimal.valueOf(1L<<24);
    private static final BigDecimal DOUBLE_INTEGER_LIMIT=BigDecimal.valueOf(1L<<53);

    // An interval needs a proof for every point. Discrete alternatives can
    // also prove dyadic fractions or individual values outside the dense range.
    boolean exactInBinary(boolean single) {
        BigDecimal limit=single?FLOAT_INTEGER_LIMIT:DOUBLE_INTEGER_LIMIT;
        if (min.abs().compareTo(limit)<=0 && max.abs().compareTo(limit)<=0 && exactAtScale(0)) return true;
        if (exact()!=null) return binaryPoint(min,single);
        if (choices.isEmpty()) return false;
        for (TypedValue choice:choices)
            if (!binaryPoint(choice.knownNumber(),single)) return false;
        return true;
    }

    private static boolean binaryPoint(BigDecimal value,boolean single) {
        if (value==null) return false;
        if (value.signum()==0) return true;
        long exponent=(long)value.precision()-value.scale()-1;
        if (exponent < (single?-45:-324) || exponent > (single?38:308) || value.precision()>1100) return false;
        double converted=single?value.floatValue():value.doubleValue();
        // valueOf would compare the rounded display string, accepting 0.1.
        return Double.isFinite(converted) && new BigDecimal(converted).compareTo(value)==0;
    }

    // Report the declared destination and the failing constraint, never a
    // literal, actual bound, or an inferred precision derived from business data.
    static SqlProblem castFailure(String code,SqlType output,int at,String role) {
        return new SqlProblem(code,at,role,"CAST "+role+" → "+SqlType.evidence(output));
    }

    void requireCast(SqlType output,int at) throws SqlProblem {
        if (output==null || output.scale==null || output.integer==null && output.precision==null)
            throw castFailure("CAST_VALUE_DOMAIN_REQUIRED",output,at,"DOMAIN");
        if (!exactAtScale(output.scale))
            throw castFailure("DECIMAL_ROUNDING_REQUIRED",output,at,"SCALE");
        if (!fits(output))
            throw castFailure("DECIMAL_PRECISION_OVERFLOW",output,at,"PRECISION");
    }

    boolean fits(SqlType type) {
        if (type==null || type.scale==null || type.integer==null && type.precision==null) return false;
        if (!exactAtScale(type.scale)) return false;
        try { return type.exactNumber(min)!=null && type.exactNumber(max)!=null; }
        catch (ArithmeticException inexact) { return false; }
    }
    BigDecimal exact() { return min.compareTo(max)==0?min:null; }

    static boolean disjoint(TypedValue left,TypedValue right) {
        return disjoint(left,right,projected(left),projected(right));
    }

    static boolean disjoint(TypedValue left,TypedValue right,NumericRange firstRange,NumericRange secondRange) {
        if (firstRange==null || secondRange==null) return false;
        if (firstRange.intersection(secondRange)==null) return true;
        if (left.numericAlternatives().isEmpty() && right.numericAlternatives().isEmpty()) return false;
        List<TypedValue> a=NumericRange.leaves(left),b=NumericRange.leaves(right);
        if (a.size()*b.size()>64) return separatedIntervals(a,b);
        boolean compared=false;
        for (TypedValue x:a) for (TypedValue y:b) {
            if (x.nullability()==TypedValue.Nullability.NULL_ONLY || y.nullability()==TypedValue.Nullability.NULL_ONLY) continue;
            NumericRange first=x.numericRange(),second=y.numericRange();
            if (first==null || second==null || first.intersection(second)!=null)
                return false;
            compared=true;
        }
        return compared;
    }

    // Large branch sets need no Cartesian expansion when the intervals
    // themselves are separate. Overlapping hulls are inconclusive here.
    private static boolean separatedIntervals(List<TypedValue> a,List<TypedValue> b) {
        List<NumericRange> left=intervals(a),right=intervals(b);
        if (left.isEmpty() || right.isEmpty()) return false;
        int i=0,j=0;
        while (i<left.size() && j<right.size()) {
            NumericRange x=left.get(i),y=right.get(j);
            if (x.max.compareTo(y.min)<0) i++;
            else if (y.max.compareTo(x.min)<0) j++;
            else return false;
        }
        return true;
    }

    static List<NumericRange> branchRanges(TypedValue value) {
        return value.numericAlternatives().isEmpty()?Collections.emptyList():intervals(leaves(value));
    }

    private static List<NumericRange> intervals(List<TypedValue> branches) {
        List<NumericRange> result=new ArrayList<>(branches.size());
        for (TypedValue branch:branches) {
            if (branch.nullability()==TypedValue.Nullability.NULL_ONLY) continue;
            NumericRange range=branch.numericRange();
            if (range==null) return Collections.emptyList();
            result.add(range);
        }
        result.sort(Comparator.comparing(range->range.min));
        return result;
    }

    /** An interval can contain gaps from the decimal grid, predicates or finite alternatives. */
    boolean mayContain(BigDecimal value) {
        if (value.compareTo(min)<0 || value.compareTo(max)>0 || excludesZero && value.signum()==0) return false;
        if (value.scale()>scale && value.stripTrailingZeros().scale()>scale) return false;
        if (choices.isEmpty()) return true;
        // typedChoices sorts by numeric value. Comparison must ignore
        // representational scale without allocating another decimal key.
        int lo=0,hi=choices.size()-1;
        while (lo<=hi) {
            int mid=(lo+hi)>>>1;
            int order=choices.get(mid).knownNumber().compareTo(value);
            if (order==0) return true;
            if (order<0) lo=mid+1;
            else hi=mid-1;
        }
        return false;
    }

    /** Every reachable non-NULL value must fit. Endpoints alone cannot
     * prove membership in a finite contract with holes. */
    boolean covers(TypedValue input) {
        if (input.nullability()==TypedValue.Nullability.NULL_ONLY) return true;
        return coversRange(projected(input));
    }

    boolean coversRange(NumericRange actual) {
        if (actual==null) return false;
        if (actual.exact()!=null) return mayContain(actual.exact());
        if (!choices.isEmpty() && actual.choices.size()>choices.size()) return false;
        if (!actual.choices.isEmpty()) {
            for (TypedValue point:actual.choices)
                if (point.knownNumber()==null || !mayContain(point.knownNumber())) return false;
            return true;
        }
        if (actual.scale>scale || !mayContain(actual.min) || !mayContain(actual.max)) return false;
        if (choices.isEmpty()) return !excludesZero || !actual.mayContain(BigDecimal.ZERO);
        BigDecimal steps=actual.max.subtract(actual.min).movePointRight(actual.scale);
        if (steps.compareTo(BigDecimal.valueOf(choices.size()))>0) return false;
        BigDecimal unit=BigDecimal.ONE.scaleByPowerOfTen(-actual.scale);
        for (BigDecimal n=actual.min;n.compareTo(actual.max)<=0;n=n.add(unit))
            if (actual.mayContain(n) && !mayContain(n)) return false;
        return true;
    }

    NumericRange intersection(NumericRange other) {
        BigDecimal lower=min.max(other.min),upper=max.min(other.max);
        if (lower.compareTo(upper)>0) return null;
        int digits=Math.min(scale,other.scale);
        if (choices.isEmpty() && other.choices.isEmpty()) {
            // The coarser decimal grid is shared by both operands. Fractional
            // bounds may overlap without admitting even one common value.
            if (digits>=0 && digits<=Dialect.MAX_EXACT_PRECISION && boundedScale(lower) && boundedScale(upper)) {
                if (lower.scale()>digits) lower=lower.setScale(digits,java.math.RoundingMode.CEILING);
                if (upper.scale()>digits) upper=upper.setScale(digits,java.math.RoundingMode.FLOOR);
                if (lower.compareTo(upper)>0) return null;
            }
            boolean nonzero=excludesZero || other.excludesZero;
            if (nonzero && (lower.signum()==0 || upper.signum()==0)) {
                BigDecimal unit=BigDecimal.ONE.scaleByPowerOfTen(-digits);
                if (lower.signum()==0) lower=unit;
                if (upper.signum()==0) upper=unit.negate();
                if (lower.compareTo(upper)>0) return null;
            }
            return new NumericRange(lower,upper,digits,Collections.emptyList(),nonzero);
        }
        if (choices.isEmpty()) return other.intersection(this);
        List<TypedValue> retained=new ArrayList<>();
        int index=0;
        // Both lists are sorted exact alternatives. Intervals may include values in neither arm.
        for (TypedValue choice:choices) {
            BigDecimal value=choice.knownNumber();
            if (other.excludesZero && value.signum()==0) continue;
            if (value.compareTo(lower)<0 || value.compareTo(upper)>0 ||
                    value.stripTrailingZeros().scale()>digits) continue;
            if (!other.choices.isEmpty()) {
                while (index<other.choices.size() && other.choices.get(index).knownNumber().compareTo(value)<0) index++;
                if (index==other.choices.size()) break;
                if (other.choices.get(index).knownNumber().compareTo(value)!=0) continue;
            }
            retained.add(choice);
        }
        return retained.isEmpty()?null:retained(retained,digits);
    }

    private static NumericRange retained(List<TypedValue> sorted,int digits) {
        BigDecimal first=sorted.get(0).knownNumber();
        if (sorted.size()==1) return point(first);
        return new NumericRange(first,sorted.get(sorted.size()-1).knownNumber(),digits,
                Collections.unmodifiableList(sorted));
    }

    // A rounded value may occupy only multiples of 10, 100, ... even
    // though its declared decimal scale is zero or positive.
    NumericRange quantized(int digits,SqlType type) {
        if (digits>=0 || digits< -128 || exact()!=null || !choices.isEmpty() || !fits(type)) return this;
        BigDecimal unit=BigDecimal.ONE.scaleByPowerOfTen(-digits);
        if (max.subtract(min).compareTo(unit.multiply(BigDecimal.valueOf(63)))>0 ||
                min.remainder(unit).signum()!=0 || max.remainder(unit).signum()!=0) return this;
        Outcomes grid=new Outcomes();
        for (BigDecimal n=min;n.compareTo(max)<=0;n=n.add(unit))
            if (!excludesZero || n.signum()!=0) grid.add(point(n));
        return grid.domain(type);
    }

    NumericRange discrete(SqlType type) {
        if (exact()!=null || !choices.isEmpty()) return this;
        NumericRange result=excluding(Collections.emptyList(),type);
        return result==null?this:result;
    }

    // Compare decimal keys by value. Edge runs must not depend on list order.
    NumericRange excluding(Collection<BigDecimal> values,SqlType type) {
        if (values.size()>64 || !fits(type) || scale<0 || scale>Dialect.MAX_EXACT_PRECISION) return this;
        Set<BigDecimal> removed=new TreeSet<>(values);
        if (excludesZero) removed.add(BigDecimal.ZERO);
        List<NumericRange> kept=new ArrayList<>();
        if (!choices.isEmpty()) {
            for (TypedValue choice:choices)
                if (!removed.contains(choice.knownNumber())) kept.add(choice.numericRange());
        } else {
            int digits=Math.min(scale,type.scale);
            BigDecimal unit=BigDecimal.ONE.scaleByPowerOfTen(-digits);
            BigDecimal lower=min,upper=max;
            while (removed.contains(lower)) lower=lower.add(unit);
            while (removed.contains(upper)) upper=upper.subtract(unit);
            if (lower.compareTo(upper)>0) return null;
            NumericRange interval=new NumericRange(lower,upper,digits,Collections.emptyList(),removed.contains(BigDecimal.ZERO));
            if (upper.subtract(lower).compareTo(unit.multiply(BigDecimal.valueOf(63L+removed.size())))>0) return interval;
            for (BigDecimal n=lower;n.compareTo(upper)<=0;n=n.add(unit)) {
                if (removed.contains(n)) continue;
                if (kept.size()==64) return interval;
                kept.add(point(n));
            }
        }
        if (kept.isEmpty()) return null;
        if (kept.size()==1) return kept.get(0);
        return new NumericRange(kept.get(0).min,kept.get(kept.size()-1).max,scale).withPoints(kept,type);
    }

    /** Exact comparison on a fixed decimal grid. A wide interval with an interior
     * hole stays conservative unless its alternatives can be bounded. */
    NumericRange constrained(Condition.Op op,BigDecimal bound,SqlType type) {
        if (type==null || type.scale==null || Math.abs((long)type.scale)>Dialect.MAX_EXACT_PRECISION ||
                bound==null || !boundedScale(bound)) return this;
        BigDecimal unit=BigDecimal.ONE.scaleByPowerOfTen(-type.scale);
        BigDecimal lower=min,upper=max;
        // Round only the comparison boundary onto the column grid, never a stored value.
        switch (op) {
            case GT: lower=lower.max(bound.setScale(type.scale,java.math.RoundingMode.FLOOR).add(unit)); break;
            case GE: lower=lower.max(bound.setScale(type.scale,java.math.RoundingMode.CEILING)); break;
            case LT: upper=upper.min(bound.setScale(type.scale,java.math.RoundingMode.CEILING).subtract(unit)); break;
            case LE: upper=upper.min(bound.setScale(type.scale,java.math.RoundingMode.FLOOR)); break;
            case NE: return excluding(Collections.singletonList(bound),type);
            default: return this;
        }
        return lower.compareTo(upper)>0?null:intersection(new NumericRange(lower,upper,type.scale));
    }

    NumericRange union(NumericRange other) {
        return new NumericRange(min.min(other.min),max.max(other.max),Math.max(scale,other.scale),
                Collections.emptyList(),excludesZero && other.excludesZero);
    }

    /** Visit transparent choices without recursion. Fall back to the proven outer interval on exhaustion. */
    static List<TypedValue> leaves(TypedValue root) {
        Deque<TypedValue> pending=new ArrayDeque<>();
        List<TypedValue> values=new ArrayList<>();
        pending.push(root);
        int remaining=128;
        while (!pending.isEmpty()) {
            TypedValue node=pending.pop();
            List<? extends TypedValue> next=node.numericAlternatives();
            if (--remaining<0 || next.size()>remaining || pending.size()+values.size()+next.size()>64)
                return Collections.singletonList(root);
            if (next.isEmpty()) values.add(node);
            else for (int i=next.size()-1;i>=0;i--) {
                TypedValue child=next.get(i);
                if (child==null) return Collections.singletonList(root);
                pending.push(child);
            }
        }
        return values;
    }

    // Evaluate small numeric grids without replacing the typed input in the IR.
    // NULL and unknown states belong to the original operand, never a sample.
    static List<TypedValue> evaluationInputs(TypedValue value) {
        if (value.nullability()==TypedValue.Nullability.UNKNOWN ||
                value.nullability()==TypedValue.Nullability.NULL_ONLY) return Collections.singletonList(value);
        List<TypedValue> branches=leaves(value);
        // Projected points describe non-null values only. Preserve the outer
        // state even if every nested alternative is a non-null literal.
        if (value.nullability()==TypedValue.Nullability.NULLABLE &&
                branches.stream().allMatch(v->v.nullability()==TypedValue.Nullability.NOT_NULL)) {
            if (branches.size()>=64) return Collections.singletonList(value);
            branches=new ArrayList<>(branches);
            branches.add(Scalar.sqlNull(value.type()));
        }
        List<TypedValue> expanded=null;
        for (int i=0;i<branches.size();i++) {
            TypedValue branch=branches.get(i);
            NumericRange domain=branch.numericRange();
            boolean nullable=branch.nullability()==TypedValue.Nullability.NULLABLE;
            if (domain!=null && domain.exact()==null && domain.choices.isEmpty() &&
                    (nullable || branch.nullability()==TypedValue.Nullability.NOT_NULL) && domain.enumerable()) {
                int prior=expanded==null?i:expanded.size();
                long required=prior+domain.cardinalityBound()+(nullable?1:0)+branches.size()-i-1;
                if (required>64) return branches;
                List<TypedValue> values=domain.discrete(branch.type()).choices;
                if (!values.isEmpty()) {
                    if (expanded==null) expanded=new ArrayList<>(branches.subList(0,i));
                    expanded.addAll(values);
                    if (nullable) expanded.add(Scalar.sqlNull(branch.type()));
                    continue;
                }
            }
            if (expanded!=null) expanded.add(branch);
        }
        return expanded==null?branches:expanded;
    }

    /** Every possible non-null value must have the same residue, not only the endpoints. */
    static boolean uniformResidue(TypedValue value,BigDecimal multiplier,BigDecimal modulus) {
        NumericRange range=value.numericRange();
        if (range==null || range.scale!=0 || modulus.signum()<=0) return false;
        if (range.exact()!=null || multiplier.remainder(modulus).signum()==0) return true;
        List<NumericRange> points=exactChoices(value);
        if (points.isEmpty()) return false;
        for (NumericRange point:points)
            if (point.min.subtract(range.min).multiply(multiplier).remainder(modulus).signum()!=0) return false;
        return true;
    }

    /** Empty means that the interval, rather than a finite set of points, is the available proof. */
    static List<NumericRange> exactChoices(TypedValue value) {
        if (value.numericAlternatives().isEmpty()) return Collections.emptyList();
        List<NumericRange> ranges=new ArrayList<>();
        for (TypedValue branch:leaves(value)) {
            if (branch.nullability()==TypedValue.Nullability.NULL_ONLY) continue;
            NumericRange range=branch.numericRange();
            if (range==null || range.exact()==null) return Collections.emptyList();
            ranges.add(range);
        }
        return ranges;
    }

    /** Stream a finite product without retaining one object per caller pair.
     * An interval or a 65th distinct result disables enumeration, never validation. */
    static final class Outcomes {
        private NavigableMap<BigDecimal,NumericRange> points=new TreeMap<>();
        private NumericRange bounds;
        private boolean sawNull;

        void addNull() { sawNull=true; }

        TypedValue.Nullability observedNullability() {
            if (bounds==null) return sawNull?TypedValue.Nullability.NULL_ONLY:TypedValue.Nullability.UNKNOWN;
            return sawNull?TypedValue.Nullability.NULLABLE:TypedValue.Nullability.NOT_NULL;
        }

        void add(NumericRange next) {
            bounds=bounds==null?next:bounds.union(next);
            if (points==null) return;
            if (next.exact()!=null) recordPoint(next);
            else if (next.choices.isEmpty()) points=null;
            else for (TypedValue choice:next.choices) {
                recordPoint(choice.numericRange());
                if (points==null) break;
            }
        }

        private void recordPoint(NumericRange point) {
            points.put(point.min,point);
            if (points.size()>64) points=null;
        }

        NumericRange bounds() { return bounds; }
        NumericRange domain(SqlType type) {
            return bounds==null?null:bounds.withPoints(distinct(),type);
        }
        List<NumericRange> distinct() {
            return points==null || points.size()<2?Collections.emptyList():
                    Collections.unmodifiableList(new ArrayList<>(points.values()));
        }
    }

    static List<TypedValue> typedChoices(List<NumericRange> ranges,SqlType result) {
        if (ranges.isEmpty()) return Collections.emptyList();
        Set<BigDecimal> seen=new TreeSet<>();
        List<TypedValue> outcomes=new ArrayList<>();
        for (NumericRange range:ranges) {
            if (result==null || range==null || range.exact()==null) return Collections.emptyList();
            // Reuse the same precision and scale proof as the enclosing
            // expression. Incomplete choices never become null TreeSet keys.
            BigDecimal point=result.knownResult(range,TypedValue.Nullability.NOT_NULL);
            if (point==null) return Collections.emptyList();
            seen.add(point);
            if (seen.size()>64) return Collections.emptyList();
        }
        for (BigDecimal value:seen) outcomes.add(Scalar.literal(value,result));
        return Collections.unmodifiableList(outcomes);
    }

    /** Preserve gaps across a branch join only when every non-null outcome is enumerable. */
    static NumericRange alternatives(Iterable<? extends TypedValue> branches,SqlType output) {
        Outcomes outcomes=new Outcomes();
        for (TypedValue branch:branches) {
            if (branch==null) return null;
            if (branch.nullability()==TypedValue.Nullability.NULL_ONLY) continue;
            NumericRange range=projected(branch);
            if (range==null) return null;
            outcomes.add(range.enumerable()?range.discrete(output):range);
        }
        return outcomes.domain(output);
    }

    NumericRange add(NumericRange other) {
        if (other.exact()!=null && other.min.signum()==0) return this;
        if (exact()!=null && min.signum()==0) return other;
        return sum(other,false);
    }

    NumericRange subtract(NumericRange other) {
        if (other.exact()!=null && other.min.signum()==0) return this;
        return sum(other,true);
    }

    // Cancellation requires a matching point on both decimal grids. Probe
    // the bounded sparse side before discarding gaps in the result envelope.
    private NumericRange sum(NumericRange other,boolean subtract) {
        BigDecimal low=subtract?min.subtract(other.max):min.add(other.min);
        BigDecimal high=subtract?max.subtract(other.min):max.add(other.max);
        boolean nonzero=low.signum()<0 && high.signum()>0 && !canCancel(other,subtract);
        return new NumericRange(low,high,Math.max(scale,other.scale),Collections.emptyList(),nonzero);
    }

    private boolean canCancel(NumericRange other,boolean subtract) {
        if (exact()!=null) return other.mayContain(subtract?min:min.negate());
        if (other.exact()!=null) return mayContain(subtract?other.min:other.min.negate());
        if (!choices.isEmpty()) {
            for (TypedValue point:choices) {
                BigDecimal number=point.knownNumber();
                if (other.mayContain(subtract?number:number.negate())) return true;
            }
            return false;
        }
        if (!other.choices.isEmpty()) return other.canCancel(this,subtract);
        return intersection(subtract?other:other.negate())!=null;
    }
    // Transform the actual candidate set before falling back to an interval.
    // Opposite signs may collapse to one magnitude. Never invent the smallest
    // positive tick of the decimal grid when no branch can produce it.
    private NumericRange signedPoints(boolean magnitude) {
        Outcomes outcomes=new Outcomes();
        for (TypedValue choice:choices) {
            BigDecimal value=choice.knownNumber();
            outcomes.add(point(magnitude?value.abs():value.negate()));
        }
        return outcomes.domain(choices.get(0).type());
    }

    NumericRange negate() {
        if (!choices.isEmpty()) return signedPoints(false);
        return new NumericRange(max.negate(),min.negate(),scale,Collections.emptyList(),excludesZero);
    }
    NumericRange multiply(NumericRange other) {
        BigDecimal a=min.multiply(other.min), b=min.multiply(other.max);
        BigDecimal c=max.multiply(other.min), d=max.multiply(other.max);
        return new NumericRange(a.min(b).min(c).min(d),a.max(b).max(c).max(d),scale+other.scale,
                Collections.emptyList(),excludesZero && other.excludesZero);
    }
    NumericRange absolute() {
        if (min.signum()>=0) return this;
        if (max.signum()<=0) return negate();
        if (!choices.isEmpty()) return signedPoints(true);
        return new NumericRange(excludesZero?BigDecimal.ONE.scaleByPowerOfTen(-scale):BigDecimal.ZERO,
                min.abs().max(max),scale);
    }
    @Override public boolean equals(Object other) {
        if (!(other instanceof NumericRange)) return false;
        NumericRange range=(NumericRange)other;
        return excludesZero==range.excludesZero && scale==range.scale && min.compareTo(range.min)==0 && max.compareTo(range.max)==0 &&
                choices.equals(range.choices);
    }
    @Override public int hashCode() { return Objects.hash(min.stripTrailingZeros(),max.stripTrailingZeros(),scale,choices,excludesZero); }
}
