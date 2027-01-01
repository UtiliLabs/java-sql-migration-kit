package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.math.BigDecimal;
import java.util.*;

/** Division semantics are selected by the operand types before the result cast. */
final class NumericDivision implements TypedValue {
    private final boolean remainder;
    private final IntegerType integral;
    final TypedValue dividend,divisor;
    private final SqlType output;
    private final BigDecimal known;
    private final NumericRange range;
    private final Nullability state;
    final Span function,separator;
    final int start,end;
    final boolean parenthesized;

    NumericDivision(boolean remainder,TypedValue dividend,TypedValue divisor,SqlType output,Span function,Span separator,
                    int start,int end,boolean parenthesized,Dialect from,Dialect to,RowBounds.NumericInputs inputs) throws SqlProblem {
        this.remainder=remainder; this.dividend=dividend; this.divisor=divisor; this.output=output;
        this.function=function; this.separator=separator; this.start=start; this.end=end; this.parenthesized=parenthesized;
        checkOperand(dividend,from,1);
        checkOperand(divisor,from,2);
        IntegerType left=dividend.type().integer,right=divisor.type().integer;
        if (left!=null || right!=null) {
            if (left==null || right==null || !left.quotientOperand() || !right.quotientOperand() ||
                    !integerDomain(from,left,right) || !integerDomain(to,left,right))
                throw new SqlProblem("DIVISION_INTEGER_SEMANTICS_REQUIRED",separator.start);
            integral=left.covers(right)?left:right;
        } else {
            integral=null;
            if (output.integer!=null) throw new SqlProblem("DIVISION_RESULT_DOMAIN_REQUIRED",separator.start);
        }
        if (integral==null && remainder && (from.has(Dialect.Feature.MOD_FUNCTION_ONLY) || to.has(Dialect.Feature.MOD_FUNCTION_ONLY)) && dividend.type().precision+divisor.type().precision>36)
            throw new SqlProblem("DIVISION_INTERMEDIATE_DOMAIN_REQUIRED",separator.start);
        List<RowBounds.Operands> pairs=inputs==null?Collections.emptyList():inputs.pairs(dividend,divisor);
        ArithmeticValue.Relation relation=pairs.isEmpty()?ArithmeticValue.relation(dividend,divisor):
                ArithmeticValue.Relation.INDEPENDENT;
        List<TypedValue> numerators=pairs.isEmpty() && relation==ArithmeticValue.Relation.INDEPENDENT?
                NumericRange.evaluationInputs(dividend):Collections.emptyList();
        List<TypedValue> denominators=pairs.isEmpty()?NumericRange.evaluationInputs(divisor):Collections.emptyList();
        NumericRange.Outcomes values=new NumericRange.Outcomes();
        for (RowBounds.Operands pair:pairs) {
            if (pair.right.value==null) { values.addNull(); continue; }
            if (pair.right.value.signum()==0) throw divisorIssue("ROW_ZERO");
            if (pair.left.value==null) { values.addNull(); continue; }
            values.add(outcome(pair.left.numericRange(),pair.right.numericRange()));
        }
        for (TypedValue denominator:denominators) {
            SqlSyntax.checkpoint(separator.start);
            if (denominator.nullability()==Nullability.NULL_ONLY) continue;
            for (NumericRange divisors:divisorRanges(denominator)) {
                if (divisors.min.signum()<=0 && divisors.max.signum()>=0)
                    throw divisorIssue(divisors.exact()!=null?"ZERO_DOMAIN":"ZERO_POSSIBLE");
                // Keep the original expression (and its NULL behavior). The
                // nonzero proof above is mandatory even for a column divided by itself.
                if (relation!=ArithmeticValue.Relation.INDEPENDENT) {
                    if (remainder) values.add(NumericRange.point(BigDecimal.ZERO));
                    else if (relation==ArithmeticValue.Relation.EQUAL) values.add(NumericRange.point(BigDecimal.ONE));
                    else if (relation==ArithmeticValue.Relation.OPPOSITE) values.add(NumericRange.point(BigDecimal.ONE.negate()));
                    else {
                        // Either operand can be the signed magnitude. A leading minus reverses the quotient.
                        NumericRange signed=relation.magnitudeLeft()?divisors:NumericRange.projected(dividend);
                        if (signed==null) throw new SqlProblem("DIVISION_EXACT_OPERAND_REQUIRED",separator.start);
                        BigDecimal unit=relation.negativeMagnitude()?BigDecimal.ONE.negate():BigDecimal.ONE;
                        if (signed.min.signum()<0) values.add(NumericRange.point(unit.negate()));
                        if (signed.max.signum()>0) values.add(NumericRange.point(unit));
                    }
                    continue;
                }
                for (TypedValue numerator:numerators) {
                    if (numerator.nullability()==Nullability.NULL_ONLY) continue;
                    NumericRange bounds=NumericRange.projected(numerator);
                    if (bounds==null) bounds=NumericRange.declared(dividend.type());
                    values.add(outcome(bounds,divisors));
                }
            }
        }
        range=values.domain(output);
        state=pairs.isEmpty()?TypedValue.strictNullability(dividend.nullability(),divisor.nullability()):
                values.observedNullability();
        if (range==null) {
            if (nullability()!=Nullability.NULL_ONLY) throw new SqlProblem("DIVISION_RESULT_DOMAIN_REQUIRED",separator.start);
            known=null;
            return;
        }
        if (!range.fits(output)) throw new SqlProblem("DIVISION_RESULT_DOMAIN_REQUIRED",separator.start);
        known=output.knownResult(range,state);
        checkIntermediate(from);
        if (to!=from) checkIntermediate(to);
    }

