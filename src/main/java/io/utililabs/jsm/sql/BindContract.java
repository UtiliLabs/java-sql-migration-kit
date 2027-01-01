package io.utililabs.jsm.sql;

import io.utililabs.jsm.internal.InputSnapshot;
import java.math.BigDecimal;
import java.sql.JDBCType;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoField;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjuster;
import java.time.temporal.TemporalAdjusters;
import java.util.*;

/** One physical parameter. Bounds are evidence for casts, never replacement SQL. */
public final class BindContract {
    public final JDBCType jdbc;
    final transient NumericRange range;
    final TypedValue.Nullability nullability;
    final transient SqlType domain;
    final transient List<String> texts;
    final transient MetadataInput.CivilRange dates;
    final int fractionDigits;
    final transient java.time.LocalTime firstTime,lastTime;
    private final transient int maxCharacters,maxBytes;
    private final transient BindContract afterTrim;
    // Bit n records a possible UTF-8 scalar width of n+1 bytes, never the scalar itself.
    private final transient int widths;
    private final transient java.util.Map<TextTrim.Side,TextBounds> spaceTrim;

    NumericRange trimmedLength(TextTrim.Side side,boolean bytes) {
        TextBounds bounds=spaceTrim.get(side);
        return bounds==null?null:bounds.length(bytes);
    }
    final transient boolean mayBeEmpty,printableKey,printableAscii,asciiOnly,noTrailingSpace;
    final transient int minCharacters,minBytes;

    private BindContract(JDBCType jdbc,SqlType domain,NumericRange range,TypedValue.Nullability nullability) {
        this(jdbc,domain,range,nullability,Collections.emptyList());
    }

    private BindContract(JDBCType jdbc,SqlType domain,NumericRange range,TypedValue.Nullability nullability,List<String> texts) {
        this(jdbc,domain,range,nullability,texts,0,0,texts.contains(""));
    }

    private BindContract(JDBCType jdbc,SqlType domain,NumericRange range,TypedValue.Nullability nullability,
                         List<String> texts,int maxCharacters,int maxBytes,boolean mayBeEmpty) {
        this(jdbc,domain,range,nullability,texts,maxCharacters,maxBytes,mayBeEmpty,null,0);
    }

    private BindContract(JDBCType jdbc,SqlType domain,NumericRange range,TypedValue.Nullability nullability,
                         List<String> texts,int maxCharacters,int maxBytes,boolean mayBeEmpty,
                         MetadataInput.CivilRange dates,int fractionDigits) {
        this(jdbc,domain,range,nullability,texts,maxCharacters,maxBytes,mayBeEmpty,dates,fractionDigits,0,0,false,false,false,null,Collections.emptyMap(),0);
    }

    private BindContract(JDBCType jdbc,SqlType domain,NumericRange range,TypedValue.Nullability nullability,
                         List<String> texts,int maxCharacters,int maxBytes,boolean mayBeEmpty,
                         MetadataInput.CivilRange dates,int fractionDigits,int minCharacters,int minBytes,boolean printableAscii,
                         boolean asciiOnly,boolean noTrailingSpace,BindContract afterTrim,
                         java.util.Map<TextTrim.Side,TextBounds> spaceTrim,int widths) {
        this(jdbc,domain,range,nullability,texts,maxCharacters,maxBytes,mayBeEmpty,dates,fractionDigits,
                minCharacters,minBytes,printableAscii,asciiOnly,noTrailingSpace,afterTrim,spaceTrim,widths,null,null);
    }

    private BindContract(JDBCType jdbc,SqlType domain,NumericRange range,TypedValue.Nullability nullability,
                         List<String> texts,int maxCharacters,int maxBytes,boolean mayBeEmpty,
                         MetadataInput.CivilRange dates,int fractionDigits,int minCharacters,int minBytes,boolean printableAscii,
                         boolean asciiOnly,boolean noTrailingSpace,BindContract afterTrim,
                         java.util.Map<TextTrim.Side,TextBounds> spaceTrim,int widths,
                         java.time.LocalTime firstTime,java.time.LocalTime lastTime) {
        this.firstTime=firstTime;
        this.lastTime=lastTime;
        this.widths=widths;
        this.spaceTrim=spaceTrim;
        this.afterTrim=afterTrim;
        this.asciiOnly=asciiOnly;
        this.noTrailingSpace=noTrailingSpace;
        this.minBytes=minBytes;
        this.minCharacters=minCharacters;
        this.printableAscii=printableAscii;
        this.printableKey=printableAscii && minCharacters>0 && noTrailingSpace;
        this.dates=dates;
        this.fractionDigits=fractionDigits;
        this.jdbc=jdbc; this.domain=domain; this.range=range; this.nullability=nullability;
        this.texts=texts;
        this.maxCharacters=maxCharacters;
        this.maxBytes=maxBytes;
        this.mayBeEmpty=mayBeEmpty;
    }

    /** Civil JDBC input. No system clock, default time zone or driver conversion is assumed. */
    public static BindContract civilDate(java.time.LocalDate value) {
        if (value==null) throw new IllegalArgumentException("BIND_CIVIL_VALUE_REQUIRED");
        return civil(JDBCType.DATE,value,null);
    }

    public static BindContract civilTimestamp(java.time.LocalDateTime value) {
        if (value==null) throw new IllegalArgumentException("BIND_CIVIL_VALUE_REQUIRED");
        return civil(JDBCType.TIMESTAMP,value.toLocalDate(),value.toLocalTime());
    }

    public static BindContract civilTime(java.time.LocalTime value) {
        if (value==null) throw new IllegalArgumentException("BIND_CIVIL_VALUE_REQUIRED");
        return civil(JDBCType.TIME,null,value);
    }

    /** Combine only proven non-null LocalDate and LocalTime operands. */
    public static BindContract atTime(BindContract date,BindContract time) {
        if (date==null || time==null || date.jdbc!=JDBCType.DATE || time.jdbc!=JDBCType.TIME ||
                date.nullability!=TypedValue.Nullability.NOT_NULL || time.nullability!=TypedValue.Nullability.NOT_NULL ||
                !date.civilEvidence() || !time.civilEvidence()) return null;
        return temporal(JDBCType.TIMESTAMP,TypedValue.Nullability.NOT_NULL,date.dates,time.fractionDigits,
                time.firstTime,time.lastTime);
    }

    /** A range endpoint alone cannot establish an application formatter input. */
    public Optional<java.time.temporal.TemporalAccessor> exactCivil() {
        if (!civilEvidence() || nullability!=TypedValue.Nullability.NOT_NULL) return Optional.empty();
        if (jdbc!=JDBCType.DATE && !firstTime.equals(lastTime)) return Optional.empty();
        if (jdbc!=JDBCType.TIME && !dates.min.equals(dates.max)) return Optional.empty();
        if (jdbc==JDBCType.DATE) return Optional.of(dates.min);
        if (jdbc==JDBCType.TIME) return Optional.of(firstTime);
        return Optional.of(dates.min.atTime(firstTime));
    }

    /** Explicit application projection of a timestamp, never an implicit SQL coercion. */
    public BindContract civilPart(JDBCType requested) {
        if (jdbc!=JDBCType.TIMESTAMP || nullability!=TypedValue.Nullability.NOT_NULL || dates==null ||
                requested!=JDBCType.DATE && requested!=JDBCType.TIME) return null;
        return requested==JDBCType.DATE?temporal(requested,nullability,dates,0,null,null):
                temporal(requested,nullability,null,fractionDigits,firstTime,lastTime);
    }

