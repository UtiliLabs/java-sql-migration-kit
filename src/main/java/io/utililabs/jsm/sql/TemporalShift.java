package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.YearMonth;
import java.util.*;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.arithmetic.Addition;
import net.sf.jsqlparser.expression.operators.arithmetic.Multiplication;
import net.sf.jsqlparser.expression.operators.arithmetic.Subtraction;
import net.sf.jsqlparser.schema.Column;

/** Civil timestamp arithmetic with an exact, bounded integer interval. */
class TemporalShift implements TypedValue {
    private static final class Exact extends TemporalShift implements KnownTemporal {
        Exact(CalendarField.Part unit,int amount,TypedValue input,SqlType domain,Span function,Span unitSpan,Span prefix,
              Span suffix,Span intervalLiteral,Dialect from) throws SqlProblem {
            super(unit,amount,null,1,input,domain,function,unitSpan,prefix,suffix,intervalLiteral,from);
        }
        @Override public LocalDateTime temporal() { return super.value; }
    }
    private final CalendarField.Part unit;
    // Literal and bound steps share the same normalized nine-digit envelope.
    private static final int MAX_INTERVAL=999_999_999;
    private final int amount,stepFactor,maximum;
    final TypedValue input,step;
    private final MetadataInput.CivilRange bounds;
    private final SqlType domain;
    private final LocalDateTime start,value;
    private final TemporalValue.TimeBounds clock;
    final Span function,unitSpan,prefix,suffix;
    final Span intervalLiteral;
    Span literalAmount;
    Span scaleSuffix;
    private String nativeUnit;

    private TemporalShift(CalendarField.Part unit,int amount,TypedValue step,int stepFactor,TypedValue input,SqlType domain,Span function,Span unitSpan,Span prefix,
                          Span suffix,Span intervalLiteral,Dialect from) throws SqlProblem {
        // DATEADD may round to the operand precision before the outer cast.
        // A wider result type cannot recover a lost fraction.
        int grid=Math.min(input.type().fractionDigits,domain.fractionDigits);
        if (unit==CalendarField.Part.MILLISECOND || unit==CalendarField.Part.NANOSECOND ||
                unit==CalendarField.Part.MICROSECOND && (nativeFunction(from)==null ||
                        grid<6 && !alignedStep(step,stepFactor,amount,powerOfTen(6-grid))))
            throw new SqlProblem("TEMPORAL_SHIFT_UNIT_REQUIRED",prefix.start);
        // No input in the supported civil range can survive a larger year displacement.
        maximum=step==null || step.nullability()==Nullability.NULL_ONLY?amount:
                step.numericRange().max.intValueExact()*stepFactor;
        if (unit==CalendarField.Part.YEAR && (amount < -8415 || maximum>8415))
            throw new SqlProblem("TEMPORAL_SHIFT_RANGE_REQUIRED",prefix.start);
        this.stepFactor=stepFactor;
        this.unit=unit; this.amount=amount; this.step=step; this.input=input; this.domain=domain;
        this.function=function; this.unitSpan=unitSpan; this.prefix=prefix; this.suffix=suffix; this.intervalLiteral=intervalLiteral;
        if (step==null && input instanceof KnownTemporal) {
            java.time.temporal.TemporalAccessor literal=((KnownTemporal)input).temporal();
            if (literal!=null && !(literal instanceof LocalDateTime))
                throw new SqlProblem("TEMPORAL_SHIFT_TYPE_REQUIRED",prefix.start);
            start=(LocalDateTime)literal;
            value=start==null?null:evaluate(start,amount,from);
            bounds=value==null?null:MetadataInput.CivilRange.point(value.toLocalDate());
        } else {
            start=null;
            value=null;
            bounds=shiftedBounds(from);
        }
        clock=bounds==null?null:shiftedClock();
    }

    private TemporalValue.TimeBounds shiftedClock() {
        LocalTime low=input.timeBound(false),high=input.timeBound(true);
        if (low==null || high==null) return null;
        java.time.temporal.ChronoUnit tick;
        switch (unit) {
            case MICROSECOND: tick=java.time.temporal.ChronoUnit.MICROS; break;
            case SECOND: tick=java.time.temporal.ChronoUnit.SECONDS; break;
            case MINUTE: tick=java.time.temporal.ChronoUnit.MINUTES; break;
            case HOUR: tick=java.time.temporal.ChronoUnit.HOURS; break;
            default: return TemporalValue.TimeBounds.closed(low,high);
        }
        // Compare day carries on one common date before projecting to time.
        // A wrapped union cannot be represented by a single closed interval.
        java.time.LocalDate anchor=java.time.LocalDate.ofEpochDay(0);
        LocalDateTime first=anchor.atTime(low).plus(amount,tick),last=anchor.atTime(high).plus(maximum,tick);
        return first.toLocalDate().equals(last.toLocalDate())?
                TemporalValue.TimeBounds.closed(first.toLocalTime(),last.toLocalTime()):null;
    }