    private SqlProblem divisorIssue(String reason) {
        return new SqlProblem("DIVISOR_NONZERO_REQUIRED",separator.start,reason)
                .inArgument(separator.start,"DIVISOR",2,operationName());
    }

    private List<NumericRange> divisorRanges(TypedValue value) throws SqlProblem {
        NumericRange bounds=NumericRange.projected(value);
        if (bounds==null || value.nullability()==Nullability.UNKNOWN)
            throw divisorIssue(bounds==null?"RANGE_UNKNOWN":"NULLABILITY_UNKNOWN");
        if (bounds.excludesZero) {
            // A WHERE, NULLIF, or disjoint union can establish the same nonzero domain.
            BigDecimal excluded=BigDecimal.ZERO;
            if (bounds.min.signum()<=0 && bounds.max.signum()>=0) {
                NumericRange low=bounds.constrained(Condition.Op.LT,excluded,value.type());
                NumericRange high=bounds.constrained(Condition.Op.GT,excluded,value.type());
                if (low!=null && high!=null) return Arrays.asList(low,high);
                if (low!=null || high!=null) return Collections.singletonList(low!=null?low:high);
            }
        }
        return Collections.singletonList(bounds);
    }

    private static boolean integerDomain(Dialect db,IntegerType left,IntegerType right) {
        return db.has(Dialect.Feature.INTEGER_QUOTIENT) || db.has(Dialect.Feature.DIV_OPERATOR) &&
                left==IntegerType.BIGINT && right==IntegerType.BIGINT;
    }

    String operationName() { return remainder?"REMAINDER":integerQuotient()?"INTEGER_QUOTIENT":"DIVIDE"; }
    boolean integerQuotient() { return integral!=null && !remainder; }

