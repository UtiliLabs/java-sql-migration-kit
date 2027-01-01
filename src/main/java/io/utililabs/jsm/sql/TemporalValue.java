package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoField;
import java.time.temporal.TemporalAccessor;
import java.util.Objects;
import java.util.regex.Pattern;
import net.sf.jsqlparser.expression.CastExpression;
import net.sf.jsqlparser.expression.DateTimeLiteralExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.NullValue;
import net.sf.jsqlparser.expression.StringValue;

/** A calendar date, clock time, or timestamp with independent literal and result precision. */
final class TemporalValue implements KnownTemporal {
    private static final String DAY="[0-9]{4}-[0-9]{2}-[0-9]{2}";
    private static final String CLOCK="[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?";
    private enum Kind {
        DATE(DAY), TIME(CLOCK), TIMESTAMP(DAY+"[ T]"+CLOCK);
        final Pattern spelling;
        Kind(String grammar) { spelling=Pattern.compile("'"+grammar+"'"); }
    }
    private static final Pattern BASIC_DAY=Pattern.compile("'[0-9]{8}'");
    final Span input,literal;
    private final SqlType type;
    final TemporalAccessor value;
    private final Kind kind;
    private final int digits;

    /** A precision change is observable even when the nested expression returns only NULL. */
    static final class Bound implements TypedValue {
        private final int ordinal;
        private final BindContract contract;
        private final SqlType output;

        Bound(int ordinal,BindContract contract,SqlType output,int at) throws SqlProblem {
            if (contract==null || output==null || !contract.civilEvidence() ||
                    !contract.jdbc.name().equals(output.family.name()) ||
                    output.zone!=SqlType.Zone.NONE || output.fractionDigits==null ||
                    output.family!=SqlType.Family.DATE && output.family!=SqlType.Family.TIME && output.family!=SqlType.Family.TIMESTAMP)
                throw new SqlProblem("BIND_CIVIL_RANGE_REQUIRED",at);
            if (contract.fractionDigits>output.fractionDigits) throw new SqlProblem("TIMESTAMP_PRECISION_LOSS",at);
            this.ordinal=ordinal;
            this.contract=contract;
            this.output=output;
        }

        @Override public SqlType type() { return output; }
        @Override public Nullability nullability() { return contract.nullability; }
        @Override public MetadataInput.CivilRange civilRange() { return contract.dates; }
        int inputPrecision() { return contract.fractionDigits; }
        @Override public LocalTime timeBound(boolean upper) { return upper?contract.lastTime:contract.firstTime; }
        @Override public boolean safeToRepeat() { return true; }
        @Override public boolean sameValue(TypedValue other) {
            if (!(other instanceof Bound)) return false;
            Bound value=(Bound)other;
            return ordinal==value.ordinal && contract.equals(value.contract) && output.sameTemporalDomain(value.output);
        }
    }

    static final class Cast implements TypedValue {
        final TypedValue input;
        private final SqlType output;
        Cast(TypedValue input,SqlType output,int at) throws SqlProblem {
            if (output==null || input.type()==null || !input.type().temporal() || output.family!=input.type().family ||
                    !input.provenCivilInput())
                throw new SqlProblem("COLUMN_CIVIL_DOMAIN_REQUIRED",at);
            if (!output.admitsCivilCast(input.type())) throw new SqlProblem("TIMESTAMP_PRECISION_LOSS",at);
            this.input=input; this.output=output;
        }
        @Override public SqlType type() { return output; }
        @Override public Nullability nullability() { return input.nullability(); }
        @Override public MetadataInput.CivilRange civilRange() { return input.civilRange(); }
        @Override public LocalTime timeBound(boolean upper) { return input.timeBound(upper); }
        @Override public boolean safeToRepeat() { return input.safeToRepeat(); }
        @Override public boolean sameValue(TypedValue other) {
            return other instanceof Cast && output.sameTemporalDomain(other.type()) && TypedValue.sameResult(input,((Cast)other).input);
        }
    }