    /** Model only truncation that already occurs in the application. */
    public BindContract truncatedCivil(ChronoUnit unit) {
        if (unit==null || nullability!=TypedValue.Nullability.NOT_NULL ||
                jdbc!=JDBCType.TIME && jdbc!=JDBCType.TIMESTAMP || firstTime==null || lastTime==null) return null;
        int digits;
        switch (unit) {
            case NANOS: return this;
            case MICROS: digits=6; break;
            case MILLIS: digits=3; break;
            case SECONDS: case MINUTES: case HOURS: case HALF_DAYS: case DAYS: digits=0; break;
            default: return null;
        }
        LocalTime start=firstTime.truncatedTo(unit),end=lastTime.truncatedTo(unit);
        return temporal(jdbc,nullability,dates,start.equals(end)?fraction(start.getNano()):
                Math.min(fractionDigits,digits),start,end);
    }

    /** Calendar boundaries are monotone. Only fixed JDK operations are evaluated. */
    public BindContract calendarBoundary(String method) {
        if (method==null || nullability!=TypedValue.Nullability.NOT_NULL || dates==null) return null;
        TemporalAdjuster boundary;
        switch (method) {
            case "firstDayOfMonth": boundary=TemporalAdjusters.firstDayOfMonth(); break;
            case "lastDayOfMonth": boundary=TemporalAdjusters.lastDayOfMonth(); break;
            case "firstDayOfNextMonth": boundary=TemporalAdjusters.firstDayOfNextMonth(); break;
            case "firstDayOfYear": boundary=TemporalAdjusters.firstDayOfYear(); break;
            case "lastDayOfYear": boundary=TemporalAdjusters.lastDayOfYear(); break;
            case "firstDayOfNextYear": boundary=TemporalAdjusters.firstDayOfNextYear(); break;
            default: return null;
        }
        return adjustedCalendar(boundary);
    }

    /** A fixed weekday and a fixed direction are monotone over local dates. */
    public BindContract calendarBoundary(String method,java.time.DayOfWeek weekday) {
        if (method==null || weekday==null || nullability!=TypedValue.Nullability.NOT_NULL || dates==null) return null;
        TemporalAdjuster boundary;
        switch (method) {
            case "next": boundary=TemporalAdjusters.next(weekday); break;
            case "nextOrSame": boundary=TemporalAdjusters.nextOrSame(weekday); break;
            case "previous": boundary=TemporalAdjusters.previous(weekday); break;
            case "previousOrSame": boundary=TemporalAdjusters.previousOrSame(weekday); break;
            case "firstInMonth": boundary=TemporalAdjusters.firstInMonth(weekday); break;
            case "lastInMonth": boundary=TemporalAdjusters.lastInMonth(weekday); break;
            default: return null;
        }
        return adjustedCalendar(boundary);
    }

    private BindContract adjustedCalendar(TemporalAdjuster boundary) {
        try {
            return shifted(dates.min.with(boundary),dates.max.with(boundary),firstTime,lastTime,fractionDigits);
        } catch (DateTimeException outsideCalendar) {
            return null;
        }
    }

    /** Bounds after an explicit LocalDate/LocalTime field assignment at the call site. */
    public BindContract withCivilField(ChronoField field,long value) {
        if (field==null || nullability!=TypedValue.Nullability.NOT_NULL || !field.range().isValidValue(value))
            return null;
        try {
            if (field.isDateBased()) {
                if (dates==null) return null;
                boolean sameYear=dates.min.getYear()==dates.max.getYear();
                switch (field) {
                    case EPOCH_DAY: break;
                    case YEAR: case DAY_OF_YEAR:
                        if (!sameYear) return null;
                        break;
                    case MONTH_OF_YEAR: case DAY_OF_MONTH:
                        if (!sameYear || dates.min.getMonth()!=dates.max.getMonth()) return null;
                        break;
                    default: return null;
                }
                return shifted(dates.min.with(field,value),dates.max.with(field,value),firstTime,lastTime,fractionDigits);
            }
            if (firstTime==null || lastTime==null) return null;
            ChronoUnit unit;
            switch (field) {
                case AMPM_OF_DAY: unit=ChronoUnit.HALF_DAYS; break;
                case HOUR_OF_AMPM: case CLOCK_HOUR_OF_AMPM: case CLOCK_HOUR_OF_DAY:
                case HOUR_OF_DAY: unit=ChronoUnit.HOURS; break;
                case MINUTE_OF_DAY: case MINUTE_OF_HOUR: unit=ChronoUnit.MINUTES; break;
                case SECOND_OF_DAY: case SECOND_OF_MINUTE: unit=ChronoUnit.SECONDS; break;
                case NANO_OF_DAY: case MICRO_OF_DAY: case MILLI_OF_DAY:
                case MICRO_OF_SECOND: case MILLI_OF_SECOND:
                case NANO_OF_SECOND: unit=ChronoUnit.NANOS; break;
                default: return null;
            }
            LocalTime start=firstTime.with(field,value),end=lastTime.with(field,value);
            int digits=unit==ChronoUnit.NANOS?fraction(start.getNano()):fractionDigits;
            if (unit!=ChronoUnit.NANOS && !firstTime.truncatedTo(unit).equals(lastTime.truncatedTo(unit))) {
                // The suffix may wrap when its enclosing field is overwritten.
                int quantum=1;
                for (int i=digits;i<9;i++) quantum*=10;
                start=start.truncatedTo(unit);
                end=end.truncatedTo(unit).plus(1,unit).minusNanos(quantum);
            }
            return temporal(jdbc,nullability,dates,digits,start,end);
        } catch (DateTimeException invalidField) {
            return null;
        }
    }

    /** Apply an explicit java.time operation before binding. No JDBC timezone conversion. */
    public BindContract shiftCivil(ChronoUnit unit,long amount) {
        if (nullability!=TypedValue.Nullability.NOT_NULL || unit==null ||
                jdbc!=JDBCType.DATE && jdbc!=JDBCType.TIME && jdbc!=JDBCType.TIMESTAMP) return null;
        try {
            if (unit==ChronoUnit.YEARS || unit==ChronoUnit.MONTHS || unit==ChronoUnit.WEEKS || unit==ChronoUnit.DAYS) {
                if (dates==null || jdbc==JDBCType.TIME) return null;
                return shifted(dates.min.plus(amount,unit),dates.max.plus(amount,unit),firstTime,lastTime,fractionDigits);
            }
            if (jdbc==JDBCType.DATE || firstTime==null || lastTime==null ||
                    unit!=ChronoUnit.HOURS && unit!=ChronoUnit.MINUTES &&
                    unit!=ChronoUnit.SECONDS && unit!=ChronoUnit.MILLIS &&
                    unit!=ChronoUnit.MICROS && unit!=ChronoUnit.NANOS) return null;
            LocalTime start=firstTime.plus(amount,unit),end=lastTime.plus(amount,unit);
            int digits=firstTime.equals(lastTime)?fraction(start.getNano()):
                    Math.max(fractionDigits,fraction(start.getNano()));
            // A wrapped interval is not a contiguous clock range. Widen to
            // the full day on its own precision grid, never to arbitrary nanos.
            if (end.isBefore(start)) {
                int quantum=1;
                for (int i=digits;i<9;i++) quantum*=10;
                start=LocalTime.MIDNIGHT;
                end=LocalTime.MIDNIGHT.minusNanos(quantum);
            }
            if (jdbc==JDBCType.TIME) return temporal(jdbc,nullability,null,digits,start,end);
            if (dates==null) return null;
            return shifted(dates.min.atTime(firstTime).plus(amount,unit).toLocalDate(),
                    dates.max.atTime(lastTime).plus(amount,unit).toLocalDate(),start,end,digits);
        } catch (ArithmeticException | DateTimeException outsideCalendar) {
            return null;
        }
    }