    @Override public LocalTime timeBound(boolean upper) { return clock==null?null:clock.bound(upper); }

    private static boolean alignedStep(TypedValue step,int factor,int amount,int quantum) {
        if (step!=null && step.nullability()==Nullability.NULL_ONLY) return true;
        return amount%quantum==0 && (step==null ||
                NumericRange.uniformResidue(step,BigDecimal.valueOf(factor),BigDecimal.valueOf(quantum)));
    }

    private static int powerOfTen(int n) {
        int value=1;
        for (int i=0;i<n;i++) value*=10;
        return value;
    }

    static boolean recognizes(Expression expression,Dialect db) {
        if (expression instanceof Addition || expression instanceof Subtraction)
            return ((BinaryExpression)expression).getRightExpression() instanceof IntervalExpression;
        if (!(expression instanceof Function)) return false;
        List<String> parts=((Function)expression).getMultipartName();
        String name=nativeFunction(db);
        return Token.sameWord(name,FunctionContracts.nativeKey(parts,db));
    }

    private static String nativeFunction(Dialect db) {
        switch (db) {
            case SQLSERVER: return "DATEADD";
            case MYSQL: case MARIADB: return "TIMESTAMPADD";
            default: return null;
        }
    }

    static TemporalShift read(CastExpression outer,ExpressionReader reader,SchemaCatalog schema) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        Dialect db=cursor.syntax.dialect;
        Expression operation=outer.getLeftExpression();
        SqlType output=SqlType.declared(outer.getColDataType(),db);
        if (output.family!=SqlType.Family.TIMESTAMP || output.nativeName.equals("DATE") ||
                output.fractionDigits==null || !TemporalValue.targetType(output,db,cursor.position()).equals(output.nativeName))
            throw cursor.problem("TEMPORAL_SHIFT_TYPE_REQUIRED");
        cursor.openCast(outer);
        int start=cursor.position();
        Span function=null,unitSpan,prefix,suffix,literal=null;
        CalendarField.Part unit;
        int amount;
        int multiplier=1;
        Span literalAmount=null,scaleSuffix=null;
        String nativeUnit=null;
        TypedValue offset=null;
        TypedValue input;
        if (operation instanceof Function) {
            Function call=(Function)operation;
            FunctionContracts.requireName(call,cursor.position());
            if (call.getParameters()==null || call.getParameters().size()!=3 || !(FunctionContracts.argument(call,0,cursor.position()) instanceof Column))
                throw cursor.problem("TEMPORAL_SHIFT_FORM_REQUIRED");
            Column field=(Column)FunctionContracts.argument(call,0,cursor.position());
            if (field.getColumnName()==null || field.getTable()!=null && field.getTable().getName()!=null) throw cursor.problem("TEMPORAL_SHIFT_FORM_REQUIRED");
            function=cursor.expect(nativeFunction(db)).span;
            Span open=cursor.expect("(").span;
            if (!cursor.functionBoundary(function,open.start)) throw cursor.problem("TEMPORAL_SHIFT_SESSION_REQUIRED");
            unitSpan=cursor.expect(field.getColumnName()).span;
            String spelling=Token.keyword(field.getColumnName());
            if (db==Dialect.SQLSERVER && (spelling.equals("WK") || spelling.equals("WW"))) spelling="WEEK";
            if (db==Dialect.SQLSERVER && (spelling.equals("QQ") || spelling.equals("Q"))) spelling="QUARTER";
            if (spelling.equals("WEEK") || spelling.equals("QUARTER")) {
                nativeUnit=spelling;
                multiplier=spelling.equals("WEEK")?7:3;
                unit=multiplier==7?CalendarField.Part.DAY:CalendarField.Part.MONTH;
            } else {
                unit=CalendarField.part(spelling,db,unitSpan.start);
                if (unit==CalendarField.Part.MILLISECOND && db==Dialect.SQLSERVER) {
                    multiplier=1000;
                    unit=CalendarField.Part.MICROSECOND;
                }
            }
            cursor.expect(",");
            int at=cursor.position();
            Expression step=FunctionContracts.argument(call,1,cursor.position());
            boolean scaled=unit==CalendarField.Part.MICROSECOND && db!=Dialect.SQLSERVER &&
                    step instanceof Multiplication;
            if (scaled) {
                Multiplication product=(Multiplication)step;
                cursor.requireOperand(product);
                if (!(product.getRightExpression() instanceof LongValue) ||
                        !"1000".equals(((LongValue)product.getRightExpression()).getStringValue()))
                    throw cursor.problem("TEMPORAL_SHIFT_OFFSET_REQUIRED");
                step=product.getLeftExpression();
                multiplier=1000;
            }
            TypedValue delta;
            if (step instanceof JdbcParameter || step instanceof CastExpression || step instanceof Column) {
                delta=step instanceof JdbcParameter?reader.read(step):reader.resultValue(step);
                NumericRange range=delta.numericRange();
                boolean nullOnly=delta.nullability()==Nullability.NULL_ONLY;
                BigDecimal bound=BigDecimal.valueOf(MAX_INTERVAL/multiplier);
                if (delta.type()==null || delta.type().integer==null || delta.nullability()==Nullability.UNKNOWN ||
                        !nullOnly && (range==null || range.scale!=0 || range.min.compareTo(bound.negate())<0 ||
                                range.max.compareTo(bound)>0))
                    throw new SqlProblem("TEMPORAL_SHIFT_OFFSET_REQUIRED",at);
                offset=delta;
                amount=nullOnly?0:range.min.intValueExact();
                if (multiplier==1000) {
                    int end=cursor.previousEnd();
                    if (scaled) {
                        cursor.expect("*");
                        cursor.expect("1000");
                        if (cursor.previousEnd()!=end+5)
                            throw new SqlProblem("TEMPORAL_SHIFT_TRIVIA_REQUIRED",end);
                    }
                    scaleSuffix=new Span(end,cursor.previousEnd());
                }
            } else {
                if (scaled) throw cursor.problem("TEMPORAL_SHIFT_OFFSET_REQUIRED");
                if (!(step instanceof LongValue) && (!(step instanceof SignedExpression) ||
                        !(((SignedExpression)step).getExpression() instanceof LongValue)))
                    throw cursor.problem("TEMPORAL_SHIFT_OFFSET_REQUIRED");
                delta=reader.read(step);
                literalAmount=new Span(at,cursor.previousEnd());
                amount=amount(literalAmount.in(cursor.syntax.sql),at);
                if (Math.abs((long)amount)>MAX_INTERVAL/multiplier)
                    throw new SqlProblem("TEMPORAL_SHIFT_OFFSET_REQUIRED",at);
                if (delta.knownNumber()==null || delta.knownNumber().compareTo(BigDecimal.valueOf(amount))!=0)
                    throw new SqlProblem("TEMPORAL_SHIFT_OFFSET_REQUIRED",at);
            }
            reader.argumentSince(at,QueryContract.ArgumentRole.INTERVAL_AMOUNT);
            amount*=multiplier;
            cursor.expect(",");
            prefix=new Span(start,cursor.position());
            input=input(FunctionContracts.argument(call,2,cursor.position()),reader);
            reader.argumentSince(prefix.end,QueryContract.ArgumentRole.INTERVAL_BASE);
            schema.requireBuiltin(call,db,Arrays.asList(null,delta.type(),input.type()),start);
            int end=cursor.previousEnd();
            suffix=new Span(end,cursor.expect(")").span.end);
        } else {
            if (nativeFunction(db)!=null) throw cursor.problem("TEMPORAL_SHIFT_FORM_REQUIRED");
            BinaryExpression addition=(BinaryExpression)operation;
            IntervalExpression interval=(IntervalExpression)addition.getRightExpression();
            prefix=new Span(start,start);
            input=input(addition.getLeftExpression(),reader);
            reader.argumentSince(start,QueryContract.ArgumentRole.INTERVAL_BASE);
            int end=cursor.previousEnd();
            boolean subtract=operation instanceof Subtraction;
            cursor.expect(subtract?"-":"+"); cursor.expect("INTERVAL");
            Token text=cursor.take();
            literal=text.span;
            String raw=literal.in(cursor.syntax.sql);
            if (text.kind!=Token.Kind.STRING || raw.length()<3 || !raw.equals(interval.getParameter()))
                throw new SqlProblem("TEMPORAL_SHIFT_OFFSET_REQUIRED",literal.start);
            amount=amount(raw.substring(1,raw.length()-1),literal.start);
            if (subtract) amount=-amount;
            String field=interval.getIntervalType();
            if (db.has(Dialect.Feature.CHECK_INTERVAL_END) && raw.length()-(raw.startsWith("'-") || raw.startsWith("'+")?3:2)>2)
                throw new SqlProblem("TEMPORAL_SHIFT_OFFSET_REQUIRED",literal.start);
            if (field==null) throw cursor.problem("TEMPORAL_SHIFT_FORM_REQUIRED");
            unitSpan=cursor.expect(field).span;
            unit=CalendarField.part(field,db,unitSpan.start);
            suffix=new Span(end,unitSpan.end);
        }
        if (!TemporalValue.civilOperation(input,output,9))
            throw cursor.problem("TEMPORAL_SHIFT_TYPE_REQUIRED");
        cursor.castAs();
        Span type=cursor.expect(output.nativeName).span;
        TemporalValue.consumePrecision(cursor,output);
        reader.casts.put(type,output);
        TemporalShift result=offset==null && input instanceof KnownTemporal?
                new Exact(unit,amount,input,output,function,unitSpan,prefix,suffix,literal,db):
                new TemporalShift(unit,amount,offset,offset==null?1:multiplier,input,output,function,unitSpan,prefix,suffix,literal,db);
        result.literalAmount=literalAmount;
        result.scaleSuffix=scaleSuffix;
        result.nativeUnit=nativeUnit;
        return result;
    }

    private static TypedValue input(Expression operand,ExpressionReader reader) throws SqlProblem {
        if (!(operand instanceof Column || operand instanceof CastExpression || operand instanceof Function))
            throw reader.cursor.problem("TEMPORAL_SHIFT_TYPE_REQUIRED");
        return reader.resultValue(operand);
    }

    private static int amount(String raw,int at) throws SqlProblem {
        if (!raw.matches("[+-]?[0-9]{1,9}")) throw new SqlProblem("TEMPORAL_SHIFT_OFFSET_REQUIRED",at);
        return Integer.parseInt(raw);
    }

    boolean preservesClock() {
        return unit==CalendarField.Part.DAY || unit==CalendarField.Part.MONTH || unit==CalendarField.Part.YEAR;
    }

    // Fixed-length civil displacements only. Month and year shifts depend on
    // the calendar and cannot be reduced to a constant number of microseconds.
    NumericRange displacementMicros(long quantum) {
        long factor;
        switch (unit) {
            case DAY: factor=86_400_000_000L; break;
            case HOUR: factor=3_600_000_000L; break;
            case MINUTE: factor=60_000_000L; break;
            case SECOND: factor=1_000_000L; break;
            case MICROSECOND: factor=1; break;
            default: return null;
        }
        return displacement(factor,quantum);
    }

    // Calendar displacement is usable only if no input is clamped to the
    // last day of a shorter month. Keep it separate from clock arithmetic.
    NumericRange displacementMonths(int quantum) {
        if (unit!=CalendarField.Part.MONTH && unit!=CalendarField.Part.YEAR) return null;
        MetadataInput.CivilRange dates=input.civilRange();
        if (dates==null || !preservesDay(dates)) return null;
        return displacement(unit==CalendarField.Part.YEAR?12:1,quantum);
    }

    private NumericRange displacement(long factor,long quantum) {
        BigDecimal scale=BigDecimal.valueOf(factor);
        BigDecimal low=scale.multiply(BigDecimal.valueOf(amount));
        if (step==null) return NumericRange.point(low);
        NumericRange range=step.numericRange();
        if (range==null) return null;
        BigDecimal stride=scale.multiply(BigDecimal.valueOf(stepFactor));
        if (!NumericRange.uniformResidue(step,stride,BigDecimal.valueOf(quantum))) return null;
        return new NumericRange(low,stride.multiply(range.max),0);
    }

    private boolean preservesDay(MetadataInput.CivilRange dates) {
        YearMonth month=YearMonth.from(dates.min),end=YearMonth.from(dates.max);
        if (month.equals(end) && dates.max.getDayOfMonth()<=28) return true;
        long months=unit==CalendarField.Part.YEAR?12L:1L;
        // Reduce offsets modulo the full Gregorian cycle. Preserve gaps
        // between callers: a missing intermediate month can be shorter
        // than either reachable month, and conversely.
        long stride=months*stepFactor;
        if (step==null || NumericRange.uniformResidue(step,BigDecimal.valueOf(stride),BigDecimal.valueOf(4800)))
            return preservesDay(month,end,dates.max.getDayOfMonth(),months*amount);
        NumericRange domain=NumericRange.projected(step);
        if (domain==null) return false;
        List<TypedValue> points=domain.discrete(step.type()).choices;
        if (points.isEmpty()) {
            // A complete integer interval needs at most one Gregorian cycle.
            // Never replace a sparse caller set by its endpoints.
            BigDecimal limit=BigDecimal.valueOf(MAX_INTERVAL/stepFactor);
            if (!IntegerType.integral(domain.min) || !IntegerType.integral(domain.max) ||
                    domain.min.abs().max(domain.max.abs()).compareTo(limit)>0) return false;
            long first=domain.min.longValueExact(),last=domain.max.longValueExact();
            long residue=Math.floorMod(first*stride,4800L),initial=residue;
            for (long n=first;n<=last;n++) {
                if (((n-first)&127)==0) SqlEngine.checkAnalysisCancellation();
                if (!preservesDay(month,end,dates.max.getDayOfMonth(),residue)) return false;
                residue=(residue+stride)%4800;
                if (residue==initial) break;
            }
            return true;
        }
        BitSet seen=new BitSet(4800);
        for (TypedValue point:points) {
            BigDecimal value=point.knownNumber();
            if (value==null || !IntegerType.integral(value) ||
                    value.abs().compareTo(BigDecimal.valueOf(MAX_INTERVAL/stepFactor))>0) return false;
            int residue=(int)Math.floorMod(value.longValueExact()*stride,4800L);
            if (seen.get(residue)) continue;
            if (!preservesDay(month,end,dates.max.getDayOfMonth(),residue)) return false;
            seen.set(residue);
        }
        return true;
    }

    private static boolean preservesDay(YearMonth month,YearMonth end,int lastDay,long distance) {
        if (distance%4800==0) return true;
        for (int i=0;i<4800 && !month.isAfter(end);i++,month=month.plusMonths(1)) {
            if ((i&255)==0) SqlEngine.checkAnalysisCancellation();
            int day=month.equals(end)?lastDay:month.lengthOfMonth();
            if (day>month.plusMonths(distance).lengthOfMonth()) return false;
        }
        return true;
    }

    private MetadataInput.CivilRange shiftedBounds(Dialect dialect) throws SqlProblem {
        if (step!=null && nativeFunction(dialect)==null)
            throw new SqlProblem("TEMPORAL_SHIFT_OFFSET_REQUIRED",prefix.start);
        if (nullability()==Nullability.NULL_ONLY) return null;
        MetadataInput.CivilRange dates=input.civilRange();
        if (dates==null) throw new SqlProblem("TEMPORAL_SHIFT_RANGE_REQUIRED",prefix.start);
        if (dialect.has(Dialect.Feature.CHECK_INTERVAL_END) &&
                (unit==CalendarField.Part.YEAR || unit==CalendarField.Part.MONTH) && !preservesDay(dates))
            throw new SqlProblem("TEMPORAL_SHIFT_MONTH_END_REQUIRED",prefix.start);
        LocalTime low=input.timeBound(false),high=input.timeBound(true);
        LocalDateTime first=evaluate(dates.min.atTime(low==null?LocalTime.MIN:low),amount,dialect);
        LocalDateTime last=evaluate(dates.max.atTime(high==null?LocalTime.MAX:high),maximum,dialect);
        return MetadataInput.CivilRange.point(first.toLocalDate()).union(MetadataInput.CivilRange.point(last.toLocalDate()));
    }

    private LocalDateTime evaluate(LocalDateTime start,int amount,Dialect dialect) throws SqlProblem {
        LocalDateTime shifted;
        switch (unit) {
            case MICROSECOND: shifted=start.plusNanos(amount*1000L); break;
            case YEAR: shifted=start.plusYears(amount); break;
            case MONTH: shifted=start.plusMonths(amount); break;
            case DAY: shifted=start.plusDays(amount); break;
            case HOUR: shifted=start.plusHours(amount); break;
            case MINUTE: shifted=start.plusMinutes(amount); break;
            case SECOND: shifted=start.plusSeconds(amount); break;
            default: throw new SqlProblem("TEMPORAL_SHIFT_UNIT_REQUIRED",prefix.start);
        }
        if (shifted.getYear()<1583 || shifted.getYear()>9998)
            throw new SqlProblem("TEMPORAL_SHIFT_RANGE_REQUIRED",prefix.start);
        if (dialect.has(Dialect.Feature.CHECK_INTERVAL_END) && (unit==CalendarField.Part.YEAR || unit==CalendarField.Part.MONTH) &&
                shifted.getDayOfMonth()!=start.getDayOfMonth())
            throw new SqlProblem("TEMPORAL_SHIFT_MONTH_END_REQUIRED",prefix.start);
        return shifted;
    }

    List<TextEdit> edits(SqlSyntax source,Dialect target) throws SqlProblem {
        if (unit==CalendarField.Part.MICROSECOND && nativeFunction(target)==null)
            throw new SqlProblem("TEMPORAL_SHIFT_UNIT_REQUIRED",unitSpan.start);
        if (nativeFunction(target)==null && target.has(Dialect.Feature.CHECK_INTERVAL_END) && Math.abs((long)amount)>99)
            throw new SqlProblem("TEMPORAL_SHIFT_OFFSET_REQUIRED",unitSpan.start);
        if (step==null && input instanceof KnownTemporal) {
            if (start!=null && !Objects.equals(value,evaluate(start,amount,target)))
                throw new SqlProblem("TEMPORAL_SHIFT_TARGET_VALUE_REQUIRED",prefix.start);
        } else if (!Objects.equals(bounds,shiftedBounds(target)))
            throw new SqlProblem("TEMPORAL_SHIFT_TARGET_VALUE_REQUIRED",prefix.start);
        String targetFunction=nativeFunction(target);
        if (function==null && targetFunction==null) return Collections.emptyList();
        if (function!=null && targetFunction!=null) {
            if (source.dialect==target) return Collections.emptyList();
            List<TextEdit> changes=new ArrayList<>();
            CalendarField.rename(source,changes,function,targetFunction,Rule.TEMPORAL_SHIFT);
            String targetUnit=nativeUnit==null?unit.name():nativeUnit;
            if (scaleSuffix!=null) {
                boolean millis=target==Dialect.SQLSERVER;
                if (millis) targetUnit="MILLISECOND";
                String suffixText=millis?"":"*1000";
                String original=scaleSuffix.in(source.sql);
                if (!original.equals(suffixText))
                    changes.add(new TextEdit(scaleSuffix,original,suffixText,Rule.TEMPORAL_SHIFT.id));
            }
            CalendarField.rename(source,changes,unitSpan,targetUnit,Rule.TEMPORAL_SHIFT);
            if (literalAmount!=null && unit==CalendarField.Part.MICROSECOND &&
                    amount(literalAmount.in(source.sql),literalAmount.start)!=amount)
                changes.add(new TextEdit(literalAmount,literalAmount.in(source.sql),Integer.toString(amount),Rule.TEMPORAL_SHIFT.id));
            return changes;
        }
        String front=targetFunction==null?"":targetFunction+"("+unit.name()+", "+amount+", ";
        String back=targetFunction==null?" + INTERVAL '"+amount+"' "+unit.name():")";
        return Arrays.asList(new TextEdit(prefix,prefix.in(source.sql),front,Rule.TEMPORAL_SHIFT.id),
                new TextEdit(suffix,suffix.in(source.sql),back,Rule.TEMPORAL_SHIFT.id));
    }

    @Override public String operationEvidence() { return "SHIFT_"+unit+"("+input.domainEvidence()+")"; }
    @Override public SqlType type() { return domain; }
    @Override public boolean safeToRepeat() { return input.safeToRepeat() && (step==null || step.safeToRepeat()); }
    @Override public MetadataInput.CivilRange civilRange() { return bounds; }
    @Override public Nullability nullability() {
        return step==null?input.nullability():TypedValue.strictNullability(input.nullability(),step.nullability());
    }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof TemporalShift)) return false;
        TemporalShift shift=(TemporalShift)other;
        return unit==shift.unit && amount==shift.amount && stepFactor==shift.stepFactor && TypedValue.sameOptional(step,shift.step) && TypedValue.sameResult(input,shift.input) &&
                domain.sameTemporalDomain(shift.domain) && Objects.equals(value,shift.value) && Objects.equals(bounds,shift.bounds);
    }
}
