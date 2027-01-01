package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.math.BigDecimal;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.List;

/** Differences on a civil timeline. Boundary counting and whole elapsed units are distinct contracts. */
final class TemporalDifference implements TypedValue {
    final TypedValue start,end;
    final Span function,field;
    enum Unit {
        YEAR(12), QUARTER(3), MONTH(1), DAY(ChronoUnit.DAYS), HOUR(ChronoUnit.HOURS),
        MINUTE(ChronoUnit.MINUTES), SECOND(ChronoUnit.SECONDS), MICROSECOND(ChronoUnit.MICROS);
        final int months;
        final ChronoUnit fixed;
        Unit(int months) { this.months=months; fixed=null; }
        Unit(ChronoUnit fixed) { this.fixed=fixed; months=0; }
        static Unit read(String spelling,Dialect dialect,int at) throws SqlProblem {
            if (Token.sameWord("QUARTER",spelling) || dialect==Dialect.SQLSERVER &&
                    (Token.sameWord("QQ",spelling) || Token.sameWord("Q",spelling))) return QUARTER;
            CalendarField.Part part=CalendarField.part(spelling,dialect,at);
            for (Unit value:values()) if (value.name().equals(part.name())) return value;
            throw new SqlProblem("TEMPORAL_DIFFERENCE_UNIT_REQUIRED",at);
        }

        long crossed(LocalDateTime first,LocalDateTime last) {
            if (fixed!=null) return fixed.between(first.truncatedTo(fixed),last.truncatedTo(fixed));
            return monthIndex(last)/months-monthIndex(first)/months;
        }

        long elapsed(LocalDateTime first,LocalDateTime last) {
            if (fixed!=null) return fixed.between(first,last);
            // Whole months use the day and wall time as the anniversary.
            // Adding a month would clamp Jan 31 to February and lose this distinction.
            if (last.isBefore(first)) return -elapsed(last,first);
            long distance=monthIndex(last)-monthIndex(first);
            if (last.getDayOfMonth()<first.getDayOfMonth() || last.getDayOfMonth()==first.getDayOfMonth() &&
                    last.toLocalTime().isBefore(first.toLocalTime())) distance--;
            return distance/months;
        }

        private static long monthIndex(LocalDateTime time) {
            return 12L*time.getYear()+time.getMonthValue()-1;
        }
    }
    private final Unit unit;
    private final SqlType output;
    private final NumericRange range;
    private final Nullability nullable;
    private final boolean portable,boundaries;
    final boolean wide;

    static String name(Dialect db) {
        switch (db) {
            case MYSQL: case MARIADB: return "TIMESTAMPDIFF";
            case SQLSERVER: return "DATEDIFF";
            default: return null;
        }
    }

    TemporalDifference(TypedValue start,TypedValue end,SqlType output,Unit unit,
                       Span function,Span field,Dialect db,boolean wide) throws SqlProblem {
        this.wide=wide;
        this.start=start; this.end=end; this.output=output; this.unit=unit;
        this.function=function; this.field=field;
        ChronoUnit granularity=unit.fixed;
        boundaries=db==Dialect.SQLSERVER;
        validate(start); validate(end);
        nullable=TypedValue.strictNullability(start.nullability(),end.nullability());
        if (nullable==Nullability.NULL_ONLY) {
            range=null;
            portable=true;
            return;
        }
        LocalDateTime first=point(start),last=point(end);
        NumericRange relative=relativeRange(start,end,unit);
        if (relative!=null) {
            portable=true;
            range=relative;
        } else if (first!=null && last!=null) {
            long elapsed=unit.elapsed(first,last);
            long crossed=unit.crossed(first,last);
            portable=elapsed==crossed;
            range=NumericRange.point(BigDecimal.valueOf(boundaries?crossed:elapsed));
        } else {
            MetadataInput.CivilRange left=start.civilRange(),right=end.civilRange();
            if (left==null || right==null) throw new SqlProblem("TEMPORAL_DIFFERENCE_RANGE_REQUIRED",function.start);
            LocalDateTime a=limit(start,left.min,false),b=limit(start,left.max,true);
            LocalDateTime c=limit(end,right.min,false),d=limit(end,right.max,true);
            long minWhole=unit.elapsed(b,c),maxWhole=unit.elapsed(a,d);
            long minCross=unit.crossed(b,c),maxCross=unit.crossed(a,d);
            // For monotone differences a common singleton interval proves all
            // combinations. Equal non-singleton bounds alone are insufficient.
            long phase=granularity==null?-1:phase(start,granularity);
            portable=minWhole==maxWhole && minCross==maxCross && minWhole==minCross ||
                    phase>=0 && phase==phase(end,granularity) ||
                    unit.months!=0 && calendarAligned(start,unit.months) && calendarAligned(end,unit.months);
            long low=boundaries?minCross:minWhole;
            long high=boundaries?maxCross:maxWhole;
            range=new NumericRange(BigDecimal.valueOf(low),BigDecimal.valueOf(high),0);
        }
        if (!range.fits(SqlType.signed(boundaries && !wide?IntegerType.INTEGER:IntegerType.BIGINT)) ||
                !range.fits(output))
            throw new SqlProblem("TEMPORAL_DIFFERENCE_OVERFLOW",function.start);
    }