    private BindContract shifted(LocalDate first,LocalDate last,LocalTime start,LocalTime end,int digits) {
        if (first.getYear()<1583 || last.getYear()>9998 || last.isBefore(first)) return null;
        MetadataInput.CivilRange days=MetadataInput.CivilRange.point(first).union(MetadataInput.CivilRange.point(last));
        return temporal(jdbc,nullability,days,digits,start,end);
    }

    private static int fraction(int nanos) {
        int digits=9;
        while (digits>0 && nanos%10==0) { digits--; nanos/=10; }
        return digits;
    }

    private static BindContract civil(JDBCType type,java.time.LocalDate day,java.time.LocalTime time) {
        if (day!=null && (day.getYear()<1583 || day.getYear()>9998)) throw new IllegalArgumentException("BIND_CIVIL_RANGE_REQUIRED");
        return temporal(type,TypedValue.Nullability.NOT_NULL,day==null?null:MetadataInput.CivilRange.point(day),
                time==null?0:fraction(time.getNano()),time,time);
    }

    private static BindContract temporal(JDBCType type,TypedValue.Nullability state,MetadataInput.CivilRange dates,
                                         int digits,java.time.LocalTime first,java.time.LocalTime last) {
        return new BindContract(type,null,null,state,Collections.emptyList(),0,0,false,dates,digits,
                0,0,false,false,false,null,Collections.emptyMap(),0,first,last);
    }

    boolean civilEvidence() {
        if (jdbc!=JDBCType.DATE && jdbc!=JDBCType.TIME && jdbc!=JDBCType.TIMESTAMP ||
                nullability==null || nullability==TypedValue.Nullability.UNKNOWN) return false;
        if (nullability==TypedValue.Nullability.NULL_ONLY) return true;
        if (jdbc!=JDBCType.TIME && dates==null) return false;
        if (jdbc==JDBCType.DATE) return fractionDigits==0;
        return firstTime!=null && lastTime!=null && !firstTime.isAfter(lastTime) && fractionDigits<=9 &&
                fraction(firstTime.getNano())<=fractionDigits && fraction(lastTime.getNano())<=fractionDigits;
    }

    private BindContract unionCivil(BindContract other) {
        if (!civilEvidence() || !other.civilEvidence()) return null;
        MetadataInput.CivilRange combined=dates==null?other.dates:other.dates==null?dates:dates.union(other.dates);
        java.time.LocalTime low=null,high=null;
        if (nullability==TypedValue.Nullability.NULL_ONLY) { low=other.firstTime; high=other.lastTime; }
        else if (other.nullability==TypedValue.Nullability.NULL_ONLY) { low=firstTime; high=lastTime; }
        else if (firstTime!=null && other.firstTime!=null) {
            low=firstTime.isBefore(other.firstTime)?firstTime:other.firstTime;
            high=lastTime.isAfter(other.lastTime)?lastTime:other.lastTime;
        }
        return temporal(jdbc,nullability==other.nullability?nullability:TypedValue.Nullability.NULLABLE,
                combined,Math.max(fractionDigits,other.fractionDigits),low,high);
    }

    public static BindContract typed(JDBCType type) {
        SqlType domain=type==JDBCType.TINYINT?null:signed(type);
        return new BindContract(type,domain,domain==null?null:domain.integer.range(),TypedValue.Nullability.UNKNOWN);
    }

    private static SqlType signed(JDBCType type) {
        if (type==null) return null;
        switch (type) {
            case TINYINT: return SqlType.signed(IntegerType.TINYINT);
            case SMALLINT: return SqlType.signed(IntegerType.SMALLINT);
            case INTEGER: return SqlType.signed(IntegerType.INTEGER);
            case BIGINT: return SqlType.signed(IntegerType.BIGINT);
            default: return null;
        }
    }

    /** Byte-array size evidence only. The payload never enters the binding model. */
    public static BindContract binaryBytes(int minimum,int maximum) {
        if (minimum<0 || maximum<minimum) throw new IllegalArgumentException("BIND_BINARY_DOMAIN_REQUIRED");
        return binaryBytes(minimum,maximum,TypedValue.Nullability.NOT_NULL);
    }

    private static BindContract binaryBytes(int minimum,int maximum,TypedValue.Nullability state) {
        return new BindContract(JDBCType.VARBINARY,null,null,state,Collections.emptyList(),0,maximum,false,
                null,0,0,minimum,false,false,false,null,Collections.emptyMap(),0);
    }

    public OptionalInt binaryLengthBound(boolean upper) {
        return jdbc==JDBCType.VARBINARY && nullability==TypedValue.Nullability.NOT_NULL?
                OptionalInt.of(upper?maxBytes:minBytes):OptionalInt.empty();
    }

    private BindContract unionBytes(BindContract other) {
        if (nullability==TypedValue.Nullability.UNKNOWN || other.nullability==TypedValue.Nullability.UNKNOWN) return null;
        boolean leftNull=nullability==TypedValue.Nullability.NULL_ONLY,rightNull=other.nullability==TypedValue.Nullability.NULL_ONLY;
        if (leftNull && rightNull) return this;
        int minimum=leftNull?other.minBytes:rightNull?minBytes:Math.min(minBytes,other.minBytes);
        return binaryBytes(minimum,Math.max(maxBytes,other.maxBytes),
                allowsNull() || other.allowsNull()?TypedValue.Nullability.NULLABLE:TypedValue.Nullability.NOT_NULL);
    }

    void requireBinaryAssignment(SqlType target,int at) throws SqlProblem {
        if (jdbc!=JDBCType.VARBINARY || nullability==TypedValue.Nullability.UNKNOWN || !target.binaryCapacity())
            throw new SqlProblem("BIND_BINARY_DOMAIN_REQUIRED",at);
        if (nullability==TypedValue.Nullability.NULL_ONLY) return;
        if (minBytes==0) throw new SqlProblem("BIND_BINARY_EMPTY_REQUIRED",at);
        if (maxBytes>target.length) throw new SqlProblem("DML_ASSIGNMENT_BINARY_CAPACITY_REQUIRED",at);
    }

    public static BindContract sqlNull(JDBCType type) {
        return new BindContract(type,signed(type),null,TypedValue.Nullability.NULL_ONLY);
    }

    public boolean onlyNull() { return nullability==TypedValue.Nullability.NULL_ONLY; }

    public boolean allowsNull() {
        return nullability==TypedValue.Nullability.NULL_ONLY || nullability==TypedValue.Nullability.NULLABLE;
    }

    /** Restrict a known Java reference at a dominating null check. */
    public BindContract guardedReference(boolean isNull) {
        if (nullability==TypedValue.Nullability.UNKNOWN) return null;
        if (isNull) return allowsNull()?sqlNull(jdbc):null;
        if (nullability==TypedValue.Nullability.NULL_ONLY) return null;
        if (nullability==TypedValue.Nullability.NOT_NULL) return this;
        if ((signed(jdbc)!=null || fixedPoint(jdbc)) && domain!=null && range!=null)
            return new BindContract(jdbc,domain,range,TypedValue.Nullability.NOT_NULL);
        if (jdbc==JDBCType.VARBINARY) return binaryBytes(minBytes,maxBytes);
        if (characterInput()) {
            BindContract trimmed=afterTrim==null?null:afterTrim.guardedReference(false);
            return new BindContract(jdbc,null,null,TypedValue.Nullability.NOT_NULL,texts,maxCharacters,maxBytes,
                    mayBeEmpty,null,0,minCharacters,minBytes,printableAscii,asciiOnly,noTrailingSpace,trimmed,spaceTrim,widths);
        }
        if (jdbc==JDBCType.DATE || jdbc==JDBCType.TIMESTAMP || jdbc==JDBCType.TIME)
            return temporal(jdbc,TypedValue.Nullability.NOT_NULL,dates,fractionDigits,firstTime,lastTime);
        return null;
    }

