package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.math.BigDecimal;
import java.time.temporal.ChronoField;
import java.time.temporal.TemporalAccessor;
import java.util.*;

/** An exact numeric projection of a field from an explicitly typed civil date or time. */
final class CalendarField implements TypedValue {
    @Override public boolean safeToRepeat() { return input.safeToRepeat(); }
    enum Part {
        YEAR(ChronoField.YEAR), MONTH(ChronoField.MONTH_OF_YEAR), DAY(ChronoField.DAY_OF_MONTH),
        HOUR(ChronoField.HOUR_OF_DAY), MINUTE(ChronoField.MINUTE_OF_HOUR), SECOND(ChronoField.SECOND_OF_MINUTE),
        MILLISECOND(ChronoField.NANO_OF_SECOND), MICROSECOND(ChronoField.NANO_OF_SECOND), NANOSECOND(ChronoField.NANO_OF_SECOND);
        final ChronoField field;
        Part(ChronoField field) { this.field=field; }
        boolean date() { return this==YEAR || this==MONTH || this==DAY; }
    }

    private final Part part;
    final TypedValue input;
    private final NumericRange range;
    private final SqlType domain;
    private final BigDecimal number;
    final Span function,unit,separator;

    CalendarField(Part part,TypedValue input,SqlType domain,Span function,Span unit,Span separator,DialectProfile from) throws SqlProblem {
        this.part=part; this.input=input; this.domain=domain;
        this.function=function; this.unit=unit; this.separator=separator;
        SqlType type=input.type();
        if (type==null || !type.temporal() || type.zone!=SqlType.Zone.NONE || type.fractionDigits==null ||
                (part.date()?type.family==SqlType.Family.TIME:type.nativeName.equals("DATE")))
            throw new SqlProblem("TEMPORAL_FIELD_INPUT_TYPE_REQUIRED",unit.start);
        if (!(input instanceof KnownTemporal) && input.nullability()!=Nullability.NULL_ONLY) {
            range=bounds(from);
            if (!range.fits(domain)) throw new SqlProblem("TEMPORAL_FIELD_PRECISION_REQUIRED",unit.start);
            number=null;
            return;
        }
        BigDecimal raw=extract(from.dialect);
        requirePrecision(from,raw);
        if (raw==null) number=null;
        else {
            try { number=domain.exactNumber(raw); }
            catch (ArithmeticException ex) { throw new SqlProblem("TEMPORAL_FIELD_PRECISION_REQUIRED",unit.start); }
            if (number==null) throw new SqlProblem("TEMPORAL_FIELD_PRECISION_REQUIRED",unit.start);
        }
        range=number==null?null:NumericRange.point(number);
    }

    static Part part(String spelling,Dialect db,int at) throws SqlProblem {
        String name=spelling==null?"":Token.keyword(spelling);
        if (db==Dialect.SQLSERVER) {
            switch (name) {
                case "YY": case "YYYY": name="YEAR"; break;
                case "MM": case "M": name="MONTH"; break;
                case "DD": case "D": name="DAY"; break;
                case "HH": name="HOUR"; break;
                case "MI": case "N": name="MINUTE"; break;
                case "SS": case "S": name="SECOND"; break;
                case "MS": name="MILLISECOND"; break;
                case "MCS": name="MICROSECOND"; break;
                case "NS": name="NANOSECOND"; break;
                default: break;
            }
        }
        if (db==Dialect.POSTGRESQL && (name.equals("MILLISECONDS") || name.equals("MICROSECONDS")))
            name=name.substring(0,name.length()-1);
        Part part;
        try { part=Part.valueOf(name); }
        catch (IllegalArgumentException unsupported) { throw new SqlProblem("TEMPORAL_FIELD_REQUIRED",at); }
        if (nativeUnit(part,db)==null) throw new SqlProblem("TEMPORAL_FIELD_REQUIRED",at);
        return part;
    }

    private static String nativeUnit(Part part,Dialect db) {
        switch (part) {
            case MILLISECOND:
                return db==Dialect.POSTGRESQL?"MILLISECONDS":db==Dialect.SQLSERVER?"MILLISECOND":null;
            case MICROSECOND:
                if (db==Dialect.POSTGRESQL) return "MICROSECONDS";
                return db==Dialect.SQLSERVER || db==Dialect.MYSQL || db==Dialect.MARIADB?"MICROSECOND":null;
            case NANOSECOND: return db==Dialect.SQLSERVER?"NANOSECOND":null;
            default: return part.name();
        }
    }

