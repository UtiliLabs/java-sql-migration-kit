package io.utililabs.jsm.extract;

import io.utililabs.jsm.sql.SqlEngine;
import io.utililabs.jsm.source.TextEdit;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.*;
import java.util.*;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.events.*;
import org.yaml.snakeyaml.nodes.NodeId;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.resolver.Resolver;

/** Ordered container events for independent comparison, with source spans for selected scalar values. */
final class StructuredDocument {
    final String text;
    final List<String> events = new ArrayList<>();
    final List<StructuredScalar> values = new ArrayList<>();
    final List<UnitPlan> rejected = new ArrayList<>();
    // Index each selector once. A wildcard consumes exactly one component,
    // and an XML attribute always requires an explicit final @name.
    static final class Selectors {
        private static final class Level {
            final Map<String,BitSet> literals=new HashMap<>();
            final BitSet wildcard=new BitSet(),terminal=new BitSet();
        }
        private final List<Level> levels=new ArrayList<>();
        private final int size;
        Selectors(List<String> keys) {
            size=keys.size();
            if (size>256) throw new Problem("STRUCTURED_LIMIT",0);
            int index=0;
            for (String key:keys) {
                if (key==null || key.isEmpty() || key.length()>512) throw new Problem("STRUCTURED_LIMIT",0);
                String[] parts=key.split("\\.",-1);
                for (int i=0;i<parts.length;i++) {
                    if (parts[i].isEmpty()) throw new Problem("STRUCTURED_PATH_NOT_FOUND",0);
                    if (i==levels.size()) levels.add(new Level());
                    Level level=levels.get(i);
                    if ("*".equals(parts[i])) level.wildcard.set(index);
                    else level.literals.computeIfAbsent(parts[i],ignored->new BitSet()).set(index);
                    if (i+1==parts.length) level.terminal.set(index);
                }
                index++;
            }
        }
        boolean isEmpty() { return size==0; }
    }
    private final Selectors selectors;
    private final BitSet candidates=new BitSet(),allowed=new BitSet();
    private final int[] matches;
    private final List<String> path = new ArrayList<>();
    private final int maxDepth;
    private int cursor, codePoint, nodes;
    private int protectedDepth=-1;

    static final class Problem extends RuntimeException {
        private static final long serialVersionUID=1L;
        final int offset;
        Problem(String code, int offset) { super(code); this.offset = offset; }
    }

    StructuredDocument(String text, String kind, Selectors selectors, int depth) {
        this.text = text;
        this.maxDepth = Math.min(256, depth);
        this.selectors=selectors;
        matches=new int[selectors.size];
        if (kind.equals("xml")) {
            xml();
        } else if (kind.equals("json")) {
            try (JsonReader reader = new JsonReader(SqlEngine.analysisReader(text))) {
                reader.setStrictness(Strictness.STRICT);
                reader.setNestingLimit(maxDepth + 1);
                json(reader);
                if (reader.peek() != JsonToken.END_DOCUMENT) throw problem("STRUCTURED_SYNTAX");
            } catch (java.util.concurrent.CancellationException cancelled) { throw cancelled; }
            catch (IOException | IllegalStateException ex) { throw problem("STRUCTURED_SYNTAX"); }
        } else if (kind.equals("properties")) {
            properties();
        } else {
            LoaderOptions options = new LoaderOptions();
            options.setCodePointLimit(text.length());
            try {
                Iterator<Event> stream = new Yaml(options).parse(SqlEngine.analysisReader(text)).iterator();
                Resolver resolver = new Resolver();
                while (stream.hasNext()) {
                    Event event = stream.next();
                    if (event instanceof DocumentStartEvent) {
                        events.add("document");
                        yaml(stream.next(), stream, resolver);
                        if (!(stream.next() instanceof DocumentEndEvent)) throw problem("STRUCTURED_SYNTAX");
                    }
                }
            } catch (YAMLException | NoSuchElementException | IllegalArgumentException ex) { throw problem("STRUCTURED_SYNTAX"); }
        }
    }

    private Problem problem(String code) { return new Problem(code, cursor); }