    public static BindContract integer(JDBCType type,BigDecimal value) {
        SqlType domain=signed(type);
        if (domain==null) throw new IllegalArgumentException("BIND_INTEGER_REQUIRED");
        NumericRange bounds=domain.integer.range();
        if (value!=null) {
            if (value.scale()!=0 || value.compareTo(bounds.min)<0 || value.compareTo(bounds.max)>0)
                throw new IllegalArgumentException("BIND_INTEGER_RANGE_REQUIRED");
            bounds=NumericRange.point(value);
        }
        return new BindContract(type,domain,bounds,TypedValue.Nullability.NOT_NULL);
    }

    static BindContract key(JDBCType type,SqlType result,NumericRange range,int offset) throws SqlProblem {
        SqlType domain=fixedPoint(type)?result:signed(type);
        if (domain==null || range==null || !range.fits(domain))
            throw new SqlProblem("SELECT_KEY_RETURN_CONTRACT_REQUIRED",offset);
        return new BindContract(type,domain,range.withChoiceType(domain),TypedValue.Nullability.NOT_NULL);
    }

    /** A continuous Java integer domain, including values between the endpoints. */
    public static BindContract integerRange(JDBCType type,long low,long high) {
        if (low>high) throw new IllegalArgumentException("BIND_INTEGER_RANGE_REQUIRED");
        BindContract first=integer(type,BigDecimal.valueOf(low));
        if (low==high) return first;
        BindContract last=integer(type,BigDecimal.valueOf(high));
        return new BindContract(type,first.domain,new NumericRange(first.range.min,last.range.max,0),TypedValue.Nullability.NOT_NULL);
    }

    public static BindContract integerChoices(JDBCType type,long[] values) {
        if (values==null || values.length==0 || values.length>64)
            throw new IllegalArgumentException("BIND_INTEGER_RANGE_REQUIRED");
        long low=values[0],high=low;
        List<NumericRange> points=new ArrayList<>(values.length);
        for (long n:values) {
            low=Math.min(low,n);
            high=Math.max(high,n);
            points.add(NumericRange.point(BigDecimal.valueOf(n)));
        }
        BindContract bounds=integerRange(type,low,high);
        return new BindContract(type,bounds.domain,bounds.range.withPoints(points,bounds.domain),bounds.nullability);
    }

    public static boolean fixedPoint(JDBCType type) {
        return type==JDBCType.DECIMAL || type==JDBCType.NUMERIC;
    }

    /** A mapper chooses the JDBC code after collecting the caller's Java BigDecimal. */
    public BindContract decimalHandler(JDBCType handler) {
        if (!fixedPoint(jdbc) || !fixedPoint(handler)) return null;
        return jdbc==handler?this:new BindContract(handler,domain,range,nullability);
    }

    public static BindContract decimal(BigDecimal value) {
        if (value==null || value.scale()<0 || value.scale()>38 || value.precision()>38)
            throw new IllegalArgumentException("BIND_DECIMAL_DOMAIN_REQUIRED");
        SqlType domain=SqlType.decimal("DECIMAL",Math.max(value.precision(),value.scale()),value.scale());
        return new BindContract(JDBCType.DECIMAL,domain,NumericRange.point(value),TypedValue.Nullability.NOT_NULL);
    }

    /** Share declared capacity across source files without retaining the caller's BigDecimal. */
    public BindContract decimalCapacity() {
        if (nullDecimal()) return this;
        if (!fixedPoint(jdbc) || domain==null || domain.family!=SqlType.Family.EXACT_DECIMAL) return null;
        return new BindContract(jdbc,domain,NumericRange.declared(domain),nullability);
    }

    /** Common capacity for independent callers, without changing the scale of any actual bind. */
    public BindContract combinedDecimalCapacity(BindContract other) {
        if (other==null || !fixedPoint(jdbc) || other.jdbc!=jdbc) return null;
        if (nullDecimal() || other.nullDecimal()) {
            BindContract merged=union(other);
            return merged==null?null:merged.decimalCapacity();
        }
        if (domain==null || other.domain==null) return null;
        int scale=Math.max(domain.scale,other.domain.scale);
        int whole=Math.max(domain.precision-domain.scale,other.domain.precision-other.domain.scale);
        if (whole+scale>38) return null;
        SqlType joined=SqlType.decimal("DECIMAL",whole+scale,scale);
        TypedValue.Nullability state=nullability==other.nullability?nullability:
                nullability==TypedValue.Nullability.UNKNOWN || other.nullability==TypedValue.Nullability.UNKNOWN?
                        TypedValue.Nullability.UNKNOWN:TypedValue.Nullability.NULLABLE;
        return new BindContract(jdbc,joined,NumericRange.declared(joined),state);
    }

    static boolean validText(String value) {
        return value!=null && value.length()<=TextValue.MAX_UNITS && value.codePoints().noneMatch(cp->
                Character.isISOControl(cp) || cp>=Character.MIN_SURROGATE && cp<=Character.MAX_SURROGATE);
    }

    public static BindContract varchar(String value) {
        if (value==null) return sqlNull(JDBCType.VARCHAR);
        if (!validText(value))
            throw new IllegalArgumentException("BIND_CHARACTER_DOMAIN_REQUIRED");
        return new BindContract(JDBCType.VARCHAR,null,null,TypedValue.Nullability.NOT_NULL,Collections.singletonList(value));
    }

    /** Attach the physical JDBC character setter after Java string evaluation.
     * National input is not evidence for an ordinary VARCHAR cast or format mask. */
    public BindContract nationalCharacterInput() {
        if (jdbc==JDBCType.NVARCHAR) return this;
        if (jdbc!=JDBCType.VARCHAR) return null;
        return new BindContract(JDBCType.NVARCHAR,null,null,nullability,texts,maxCharacters,maxBytes,mayBeEmpty,
                null,0,minCharacters,minBytes,printableAscii,asciiOnly,noTrailingSpace,
                afterTrim==null?null:afterTrim.nationalCharacterInput(),spaceTrim,widths);
    }

    private boolean characterInput() { return jdbc==JDBCType.VARCHAR || jdbc==JDBCType.NVARCHAR; }

    /** Explicit String.getBytes(UTF_8), after all Java transformations. */
    public BindContract utf8BinaryInput() {
        BindContract text=characterCapacity();
        if (text==null || text.nullability!=TypedValue.Nullability.NOT_NULL ||
                text.maxCharacters==0 && !text.mayBeEmpty) return null;
        return binaryBytes(text.minBytes,text.maxBytes);
    }

    public OptionalInt codePointBound(boolean upper) {
        BindContract text=characterCapacity();
        if (text==null || text.nullability!=TypedValue.Nullability.NOT_NULL ||
                text.maxCharacters==0 && !text.mayBeEmpty) return OptionalInt.empty();
        return OptionalInt.of(upper?text.maxCharacters:text.minCharacters);
    }

    public OptionalInt javaLengthBound(boolean upper) {
        if (nullability!=TypedValue.Nullability.NOT_NULL) return OptionalInt.empty();
        NumericRange units=utf16Units();
        return units==null?OptionalInt.empty():OptionalInt.of((upper?units.max:units.min).intValueExact());
    }

