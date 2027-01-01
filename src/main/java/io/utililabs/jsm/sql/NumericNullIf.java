package io.utililabs.jsm.sql;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** A guard already present in SQL. Never introduce it to hide an arithmetic error. */
final class NumericNullIf implements TypedValue {
    final TypedValue input,excluded;
    private final NumericRange nonNull;
    private final SqlType output;
    final int position;
    private final Nullability nullable;
    private final boolean preservesInput;

    NumericNullIf(TypedValue input,TypedValue excluded,SqlType cast,Dialect db,int at,RowBounds.NumericInputs rows) throws SqlProblem {
        if (input==null || excluded==null) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        this.input=input;
        position=at;
        this.excluded=excluded;
        SqlType type=input.type();
        if (type==null || !type.knownNumericDomain(db) || !type.sameNumericDomain(excluded.type()) ||
                !input.safeToRepeat() || !excluded.safeToRepeat() ||
                input.nullability()==Nullability.UNKNOWN || excluded.nullability()==Nullability.UNKNOWN ||
                type.scale==null)
            throw new SqlProblem("NULL_CHOICE_TYPE_OR_EVALUATION_REQUIRED",at);
        output=cast==null?type:cast;
        NumericRange range=NumericRange.choiceDomain(input,type,db,at);
        NumericRange other=NumericRange.choiceDomain(excluded,type,db,at);
        List<RowBounds.Operands> pairs=rows==null || range==null || other==null || excluded.knownNumber()!=null?
                Collections.emptyList():rows.pairs(input,excluded);
        ArithmeticValue.Relation relation=ArithmeticValue.relation(input,excluded);
        preservesInput=pairs.isEmpty() && (range==null || other==null ||
                NumericRange.disjoint(input,excluded,range,other));
        NumericRange reachable;
        if (!pairs.isEmpty()) {
            NumericRange.Outcomes outcomes=new NumericRange.Outcomes();
            for (RowBounds.Operands pair:pairs) {
                if (select(pair.left.value,pair.right.value)==null) outcomes.addNull();
                else outcomes.add(pair.left.numericRange());
            }
            reachable=outcomes.domain(type);
            nullable=outcomes.observedNullability();
        } else if (preservesInput) {
            reachable=range;
            nullable=input.nullability();
        } else if (relation==ArithmeticValue.Relation.EQUAL || TypedValue.sameResult(input,excluded)) {
            // Both operands were proved repeatable above. An identical nested
            // expression is NULL here even when its non-null interval is wide.
            reachable=null;
            nullable=Nullability.NULL_ONLY;
        } else if (relation!=ArithmeticValue.Relation.INDEPENDENT) {
            if (relation==ArithmeticValue.Relation.OPPOSITE) {
                reachable=range.constrained(Condition.Op.NE,BigDecimal.ZERO,type);
                nullable=reachable==null?Nullability.NULL_ONLY:range.mayContain(BigDecimal.ZERO)?
                        Nullability.NULLABLE:input.nullability();
            } else {
                // x differs from ABS(x) only below zero and from -ABS(x) only above.
                boolean magnitude=relation.magnitudeLeft(),negative=relation.negativeMagnitude();
                NumericRange signed=magnitude?other:range;
                NumericRange unequal=signed.constrained(negative?Condition.Op.GT:Condition.Op.LT,BigDecimal.ZERO,type);
                reachable=unequal==null?null:magnitude?unequal.negate().intersection(range):unequal;
                boolean alwaysUnequal=negative?signed.min.signum()>0:signed.max.signum()<0;
                nullable=reachable==null?Nullability.NULL_ONLY:alwaysUnequal?
                        input.nullability():Nullability.NULLABLE;
            }
        } else {
            // A nullable comparison value can leave even a matching first argument intact.
            BigDecimal sentinel=excluded.nullability()==Nullability.NOT_NULL?other.exact():null;
            reachable=sentinel==null?range:range.constrained(Condition.Op.NE,sentinel,type);
            nullable=reachable==null?Nullability.NULL_ONLY:Nullability.NULLABLE;
        }
        if (cast!=null && (output.scale==null || reachable!=null && !reachable.fits(output)))
            throw new SqlProblem("NULL_CHOICE_RETURN_DOMAIN_REQUIRED",at);
        nonNull=reachable==null?null:reachable.withChoiceType(output);
    }

    static BigDecimal select(BigDecimal value,BigDecimal compare) {
        return value==null || compare!=null && value.compareTo(compare)==0?null:value;
    }

    @Override public String domainEvidence() {
        return "NULLIF("+input.domainEvidence()+","+excluded.domainEvidence()+") "+nullable;
    }
    @Override public SqlType type() { return output; }
    @Override public Nullability nullability() { return nullable; }
    @Override public NumericRange numericRange() { return nonNull; }
    @Override public TypedValue nullPreservingInput() { return preservesInput?input:null; }
    @Override public List<? extends TypedValue> numericAlternatives() {
        // A disjoint sentinel cannot consume an input value. Preserve the
        // bounded branch graph, but never bypass a change in the output scale.
        if (preservesInput && nonNull!=null && nonNull.choices.isEmpty() &&
                output.sameNumericDomain(input.type())) return Collections.singletonList(input);
        return TypedValue.super.numericAlternatives();
    }
    @Override public BigDecimal knownNumber() { return output.knownResult(nonNull,nullable); }
    @Override public boolean safeToRepeat() { return true; }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof NumericNullIf)) return false;
        NumericNullIf guard=(NumericNullIf)other;
        return output.sameNumericDomain(guard.output) && TypedValue.sameResult(input,guard.input) && TypedValue.sameResult(excluded,guard.excluded) &&
                nullable==guard.nullable && Objects.equals(nonNull,guard.nonNull);
    }
}
