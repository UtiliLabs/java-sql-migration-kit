package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.time.*;
import java.time.temporal.*;
import java.util.*;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.schema.Column;

/** Truncate a local civil timestamp without inventing a session timezone or week start. */
class TemporalTruncation implements TypedValue {
    enum Unit {
        YEAR, QUARTER, MONTH, ISO_WEEK, DAY, HOUR, MINUTE, SECOND, MILLISECOND, MICROSECOND;

        LocalDate floor(LocalDate date) {
            switch (this) {
                case YEAR: return date.withDayOfYear(1);
                case QUARTER: return date.withDayOfMonth(1).withMonth(1+3*((date.getMonthValue()-1)/3));
                case MONTH: return date.withDayOfMonth(1);
                case ISO_WEEK: return date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                default: return date;
            }
        }
        LocalDateTime floor(LocalDateTime value) {
            switch (this) {
                case HOUR: return value.truncatedTo(ChronoUnit.HOURS);
                case MINUTE: return value.truncatedTo(ChronoUnit.MINUTES);
                case SECOND: return value.truncatedTo(ChronoUnit.SECONDS);
                case MILLISECOND: return value.truncatedTo(ChronoUnit.MILLIS);
                case MICROSECOND: return value.truncatedTo(ChronoUnit.MICROS);
                default: return floor(value.toLocalDate()).atStartOfDay();
            }
        }
        long quantumMicros() {
            switch (this) {
                case MICROSECOND: return 1;
                case MILLISECOND: return 1000;
                case SECOND: return 1000000;
                case MINUTE: return 60000000;
                case HOUR: return 3600000000L;
                default: return 86400000000L;
            }
        }

        String spelling(Dialect db) {
            if (db==Dialect.SQLSERVER) return name();
            String field=this==ISO_WEEK?"week":name().toLowerCase(Locale.ROOT);
            if (this==MILLISECOND || this==MICROSECOND) field+="s";
            return "'"+field+"'";
        }
        static Unit read(String raw,Dialect db,int at) throws SqlProblem {
            for (Unit unit:values()) if (Token.sameWord(unit.spelling(db),raw)) return unit;
            throw new SqlProblem("TEMPORAL_TRUNCATION_UNIT_REQUIRED",at);
        }
    }

    final TypedValue input;
    final Unit unit;
    final Span function,field;
    private final SqlType output;
    private final MetadataInput.CivilRange dates;
    private final TemporalValue.TimeBounds clock;

    private TemporalTruncation(TypedValue input,Unit unit,Span function,Span field,SqlType output) throws SqlProblem {
        this.input=input; this.unit=unit; this.function=function; this.field=field; this.output=output;
        MetadataInput.CivilRange bounds=input.civilRange();
        if (bounds==null && input.nullability()!=Nullability.NULL_ONLY)
            throw new SqlProblem("TEMPORAL_TRUNCATION_RANGE_REQUIRED",field.start);
        dates=bounds==null?null:MetadataInput.CivilRange.point(unit.floor(bounds.min))
                .union(MetadataInput.CivilRange.point(unit.floor(bounds.max)));
        if (dates!=null && dates.min.getYear()<1583)
            throw new SqlProblem("TEMPORAL_TRUNCATION_RANGE_REQUIRED",field.start);
        clock=dates==null?null:TemporalValue.TimeBounds.closed(floorTime(false),floorTime(true));
    }

    private LocalTime floorTime(boolean upper) {
        LocalTime time=input.timeBound(upper);
        if (time==null) time=upper?LocalTime.MAX:LocalTime.MIN;
        long quantum=Math.max(unit.quantumMicros()*1000L,TemporalValue.TimeBounds.stepNanos(retainedDigits()));
        return LocalTime.ofNanoOfDay(time.toNanoOfDay()/quantum*quantum);
    }

    @Override public LocalTime timeBound(boolean upper) { return clock==null?null:clock.bound(upper); }

    private static final class Exact extends TemporalTruncation implements KnownTemporal {
        private final LocalDateTime value;
        Exact(TypedValue input,Unit unit,Span function,Span field,SqlType output,LocalDateTime point) throws SqlProblem {
            super(input,unit,function,field,output);
            value=unit.floor(point);
        }
        @Override public LocalDateTime temporal() { return value; }
    }

    static String name(Dialect db) {
        return db==Dialect.POSTGRESQL?"pg_catalog.date_trunc":db==Dialect.SQLSERVER?"DATETRUNC":null;
    }
    static boolean recognizes(Function call,Dialect db) {
        List<String> parts=call.getMultipartName();
        return Token.sameWord(name(db),FunctionContracts.nativeName(parts,db));
    }

