package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.time.LocalDate;
import java.util.*;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.schema.Column;

/** A calendar DATE parsed from an exact-width numeric format with no session defaults. */
class DateInput implements TypedValue {
    private enum Style {
        ISO(23,"YYYY-MM-DD"), COMPACT(112,"YYYYMMDD"), DOT_ISO(102,"YYYY.MM.DD"),
        US(101,"MM/DD/YYYY"), DAY_FIRST(103,"DD/MM/YYYY"), GERMAN(104,"DD.MM.YYYY"), ITALIAN(105,"DD-MM-YYYY");
        final int number;
        final String model;
        Style(int number,String model) { this.number=number; this.model=model; }
    }

    final Span mask;
    final Span function,typeArgument;
    boolean literalMask() { return boundMasks.isEmpty(); }
    private final boolean numericStyle;
    final transient List<TextValue> texts;
    final transient List<TextValue> boundMasks;
    private final TemporalFormat format;
    private final transient List<MetadataInput.CivilRange> dates;
    private final Nullability nulls;
    private final MetadataInput.CivilRange bounds;
    private final SqlType type;

    private DateInput(Span function,Span typeArgument,Span mask,boolean numericStyle,List<TextValue> texts,TemporalFormat format,
                      SqlType type,List<TextValue> boundMasks) throws SqlProblem {
        this.function=function; this.typeArgument=typeArgument; this.mask=mask; this.numericStyle=numericStyle;
        this.texts=texts; this.format=format; this.type=type;
        MetadataInput.CivilRange range=null;
        dates=new ArrayList<>(texts.size());
        boolean nullable=false;
        for (TextValue input:texts) {
            MetadataInput.CivilRange days=days(input,format,function.start,mask.start);
            dates.add(days);
            nullable|=input.nullability()!=Nullability.NOT_NULL;
            if (days!=null) range=range==null?days:range.union(days);
        }
        bounds=range;
        nulls=range==null?Nullability.NULL_ONLY:nullable?Nullability.NULLABLE:Nullability.NOT_NULL;
        this.boundMasks=boundMasks;
    }

    private static MetadataInput.CivilRange days(TextValue input,TemporalFormat parser,int at,int maskAt) throws SqlProblem {
        String text=input.knownText();
        if (text!=null && text.length()>32) throw new SqlProblem("DATE_PARSE_INPUT_REQUIRED",at);
        // Validate all mask fields even for SQL NULL and bounded, nonliteral dates.
        LocalDate day=parser.parseCivilDate(text,maskAt);
        if (day!=null) return MetadataInput.CivilRange.point(day);
        return input.nullability()==Nullability.NULL_ONLY?null:input.parsedDateRange(parser,at);
    }

    private static final class Exact extends DateInput implements KnownTemporal {
        Exact(Span function,Span typeArgument,Span mask,boolean numericStyle,List<TextValue> texts,TemporalFormat format,
              SqlType type,List<TextValue> masks) throws SqlProblem {
            super(function,typeArgument,mask,numericStyle,texts,format,type,masks);
        }
        @Override public LocalDate temporal() { return super.bounds==null?null:super.bounds.min; }
    }

    private static String function(Dialect db) {
        switch (db) {
            case POSTGRESQL: return "pg_catalog.to_date";
            case SQLSERVER: return "CONVERT";
            case MARIADB: case MYSQL: return "STR_TO_DATE";
            default: return null;
        }
    }

    static boolean recognizes(Expression expression,Dialect db) {
        if (!(expression instanceof Function)) return false;
        String nativeFunction=function(db);
        List<String> name=((Function)expression).getMultipartName();
        return nativeFunction!=null && Token.sameWord(nativeFunction,FunctionContracts.nativeName(name,db));
    }

