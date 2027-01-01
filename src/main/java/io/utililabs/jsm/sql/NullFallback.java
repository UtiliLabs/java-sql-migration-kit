package io.utililabs.jsm.sql;

import java.math.BigDecimal;
import java.util.*;

/** A first-non-NULL expression with stable inputs and an explicit result domain. */
final class NullFallback implements TypedValue {
    static final int MAX_COALESCE_INPUTS=8;
    final int position;
    final List<TypedValue> inputs;
    final List<TypedValue> reachable;
    private final SqlType type;
    private final Nullability nullability;
    private final BigDecimal value;
    private final String text;
    private final NumericRange range;
    private final TextBounds bounds;
    @Override public TextBounds textBounds() { return bounds; }
    private final boolean nonempty,printable;
    private final MetadataInput.CivilRange civil;
    private final java.time.LocalTime firstTime,lastTime;
    @Override public java.time.LocalTime timeBound(boolean upper) { return upper?lastTime:firstTime; }

    NullFallback(List<TypedValue> inputs,SqlType output,Dialect dialect,int at) throws SqlProblem {
        this(inputs,output,dialect,at,false,null,null);
    }

    NullFallback(List<? extends TypedValue> values,SqlType output,Dialect dialect,int at,boolean coalesce,
                 RowBounds.NumericInputs rows,int[] positions) throws SqlProblem {
        this(validate(values,output,dialect,at,coalesce,positions),output,at,rows);
    }

    private static List<TypedValue> validate(List<? extends TypedValue> values,SqlType type,Dialect dialect,
                                              int at,boolean coalesce,int[] positions) throws SqlProblem {
        if (values==null || values.size()<2 || type==null || values.stream().anyMatch(Objects::isNull))
            throw new SqlProblem("NULL_CHOICE_SIGNATURE_REQUIRED",at);
        List<TypedValue> inputs=Collections.unmodifiableList(new ArrayList<>(values));
        // COALESCE resolves a common type before the enclosing CAST. Vendor
        // two-argument functions may instead coerce the fallback to the first type.
        boolean commonNumeric=coalesce && type.knownNumericDomain(dialect);
        SqlType domain=coalesce?SqlType.branchDomain(inputs,dialect,type):inputs.get(0).type();
        boolean character=type.family==SqlType.Family.CHARACTER;
        if (domain==null || character && type.fixedWidth ||
                type.temporal() && !type.admitsCivilCast(domain) ||
                !character && !type.temporal() && (!domain.knownNumericDomain(dialect) || !type.knownNumericDomain(dialect)))
            throw new SqlProblem("NULL_CHOICE_TYPE_OR_EVALUATION_REQUIRED",at);
        int commonFraction=coalesce && type.temporal()?TemporalValue.commonFraction(inputs,type,at,
                "NULL_CHOICE_TYPE_OR_EVALUATION_REQUIRED"):-1;
        for (int i=0;i<inputs.size();i++) {
            TypedValue input=inputs.get(i);
            if (coalesce && Scalar.bareNull(input)) continue;
            int position=positions==null || i>=positions.length?at:positions[i];
            if (commonFraction>=0 && !TemporalValue.fitsFraction(input,commonFraction))
                throw new SqlProblem("NULL_CHOICE_FRACTION_REQUIRED",position)
                        .inArgument(position,"FALLBACK_INPUT",i+1,"");
            boolean compatible=commonFraction>=0?domain.nativeName.equals(input.type().nativeName):
                    commonNumeric?domain.coversExact(input.type(),dialect):
                    coalesce && character && domain.verifiedVarchar()?domain.admitsCharacterCast(input.type()):
                            domain.sameDomain(input.type());
            if (!input.safeToRepeat() || !compatible ||
                    character && !type.sameCharacterDomain(domain) && !type.admitsCharacterValue(input))
                throw new SqlProblem("NULL_CHOICE_TYPE_OR_EVALUATION_REQUIRED",position)
                        .inArgument(position,"FALLBACK_INPUT",i+1,"");
            if (character || input.nullability()==Nullability.NULL_ONLY) continue;
            if (type.temporal()?!input.provenCivilInput():!type.admitsExact(input,dialect))
                throw new SqlProblem("NULL_CHOICE_RETURN_DOMAIN_REQUIRED",position)
                        .inArgument(position,"FALLBACK_INPUT",i+1,"");
        }
        return inputs;
    }

