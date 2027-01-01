package io.utililabs.jsm.sql;

import java.math.BigDecimal;
import java.util.*;

/** Ordered, homogeneous exact-number arguments. No implicit string or floating-point comparison. */
final class NumericExtreme implements TypedValue {
    final int position;
    final List<TypedValue> arguments;
    final boolean greatest,ignoreNulls;
    private final boolean mixedPossible;
    private final SqlType output;
    private final NumericRange range;
    private final Nullability state;

    NumericExtreme(List<TypedValue> args,boolean greatest,SqlType output,Dialect db,int position,
                   RowBounds.NumericInputs rows) throws SqlProblem {
        if (args==null || args.isEmpty() || args.stream().anyMatch(Objects::isNull) || output==null)
            throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",position);
        this.arguments=Collections.unmodifiableList(new ArrayList<>(args));
        this.greatest=greatest;
        this.position=position;
        this.output=output;
        SqlType domain=args.get(0).type();
        boolean always=false,never=false,optional=false,shared=true;
        boolean skipNulls=db==Dialect.POSTGRESQL || db==Dialect.SQLSERVER;
        NumericRange.Outcomes candidates=new NumericRange.Outcomes();
        BigDecimal low=null,high=null,required=null;
        int scale=0;
        for (TypedValue argument:args) {
            if (domain==null || !domain.knownNumericDomain(db) || domain.scale==null ||
                    !domain.sameNumericDomain(argument.type()) || !argument.safeToRepeat() ||
                    argument.nullability()==Nullability.UNKNOWN)
                throw new SqlProblem("NULL_CHOICE_TYPE_OR_EVALUATION_REQUIRED",position);
            NumericRange input=NumericRange.choiceDomain(argument,domain,db,position);
            shared&=argument==args.get(0) || argument.nullability()==args.get(0).nullability() &&
                    ArithmeticValue.relation(args.get(0),argument)!=ArithmeticValue.Relation.INDEPENDENT;
            optional|=argument.nullability()!=Nullability.NOT_NULL;
            if (input==null) { never=true; continue; }
            candidates.add(input);
            low=low==null?input.min:low.min(input.min);
            high=high==null?input.max:high.max(input.max);
            scale=Math.max(scale,input.scale);
            always|=argument.nullability()==Nullability.NOT_NULL;
            // Strict dialects require every argument to be present on a non-null path.
            if (!skipNulls || argument.nullability()==Nullability.NOT_NULL) {
                required=choose(greatest,required,greatest?input.min:input.max);
            }
        }
        ignoreNulls=optional && skipNulls;
        RowBounds.Extremes observed=new RowBounds.Extremes(arguments,greatest,ignoreNulls);
        List<TypedValue> results=rows==null?Collections.emptyList():rows.extremes(observed,domain);
        mixedPossible=optional && low!=null && (results.isEmpty()?!shared:observed.mixed);
        if (optional && db==Dialect.TIBERO)
            throw new SqlProblem("NULL_CHOICE_TYPE_OR_EVALUATION_REQUIRED",position);
        if (!results.isEmpty()) {
            state=TypedValue.alternativeNullability(results);
            range=NumericRange.alternatives(results,output);
        } else if (low==null || never && !ignoreNulls) {
            state=Nullability.NULL_ONLY;
            range=null;
        } else {
            state=!optional || ignoreNulls && always?Nullability.NOT_NULL:Nullability.NULLABLE;
            if (required!=null) {
                if (greatest) low=required;
                else high=required;
            }
            NumericRange reachable=shared?sharedRange(args,greatest):null;
            if (reachable==null) reachable=candidates.domain(domain).intersection(new NumericRange(low,high,scale));
            if (reachable==null) throw new SqlProblem("NULL_CHOICE_RETURN_DOMAIN_REQUIRED",position);
            range=reachable.withChoiceType(output);
        }
        if (output.scale==null || range!=null && !range.fits(output))
            throw new SqlProblem("NULL_CHOICE_RETURN_DOMAIN_REQUIRED",position);
    }

    // Repeated reads do not introduce independent rows. Reduce the range
    // proof only, keeping every argument in the evaluation and bind contract.
    private static NumericRange sharedRange(List<TypedValue> args,boolean greatest) {
        TypedValue first=args.get(0),other=null;
        for (int i=1;i<args.size();i++) {
            TypedValue next=args.get(i);
            if (ArithmeticValue.relation(first,next)==ArithmeticValue.Relation.EQUAL) continue;
            if (other==null) other=next;
            else if (ArithmeticValue.relation(other,next)!=ArithmeticValue.Relation.EQUAL) return null;
        }
        return other==null?NumericRange.projected(first):pairedRange(first,other,greatest);
    }

    private static NumericRange pairedRange(TypedValue left,TypedValue right,boolean greatest) {
        switch (ArithmeticValue.relation(left,right)) {
            case EQUAL: return left.numericRange();
            case NOT_LESS: case NEG_ABS_RIGHT: return (greatest?left:right).numericRange();
            case NOT_GREATER: case NEG_ABS_LEFT: return (greatest?right:left).numericRange();
            case OPPOSITE:
                NumericRange magnitudes=left.numericRange().absolute();
                return greatest?magnitudes:magnitudes.negate();
            default: return null;
        }
    }

    static BigDecimal choose(boolean greatest,BigDecimal prior,BigDecimal next) {
        return prior==null?next:greatest?prior.max(next):prior.min(next);
    }

    public SqlType type() { return output; }
    public Nullability nullability() { return state; }
    public NumericRange numericRange() { return range; }
    public BigDecimal knownNumber() { return output.knownResult(range,state); }
    public boolean safeToRepeat() { return true; }
    public String domainEvidence() {
        return (greatest?"GREATEST":"LEAST")+"("+arguments.size()+") "+state;
    }
    public boolean sameValue(TypedValue other) {
        if (!(other instanceof NumericExtreme)) return false;
        NumericExtreme that=(NumericExtreme)other;
        if (greatest!=that.greatest || (mixedPossible || that.mixedPossible) && ignoreNulls!=that.ignoreNulls || state!=that.state ||
                !output.sameNumericDomain(that.output) || !Objects.equals(range,that.range) ||
                arguments.size()!=that.arguments.size()) return false;
        for (int i=0;i<arguments.size();i++)
            if (!TypedValue.sameResult(arguments.get(i),that.arguments.get(i))) return false;
        return true;
    }
}
