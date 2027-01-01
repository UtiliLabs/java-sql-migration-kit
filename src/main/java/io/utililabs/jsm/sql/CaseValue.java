package io.utililabs.jsm.sql;

import java.util.*;

/** Guard order and all source branches are retained even when a guard is statically false. */
final class CaseValue implements TypedValue {
    final List<Condition> guards;
    final List<TypedValue> results;
    final List<TypedValue> reachable;
    private final SqlType type;
    private final boolean simple,implicit;
    private final boolean repeatable,civilProjection;
    private final Nullability nullable;
    private final NumericRange range;
    private final TextBounds bounds;
    @Override public TextBounds textBounds() { return bounds; }
    private final boolean nonempty,printable;
    private final String text;
    private final MetadataInput.CivilRange civil;
    private final java.time.LocalTime firstTime,lastTime;
    @Override public java.time.LocalTime timeBound(boolean upper) { return upper?lastTime:firstTime; }
    CaseValue(List<Condition> guards,List<TypedValue> results,SqlType type,boolean simple,boolean implicit,RowBounds.NumericInputs rows) {
        this(guards,results,type,simple,implicit,observations(guards,results,type,rows));
    }

    private static List<TypedValue> observations(List<Condition> guards,List<TypedValue> results,SqlType type,
                                                 RowBounds.NumericInputs rows) {
        if (rows==null || !guards.stream().allMatch(Condition::safeToRepeat) ||
                !results.stream().allMatch(TypedValue::safeToRepeat)) return Collections.emptyList();
        return rows.choices(guards,results,type);
    }

    CaseValue restrict(RowBounds.NumericInputs rows) {
        if (!repeatable) return this;
        return restrictedTo(rows.choices(guards,results,type));
    }

    CaseValue restrictedTo(List<TypedValue> selected) {
        return selected.isEmpty()?this:new CaseValue(guards,results,type,simple,implicit,selected);
    }

    private CaseValue(List<Condition> guards,List<TypedValue> results,SqlType type,boolean simple,boolean implicit,
                      List<TypedValue> observed) {
        this.guards=Collections.unmodifiableList(new ArrayList<>(guards));
        this.results=Collections.unmodifiableList(new ArrayList<>(results));
        this.type=type;
        this.simple=simple;
        this.implicit=implicit;
        repeatable=guards.stream().allMatch(Condition::safeToRepeat) && results.stream().allMatch(TypedValue::safeToRepeat);
        reachable=observed.isEmpty()?Collections.unmodifiableList(Condition.caseChoices(guards,results)):observed;
        nonempty=type.verifiedVarchar() && TypedValue.nonemptyAlternatives(reachable);
        bounds=type.verifiedVarchar()?TextBounds.alternatives(reachable):null;
        printable=nonempty && type.verifiedVarchar() && TypedValue.allNonNull(reachable,TypedValue::printableKey);
        civil=type.temporal()?MetadataInput.CivilRange.alternatives(reachable):null;
        civilProjection=type.temporal() && results.stream().allMatch(value->
                value.type()==null && value.nullability()==Nullability.NULL_ONLY || value.canProjectCivil(type));
        firstTime=type.temporal()?TemporalValue.timeBound(reachable,false):null;
        lastTime=type.temporal()?TemporalValue.timeBound(reachable,true):null;
        range=type.temporal() || type.family==SqlType.Family.CHARACTER?null:NumericRange.alternatives(reachable,type);
        nullable=TypedValue.alternativeNullability(reachable);
        String exact=nullable==Nullability.NOT_NULL && type.verifiedVarchar()?reachable.get(0).knownText():null;
        text=exact!=null && reachable.stream().allMatch(v->exact.equals(v.knownText()))?exact:null;
    }
    public SqlType type() { return type; }
    public String knownText() { return text; }
    @Override public boolean canProjectCivil(SqlType output) {
        return TypedValue.super.canProjectCivil(output) ||
                output!=null && civilProjection && output.nativeName.equals(type.nativeName) && output.sameTemporalDomain(type);
    }
    public boolean safeToRepeat() { return repeatable; }
    @Override public boolean printableKey() { return printable; }
    @Override public boolean excludesEmptyText() { return nonempty; }
    public MetadataInput.CivilRange civilRange() { return civil; }
    public NumericRange numericRange() { return range; }
    public List<TypedValue> numericAlternatives() { return range!=null && !range.choices.isEmpty()?range.choices:reachable; }
    public Nullability nullability() { return nullable; }
    public java.math.BigDecimal knownNumber() {
        return type.knownResult(range,nullable);
    }
    public boolean sameValue(TypedValue other) {
        if (!(other instanceof CaseValue)) return false;
        CaseValue c=(CaseValue)other;
        if (simple!=c.simple || implicit!=c.implicit || !type.sameDomain(c.type) ||
                !guards.equals(c.guards) || results.size()!=c.results.size()) return false;
        for (int i=0;i<results.size();i++) if (!TypedValue.sameResult(results.get(i),c.results.get(i))) return false;
        return true;
    }
}
