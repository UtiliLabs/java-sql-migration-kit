package io.utililabs.jsm.sql;

import java.math.BigDecimal;
import java.util.*;

/** One physical expression, with the ordered outcomes of its bounded input alternatives. */
final class NumericChoices<T extends TypedValue> implements TypedValue {
    final List<T> values;
    private final NumericRange range;
    private final Nullability nullable;
    private final BigDecimal exact;

    NumericChoices(List<T> branches,int at) throws SqlProblem {
        if (branches==null || branches.isEmpty() || branches.get(0)==null || branches.get(0).type()==null)
            throw new SqlProblem("NUMERIC_BRANCH_CONTRACT_REQUIRED",at);
        SqlType domain=branches.get(0).type();
        for (T outcome:branches) if (outcome==null || !domain.sameNumericDomain(outcome.type()))
            throw new SqlProblem("NUMERIC_BRANCH_CONTRACT_REQUIRED",at);
        values=Collections.unmodifiableList(new ArrayList<>(branches));
        range=NumericRange.alternatives(values,type());
        nullable=TypedValue.alternativeNullability(values);
        BigDecimal first=nullable==Nullability.NOT_NULL?values.get(0).knownNumber():null;
        exact=first!=null && values.stream().allMatch(v->first.equals(v.knownNumber()))?first:null;
    }

    public SqlType type() { return values.get(0).type(); }
    @Override public String operationEvidence() {
        String first=values.get(0).operationEvidence();
        for (int i=1;i<values.size();i++) if (!first.equals(values.get(i).operationEvidence()))
            return "NUMERIC_ALTERNATIVES("+values.size()+")";
        return first;
    }
    public Nullability nullability() { return nullable; }
    public NumericRange numericRange() { return range; }
    public List<T> numericAlternatives() { return values; }
    public BigDecimal knownNumber() { return exact; }
    public boolean safeToRepeat() { return values.stream().allMatch(TypedValue::safeToRepeat); }
    public boolean sameValue(TypedValue other) {
        if (!(other instanceof NumericChoices<?>)) return false;
        List<? extends TypedValue> compared=((NumericChoices<?>)other).values;
        if (values.size()!=compared.size()) return false;
        for (int i=0;i<values.size();i++) if (!TypedValue.sameResult(values.get(i),compared.get(i))) return false;
        return true;
    }
}