    private NumericRange outcome(NumericRange bounds,NumericRange divisors) throws SqlProblem {
        if (integral!=null) {
            // MIN / -1 overflows before any outer widening. Some engines also
            // compute a quotient when evaluating the corresponding remainder.
            if (bounds.mayContain(integral.range().min) && divisors.mayContain(BigDecimal.ONE.negate()))
                throw new SqlProblem("DIVISION_INTERMEDIATE_DOMAIN_REQUIRED",separator.start,"MIN_OVER_NEGATIVE_ONE",
                        operationName()+" "+integral.name()+" INTERMEDIATE");
            if (!remainder) return quotientBounds(bounds,divisors);
        }
        BigDecimal factor=divisors.exact();
        if (bounds.exact()!=null && bounds.min.signum()==0) return NumericRange.point(BigDecimal.ZERO);
        if (factor!=null && bounds.exact()!=null) return NumericRange.point(operate(bounds.min,factor));
        if (remainder) {
            int scale=Math.max(bounds.scale,divisors.scale);
            // On one quotient interval the remainder is affine. Bounding
            // that expression preserves a nonzero lower bound and the sign
            // even when the input grid is too wide for enumeration.
            BigDecimal quotient=quotientBounds(bounds,divisors).exact();
            if (quotient!=null) {
                if (quotient.signum()==0) return bounds;
                BigDecimal a=quotient.multiply(divisors.min),b=quotient.multiply(divisors.max);
                return new NumericRange(bounds.min.subtract(a.max(b)),bounds.max.subtract(a.min(b)),scale);
            }
            BigDecimal magnitude=divisors.min.abs().max(divisors.max.abs());
            BigDecimal largest=magnitude.subtract(BigDecimal.ONE.scaleByPowerOfTen(-scale));
            return new NumericRange(bounds.min.min(BigDecimal.ZERO).max(largest.negate()),
                    bounds.max.max(BigDecimal.ZERO).min(largest),scale);
        }
        if (factor==null) throw new SqlProblem("DIVISION_EXACT_VALUE_REQUIRED",separator.start);
        // Endpoints alone do not prove exact division for values between them.
        BigDecimal quantum=operate(BigDecimal.ONE.scaleByPowerOfTen(-bounds.scale),factor);
        BigDecimal a=operate(bounds.min,factor),b=operate(bounds.max,factor);
        return new NumericRange(a.min(b),a.max(b),Math.max(0,quantum.stripTrailingZeros().scale()));
    }

    // The caller has split the divisor domain at zero. Truncation towards
    // zero is monotone, so the four corners bound every integer quotient.
    private static NumericRange quotientBounds(NumericRange left,NumericRange right) {
        BigDecimal a=quotient(left.min,right.min),b=quotient(left.min,right.max);
        BigDecimal c=quotient(left.max,right.min),d=quotient(left.max,right.max);
        return new NumericRange(a.min(b).min(c).min(d),a.max(b).max(c).max(d),0);
    }

    private static BigDecimal quotient(BigDecimal value,BigDecimal factor) {
        return value.divideToIntegralValue(factor).setScale(0);
    }

    private void checkOperand(TypedValue input,Dialect from,int ordinal) throws SqlProblem {
        if (input==null || input.type()==null || !input.type().knownNumericDomain(from) ||
                input.type().integer==null && input.type().precision>38 || input instanceof Scalar && ((Scalar)input).rawBind)
            throw new SqlProblem("DIVISION_EXACT_OPERAND_REQUIRED",separator.start,ordinal==1?"DIVIDEND":"DIVISOR")
                    .inArgument(separator.start,ordinal==1?"DIVIDEND":"DIVISOR",ordinal,"");
    }

    BigDecimal exactResult(BigDecimal value,BigDecimal factor) {
        if (remainder) return value.remainder(factor);
        return integral==null?value.divide(factor):quotient(value,factor);
    }

    private BigDecimal operate(BigDecimal value,BigDecimal factor) throws SqlProblem {
        try { return exactResult(value,factor); }
        catch (ArithmeticException repeating) { throw new SqlProblem("DIVISION_EXACT_VALUE_REQUIRED",separator.start); }
    }