    private NumericRange bounds(DialectProfile profile) throws SqlProblem {
        MetadataInput.CivilRange dates=input.civilRange();
        int digits=input.type().fractionDigits;
        java.time.LocalTime low=input.timeBound(false),high=input.timeBound(true);
        if (digits<0 || digits>9 || dates==null && (part.date() || low==null || high==null))
            throw new SqlProblem("TEMPORAL_FIELD_INPUT_TYPE_REQUIRED",unit.start);
        if (!part.date() && low!=null && high!=null) {
            TypedValue base=input;
            while (base instanceof TemporalValue.Cast) base=((TemporalValue.Cast)base).input;
            if (base instanceof TemporalValue.Bound) digits=((TemporalValue.Bound)base).inputPrecision();
            // Never infer monotonicity across a wrapping component boundary.
            long period;
            switch (part) {
                case HOUR: period=86400; break;
                case MINUTE: period=3600; break;
                case SECOND: period=60; break;
                default: period=profile.dialect==Dialect.POSTGRESQL?60:1;
            }
            long periods=high.toSecondOfDay()/period-low.toSecondOfDay()/period;
            if (periods==1 && (part==Part.MINUTE || part==Part.SECOND && digits==0)) {
                int start=low.get(part.field),end=high.get(part.field);
                if (start>end+1) return wrapped(start,59,end);
            }
            if (periods==0) {
                BigDecimal a=extract(profile.dialect,low),b=extract(profile.dialect,high);
                requirePrecision(profile,a); requirePrecision(profile,b);
                if (low.equals(high)) return NumericRange.point(a);
                int scale=0;
                if (part==Part.SECOND && (profile.dialect==Dialect.POSTGRESQL || profile.dialect==Dialect.ORACLE))
                    scale=digits;
                if (part==Part.MILLISECOND && profile.dialect==Dialect.POSTGRESQL) scale=Math.max(0,digits-3);
                if (part==Part.SECOND && profile.dialect==Dialect.TIBERO && digits!=0)
                    throw new SqlProblem("TEMPORAL_FIELD_PRECISION_REQUIRED",unit.start);
                if (scale>0 && profile.dialect==Dialect.POSTGRESQL)
                    SqlPlan.Feature.PG_EXACT_EXTRACT.require(profile,unit.start);
                return new NumericRange(a,b,scale);
            }
        }
        TemporalTruncation cut=TemporalTruncation.underlying(input);
        if (cut!=null) {
            if (part==Part.DAY && cut.alignsMonths(1) || part==Part.MONTH && cut.alignsMonths(12))
                return NumericRange.point(BigDecimal.ONE);
            if (part==Part.MONTH && cut.alignsMonths(3)) {
                NumericRange.Outcomes quarters=new NumericRange.Outcomes();
                for (int month=1;month<=10;month+=3)
                    quarters.add(NumericRange.point(BigDecimal.valueOf(month)));
                return quarters.domain(domain);
            }
            long step=cut.unit.quantumMicros();
            if (part==Part.HOUR && step>=86400000000L || part==Part.MINUTE && step>=3600000000L ||
                    part==Part.SECOND && step>=60000000L ||
                    part.field==ChronoField.NANO_OF_SECOND && step>=60000000L)
                return NumericRange.point(BigDecimal.ZERO);
            if (step>=1000000) digits=0;
            else if (step>=1000) digits=Math.min(3,digits);
        }
        if (part==Part.YEAR) return new NumericRange(BigDecimal.valueOf(dates.min.getYear()),
                BigDecimal.valueOf(dates.max.getYear()),0);
        if (part.date()) return calendarRange(dates);
        // Each supported clock component is monotone within its enclosing minute or second.
        int step=1;
        for (int i=digits;i<9;i++) step*=10;
        java.time.LocalTime last=java.time.LocalTime.of(23,59,59,1000000000-step);
        BigDecimal max=extract(profile.dialect,last);
        requirePrecision(profile,max);
        return new NumericRange(BigDecimal.ZERO,max,Math.max(0,max.stripTrailingZeros().scale()));
    }

    private NumericRange calendarRange(MetadataInput.CivilRange dates) {
        int maximum=(int)part.field.range().getMaximum();
        int low=1,high=maximum;
        if (part==Part.MONTH) {
            long distance=dates.max.getLong(ChronoField.PROLEPTIC_MONTH)-dates.min.getLong(ChronoField.PROLEPTIC_MONTH);
            if (distance<11) {
                int start=dates.min.getMonthValue(),end=dates.max.getMonthValue();
                if (end<start) return wrapped(start,12,end);
                low=start;
                high=end;
            }
        } else {
            java.time.YearMonth first=java.time.YearMonth.from(dates.min),last=java.time.YearMonth.from(dates.max);
            if (first.equals(last)) {
                low=dates.min.getDayOfMonth();
                high=dates.max.getDayOfMonth();
            } else if (first.plusMonths(1).equals(last)) {
                int start=dates.min.getDayOfMonth(),end=dates.max.getDayOfMonth();
                if (start>end+1) return wrapped(start,first.lengthOfMonth(),end);
                high=Math.max(first.lengthOfMonth(),end);
            } else if (dates.max.toEpochDay()-dates.min.toEpochDay()<62) {
                high=dates.max.getDayOfMonth();
                for (java.time.YearMonth month=first;month.isBefore(last);month=month.plusMonths(1))
                    high=Math.max(high,month.lengthOfMonth());
            }
        }
        NumericRange interval=new NumericRange(BigDecimal.valueOf(low),BigDecimal.valueOf(high),0);
        if (low==high || low==1 && high==maximum || !interval.fits(domain)) return interval;
        return interval.discrete(domain);
    }

