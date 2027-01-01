package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.*;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.schema.Column;

/** A runtime clock with an explicit observation point and return precision. */
final class ClockValue implements TypedValue {
    private enum Evaluation {
        STATEMENT(SqlPlan.Feature.CLOCK_STATEMENT), TRANSACTION(SqlPlan.Feature.CLOCK_TRANSACTION),
        CALL(SqlPlan.Feature.CLOCK_CALL), SQLSERVER_NATIVE(SqlPlan.Feature.CLOCK_SQLSERVER_NATIVE);
        final SqlPlan.Feature feature;
        Evaluation(SqlPlan.Feature feature) { this.feature=feature; }
    }
    private static final Set<String> CLOCK_NAMES=new HashSet<>(Arrays.asList(
            "UTC_TIMESTAMP","CURRENT_TIMESTAMP","LOCALTIME","LOCALTIMESTAMP","NOW","SYSDATE","SYSTIMESTAMP",
            "GETDATE","GETUTCDATE","SYSUTCDATETIME","pg_catalog.now","pg_catalog.statement_timestamp",
            "pg_catalog.transaction_timestamp","pg_catalog.clock_timestamp"));
    final Span range,zoneLiteral,clockName,argumentGap;
    final boolean sessionClock;
    private final int offsetMinutes;
    private final Evaluation evaluation;
    private final SqlType type;

    private ClockValue(Span range,Span zoneLiteral,Evaluation evaluation,SqlType type,Span clockName,boolean sessionClock,Span argumentGap,
                       int offsetMinutes) {
        this.offsetMinutes=offsetMinutes;
        this.argumentGap=argumentGap;
        this.clockName=clockName;
        this.sessionClock=sessionClock;
        this.range=range; this.zoneLiteral=zoneLiteral; this.evaluation=evaluation; this.type=type;
    }

    static boolean recognizes(Expression expression,Dialect dialect) {
        if (expression instanceof TimezoneExpression) expression=((TimezoneExpression)expression).getLeftExpression();
        if (dialect==Dialect.POSTGRESQL && expression instanceof Function && zoneFunction((Function)expression)) {
            Function conversion=(Function)expression;
            if (conversion.getParameters()==null || conversion.getParameters().size()!=2) return false;
            Object argument=((List<?>)conversion.getParameters()).get(1);
            if (!(argument instanceof Expression) || argument==conversion) return false;
            expression=(Expression)argument;
        }
        String name;
        if (expression instanceof Function) {
            List<String> parts=((Function)expression).getMultipartName();
            name=FunctionContracts.validName(parts) && parts.size()==1?parts.get(0):FunctionContracts.nativeName(parts,dialect);
        } else if (expression instanceof TimeKeyExpression) name=((TimeKeyExpression)expression).getStringValue();
        else if (dialect.has(Dialect.Feature.UTC_TIMESTAMP) && bareClock(expression))
            name=((Column)expression).getColumnName();
        else if (dialect.has(Dialect.Feature.SYSTEM_CLOCK_COLUMN) && expression instanceof Column && ((Column)expression).getTable()==null &&
                Token.sameWord(((Column)expression).getColumnName(),"SYSDATE")) name="SYSDATE";
        else return false;
        if (name==null) return false;
        String canonical=Token.keyword(name);
        int paren=canonical.indexOf('(');
        if (paren>=0) canonical=canonical.substring(0,paren).trim();
        if (canonical.startsWith("PG_CATALOG.")) canonical="pg_catalog."+canonical.substring(11).toLowerCase(Locale.ROOT);
        return CLOCK_NAMES.contains(canonical);
    }

    private static boolean zoneFunction(Function function) {
        List<String> parts=function.getMultipartName();
        return "TIMEZONE".equals(FunctionContracts.nativeKey(parts,Dialect.POSTGRESQL));
    }

