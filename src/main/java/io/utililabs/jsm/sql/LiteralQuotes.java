package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.DecodedOffsets;
import io.utililabs.jsm.source.Span;

/** Delimiters for string tokens already validated by the dialect lexer. */
final class LiteralQuotes {
    private LiteralQuotes() {}

    static String parsed(net.sf.jsqlparser.expression.StringValue literal,int at) throws SqlProblem {
        if (literal==null || literal.getValue()==null) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        return literal.getValue();
    }

    static boolean alternative(Token token,String sql,Dialect dialect) {
        if (token.kind!=Token.Kind.STRING) return false;
        char first=sql.charAt(token.span.start);
        return first=='"' && (dialect==Dialect.MYSQL || dialect==Dialect.MARIADB || dialect==Dialect.SQLSERVER) ||
                dialect==Dialect.ORACLE && (first=='q' || first=='Q') ||
                dialect==Dialect.POSTGRESQL && (first=='$' || first=='e' || first=='E' || first=='U' || first=='u');
    }

    private static String body(Span span,String sql,DialectProfile profile,String problem) throws SqlProblem {
        if (sql.charAt(span.start)=='"') {
            boolean escaped=profile.backslash==DialectProfile.Backslash.ESCAPE;
            if (!escaped && !literalBackslash(profile) && span.in(sql).indexOf('\\')>=0)
                throw new SqlProblem(problem,span.start);
            return quotedBody(span,sql,problem,escaped,null);
        }
        if (profile.dialect==Dialect.POSTGRESQL && Token.upper(sql.charAt(span.start))=='U') {
            if (!literalBackslash(profile)) throw new SqlProblem("ESCAPE_SESSION_REQUIRED",span.start);
            StringBuilder decoded=new StringBuilder();
            decodeUnicode(sql,span,'\\',null,decoded,problem);
            return decoded.toString();
        }
        Span raw=rawBody(span,sql,profile.dialect);
        return raw==null?quotedBody(span,sql,problem,true,null):raw.in(sql);
    }

    // Name checks are bounded by the expected spelling. Only string
    // values need a materialized copy.
    static boolean decodeUnicode(String sql,Span span,char escape,String expected,StringBuilder decoded,String problem)
            throws SqlProblem {
        int end=span.end-1,at=span.start+3,length=0;
        char quote=sql.charAt(end);
        boolean high=false;
        int checked=at;
        SqlSyntax.checkpoint(at);
        while (at<end) {
            if (at-checked>=4096) {
                SqlSyntax.checkpoint(at);
                checked=at;
            }
            int start=at,ch=sql.charAt(at++);
            if (ch==quote || ch==escape) {
                if (at<end && sql.charAt(at)==ch) at++;
                else {
                    if (ch==quote) throw new SqlProblem(problem,start);
                    int width=4;
                    if (at<end && sql.charAt(at)=='+') { at++; width=6; }
                    if (end-at<width) throw new SqlProblem(problem,start);
                    ch=0;
                    while (width-->0) {
                        char c=sql.charAt(at++);
                        int digit=Character.digit(c,16);
                        if (c>127 || digit<0) throw new SqlProblem(problem,start);
                        ch=ch*16+digit;
                    }
                }
            }
            if (ch==0 || !Character.isValidCodePoint(ch) || high!=(ch>=0xdc00 && ch<=0xdfff))
                throw new SqlProblem(problem,start);
            high=ch>=0xd800 && ch<=0xdbff;
            if (expected!=null) {
                // Literal UTF-16 and paired four-digit escapes arrive one
                // code unit at a time. A six-digit escape can supply both.
                if (length>=expected.length()) return false;
                int wanted=Character.isBmpCodePoint(ch)?expected.charAt(length):expected.codePointAt(length);
                if (ch!=wanted) return false;
            } else decoded.appendCodePoint(ch);
            length+=Character.charCount(ch);
        }
        if (high) throw new SqlProblem(problem,end);
        return expected==null || length==expected.length();
    }

    /** Exact interior of a validated delimiter literal, with no escape decoding. */
    static Span rawBody(Span span,String sql,Dialect dialect) {
        char first=sql.charAt(span.start);
        if (dialect==Dialect.ORACLE) {
            int q=span.start+((first=='N' || first=='n')?1:0);
            if (q+2>=span.end || Token.upper(sql.charAt(q))!='Q') return null;
            int width=Character.charCount(sql.codePointAt(q+2));
            return new Span(q+2+width,span.end-1-width);
        }
        if (first=='$' && dialect==Dialect.POSTGRESQL) {
            int width=sql.indexOf('$',span.start+1)-span.start+1;
            return new Span(span.start+width,span.end-width);
        }
        return null;
    }

