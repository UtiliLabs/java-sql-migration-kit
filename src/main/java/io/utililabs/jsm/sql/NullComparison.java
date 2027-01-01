package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.*;
import java.util.*;

/** NULL-safe comparison with independent prefix, operator and suffix coordinates. */
final class NullComparison {
    enum Style { DISTINCT, SPACESHIP, DECODE }
    final Condition equality;
    final boolean negated;
    final Style style;
    final Span prefix,operator,suffix;

    NullComparison(Condition equality,boolean negated,Style style,Span prefix,Span operator,Span suffix) {
        this.equality=equality; this.negated=negated; this.style=style;
        this.prefix=prefix; this.operator=operator; this.suffix=suffix;
    }

    private static boolean supportsDistinct(DialectProfile profile) {
        return DialectGrammar.Production.DISTINCT_PREDICATE.accepts(profile);
    }

    static Style style(DialectProfile profile,int at) throws SqlProblem {
        switch (profile.dialect) {
            case MYSQL: case MARIADB: return Style.SPACESHIP;
            case POSTGRESQL: return Style.DISTINCT;
            case SQLSERVER:
                if (supportsDistinct(profile)) return Style.DISTINCT;
                break;
            case ORACLE: return Style.DECODE;
            case TIBERO:
                if (profile.baselineFamily()) return Style.DECODE;
                break;
            default: break;
        }
        throw new SqlProblem("NULL_COMPARISON_PROFILE_REQUIRED",at);
    }

    Condition condition() {
        if (!negated) return equality;
        if (equality.op==Condition.Op.EQ) return Condition.test(Condition.Op.NE,equality.left,equality.right);
        return Condition.logical(Condition.Op.NOT,equality,null);
    }

    boolean directComparison(DialectProfile target) {
        if (equality.op!=Condition.Op.EQ) return false;
        if (target.dialect==Dialect.SQLSERVER)
            return !supportsDistinct(target);
        return style!=Style.DECODE && (target.dialect==Dialect.ORACLE || target.dialect==Dialect.TIBERO);
    }

    void lower(SqlSyntax syntax,DialectProfile target,List<TextEdit> edits) throws SqlProblem {
        if (directComparison(target)) {
            change(syntax,prefix,"",edits);
            change(syntax,operator,negated?"<>":"=",edits);
            change(syntax,suffix,"",edits);
            return;
        }
        Style destination=style(target,operator.start);
        if (style==destination) return;
        String leading="",infix,trailing="";
        switch (destination) {
            case DISTINCT:
                infix=negated?"IS DISTINCT FROM":"IS NOT DISTINCT FROM";
                // Add a separator only where the edited token would touch an operand.
                if (needsSeparator(syntax.sql,operator.start-1)) infix=" "+infix;
                if (needsSeparator(syntax.sql,operator.end)) infix+=" ";
                break;
            case SPACESHIP:
                infix="<=>";
                if (negated) { leading="NOT ("; trailing=")"; }
                break;
            case DECODE:
                leading="DECODE("; infix=","; trailing=negated?", 1, 0) = 0":", 1, 0) = 1";
                if (wordEdge(syntax.sql,suffix.end)) trailing+=" ";
                break;
            default: throw new IllegalStateException("Unknown comparison style");
        }
        change(syntax,prefix,leading,edits);
        change(syntax,operator,infix,edits);
        change(syntax,suffix,trailing,edits);
    }

    static boolean needsSeparator(String sql,int at) {
        return at>=0 && at<sql.length() && !Character.isWhitespace(sql.charAt(at));
    }

    static boolean wordEdge(String sql,int at) {
        if (at<0 || at>=sql.length()) return false;
        char c=sql.charAt(at);
        return Character.isLetterOrDigit(c) || c=='_' || c=='$' || c=='#';
    }

    private static void change(SqlSyntax syntax,Span range,String replacement,List<TextEdit> edits) throws SqlProblem {
        String original=range.in(syntax.sql);
        if (original.equals(replacement)) return;
        if (!original.matches("[0-9A-Za-z!<=>(), \\t]*"))
            throw new SqlProblem("NULL_COMPARISON_TRIVIA_REQUIRED",range.start);
        edits.add(new TextEdit(range,original,replacement,Rule.NULL_COMPARISON.id));
    }
}
