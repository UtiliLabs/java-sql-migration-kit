package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;

public final class Token {
    public enum Kind {
        SPACE, WORD, NUMBER, STRING, IDENTIFIER, COMMENT, HINT, EXECUTABLE_COMMENT, EXECUTABLE_BOUNDARY,
        BIND, SUBSTITUTION, CUSTOM_BIND, CUSTOM_SUBSTITUTION, CUSTOM_ESCAPED, QUESTION, JDBC_OPERATOR, VARIABLE, SYMBOL
    }

    public final Kind kind;
    public final Span span;

    Token(Kind kind, int start, int end) {
        this.kind = kind;
        this.span = new Span(start, end);
    }

    // SQL grammar words are ASCII. Unicode case folding belongs to identifier
    // resolution and must never turn a different spelling into a command.
    static char upper(char c) {
        return c>='a' && c<='z'?(char)(c-32):c;
    }

    static boolean sameWord(String text,String expected) {
        return text!=null && expected!=null && text.length()==expected.length() && matches(text,0,expected);
    }

    static boolean matches(String text,int start,String expected) {
        if (start<0 || start>text.length()-expected.length()) return false;
        for (int i=0;i<expected.length();i++)
            if (upper(text.charAt(start+i))!=upper(expected.charAt(i))) return false;
        return true;
    }

    // Only for generated grammar words. Never pass user identifiers, binds or literals.
    static String styleKeywords(String original,String generated) {
        int start=0;
        while (start<original.length() && !letter(original.charAt(start))) start++;
        if (start==original.length()) return generated;
        boolean title=original.charAt(start)<'a';
        int end=start+1;
        while (end<original.length() && letter(original.charAt(end))) {
            if (original.charAt(end)<'a') return generated;
            end++;
        }
        if (!title) return generated.toLowerCase(java.util.Locale.ROOT);
        if (end==start+1) return generated;
        StringBuilder result=new StringBuilder(generated.length());
        boolean initial=true;
        for (int i=0;i<generated.length();i++) {
            char c=generated.charAt(i);
            result.append(initial?c:Character.toLowerCase(c));
            initial=!letter(c) && c!='_';
        }
        return result.toString();
    }

    private static boolean letter(char c) {
        return c>='A' && c<='Z' || c>='a' && c<='z';
    }

    static String keyword(String raw) {
        for (int i=0;i<raw.length();i++) if (raw.charAt(i)>127) return raw;
        return raw.toUpperCase(java.util.Locale.ROOT);
    }

    boolean inactiveComment(String sql,DialectProfile profile) {
        return kind==Kind.COMMENT || kind==Kind.EXECUTABLE_COMMENT &&
                profile.comment(span.in(sql))==DialectProfile.Execution.INACTIVE;
    }

    boolean trivia() { return kind == Kind.SPACE || kind == Kind.COMMENT; }
}