    NullFallback restrict(RowBounds.NumericInputs rows) {
        return new NullFallback(inputs,type,position,rows);
    }

    NullFallback restrict(Condition.Contributors contributors) {
        List<TypedValue> narrowed=null;
        for (int i=0;i<inputs.size();i++) {
            TypedValue input=inputs.get(i),value=contributors.surviving(input);
            if (value!=input) {
                if (narrowed==null) narrowed=new ArrayList<>(inputs);
                narrowed.set(i,value);
            }
            if (value.nullability()==Nullability.NOT_NULL) break;
        }
        return narrowed==null?this:new NullFallback(inputs,type,position,null,Collections.unmodifiableList(narrowed));
    }

    private NullFallback(List<TypedValue> inputs,SqlType type,int at,RowBounds.NumericInputs rows) {
        this(inputs,type,at,rows,inputs);
    }

    private NullFallback(List<TypedValue> inputs,SqlType type,int at,RowBounds.NumericInputs rows,List<TypedValue> domain) {
        this.inputs=inputs;
        this.type=type;
        position=at;
        boolean character=type.family==SqlType.Family.CHARACTER;
        // Keep the parsed arguments intact for verification. A surviving row
        // can exclude a CASE arm without removing it from the source contract.
        boolean nonNumeric=character || type.temporal();
        List<TypedValue> alternatives=rows!=null && nonNumeric?rows.fallbackInputs(inputs):domain;
        boolean unknown=false;
        Nullability result=Nullability.NULL_ONLY;
        int reached=0;
        for (TypedValue input:alternatives) {
            reached++;
            Nullability state=input.nullability();
            if (state==Nullability.NULL_ONLY) continue;
            if (state==Nullability.NOT_NULL) { result=state; break; }
            unknown|=state==Nullability.UNKNOWN;
            result=unknown?Nullability.UNKNOWN:Nullability.NULLABLE;
        }
        List<TypedValue> observed=rows==null || nonNumeric?Collections.emptyList():rows.choices(null,this.inputs,type);
        if (!observed.isEmpty()) result=TypedValue.alternativeNullability(observed);
        nullability=result;
        reachable=observed.isEmpty()?alternatives.subList(0,reached):observed;
        nonempty=character && TypedValue.nonemptyAlternatives(reachable);
        bounds=type.verifiedVarchar()?TextBounds.alternatives(reachable):null;
        printable=nonempty && type.verifiedVarchar() && TypedValue.allNonNull(reachable,TypedValue::printableKey);
        civil=type.temporal()?MetadataInput.CivilRange.alternatives(reachable):null;
        firstTime=type.temporal()?TemporalValue.timeBound(reachable,false):null;
        lastTime=type.temporal()?TemporalValue.timeBound(reachable,true):null;
        range=character || type.temporal()?null:NumericRange.alternatives(reachable,type);
        value=type.knownResult(range,result);
        String common=null;
        if (character && result==Nullability.NOT_NULL) for (TypedValue branch:reachable) {
            if (branch.nullability()==Nullability.NULL_ONLY) continue;
            String candidate=TextValue.singleNonNullText(branch);
            if (candidate==null || common!=null && !common.equals(candidate)) { common=null; break; }
            common=candidate;
        }
        text=common;
    }

    @Override public SqlType type() { return type; }
    @Override public Nullability nullability() { return nullability; }
    @Override public BigDecimal knownNumber() { return value; }
    @Override public NumericRange numericRange() { return range; }
    @Override public List<TypedValue> numericAlternatives() { return range!=null && !range.choices.isEmpty()?range.choices:reachable; }
    @Override public String knownText() { return text; }
    @Override public boolean printableKey() { return printable; }
    @Override public boolean excludesEmptyText() { return nonempty; }
    @Override public MetadataInput.CivilRange civilRange() { return civil; }
    @Override public boolean safeToRepeat() { return true; }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof NullFallback)) return false;
        NullFallback fallback=(NullFallback)other;
        if (!type.sameDomain(fallback.type) ||
                inputs.size()!=fallback.inputs.size() || nullability!=fallback.nullability ||
                !Objects.equals(value,fallback.value) || !Objects.equals(text,fallback.text)) return false;
        for (int i=0;i<inputs.size();i++) if (!TypedValue.sameResult(inputs.get(i),fallback.inputs.get(i))) return false;
        return true;
    }
}