    static String read(Token token,SqlSyntax syntax,String parsed,String problem) throws SqlProblem {
        if (token.kind!=Token.Kind.STRING || parsed==null) throw new SqlProblem(problem,token.span.start);
        if (alternative(token,syntax.sql,syntax.dialect)) {
            if (!parsed.equals(token.span.end-token.span.start==2?"":"0")) throw new SqlProblem(problem,token.span.start);
            return body(token.span,syntax.sql,syntax.profile,problem);
        }
        if (!token.span.in(syntax.sql).equals("'"+parsed+"'")) throw new SqlProblem(problem,token.span.start);
        return parsed.replace("''","'");
    }

    /** Optionally record decoded character boundaries in the enclosing SQL. */
    static String quotedBody(Span span,String sql,String problem,boolean escapes,int[] offsets) throws SqlProblem {
        StringBuilder value=new StringBuilder();
        DecodedOffsets map=offsets==null?null:new DecodedOffsets(span.start);
        appendQuoted(span,sql,problem,escapes,map,value);
        if (offsets!=null) {
            if (offsets.length<=value.length()) throw new SqlProblem(problem,span.start);
            for (int i=0;i<=value.length();i++) offsets[i]=map.start(i);
        }
        return value.toString();
    }

    static void appendQuoted(Span span,String sql,String problem,boolean escapes,DecodedOffsets offsets,
                             StringBuilder value) throws SqlProblem {
        if (span.end>sql.length() || span.end-span.start<2) throw new SqlProblem(problem,span.start);
        char quote=sql.charAt(span.end-1);
        int start=span.start+(sql.charAt(span.start)==quote?1:2);
        if (start>=span.end || sql.charAt(start-1)!=quote) throw new SqlProblem(problem,span.start);
        if (offsets!=null) offsets.start(value.length(),start);
        int checkpoint=start+4096;
        for (int i=start;i<span.end-1;i++) {
            if (i>=checkpoint) { SqlSyntax.checkpoint(i); checkpoint=i+4096; }
            int at=i;
            char c=sql.charAt(i);
            if (escapes && c=='\\') {
                // Decode only pairs whose meaning is fixed in this escape mode.
                // Keep the first source index for both characters of a decoded pair.
                if (++i>=span.end-1) throw new SqlProblem(problem,i-1);
                c=sql.charAt(i);
                if (c!=quote && c!='\\') throw new SqlProblem(problem,i-1);
            } else if (c==quote) {
                if (++i>=span.end-1 || sql.charAt(i)!=quote) throw new SqlProblem(problem,i-1);
            }
            value.append(c);
            if (offsets!=null && i!=at) offsets.start(value.length(),i+1);
        }
    }

    // A lexical boundary alone does not prove that "\n" is two characters.
    // These dialects have a session switch; never infer its value from the text.
    static boolean literalBackslash(DialectProfile profile) {
        switch (profile.dialect) {
            case POSTGRESQL: case MYSQL: case MARIADB:
                return profile.backslash==DialectProfile.Backslash.LITERAL;
            case ORACLE: case SQLSERVER: return true;
            default: return false;
        }
    }

    static boolean stableEscapes(Token token,String sql,DialectProfile from,DialectProfile to) {
        if (token.kind!=Token.Kind.STRING) return true;
        for (int i=token.span.start;i<token.span.end;i++) {
            if (sql.charAt(i)!='\\') continue;
            return sql.charAt(token.span.start)=='\'' && literalBackslash(from) && literalBackslash(to);
        }
        return true;
    }

    static void requirePortableText(String value,DialectProfile profile,boolean unicode,int at) throws SqlProblem {
        requirePortableText(value,profile,unicode,at,false);
    }

    static void requirePortableText(String value,DialectProfile profile,boolean unicode,int at,
                                    boolean decodedAlternative) throws SqlProblem {
        if (!BindContract.validText(value) || !decodedAlternative && value.indexOf('\\')>=0 && !literalBackslash(profile))
            throw new SqlProblem("TEXT_LITERAL_CONTRACT_REQUIRED",at);
        if (value.codePoints().anyMatch(cp->cp>126) && (!unicode ||
                profile.textWidth==DialectProfile.TextWidth.UNCONFIRMED ||
                profile.dialect==Dialect.TIBERO && value.codePoints().anyMatch(Character::isSupplementaryCodePoint)))
            throw new SqlProblem("TEXT_UNICODE_PROFILE_REQUIRED",at);
    }

    static String ordinary(String body) { return "'"+body.replace("'","''")+"'"; }
}