    private static boolean calendarAligned(TypedValue value,int months) {
        TemporalTruncation cut=TemporalTruncation.underlying(value);
        if (cut!=null && cut.alignsMonths(months)) return true;
        LocalDateTime time=point(value);
        return time!=null && time.getDayOfMonth()==1 && time.toLocalTime().equals(LocalTime.MIDNIGHT) &&
                (time.getMonthValue()-1)%months==0;
    }

    private static NumericRange relativeRange(TypedValue start,TypedValue end,Unit unit) {
        long quantum=unit.fixed==null?unit.months:unit.fixed.getDuration().toNanos()/1000;
        BigDecimal divisor=BigDecimal.valueOf(quantum);
        NumericRange delta=NumericRange.point(BigDecimal.ZERO);
        TypedValue base=null;
        for (int side=0;side<2;side++) {
            TypedValue value=side==0?start:end;
            while (value instanceof TemporalValue.Cast || value instanceof TemporalShift) {
                if (value instanceof TemporalValue.Cast) {
                    value=((TemporalValue.Cast)value).input;
                } else {
                    TemporalShift shift=(TemporalShift)value;
                    NumericRange offset=unit.fixed==null?shift.displacementMonths(unit.months):
                            shift.displacementMicros(quantum);
                    if (offset==null) return null;
                    delta=delta.add(side==0?offset.negate():offset);
                    value=shift.input;
                }
            }
            if (!(value instanceof Scalar) || ((Scalar)value).field==null || !value.safeToRepeat()) return null;
            if (side==0) base=value;
            else if (!TypedValue.sameResult(base,value)) return null;
        }
        if (delta.min.remainder(divisor).signum()!=0 || delta.max.remainder(divisor).signum()!=0) return null;
        return new NumericRange(delta.min.divideToIntegralValue(divisor),delta.max.divideToIntegralValue(divisor),0);
    }

    private void validate(TypedValue value) throws SqlProblem {
        SqlType t=value.type();
        if (t==null || t.family!=SqlType.Family.DATE && t.family!=SqlType.Family.TIMESTAMP ||
                t.zone!=SqlType.Zone.NONE || t.fractionDigits==null || t.fractionDigits>6 ||
                t.family==SqlType.Family.TIMESTAMP && !t.nativeName.equals("DATETIME2") && !t.nativeName.equals("DATETIME"))
            throw new SqlProblem("TEMPORAL_DIFFERENCE_TYPE_REQUIRED",function.start);
    }

