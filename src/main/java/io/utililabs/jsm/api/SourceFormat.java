package io.utililabs.jsm.api;

import io.utililabs.jsm.internal.InputSnapshot;
import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;

import io.utililabs.jsm.source.RelativeGlob;
import io.utililabs.jsm.sql.ParameterStyle;
import java.util.*;

/** A file glob selects an extractor. Block markers are exact trimmed physical lines with an optional {id} field. */
public final class SourceFormat {
    final RelativeGlob files;
    final String kind, start, end;
    final List<String> keys;
    final ParameterStyle parameters;
    final String include;
    final Set<String> fragments;
    final Map<String,String> lineComments;
    private SourceFormat(String glob,String kind,String start,String end) {
        this(glob,kind,start,end,Collections.emptyList());
    }
    private SourceFormat(String glob,String kind,String start,String end,List<String> keys) {
        this(glob,kind,start,end,keys,null);
    }
    private SourceFormat(String glob,String kind,String start,String end,List<String> keys,ParameterStyle parameters) {
        this(glob,kind,start,end,keys,parameters,null,Collections.emptySet(),Collections.emptyMap());
    }
    private SourceFormat(String glob,String kind,String start,String end,List<String> keys,ParameterStyle parameters,
                         String include,Set<String> fragments,Map<String,String> lineComments) {
        this.keys=Collections.unmodifiableList(new ArrayList<>(keys));
        this.files=new RelativeGlob(glob);
        this.kind=kind; this.start=start; this.end=end;
        this.parameters=parameters;
        this.include=include;
        this.fragments=fragments;
        this.lineComments=lineComments;
        if (!lineComments.isEmpty()) io.utililabs.jsm.extract.QueryBlocks.validateComments(start,end,include,lineComments,parameters);
    }
    /**
     * Choose the delimiter and binding policy for this format.
     * @param style parameter rules distinct from block markers
     * @return a new format definition
     */
    public SourceFormat withParameterStyle(ParameterStyle style) {
        if (style==null) throw new InvalidInput("CUSTOM_PARAMETER_KIND_REQUIRED");
        style.requireDistinctMarker(start);
        style.requireDistinctMarker(end);
        if (include!=null) style.requireDistinctMarker(include);
        return new SourceFormat(files.pattern,kind,start,end,keys,style,include,fragments,lineComments);
    }
    /**
     * A reference occupies a complete physical line and names a fragment in this file.
     * @param marker reference marker template
     * @param ids declared fragment identifiers
     * @return a format with local references
     */
    public SourceFormat withFragments(String marker,List<String> ids) {
        if (!"blocks".equals(kind)) throw new InvalidInput("BLOCK_MARKER_CONFLICT");
        String issue="BLOCK_REFERENCE_FORMAT_REQUIRED";
        ids=InputSnapshot.list(ids,String.class,1024,issue,issue);
        io.utililabs.jsm.extract.QueryBlocks.validateReferences(start,end,marker,ids);
        if (parameters!=null) parameters.requireDistinctMarker(marker);
        return new SourceFormat(files.pattern,kind,start,end,keys,parameters,marker,
                Collections.unmodifiableSet(new TreeSet<>(ids)),lineComments);
    }
    /**
     * Whole-line container comments keyed by block ID, or '*' as a file default.
     * @param comments comment marker by block identifier
     * @return a format with scoped comments
     */
    public SourceFormat withLineComments(Map<String,String> comments) {
        String issue="BLOCK_COMMENT_FORMAT_REQUIRED";
        if (!"blocks".equals(kind)) throw new InvalidInput(issue);
        comments=InputSnapshot.map(comments,String.class,String.class,1024,issue);
        if (comments.isEmpty()) throw new InvalidInput(issue);
        io.utililabs.jsm.extract.QueryBlocks.validateComments(start,end,include,comments,parameters);
        return new SourceFormat(files.pattern,kind,start,end,keys,parameters,include,fragments,
                Collections.unmodifiableMap(new TreeMap<>(comments)));
    }
    /**
     * Treat a matching document as SQL.
     * @param glob root-relative file pattern
     * @return a SQL file definition
     */
    public static SourceFormat sql(String glob) { return new SourceFormat(glob,"sql",null,null); }
    /**
     * Select string values by dot-separated keys or array indexes. A single * selects one component.
     * @param glob file pattern
     * @param kind container kind
     * @param keys paths selecting SQL values
     * @return a structured file definition
     */
    public static SourceFormat values(String glob,String kind,List<String> keys) {
        String issue="Specify json, yaml, properties or xml and a nonempty key-paths list";
        if (!Arrays.asList("json","yaml","properties","xml").contains(kind) || keys==null) throw new InvalidInput(issue);
        keys=InputSnapshot.list(keys,String.class,256,"Invalid key path",issue);
        if (keys.isEmpty()) throw new InvalidInput(issue);
        for (String key:keys) {
            if (key==null || key.isEmpty() || key.length()>512) throw new InvalidInput("Invalid key path");
            String[] parts=key.split("\\.",-1);
            for (int i=0;i<parts.length;i++) {
                String part=parts[i];
                if (kind.equals("xml") && i>0 && i==parts.length-1 && part.startsWith("@")) {
                    if (part.equals("@xmlns") || part.startsWith("@xmlns:")) throw new InvalidInput("Invalid XML attribute");
                    part=part.substring(1);
                    if (part.equals("*")) throw new InvalidInput("Specify an XML attribute name");
                }
                if (part.equals("*")) continue;
                boolean valid=kind.equals("properties") ? !part.isEmpty() && part.indexOf('*')<0 &&
                        InputSnapshot.validSetting(part) : kind.equals("xml") ?
                        part.matches("[\\p{L}\\p{N}_-]+(?::[\\p{L}\\p{N}_-]+)?") :
                        part.matches("[\\p{L}\\p{N}_-]+");
                if (!valid) throw new InvalidInput("Invalid key path");
            }
        }
        return new SourceFormat(glob,kind,null,null,keys);
    }
    /**
     * Extract SQL between marker lines.
     * @param glob root-relative file pattern
     * @param start opening marker template with a query ID
     * @param end closing marker
     * @return a block format definition
     */
    public static SourceFormat blocks(String glob,String start,String end) {
        io.utililabs.jsm.extract.QueryBlocks.validateMarkers(start,end);
        return new SourceFormat(glob,"blocks",start,end);
    }
}