    /** UTF-16 code units in non-null Java values, independent of the DB storage encoding. */
    NumericRange utf16Units() {
        if (!characterInput() || nullability==TypedValue.Nullability.NULL_ONLY ||
                nullability==TypedValue.Nullability.UNKNOWN) return null;
        if (!texts.isEmpty()) {
            int min=Integer.MAX_VALUE,max=0;
            for (String value:texts) {
                min=Math.min(min,value.length());
                max=Math.max(max,value.length());
            }
            return TextValue.lengths(min,max);
        }
        if (maxCharacters<=0) return null;
        // Only four-byte UTF-8 scalars occupy two UTF-16 units. When the
        // individual scalars are unknown, retain conservative bounds.
        int min=widths==8?2*minCharacters:minCharacters;
        int max=widths!=0 && (widths&8)==0?maxCharacters:
                maxCharacters+Math.min(maxCharacters,Math.max(0,maxBytes-maxCharacters)/3);
        return TextValue.lengths(min,max);
    }

    boolean hasTextAlternatives() {
        return jdbc==JDBCType.VARCHAR && nullability!=TypedValue.Nullability.UNKNOWN &&
                (!texts.isEmpty() || nullability==TypedValue.Nullability.NULL_ONLY);
    }

    /** Java null is emitted only for a proven SQL NULL alternative, never for absent evidence. */
    List<String> textAlternatives(String diagnostic,int at) throws SqlProblem {
        if (!hasTextAlternatives()) throw new SqlProblem(diagnostic,at);
        if (nullability==TypedValue.Nullability.NOT_NULL) return texts;
        if (nullability==TypedValue.Nullability.NULL_ONLY) return Collections.singletonList(null);
        List<String> choices=new ArrayList<>(texts);
        choices.add(null);
        return Collections.unmodifiableList(choices);
    }

    String exactText() { return texts.size()==1 && nullability==TypedValue.Nullability.NOT_NULL?texts.get(0):null; }

    /** Keep both length units across caller boundaries without retaining application strings. */
    public BindContract characterCapacity() { return characterCapacity(false,null); }

    /** Java input before a DTO setter. Whitespace controls may be removed by
     * Java trim, but must never become exact SQL literals or format masks. */
    public static BindContract dtoCharacterCapacity(String input) {
        if (input==null) return sqlNull(JDBCType.VARCHAR);
        if (input.length()>TextValue.MAX_UNITS || input.codePoints().anyMatch(cp->
                Character.isISOControl(cp) && cp!='\t' && cp!='\n' && cp!='\r' ||
                cp>=Character.MIN_SURROGATE && cp<=Character.MAX_SURROGATE)) return null;
        return new BindContract(JDBCType.VARCHAR,null,null,TypedValue.Nullability.NOT_NULL,
                Collections.singletonList(input)).dtoCharacterCapacity();
    }

    /** Preserve redacted pre/post transfer bounds until the DTO declaration is available. */
    public BindContract dtoCharacterCapacity() {
        if (texts.isEmpty()) return characterCapacity();
        return characterCapacity(false,characterCapacity(true,null));
    }

    private BindContract characterCapacity(boolean trim,BindContract trimmed) {
        if (!characterInput() || nullability==TypedValue.Nullability.UNKNOWN) return null;
        if (texts.isEmpty()) return this;
        int widths=0,chars=0,bytes=0,min=Integer.MAX_VALUE,leastBytes=Integer.MAX_VALUE;
        boolean printable=true,ascii=true,unpadded=true;
        Map<TextTrim.Side,TextBounds> measures=new EnumMap<>(TextTrim.Side.class);
        for (String raw:texts) {
            String value=trim?raw.trim():raw;
            int length=TextValue.units(value,false);
            chars=Math.max(chars,length);
            min=Math.min(min,length);
            printable&=value.chars().allMatch(c->c>=32 && c<=126);
            int encoded=TextValue.units(value,true);
            TextBounds.measureTrim(measures,value,length,encoded);
            if (length==encoded && length>0) widths|=1;
            else for (int pos=0;pos<value.length() && widths!=15;) {
                int cp=value.codePointAt(pos);
                widths|=cp<128?1:cp<2048?2:cp<65536?4:8;
                pos+=Character.charCount(cp);
            }
            ascii&=encoded==length;
            unpadded&=!value.endsWith(" ");
            bytes=Math.max(bytes,encoded);
            leastBytes=Math.min(leastBytes,encoded);
        }
        return capacity(nullability,chars,bytes,min==0,min,leastBytes,printable,ascii,unpadded,trimmed,Collections.unmodifiableMap(measures),widths);
    }

    private BindContract capacity(TypedValue.Nullability state,int chars,int bytes,boolean empty,int minimum,
                                  int leastBytes,boolean printable,boolean ascii,boolean unpadded,BindContract trimmed,
                                  java.util.Map<TextTrim.Side,TextBounds> measures,int mask) {
        // Zero width with a known empty alternative is distinct from SQL NULL and unknown width.
        List<String> exact=empty && chars==0?Collections.singletonList(""):Collections.emptyList();
        return new BindContract(jdbc,null,null,state,exact,chars,bytes,empty,null,0,minimum,leastBytes,printable,ascii,unpadded,trimmed,measures,mask);
    }

    /** Java invocation conversion, before a mapper boxes the declared primitive. */
    public BindContract primitiveCapacity(JDBCType target) {
        SqlType from=signed(jdbc),to=signed(target);
        if (from==null || to==null || range==null || nullability!=TypedValue.Nullability.NOT_NULL ||
                !to.integer.covers(from.integer)) return null;
        return jdbc==target?this:new BindContract(target,to,range.withChoiceType(to),nullability);
    }

    public BindContract combinedCapacity(BindContract other) {
        if (other==null || jdbc==null || jdbc!=other.jdbc) return null;
        if (signed(jdbc)!=null || jdbc==JDBCType.VARBINARY || jdbc==JDBCType.DATE || jdbc==JDBCType.TIME || jdbc==JDBCType.TIMESTAMP) return union(other);
        if (fixedPoint(jdbc)) return combinedDecimalCapacity(other);
        if (!characterInput()) return null;
        BindContract a=characterCapacity(),b=other.characterCapacity();
        if (a==null || b==null) return null;
        BindContract trimmed=null;
        if (a.afterTrim!=null || b.afterTrim!=null)
            trimmed=combineText(a.trimmedCapacity(true),b.trimmedCapacity(true),null);
        return combineText(a,b,trimmed);
    }

    private static BindContract combineText(BindContract a,BindContract b,BindContract trimmed) {
        TypedValue.Nullability state=a.nullability==b.nullability?a.nullability:TypedValue.Nullability.NULLABLE;
        boolean leftNull=a.nullability==TypedValue.Nullability.NULL_ONLY;
        boolean rightNull=b.nullability==TypedValue.Nullability.NULL_ONLY;
        int minimum=leftNull?b.minCharacters:rightNull?a.minCharacters:Math.min(a.minCharacters,b.minCharacters);
        int leastBytes=leftNull?b.minBytes:rightNull?a.minBytes:Math.min(a.minBytes,b.minBytes);
        boolean printable=leftNull?b.printableAscii:rightNull?a.printableAscii:a.printableAscii && b.printableAscii;
        return a.capacity(state,Math.max(a.maxCharacters,b.maxCharacters),Math.max(a.maxBytes,b.maxBytes),
                a.mayBeEmpty || b.mayBeEmpty,minimum,leastBytes,printable,
                (leftNull || a.asciiOnly) && (rightNull || b.asciiOnly),
                (leftNull || a.noTrailingSpace) && (rightNull || b.noTrailingSpace),trimmed,
                leftNull?b.spaceTrim:rightNull?a.spaceTrim:TextBounds.combinedTrim(a.spaceTrim,b.spaceTrim),a.widths|b.widths);
    }

    private TextBounds textSizes() {
        return TextBounds.of(TextValue.lengths(minCharacters,maxCharacters),TextValue.lengths(minBytes,maxBytes));
    }

