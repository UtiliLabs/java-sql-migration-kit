package io.utililabs.jsm.extract;

import io.utililabs.jsm.source.DecodedOffsets;

import com.google.gson.JsonPrimitive;
import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;

/** Maps decoded scalar characters back to the original spelling, including escapes and block indentation. */
final class StructuredScalar {
    final String value;
    final char style;
    final int start, end, event;
    private final PropertyLine property;
    private final TemplatePaths.PathText xml;

    StructuredScalar(String value, char style, int start, int end, int event) {
        this.value = value;
        this.style = style;
        this.start = start;
        this.end = end;
        this.event = event;
        this.property = null;
        this.xml = null;
    }

    StructuredScalar(PropertyLine line, int event) {
        this.xml = null;
        this.value = line.value;
        this.property = line;
        this.start = line.start;
        this.end = line.end;
        this.style = 'p';
        this.event = event;
    }

    StructuredScalar(java.util.List<XmlText> parts,boolean attribute,int event) {
        XmlText first=parts.get(0),last=parts.get(parts.size()-1);
        java.util.List<XmlText> contiguous=new java.util.ArrayList<>(parts.size());
        for (XmlText part:parts) contiguous.add(part.slice(0,part.value.length(),false));
        this.xml=new TemplatePaths.PathText(contiguous,first.document);
        property=null;
        value=xml.sql;
        start=first.diagnosticOffset(0);
        end=last.diagnosticOffset(last.value.length());
        style=attribute?'a':'x';
        this.event=event;
    }

    final class Coordinates {
        private final String source;
        private final int body;
        private final DecodedOffsets offsets;
        private int mappedLength;
        private boolean complete = true;

        Coordinates(String source) {
            this.source = source;
            int first = start, last = end;
            if (style == '"' || style == '\'') { first++; last--; }
            if (style == '|' || style == '>') {
                while (first < last && "\r\n\u0085\u2028\u2029".indexOf(source.charAt(first)) < 0) first++;
            }
            body = first;
            if (property!=null) {
                offsets=property.offsets;
                return;
            }
            if (xml!=null || last - first == value.length() && source.startsWith(value, first)) {
                offsets=null;
                return;
            }
            offsets=new DecodedOffsets(body);
            int decoded = 0, raw = first;
            while (decoded < value.length() && raw < last) {
                if ((decoded&4095)==0) io.utililabs.jsm.sql.SqlEngine.checkAnalysisCancellation();
                int begin = raw;
                char c = source.charAt(raw++);
                int cp = c;
                if (style == '"' && c == '\\' && raw < last) {
                    char escape = source.charAt(raw++);
                    if ("\r\n\u0085\u2028\u2029".indexOf(escape)>=0) {
                        if (escape=='\r' && raw<last && source.charAt(raw)=='\n') raw++;
                        while (raw<last && (source.charAt(raw)==' ' || source.charAt(raw)=='\t')) raw++;
                        continue;
                    }
                    int digits = escape == 'u' ? 4 : escape == 'U' ? 8 : escape == 'x' ? 2 : 0;
                    if (digits > 0) {
                        if (last - raw < digits) break;
                        cp = 0;
                        for (int i = 0; i < digits; i++) {
                            int digit = Character.digit(source.charAt(raw++), 16);
                            if (digit < 0 || cp > Character.MAX_CODE_POINT / 16) { complete = false; return; }
                            cp = cp * 16 + digit;
                        }
                    } else {
                        int i = "0abtnvfre \"/\\N_LP".indexOf(escape);
                        if (i < 0) break;
                        cp = "\0\7\b\t\n\13\f\r\33 \"/\\\u0085\u00a0\u2028\u2029".charAt(i);
                    }
                } else if (style == '\'' && c == '\'' && raw < last && source.charAt(raw) == '\'') {
                    raw++;
                } else if ((Character.isWhitespace(c) || c=='\u0085') && c != value.charAt(decoded)) {
                    // A physical line break may fold to a space, and indentation may disappear.
                    if (!Character.isWhitespace(value.charAt(decoded))) continue;
                    cp = value.charAt(decoded);
                }
                if (!Character.isValidCodePoint(cp) || value.codePointAt(decoded) != cp &&
                        !(cp <= Character.MAX_VALUE && value.charAt(decoded) == cp)) break;
                offsets.start(decoded,begin);
                decoded+=Character.charCount(cp);
                offsets.end(decoded,raw);
                mappedLength=decoded;
            }
            complete = decoded == value.length();
        }

        int position(int index) {
            if (index<0 || index>value.length()) return start;
            if (xml!=null) return xml.original(index,index==value.length()?end:start);
            if (offsets==null) return body+index;
            // Diagnostics can still point into a proven prefix. Never use
            // partial coordinates to authorize an edit of the scalar.
            if (!complete && index>=mappedLength) return mappedLength==0?body:offsets.end(mappedLength);
            return index<value.length()?offsets.start(index):index==0?body:offsets.end(index);
        }

        TextEdit translate(TextEdit edit) {
            if (!complete || !boundary(edit.range.start) || !boundary(edit.range.end))
                throw new StructuredDocument.Problem("STRUCTURED_SOURCE_MAPPING_REQUIRED",position(edit.range.start));
            if (xml!=null) {
                try {
                    return xml.originalEdit(edit,source,style=='a');
                } catch (TemplatePaths.Unresolved invalid) {
                    throw new StructuredDocument.Problem(invalid.getMessage(),position(invalid.offset));
                }
            }
            int first=edit.range.start,last=edit.range.end;
            if (last-first!=edit.original.length() || !value.startsWith(edit.original,first))
                throw new StructuredDocument.Problem("STRUCTURED_SOURCE_MAPPING_REQUIRED",position(first));
            int a=position(first),b=first==last?a:endOf(last-1);
            Span span=new Span(a,b);
            String changed=edit.replacement;
            if (offsets==null) {
                requireOneLine(a,b);
                return edit.remap(span,span.in(source),encode(changed,first));
            }

            return UnitPlan.encodedLines(edit,source,span,span.in(source),i->position(first+i),i->endOf(first+i-1),
                    (index,begin,end,text)->{
                        requireOneLine(begin,end);
                        return encode(text,first+index);
                    });
        }

        private String encode(String replacement,int offset) {
            if (property!=null) return PropertyLine.escape(replacement,offset==0);
            if (style=='"') {
                String quoted=new JsonPrimitive(replacement).toString();
                return quoted.substring(1,quoted.length()-1);
            }
            return style=='\''?replacement.replace("'","''"):replacement;
        }

        private boolean boundary(int i) {
            return i>=0 && i<=value.length() && (i==0 || i==value.length() ||
                    !Character.isSurrogatePair(value.charAt(i-1),value.charAt(i)));
        }

        private int endOf(int i) { return offsets==null?body+i+1:offsets.end(i+1); }

        private void requireOneLine(int a, int b) {
            int at=firstBreak(a,b);
            if (at!=b) throw new StructuredDocument.Problem("STRUCTURED_CONTINUATION_REVIEW",at);
        }

        private int firstBreak(int a,int b) {
            for (int i = a; i < b; i++) {
                char c = source.charAt(i);
                if (c == '\r' || c == '\n' || property==null && (c=='\u0085' || c=='\u2028' || c=='\u2029'))
                    return i;
            }
            return b;
        }
    }
}