    static ClockValue read(Expression input,ExpressionReader reader,SchemaCatalog schema) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        Dialect db=cursor.syntax.dialect;
        SqlType output=null;
        Expression expression=input;
        if (input instanceof CastExpression) {
            CastExpression cast=(CastExpression)input;
            output=SqlType.declared(cast.getColDataType(),db);
            if (output.family!=SqlType.Family.TIMESTAMP || output.nativeName.equals("DATE") ||
                    output.zone!=SqlType.Zone.NONE || output.fractionDigits==null ||
                    !TemporalValue.targetType(output,db,cursor.position()).equals(output.nativeName))
                throw cursor.problem("CLOCK_RETURN_TYPE_REQUIRED");
            cursor.openCast(cast);
            expression=cast.getLeftExpression();
        } else if (!cursor.syntax.profile.baselineFamily() ||
                !db.has(Dialect.Feature.UTC_TIMESTAMP) && !(db==Dialect.POSTGRESQL &&
                        (input instanceof TimezoneExpression || input instanceof Function && zoneFunction((Function)input)))) {
            throw cursor.problem("CLOCK_RETURN_TYPE_REQUIRED");
        }
        int start=cursor.position();
        Evaluation evaluation;
        int precision;
        Span zone=null,clockName=null,argumentGap=null;
        boolean sessionClock=false;
        int fixedOffset=0;
        Expression zoneOperand=null;
        if (db==Dialect.POSTGRESQL) {
            Expression clock=expression;
            boolean zoneCall=expression instanceof Function && zoneFunction((Function)expression);
            sessionClock=!zoneCall && !(expression instanceof TimezoneExpression);
            if (zoneCall) {
                Function conversion=(Function)expression;
                if (conversion.getParameters()==null || conversion.getParameters().size()!=2)
                    throw cursor.problem("CLOCK_ZONE_REQUIRED");
                zoneOperand=SqlSyntax.astAt(conversion.getParameters(),0,Expression.class,start);
                SqlType zoneType=zoneOperand instanceof IntervalExpression?SqlType.metadata("INTERVAL",null,null,db):SqlType.text();
                requireRoutine(conversion,reader,schema,Arrays.asList(zoneType,
                        SqlType.metadata("TIMESTAMP WITH TIME ZONE",null,null,db)));
                zone=readZone(cursor,zoneOperand);
                cursor.expect(",");
                clock=SqlSyntax.astAt(conversion.getParameters(),1,Expression.class,start);
            } else if (sessionClock) {
                if (!utcSession(cursor.syntax.profile)) throw cursor.problem("CLOCK_ZONE_REQUIRED");
            } else {
                TimezoneExpression conversion=(TimezoneExpression)expression;
                if (conversion.getTimezoneExpressions()==null || conversion.getTimezoneExpressions().size()!=1)
                    throw cursor.problem("CLOCK_ZONE_REQUIRED");
                zoneOperand=SqlSyntax.astAt(conversion.getTimezoneExpressions(),0,Expression.class,start);
                clock=conversion.getLeftExpression();
            }
            precision=6;
            if ((clock instanceof TimeKeyExpression || clock instanceof Function) && cursor.at("CURRENT_TIMESTAMP")) {
                cursor.take();
                if (cursor.at("(")) {
                    cursor.take();
                    precision=precision(cursor);
                    cursor.expect(")");
                }
                evaluation=Evaluation.TRANSACTION;
            } else {
                if (!(clock instanceof Function)) throw cursor.problem("CLOCK_EVALUATION_REQUIRED");
                Function call=(Function)clock;
                String name=FunctionContracts.nativeName(FunctionContracts.requireName(call,cursor.position()),db).toLowerCase(Locale.ROOT);
                switch (name) {
                    case "pg_catalog.statement_timestamp": evaluation=Evaluation.STATEMENT; break;
                    case "pg_catalog.now": case "pg_catalog.transaction_timestamp": evaluation=Evaluation.TRANSACTION; break;
                    case "pg_catalog.clock_timestamp": evaluation=Evaluation.CALL; break;
                    default: throw cursor.problem("CLOCK_EVALUATION_REQUIRED");
                }
                requireRoutine(call,reader,schema,Collections.emptyList());
                argumentGap=new Span(cursor.previousEnd(),cursor.position());
                cursor.expect(")");
            }
            if (zoneCall) cursor.expect(")");
            else if (!sessionClock) {
                cursor.expect("AT"); cursor.expect("TIME"); cursor.expect("ZONE");
                zone=readZone(cursor,zoneOperand);
            }
            if (zone!=null && zoneOperand instanceof IntervalExpression)
                fixedOffset=intervalMinutes(zone.in(cursor.syntax.sql),zone.start);
        } else if (db.has(Dialect.Feature.UTC_TIMESTAMP) && (expression instanceof TimeKeyExpression || bareClock(expression))) {
            Token keyword=cursor.take();
            clockName=keyword.span;
            String name=clockName.in(cursor.syntax.sql);
            sessionClock=sessionName(name);
            if ((!sessionClock && !Token.sameWord(name,"UTC_TIMESTAMP")) ||
                    Token.sameWord(name,"NOW") && !cursor.at("("))
                throw new SqlProblem("CLOCK_EVALUATION_REQUIRED",start);

            precision=0;
            if (cursor.at("(")) {
                reader.requireTextCallBoundary(clockName);
                argumentGap=new Span(cursor.previousEnd(),cursor.position());
                if (!cursor.at(")")) precision=precision(cursor);
                cursor.expect(")");
            }
            evaluation=Evaluation.STATEMENT;
        } else {
            if (!(expression instanceof Function)) throw cursor.problem("CLOCK_EVALUATION_REQUIRED");
            Function clock=(Function)expression;
            String name=String.join(".",FunctionContracts.requireName(clock,cursor.position()));
            sessionClock=sessionName(name);
            if (db.has(Dialect.Feature.UTC_TIMESTAMP) && (Token.sameWord(name,"UTC_TIMESTAMP") || sessionClock)) {
                boolean implicit=clock.getParameters()==null || clock.getParameters().isEmpty();
                if (!implicit && (clock.getParameters().size()!=1 ||
                        !(SqlSyntax.astAt(clock.getParameters(),0,Expression.class,cursor.position()) instanceof LongValue)))
                    throw cursor.problem("CLOCK_PRECISION_REQUIRED");
                clockName=requireRoutine(clock,reader,schema,implicit?Collections.emptyList():
                        Collections.singletonList(SqlType.signed(IntegerType.INTEGER)));
                argumentGap=new Span(cursor.previousEnd(),cursor.position());
                precision=implicit?0:precision(cursor);
                evaluation=Evaluation.STATEMENT;
            } else if (db==Dialect.SQLSERVER && Token.sameWord(name,"SYSUTCDATETIME")) {
                requireRoutine(clock,reader,schema,Collections.emptyList());
                precision=7;
                evaluation=Evaluation.SQLSERVER_NATIVE;
            } else throw cursor.problem("CLOCK_ZONE_REQUIRED");
            cursor.expect(")");
        }
        Span range=new Span(start,cursor.previousEnd());
        if (output==null) {
            // Only an explicit zone conversion produces a civil PostgreSQL
            // timestamp. A bare statement_timestamp() is still an instant.
            String nativeType=db==Dialect.POSTGRESQL?"TIMESTAMP":"DATETIME";
            output=SqlType.metadata(nativeType,null,precision,db);
            if (output.family!=SqlType.Family.TIMESTAMP || output.zone!=SqlType.Zone.NONE ||
                    !Integer.valueOf(precision).equals(output.fractionDigits))
                throw new SqlProblem("CLOCK_RETURN_TYPE_REQUIRED",start);
        } else {
            if (precision!=output.fractionDigits) throw new SqlProblem("CLOCK_PRECISION_REQUIRED",start);
            cursor.castAs();
            Span name=cursor.expect(output.nativeName).span;
            TemporalValue.consumePrecision(cursor,output);
            reader.casts.put(name,output);
        }
        cursor.syntax.observe(evaluation.feature);
        if (sessionClock) cursor.syntax.observe(SqlPlan.Feature.SESSION_CLOCK);
        int offset=sessionClock?sessionOffset(cursor.syntax.profile,start):fixedOffset;
        return new ClockValue(range,zone,evaluation,output,clockName,sessionClock,argumentGap,offset);
    }

    private static boolean bareClock(Expression expression) {
        if (!(expression instanceof Column)) return false;
        Column column=(Column)expression;
        String name=column.getColumnName();
        return column.getTable()==null && name!=null && !Token.sameWord(name,"NOW") &&
                (sessionName(name) || Token.sameWord(name,"UTC_TIMESTAMP"));
    }

    private static boolean sessionName(String name) {
        return Token.sameWord("NOW",name) || Token.sameWord("CURRENT_TIMESTAMP",name) ||
                Token.sameWord("LOCALTIME",name) || Token.sameWord("LOCALTIMESTAMP",name);
    }

    private static int precision(SqlCursor cursor) throws SqlProblem {
        Token scale=cursor.take();
        String digits=scale.span.in(cursor.syntax.sql);
        if (!digits.matches("[0-6]")) throw new SqlProblem("CLOCK_PRECISION_REQUIRED",scale.span.start);
        return digits.charAt(0)-'0';
    }

    // PostgreSQL 16 §9.9.4: timezone(zone, timestamp) and AT TIME ZONE
    // consume the same operand. Text offset signs need not mean interval signs.
    private static Span readZone(SqlCursor cursor,Expression operand) throws SqlProblem {
        if (operand instanceof StringValue && "UTC".equals(((StringValue)operand).getValue()))
            return cursor.expect("'UTC'").span;
        if (!(operand instanceof IntervalExpression)) throw cursor.problem("CLOCK_ZONE_REQUIRED");
        IntervalExpression interval=(IntervalExpression)operand;
        cursor.expect("INTERVAL");
        Token literal=cursor.take();
        String raw=literal.span.in(cursor.syntax.sql);
        if (literal.kind!=Token.Kind.STRING || raw.length()<2 || raw.charAt(0)!='\'' || raw.charAt(raw.length()-1)!='\'' ||
                !raw.equals(interval.getParameter()) || interval.getIntervalType()!=null)
            throw new SqlProblem("CLOCK_ZONE_REQUIRED",literal.span.start);
        return literal.span;
    }

    private static Span requireRoutine(Function call,ExpressionReader reader,SchemaCatalog schema,List<SqlType> args) throws SqlProblem {
        Span name=reader.functionName(call,reader.cursor.position());
        reader.requireTextCallBoundary(name);
        if (call.getParameters()!=null && call.getParameters().size()!=args.size())
            throw new SqlProblem("CLOCK_EVALUATION_REQUIRED",name.start);
        schema.requireBuiltin(call,reader.cursor.syntax.dialect,args,name.start);
        return name;
    }

    static boolean utcSession(DialectProfile profile) {
        String zone=profile.session.get("timezone");
        return Token.sameWord("UTC",zone) || "+00:00".equals(zone);
    }

    // Use the common fixed-offset range of the profiled servers. Named zones
    // may have different transition data and SYSTEM depends on the host.
    private static int sessionOffset(DialectProfile profile,int at) throws SqlProblem {
        if (utcSession(profile)) return 0;
        String value=profile.session.get("timezone");
        if (!profile.dialect.has(Dialect.Feature.UTC_TIMESTAMP) || !profile.baselineFamily())
            throw new SqlProblem("CLOCK_ZONE_REQUIRED",at);
        return offsetMinutes(value,at);
    }

    // PostgreSQL 16 §8.5.4. Only a pure time field, exactly representable
    // in whole minutes, can be used as a fixed session offset on the target.
    private static int intervalMinutes(String literal,int at) throws SqlProblem {
        if (literal==null || literal.length()<7 || literal.length()>18)
            throw new SqlProblem("CLOCK_ZONE_REQUIRED",at);
        String value=literal.substring(1,literal.length()-1);
        if (!value.matches("[+-]?[01][0-9]:[0-5][0-9](:00([.]0{1,6})?)?"))
            throw new SqlProblem("CLOCK_ZONE_REQUIRED",at);
        if (!value.startsWith("+") && !value.startsWith("-")) value="+"+value;
        String minutes=value.substring(0,6);
        return minutes.endsWith("00:00")?0:offsetMinutes(minutes,at);
    }

    private static int offsetMinutes(String value,int at) throws SqlProblem {
        if (value!=null && value.matches("[+-][01][0-9]:[0-5][0-9]")) {
            int minutes=Integer.parseInt(value.substring(1,3))*60+Integer.parseInt(value.substring(4));
            if (value.charAt(0)=='-') minutes=-minutes;
            if (minutes!=0 && minutes>=-779 && minutes<=780) return minutes;
        }
        throw new SqlProblem("CLOCK_ZONE_REQUIRED",at);
    }

    boolean statementTime() { return evaluation==Evaluation.STATEMENT; }
    boolean statementUtc() { return statementTime() && offsetMinutes==0; }

    List<TextEdit> edits(SqlSyntax source,DialectProfile target) throws SqlProblem {
        if (source.dialect==target.dialect) {
            if (sessionClock && offsetMinutes!=sessionOffset(target,range.start)) throw new SqlProblem("CLOCK_ZONE_REQUIRED",range.start);
            return Collections.emptyList();
        }
        if (evaluation!=Evaluation.STATEMENT) throw new SqlProblem("CLOCK_EVALUATION_MISMATCH",range.start);
        SqlPlan.Feature.CLOCK_STATEMENT.require(target,range.start);
        if (!source.profile.statementClockConfirmed || !target.statementClockConfirmed)
            throw new SqlProblem("CLOCK_SESSION_EVIDENCE_REQUIRED",range.start);
        if (offsetMinutes!=0 && target.dialect!=Dialect.POSTGRESQL) {
            if (sessionOffset(target,range.start)!=offsetMinutes)
                throw new SqlProblem("CLOCK_ZONE_REQUIRED",range.start);
            if (source.dialect!=Dialect.POSTGRESQL) return Collections.emptyList();
        }
        if (target.dialect==Dialect.POSTGRESQL && type.fractionDigits!=6)
            throw new SqlProblem("CLOCK_PRECISION_REQUIRED",range.start);
        if (source.dialect.has(Dialect.Feature.UTC_TIMESTAMP) && target.dialect.has(Dialect.Feature.UTC_TIMESTAMP)) {
            if (!sessionClock || utcSession(target)) return Collections.emptyList();
            String original=clockName.in(source.sql);
            String utc=FunctionContracts.builtinCase(original,"UTC_TIMESTAMP");
            return Collections.singletonList(new TextEdit(clockName,original,clockName.end==range.end?utc+"()":utc,Rule.CLOCK_UTC.id));
        }
        String nativeClock;
        if (target.dialect==Dialect.POSTGRESQL) {
            int magnitude=Math.abs(offsetMinutes);
            String zone=offsetMinutes==0?"'UTC'":String.format(Locale.ROOT,"INTERVAL '%c%02d:%02d'",
                    offsetMinutes<0?'-':'+',magnitude/60,magnitude%60);
            nativeClock="pg_catalog.statement_timestamp() AT TIME ZONE "+zone;
        } else nativeClock=(offsetMinutes==0?"UTC_TIMESTAMP(":"NOW(")+type.fractionDigits+")";
        if (argumentGap!=null && argumentGap.start<argumentGap.end) {
            int split=nativeClock.indexOf('(')+1;
            Span prefix=new Span(range.start,argumentGap.start),suffix=new Span(argumentGap.end,range.end);
            return Arrays.asList(new TextEdit(prefix,prefix.in(source.sql),nativeClock.substring(0,split),Rule.CLOCK_UTC.id),
                    new TextEdit(suffix,suffix.in(source.sql),nativeClock.substring(split),Rule.CLOCK_UTC.id));
        }
        return Collections.singletonList(new TextEdit(range,range.in(source.sql),nativeClock,Rule.CLOCK_UTC.id));
    }

    @Override public String operationEvidence() {
        return (offsetMinutes==0?"UTC_CLOCK(":"FIXED_OFFSET_CLOCK(")+evaluation+")";
    }
    @Override public boolean canProjectCivil(SqlType output) {
        return output!=null && statementTime() && output.nativeName.equals(type.nativeName) && output.sameTemporalDomain(type);
    }
    @Override public SqlType type() { return type; }
    @Override public Nullability nullability() { return Nullability.NOT_NULL; }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof ClockValue)) return false;
        ClockValue clock=(ClockValue)other;
        return evaluation==clock.evaluation && offsetMinutes==clock.offsetMinutes && type.sameTemporalDomain(clock.type);
    }
}