    // Synthetic Java substrings and literals inherit the consuming handler.
    // Never narrow a national character contract back to VARCHAR.
    private BindContract textHandler(BindContract value) {
        if (value==null || !characterInput()) return null;
        return jdbc==JDBCType.NVARCHAR?value.nationalCharacterInput():value.jdbc==jdbc?value:null;
    }

    /** Java String + renders null as four characters. String.concat instead
     * rejects a nullable receiver or argument. Neither rule is SQL CONCAT. */
    public BindContract concatenatedCapacity(BindContract right,boolean plus) {
        if (right==null) return null;
        if (jdbc==JDBCType.VARCHAR && right.jdbc==JDBCType.NVARCHAR)
            return nationalCharacterInput().concatenatedCapacity(right,plus);
        BindContract a=javaTextCapacity(plus),b=right.javaTextCapacity(plus);
        if (a==null || b==null || a.maxCharacters+b.maxCharacters>TextValue.MAX_UNITS) return null;
        Map<TextTrim.Side,TextBounds> spaces=TextBounds.joinedTrim(a.textSizes(),a.spaceTrim,b.textSizes(),b.spaceTrim);
        boolean printable=a.printableAscii && b.printableAscii,ascii=a.asciiOnly && b.asciiOnly;
        int mask=a.widths|b.widths;
        BindContract trimmed=null;
        if (!printable) {
            Map<TextTrim.Side,TextBounds> leftJava=a.javaTrimSides(),rightJava=b.javaTrimSides();
            TextBounds both=TextBounds.joinedTrim(a.textSizes(),leftJava,b.textSizes(),rightJava).get(TextTrim.Side.BOTH);
            if (both!=null) trimmed=trimResult(TypedValue.Nullability.NOT_NULL,both,printable,ascii,mask);
        }
        return capacity(TypedValue.Nullability.NOT_NULL,a.maxCharacters+b.maxCharacters,a.maxBytes+b.maxBytes,
                a.mayBeEmpty && b.mayBeEmpty,a.minCharacters+b.minCharacters,a.minBytes+b.minBytes,
                printable,ascii,b.noTrailingSpace && (!b.mayBeEmpty || a.noTrailingSpace),trimmed,spaces,mask);
    }

    private Map<TextTrim.Side,TextBounds> javaTrimSides() {
        if (printableAscii || widths!=0 && (widths&1)==0) return spaceTrim;
        if (afterTrim==null) return Collections.emptyMap();
        TextBounds sql=spaceTrim.get(TextTrim.Side.BOTH);
        // Java removes a superset of ordinary spaces. If both resulting
        // lengths are one and the same fixed value, neither end lost more.
        if (sql!=null && sql.characters.exact()!=null && afterTrim.minCharacters==afterTrim.maxCharacters &&
                sql.characters.exact().compareTo(BigDecimal.valueOf(afterTrim.minCharacters))==0) return spaceTrim;
        // Redaction may have lost which end contained controls. Either
        // one-sided trim lies between the fully trimmed and original sizes.
        TextBounds side=TextBounds.of(TextValue.lengths(afterTrim.minCharacters,maxCharacters),
                TextValue.lengths(afterTrim.minBytes,maxBytes));
        Map<TextTrim.Side,TextBounds> sides=new EnumMap<>(TextTrim.Side.class);
        sides.put(TextTrim.Side.LEADING,side);
        sides.put(TextTrim.Side.TRAILING,side);
        sides.put(TextTrim.Side.BOTH,afterTrim.textSizes());
        return sides;
    }

    private BindContract trimResult(TypedValue.Nullability state,TextBounds size,boolean printable,boolean ascii,int mask) {
        int low=size.characters.min.intValueExact(),high=size.characters.max.intValueExact();
        return capacity(state,high,size.bytes.max.intValueExact(),low==0,low,size.bytes.min.intValueExact(),
                printable,ascii,true,null,allSides(size),high==0?0:mask);
    }

    /** Evaluate only the non-null branch of an explicit Java null guard. */
    public BindContract affixedCapacity(BindContract literal,boolean prefix,boolean plus,boolean guarded) {
        if (literal==null || literal.jdbc!=JDBCType.VARCHAR || literal.nullability!=TypedValue.Nullability.NOT_NULL)
            return null;
        if (guarded) return guardedText(value->value.affixedCapacity(literal,prefix,plus,false));
        return prefix?literal.concatenatedCapacity(this,plus):concatenatedCapacity(literal,plus);
    }

    public BindContract substringCapacity(long start,Long end,boolean guarded) {
        return guarded?guardedText(value->value.substringCapacity(start,end)):substringCapacity(start,end);
    }

    public BindContract repeatedCapacity(long count,boolean guarded) {
        return guarded?guardedText(value->value.repeatedCapacity(count)):repeatedCapacity(count);
    }

    private BindContract guardedText(java.util.function.UnaryOperator<BindContract> transform) {
        if (!characterInput() || nullability==TypedValue.Nullability.UNKNOWN || transform==null) return null;
        if (nullability==TypedValue.Nullability.NULL_ONLY) return this;
        if (!allowsNull()) return transform.apply(this);
        BindContract plain=guardedReference(false);
        BindContract result=plain==null?null:transform.apply(plain);
        return result==null?null:result.combinedCapacity(sqlNull(jdbc));
    }

    /** UTF-16 indices can be normalized without payloads when every scalar has
     * the same Java width. Mixed-width boundaries require the original text. */
    public BindContract substringCapacity(long start,Long end) {
        BindContract a=characterCapacity();
        if (a==null || a.allowsNull() || start<0 || end!=null && end<start) return null;
        if (start==0 && end==null) return texts.isEmpty()?a:dtoCharacterCapacity();
        if (end!=null && end==0) return textHandler(varchar("").characterCapacity());
        if (a.widths==0) return null;
        if (!texts.isEmpty()) {
            // Evaluate the slice before erasing positional information. Equal
            // widths do not imply equal trim bounds or equal UTF-8 byte counts.
            List<String> slices=new ArrayList<>(texts.size());
            for (String text:texts) {
                long stop=end==null?text.length():end;
                if (!io.utililabs.jsm.source.Span.scalarRange(text,start,stop)) return null;
                slices.add(text.substring((int)start,(int)stop));
            }
            return new BindContract(jdbc,null,null,TypedValue.Nullability.NOT_NULL,slices).dtoCharacterCapacity();
        }
        if ((a.widths&8)!=0 && a.widths!=8) return null;
        int units=a.widths==8?2:1;
        if (start%units!=0 || start/units>a.minCharacters ||
                end!=null && (end%units!=0 || end/units>a.minCharacters)) return null;
        int skip=(int)(start/units);
        int low=(end==null?a.minCharacters:(int)(end/units))-skip;
        int high=(end==null?a.maxCharacters:(int)(end/units))-skip;
        if (high==0) return textHandler(varchar("").characterCapacity());
        if (skip==0 && (end==null || end/units==a.maxCharacters)) return a;
        int minWidth=Integer.numberOfTrailingZeros(a.widths)+1,maxWidth=Integer.SIZE-Integer.numberOfLeadingZeros(a.widths);
        int removedMin=a.minCharacters-low,removedMax=a.maxCharacters-high;
        int least=Math.max(low*minWidth,a.minBytes-removedMax*maxWidth);
        int most=Math.min(high*maxWidth,a.maxBytes-removedMin*minWidth);
        boolean unpadded=minWidth>1 || a.noTrailingSpace && (end==null || end/units==a.maxCharacters);
        Map<TextTrim.Side,TextBounds> measures=minWidth>1?
                allSides(TextBounds.of(TextValue.lengths(low,high),TextValue.lengths(least,most))):Collections.emptyMap();
        return capacity(TypedValue.Nullability.NOT_NULL,high,most,low==0,low,least,a.printableAscii,a.asciiOnly,
                unpadded,null,measures,a.widths);
    }

