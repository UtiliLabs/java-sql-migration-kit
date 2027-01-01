package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/** A proven fixed-point operation before its explicit result cast. */
final class NumericRounding implements TypedValue {
    enum Operation {
        FLOOR(RoundingMode.FLOOR), CEIL(RoundingMode.CEILING), ROUND(RoundingMode.HALF_UP), TRUNC(RoundingMode.DOWN);
        final RoundingMode mode;
        Operation(RoundingMode mode) { this.mode=mode; }

        boolean needsScale(Dialect db) {
            return (this==ROUND || this==TRUNC) && (db.has(Dialect.Feature.ROUND_MODE_ARGUMENT) ||
                    this==TRUNC && db.has(Dialect.Feature.TRUNCATE_SCALE));
        }
        boolean accepts(Dialect db,int count) {
            if (this==FLOOR || this==CEIL) return count==1;
            return count>=(needsScale(db)?2:1) && count<=(db.has(Dialect.Feature.ROUND_MODE_ARGUMENT)?3:2);
        }
    }

    final Operation operation;
    final TypedValue operand;
    final int scale,scaleSlot;
    final SqlType result;
    final BigDecimal known;
    private final NumericRange range;
    private final List<TypedValue> outcomes;
    final Span function,third;
    final int closing;
    final Span scaleArgument;

    NumericRounding(Operation operation,TypedValue operand,int scale,SqlType result,Span function,Span third,int closing,
                    Span scaleArgument,DialectProfile origin,Dialect to) throws SqlProblem {
        this(operation,operand,scale,result,function,third,closing,scaleArgument,origin,to,0);
    }

    NumericRounding(Operation operation,TypedValue operand,int scale,SqlType result,Span function,Span third,int closing,
                    Span scaleArgument,DialectProfile origin,Dialect to,int scaleSlot) throws SqlProblem {
        this.scaleSlot=scaleSlot;
        this.operation=operation; this.operand=operand; this.scale=scale; this.result=result;
        this.function=function; this.third=third; this.closing=closing; this.scaleArgument=scaleArgument;
        Dialect from=origin.dialect;
        requireVersion(origin);
        if (operand.type()==null || operand.type().family!=SqlType.Family.EXACT_DECIMAL ||
                !operand.type().knownNumericDomain(from) || operand.type().precision>38 || operand instanceof Scalar && ((Scalar)operand).rawBind)
            throw new SqlProblem("ROUNDING_EXACT_INPUT_REQUIRED",function.start);
        if ((from.has(Dialect.Feature.ROUNDING_INTEGER_LIMIT) || to.has(Dialect.Feature.ROUNDING_INTEGER_LIMIT)) && operand.type().precision-operand.type().scale>18)
            throw new SqlProblem("ROUNDING_INTERMEDIATE_RANGE_REQUIRED",function.start);
        List<NumericRange> inputs=NumericRange.branchRanges(operand);
        if (from.has(Dialect.Feature.NEGATIVE_TIE_REVIEW) || to.has(Dialect.Feature.NEGATIVE_TIE_REVIEW)) checkTies(inputs);
        if (operand.nullability()==Nullability.NULL_ONLY) {
            known=null;
            range=null;
            outcomes=Collections.emptyList();
            return;
        }
        NumericRange bounds=operand.numericRange();
        if (bounds==null) bounds=NumericRange.declared(operand.type());
        // Rounding is monotone on each closed interval. Project intervals
        // separately so a gap never introduces a zero or a negative tie.
        if (inputs.isEmpty()) range=project(bounds);
        else {
            NumericRange.Outcomes actual=new NumericRange.Outcomes();
            for (NumericRange input:inputs) actual.add(project(input));
            range=actual.domain(result);
        }
        outcomes=range.choices;
        if (!range.fits(result)) throw new SqlProblem("ROUNDING_RESULT_DOMAIN_LOSS",function.start);
        checkIntermediate(range.min,from,to);
        checkIntermediate(range.max,from,to);
        known=result.knownResult(range,operand.nullability());
    }

    private NumericRange project(NumericRange bounds) {
        BigDecimal lower=rounded(bounds.min),upper=rounded(bounds.max);
        if (lower.compareTo(upper)==0) return NumericRange.point(lower);
        NumericRange rounded=new NumericRange(lower,upper,Math.min(bounds.scale,Math.max(0,scale)));
        if (bounds.excludesZero && scale>=bounds.scale) rounded=rounded.provenNonzero();
        return rounded.quantized(scale,result);
    }

    BigDecimal rounded(BigDecimal value) { return value.setScale(scale,operation.mode); }

    private void requireVersion(DialectProfile profile) throws SqlProblem {
        if (operation==Operation.ROUND || operation==Operation.TRUNC)
            SqlPlan.Feature.EXACT_ROUND_TRUNC.require(profile,function.start);
    }

