package io.utililabs.jsm.sql;

import java.math.BigDecimal;
import java.util.Objects;
/** Result of an expression after binding. Equality includes the observable type and value contract. */
interface TypedValue {
    enum Nullability { NOT_NULL, NULL_ONLY, NULLABLE, UNKNOWN }
    SqlType type();
    default String domainEvidence() { return SqlType.evidence(type())+" "+nullability(); }
    /** Only structural roles and declared domains may be exposed through change evidence. */
    default String operationEvidence() { return "EXPRESSION"; }
    boolean sameValue(TypedValue other);

    /** Column ordinals locate a use. Only the cause groups equivalent unresolved outputs. */
    static void requireOutput(TypedValue value,int ordinal,int at) throws SqlProblem {
        if (value==null) throw new SqlProblem("AST_PROJECTION_INCOMPLETE",at);
        if (value.type()!=null) return;
        String kind;
        if (value instanceof Scalar) {
            Scalar scalar=(Scalar)value;
            switch (scalar.origin) {
                case SQL_NULL: kind="SQL_NULL"; break;
                case CONSTANT:
                    kind=scalar.value!=null && scalar.value.scale()>0?"DECIMAL_LITERAL":"INTEGER_LITERAL";
                    break;
                case COLUMN: kind="COLUMN"; break;
                case BIND: kind="BIND"; break;
                default: kind="EXPRESSION";
            }
        } else if (value instanceof TextValue) kind="CHARACTER_EXPRESSION";
        else kind="EXPRESSION";
        throw new SqlProblem("PROJECTION_TYPE_REQUIRED",at,kind,
                kind+" → OUTPUT("+ordinal+") → SQL_TYPE_UNKNOWN");
    }
    /** Check observable evidence independently of the operator-specific equivalence proof.
     * Matching absent facts never provide a proof on their own. */
    static boolean sameResult(TypedValue source,TypedValue candidate) {
        return difference(source,candidate)==Difference.NONE;
    }
    enum Difference {
        NONE, MISSING, LABEL, SCALAR_CARDINALITY, NULLABILITY, TYPE, VALUE, BINARY_DOMAIN, TEMPORAL_DOMAIN, NUMERIC_DOMAIN,
        TEXT_DOMAIN, EXPRESSION, ROW_DEPENDENCE, COLLATION
    }
    static Difference difference(TypedValue source,TypedValue candidate) {
        if (source==null || candidate==null) return Difference.MISSING;
        if (SubqueryValue.cardinalityChanged(source,candidate)) return Difference.SCALAR_CARDINALITY;
        if (source.nullability()!=candidate.nullability()) return Difference.NULLABILITY;
        SqlType type=source.type();
        if (!SqlType.sameResultDomain(type,candidate.type()) &&
                !(source instanceof Scalar && candidate instanceof Scalar && ((Scalar)source).sameKeyWidth((Scalar)candidate)) &&
                !(source instanceof TextValue && candidate instanceof TextValue &&
                        ((TextValue)source).sameOutputDomain((TextValue)candidate))) return Difference.TYPE;
        // BigDecimal.equals retains scale, and String.equals retains padding and leading zeros.
        BigDecimal number=source.knownNumber();
        String text=source.knownText();
        if (!Objects.equals(number,candidate.knownNumber()) || !Objects.equals(text,candidate.knownText())) return Difference.VALUE;
        // Nested arguments may have no singleton value. Compare evidence in the
        // declared unit before accepting the operator-specific equivalence proof.
        if (type!=null && source.nullability()!=Nullability.NULL_ONLY) {
            if (type.decodedBinary() && !source.binaryDomain().equals(candidate.binaryDomain())) return Difference.BINARY_DOMAIN;
            if (type.temporal() && (!Objects.equals(source.civilRange(),candidate.civilRange()) ||
                    !Objects.equals(source.timeBound(false),candidate.timeBound(false)) ||
                    !Objects.equals(source.timeBound(true),candidate.timeBound(true)))) return Difference.TEMPORAL_DOMAIN;
            if (number==null && (type.integer!=null || type.family==SqlType.Family.EXACT_DECIMAL || type.binaryFloat())) {
                NumericRange left=source.numericRange(),right=candidate.numericRange();
                if (!Objects.equals(left,right)) return Difference.NUMERIC_DOMAIN;
                // Some operators retain finite branch values separately from the interval.
                // Compare them in the declared output type, ignoring duplicate paths.
                if (left!=null && !left.withAlternatives(source).equals(right.withAlternatives(candidate)))
                    return Difference.NUMERIC_DOMAIN;
            }
            if (type.verifiedVarchar() && source.portableBinaryOrder()!=candidate.portableBinaryOrder())
                return Difference.COLLATION;
            if (text==null && type.family==SqlType.Family.CHARACTER &&
                    (source.excludesEmptyText()!=candidate.excludesEmptyText() ||
                    source.printableKey()!=candidate.printableKey() ||
                    !Objects.equals(source.textBounds(),candidate.textBounds()))) return Difference.TEXT_DOMAIN;
        }
        return source.sameValue(candidate)?Difference.NONE:Difference.EXPRESSION;
    }

