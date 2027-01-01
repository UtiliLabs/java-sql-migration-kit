package io.utililabs.jsm.extract;

import io.utililabs.jsm.source.DecodedOffsets;

/** One Java properties logical line with physical offsets for its decoded key and value. */
final class PropertyLine {
    final int start, next, end;
    final String key, value;
    final DecodedOffsets offsets;

    static boolean space(char c) { return c == ' ' || c == '\t' || c == '\f'; }
    static int end(String text, int pos) {
        while (pos < text.length() && text.charAt(pos) != '\n' && text.charAt(pos) != '\r') {
            if ((pos&4095)==4095) io.utililabs.jsm.sql.SqlEngine.checkAnalysisCancellation();
            pos++;
        }
        return pos;
    }
    static int afterBreak(String text, int pos) {
        if (pos < text.length() && text.charAt(pos) == '\r') pos++;
        if (pos < text.length() && text.charAt(pos) == '\n') pos++;
        return pos;
    }
    private static boolean continued(String text, int first, int last) {
        int p = last;
        while (p > first && text.charAt(p - 1) == '\\') p--;
        return ((last - p) & 1) != 0;
    }

    // Only infer a properties host from an unambiguous sequence of assignments.
    // Plain values need no extra decoding, so keep those on the raw discovery path.
    static boolean encodedAssignments(String text) {
        if (text.indexOf('\\')<0 || text.indexOf('=')<0) return false;
        boolean encoded=false,continuation=false;
        for (int pos=0;pos<text.length();) {
            io.utililabs.jsm.sql.SqlEngine.checkAnalysisCancellation();
            int last=end(text,pos),first=pos;
            pos=afterBreak(text,last);
            while (first<last && space(text.charAt(first))) first++;
            if (!continuation) {
                if (first==last || text.charAt(first)=='#' || text.charAt(first)=='!') continue;
                int cursor=first,scanned=0;
                while (cursor<last) {
                    if ((++scanned&4095)==0) io.utililabs.jsm.sql.SqlEngine.checkAnalysisCancellation();
                    char c=text.charAt(cursor);
                    if (c=='\\' && cursor+1<last) {
                        char escaped=text.charAt(cursor+1);
                        // Only consume unmistakable key escapes. In particular,
                        // an escaped '=' cannot terminate this key. Decoding and
                        // duplicate detection remain the structured reader's job.
                        if (escaped=='u' || escaped==':' || escaped=='=' || escaped=='#' ||
                                escaped=='!' || space(escaped)) {
                            encoded=true;
                            cursor+=2;
                            continue;
                        }
                    }
                    if (!Character.isLetterOrDigit(c) && c!='_' && c!='-' && c!='.') break;
                    cursor++;
                }
                if (cursor==first) return false;
                while (cursor<last && space(text.charAt(cursor))) cursor++;
                if (cursor==last || text.charAt(cursor)!='=') return false;
                first=cursor+1;
            }
            continuation=continued(text,first,last);
            if (continuation) encoded=true;
            for (int i=first;!encoded && i+1<last;i++)
                if (text.charAt(i)=='\\' && text.charAt(i+1)=='u') encoded=true;
        }
        return encoded && !continuation;
    }

    PropertyLine(String source, int start, int last) {
        String logical;
        int first = start;
        StringBuilder joined = null;
        DecodedOffsets physical=new DecodedOffsets(start);
        while (true) {
            boolean more = continued(source, first, last);
            int stop = more ? last - 1 : last;
            if (joined == null && !more) {
                logical = source.substring(first, last);
                next = afterBreak(source, last);
                break;
            }
            if (joined == null) joined = new StringBuilder();
            physical.start(joined.length(),first);
            joined.append(source, first, stop);
            int following = afterBreak(source, last);
            if (!more || following == source.length()) {
                physical.start(joined.length(),stop);
                logical = joined.toString();
                next = following;
                break;
            }
            first = following;
            while (first < source.length() && space(source.charAt(first))) first++;
            last = end(source, first);
        }
        int keyEnd = 0, scanned=0;
        while (keyEnd < logical.length()) {
            if ((++scanned&4095)==0) io.utililabs.jsm.sql.SqlEngine.checkAnalysisCancellation();
            char c = logical.charAt(keyEnd);
            if (c=='\\' && keyEnd+1==logical.length()) throw invalid(physical.start(keyEnd));
            if (c == '=' || c == ':' || space(c)) break;
            keyEnd += c == '\\' ? 2 : 1;
        }
        int i = keyEnd;
        while (i < logical.length() && space(logical.charAt(i))) i++;
        if (i < logical.length() && (logical.charAt(i) == '=' || logical.charAt(i) == ':')) i++;
        while (i < logical.length() && space(logical.charAt(i))) i++;
        this.start=physical.start(i);
        end=physical.start(logical.length());
        key=decode(logical,0,keyEnd,physical,null);
        offsets=new DecodedOffsets(this.start);
        value=decode(logical,i,logical.length(),physical,offsets);
    }

    private static String decode(String logical,int begin,int limit,DecodedOffsets physical,DecodedOffsets decoded) {
        StringBuilder result = new StringBuilder(limit - begin);
        for (int i=begin,scanned=0; i<limit;) {
            if ((scanned++&4095)==0) io.utililabs.jsm.sql.SqlEngine.checkAnalysisCancellation();
            int token = i;
            char c = logical.charAt(i++);
            if (c == '\\') {
                if (i == limit) throw invalid(physical.start(token));
                c = logical.charAt(i++);
                switch (c) {
                    case 'u':
                        if (limit - i < 4) throw invalid(physical.start(token));
                        int code = 0;
                        for (int j = 0; j < 4; j++) {
                            int digit = "0123456789abcdefABCDEF".indexOf(logical.charAt(i++));
                            if (digit < 0) throw invalid(physical.start(token));
                            code = code * 16 + (digit < 16 ? digit : digit - 6);
                        }
                        c = (char) code;
                        break;
                    case 't': c = '\t'; break;
                    case 'r': c = '\r'; break;
                    case 'n': c = '\n'; break;
                    case 'f': c = '\f'; break;
                    default: break;
                }
            }
            if (decoded!=null) {
                decoded.start(result.length(),physical.start(token));
                decoded.end(result.length()+1,physical.start(i-1)+1);
            }
            result.append(c);
        }
        return result.toString();
    }

    private static StructuredDocument.Problem invalid(int index) {
        return new StructuredDocument.Problem("STRUCTURED_PROPERTY_ESCAPE", index);
    }

    static String escape(String replacement, boolean first) {
        StringBuilder out = new StringBuilder(replacement.length());
        for (int i = 0; i < replacement.length(); i++) {
            char c = replacement.charAt(i);
            switch (c) {
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\f': out.append("\\f"); break;
                case '\t': out.append("\\t"); break;
                case ' ': if (first && i == 0) out.append('\\'); out.append(c); break;
                default: out.append(c);
            }
        }
        return out.toString();
    }
}
