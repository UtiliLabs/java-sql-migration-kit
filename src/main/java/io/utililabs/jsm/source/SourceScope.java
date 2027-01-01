package io.utililabs.jsm.source;

import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;

import io.utililabs.jsm.internal.InputSnapshot;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.BooleanSupplier;

/** The same canonical roots name discovered files and resolve entries during plan replay. */
public final class SourceScope {
    private static final Set<String> PROTECTED=new HashSet<>(Arrays.asList(".git",".svn",".jsm",".qa"));
    private static final Set<String> SKIPPED=new HashSet<>(Arrays.asList(".gradle",".idea","target","build","out","node_modules"));
    public final List<String> sources, references;
    public final List<Root> roots;
    public final boolean multiple;
    private final Set<Path> explicit;
    private final Map<Path,Root> directorySelections=new HashMap<>();
    private final Map<String,Root> byId=new HashMap<>();

    public SourceScope(Collection<Path> work, Collection<Path> readOnly) throws IOException {
        this(work,readOnly,Collections.emptyList());
    }
    public SourceScope(Collection<Path> work, Collection<Path> readOnly,List<RelativeGlob> exclusions) throws IOException {
        this(work,readOnly,exclusions,Integer.MAX_VALUE);
    }
    public SourceScope(Collection<Path> work, Collection<Path> readOnly,List<RelativeGlob> exclusions,int maxDepth) throws IOException {
        this(work,readOnly,exclusions,maxDepth,()->false);
    }

    public SourceScope(Collection<Path> work,Collection<Path> readOnly,List<RelativeGlob> exclusions,
                       int maxDepth,BooleanSupplier cancelled) throws IOException {
        this(work,readOnly,exclusions,maxDepth,cancelled,null);
    }

    /** Discovery can report foreign providers by selection position. Write
     * preflight and replay use the strict constructor and never skip roots.
     * @param work selected work paths
     * @param readOnly reference paths
     * @param exclusions source exclusions
     * @param maxDepth maximum directory depth
     * @param cancelled cancellation signal
     * @param rejected non-local selection labels, or null for strict validation
     * @throws IOException if inventory cannot be constructed
     */
    public SourceScope(Collection<Path> work,Collection<Path> readOnly,List<RelativeGlob> exclusions,
                       int maxDepth,BooleanSupplier cancelled,List<String> rejected) throws IOException {
        exclusions=InputSnapshot.list(exclusions,RelativeGlob.class,"SOURCE_EXCLUSIONS_INVALID");
        Map<Path,BasicFileAttributes> observed=new HashMap<>();
        Map<Path,String> inputs=validated(work,observed,cancelled,rejected,"source");
        Map<Path,String> refs=validated(readOnly,observed,cancelled,rejected,"reference");
        conflicts(inputs,refs,cancelled);
        conflicts(refs,inputs,cancelled);
        sources = strings(inputs.keySet());
        references = strings(refs.keySet());
        multiple = inputs.size() > 1 || !refs.isEmpty() || (rejected!=null && !rejected.isEmpty());
        explicit=new HashSet<>(inputs.keySet());
        explicit.addAll(refs.keySet());
        List<Root> result = new ArrayList<>();
        add(result, inputs, false,exclusions,maxDepth,observed,cancelled);
        add(result, refs, true,exclusions,maxDepth,observed,cancelled);
        for (Root root:result) {
            byId.put(root.id,root);
            if (root.problem.isEmpty() && root.identity.isDirectory()) directorySelections.put(root.input,root);
        }
        roots = Collections.unmodifiableList(result);
    }