    public BindContract repeatedCapacity(long copies) {
        BindContract a=dtoCharacterCapacity();
        if (a==null || a.allowsNull() || copies<0 || copies>TextValue.MAX_UNITS ||
                copies*a.maxCharacters>TextValue.MAX_UNITS) return null;
        if (copies==0) return textHandler(varchar("").characterCapacity());
        if (copies==1) return a;
        int count=(int)copies;
        Map<TextTrim.Side,TextBounds> measures=a.textSizes().repeatedTrim(a.spaceTrim,count);
        BindContract trimmed=null;
        if (a.afterTrim!=null) {
            BindContract once=a.afterTrim;
            // Java trim removes only the two outer runs. Every interior
            // boundary retains its whitespace, including tabs and line breaks.
            if (once.maxCharacters==0) trimmed=once;
            else {
                int interior=count-1;
                boolean empty=once.mayBeEmpty;
                int minChars=empty?0:once.minCharacters+interior*a.minCharacters;
                int maxChars=once.maxCharacters+interior*a.maxCharacters;
                int minSize=empty?0:once.minBytes+interior*a.minBytes;
                int maxSize=once.maxBytes+interior*a.maxBytes;
                TextBounds bounds=TextBounds.of(TextValue.lengths(minChars,maxChars),TextValue.lengths(minSize,maxSize));
                trimmed=trimResult(TypedValue.Nullability.NOT_NULL,bounds,a.printableAscii,a.asciiOnly,a.widths);
            }
        }
        return capacity(TypedValue.Nullability.NOT_NULL,a.maxCharacters*count,a.maxBytes*count,a.mayBeEmpty,
                a.minCharacters*count,a.minBytes*count,a.printableAscii,a.asciiOnly,a.noTrailingSpace,trimmed,
                measures,a.widths);
    }

    private static Map<TextTrim.Side,TextBounds> allSides(TextBounds trimmed) {
        Map<TextTrim.Side,TextBounds> result=new EnumMap<>(TextTrim.Side.class);
        for (TextTrim.Side side:TextTrim.Side.values()) result.put(side,trimmed);
        return Collections.unmodifiableMap(result);
    }

    public BindContract trimmedCapacity() { return trimmedCapacity(false); }

    public BindContract trimmedCapacity(boolean nullGuard) {
        BindContract a=dtoCharacterCapacity();
        if (a==null || !nullGuard && a.allowsNull()) return null;
        if (a.nullability==TypedValue.Nullability.NULL_ONLY) return a;
        if (a.afterTrim!=null) return a.afterTrim;
        if ((a.printableAscii || a.widths!=0 && (a.widths&1)==0) && !a.spaceTrim.isEmpty())
            return trimResult(a.nullability,a.spaceTrim.get(TextTrim.Side.BOTH),a.printableAscii,a.asciiOnly,a.widths);
        // Java trim also removes tabs and controls through U+0020.
        int minimum=a.printableAscii && a.noTrailingSpace && a.minCharacters>0?1:0;
        return capacity(a.nullability,a.maxCharacters,a.maxBytes,minimum==0,minimum,minimum,
                a.printableAscii,a.asciiOnly,true,null,Collections.emptyMap(),a.widths);
    }

    private BindContract javaTextCapacity(boolean plus) {
        BindContract text=dtoCharacterCapacity();
        if (text==null || !text.allowsNull()) return text;
        if (!plus) return null;
        BindContract literal=textHandler(varchar("null").characterCapacity());
        return text.nullability==TypedValue.Nullability.NULL_ONLY?literal:text.combinedCapacity(literal);
    }

    private BindContract joinText(BindContract other) {
        if (maxCharacters>0 || other.maxCharacters>0 || afterTrim!=null || other.afterTrim!=null)
            return combinedCapacity(other);
        if (nullability==TypedValue.Nullability.UNKNOWN || other.nullability==TypedValue.Nullability.UNKNOWN) return null;
        Set<String> possible=new TreeSet<>(texts);
        possible.addAll(other.texts);
        // Exact alternatives are required by runtime masks and decoders. A large batch
        // can still prove storage bounds without choosing or discarding individual rows.
        if (possible.size()>32) return combinedCapacity(other);
        TypedValue.Nullability nullable=nullability==other.nullability?nullability:TypedValue.Nullability.NULLABLE;
        return new BindContract(jdbc,null,null,nullable,Collections.unmodifiableList(new ArrayList<>(possible)));
    }

    /** Join execution sites only if the JDBC setter and fractional scale are stable. */
    public BindContract union(BindContract other) {
        if (other==null || jdbc==null || other.jdbc!=jdbc) return null;
        if (equals(other)) return this;
        if (jdbc==JDBCType.VARBINARY) return unionBytes(other);
        if (characterInput()) return joinText(other);
        if (jdbc==JDBCType.DATE || jdbc==JDBCType.TIME || jdbc==JDBCType.TIMESTAMP) return unionCivil(other);
        SqlType joined=domain;
        if (domain==null || other.domain==null) {
            if (nullability==TypedValue.Nullability.NULL_ONLY) joined=other.domain;
            else if (other.nullability!=TypedValue.Nullability.NULL_ONLY) return null;
        } else if (!domain.sameDomain(other.domain)) {
            if (!fixedPoint(jdbc) || !Objects.equals(domain.scale,other.domain.scale)) return null;
            joined=SqlType.decimal("DECIMAL",Math.max(domain.precision,other.domain.precision),domain.scale);
        }
        NumericRange bounds=nullability==TypedValue.Nullability.NULL_ONLY?other.range:
                other.nullability==TypedValue.Nullability.NULL_ONLY?range:
                range==null || other.range==null?null:range.unionRows(other.range,joined);
        TypedValue.Nullability nullable=nullability==other.nullability?nullability:
                nullability==TypedValue.Nullability.UNKNOWN || other.nullability==TypedValue.Nullability.UNKNOWN?
                        TypedValue.Nullability.UNKNOWN:TypedValue.Nullability.NULLABLE;
        return new BindContract(jdbc,joined,bounds,nullable);
    }

    boolean onlyEmptyText() {
        return jdbc==JDBCType.VARCHAR && mayBeEmpty && maxCharacters==0 &&
                texts.size()==1 && texts.get(0).isEmpty();
    }

    NumericRange lengthRange(boolean bytes) {
        if (maxCharacters<=0) return onlyEmptyText()?TextValue.lengths(0,0):null;
        // With at most one scalar, the UTF-8 width mask describes the
        // entire payload. Empty text contributes zero, SQL NULL has no width.
        if (bytes && maxCharacters==1 && widths!=0 && minBytes<maxBytes) {
            NumericRange possible=minCharacters==0?TextValue.lengths(0,0):null;
            for (int width=1;width<=4;width++)
                if ((widths & (1<<(width-1)))!=0 && width>=minBytes && width<=maxBytes)
                    possible=TextBounds.alternatives(possible,TextValue.lengths(width,width));
            if (possible!=null && possible.min.intValueExact()==minBytes && possible.max.intValueExact()==maxBytes)
                return possible;
        }
        return new NumericRange(BigDecimal.valueOf(bytes?minBytes:minCharacters),
                BigDecimal.valueOf(bytes?maxBytes:maxCharacters),0);
    }

    SqlType characterBound(DialectProfile.TextWidth width) {
        if (jdbc!=JDBCType.VARCHAR || maxCharacters<=0 || nullability==TypedValue.Nullability.UNKNOWN ||
                width==DialectProfile.TextWidth.UNCONFIRMED && (!asciiOnly || maxCharacters!=maxBytes)) return null;
        return SqlType.character(width==DialectProfile.TextWidth.UTF8_BYTES?maxBytes:maxCharacters,false,width);
    }

