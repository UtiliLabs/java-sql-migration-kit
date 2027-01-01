package io.utililabs.jsm.sql;

/** A scalar read preserves the distinction between an empty result and a multiple-row error. */
final class SubqueryValue implements TypedValue {
    enum Cardinality { EMPTY, ONE, OPTIONAL, MULTIPLE, UNRESOLVED }
    static boolean cardinalityChanged(TypedValue source,TypedValue target) {
        return source instanceof SubqueryValue && target instanceof SubqueryValue &&
                ((SubqueryValue)source).cardinality!=((SubqueryValue)target).cardinality;
    }

    @Override public String domainEvidence() {
        return TypedValue.super.domainEvidence()+" SCALAR "+cardinality.name();
    }

    final int query;
    final Cardinality cardinality;
    final RowBounds.Probe probe;
    private final Nullability nullable;
    private final boolean repeatable;
    final QueryContract.Column output;
    SubqueryValue(QueryContract.Node node) throws SqlProblem { this(node,null); }
    SubqueryValue(QueryContract.Node node,QueryReader reader) throws SqlProblem {
        this.output=QueryContract.singleProjection(node);
        this.query=node.id;
        this.probe=node.probe;
        if (node.resultRows==0) cardinality=Cardinality.EMPTY;
        else if (node.minimumRows>1) cardinality=Cardinality.MULTIPLE;
        else if (node.resultRows==1) cardinality=node.minimumRows==1?Cardinality.ONE:Cardinality.OPTIONAL;
        else cardinality=Cardinality.UNRESOLVED;
        repeatable=(cardinality==Cardinality.EMPTY || cardinality==Cardinality.ONE) &&
                literal(output.value) && closedBlock(node,reader);
        Nullability column=output.nullability;
        switch (cardinality) {
            case EMPTY: nullable=Nullability.NULL_ONLY; break;
            case ONE: nullable=column; break;
            case OPTIONAL:
                nullable=column==Nullability.NOT_NULL?Nullability.NULLABLE:column;
                break;
            default: nullable=Nullability.UNKNOWN;
        }
    }
    // A row bound alone never makes a table read or a volatile call
    // repeatable. Admit only literal leaves and closed truth expressions.
    private static boolean closedBlock(QueryContract.Node node,QueryReader reader) throws SqlProblem {
        for (;;) {
            if (!node.declarations.isEmpty() || !node.definitions.isEmpty() || !node.relations.isEmpty() ||
                    node.grouping!=null || node.limit!=null || !node.ordering.isEmpty() || node.distinct) return false;
            if (node.kind==QueryContract.Kind.BLOCK) return constantFilter(node.predicate);
            if (node.kind!=QueryContract.Kind.GROUP || reader==null) return false;
            QueryContract.Node inner=reader.groupInput(node);
            if (inner.id<=node.id) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",node.sourceStart);
            node=inner;
        }
    }

    private static boolean literal(TypedValue value) {
        return value instanceof Scalar && ((Scalar)value).constant();
    }

    private static boolean constantFilter(Condition filter) {
        if (filter==null) return true;
        java.util.ArrayDeque<Condition> pending=new java.util.ArrayDeque<>();
        pending.push(filter);
        int remaining=256;
        while (!pending.isEmpty()) {
            Condition term=pending.pop();
            if (--remaining<0 || term.truth==Condition.Truth.UNRESOLVED) return false;
            switch (term.op) {
                case AND: case OR:
                    if (term.first==null || term.second==null) return false;
                    pending.push(term.first);
                    pending.push(term.second);
                    break;
                case NOT: case IS_TRUE: case IS_NOT_TRUE:
                    if (term.first==null) return false;
                    pending.push(term.first);
                    break;
                case IS_NULL: case IS_NOT_NULL:
                    if (!literal(term.left)) return false;
                    break;
                case IN: case BETWEEN:
                    if (!literal(term.left) || term.members==null || term.members.isEmpty() ||
                            term.members.size()>remaining) return false;
                    remaining-=term.members.size();
                    for (TypedValue member:term.members) if (!literal(member)) return false;
                    break;
                case EQ: case NE: case LT: case LE: case GT: case GE: case NULL_SAFE_EQUAL:
                    if (!literal(term.left) || !literal(term.right)) return false;
                    break;
                default: return false;
            }
        }
        return true;
    }
    @Override public boolean safeToRepeat() { return repeatable; }
    @Override public SqlType type() { return output.type(); }
    private boolean hasValueDomain() {
        return nullable!=Nullability.NULL_ONLY && (cardinality==Cardinality.ONE || cardinality==Cardinality.OPTIONAL);
    }
    @Override public java.util.Set<BinaryValue.Key> binaryDomain() {
        return hasValueDomain()?output.binaryDomain():java.util.Collections.emptySet();
    }
    @Override public String knownText() {
        return cardinality==Cardinality.ONE && nullable==Nullability.NOT_NULL?output.knownText():null;
    }
    @Override public java.math.BigDecimal knownNumber() {
        return type()==null?null:type().knownResult(numericRange(),nullable);
    }
    @Override public NumericRange numericRange() { return hasValueDomain()?output.numericRange():null; }
    @Override public MetadataInput.CivilRange civilRange() { return hasValueDomain()?output.civilRange():null; }
    @Override public java.time.LocalTime timeBound(boolean upper) {
        return hasValueDomain()?output.timeBound(upper):null;
    }
    @Override public boolean portableBinaryOrder() {
        return hasValueDomain() && output.portableBinaryOrder();
    }
    @Override public boolean printableKey() { return hasValueDomain() && output.printableKey(); }
    @Override public TextBounds textBounds() { return hasValueDomain()?output.textBounds():null; }
    @Override public boolean excludesEmptyText() { return hasValueDomain() && output.excludesEmptyText(); }
    @Override public Nullability nullability() { return nullable; }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof SubqueryValue)) return false;
        SubqueryValue value=(SubqueryValue)other;
        return query==value.query && cardinality==value.cardinality && nullable==value.nullable &&
                repeatable==value.repeatable &&
                type().sameDomain(value.type());
    }
}
