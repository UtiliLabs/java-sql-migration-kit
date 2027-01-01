package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.math.BigDecimal;
import java.util.*;
import net.sf.jsqlparser.expression.Function;

/** Native length semantics for a resolved character value and an explicit numeric result domain. */
final class TextLength implements TypedValue {
    enum Unit { CHARACTERS, CHARACTERS_WITHOUT_TRAILING_SPACES, BYTES, SESSION_DEPENDENT }

    final TypedValue input;
    private final NumericRange range;
    private final boolean variable;
    private final BigDecimal number;
    private final SqlType output;
    private final Unit unit;
    final Span name;

    TextLength(TypedValue input,Unit unit,SqlType output,Span name,DialectProfile profile) throws SqlProblem {
        this.input=input; this.output=output; this.name=name;
        this.unit=unit;
        variable=input.knownText()==null && input.nullability()!=Nullability.NULL_ONLY;
        if (variable) {
            if (unit==Unit.SESSION_DEPENDENT) throw new SqlProblem("TEXT_LENGTH_UNIT_SESSION_REQUIRED",name.start);
            SqlType domain=input.type();
            boolean column=input instanceof Scalar && ((Scalar)input).field!=null || input instanceof SubqueryValue;
            if (domain==null || !domain.verifiedVarchar() || domain.textWidth!=profile.textWidth ||
                    !input.excludesEmptyText() && !column && !(input instanceof TextValue))
                throw new SqlProblem("TEXT_LENGTH_UNIT_CHARSET_REQUIRED",name.start);
            boolean ascii=ascii(input);
            if (unit==Unit.CHARACTERS_WITHOUT_TRAILING_SPACES && !unpaddedAscii(input) ||
                    profile.dialect==Dialect.TIBERO && !ascii)
                throw new SqlProblem("TEXT_LENGTH_UNIT_TARGET_VALUE_REQUIRED",name.start);
            long maximum=domain.characterLimit(unit==Unit.BYTES,ascii);
            long minimum=input instanceof TextValue?((TextValue)input).minimumUnits():(input.excludesEmptyText()?1:0);
            TextBounds lengths=input.textBounds();
            NumericRange bound=lengths==null?null:lengths.length(unit==Unit.BYTES);
            range=bound!=null?bound.withChoiceType(output):new NumericRange(BigDecimal.valueOf(minimum),BigDecimal.valueOf(maximum),0);
            number=input.nullability()==Nullability.NOT_NULL && range.exact()!=null && range.fits(output)?
                    output.exactNumber(range.exact()):null;
        } else {
            number=count(input.knownText(),unit,profile,output.scale,name.start);
            range=number==null?null:NumericRange.point(number);
        }
        if (range!=null && !range.fits(output))
            throw new SqlProblem("TEXT_LENGTH_UNIT_RESULT_OVERFLOW",name.start);
    }

    static TextLength measurement(TypedValue expression,TypedValue column) {
        if (!(expression instanceof NumericChoices<?>)) return null;
        List<? extends TypedValue> values=((NumericChoices<?>)expression).values;
        if (values.size()!=1 || !(values.get(0) instanceof TextLength)) return null;
        TextLength length=(TextLength)values.get(0);
        return length.variable && length.range!=null && column.sameValue(length.input)?length:null;
    }

    QueryContract.Column metric(TypedValue expression,QueryContract.Column column) {
        TextBounds prior=column.textBounds();
        NumericRange constraint=prior==null?null:prior.length(unit==Unit.BYTES);
        NumericRange effective=constraint==null?range:range.intersection(constraint);
        return effective==null?null:new QueryContract.Column(expression,column.label,column.labelSpan,
                column.nullability,false,effective);
    }