    private TemporalValue(Span input,Span literal,SqlType type,Kind kind,TemporalAccessor value,int digits) {
        this.input=input; this.literal=literal; this.type=type; this.kind=kind; this.value=value; this.digits=digits;
    }

    @Override public SqlType type() { return type; }
    @Override public TemporalAccessor temporal() { return value; }
    @Override public Nullability nullability() { return value==null?Nullability.NULL_ONLY:Nullability.NOT_NULL; }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof TemporalValue)) return false;
        TemporalValue time=(TemporalValue)other;
        return kind==time.kind && digits==time.digits && type.sameTemporalDomain(time.type) && Objects.equals(value,time.value);
    }

    /** Non-null time-of-day values. Never infer this from a duration-capable SQL type alone. */
    static final class TimeBounds {
        final LocalTime first,last;
        private TimeBounds(LocalTime first,LocalTime last) { this.first=first; this.last=last; }
        static TimeBounds closed(LocalTime first,LocalTime last) {
            return first==null || last==null || last.isBefore(first)?null:new TimeBounds(first,last);
        }
        boolean contains(TypedValue input) {
            TimeBounds bounds=of(input);
            return bounds!=null && !bounds.first.isBefore(first) && !bounds.last.isAfter(last);
        }
        static TimeBounds of(TypedValue value) {
            if (value==null || value.type()==null || value.type().family!=SqlType.Family.TIME ||
                    value.nullability()==Nullability.NULL_ONLY) return null;
            return closed(value.timeBound(false),value.timeBound(true));
        }
        static TimeBounds combine(TimeBounds a,TimeBounds b,QueryContract.SetKind op) {
            if (op.difference()) return a;
            if (a==null || b==null) return op.intersection()?(a==null?b:a):null;
            boolean intersect=op.intersection();
            LocalTime first=(intersect?a.first.isAfter(b.first):a.first.isBefore(b.first))?a.first:b.first;
            LocalTime last=(intersect?a.last.isBefore(b.last):a.last.isAfter(b.last))?a.last:b.last;
            return last.isBefore(first)?null:new TimeBounds(first,last);
        }
        LocalTime bound(boolean upper) { return upper?last:first; }
        static boolean fits(TypedValue value,SqlType type) {
            TimeBounds bounds=of(value);
            // Aligned endpoints do not prove an entire finer-grained interval fits.
            return bounds!=null && bounds.fits(type) && fitsFraction(value,type.fractionDigits);
        }
        boolean fits(SqlType type) {
            if (type==null || type.family!=SqlType.Family.TIME || !type.knownFraction()) return false;
            long step=stepNanos(type.fractionDigits);
            return first.getNano()%step==0 && last.getNano()%step==0;
        }
        static long stepNanos(int digits) {
            long step=1;
            for (int i=digits;i<9;i++) step*=10;
            return step;
        }
        // Work in the declared quantum. LocalTime.plusNanos wraps at
        // midnight, which would turn an empty restriction into a full day.
        TimeBounds constrained(Condition.Op op,TimeBounds peer,SqlType type) {
            if (peer==null || !fits(type)) return null;
            long low=first.toNanoOfDay(),high=last.toNanoOfDay();
            long a=peer.first.toNanoOfDay(),b=peer.last.toNanoOfDay();
            long step=stepNanos(type.fractionDigits);
            // Project the comparison boundary, never the stored timestamp.
            // A finer peer can sit strictly between two representable ticks.
            long ceilA=((a+step-1)/step)*step, floorB=(b/step)*step;
            switch (op) {
                case EQ: case IN: case IN_QUERY:
                    low=Math.max(low,ceilA); high=Math.min(high,floorB); break;
                case GE: low=Math.max(low,ceilA); break;
                case GT: low=Math.max(low,(a/step+1)*step); break;
                case LE: high=Math.min(high,floorB); break;
                case LT: high=Math.min(high,((b+step-1)/step-1)*step); break;
                case NE:
                    if (a==b && low==a) low+=step;
                    if (a==b && high==b) high-=step;
                    break;
                default: return null;
            }
            return low>high?null:closed(LocalTime.ofNanoOfDay(low),LocalTime.ofNanoOfDay(high));
        }

        TimeBounds excluding(java.util.Set<Long> points,SqlType type) {
            if (!fits(type)) return null;
            long low=first.toNanoOfDay(),high=last.toNanoOfDay(),step=stepNanos(type.fractionDigits);
            while (low<=high && points.contains(low)) low+=step;
            while (low<=high && points.contains(high)) high-=step;
            return low>high?null:closed(LocalTime.ofNanoOfDay(low),LocalTime.ofNanoOfDay(high));
        }

        long cardinality(SqlType type) {
            if (!fits(type)) return RowBounds.UNKNOWN;
            int digits=type.fractionDigits;
            return (last.toNanoOfDay()-first.toNanoOfDay())/stepNanos(digits)+1;
        }
        @Override public boolean equals(Object other) {
            return other instanceof TimeBounds && first.equals(((TimeBounds)other).first) && last.equals(((TimeBounds)other).last);
        }
        @Override public int hashCode() { return Objects.hash(first,last); }
    }

    // Require all temporal arms, including unreachable ones, to fit the
    // outer declaration. Bare NULL has no precision of its own.
    static int commonFraction(Iterable<? extends TypedValue> values,SqlType output,int at,String issue) throws SqlProblem {
        if (values==null || output==null || output.fractionDigits==null || output.fractionDigits<0 || output.fractionDigits>9)
            throw new SqlProblem(issue,at);
        int digits=output.fractionDigits;
        for (TypedValue value:values) {
            if (value==null) throw new SqlProblem(issue,at);
            if (Scalar.bareNull(value)) continue;
            SqlType branch=value.type();
            if (!output.admitsCivilCast(branch) || branch.fractionDigits<0)
                throw new SqlProblem(issue,at);
            digits=Math.min(digits,branch.fractionDigits);
        }
        return digits;
    }

    static boolean civilOperation(TypedValue input,SqlType output,int retainedDigits) {
        SqlType source=input==null?null:input.type();
        if (source==null || output==null || source.family!=SqlType.Family.TIMESTAMP ||
                output.family!=source.family || source.zone!=SqlType.Zone.NONE || output.zone!=SqlType.Zone.NONE ||
                !source.knownFraction() || !output.knownFraction() || retainedDigits<0 || retainedDigits>9 ||
                source.nativeName.equals("DATE") || output.nativeName.equals("DATE")) return false;
        // A floor removes fractional digits before the outer cast. A shift
        // preserves them and must also validate its own interval grid.
        return output.fractionDigits>=retainedDigits || fitsFraction(input,output.fractionDigits);
    }

    // Declared precision, a verified floor or an exact point can prove
    // alignment. A date range by itself provides no subsecond evidence.
    static boolean fitsFraction(TypedValue input,int digits) {
        if (digits<0 || digits>9 || input==null || input.type()==null || !input.type().knownFraction())
            return false;
        if (input.nullability()==Nullability.NULL_ONLY || input.type().fractionDigits<=digits) return true;
        TemporalTruncation floor=TemporalTruncation.underlying(input);
        if (floor!=null && floor.retainedDigits()<=digits) return true;
        LocalTime point=input.timeBound(false);
        return point!=null && point.equals(input.timeBound(true)) && point.getNano()%TimeBounds.stepNanos(digits)==0;
    }

    static LocalTime timeBound(Iterable<? extends TypedValue> branches,boolean upper) {
        LocalTime bound=null;
        if (branches==null) return null;
        for (TypedValue branch:branches) {
            if (branch==null) return null;
            if (branch.nullability()==Nullability.NULL_ONLY) continue;
            LocalTime time=branch.timeBound(upper);
            if (time==null) return null;
            if (bound==null || (upper?time.isAfter(bound):time.isBefore(bound))) bound=time;
        }
        return bound;
    }

    static int literalScale(String raw) {
        int dot=raw.indexOf('.');
        return dot<0?0:raw.length()-dot-2;
    }

    static boolean civilLiteral(String raw,Dialect dialect) {
        return raw!=null && Kind.TIMESTAMP.spelling.matcher(raw).matches() &&
                raw.charAt(11)==(dialect==Dialect.SQLSERVER?'T':' ');
    }

    static LocalDateTime parseCivil(String quoted) {
        return LocalDateTime.parse(quoted.substring(1,quoted.length()-1).replace(' ','T'));
    }

    static TemporalValue read(CastExpression expression,ExpressionReader reader) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        Dialect db=cursor.syntax.dialect;
        SqlType result=SqlType.declared(expression.getColDataType(),db);
        Kind kind=kind(result);
        if (!targetType(result,db,cursor.position()).equals(result.nativeName) || result.zone!=SqlType.Zone.NONE ||
                result.fractionDigits==null) throw cursor.problem("TIMESTAMP_RETURN_TYPE_REQUIRED");
        if (kind==Kind.DATE && expression.getColDataType().getArgumentsStringList()!=null &&
                !expression.getColDataType().getArgumentsStringList().isEmpty())
            throw cursor.problem("DATE_TYPE_CONTRACT_REQUIRED");
        cursor.openCast(expression);
        int start=cursor.position();
        Expression input=expression.getLeftExpression();
        if (input instanceof NullValue) {
            Span literal=cursor.expect("NULL").span;
            return complete(reader,result,new TemporalValue(literal,literal,result,kind,null,0));
        }
        String parsed;
        if (typedInput(db)) {
            if (!(input instanceof DateTimeLiteralExpression) ||
                    ((DateTimeLiteralExpression)input).getType()!=DateTimeLiteralExpression.DateTime.valueOf(kind.name()))
                throw cursor.problem("TEMPORAL_LITERAL_REQUIRED");
            cursor.expect(kind.name());
            parsed=((DateTimeLiteralExpression)input).getValue();
        } else {
            if (!(input instanceof StringValue)) throw cursor.problem("TEMPORAL_LITERAL_REQUIRED");
            parsed="'"+LiteralQuotes.parsed((StringValue)input,cursor.position())+"'";
        }
        Token literal=cursor.take();
        String raw=literal.span.in(cursor.syntax.sql);
        if (literal.kind!=Token.Kind.STRING || !raw.equals(parsed))
            throw new SqlProblem("TEMPORAL_LITERAL_REQUIRED",literal.span.start);
        return complete(reader,result,parseLiteral(result,db,kind,raw,start,literal.span));
    }

    static TemporalValue storedLiteral(SqlType result,Dialect db,String atom,String approved) throws SqlProblem {
        Kind kind=kind(result);
        String prefix=typedInput(db)?kind.name()+" ":"";
        String raw="'"+approved+"'";
        if (result.zone!=SqlType.Zone.NONE || result.fractionDigits==null ||
                !targetType(result,db,0).equals(result.nativeName) ||
                !atom.regionMatches(true,0,prefix,0,prefix.length()) || !atom.substring(prefix.length()).equals(raw))
            throw new SqlProblem("TEMPORAL_LITERAL_REQUIRED",0);
        return parseLiteral(result,db,kind,raw,0,new Span(prefix.length(),atom.length()));
    }

    private static TemporalValue parseLiteral(SqlType result,Dialect db,Kind kind,String raw,int start,Span literal)
            throws SqlProblem {
        boolean basic=kind==Kind.DATE && db==Dialect.SQLSERVER;
        Pattern spelling=basic?BASIC_DAY:kind.spelling;
        if (kind==Kind.TIMESTAMP?!civilLiteral(raw,db):!spelling.matcher(raw).matches())
            throw new SqlProblem("TEMPORAL_LITERAL_REQUIRED",literal.start);
        int digits=literalScale(raw);
        if (digits>result.fractionDigits) throw new SqlProblem("TIMESTAMP_PRECISION_LOSS",literal.start);
        TemporalAccessor value;
        try {
            String data=raw.substring(1,raw.length()-1);
            switch (kind) {
                case DATE: value=LocalDate.parse(data,basic?DateTimeFormatter.BASIC_ISO_DATE:DateTimeFormatter.ISO_LOCAL_DATE); break;
                case TIME: value=LocalTime.parse(data); break;
                default: value=parseCivil(raw);
            }
        } catch (DateTimeException invalid) { throw new SqlProblem("TEMPORAL_LITERAL_INVALID",literal.start); }
        if (kind!=Kind.TIME) {
            int year=value.get(ChronoField.YEAR);
            if (year<1583 || year>9998) throw new SqlProblem("TEMPORAL_CALENDAR_REQUIRED",literal.start);
        }
        return new TemporalValue(new Span(start,literal.end),literal,result,kind,value,digits);
    }

    private static TemporalValue complete(ExpressionReader reader,SqlType result,TemporalValue time) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        cursor.castAs();
        Span type=cursor.expect(result.nativeName).span;
        consumePrecision(cursor,result);
        reader.casts.put(type,result);
        if (time.value!=null) reader.temporals.put(time.input,time);
        return time;
    }

    static void consumePrecision(SqlCursor cursor,SqlType result) throws SqlProblem {
        if (kind(result)!=Kind.DATE && !result.implicitFraction) {
            cursor.expect("("); cursor.modifier(result.fractionDigits); cursor.expect(")");
        }
        cursor.closeCast();
    }

    private static Kind kind(SqlType type) {
        if (type.nativeName.equals("DATE")) return Kind.DATE;
        return type.family==SqlType.Family.TIME?Kind.TIME:Kind.TIMESTAMP;
    }

    static String targetType(SqlType type,Dialect target,int at) throws SqlProblem {
        Kind kind=kind(type);
        if (kind==Kind.DATE) {
            SqlType.Family expected=target==Dialect.ORACLE || target==Dialect.TIBERO?SqlType.Family.TIMESTAMP:SqlType.Family.DATE;
            if (type.family!=expected) throw new SqlProblem("DATE_TYPE_CONTRACT_REQUIRED",at);
            return "DATE";
        }
        if (kind==Kind.TIME && target==Dialect.ORACLE) throw new SqlProblem("TIME_TYPE_CONTRACT_REQUIRED",at);
        if (type.fractionDigits!=null && type.fractionDigits>target.civilTimestampPrecision())
            throw new SqlProblem("TIMESTAMP_PRECISION_LOSS",at);
        return kind==Kind.TIME?"TIME":target.civilTimestampCast();
    }

    String lowerInput(SqlSyntax source,Dialect target) throws SqlProblem {
        boolean typedFrom=typedInput(source.dialect),typedTo=typedInput(target);
        String original=input.in(source.sql);
        boolean sqlServerChange=(source.dialect==Dialect.SQLSERVER)!=(target==Dialect.SQLSERVER);
        if (typedFrom==typedTo && (kind==Kind.TIME || !sqlServerChange)) return original;
        if (typedFrom && !Token.sameWord(source.sql.substring(input.start,literal.start),kind.name()+" "))
            throw new SqlProblem("TIMESTAMP_LITERAL_TRIVIA_REQUIRED",input.start);
        String raw=literal.in(source.sql);
        if (kind==Kind.DATE) raw="'"+((LocalDate)value).format(
                target==Dialect.SQLSERVER?DateTimeFormatter.BASIC_ISO_DATE:DateTimeFormatter.ISO_LOCAL_DATE)+"'";
        if (kind==Kind.TIMESTAMP) raw=raw.substring(0,11)+(target==Dialect.SQLSERVER?'T':' ')+raw.substring(12);
        if (!typedTo) return raw;
        return kind.name()+" "+raw;
    }

    String literalKind() { return kind.name(); }

    private static boolean typedInput(Dialect dialect) {
        return dialect==Dialect.POSTGRESQL || dialect==Dialect.ORACLE || dialect==Dialect.TIBERO;
    }
}
