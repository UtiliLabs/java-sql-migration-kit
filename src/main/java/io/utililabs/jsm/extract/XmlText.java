package io.utililabs.jsm.extract;

import io.utililabs.jsm.source.DecodedOffsets;

import io.utililabs.jsm.source.Span;

/** XML character data with a map to its physical characters, before SQL tokenization. */
final class XmlText {
    final String value;
    final String document;
    private final DecodedOffsets sourceOffsets;
    private final String decodedRoot;
    final boolean cdata;
    private final boolean xml11;
    final boolean appendStart;
    final String iteration;
    private final int base;

    XmlText(String xml, int start, int end, boolean cdata) {
        this(xml,start,end,cdata,false,false);
    }

    // XML 1.1 section 2.11. Character references are expanded after this step.
    static boolean extendedBreak(char c) {
        return c=='\u0085' || c=='\u2028';
    }

    XmlText(String xml,int start,int end,boolean cdata,boolean attribute,boolean xml11) {
        this.cdata = cdata;
        this.xml11 = xml11;
        this.document = xml;
        appendStart=true;
        iteration="";
        base=0;
        sourceOffsets=new DecodedOffsets(start);
        StringBuilder decoded=null;
        int run=start;
        int pos = start;
        while (pos < end) {
            if ((pos&4095)==0) io.utililabs.jsm.sql.SqlEngine.checkAnalysisCancellation();
            char c = xml.charAt(pos++);
            // XML normalizes literal whitespace before exposing an attribute.
            // A character reference to the same whitespace remains significant.
            if (c!='\r' && !(xml11 && extendedBreak(c)) && (c!='&' || cdata) && !(attribute && (c=='\n' || c=='\t'))) continue;
            if (decoded==null) decoded=new StringBuilder();
            decoded.append(xml,run,pos-1);
            if (c != '&') {
                if (c=='\r' && pos < end && (xml.charAt(pos)=='\n' || xml11 && xml.charAt(pos)=='\u0085')) pos++;
                decoded.append(attribute?' ':'\n');
            } else {
                int semi=pos;
                while (semi<end && xml.charAt(semi)!=';') {
                    if ((semi&4095)==0) io.utililabs.jsm.sql.SqlEngine.checkAnalysisCancellation();
                    semi++;
                }
                if (semi==end || semi==pos) throw new InvalidEntity(pos-1,false);
                int cp;
                if (xml.charAt(pos)=='#') cp=characterReference(xml,pos,semi,xml11);
                else if (semi-pos==2 && xml.startsWith("lt",pos)) cp='<';
                else if (semi-pos==2 && xml.startsWith("gt",pos)) cp='>';
                else if (semi-pos==3 && xml.startsWith("amp",pos)) cp='&';
                else if (semi-pos==4 && xml.startsWith("quot",pos)) cp='"';
                else if (semi-pos==4 && xml.startsWith("apos",pos)) cp='\'';
                else throw new InvalidEntity(pos-1,true);
                decoded.appendCodePoint(cp);
                pos = semi + 1;
            }
            run=pos;
            sourceOffsets.end(decoded.length(),pos);
        }
        value=decodedRoot=decoded==null?xml.substring(start,end):decoded.append(xml,run,end).toString();
    }

    static final class InvalidEntity extends IllegalArgumentException {
        private static final long serialVersionUID=1L;
        final int offset;
        InvalidEntity(int offset,boolean unresolved) {
            super(unresolved?"XML_ENTITY_UNRESOLVED":"XML_ENTITY_INVALID");
            this.offset=offset;
        }
    }

    private static int characterReference(String xml,int hash,int end,boolean xml11) {
        boolean hex=xml.startsWith("#x",hash);
        int start=hash+(hex?2:1),radix=hex?16:10,value=0;
        if (start==end) throw new InvalidEntity(hash-1,false);
        for (int i=start;i<end;i++) {
            if ((i&4095)==0) io.utililabs.jsm.sql.SqlEngine.checkAnalysisCancellation();
            char c=xml.charAt(i);
            int digit=c<128?Character.digit(c,radix):-1;
            if (digit<0 || value>(Character.MAX_CODE_POINT-digit)/radix)
                throw new InvalidEntity(hash-1,false);
            value=value*radix+digit;
        }
        if (!(value==9 || value==10 || value==13 || value>=(xml11?1:0x20) && value<=0xd7ff ||
                value>=0xe000 && value<=0xfffd || value>=0x10000))
            throw new InvalidEntity(hash-1,false);
        return value;
    }