    static boolean sameOptional(TypedValue left,TypedValue right) {
        return left==null?right==null:sameResult(left,right);
    }
    default Nullability nullability() { return Nullability.UNKNOWN; }
    /** An already validated operand that is NULL exactly when this result is NULL.
     * This does not imply equality, monotonicity or preservation of a key. */
    default TypedValue nullPreservingInput() { return null; }
    default BigDecimal knownNumber() { return null; }
    /** Reachable alternatives before interval widening. Consumers still verify the outer type. */
    default java.util.List<? extends TypedValue> numericAlternatives() {
        NumericRange bounds=numericRange();
        return bounds==null?java.util.Collections.emptyList():bounds.choices;
    }
    /** Bounds of non-null values only. Absence of bounds does not imply SQL NULL. */
    default NumericRange numericRange() {
        BigDecimal value=knownNumber();
        return value==null?null:NumericRange.point(value);
    }
    default boolean fitsNumericRange(SqlType output) {
        NumericRange range=numericRange();
        return range!=null && range.fits(output);
    }
    default MetadataInput.CivilRange civilRange() { return null; }
    default java.time.LocalTime timeBound(boolean upper) { return null; }
    // Projection can preserve a native clock without proving a calendar
    // range for arithmetic, formatting, sorting or repeated evaluation.
    default boolean canProjectCivil(SqlType output) {
        return output!=null && output.admitsCivilCast(type()) && provenCivilInput();
    }

    default boolean provenCivilInput() {
        SqlType domain=type();
        return domain!=null && domain.temporal() && domain.zone==SqlType.Zone.NONE &&
                (nullability()==Nullability.NULL_ONLY || (domain.family==SqlType.Family.TIME?
                        timeBound(false)!=null && timeBound(true)!=null:civilRange()!=null));
    }
    /** Common evidence for UNION operands and VALUES cells projected as independent SELECTs. */
    // Exact cast evidence may cross query boundaries. A physical float
    // declaration alone cannot exclude non-finite or rounded input values.
    default boolean provenCastResult() {
        SqlType domain=type();
        if (domain==null || nullability()==Nullability.UNKNOWN) return false;
        if (domain.family==SqlType.Family.LOGICAL) return true;
        if (!domain.binaryFloat()) return false;
        if (nullability()==Nullability.NULL_ONLY) return true;
        NumericRange range=numericRange();
        return range!=null && range.exactInBinary(domain.precision==24);
    }