    // Equal positions within a civil unit imply that boundary counts and elapsed
    // units agree in either direction, even for distinct dates and negative shifts.
    private static long phase(TypedValue value,ChronoUnit unit) {
        long quantum=unit.getDuration().toNanos()/1000;
        long offset=0;
        while (true) {
            LocalTime time=value.timeBound(false);
            if (time!=null && time.equals(value.timeBound(true)))
                return (offset+time.toNanoOfDay()/1000)%quantum;
            if (value instanceof TemporalValue.Cast) {
                value=((TemporalValue.Cast)value).input;
            } else if (value instanceof TemporalShift) {
                TemporalShift shift=(TemporalShift)value;
                // A calendar shift preserves the clock phase even when its
                // duration in days is not constant. Never use it as a duration.
                if (shift.preservesClock()) {
                    value=shift.input;
                    continue;
                }
                NumericRange displacement=shift.displacementMicros(quantum);
                if (displacement==null) return -1;
                long remainder=displacement.min.remainder(BigDecimal.valueOf(quantum)).longValueExact();
                offset=Math.floorMod(offset+remainder,quantum);
                value=shift.input;
            } else {
                if (value.type().family==SqlType.Family.DATE) return offset;
                if (value instanceof TemporalTruncation &&
                        ((TemporalTruncation)value).unit.quantumMicros()%quantum==0) return offset;
                int digits=unit==ChronoUnit.MICROS?6:unit==ChronoUnit.SECONDS?0:-1;
                return precision(value)<=digits?offset:-1;
            }
        }
    }

    private static int precision(TypedValue value) {
        while (value instanceof TemporalValue.Cast) value=((TemporalValue.Cast)value).input;
        if (value instanceof TemporalValue.Bound) return ((TemporalValue.Bound)value).inputPrecision();
        Integer digits=value.type().fractionDigits;
        // Missing lower-level evidence cannot prove alignment. Use the full civil bound.
        return digits==null?9:digits;
    }

    private static LocalDateTime point(TypedValue value) {
        if (!(value instanceof KnownTemporal)) return null;
        Object time=((KnownTemporal)value).temporal();
        return time instanceof LocalDate?((LocalDate)time).atStartOfDay():
                time instanceof LocalDateTime?(LocalDateTime)time:null;
    }

    private static LocalDateTime limit(TypedValue value,LocalDate date,boolean upper) {
        LocalDateTime exact=point(value);
        if (exact!=null) return exact;
        LocalTime clock=value.timeBound(upper);
        if (clock!=null) return date.atTime(clock);
        if (!upper || value.type().family!=SqlType.Family.TIMESTAMP) return date.atStartOfDay();
        int quantum=1;
        for (int i=precision(value);i<9;i++) quantum*=10;
        return date.atTime(23,59,59,1_000_000_000-quantum);
    }

    void plan(SqlSyntax source,Dialect target,List<TextEdit> changes) throws SqlProblem {
        if (name(target)==null || !portable && (target==Dialect.SQLSERVER)!=(source.dialect==Dialect.SQLSERVER))
            throw new SqlProblem("TEMPORAL_DIFFERENCE_BOUNDARY_REQUIRED",field.start);
        if (target==source.dialect) return;
        boolean needsWide=target==Dialect.SQLSERVER && range!=null && !range.fits(SqlType.signed(IntegerType.INTEGER));
        CalendarField.rename(source,changes,function,needsWide?"DATEDIFF_BIG":name(target),Rule.TEMPORAL_DIFFERENCE);
        CalendarField.rename(source,changes,field,unit.name(),Rule.TEMPORAL_DIFFERENCE);
    }

    @Override public SqlType type() { return output; }
    @Override public Nullability nullability() { return nullable; }
    @Override public boolean safeToRepeat() { return start.safeToRepeat() && end.safeToRepeat(); }
    @Override public NumericRange numericRange() { return range; }
    @Override public BigDecimal knownNumber() { return output.knownResult(range,nullable); }
    @Override public String operationEvidence() {
        return "DIFFERENCE_"+unit+"("+start.domainEvidence()+","+end.domainEvidence()+","+
                (wide?"BOUNDARIES_BIGINT":boundaries?"BOUNDARIES":"WHOLE_UNITS")+")";
    }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof TemporalDifference)) return false;
        TemporalDifference d=(TemporalDifference)other;
        return unit==d.unit && nullable==d.nullable && output.sameNumericDomain(d.output) &&
                TypedValue.sameResult(start,d.start) && TypedValue.sameResult(end,d.end) && portable==d.portable && (portable || boundaries==d.boundaries) &&
                (range==null?d.range==null:d.range!=null && range.min.compareTo(d.range.min)==0 && range.max.compareTo(d.range.max)==0);
    }
}