    private XmlText(String text,XmlText origin,int offset,boolean appendStart,String iteration) {
        value=text;
        decodedRoot=origin==null?text:origin.decodedRoot;
        document=origin==null?null:origin.document;
        sourceOffsets=origin==null?null:origin.sourceOffsets;
        base=origin==null?0:origin.base+offset;
        cdata=origin!=null && origin.cdata;
        xml11=origin!=null && origin.xml11;
        this.appendStart=appendStart;
        this.iteration=iteration;
    }
    // Only a CDATA wrapper can intervene. Comments, processing instructions
    // and element boundaries keep independent candidate scopes.
    boolean adjacent(XmlText next) {
        if (document==null || document!=next.document) return false;
        String gap=(cdata?"]]>":"")+(next.cdata?"<![CDATA[":"");
        int end=diagnosticOffset(value.length());
        return next.diagnosticOffset(0)-end==gap.length() && document.startsWith(gap,end);
    }

    static XmlText generated(String text,boolean appendStart) { return new XmlText(text,null,0,appendStart,""); }
    boolean blank() {
        for (int i=0;i<value.length();i++) if (value.charAt(i)>' ') return false;
        return true;
    }

    XmlText slice(int start,int end,boolean appendStart) {
        return new XmlText(value.substring(start,end),this,start,appendStart,iteration);
    }
    XmlText inIteration(int loop,int index) {
        return document==null?this:new XmlText(value,this,0,appendStart,loop+"."+index+"/"+iteration);
    }

    boolean boundary(int offset) {
        return sourceOffsets!=null && offset>=0 && offset<=value.length() &&
                (base+offset==decodedRoot.length() || !Character.isLowSurrogate(decodedRoot.charAt(base+offset)));
    }

    int diagnosticOffset(int offset) {
        // Parser offsets can point at the second UTF-16 unit of a supplementary character.
        if (!boundary(offset)) {
            if (offset<=0 || offset>=value.length() || !Character.isLowSurrogate(value.charAt(offset)) ||
                    !boundary(offset-1)) throw new IllegalArgumentException("XML_SOURCE_POSITION_REQUIRED");
            offset--;
        }
        return sourceOffsets.start(base+offset);
    }

    int editStart(int index) {
        if (!boundary(index)) throw new IllegalArgumentException("XML_SURROGATE_BOUNDARY");
        return sourceOffsets.start(base+index);
    }

    int editEnd(int index) {
        if (!boundary(index)) throw new IllegalArgumentException("XML_SURROGATE_BOUNDARY");
        return sourceOffsets.end(base+index);
    }

    Span source(Span span) {
        return new Span(editStart(span.start),editEnd(span.end));
    }

    // Inspect both seams in the owning CDATA node, including text outside a
    // dynamic slice. A deletion can join two formerly separate delimiters.
    boolean closesCdata(int start,int end,String replacement) {
        if (!cdata) return false;
        if (replacement.contains("]]>")) return true;
        int first=base+start,last=base+end;
        String left=decodedRoot.substring(Math.max(0,first-2),first);
        String right=decodedRoot.substring(last,last+Math.min(2,decodedRoot.length()-last));
        if (replacement.length()<=2) return (left+replacement+right).contains("]]>");
        return (left+replacement.substring(0,2)).contains("]]>") ||
                (replacement.substring(replacement.length()-2)+right).contains("]]>");
    }

    String encode(String replacement) {
        if (cdata) {
            if (replacement.contains("]]>")) throw new IllegalArgumentException("CDATA_BOUNDARY_CHANGED");
            return replacement;
        }
        // Literal CR is normalized even in text nodes. XML 1.1 additionally
        // folds NEL and LS and allows restricted controls only as references.
        StringBuilder encoded=null;
        int run=0;
        for (int i=0;i<replacement.length();i++) {
            if ((i&4095)==0) io.utililabs.jsm.sql.SqlEngine.checkAnalysisCancellation();
            char c=replacement.charAt(i);
            String escape;
            if (c=='&') escape="&amp;";
            else if (c=='<') escape="&lt;";
            else if (c=='>') escape="&gt;";
            else if (c=='\r') escape="&#13;";
            else if (xml11 && (c>0 && c<32 && c!='\n' && c!='\t' ||
                    c>=127 && c<=159 || c=='\u2028')) escape="&#"+(int)c+";";
            else continue;
            if (encoded==null) encoded=new StringBuilder();
            encoded.append(replacement,run,i).append(escape);
            run=i+1;
        }
        return encoded==null?replacement:encoded.append(replacement,run,replacement.length()).toString();
    }
}