    default boolean provenNonNumericColumn() {
        SqlType domain=type();
        return domain!=null && nullability()!=Nullability.UNKNOWN &&
                (domain.verifiedVarchar() || provenCivilInput());
    }
    /** A verified collation on this expression, independent of the text's alphabet. */
    default boolean portableBinaryOrder() { return false; }
    /** A nonempty printable ASCII string without trailing space, even under PAD SPACE comparison. */
    default boolean printableKey() { return printableKey(knownText()); }
    static boolean printableKey(String text) {
        return text!=null && !text.isEmpty() && !text.endsWith(" ") && text.chars().allMatch(c->c>=32 && c<=126);
    }
    default TextBounds textBounds() { return null; }
    default java.util.Set<BinaryValue.Key> binaryDomain() { return java.util.Collections.emptySet(); }
    default String knownText() { return null; }
    /** Upper bound on non-null values. Grouping adds its own NULL bucket. */
    default long distinctNonNull() {
        if (nullability()==Nullability.NULL_ONLY) return 0;
        if (knownText()!=null) return 1;
        java.util.Set<BinaryValue.Key> bytes=binaryDomain();
        if (!bytes.isEmpty()) return bytes.size();
        SqlType domain=type();
        if (domain==null) return RowBounds.UNKNOWN;
        if (domain.family==SqlType.Family.LOGICAL) return 2;
        if (domain.temporal()) {
            TemporalValue.TimeBounds times=TemporalValue.TimeBounds.of(this);
            if (times!=null) return times.cardinality(domain);
            MetadataInput.CivilRange civil=civilRange();
            return civil==null?RowBounds.UNKNOWN:civil.cardinalityBound(domain);
        }
        if (domain.verifiedVarchar()) {
            TextBounds bounds=textBounds();
            // Empty alternatives means incomplete evidence, never an empty relation.
            if (bounds!=null && !bounds.alternatives.isEmpty()) return bounds.alternatives.size();
            return printableKey()?domain.printableKeyCount():RowBounds.UNKNOWN;
        }
        NumericRange range=NumericRange.projected(this);
        return range==null?RowBounds.UNKNOWN:range.cardinalityBound();
    }
    /** Non-null results cannot be empty. Independent of whether a specific value is known. */
    default boolean excludesEmptyText() { return knownText()!=null && !knownText().isEmpty(); }
    static Nullability strictNullability(Nullability left,Nullability right) {
        if (left==Nullability.NULL_ONLY || right==Nullability.NULL_ONLY) return Nullability.NULL_ONLY;
        if (left==null || right==null || left==Nullability.UNKNOWN || right==Nullability.UNKNOWN) return Nullability.UNKNOWN;
        return left==Nullability.NOT_NULL && right==Nullability.NOT_NULL?Nullability.NOT_NULL:Nullability.NULLABLE;
    }

    static Nullability alternativeNullability(Nullability left,Nullability right) {
        if (left==null || right==null || left==Nullability.UNKNOWN || right==Nullability.UNKNOWN)
            return Nullability.UNKNOWN;
        return left==right?left:Nullability.NULLABLE;
    }

    static Nullability alternativeNullability(java.util.List<? extends TypedValue> values) {
        if (values==null) return Nullability.UNKNOWN;
        Nullability result=null;
        for (TypedValue value:values) {
            if (value==null) return Nullability.UNKNOWN;
            Nullability state=value.nullability();
            if (state==null || state==Nullability.UNKNOWN) return Nullability.UNKNOWN;
            if (result==null) result=state;
            else result=alternativeNullability(result,state);
        }
        return result==null?Nullability.UNKNOWN:result;
    }
    static boolean nonemptyAlternatives(Iterable<? extends TypedValue> values) {
        return allNonNull(values,TypedValue::excludesEmptyText);
    }
    static boolean allNonNull(Iterable<? extends TypedValue> values,java.util.function.Predicate<TypedValue> test) {
        boolean evidence=false;
        for (TypedValue value:values) {
            if (value==null) return false;
            if (value.nullability()==Nullability.NULL_ONLY) continue;
            if (!test.test(value)) return false;
            evidence=true;
        }
        return evidence;
    }
    /** Evaluation has no observable side effects, exceptions, or changing value within this row. */
    default boolean safeToRepeat() { return false; }
}