    // e.g. Feb 28 through Mar 1 in a leap year admits 28, 29 and 1,
    // not every day between 1 and 29.
    private NumericRange wrapped(int start,int maximum,int end) {
        NumericRange.Outcomes values=new NumericRange.Outcomes();
        for (int n=(int)part.field.range().getMinimum();n<=maximum;n++)
            if (n<=end || n>=start) values.add(NumericRange.point(BigDecimal.valueOf(n)));
        return values.domain(domain);
    }

    private BigDecimal extract(Dialect db) throws SqlProblem {
        return extract(db,input instanceof KnownTemporal?((KnownTemporal)input).temporal():null);
    }

    private BigDecimal extract(Dialect db,TemporalAccessor value) throws SqlProblem {
        if (value==null) return null;
        int component=value.get(part.field);
        if (part==Part.SECOND) {
            int fraction=value.get(ChronoField.NANO_OF_SECOND);
            if (db==Dialect.TIBERO && fraction!=0) throw new SqlProblem("TEMPORAL_FIELD_PRECISION_REQUIRED",unit.start);
            if (db==Dialect.POSTGRESQL || db==Dialect.ORACLE)
                return BigDecimal.valueOf(component).add(BigDecimal.valueOf(fraction,9));
        }
        if (part==Part.MILLISECOND || part==Part.MICROSECOND || part==Part.NANOSECOND) {
            int decimalPlaces=part==Part.MILLISECOND?6:part==Part.MICROSECOND?3:0;
            if (db==Dialect.POSTGRESQL) return BigDecimal.valueOf(component,decimalPlaces)
                    .add(BigDecimal.valueOf(value.get(ChronoField.SECOND_OF_MINUTE)).movePointRight(9-decimalPlaces));
            if (decimalPlaces>0) component/=part==Part.MILLISECOND?1000000:1000;
        }
        return BigDecimal.valueOf(component);
    }

    private void requirePrecision(DialectProfile profile,BigDecimal value) throws SqlProblem {
        if (profile.dialect==Dialect.POSTGRESQL && value!=null && !IntegerType.integral(value))
            SqlPlan.Feature.PG_EXACT_EXTRACT.require(profile,unit.start);
    }

    List<TextEdit> edits(SqlSyntax source,DialectProfile profile) throws SqlProblem {
        Dialect target=profile.dialect;
        if (source.dialect==target) return Collections.emptyList();
        String spelling=nativeUnit(part,target);
        if (spelling==null) throw new SqlProblem("TEMPORAL_FIELD_TARGET_REQUIRED",unit.start);
        if (number==null && range!=null && !range.equals(bounds(profile)))
            throw new SqlProblem("TEMPORAL_FIELD_TARGET_VALUE_REQUIRED",unit.start);
        BigDecimal actual=extract(target);
        requirePrecision(profile,actual);
        if (number!=null && (actual==null || number.compareTo(actual)!=0))
            throw new SqlProblem("TEMPORAL_FIELD_TARGET_VALUE_REQUIRED",unit.start);
        List<TextEdit> edits=new ArrayList<>();
        rename(source,edits,function,target==Dialect.SQLSERVER?"DATEPART":"EXTRACT",Rule.TEMPORAL_FIELD);
        rename(source,edits,unit,spelling,Rule.TEMPORAL_FIELD);
        if ((source.dialect==Dialect.SQLSERVER)!=(target==Dialect.SQLSERVER)) {
            String original=separator.in(source.sql);
            String replacement=",";
            if (target!=Dialect.SQLSERVER) {
                String word=Character.isLowerCase(unit.in(source.sql).charAt(0))?"from":"FROM";
                boolean left=separator.start==unit.end;
                boolean right=separator.end<source.sql.length() && Character.isLetter(source.sql.charAt(separator.end));
                replacement=(left?" ":"")+word+(right?" ":"");
            }
            edits.add(new TextEdit(separator,original,replacement,Rule.TEMPORAL_FIELD.id));
        }
        return edits;
    }

    static void rename(SqlSyntax source,List<TextEdit> edits,Span span,String name,Rule rule) {
        String raw=span.in(source.sql);
        if (Token.sameWord(raw,name)) return;
        if (raw.equals(raw.toLowerCase(Locale.ROOT))) name=name.toLowerCase(Locale.ROOT);
        edits.add(new TextEdit(span,raw,name,rule.id));
    }

    @Override public String operationEvidence() { return "EXTRACT_"+part+"("+input.domainEvidence()+")"; }
    @Override public SqlType type() { return domain; }
    @Override public Nullability nullability() { return input.nullability(); }
    @Override public TypedValue nullPreservingInput() { return input; }
    @Override public NumericRange numericRange() { return range; }
    @Override public BigDecimal knownNumber() {
        // A singleton derived from metadata still requires independent target
        // bounds in edits(). Only literal inputs can use direct extraction there.
        return domain.knownResult(range,nullability());
    }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof CalendarField)) return false;
        CalendarField value=(CalendarField)other;
        return part==value.part && TypedValue.sameResult(input,value.input) && domain.sameNumericDomain(value.domain) &&
                Objects.equals(number,value.number) && Objects.equals(range,value.range);
    }
}
