package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** The removal character and side belong to the value contract, separate from the call grammar. */
final class TextTrim {
    enum Side {
        BOTH(""), LEADING("LTRIM"), TRAILING("RTRIM");
        final String function;
        Side(String function) { this.function=function; }
    }

    static final class Spec {
        final Side side;
        final char character;

        Spec(Side side,char character) { this.side=side; this.character=character; }
        @Override public boolean equals(Object value) {
            return value instanceof Spec && side==((Spec)value).side && character==((Spec)value).character;
        }
        @Override public int hashCode() { return Objects.hash(side,character); }
    }

    final Spec spec;
    final TextValue result;
    final Span name;
    final Span side,character,from;
    final boolean directionalFunction;

    TextTrim(Spec spec,TextValue result,Span name,Span side,Span character,Span from,boolean directionalFunction) {
        this.spec=spec;
        this.result=result;
        this.name=name;
        this.side=side;
        this.character=character;
        this.from=from;
        this.directionalFunction=directionalFunction;
    }

    static Side directional(Dialect dialect,String name) {
        for (Side side:new Side[]{Side.LEADING,Side.TRAILING})
            if (Token.sameWord(directionalName(dialect,side),name)) return side;
        return null;
    }

    private static String directionalName(Dialect dialect,Side side) {
        return dialect==Dialect.POSTGRESQL?"pg_catalog."+side.function.toLowerCase(Locale.ROOT):side.function;
    }

    List<TextEdit> edits(SqlSyntax source,DialectProfile destination) throws SqlProblem {
        String original=name.in(source.sql);
        if (directionalFunction) {
            String desired=directionalName(destination.dialect,spec.side);
            if (Token.sameWord(original,desired)) return Collections.emptyList();
            return Collections.singletonList(edit(source,name,FunctionContracts.builtinCase(original,desired)));
        }
        if (destination.dialect!=Dialect.SQLSERVER) return Collections.emptyList();
        List<TextEdit> result=new ArrayList<>();
        if (spec.side!=Side.BOTH) {
            if (spec.character!=' ') throw new SqlProblem("TEXT_TRIM_TARGET_DIRECTION_REQUIRED",name.start);
            result.add(edit(source,name,FunctionContracts.builtinCase(original,spec.side.function)));
            if (character!=null) result.add(edit(source,character,""));
            if (from!=null) result.add(edit(source,from,""));
        } else {
            if (from!=null && character==null) result.add(edit(source,from,""));
        }
        if (side!=null) result.add(edit(source,side,""));
        return result;
    }

    private static TextEdit edit(SqlSyntax source,Span span,String value) {
        return new TextEdit(span,span.in(source.sql),value,Rule.STRING_TRIM.id);
    }
}