    static DateInput read(Function call,ExpressionReader reader,SchemaCatalog schema) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        Dialect db=cursor.syntax.dialect;
        boolean convert=db==Dialect.SQLSERVER;
        if (call.getParameters()==null || call.getParameters().size()!=(convert?3:2))
            throw cursor.problem("DATE_PARSE_FORM_REQUIRED");
        Span function=reader.functionName(call,cursor.position());
        reader.requireTextCallBoundary(function);
        int typeStart=cursor.position();
        int at=0;
        if (convert) {
            Expression dataType=FunctionContracts.argument(call,at++,cursor.position());
            if (!(dataType instanceof Column) || !Token.sameWord("DATE",((Column)dataType).getColumnName()))
                throw cursor.problem("DATE_PARSE_RETURN_TYPE_REQUIRED");
            cursor.expect("DATE"); cursor.expect(",");
        }
        Span typeArgument=new Span(typeStart,cursor.position());
        int dataStart=cursor.position();
        Expression data=FunctionContracts.argument(call,at++,cursor.position());
        List<TextValue> texts=data instanceof NullValue || data instanceof StringValue?
                Collections.singletonList(TextValue.literal(literal(data,reader,true))):reader.textChoices(data);
        reader.argumentSince(dataStart,QueryContract.ArgumentRole.DATE_INPUT_TEXT);
        cursor.expect(",");
        int maskStart=cursor.position();
        List<TextValue> inputs=Collections.emptyList();
        String model;
        if (convert) {
            Expression style=FunctionContracts.argument(call,at,cursor.position());
            if (!(style instanceof LongValue)) throw cursor.problem("DATE_PARSE_STYLE_REQUIRED");
            Token value=cursor.take();
            Style matched=null;
            for (Style candidate:Style.values())
                if (Long.toString(candidate.number).equals(value.span.in(cursor.syntax.sql))) matched=candidate;
            if (matched==null) throw new SqlProblem("DATE_PARSE_STYLE_REQUIRED",value.span.start);
            model=matched.model;
        } else {
            Expression argument=FunctionContracts.argument(call,at,cursor.position());
            if (argument instanceof StringValue) model=literal(argument,reader,false);
            else {
                inputs=reader.maskInputs(argument,QueryContract.ArgumentRole.DATE_INPUT_MASK);
                model=inputs.get(0).knownText();
            }
        }
        Span mask=new Span(maskStart,cursor.previousEnd());
        cursor.expect(")");
        SqlType date=SqlType.metadata("DATE",null,null,db);
        schema.requireBuiltin(call,db,convert?Arrays.asList(null,SqlType.text(),SqlType.signed(IntegerType.INTEGER)):
                Arrays.asList(SqlType.text(),SqlType.text()),function.start);
        TemporalFormat format=inputs.isEmpty()?TemporalFormat.parse(model,db,mask.start):
                TemporalFormat.parseChoices(ExpressionReader.maskChoices(inputs),db,32,mask.start);
        return texts.size()==1 && !texts.get(0).variable()?new Exact(function,typeArgument,mask,convert,texts,format,date,inputs):
                new DateInput(function,typeArgument,mask,convert,texts,format,date,inputs);
    }

    private static String literal(Expression expression,ExpressionReader reader,boolean nullable) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        if (nullable && expression instanceof NullValue) { cursor.expect("NULL"); return null; }
        if (!(expression instanceof StringValue)) throw cursor.problem("DATE_PARSE_INPUT_REQUIRED");
        Token token=cursor.take();
        if (!nullable && LiteralQuotes.alternative(token,cursor.syntax.sql,cursor.syntax.dialect))
            throw new SqlProblem("DATE_PARSE_INPUT_REQUIRED",token.span.start);
        String value=LiteralQuotes.read(token,cursor.syntax,((StringValue)expression).getValue(),"DATE_PARSE_INPUT_REQUIRED");
        if (value.length()>32) throw new SqlProblem("DATE_PARSE_INPUT_REQUIRED",token.span.start);
        if (nullable) reader.recordLiteral(token,value);
        return value;
    }

    List<TextEdit> edits(SqlSyntax source,Dialect target) throws SqlProblem {
        String spelling=function(target);
        if (spelling==null) throw new SqlProblem("DATE_PARSE_TARGET_TYPE_REQUIRED",function.start);
        List<TextEdit> edits=new ArrayList<>();
        String current=function.in(source.sql);
        if (!Token.sameWord(current,spelling)) {
            if (current.equals(current.toLowerCase(Locale.ROOT))) spelling=spelling.toLowerCase(Locale.ROOT);
            edits.add(new TextEdit(function,current,spelling,Rule.DATE_INPUT.id));
        }
        boolean convert=target==Dialect.SQLSERVER;
        if (numericStyle!=convert)
            edits.add(new TextEdit(typeArgument,typeArgument.in(source.sql),convert?"DATE, ":"",Rule.DATE_INPUT.id));
        if (!boundMasks.isEmpty()) {
            if (convert) throw new SqlProblem("FORMAT_BIND_TARGET_CONTRACT_REQUIRED",mask.start);
            checkBoundMask(target);
        } else if (target!=source.dialect) {
            String replacement=convert?style():("'"+format.nativeTimestampMask(target,mask.start)+"'");
            String raw=mask.in(source.sql);
            if (!raw.equals(replacement)) edits.add(new TextEdit(mask,raw,replacement,Rule.DATE_INPUT.id));
        }
        return edits;
    }

    private void checkBoundMask(Dialect target) throws SqlProblem {
        try {
            TemporalFormat candidate=TemporalFormat.parseChoices(ExpressionReader.maskChoices(boundMasks),target,32,mask.start);
            if (format.equals(candidate)) {
                for (int i=0;i<texts.size();i++)
                    if (!Objects.equals(dates.get(i),days(texts.get(i),candidate,function.start,mask.start)))
                        throw new SqlProblem("FORMAT_BIND_TARGET_CONTRACT_REQUIRED",mask.start);
                return;
            }
        } catch (SqlProblem incompatible) {
            incompatible.requireRetryable();
            throw new SqlProblem("FORMAT_BIND_TARGET_CONTRACT_REQUIRED",mask.start);
        }
        throw new SqlProblem("FORMAT_BIND_TARGET_CONTRACT_REQUIRED",mask.start);
    }

    private String style() throws SqlProblem {
        String model=format.nativeTimestampMask(Dialect.POSTGRESQL,mask.start);
        for (Style style:Style.values()) if (style.model.equals(model)) return Integer.toString(style.number);
        throw new SqlProblem("DATE_PARSE_TARGET_STYLE_REQUIRED",mask.start);
    }

    @Override public String operationEvidence() { return "DATE_INPUT(TEXT,"+(literalMask()?"LITERAL_MASK":"BOUND_MASK")+")"; }
    @Override public SqlType type() { return type; }
    @Override public MetadataInput.CivilRange civilRange() { return bounds; }
    @Override public boolean safeToRepeat() { return boundMasks.isEmpty() && texts.size()==1 && texts.get(0).safeToRepeat(); }
    @Override public Nullability nullability() {
        return nulls;
    }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof DateInput)) return false;
        DateInput parsed=(DateInput)other;
        return type.sameTemporalDomain(parsed.type) && format.equals(parsed.format) &&
                nulls==parsed.nulls && java.util.Objects.equals(bounds,parsed.bounds) && dates.equals(parsed.dates) && texts.equals(parsed.texts) && boundMasks.equals(parsed.boundMasks);
    }
}