    boolean fitsIntegerInput(SqlType type) {
        if (type==null || type.integer==null || jdbc==null || type.integer.jdbcType()!=jdbc) return false;
        if (nullability==TypedValue.Nullability.NULL_ONLY) return true;
        // MEDIUMINT and INT share JDBC INTEGER. A JDBC type alone also
        // cannot establish whether a negative value fits an unsigned input.
        return range!=null && range.fits(type);
    }

    boolean fitsCharacterInput(SqlType type) {
        if (jdbc!=JDBCType.VARCHAR || mayBeEmpty || !type.verifiedVarchar()) return false;
        if (nullability==TypedValue.Nullability.NULL_ONLY) return true;
        if (maxCharacters>0)
            return (type.textWidth==DialectProfile.TextWidth.UTF8_BYTES?maxBytes:maxCharacters)<=type.length;
        if (nullability==TypedValue.Nullability.UNKNOWN || texts.isEmpty()) return false;
        for (String text:texts)
            if (text.isEmpty() || TextValue.units(text,type.textWidth==DialectProfile.TextWidth.UTF8_BYTES)>type.length)
                return false;
        return true;
    }

    boolean nullDecimal() {
        return nullability==TypedValue.Nullability.NULL_ONLY && fixedPoint(jdbc);
    }

    // The two parses share only immutable caller evidence. Both lexer
    // passes still resolve physical marker positions and occurrences.
    private static final class Slots extends AbstractList<BindContract> implements RandomAccess {
        private static final Slots EMPTY=new Slots(Collections.emptyList());
        private final List<BindContract> values;
        Slots(List<BindContract> values) { this.values=values; }
        @Override public BindContract get(int index) { return values.get(index); }
        @Override public int size() { return values.size(); }
    }

    static List<BindContract> snapshot(List<?> inputs) {
        return snapshot(inputs,SqlLexer.TOKEN_LIMIT);
    }

    static List<BindContract> snapshot(List<?> inputs,int limit) {
        if (inputs instanceof Slots) return inputs.size()<=limit?(Slots)inputs:null;
        List<BindContract> values=copySlots(inputs,BindContract.class,limit,java.util.function.Function.identity());
        return values==null?null:values.isEmpty()?Slots.EMPTY:new Slots(values);
    }

    static List<BindContract> types(List<JDBCType> types) {
        List<BindContract> values=copySlots(types,JDBCType.class,SqlLexer.TOKEN_LIMIT,BindContract::typed);
        return values==null?null:values.isEmpty()?Slots.EMPTY:new Slots(values);
    }

    static List<BindContract> statementSlots(String sql,List<?> source,boolean jdbcTypes) throws SqlProblem {
        if (sql==null) throw new SqlProblem("SQL_INPUT_REQUIRED",0);
        if (!jdbcTypes && source instanceof Slots) {
            if (source.size()>sql.length()) throw new SqlProblem("BIND_COUNT_CONFLICT",sql.length());
            return (Slots)source;
        }
        List<BindContract> values=jdbcTypes?
                copySlots(source,JDBCType.class,SqlLexer.TOKEN_LIMIT,BindContract::typed,sql.length()):
                copySlots(source,BindContract.class,SqlLexer.TOKEN_LIMIT,java.util.function.Function.identity(),sql.length());
        return values==null?null:values.isEmpty()?Slots.EMPTY:new Slots(values);
    }

    // The expected count belongs to the same snapshot as the values. Bound
    // allocation before touching an iterator supplied by an API caller.
    static <T,R> List<R> copySlots(List<?> source,Class<T> type,int limit,
                                   java.util.function.Function<T,R> convert) {
        try { return copySlots(source,type,limit,convert,Integer.MAX_VALUE); }
        catch (SqlProblem excessive) { return null; }
    }

    private static <T,R> List<R> copySlots(List<?> source,Class<T> type,int limit,
                                            java.util.function.Function<T,R> convert,int sqlLength) throws SqlProblem {
        String issue="BIND_TYPE_AND_NULLABILITY_REQUIRED";
        String excess=sqlLength<=limit?"BIND_COUNT_CONFLICT":issue;
        List<R> values=new ArrayList<>();
        try {
            InputSnapshot.visit(source,Math.min(limit,sqlLength),issue,excess,item->{
                if (item!=null && !type.isInstance(item)) throw new InputSnapshot.InvalidInput(issue);
                if (item instanceof BindContract) {
                    BindContract value=(BindContract)item;
                    // Detached evidence has lost its data even for typed SQL NULL.
                    if (value.texts==null || value.nullability==null) throw new InputSnapshot.InvalidInput(issue);
                }
                values.add(convert.apply(type.cast(item)));
            });
        } catch (InputSnapshot.InvalidInput invalid) {
            if ("BIND_COUNT_CONFLICT".equals(invalid.getMessage())) throw new SqlProblem("BIND_COUNT_CONFLICT",sqlLength);
            return null;
        }
        return values.isEmpty()?Collections.emptyList():Collections.unmodifiableList(values);
    }

    enum Difference {
        NONE, MISSING, JDBC_TYPE, NULLABILITY, SQL_DOMAIN, NUMERIC_RANGE, TIME_PRECISION, DATE_RANGE, TIME_RANGE,
        TEXT_VALUES, EMPTY_TEXT, TEXT_WIDTH, TEXT_PADDING, TEXT_ALPHABET, TRIM_DOMAIN, BINARY_WIDTH
    }

    Difference difference(BindContract other) {
        if (other==null) return Difference.MISSING;
        if (this==other) return Difference.NONE;
        if (jdbc!=other.jdbc) return Difference.JDBC_TYPE;
        if (nullability!=other.nullability) return Difference.NULLABILITY;
        if (fractionDigits!=other.fractionDigits) return Difference.TIME_PRECISION;
        if (domain==null?other.domain!=null:!domain.sameDomain(other.domain)) return Difference.SQL_DOMAIN;
        if (!Objects.equals(range,other.range)) return Difference.NUMERIC_RANGE;
        if (!Objects.equals(dates,other.dates)) return Difference.DATE_RANGE;
        if (!Objects.equals(firstTime,other.firstTime) || !Objects.equals(lastTime,other.lastTime)) return Difference.TIME_RANGE;
        if (jdbc==JDBCType.VARBINARY && (minBytes!=other.minBytes || maxBytes!=other.maxBytes))
            return Difference.BINARY_WIDTH;
        if (mayBeEmpty!=other.mayBeEmpty) return Difference.EMPTY_TEXT;
        if (minCharacters!=other.minCharacters || minBytes!=other.minBytes || widths!=other.widths ||
                maxCharacters!=other.maxCharacters || maxBytes!=other.maxBytes) return Difference.TEXT_WIDTH;
        if (noTrailingSpace!=other.noTrailingSpace) return Difference.TEXT_PADDING;
        if (printableAscii!=other.printableAscii || asciiOnly!=other.asciiOnly) return Difference.TEXT_ALPHABET;
        if (!texts.equals(other.texts)) return Difference.TEXT_VALUES;
        if (!spaceTrim.equals(other.spaceTrim) || !Objects.equals(afterTrim,other.afterTrim)) return Difference.TRIM_DOMAIN;
        return Difference.NONE;
    }

    @Override public boolean equals(Object value) {
        return value instanceof BindContract && difference((BindContract)value)==Difference.NONE;
    }
    @Override public int hashCode() { return Objects.hash(jdbc,nullability,range,texts,minCharacters,maxCharacters,minBytes,maxBytes,mayBeEmpty,printableAscii,asciiOnly,noTrailingSpace,dates,fractionDigits,firstTime,lastTime,afterTrim,spaceTrim,widths); }
}