    private static void checkpoint(BooleanSupplier cancelled,int position) throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted() || (position&63)==0 && cancelled.getAsBoolean())
            throw new InterruptedIOException("CANCELLED");
    }

    private static void conflicts(Map<Path,String> paths,Map<Path,String> other,BooleanSupplier cancelled)
            throws InterruptedIOException {
        if (other.isEmpty()) return;
        int position=0;
        for (Path path:paths.keySet()) {
            checkpoint(cancelled,++position);
            for (Path ancestor=path;ancestor!=null;ancestor=ancestor.getParent()) if (other.containsKey(ancestor)) {
                paths.put(path,"SOURCE_AUTHORITY_CONFLICT");
                other.put(ancestor,"SOURCE_AUTHORITY_CONFLICT");
            }
        }
    }

    private static Map<Path,String> validated(Collection<Path> paths,Map<Path,BasicFileAttributes> observed,
                                              BooleanSupplier cancelled,List<String> rejected,
                                              String role) throws InterruptedIOException {
        Map<Path,String> result = new TreeMap<>();
        int position=0;
        for (Path requested : InputSnapshot.list(paths,Path.class,"SOURCE_PATH_REQUIRED")) {
            checkpoint(cancelled,++position);
            if (requested==null) throw new InvalidInput("SOURCE_PATH_REQUIRED");
            if (requested.getFileSystem()!=FileSystems.getDefault()) {
                if (rejected==null) throw new InvalidInput("LOCAL_PATH_REQUIRED");
                rejected.add("<"+role+"-"+position+">");
                continue;
            }
            if (requested.toString().trim().isEmpty()) throw new InvalidInput("SOURCE_PATH_REQUIRED");
            Path supplied=requested.toAbsolutePath();
            Path absolute=supplied.normalize();
            // Never skip an alternate spelling through a discarded component:
            // a symlink before ".." must veto even an already observed root.
            if (supplied.equals(absolute) && result.containsKey(absolute)) continue;
            if (!FileInput.local(absolute)) {
                result.put(absolute,"LOCAL_PATH_REQUIRED");
                continue;
            }
            String issue="";
            try {
                if (FileInput.linkedParent(supplied)) {
                    result.put(absolute,"SOURCE_LINK");
                    continue;
                }
                BasicFileAttributes attr=Files.readAttributes(absolute,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                if (attr.isSymbolicLink() || attr.isOther() || !absolute.toRealPath().equals(absolute)) issue="SOURCE_LINK";
                else if (!attr.isDirectory() && !attr.isRegularFile()) issue="NON_REGULAR_FILE";
                else observed.putIfAbsent(absolute,attr);
            } catch (InterruptedIOException stopped) { throw stopped; }
            catch (NoSuchFileException | NotDirectoryException ex) { issue="SOURCE_NOT_FOUND"; }
            catch (IOException | SecurityException ex) { issue=FileInput.readFailure(ex); }
            if (!issue.isEmpty() || !result.containsKey(absolute)) result.put(absolute,issue);
        }
        return result;
    }

    private static List<String> strings(Collection<Path> paths) {
        List<String> result = new ArrayList<>();
        for (Path path : paths) result.add(path.toString());
        return Collections.unmodifiableList(result);
    }

    private static final String UUID_PATTERN="[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}";
    private static final java.util.regex.Pattern GENERATED=java.util.regex.Pattern.compile(
            "(?:[.]jsm-export-|write-)"+UUID_PATTERN+"|[.]jsm-"+UUID_PATTERN+"[.]tmp|[.]"+UUID_PATTERN+
            "[.]part|(?:application|verification|recovery)-"+UUID_PATTERN+"[.]json");

    /** Check both lexical and resolved authority before creating any run files.
     * A missing reference still reserves its declared path. */
    public static boolean inReferenceScope(Path destination,Collection<Path> references) throws IOException {
        return new Destination(destination,false).conflicts(references,false);
    }

    /** A new tree can create a missing input as one of its descendants.
     * Existing work directories may contain a separate report directory;
     * an exported source tree must remain outside all work directories. */
    public static boolean outputConflict(Path destination,Collection<Path> work,Collection<Path> references,
                                         boolean export,Path... schemas) throws IOException {
        Destination output=new Destination(destination,true);
        if (output.conflicts(references,false) || output.conflicts(work,!export)) return true;
        if (schemas==null) throw new IOException("SOURCE_PATH_REQUIRED");
        for (Path schema:schemas) if (schema!=null && output.intersects(schema,false)) return true;
        return false;
    }

    // Both the requested output and a reserved input may have a missing suffix.
    // Resolve the existing prefix without enumerating siblings or creating files.
    private static Path physical(Path path) throws IOException {
        Path parent=path;
        while (parent!=null && Files.notExists(parent,LinkOption.NOFOLLOW_LINKS)) parent=parent.getParent();
        if (parent==null) throw new IOException("SOURCE_ATTRIBUTES_UNCONFIRMED");
        return parent.toRealPath().resolve(parent.relativize(path));
    }

    private static final class Destination {
        final Path path,real;
        final boolean tree;

        Destination(Path destination,boolean tree) throws IOException {
            this.tree=tree;
            path=absolute(destination);
            real=physical(path);
        }

        private static Path absolute(Path value) throws IOException {
            if (!FileInput.local(value) || value.toString().trim().isEmpty()) throw new IOException("LOCAL_PATH_REQUIRED");
            return FileInput.checkedAbsolute(value);
        }

        boolean conflicts(Collection<Path> roots,boolean allowDirectory) throws IOException {
            if (roots==null) return false; // Optional CLI scopes are absent until configured.
            List<Path> checked;
            try { checked=InputSnapshot.list(roots,Path.class,"SOURCE_PATH_REQUIRED"); }
            catch (IllegalArgumentException invalid) { throw new IOException("SOURCE_PATH_REQUIRED"); }
            for (Path root:checked) if (intersects(root,allowDirectory)) return true;
            return false;
        }

        boolean intersects(Path root,boolean allowDirectory) throws IOException {
            Path declared=absolute(root);
            boolean directory=allowDirectory && Files.isDirectory(declared,LinkOption.NOFOLLOW_LINKS);
            return overlaps(path,declared,directory) || overlaps(real,physical(declared),directory);
        }

        private boolean overlaps(Path output,Path declared,boolean directory) {
            return tree && declared.startsWith(output) || !directory && output.startsWith(declared);
        }
    }

    /** Necessary provider capabilities, not a guarantee of writability or
     * an authorization to apply. Actual moves repeat this on the held stream. */
    public static boolean replacementProvider(Path parent,DirectoryStream<Path> stream) throws IOException {
        return WindowsFiles.supports(parent) || stream instanceof SecureDirectoryStream && Files.getFileStore(parent).supportsFileAttributeView("posix");
    }

    public static boolean protectedName(Path path) {
        Path leaf=path.getFileName();
        if (leaf==null) return false;
        String name=leaf.toString().toLowerCase(Locale.ROOT);
        return PROTECTED.contains(name) || name.length()>=36 && GENERATED.matcher(name).matches();
    }

    public static boolean skippedDirectory(Path dir) {
        Path leaf=dir.getFileName();
        if (leaf==null) return false;
        String name=leaf.toString().toLowerCase(Locale.ROOT);
        return protectedName(dir) || SKIPPED.contains(name);
    }

    public boolean explicitlyRequested(Path file) { return explicit.contains(file); }

    /** At maxDepth the walker delivers a directory as a file. Only an independently
     * admitted root with the same authority and original identity covers that subtree. */
    public boolean coveredDirectory(Root parent,Path path,BasicFileAttributes attributes) {
        Root selected=directorySelections.get(path);
        return selected!=null && selected!=parent && selected.reference==parent.reference &&
                selected.matchesInput(attributes);
    }

    private void add(List<Root> roots,Map<Path,String> paths,boolean reference,List<RelativeGlob> exclusions,int maxDepth,
                     Map<Path,BasicFileAttributes> observed,BooleanSupplier cancelled) throws InterruptedIOException {
        int position=0;
        Map<Path,Root> top = new HashMap<>();
        int next=0;
        for (Map.Entry<Path,String> entry:paths.entrySet()) {
            checkpoint(cancelled,++position);
            Path path=entry.getKey();
            String problem=entry.getValue();
            BasicFileAttributes identity=observed.get(path);
            if (problem.isEmpty() && identity==null) problem="SOURCE_IDENTITY_UNAVAILABLE";
            if (problem.isEmpty()) for (Path part:path)
                if (protectedName(part)) { problem="SOURCE_PROTECTED_PATH"; break; }
            Root enclosing=null;
            if (problem.isEmpty()) {
                Path parent=path.getParent();
                while (parent!=null && !top.containsKey(parent)) parent=parent.getParent();
                if (parent!=null) enclosing=top.get(parent);
                if (parent!=null) {
                    boolean defaultExcluded=false;
                    for (Path dir=path;!dir.equals(parent);dir=dir.getParent()) {
                        if (!dir.equals(path) || identity.isDirectory())
                            defaultExcluded|=skippedDirectory(dir);
                        if (enclosing.excluded(dir,exclusions)) { problem="SOURCE_EXCLUDED_BY_RULE"; break; }
                    }
                    int depth=parent.relativize(path).getNameCount();
                    if (problem.isEmpty() && !defaultExcluded && depth<=maxDepth &&
                            (depth<maxDepth || !identity.isDirectory())) continue;
                }
            }
            String id = (reference ? "ref-" : "work-") + (++next);
            Root root=new Root(id,path,reference,multiple,problem,identity,enclosing);
            if (problem.isEmpty()) top.put(path,root);
            roots.add(root);
        }
    }

    public static final class Root {
        public final String id,problem;
        public final Path input;
        public final boolean reference;
        private final Path base;
        private final String prefix;
        private final BasicFileAttributes identity;
        private final Root enclosing;
        Root(String id,Path input,boolean reference,boolean qualified,String problem,BasicFileAttributes identity,Root enclosing) {
            this.enclosing=enclosing;
            this.identity=identity;
            this.id=id;
            this.problem=problem;
            this.input=input;
            this.reference=reference;
            base=input.getParent()==null || problem.isEmpty() && identity!=null && identity.isDirectory()?input:input.getParent();
            prefix=qualified?id+"/":"";
        }
        /** A file selection cannot become a recursive selection during discovery. */
        public boolean matchesInput(BasicFileAttributes current) {
            return identity!=null && current!=null && !current.isSymbolicLink() && !current.isOther() &&
                    identity.isDirectory()==current.isDirectory() && identity.isRegularFile()==current.isRegularFile() &&
                    Objects.equals(identity.fileKey(),current.fileKey()) &&
                    identity.creationTime().equals(current.creationTime()) &&
                    (identity.isDirectory() || identity.size()==current.size() &&
                            identity.lastModifiedTime().equals(current.lastModifiedTime()));
        }
        // An explicitly selected subtree can restore a default skip, but cannot
        // erase a user exclusion by changing the base of a relative path.
        public boolean excluded(Path path,List<RelativeGlob> rules) {
            return !rules.isEmpty() && excluded(path,relative(path),rules);
        }
        public boolean excluded(Path path,String relative,List<RelativeGlob> rules) {
            if (rules.isEmpty()) return false;
            for (Root root=this;root!=null;root=root.enclosing) {
                if (root!=this) relative=root.relative(path);
                for (RelativeGlob rule:rules) if (rule.matches(relative)) return true;
            }
            return false;
        }

        public String relative(Path path) { return base.relativize(path).toString().replace(File.separatorChar,'/'); }
        public String key(Path path) { return prefix+relative(path); }
        public boolean contains(Path path) { return input.equals(base)?path.startsWith(input):path.equals(input); }
        // A lossy filesystem decoding could give two files the same plan key.
        public boolean representable(Path path) {
            try {
                return path.equals(path.getFileSystem().getPath(path.toString())) && path.equals(resolve(key(path)));
            } catch (InvalidPathException invalid) {
                return false;
            }
        }
        private Path resolve(String key) {
            if (!key.startsWith(prefix)) return null;
            Path path;
            try { path=base.resolve(key.substring(prefix.length())).normalize(); }
            catch (InvalidPathException invalid) { return null; }
            return contains(path) && key(path).equals(key)?path:null;
        }
    }

    public Path resolveWork(String key) {
        return resolve(key,false);
    }
    public Path resolveInput(String key) { return resolve(key,true); }
    private Path resolve(String key,boolean referencesAllowed) {
        Root root=byId.get(rootId(key));
        if (root==null || root.reference && !referencesAllowed || !root.problem.isEmpty()) return null;
        return root.resolve(key);
    }

    /** A single root has no prefix, even if a subdirectory resembles a generated root ID. */
    public String rootId(String key) {
        if (key==null || key.isEmpty() || roots.isEmpty()) return "";
        if (!multiple) return roots.get(0).id;
        int slash=key.indexOf('/');
        String id=slash<0?key:key.substring(0,slash);
        return byId.containsKey(id)?id:"";
    }

    /** Root-relative glob input for an entry already resolved in this scope. */
    public String relativeKey(String key) { return multiple ? key.substring(key.indexOf('/') + 1) : key; }

    public Map<String,String> locations() {
        Map<String,String> locations=new LinkedHashMap<>();
        for (Root root:roots) locations.put(root.id,root.input.toString());
        return Collections.unmodifiableMap(locations);
    }
}
