package io.utililabs.jsm.sql;

import java.math.BigDecimal;
import java.util.Objects;

/** Exact constant or a column identity with its declared domain. A missing type is never proof of compatibility. */
final class Scalar implements TypedValue {
    enum Origin { CONSTANT, SQL_NULL, COLUMN, BIND }
    final Origin origin;
    final SqlType type,inputType;
    final BigDecimal value;
    final SchemaCatalog.Field field;
    final int bind;
    final int relation;
    final int scopeDepth;
    final boolean rawBind;
    private final BindContract parameter;
    private final NumericRange bounds;
    private Scalar(Origin origin,SqlType type,BigDecimal value,SchemaCatalog.Field field,int bind,boolean rawBind) {
        this(origin,type,type,value,field,bind,rawBind,-1,0);
    }
    private Scalar(Origin origin,SqlType type,SqlType inputType,BigDecimal value,SchemaCatalog.Field field,int bind,boolean rawBind,int relation,int scopeDepth) {
        this(origin,type,inputType,value,field,bind,rawBind,relation,scopeDepth,null);
    }
    private Scalar(Origin origin,SqlType type,SqlType inputType,BigDecimal value,SchemaCatalog.Field field,int bind,
                   boolean rawBind,int relation,int scopeDepth,BindContract parameter) {
        this.parameter=parameter;
        this.origin=origin; this.type=type; this.value=value; this.field=field; this.bind=bind; this.rawBind=rawBind;
        this.inputType=inputType;
        NumericRange source=parameter!=null?parameter.range:field==null?null:field.range;
        bounds=source==null?null:source.withChoiceType(type);
        this.relation=relation;
        this.scopeDepth=scopeDepth;
    }
    static Scalar bound(BindContract contract,int index) {
        return new Scalar(Origin.BIND,contract.domain,contract.domain,null,null,index,true,-1,0,contract);
    }
    // JDBC NULL may lack decimal precision. Only the immediate assignment supplies
    // its domain. Keep the raw marker so it cannot move into an untyped SELECT.
    static Scalar assignmentBind(BindContract contract,int index,SqlType destination) {
        return contract.nullDecimal() || contract.jdbc==java.sql.JDBCType.VARBINARY?new Scalar(Origin.BIND,destination,null,null,null,index,true,-1,0,contract):
                bound(contract,index);
    }
    boolean provenNumericBind(Dialect db) {
        return origin==Origin.BIND && parameter!=null && bind>0 && type!=null && type.knownNumericDomain(db) &&
                (parameter.range!=null || nullability()==Nullability.NULL_ONLY);
    }
    static Scalar column(int relation,SchemaCatalog.Field field,int scopeDepth) {
        return new Scalar(Origin.COLUMN,field.type,field.type,null,field,0,false,relation,scopeDepth);
    }
    static Scalar sqlNull(SqlType type) { return new Scalar(Origin.SQL_NULL,type,null,null,0,false); }
    Scalar cast(SqlType target,BigDecimal result) { return new Scalar(origin,target,inputType,result,field,bind,false,relation,scopeDepth,parameter); }
    static Scalar literal(BigDecimal value,SqlType type) {
        return new Scalar(Origin.CONSTANT,type,Objects.requireNonNull(value),null,0,false);
    }
    static boolean bareNull(TypedValue value) {
        return value instanceof Scalar && ((Scalar)value).origin==Origin.SQL_NULL && value.type()==null;
    }
    boolean constant() { return origin==Origin.CONSTANT || origin==Origin.SQL_NULL; }
    /** Within one expression, equal field domains alone cannot prove row identity. */
    static boolean sameNumericColumn(TypedValue left,TypedValue right) {
        if (!(left instanceof Scalar) || !(right instanceof Scalar)) return false;
        Scalar a=(Scalar)left,b=(Scalar)right;
        return a.origin==Origin.COLUMN && a.directKey() && b.directKey() &&
                a.type.sameNumericDomain(b.type) && a.same(b);
    }

