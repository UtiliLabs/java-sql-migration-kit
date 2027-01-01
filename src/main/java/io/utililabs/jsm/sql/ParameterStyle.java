package io.utililabs.jsm.sql;

import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;

import io.utililabs.jsm.internal.InputSnapshot;
import java.nio.charset.StandardCharsets;
import java.sql.JDBCType;
import java.util.*;

/** A container-declared parameter envelope. No user-supplied regex or SQL expression is evaluated. */
public final class ParameterStyle {
    private final String prefix,suffix,kind,escape;
    private final Map<String,JDBCType> types;

    public ParameterStyle(String prefix,String suffix,String kind,String escape,Map<String,JDBCType> types) {
        boolean single=prefix!=null && prefix.matches("[@!%^&~=]{1,3}\\{") && "}".equals(suffix);
        boolean doubled=prefix!=null && prefix.matches("[@!%^&~=]{0,3}\\{\\{") && "}}".equals(suffix);
        if (!single && !doubled)
            throw new InvalidInput("CUSTOM_PARAMETER_DELIMITER_CONFLICT");
        if (!"named-bind".equals(kind) && !"substitution".equals(kind))
            throw new InvalidInput("CUSTOM_PARAMETER_KIND_REQUIRED");
        if (escape!=null && !"\\".equals(escape)) throw new InvalidInput("CUSTOM_PARAMETER_ESCAPE_REQUIRED");
        String issue="CUSTOM_PARAMETER_TYPE_REQUIRED";
        Map<String,JDBCType> slots=InputSnapshot.map(types,String.class,JDBCType.class,
                "substitution".equals(kind)?0:256,issue);
        for (String key:slots.keySet()) if (!name(key)) throw new InvalidInput(issue);
        this.prefix=prefix; this.suffix=suffix; this.kind=kind; this.escape=escape;
        this.types=Collections.unmodifiableMap(new TreeMap<>(slots));
    }

    private static boolean name(String raw) {
        return raw!=null && raw.length()<=128 && propertyPath(raw,true);
    }

    /** Flat scan even for untrusted paths with thousands of dotted segments. */
    public static boolean propertyPath(String raw) {
        return propertyPath(raw,false);
    }

    // Literal array positions are part of the configured binding identity.
    // Never evaluate the contents or extend framework expression grammars.
    private static boolean propertyPath(String raw,boolean custom) {
        if (raw==null) return false;
        boolean first=true;
        for (int i=0;i<raw.length();i++) {
            char c=raw.charAt(i);
            if (custom && c=='[' && !first) {
                int start=++i;
                while (i<raw.length() && raw.charAt(i)>='0' && raw.charAt(i)<='9') i++;
                if (i==start || i==raw.length() || raw.charAt(i)!=']' ||
                        i+1<raw.length() && raw.charAt(i+1)!='.' && raw.charAt(i+1)!='[') return false;
            } else if (c=='.' && !first) first=true;
            else if (c=='_' || c>='a' && c<='z' || c>='A' && c<='Z' ||
                    !first && c>='0' && c<='9') first=false;
            else if (custom && c>127) {
                // The declared key and SQL spelling are compared verbatim. No
                // normalization, case folding, invisible controls or expression syntax.
                int cp=raw.codePointAt(i);
                if (!Character.isLetter(cp) &&
                        (first || Character.getType(cp)!=Character.NON_SPACING_MARK &&
                                Character.getType(cp)!=Character.COMBINING_SPACING_MARK)) return false;
                i+=Character.charCount(cp)-1;
                first=false;
            } else return false;
        }
        return !first;
    }

    boolean starts(String sql,int at) { return sql.startsWith(prefix,at); }
    boolean escaped(String sql,int at) { return escape!=null && sql.startsWith(escape,at) && starts(sql,at+escape.length()); }

    int end(String sql,int at,boolean escaped) throws SqlProblem {
        int start=at+(escaped?escape.length():0)+prefix.length();
        int end=start;
        while (end<sql.length() && end-start<=128) {
            char c=sql.charAt(end);
            if (c=='\n' || c=='\r' || c==';') break;
            if (sql.startsWith(suffix,end)) {
                if (!name(sql.substring(start,end))) throw new SqlProblem("CUSTOM_PARAMETER_NAME_REQUIRED",at);
                return end+suffix.length();
            }
            end++;
        }
        throw new SqlProblem("CUSTOM_PARAMETER_BOUNDARY_REQUIRED",at);
    }

    // Called only for an active envelope. A delimiter inside quoted text or
    // an inactive comment must never be mistaken for a parameter conflict.
    void checkDelimiter(String text,int start,int end,String delimiter) throws SqlProblem {
        if (delimiter==null || ";".equals(delimiter)) return;
        for (int i=start;i<end;i++)
            if (text.startsWith(delimiter,i))
                throw new SqlProblem("CUSTOM_PARAMETER_DELIMITER_CONFLICT",i);
    }

    /** A marker line must not silently win over an active or escaped parameter. */
    public void requireDistinctMarker(String marker) {
        if (marker==null) return;
        // IDs cannot contain delimiters. Only the literal parts of the template can introduce a prefix.
        marker=marker.replace("{id}","id");
        for (int i=0;i<marker.length();i++) {
            if (starts(marker,i) || escaped(marker,i)) throw new InvalidInput("BLOCK_PARAMETER_CONFLICT");
        }
    }

    boolean substitution() { return kind.equals("substitution"); }

    String key(Token token,String sql) {
        return sql.substring(token.span.start+prefix.length(),token.span.end-suffix.length());
    }

    JDBCType type(Token token,String sql) throws SqlProblem {
        String name=key(token,sql);
        JDBCType type=types.get(name);
        if (type==null)
            throw new SqlProblem("CUSTOM_PARAMETER_TYPE_REQUIRED",token.span.start,
                    io.utililabs.jsm.source.ContentHash.hash(name.getBytes(StandardCharsets.UTF_8)));
        return type;
    }

    public String fingerprint() {
        return io.utililabs.jsm.source.ContentHash.hash(
                (prefix+"\n"+suffix+"\n"+kind+"\n"+Objects.toString(escape,"")+"\n"+types).getBytes(StandardCharsets.UTF_8));
    }
}