    private void checkIntermediate(Dialect db) throws SqlProblem {
        if (integral!=null) {
            if (!range.fits(SqlType.signed(integral)))
                throw new SqlProblem("DIVISION_INTERMEDIATE_DOMAIN_REQUIRED",separator.start);
            return;
        }
        SqlType left=dividend.type(),right=divisor.type();
        if (db==Dialect.SQLSERVER) {
            int scale=remainder?Math.max(left.scale,right.scale):Math.max(6,left.scale+right.precision+1);
            int integers=remainder?Math.min(left.precision-left.scale,right.precision-right.scale):
                    left.precision-left.scale+right.scale;
            if (scale+integers>38) throw new SqlProblem("DIVISION_INTERMEDIATE_DOMAIN_REQUIRED",separator.start);
            if (!range.fits(SqlType.decimal("DECIMAL",scale+integers,scale)))
                throw new SqlProblem("DIVISION_INTERMEDIATE_DOMAIN_REQUIRED",separator.start);
        } else if (!remainder) {
            int minimumScale=db.has(Dialect.Feature.SESSION_DIVISION_SCALE)?left.scale:Math.max(left.scale,right.scale);
            if (range.scale>minimumScale || !range.fits(SqlType.decimal("DECIMAL",38,range.scale)))
                throw new SqlProblem("DIVISION_INTERMEDIATE_DOMAIN_REQUIRED",separator.start);
        }
    }

    List<TextEdit> edits(SqlSyntax syntax,Dialect target) {
        if (integerQuotient() && syntax.dialect.has(Dialect.Feature.DIV_OPERATOR)!=target.has(Dialect.Feature.DIV_OPERATOR)) {
            String sql=syntax.sql;
            String word="/";
            if (target.has(Dialect.Feature.DIV_OPERATOR)) {
                boolean left=separator.start>0 && !Character.isWhitespace(sql.charAt(separator.start-1));
                boolean right=separator.end<sql.length() && !Character.isWhitespace(sql.charAt(separator.end));
                word=(left?" ":"")+"DIV"+(right?" ":"");
            }
            return Collections.singletonList(new TextEdit(separator,separator.in(sql),word,Rule.INTEGER_QUOTIENT.id));
        }
        if (!remainder) return Collections.emptyList();
        List<TextEdit> edits=new ArrayList<>();
        if (function!=null) {
            if (target==Dialect.SQLSERVER) {
                // MOD(a+b,c-d) needs ((a+b)%(c-d)). Retain both original
                // argument spans, including comments, casts and markers.
                if (dividend instanceof ArithmeticValue || divisor instanceof ArithmeticValue) {
                    edits.add(edit(syntax,function,"("));
                    edits.add(edit(syntax,separator,")%("));
                    edits.add(edit(syntax,new Span(end,end),")"));
                } else {
                    edits.add(edit(syntax,function,""));
                    edits.add(edit(syntax,separator,"%"));
                }
            } else {
                String original=function.in(syntax.sql);
                String name=FunctionContracts.localSpelling(original);
                String expected=target==Dialect.POSTGRESQL?"pg_catalog."+name:name;
                if (syntax.dialect!=target && !Token.sameWord(original,expected)) edits.add(edit(syntax,function,expected));
            }
        } else if (target==Dialect.ORACLE || target==Dialect.TIBERO) {
            edits.add(edit(syntax,new Span(start,start),parenthesized?"MOD":"MOD("));
            edits.add(edit(syntax,separator,","));
            if (!parenthesized) edits.add(edit(syntax,new Span(end,end),")"));
        }
        return edits;
    }

    private static TextEdit edit(SqlSyntax syntax,Span span,String replacement) {
        return new TextEdit(span,span.in(syntax.sql),replacement,Rule.NUMERIC_REMAINDER.id);
    }

    @Override public String operationEvidence() { return operationName()+"("+dividend.domainEvidence()+","+divisor.domainEvidence()+")"; }
    @Override public SqlType type() { return output; }
    @Override public boolean safeToRepeat() { return dividend.safeToRepeat() && divisor.safeToRepeat(); }
    @Override public NumericRange numericRange() { return range; }
    @Override public BigDecimal knownNumber() { return known; }
    @Override public Nullability nullability() {
        return state;
    }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof NumericDivision)) return false;
        NumericDivision result=(NumericDivision)other;
        return remainder==result.remainder && integral==result.integral &&
                TypedValue.sameResult(dividend,result.dividend) && TypedValue.sameResult(divisor,result.divisor) &&
                output.sameNumericDomain(result.output) && nullability()==result.nullability() &&
                Objects.equals(range,result.range) && Objects.equals(known,result.known);
    }
}