    static TemporalTruncation read(CastExpression cast,Function call,ExpressionReader reader,SchemaCatalog schema) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        Dialect db=cursor.syntax.dialect;
        SqlPlan.Feature.TEMPORAL_TRUNCATION.require(cursor.syntax.profile,cursor.position());
        if (call.getParameters()==null || call.getParameters().size()!=2 || call.isDistinct() || call.isAllColumns())
            throw cursor.problem("TEMPORAL_TRUNCATION_FORM_REQUIRED");
        Expression field=SqlSyntax.astAt(call.getParameters(),0,Expression.class,cursor.position());
        if (db==Dialect.SQLSERVER?!(field instanceof Column):!(field instanceof StringValue))
            throw cursor.problem("TEMPORAL_TRUNCATION_UNIT_REQUIRED");
        SqlType output=SqlType.declared(cast.getColDataType(),db);
        cursor.openCast(cast);
        Span function=reader.functionName(call,cursor.position());
        reader.requireTextCallBoundary(function);
        Span token=cursor.take().span;
        Unit unit=Unit.read(token.in(cursor.syntax.sql),db,token.start);
        cursor.expect(",");
        int start=cursor.position();
        TypedValue input=reader.resultValue(FunctionContracts.argument(call,1,cursor.position()));
        reader.argumentSince(start,QueryContract.ArgumentRole.TEMPORAL_TRUNCATION);
        SqlType type=input.type();
        if (type==null || type.family!=SqlType.Family.TIMESTAMP || type.zone!=SqlType.Zone.NONE ||
                type.fractionDigits==null || type.fractionDigits>6 ||
                !TemporalValue.civilOperation(input,output,minimumScale(unit)) ||
                !type.nativeName.equals(output.nativeName) || !type.nativeName.equals(db.civilTimestampCast()))
            throw new SqlProblem("TEMPORAL_TRUNCATION_TYPE_REQUIRED",function.start);
        if (db==Dialect.SQLSERVER && type.fractionDigits<minimumScale(unit))
            throw new SqlProblem("TEMPORAL_TRUNCATION_PRECISION_REQUIRED",token.start);
        schema.requireBuiltin(call,db,Arrays.asList(null,type),function.start);
        cursor.expect(")"); cursor.castAs();
        Span typeName=cursor.expect(output.nativeName).span;
        TemporalValue.consumePrecision(cursor,output);
        reader.casts.put(typeName,output);
        if (input instanceof KnownTemporal && ((KnownTemporal)input).temporal() instanceof LocalDateTime)
            return new Exact(input,unit,function,token,output,(LocalDateTime)((KnownTemporal)input).temporal());
        return new TemporalTruncation(input,unit,function,token,output);
    }

    int retainedDigits() { return Math.min(input.type().fractionDigits,minimumScale(unit)); }

    private static int minimumScale(Unit unit) {
        return unit==Unit.MICROSECOND?6:unit==Unit.MILLISECOND?3:0;
    }

    void plan(SqlSyntax source,DialectProfile target,List<TextEdit> edits) throws SqlProblem {
        if (source.dialect==target.dialect) return;
        if (name(target.dialect)==null) throw new SqlProblem("TEMPORAL_TRUNCATION_PROFILE_REQUIRED",function.start);
        SqlPlan.Feature.TEMPORAL_TRUNCATION.require(target,function.start);
        if (target.dialect==Dialect.SQLSERVER && input.type().fractionDigits<minimumScale(unit))
            throw new SqlProblem("TEMPORAL_TRUNCATION_PRECISION_REQUIRED",field.start);
        edits.add(new TextEdit(function,function.in(source.sql),name(target.dialect),Rule.TEMPORAL_TRUNCATION.id));
        edits.add(new TextEdit(field,field.in(source.sql),unit.spelling(target.dialect),Rule.TEMPORAL_TRUNCATION.id));
    }

    static TemporalTruncation underlying(TypedValue value) {
        while (value instanceof TemporalValue.Cast) value=((TemporalValue.Cast)value).input;
        return value instanceof TemporalTruncation?(TemporalTruncation)value:null;
    }

    boolean alignsMonths(int months) {
        return unit==Unit.YEAR || unit==Unit.QUARTER && months<=3 || unit==Unit.MONTH && months==1;
    }

    @Override public SqlType type() { return output; }
    @Override public Nullability nullability() { return input.nullability(); }
    @Override public TypedValue nullPreservingInput() { return input; }
    @Override public boolean safeToRepeat() { return input.safeToRepeat(); }
    @Override public MetadataInput.CivilRange civilRange() { return dates; }
    @Override public String operationEvidence() { return "TRUNCATE_"+unit+"("+input.domainEvidence()+")"; }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof TemporalTruncation)) return false;
        TemporalTruncation value=(TemporalTruncation)other;
        return unit==value.unit && output.sameTemporalDomain(value.output) && Objects.equals(dates,value.dates) &&
                TypedValue.sameResult(input,value.input);
    }
}