    TextBounds constrain(QueryContract.Column column,NumericRange measured) {
        // LEN is accepted for variable input only after proving unpadded ASCII.
        BigDecimal lo=measured.min.setScale(0,java.math.RoundingMode.CEILING);
        BigDecimal hi=measured.max.setScale(0,java.math.RoundingMode.FLOOR);
        boolean bytes=unit==Unit.BYTES;
        lo=lo.max(BigDecimal.ZERO);
        hi=hi.min(BigDecimal.valueOf(column.type().characterLimit(bytes,ascii(column))));
        if (lo.compareTo(hi)>0) return null;
        long lower=lo.longValueExact(),upper=hi.longValueExact();
        long factor=ascii(column)?1:4;
        long minimumCharacters=bytes?(lower+factor-1)/factor:lower;
        long maximumBytes=Math.min(bytes?upper:upper*factor,column.type().characterLimit(true,factor==1));
        long maximumCharacters=Math.min(upper,column.type().characterLimit(false,factor==1));
        if (lower>maximumBytes || minimumCharacters>maximumCharacters) return null;
        NumericRange chars=new NumericRange(BigDecimal.valueOf(minimumCharacters),BigDecimal.valueOf(maximumCharacters),0);
        NumericRange octets=new NumericRange(lo,BigDecimal.valueOf(maximumBytes),0);
        TextBounds prior=column.textBounds();
        if (prior!=null) {
            if (prior.characters!=null) chars=chars.intersection(prior.characters);
            if (prior.bytes!=null) octets=octets.intersection(prior.bytes);
        }
        if (chars==null || octets==null) return null;
        // Keep holes in the measured unit. A two-byte string may contain
        // one character or two, so holes cannot cross units without proof.
        NumericRange lengths=measured.withChoiceType(TextBounds.LENGTH);
        if (bytes) octets=octets.intersection(lengths);
        else chars=chars.intersection(lengths);
        if (chars==null || octets==null) return null;
        if (factor==1) {
            chars=chars.intersection(octets);
            octets=chars;
        } else {
            // Enforce chars <= octets <= 4*chars after both filters. This
            // preserves the discrete alternatives already known for each side.
            BigDecimal four=BigDecimal.valueOf(4);
            chars=chars.intersection(new NumericRange(octets.min.divide(four,0,java.math.RoundingMode.CEILING),octets.max,0));
            if (chars==null) return null;
            octets=octets.intersection(new NumericRange(chars.min,chars.max.multiply(four),0));
        }
        return chars==null || octets==null?null:TextBounds.of(chars,octets).restrict(prior,null);
    }

    private static boolean ascii(TypedValue value) {
        return value instanceof TextValue?((TextValue)value).asciiOnly():value.printableKey() || TextBounds.singleByte(value);
    }

    private static boolean unpaddedAscii(TypedValue value) {
        return value instanceof TextValue?ascii(value) && ((TextValue)value).excludesTrailingSpace():value.printableKey();
    }

    private static boolean equivalent(Unit first,Unit second,TypedValue value) {
        if (first==second) return true;
        if (first==Unit.SESSION_DEPENDENT || second==Unit.SESSION_DEPENDENT) return false;
        return first==Unit.CHARACTERS_WITHOUT_TRAILING_SPACES || second==Unit.CHARACTERS_WITHOUT_TRAILING_SPACES?
                unpaddedAscii(value):ascii(value);
    }

    static Unit unit(Function call,Dialect dialect) {
        return localUnit(FunctionContracts.nativeKey(call.getMultipartName(),dialect),dialect);
    }

    private static Unit localUnit(String local,Dialect dialect) {
        switch (Token.keyword(local)) {
            case "LEN": return dialect==Dialect.SQLSERVER?Unit.CHARACTERS_WITHOUT_TRAILING_SPACES:null;
            case "DATALENGTH": return dialect==Dialect.SQLSERVER?Unit.BYTES:null;
            case "LENGTH":
                if (dialect==Dialect.SQLSERVER) return null;
                if (dialect==Dialect.MARIADB) return Unit.SESSION_DEPENDENT;
                return dialect==Dialect.MYSQL?Unit.BYTES:Unit.CHARACTERS;
            case "CHAR_LENGTH":
            case "CHARACTER_LENGTH":
                return dialect.has(Dialect.Feature.SQL_LENGTH_NAMES)?Unit.CHARACTERS:null;
            case "OCTET_LENGTH": return dialect.has(Dialect.Feature.SQL_LENGTH_NAMES)?Unit.BYTES:null;
            case "LENGTHB": return dialect==Dialect.ORACLE || dialect==Dialect.MARIADB?Unit.BYTES:null;
            default: return null;
        }
    }

    boolean acceptsOriginal(String spelling,Dialect target) {
        boolean qualified=Token.matches(spelling,0,"pg_catalog.");
        if (qualified!=(target==Dialect.POSTGRESQL)) return false;
        Unit nativeUnit=localUnit(qualified?spelling.substring(11):spelling,target);
        return nativeUnit==unit && unit!=Unit.SESSION_DEPENDENT;
    }

    boolean preservesUnit(TextLength other) { return unit==other.unit; }

    String nativeName(Dialect target) { return nativeName(target,unit); }

    private static String nativeName(Dialect target,Unit selected) {
        boolean bytes=selected==Unit.BYTES;
        switch (target) {
            case SQLSERVER: return bytes?"DATALENGTH":"LEN";
            case MYSQL: case MARIADB: return bytes?"OCTET_LENGTH":"CHAR_LENGTH";
            case POSTGRESQL: return bytes?"pg_catalog.octet_length":"pg_catalog.length";
            default: return bytes?"LENGTHB":"LENGTH";
        }
    }

