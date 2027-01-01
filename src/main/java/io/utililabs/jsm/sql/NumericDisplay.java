package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.*;

/** Explicit numeric locale evidence and the owned ranges needed to spell it in a target dialect. */
final class NumericDisplay {
    static final String DECIMAL_REPLACEMENT=", '.', ',')";
    static final class Value {
        final TypedValue input;
        final NumericRange numbers;
        final boolean bound;
        final String mask;
        final NumericFormat format;
        final char point;

        final List<TextValue> maskInputs;
        Value(TypedValue input,NumericFormat format,char point,List<TextValue> maskInputs,boolean bound,NumericRange numbers) {
            this.numbers=numbers;
            this.format=format;
            this.bound=bound;
            this.input=input; this.mask=format.mask; this.point=point; this.maskInputs=maskInputs;
        }
        NumericRange digitWidths(boolean leadingTrim) {
            if (numbers==null || numbers.min.signum()<0 || !format.fill && !leadingTrim) return null;
            for (NumericFormat.Part part:format.parts) switch (part.kind) {
                case ZERO: case OPTIONAL_DIGIT: case FILL_MODE: break;
                default: return null;
            }
            NumericRange lengths=widths(leadingTrim?TextTrim.Side.LEADING:null);
            return lengths.min.signum()>0?lengths:null;
        }

        boolean trailingSign() { return format.trailing; }

        // checkedDomain has already proved that every input fits without rounding.
        // A trailing sign or brackets cannot be parsed as a leading sign.
        // Only nonnegative inputs with both edges stripped lose those slots.
        NumericRange parsedRange(boolean leadingTrim,boolean trailingTrim,SqlType result,
                                 DialectProfile profile,int at) throws SqlProblem {
            int fraction=format.mandatoryFraction+format.optionalFraction;
            boolean signRemains=format.trailing && (!leadingTrim || !trailingTrim || numbers==null || numbers.min.signum()<0);
            if (format.currency || format.scientific || format.grouped || signRemains || !format.fill && !leadingTrim ||
                    format.integerSlots>38 || fraction>38 || fraction>0 && result.integer!=null)
                throw new SqlProblem("NUMERIC_TEXT_VALUE_REQUIRED",at);
            if (fraction>0 && (point!='.' || !NumericParse.decimalPoint(profile)))
                throw new SqlProblem("NUMERIC_TEXT_LOCALE_REQUIRED",at);
            NumericRange domain=NumericRange.projected(input);
            if (domain==null) domain=NumericRange.declared(input.type());
            if (!domain.fits(result)) throw new SqlProblem("NUMERIC_TEXT_ROUNDING_OR_RANGE_REQUIRED",at);
            return domain;
        }
        // Optional digits pad on the left. The implicit sign is adjacent to
        // the first digit, while MI reserves its position on the right.
        NumericRange widths(TextTrim.Side side) {
            return format.widths(numbers,side);
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Value)) return false;
            Value value=(Value)other;
            return bound==value.bound && TypedValue.sameResult(input,value.input) && mask.equals(value.mask) &&
                    point==value.point && maskInputs.equals(value.maskInputs);
        }
        @Override public int hashCode() { return Objects.hash(bound,mask,point,maskInputs); }
    }

    final Span call,mask,localeArgument,localeLiteral;
    final String fixedMask;
    final char point;
    final int maskEnd;
    final TextValue display;

    NumericDisplay(Span call,Span mask,int maskEnd,Span localeArgument,Span localeLiteral,String fixedMask,char point,TextValue display) {
        this.display=display;
        this.maskEnd=maskEnd;
        this.call=call; this.mask=mask; this.localeArgument=localeArgument; this.localeLiteral=localeLiteral;
        this.fixedMask=fixedMask; this.point=point;
    }

    static char exponentMarker(Dialect dialect) {
        return dialect==Dialect.POSTGRESQL?'e':dialect==Dialect.ORACLE?'E':0;
    }

    static String exponentSuffix(Dialect target) {
        return target==Dialect.POSTGRESQL?", 'e', 'E')":target==Dialect.ORACLE?", 'E', 'e')":null;
    }

    boolean currency() { return fixedMask.startsWith("FM$"); }

    String targetCurrency(Dialect target) {
        return target==Dialect.POSTGRESQL?"FM\"$\""+fixedMask.substring(3):fixedMask;
    }

    boolean exponent() { return fixedMask.endsWith("EEEE"); }

    static final String SWAP_SEPARATORS=", '.,', ',.')";

    static String swapFunction(Dialect target) {
        switch (target) {
            case POSTGRESQL: return "pg_catalog.translate";
            case ORACLE: return "TRANSLATE";
            default: return null;
        }
    }

    static String localized(String rendered) {
        StringBuilder out=new StringBuilder(rendered.length());
        for (int i=0;i<rendered.length();i++) {
            char c=rendered.charAt(i);
            out.append(c=='.'?',':c==','?'.':c);
        }
        return out.toString();
    }

    static String replacementFunction(Dialect target) {
        switch (target) {
            case POSTGRESQL: return "pg_catalog.replace";
            case ORACLE: case TIBERO: return "REPLACE";
            default: return null;
        }
    }

    List<TextEdit> edits(SqlSyntax source,Dialect target) throws SqlProblem {
        if (source.dialect==target) return Collections.emptyList();
        if (currency()) {
            if (mask==null) throw new SqlProblem("NUMERIC_FORMAT_LOCALE_REQUIRED",call.start);
            return Collections.singletonList(new TextEdit(mask,mask.in(source.sql),"'"+targetCurrency(target)+"'",Rule.NUMERIC_LOCALE.id));
        }
        if (exponent()) {
            String suffix=exponentSuffix(target);
            if (suffix==null) throw new SqlProblem("NUMERIC_EXPONENT_RENDERING_REQUIRED",call.start);
            return Arrays.asList(new TextEdit(new Span(call.start,call.start),"",replacementFunction(target)+"(",Rule.NUMERIC_LOCALE.id),
                    new TextEdit(new Span(call.end,call.end),"",suffix,Rule.NUMERIC_LOCALE.id));
        }
        if (localeArgument==null) return Collections.emptyList();
        List<TextEdit> edits=new ArrayList<>();
        if (mask!=null) {
            String current=mask.in(source.sql),replacement="'"+fixedMask+"'";
            if (!current.equals(replacement)) edits.add(new TextEdit(mask,current,replacement,Rule.NUMERIC_LOCALE.id));
        }
        edits.add(new TextEdit(localeArgument,localeArgument.in(source.sql),"",Rule.NUMERIC_LOCALE.id));
        boolean swap=fixedMask.indexOf(',')>=0;
        if (point==',' && (swap || fixedMask.indexOf('.')>=0)) {
            String function=swap?swapFunction(target):replacementFunction(target);
            if (function==null) throw new SqlProblem("NUMERIC_FORMAT_TARGET_REQUIRED",call.start);
            edits.add(new TextEdit(new Span(call.start,call.start),"",function+"(",Rule.NUMERIC_LOCALE.id));
            edits.add(new TextEdit(new Span(call.end,call.end),"",swap?SWAP_SEPARATORS:DECIMAL_REPLACEMENT,Rule.NUMERIC_LOCALE.id));
        }
        return edits;
    }
}