    private void checkTies(List<NumericRange> inputs) throws SqlProblem {
        if (operation!=Operation.ROUND || scale>=operand.type().scale ||
                operand.nullability()==Nullability.NULL_ONLY) return;
        NumericRange bounds=operand.numericRange();
        if (bounds!=null && (bounds.min.signum()>=0 || scale>=bounds.scale)) return;
        if (inputs.isEmpty()) inputs=Collections.singletonList(bounds);
        for (NumericRange input:inputs) {
            if (input==null) throw new SqlProblem("ROUNDING_NEGATIVE_TIE_PROFILE_REQUIRED",function.start);
            if (input.min.signum()>=0 || input.scale<=scale) continue;
            // Reflect the negative interval and find its first half step. Sparse
            // alternatives are checked separately so gaps cannot introduce ties.
            BigDecimal lower=input.max.min(BigDecimal.ZERO).negate().scaleByPowerOfTen(scale);
            BigDecimal upper=input.min.negate().scaleByPowerOfTen(scale);
            BigDecimal half=BigDecimal.valueOf(5,1);
            BigDecimal first=lower.subtract(half).setScale(0,RoundingMode.CEILING).add(half);
            if (first.compareTo(upper)<=0)
                throw new SqlProblem("ROUNDING_NEGATIVE_TIE_PROFILE_REQUIRED",function.start);
        }
    }

    private void checkIntermediate(BigDecimal value,Dialect from,Dialect to) throws SqlProblem {
        if (!from.has(Dialect.Feature.ROUND_MODE_ARGUMENT) && !to.has(Dialect.Feature.ROUND_MODE_ARGUMENT)) return;
        SqlType intermediate=operation==Operation.ROUND || operation==Operation.TRUNC?operand.type():
                SqlType.decimal("DECIMAL",38,operand.type().scale);
        fits(intermediate,value,"ROUNDING_INTERMEDIATE_OVERFLOW");
    }

    private BigDecimal fits(SqlType type,BigDecimal value,String diagnostic) throws SqlProblem {
        BigDecimal converted;
        try { converted=type.exactNumber(value); }
        catch (ArithmeticException rounding) { throw new SqlProblem(diagnostic,function.start); }
        if (converted==null) throw new SqlProblem(diagnostic,function.start);
        return converted;
    }

    @Override public String operationEvidence() { return operation+"("+operand.domainEvidence()+")"; }
    @Override public SqlType type() { return result; }
    @Override public boolean safeToRepeat() { return operand.safeToRepeat(); }
    @Override public NumericRange numericRange() { return range; }
    @Override public List<TypedValue> numericAlternatives() { return outcomes; }
    @Override public BigDecimal knownNumber() { return known; }
    @Override public Nullability nullability() { return operand.nullability(); }
    @Override public TypedValue nullPreservingInput() { return operand; }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof NumericRounding)) return false;
        NumericRounding value=(NumericRounding)other;
        return operation==value.operation && scale==value.scale && scaleSlot==value.scaleSlot && result.sameNumericDomain(value.result) &&
                TypedValue.sameResult(operand,value.operand) && Objects.equals(known,value.known) &&
                Objects.equals(range,value.range) && outcomes.equals(value.outcomes);
    }

    List<TextEdit> edits(SqlSyntax syntax,DialectProfile destination) throws SqlProblem {
        requireVersion(destination);
        Dialect target=destination.dialect;
        List<TextEdit> edits=new ArrayList<>(2);
        String before=function.in(syntax.sql),after=FunctionContracts.roundingName(operation,target);
        boolean ceilingAlias=operation==Operation.CEIL && target.has(Dialect.Feature.CEILING_ALIAS) && Token.sameWord(before,"CEILING");
        if (syntax.dialect!=target && !ceilingAlias && !Token.sameWord(before,after)) {
            after=FunctionContracts.builtinCase(before,after);
            edits.add(new TextEdit(function,before,after,Rule.NUMERIC_ROUNDING.id));
        }
        boolean argumentRequired=operation.needsScale(target);
        boolean truncateMode=operation==Operation.TRUNC && target.has(Dialect.Feature.ROUND_MODE_ARGUMENT);
        if (third!=null && !target.has(Dialect.Feature.ROUND_MODE_ARGUMENT)) {
            String removed=third.in(syntax.sql);
            if (!removed.matches(",[ \\t]*[+-]?[0-9]{1,10}"))
                throw new SqlProblem("ROUNDING_ARGUMENT_TRIVIA_REQUIRED",third.start);
            edits.add(new TextEdit(third,removed,"",Rule.NUMERIC_ROUNDING.id));
        } else if ((operation==Operation.ROUND || operation==Operation.TRUNC) && scaleArgument==null && argumentRequired) {
            edits.add(new TextEdit(new Span(closing,closing),"",truncateMode?", 0, 1":", 0",Rule.NUMERIC_ROUNDING.id));
        } else if (truncateMode && third==null) {
            edits.add(new TextEdit(new Span(closing,closing),"",", 1",Rule.NUMERIC_ROUNDING.id));
        }
        return edits;
    }
}
