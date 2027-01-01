package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import java.math.BigDecimal;
import java.util.Objects;

/** POWER of an exact decimal and a bounded integral exponent, before the result cast. */
final class NumericPower implements TypedValue {
    final TypedValue base;
    final int exponent,exponentSlot;
    final Span function;
    private final SqlType output;
    private final NumericRange range;

    NumericPower(TypedValue base,int exponent,int exponentSlot,Span function,SqlType output,Dialect from,Dialect to) throws SqlProblem {
        this.base=base;
        this.exponent=exponent;
        this.exponentSlot=exponentSlot;
        this.function=function;
        this.output=output;
        SqlType input=base.type();
        if (input==null || input.family!=SqlType.Family.EXACT_DECIMAL || !input.knownNumericDomain(from) ||
                input.precision>38 || base instanceof Scalar && ((Scalar)base).rawBind)
            throw new SqlProblem("POWER_EXACT_INPUT_REQUIRED",function.start);
        if (exponent< -38 || exponent>38) throw new SqlProblem("POWER_EXPONENT_REQUIRED",function.start);
        NumericRange.Outcomes powers=new NumericRange.Outcomes();
        for (TypedValue leaf:NumericRange.evaluationInputs(base)) {
            if (leaf.nullability()==Nullability.NULL_ONLY) continue;
            NumericRange values=leaf.numericRange();
            if (values==null) values=NumericRange.declared(input);
            NumericRange branch;
            if (exponent<=0) {
                if (!values.excludesZero) throw new SqlProblem("POWER_NONZERO_BASE_REQUIRED",function.start);
                BigDecimal exact=exponent==0?BigDecimal.ONE:values.exact()==null?null:raise(values.min);
                if (exact==null) throw new SqlProblem("POWER_RECIPROCAL_REQUIRED",function.start);
                branch=NumericRange.point(exact);
            } else if (values.exact()!=null) branch=NumericRange.point(raise(values.min));
            else {
                BigDecimal a=raise(values.min),b=raise(values.max);
                boolean zero=(exponent&1)==0 && values.min.signum()<=0 && values.max.signum()>=0;
                int scale=values.scale*exponent;
                BigDecimal minimum=zero?(values.excludesZero?BigDecimal.ONE.scaleByPowerOfTen(-scale):BigDecimal.ZERO):a.min(b);
                branch=new NumericRange(minimum,a.max(b),scale);
                if (values.excludesZero) branch=branch.provenNonzero();
            }
            if (!branch.fits(output)) throw new SqlProblem("POWER_RESULT_DOMAIN_REQUIRED",function.start);
            checkIntermediate(branch,from,input);
            if (to!=from) checkIntermediate(branch,to,input);
            powers.add(branch);
        }
        if (powers.bounds()==null && base.nullability()!=Nullability.NULL_ONLY)
            throw new SqlProblem("POWER_EXACT_INPUT_REQUIRED",function.start);
        range=powers.domain(output);
    }

    private void checkIntermediate(NumericRange values,Dialect db,SqlType input) throws SqlProblem {
        switch (db) {
            case SQLSERVER:
                if (values.fits(SqlType.decimal("DECIMAL",38,input.scale))) return;
                break;
            case MYSQL: case MARIADB:
                // A decimal cast does not establish exactness of a floating-point operation.
                if (exponent==1 && input.scale==0 && values.fits(SqlType.decimal("DECIMAL",15,0))) return;
                throw new SqlProblem("POWER_FLOATING_RESULT_REQUIRED",function.start);
            case POSTGRESQL: case ORACLE: case TIBERO:
                if (values.scale<=38 && values.fits(SqlType.decimal("DECIMAL",38,values.scale))) return;
                break;
            default: break;
        }
        throw new SqlProblem("POWER_INTERMEDIATE_DOMAIN_REQUIRED",function.start);
    }

    // Negative powers must be exact before the outer cast. Restrict this
    // path to binary powers with at most 15 fractional decimal places.
    // A missing proof is not a SQL NULL or a rounded reciprocal.
    BigDecimal raise(BigDecimal value) {
        if (exponent>0) return value.pow(exponent);
        if (value.signum()==0) return null;
        if (exponent==0) return BigDecimal.ONE;
        BigDecimal shifted=value.abs().multiply(BigDecimal.valueOf(1<<15));
        if (shifted.compareTo(BigDecimal.ONE)<0 || shifted.compareTo(BigDecimal.valueOf(1<<30))>0) return null;
        int units=shifted.intValue();
        if (Integer.bitCount(units)!=1 || shifted.compareTo(BigDecimal.valueOf(units))!=0) return null;
        int bits=(Integer.numberOfTrailingZeros(units)-15)*exponent;
        if (Math.abs(bits)>15) return null;
        BigDecimal magnitude=bits>=0?BigDecimal.valueOf(1<<bits):BigDecimal.valueOf(5).pow(-bits).movePointLeft(-bits);
        return value.signum()<0 && (exponent&1)!=0?magnitude.negate():magnitude;
    }
    @Override public String operationEvidence() { return "POWER("+base.domainEvidence()+",INTEGRAL_EXPONENT)"; }
    @Override public SqlType type() { return output; }
    @Override public Nullability nullability() { return base.nullability(); }
    @Override public TypedValue nullPreservingInput() { return base; }
    @Override public boolean safeToRepeat() { return base.safeToRepeat(); }
    @Override public NumericRange numericRange() { return range; }
    @Override public BigDecimal knownNumber() {
        return output.knownResult(range,nullability());
    }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof NumericPower)) return false;
        NumericPower value=(NumericPower)other;
        return exponent==value.exponent && exponentSlot==value.exponentSlot && output.sameNumericDomain(value.output) && TypedValue.sameResult(base,value.base) &&
                Objects.equals(range,value.range);
    }
}