    private void xml() {
        try {
            MapperXml document=new MapperXml(text,maxDepth);
            List<List<XmlText>> selected=new ArrayList<>();
            Set<XmlText> attributes=Collections.newSetFromMap(new IdentityHashMap<>());
            Map<String,String> namespaces=new HashMap<>();
            int protectedEnd=0;
            for (MapperXml.Node element:document.customNodes()) {
                cursor=element.start;
                if (cursor<protectedEnd) continue;
                path.clear();
                for (MapperXml.Node parent=element;parent!=null;parent=parent.parent) {
                    if (path.size()>=maxDepth) throw problem("STRUCTURED_LIMIT");
                    path.add(parent.name);
                }
                Collections.reverse(path);
                node();
                if (selected()) {
                    if (!element.children.isEmpty() || !continuousText(element.texts)) {
                        rejected.add(new UnitPlan("xml-node@"+cursor,cursor,"XML_SQL_NODE_BOUNDARY_REQUIRED",Collections.emptyList(),"","",-1));
                        protectedEnd=element.end;
                        continue;
                    }
                    verifyNamespaces(namespaces,element);
                    selected.add(element.texts);
                }
                Map<String,io.utililabs.jsm.source.Span> ranges=null;
                for (String name:element.attributes.keySet()) {
                    String physical=element.sourceName(name);
                    path.add("@"+physical);
                    node();
                    boolean matched=selected(true);
                    path.remove(path.size()-1);
                    if (matched) {
                        verifyNamespaces(namespaces,element);
                        if (!physical.equals(name))
                            namespace(namespaces,physical,javax.xml.namespace.QName.valueOf(name).getNamespaceURI());
                        if (ranges==null) ranges=document.attributeRanges(element,null);
                        io.utililabs.jsm.source.Span range=ranges.get(physical);
                        if (range==null) throw problem("STRUCTURED_SOURCE_MAPPING_REQUIRED");
                        XmlText value=document.attributeText(range);
                        if (!value.value.equals(element.attributes.get(name))) {
                            rejected.add(new UnitPlan("xml-attribute@"+range.start,range.start,
                                    "STRUCTURED_SOURCE_MAPPING_REQUIRED",Collections.emptyList()));
                            continue;
                        }
                        selected.add(Collections.singletonList(value));
                        attributes.add(value);
                    }
                }
            }
            selected.sort(Comparator.comparingInt(parts->parts.get(0).diagnosticOffset(0)));
            cursor=0;
            for (List<XmlText> parts:selected) {
                SqlEngine.checkAnalysisCancellation();
                StructuredScalar scalar=new StructuredScalar(parts,attributes.contains(parts.get(0)),events.size()+1);
                if (scalar.start<cursor || scalar.end<scalar.start || scalar.end>text.length())
                    throw new Problem("STRUCTURED_SOURCE_MAPPING_REQUIRED",cursor);
                events.add(text.substring(cursor,scalar.start));
                events.add(scalar.value);
                for (XmlText part:parts) events.add(part.cdata?"CDATA":"TEXT");
                values.add(scalar);
                cursor=scalar.end;
            }
            events.add(text.substring(cursor));
        } catch (javax.xml.stream.XMLStreamException invalid) {
            throw new Problem(MapperXml.policyCode(invalid),MapperXml.policyOffset(invalid));
        }
    }

    private void verifyNamespaces(Map<String,String> namespaces,MapperXml.Node node) {
        for (;node!=null;node=node.parent) namespace(namespaces,node.name,node.namespace);
    }

    private void namespace(Map<String,String> namespaces,String name,String uri) {
        int colon=name.indexOf(':');
        String prefix=colon<0?"":name.substring(0,colon);
        // An unbound element prefix has a concrete empty namespace. It
        // cannot later acquire a URI in the same selected path.
        if (uri==null) uri="";
        String previous=namespaces.putIfAbsent(prefix,uri);
        if (previous!=null && !previous.equals(uri)) throw problem("XML_NAMESPACE_CONFLICT");
    }

    private boolean continuousText(List<XmlText> parts) {
        if (parts.isEmpty()) return false;
        for (int i=1;i<parts.size();i++) {
            if (!parts.get(i-1).adjacent(parts.get(i))) return false;
        }
        return true;
    }

    private void properties() {
        Set<String> seen = new HashSet<>();
        while (cursor < text.length()) {
            SqlEngine.checkAnalysisCancellation();
            while (cursor < text.length() && PropertyLine.space(text.charAt(cursor))) cursor++;
            int last = PropertyLine.end(text, cursor);
            if (cursor == last || text.charAt(cursor) == '#' || text.charAt(cursor) == '!') {
                cursor = PropertyLine.afterBreak(text, last);
                continue;
            }
            node();
            PropertyLine line = new PropertyLine(text, cursor, last);
            key(seen, line.key);
            checkUnicode(line.value);
            if (selectors.isEmpty() || propertySelected(line.key))
                values.add(new StructuredScalar(line, events.size()));
            events.add(line.value);
            cursor = line.next;
        }
        // Check the independently decoded Java view, including unselected keys and continuations.
        Properties runtime = new Properties();
        try { runtime.load(SqlEngine.analysisReader(text)); }
        catch (IOException | IllegalArgumentException invalid) { throw problem("STRUCTURED_SYNTAX"); }
        if (runtime.size() != seen.size()) throw problem("STRUCTURED_CONTRACT_MISMATCH");
        for (int i = 0; i < events.size(); i += 3)
            if (!events.get(i + 2).equals(runtime.getProperty(events.get(i + 1))))
                throw problem("STRUCTURED_CONTRACT_MISMATCH");
    }