    boolean localColumnRead() {
        return field!=null && scopeDepth==0 && relation>=0 && type!=null && type.sameDomain(field.type);
    }
    boolean directKey() {
        return field!=null && type!=null && field.type!=null && scopeDepth==0 && relation>=0 && (type.sameNumericDomain(field.type) ||
                type.sameTemporalDomain(field.type) && provenCivilInput() && nullability()!=Nullability.NULL_ONLY ||
                type.verifiedVarchar() && portableBinaryOrder() && printableKey());
    }
    public SqlType type() { return type; }
    @Override public boolean portableBinaryOrder() {
        return field!=null && type==inputType && field.binaryOrder;
    }
    public java.util.Set<BinaryValue.Key> binaryDomain() {
        return field!=null && type==inputType?field.byteValues:java.util.Collections.emptySet();
    }
    @Override public String knownText() { return field!=null && type==inputType?field.exactText:null; }
    public BigDecimal knownNumber() {
        // Keep column identity and constant syntax distinct. Only a non-null
        // singleton with a representable output scale supplies a value.
        return value!=null || field==null || type==null?value:type.knownResult(bounds,field.nullability);
    }
    // Expose only the physical role and declared domain, never a column
    // name, caller value, candidate list or literal.
    String inputEvidence() {
        String site=origin.name();
        if (origin==Origin.BIND)
            site+="["+bind+"] "+(parameter==null || parameter.jdbc==null?"UNKNOWN":parameter.jdbc.name());
        return site+" "+SqlType.evidence(type)+" "+nullability();
    }

    NumericRange exactInputRange(Dialect dialect) {
        NumericRange range=numericRange();
        if (range!=null || nullability()==Nullability.NULL_ONLY) return range;
        return type!=null && type.knownNumericDomain(dialect)?NumericRange.declared(type):null;
    }

    public NumericRange numericRange() { return bounds==null?TypedValue.super.numericRange():bounds; }
    @Override public java.time.LocalTime timeBound(boolean upper) {
        return field==null || field.times==null?null:field.times.bound(upper);
    }
    @Override public MetadataInput.CivilRange civilRange() { return field==null?null:field.civilRange; }
    @Override public TextBounds textBounds() {
        if (field!=null) return field.lengths;
        return parameter==null || type==null || !type.verifiedVarchar()?null:
                TextBounds.of(boundLength(false),boundLength(true));
    }
    @Override public boolean printableKey() { return field!=null?field.printableKey:parameter!=null && parameter.printableKey; }
    @Override public boolean excludesEmptyText() { return field!=null && field.excludesEmptyText; }
    boolean asciiBinding() { return parameter!=null && parameter.asciiOnly; }
    boolean printableBinding() { return parameter!=null && parameter.printableAscii; }
    NumericRange trimmedLength(TextTrim.Side side,boolean bytes) {
        return parameter==null?null:parameter.trimmedLength(side,bytes);
    }
    boolean unpaddedBinding() { return parameter!=null && parameter.noTrailingSpace; }
    NumericRange boundLength(boolean bytes) { return parameter==null?null:parameter.lengthRange(bytes); }
    public boolean safeToRepeat() { return !rawBind; }
    public Nullability nullability() {
        switch (origin) {
            case BIND: return parameter.nullability;
            case CONSTANT: return Nullability.NOT_NULL;
            case SQL_NULL: return Nullability.NULL_ONLY;
            case COLUMN: return field.nullability;
            default: return Nullability.UNKNOWN;
        }
    }
    public boolean sameValue(TypedValue other) { return other instanceof Scalar && same((Scalar)other); }
    boolean sameKeyWidth(Scalar other) {
        return field!=null && other.field!=null && type==field.type && other.type==other.field.type &&
                field.sameKeyWidth(other.field);
    }
    boolean same(Scalar other) {
        return origin==other.origin && bind==other.bind && Objects.equals(parameter,other.parameter) && relation==other.relation && scopeDepth==other.scopeDepth && rawBind==other.rawBind &&
                (type==null || type==SqlType.UNRESOLVED_COLUMN?type==other.type:type.sameDomain(other.type) || sameKeyWidth(other)) &&
                Objects.equals(value,other.value) &&
                (field==null?other.field==null:other.field!=null && field.name.equals(other.field.name) &&
                field.sameDomain(other.field));
    }
    @Override public boolean equals(Object other) { return other instanceof Scalar && same((Scalar)other); }
    @Override public int hashCode() {
        return Objects.hash(type==null?null:type.family,type==null?null:type.precision,type==null?null:type.scale,
                value,field==null?null:field.name,field==null?null:field.notNull);
    }
}