    static TextEdit edit(List<TextLength> values,SqlSyntax source,DialectProfile profile) throws SqlProblem {
        boolean requireBytes=false;
        if (profile.dialect==Dialect.SQLSERVER) {
            for (TextLength value:values) {
                if (value.unit==Unit.BYTES || value.variable && !unpaddedAscii(value.input) ||
                        !value.variable && !Objects.equals(value.number,count(value.input.knownText(),
                        Unit.CHARACTERS_WITHOUT_TRAILING_SPACES,profile,value.output.scale,value.name.start))) {
                    requireBytes=true;
                    break;
                }
            }
        }
        TextEdit common=null;
        boolean first=true;
        for (TextLength value:values) {
            TextEdit candidate=value.edit(source,profile,requireBytes);
            if (!first && (common==null?candidate!=null:candidate==null ||
                    !common.range.equals(candidate.range) || !common.replacement.equals(candidate.replacement)))
                throw new SqlProblem("TEXT_LENGTH_UNIT_TARGET_VALUE_REQUIRED",value.name.start);
            common=candidate;
            first=false;
        }
        return common;
    }

    private TextEdit edit(SqlSyntax source,DialectProfile profile,boolean requireBytes) throws SqlProblem {
        Dialect target=profile.dialect;
        Unit targetUnit=unit==Unit.BYTES && target!=Dialect.TIBERO &&
                (target==Dialect.SQLSERVER || profile.textWidth!=DialectProfile.TextWidth.UNCONFIRMED)
                ?Unit.BYTES:Unit.CHARACTERS;
        String original=name.in(source.sql);
        if (target==Dialect.SQLSERVER)
            targetUnit=requireBytes?Unit.BYTES:Unit.CHARACTERS_WITHOUT_TRAILING_SPACES;
        if (variable && (profile.textWidth!=input.type().textWidth &&
                (!(input instanceof TextValue) || ((TextValue)input).op!=TextValue.Op.BIND ||
                        profile.textWidth==DialectProfile.TextWidth.UNCONFIRMED) || !equivalent(unit,targetUnit,input) ||
                target==Dialect.TIBERO && !ascii(input)))
            throw new SqlProblem("TEXT_LENGTH_UNIT_TARGET_VALUE_REQUIRED",name.start);
        if (!variable && !Objects.equals(number,count(input.knownText(),targetUnit,profile,output.scale,name.start)))
            throw new SqlProblem("TEXT_LENGTH_UNIT_TARGET_VALUE_REQUIRED",name.start);
        if (unit==targetUnit && acceptsOriginal(original,target)) return null;
        String replacement=nativeName(target,targetUnit);
        if (Token.sameWord(original,replacement)) return null;
        replacement=FunctionContracts.builtinCase(original,replacement);
        return new TextEdit(name,original,replacement,Rule.TEXT_LENGTH.id);
    }

    private static BigDecimal count(String value,Unit unit,DialectProfile profile,int scale,int at) throws SqlProblem {
        if (value==null) return null;
        if (unit==Unit.SESSION_DEPENDENT) throw new SqlProblem("TEXT_LENGTH_UNIT_SESSION_REQUIRED",at);
        boolean confirmed=profile.textWidth!=DialectProfile.TextWidth.UNCONFIRMED;
        if (!confirmed && (unit==Unit.BYTES && profile.dialect!=Dialect.SQLSERVER ||
                value.codePoints().anyMatch(cp->cp>126)))
            throw new SqlProblem("TEXT_LENGTH_UNIT_CHARSET_REQUIRED",at);
        if (unit==Unit.CHARACTERS_WITHOUT_TRAILING_SPACES) {
            if (value.codePoints().anyMatch(Character::isSupplementaryCodePoint))
                throw new SqlProblem("TEXT_FUNCTION_CHARACTER_UNIT_REQUIRED",at);
            int end=value.length();
            while (end>0 && value.charAt(end-1)==' ') end--;
            return BigDecimal.valueOf(end).setScale(scale);
        }
        return BigDecimal.valueOf(TextValue.units(value,unit==Unit.BYTES)).setScale(scale);
    }

    @Override public String operationEvidence() { return "LENGTH_"+unit+"("+SqlType.evidence(input.type())+")"; }
    @Override public SqlType type() { return output; }
    @Override public boolean safeToRepeat() { return input.safeToRepeat(); }
    @Override public BigDecimal knownNumber() { return nullability()==Nullability.NOT_NULL?number:null; }
    @Override public NumericRange numericRange() { return range; }
    @Override public Nullability nullability() { return input.nullability(); }
    @Override public TypedValue nullPreservingInput() { return input; }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof TextLength)) return false;
        TextLength compared=(TextLength)other;
        return variable==compared.variable && (!variable || equivalent(unit,compared.unit,input) && equivalent(unit,compared.unit,compared.input)) &&
                (input instanceof TextValue?((TextValue)input).sameLengthInput(compared.input):input.sameValue(compared.input)) &&
                output.sameNumericDomain(compared.output) &&
                Objects.equals(range,compared.range) && Objects.equals(number,compared.number);
    }
}