    private boolean propertySelected(String name) {
        int start=0;
        for (int i=0;i<selectors.levels.size();i++) {
            int dot=name.indexOf('.',start);
            String part=dot<0?name.substring(start):name.substring(start,dot);
            if (!component(i,part,false)) return false;
            if (dot<0) return recordMatches(i);
            start=dot+1;
        }
        return false;
    }

    private boolean component(int index,String part,boolean attribute) {
        Selectors.Level level=selectors.levels.get(index);
        BitSet literal=level.literals.get(part);
        allowed.clear();
        if (literal!=null) allowed.or(literal);
        if (!attribute) allowed.or(level.wildcard);
        if (index==0) {
            candidates.clear();
            candidates.or(allowed);
        } else candidates.and(allowed);
        return !candidates.isEmpty();
    }

    private boolean recordMatches(int last) {
        candidates.and(selectors.levels.get(last).terminal);
        for (int i=candidates.nextSetBit(0);i>=0;i=candidates.nextSetBit(i+1)) matches[i]++;
        return !candidates.isEmpty();
    }

    private void node() {
        if ((nodes&255)==0) SqlEngine.checkAnalysisCancellation();
        if (++nodes > 131072 || path.size() > maxDepth) throw problem("STRUCTURED_LIMIT");
    }

    private boolean selected() {
        return selected(false);
    }

    private boolean selected(boolean attribute) {
        if (protectedDepth>=0 || path.isEmpty() || path.size()>selectors.levels.size()) return false;
        int last=path.size()-1;
        for (int i=0;i<=last;i++)
            if (!component(i,path.get(i),attribute && i==last)) return false;
        return recordMatches(last);
    }

    // Selectors may overlap or match only a subset of files in a glob. Verify
    // each selector independently and compare event positions, not byte offsets.
    boolean sameSelection(StructuredDocument target,List<TextEdit> edits) {
        if (!Arrays.equals(matches,target.matches) || values.size()!=target.values.size() ||
                rejected.size()!=target.rejected.size()) return false;
        // Equal decoded events alone cannot prove physical ownership. Match
        // both boundaries of each independently parsed scalar and all gaps.
        UnitPlan.Coverage coverage=new UnitPlan.Coverage(text,target.text,edits.iterator());
        for (int i=0;i<values.size();i++) {
            if ((i&255)==0) SqlEngine.checkAnalysisCancellation();
            StructuredScalar left=values.get(i),right=target.values.get(i);
            if (left.event!=right.event || left.style!=right.style ||
                    !coverage.match(left.start,left.end,right.start,right.end)) return false;
        }
        if (!coverage.complete()) return false;
        int next=0,delta=0;
        for (int i=0;i<rejected.size();i++) {
            if ((i&255)==0) SqlEngine.checkAnalysisCancellation();
            UnitPlan before=rejected.get(i),after=target.rejected.get(i);
            while (next<edits.size() && edits.get(next).range.end<=before.offset) {
                TextEdit edit=edits.get(next++);
                delta+=edit.replacement.length()-edit.original.length();
            }
            if (!before.diagnostic.equals(after.diagnostic) || before.offset+delta!=after.offset) return false;
        }
        return true;
    }

    private void container(String kind) {
        if (selected()) {
            rejectValue(cursor);
            protectedDepth=path.size();
        }
        events.add(kind);
    }

    private void endContainer() {
        if (path.size()==protectedDepth) protectedDepth=-1;
        events.add("end");
    }

    private void rejectValue(int start) {
        rejected.add(new UnitPlan("value@"+start,start,"STRUCTURED_STRING_REQUIRED",
                Collections.emptyList(),"","",-1));
    }

    private void key(Set<String> seen, String name) {
        checkUnicode(name);
        if (!seen.add(name)) throw problem("STRUCTURED_DUPLICATE_KEY");
        events.add("key");
        events.add(name);
    }

    // Escapes can introduce lone surrogates even in a well-formed UTF-8 document.
    private void checkUnicode(String decoded) {
        for (int i=0;i<decoded.length();i++) {
            if (i>=4096 && (i&4095)<2) SqlEngine.checkAnalysisCancellation();
            char c=decoded.charAt(i);
            if (!Character.isSurrogate(c)) continue;
            if (++i>=decoded.length() || !Character.isSurrogatePair(c,decoded.charAt(i)))
                throw problem("STRUCTURED_SYNTAX");
        }
    }

    private void scalar(String type, String value, char style, int start, int end, boolean string) {
        if (string) checkUnicode(value);
        events.add(type + style);
        boolean match = selected();
        if (match && !string) rejectValue(start);
        if (string && (match || selectors.isEmpty()))
            values.add(new StructuredScalar(value, style, start, end, events.size()));
        events.add(value);
    }

    // Gson validates JSON grammar. This cursor records the original spelling of the token just consumed.
    private int nextToken() {
        while (cursor < text.length() && " \r\n\t,:".indexOf(text.charAt(cursor)) >= 0) cursor++;
        return cursor;
    }

    private void quotedEnd() {
        cursor++;
        while (cursor < text.length()) {
            if (cursor>=4096 && (cursor&4095)<2) SqlEngine.checkAnalysisCancellation();
            char c = text.charAt(cursor++);
            if (c == '"') return;
            if (c == '\\') cursor++;
        }
        throw problem("STRUCTURED_SYNTAX");
    }

    private void json(JsonReader reader) throws IOException {
        node();
        int start = nextToken();
        switch (reader.peek()) {
            case BEGIN_OBJECT:
                container("map");
                reader.beginObject();
                cursor++;
                Set<String> seen = new HashSet<>();
                while (reader.hasNext()) {
                    nextToken();
                    String name = reader.nextName();
                    key(seen, name);
                    quotedEnd();
                    path.add(name);
                    json(reader);
                    path.remove(path.size() - 1);
                }
                reader.endObject();
                break;
            case BEGIN_ARRAY:
                container("sequence");
                reader.beginArray();
                cursor++;
                for (int i = 0; reader.hasNext(); i++) {
                    path.add(Integer.toString(i));
                    json(reader);
                    path.remove(path.size() - 1);
                }
                reader.endArray();
                break;
            case STRING:
                String value = reader.nextString();
                quotedEnd();
                scalar("string", value, '"', start, cursor, true);
                return;
            case NUMBER: case BOOLEAN: case NULL:
                String type = reader.peek().name();
                reader.skipValue();
                while (cursor < text.length() && ",]} \t\r\n".indexOf(text.charAt(cursor)) < 0) cursor++;
                scalar(type, text.substring(start, cursor), ' ', start, cursor, false);
                return;
            default: throw problem("STRUCTURED_SYNTAX");
        }
        nextToken();
        cursor++;
        endContainer();
    }

    // SnakeYAML marks count Unicode code points. All JSM source spans count UTF-16 code units.
    private int mark(int index) {
        if (index<codePoint || index-codePoint>text.length()-cursor) throw problem("STRUCTURED_SYNTAX");
        while (codePoint<index) {
            if (cursor>=text.length()) throw problem("STRUCTURED_SYNTAX");
            if ((codePoint&4095)==0) SqlEngine.checkAnalysisCancellation();
            cursor+=Character.charCount(text.codePointAt(cursor));
            codePoint++;
        }
        return cursor;
    }

    private void yaml(Event event, Iterator<Event> stream, Resolver resolver) {
        int start = mark(event.getStartMark().getIndex());
        node();
        if (!(event instanceof NodeEvent) || event instanceof AliasEvent || ((NodeEvent) event).getAnchor() != null)
            throw problem("STRUCTURED_SHARED_VALUE");
        if (event instanceof ScalarEvent) {
            ScalarEvent scalar = (ScalarEvent) event;
            if (scalar.getTag() != null) throw problem("STRUCTURED_EXPLICIT_TAG");
            Tag type = resolver.resolve(NodeId.scalar, scalar.getValue(), scalar.isPlain());
            Character style = scalar.getScalarStyle().getChar();
            scalar(type.getValue(), scalar.getValue(), style == null ? ' ' : style,
                    start, mark(event.getEndMark().getIndex()), Tag.STR.equals(type));
            return;
        }
        if (!(event instanceof CollectionStartEvent) || ((CollectionStartEvent) event).getTag() != null)
            throw problem("STRUCTURED_EXPLICIT_TAG");
        boolean map = event instanceof MappingStartEvent;
        container(map ? "map" : "sequence");
        Set<String> seen = map ? new HashSet<>() : Collections.emptySet();
        for (int i = 0; ; i++) {
            Event child = stream.next();
            if (child instanceof CollectionEndEvent) break;
            String name;
            if (map) {
                mark(child.getStartMark().getIndex());
                if (!(child instanceof ScalarEvent)) throw problem("STRUCTURED_STRING_KEY_REQUIRED");
                ScalarEvent field = (ScalarEvent) child;
                name = field.getValue();
                if (field.getAnchor() != null || field.getTag() != null ||
                        !Tag.STR.equals(resolver.resolve(NodeId.scalar, name, field.isPlain())))
                    throw problem("STRUCTURED_STRING_KEY_REQUIRED");
                key(seen, name);
                child = stream.next();
            } else name = Integer.toString(i);
            path.add(name);
            yaml(child, stream, resolver);
            path.remove(path.size() - 1);
        }
        endContainer();
    }
}
