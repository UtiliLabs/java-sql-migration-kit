package io.utililabs.jsm.api;

import com.google.gson.JsonObject;
import io.utililabs.jsm.source.*;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.BooleanSupplier;

/** The write set comes from live verified edits. Serialized plans carry only evidence to compare. */
final class WriteSet {
    /** Inventory evidence is retained only for directories actually entered.
     * Explicit file inputs never authorize opening a parent directory. */
    static final class Directory {
        final SourceScope.Root root;
        private final Object key;
        private final java.nio.file.attribute.FileTime created;
        private final Directory parent;
        Directory(SourceScope.Root root,BasicFileAttributes attrs) {
            this(root,attrs,null);
        }
        Directory(SourceScope.Root root,BasicFileAttributes attrs,Directory parent) {
            this.parent=parent;
            this.root=root;
            key=attrs.fileKey();
            created=attrs.creationTime();
        }

        // The file itself may survive a move into a replacement directory.
        // Compare the shared discovery chain without resolving every prefix
        // again. The leaf read checks the full real path on both sides.
        void checkAncestors(Path path) throws IOException {
            for (Directory node=this;node!=null;node=node.parent) {
                if (path==null) throw new IOException("SOURCE_CHANGED");
                node.checkAttributes(path);
                path=path.getParent();
            }
        }

        private void checkIdentity(Path path) throws IOException {
            checkAttributes(path);
            if (!path.equals(path.toRealPath())) throw new IOException("SOURCE_CHANGED");
        }

        private void checkAttributes(Path path) throws IOException {
            checkAttributes(path,key,created);
        }

        private static void checkAttributes(Path path,Object key,java.nio.file.attribute.FileTime created) throws IOException {
            BasicFileAttributes now=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if (!now.isDirectory() || now.isSymbolicLink() || now.isOther() ||
                    !Objects.equals(key,now.fileKey()) || (key==null && !created.equals(now.creationTime())))
                throw new IOException("SOURCE_CHANGED");
        }

        // An explicitly selected report directory may have been created
        // after discovery. Only its exact chain of new ancestors is exempt.
        private void requireOutputChain(Path current,MigrationRequest request,BooleanSupplier cancelled) throws IOException {
            Path output=request.outputDirectory;
            while (!current.equals(output)) {
                requireActive(cancelled);
                BasicFileAttributes attrs=Files.readAttributes(current,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                Directory anchor=new Directory(root,attrs);
                anchor.checkIdentity(current);
                Path next=current.resolve(output.getName(current.getNameCount()));
                try (DirectoryStream<Path> children=Files.newDirectoryStream(current)) {
                    Iterator<Path> it=children.iterator();
                    if (!it.hasNext() || !next.equals(it.next()) || it.hasNext()) throw new IOException("SOURCE_CHANGED");
                }
                anchor.checkIdentity(current);
                current=next;
            }
            if (!Files.isDirectory(output,LinkOption.NOFOLLOW_LINKS) || !output.toRealPath().equals(output))
                throw new IOException("SOURCE_CHANGED");
        }

        void requireMembers(Path path,MigrationRequest request,MigrationResult live,BooleanSupplier cancelled) throws IOException {
            requireActive(cancelled);
            try {
                checkIdentity(path);
                try (DirectoryStream<Path> entries=Files.newDirectoryStream(path)) {
                    int seen=0;
                    for (Path child:entries) {
                        if ((seen++ & 255)==0) requireActive(cancelled);
                        if (child.equals(request.outputDirectory) || SourceScope.protectedName(child)) continue;
                        Directory known=live.directories.get(child);
                        if (known!=null && known.root==root) continue;
                        if (live.observedIdentity.containsKey(root.key(child))) continue;
                        // New or previously filtered. Never read unplanned content.
                        BasicFileAttributes attrs=Files.readAttributes(child,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                        String relative=root.relative(child);
                        if (attrs.isDirectory() && (SourceScope.skippedDirectory(child) || root.excluded(child,request.exclude))) continue;
                        if (attrs.isRegularFile() && request.exclusion(root,relative,child)!=null) continue;
                        if (!root.reference && attrs.isDirectory() && request.outputDirectory!=null &&
                                request.outputDirectory.startsWith(child)) {
                            requireOutputChain(child,request,cancelled);
                            continue;
                        }
                        throw new IOException("SOURCE_CHANGED");
                    }
                }
                checkIdentity(path);
            } catch (InterruptedIOException stop) { throw stop; }
            catch (DirectoryIteratorException | NoSuchFileException | SecurityException changed) {
                throw new IOException("SOURCE_CHANGED");
            }
        }
    }

    static final class FilePatch {
        final String key, originalHash;
        final Path path;
        final BasicFileAttributes originalIdentity;
        final List<TextEdit> edits;
        final List<MigrationResult.Change> ranges;
        private FilePatch(String key, Path path, String originalHash, BasicFileAttributes originalIdentity,List<TextEdit> edits,
                          List<MigrationResult.Change> ranges) {
            this.key=key; this.path=path; this.originalHash=originalHash;
            this.originalIdentity=originalIdentity;
            this.edits=Collections.unmodifiableList(edits); this.ranges=Collections.unmodifiableList(ranges);
        }

        SourceDocument document(byte[] original, MigrationRequest request, MigrationResult live) throws IOException {
            if (!FileInput.hash(original).equals(originalHash)) throw new IOException("SOURCE_CHANGED");
            String relative=live.scope.relativeKey(key);
            return "xml".equals(live.getFileTypes().get(key))?
                    SourceDocument.decodeXml(original,request.encodingFor(relative)):
                    SourceDocument.decode(original,request.encodingFor(relative));
        }

        byte[] candidate(byte[] original, MigrationRequest request, MigrationResult live) throws IOException {
            SourceDocument.Patch patch=verifiedPatch(document(original,request,live),request.cancelled);
            try { return patch.materialize(request.cancelled); }
            catch (java.util.concurrent.CancellationException stopped) { throw new InterruptedIOException("CANCELLED"); }
            catch (SourceDocument.PatchRejected rejected) { throw new IOException(rejected.getMessage(),rejected); }
        }

        SourceDocument.Patch verifiedPatch(SourceDocument document,java.util.function.BooleanSupplier cancelled)
                throws IOException {
            try { return checkPatch(document,cancelled); }
            catch (java.util.concurrent.CancellationException stopped) { throw new InterruptedIOException("CANCELLED"); }
        }

        private SourceDocument.Patch checkPatch(SourceDocument document,BooleanSupplier cancelled) throws IOException {
            SourceDocument.Patch patch;
            try { patch=document.prepare(edits,cancelled); }
            catch (SourceDocument.PatchRejected rejected) { throw new IOException(rejected.getMessage(),rejected); }
            catch (IllegalArgumentException mismatch) { throw new IOException("PATCH_SOURCE_CONFLICT",mismatch); }
            List<Span> actual=patch.ranges;
            if (actual.size()!=ranges.size()) throw new IOException("PATCH_EVIDENCE_INCOMPLETE");
            for (int i=0;i<actual.size();i++) {
                if ((i&255)==0) requireActive(cancelled);
                Span span=actual.get(i);
                MigrationResult.Change expected=ranges.get(i);
                if (!expected.matchesCoordinates(document,span)) throw new IOException("PATCH_COORDINATE_MISMATCH");
            }
            // Recheck the live file and decoded replacement bytes before creating any output.
            try { patch.verify(edits,cancelled); return patch; }
            catch (SourceDocument.PatchRejected rejected) { throw new IOException(rejected.getMessage(),rejected); }
        }
    }

    final List<FilePatch> files;
    final boolean partial;
    private final Set<MigrationResult.Entry> protectedChanges;
    boolean held(MigrationResult.Entry entry) { return protectedChanges.contains(entry); }

    private WriteSet(List<FilePatch> files,boolean partial,Set<MigrationResult.Entry> protectedChanges) {
        this.protectedChanges=protectedChanges;
        this.files=Collections.unmodifiableList(files); this.partial=partial;
    }

    static WriteSet prepare(JsonObject serialized,MigrationRequest request,MigrationResult live,boolean allowPartial) throws IOException {
        // An incomplete live analysis cannot supply an authoritative mismatch.
        // Preserve the execution failure even when its entries differ from a valid plan.
        int status=analysisStatus(request,live);
        List<Diagnostic> conflicts=new ArrayList<>(1);
        PlanVerifier.Difference difference=request.sources.isEmpty()?PlanVerifier.Difference.ROOTS:
                PlanVerifier.compare(serialized,request,live,conflicts);
        if (difference!=PlanVerifier.Difference.NONE) throw new PlanVerifier.ReplayMismatch(difference,conflicts);
        return collect(request,live,allowPartial,status);
    }

    static WriteSet collect(MigrationRequest request,MigrationResult live,boolean allowPartial) throws IOException {
        return collect(request,live,allowPartial,analysisStatus(request,live));
    }

    static boolean preventsPartial(Diagnostic d) {
        return d.code.contains("CANCELLED") || d.code.equals("REFERENCE_INDEX_LIMIT") ||
                d.code.equals("SCHEMA_SNAPSHOT_CHANGED") || d.incompleteDiscovery();
    }

    private static int analysisStatus(MigrationRequest request,MigrationResult live) throws IOException {
        requireActive(request.cancelled);
        int status=live.exitCode();
        if (status==5) throw new IOException("SOURCE_ANALYSIS_INCOMPLETE");
        return status;
    }

    private static WriteSet collect(MigrationRequest request,MigrationResult live,boolean allowPartial,int status) throws IOException {
        if (live.getDiagnostics().stream().anyMatch(WriteSet::preventsPartial))
            throw new IOException("SOURCE_ANALYSIS_INCOMPLETE");
        live.requireCurrentSchema();
        boolean partial=status!=0;
        if (partial && !allowPartial) throw new IOException("APPLY_REVIEW_REQUIRED");
        // A worker may reserve space for a file that later loses its edits during
        // dependency resolution. Never let reservation order select writable files.
        if (live.payloadLimitExceeded) throw new IOException("PATCH_PAYLOAD_LIMIT");
        Set<MigrationResult.Entry> protectedChanges=partial?live.blockedChanges(request.cancelled):Collections.emptySet();
        Map<String,List<MigrationResult.Entry>> candidates=new TreeMap<>();
        int visited=0;
        for (MigrationResult.Entry entry:live.getPlan()) {
            if ((visited++ & 255)==0) requireActive(request.cancelled);
            if (entry.changes>0 && entry.status.equals("READY_STATIC") && !protectedChanges.contains(entry))
                candidates.computeIfAbsent(entry.path,k->new ArrayList<>()).add(entry);
        }
        // An unchanged preview or replay must still describe the observed inputs.
        requireCurrentInputs(request,live);
        List<FilePatch> files=new ArrayList<>();
        for (Map.Entry<String,List<MigrationResult.Entry>> item:candidates.entrySet()) {
            Path path=live.scope.resolveWork(item.getKey());
            if (path==null || !path.equals(path.toRealPath())) throw new IOException("SOURCE_SCOPE_CHANGED");
            BasicFileAttributes original=live.observedIdentity.get(item.getKey());
            if (original==null) throw new IOException("SOURCE_IDENTITY_UNAVAILABLE");
            List<MigrationResult.Entry> entries=item.getValue();
            String hash=entries.get(0).sha256;
            Map<TextEdit,MigrationResult.Change> coordinates=new IdentityHashMap<>();
            List<TextEdit> hunks=new ArrayList<>();
            for (MigrationResult.Entry entry:entries) {
                if (!entry.sha256.equals(hash) || entry.verifiedEdits.size()!=entry.ranges.size())
                    throw new IOException("PATCH_EVIDENCE_INCOMPLETE");
                for (int i=0;i<entry.verifiedEdits.size();i++) {
                    if ((visited++ & 255)==0) requireActive(request.cancelled);
                    TextEdit edit=entry.verifiedEdits.get(i);
                    MigrationResult.Change proof=entry.ranges.get(i);
                    if (proof==null || !proof.matches(edit) || coordinates.put(edit,proof)!=null)
                        throw new IOException("PATCH_EVIDENCE_MISMATCH");
                    hunks.add(edit);
                }
            }
            sortChanges(hunks,request.cancelled);
            List<MigrationResult.Change> ranges=new ArrayList<>(hunks.size());
            TextEdit previous=null;
            for (TextEdit edit:hunks) {
                if ((visited++ & 255)==0) requireActive(request.cancelled);
                if (!edit.followsEdit(previous)) throw new IOException("PATCH_CONFLICT");
                previous=edit;
                ranges.add(coordinates.get(edit));
            }
            files.add(new FilePatch(item.getKey(),path,hash,original,hunks,ranges));
        }
        requireActive(request.cancelled);
        return new WriteSet(files,partial,protectedChanges);
    }

    // A single file may own the entire plan. Poll within the sort, before
    // publishing any FilePatch or reserving output and journal resources.
    static void sortChanges(List<TextEdit> changes,BooleanSupplier cancelled) throws InterruptedIOException {
        if (changes.size()<1024) {
            changes.sort(TextEdit.ORDER);
            return;
        }
        try {
            changes.sort(new Comparator<TextEdit>() {
                private int comparisons;
                @Override public int compare(TextEdit left,TextEdit right) {
                    if ((comparisons++ & 1023)==0 &&
                            (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()))
                        throw new java.util.concurrent.CancellationException();
                    return TextEdit.ORDER.compare(left,right);
                }
            });
        } catch (java.util.concurrent.CancellationException stopped) {
            throw new InterruptedIOException("CANCELLED");
        }
    }

    static SchemaGuard requireCurrentInputs(MigrationRequest request,MigrationResult live) throws IOException {
        requireInputs(request,live,Collections.emptySet(),request.cancelled);
        return requireSchemas(request,live);
    }

    // A user callback can change a previously hashed input without changing
    // its identity. Final publication runs after replay, with interrupt checks
    // only. Replaced files are checked separately against the journal.
    static void requirePublicationInputs(MigrationRequest request,MigrationResult live,Set<String> replaced)
            throws IOException {
        requireInputs(request,live,replaced,()->Thread.currentThread().isInterrupted());
    }

    private static void requireInputs(MigrationRequest request,MigrationResult live,Set<String> replaced,
                                      BooleanSupplier cancelled) throws IOException {
        Map<String,String> inputHashes=new TreeMap<>();
        for (MigrationResult.Entry entry:live.getPlan())
            if (!entry.sha256.isEmpty()) inputHashes.putIfAbsent(entry.path,entry.sha256);
        for (Map.Entry<String,String> input:inputHashes.entrySet()) {
            WriteSet.requireActive(cancelled);
            if (replaced.contains(input.getKey())) continue;
            BasicFileAttributes identity=live.observedIdentity.get(input.getKey());
            Path path=live.scope.resolveInput(input.getKey());
            if (identity==null || path==null || !currentHash(path,request.limits.maxFileBytes,identity,cancelled).equals(input.getValue()))
                throw new IOException("SOURCE_CHANGED");
        }
        for (Map.Entry<String,BasicFileAttributes> input:live.observedIdentity.entrySet()) {
            if (inputHashes.containsKey(input.getKey()) || replaced.contains(input.getKey())) continue;
            requireActive(cancelled);
            Path path=live.scope.resolveInput(input.getKey());
            if (path==null) throw new IOException("SOURCE_CHANGED");
            checkIdentity(input.getValue(),identity(path));
        }
        requireInventory(request,live,cancelled);
    }

    static void requireInventory(MigrationRequest request,MigrationResult live) throws IOException {
        requireInventory(request,live,request.cancelled);
    }

    private static void requireInventory(MigrationRequest request,MigrationResult live,BooleanSupplier cancelled)
            throws IOException {
        for (Map.Entry<Path,Directory> directory:live.directories.entrySet())
            directory.getValue().requireMembers(directory.getKey(),request,live,cancelled);
    }

    // Hash at the transaction boundaries. Between those checks retain the
    // identities actually hashed, never a later observation of the same path.
    // A read-only schema may be outside every discovery root. Capture only
    // metadata on its direct parent, never an inventory of neighbouring files.
    static final class SchemaIdentity {
        private final BasicFileAttributes parent,file;

        SchemaIdentity(Path path) throws IOException {
            Path directory=path.getParent();
            if (directory==null) throw new IOException("SOURCE_CHANGED");
            parent=Files.readAttributes(directory,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            file=identity(path);
        }

        BasicFileAttributes current(Path path) throws IOException {
            Directory.checkAttributes(path.getParent(),parent.fileKey(),parent.creationTime());
            BasicFileAttributes now=identity(path);
            checkIdentity(file,now);
            return now;
        }
    }

    static final class SchemaGuard {
        private final MigrationResult live;
        private SchemaGuard(MigrationResult live) { this.live=live; }

        void requireCurrent() throws IOException { check(true); }
        void requireIdentity() throws IOException { check(false); }

        private void check(boolean publication) throws IOException {
            for (Map.Entry<Path,SchemaIdentity> file:live.schemaIdentities.entrySet()) {
                Path path=file.getKey();
                try {
                    BasicFileAttributes expected=file.getValue().current(path);
                    // A stable key cannot rule out an in-place change. Hash at
                    // publication, and between replacements for keyless providers.
                    if ((publication || expected.fileKey()==null) &&
                            !currentHash(path,FileInput.MAX_BYTES,expected,()->Thread.currentThread().isInterrupted())
                                    .equals(live.schemaHashes.get(path)))
                        throw new IOException("SCHEMA_CHANGED");
                    if (publication) file.getValue().current(path);
                }
                catch (InterruptedIOException | java.nio.channels.ClosedByInterruptException | AccessDeniedException interrupted) { throw interrupted; }
                catch (IOException | SecurityException changed) { throw new IOException("SCHEMA_CHANGED",changed); }
            }
            live.requireCurrentSchema();
        }
    }

    static SchemaGuard requireSchemas(MigrationRequest request,MigrationResult live) throws IOException {
        SchemaGuard guard=new SchemaGuard(live);
        if (live.schemaIdentities==null || live.schemaHashes==null ||
                !live.schemaIdentities.keySet().equals(live.schemaHashes.keySet()))
            throw new IOException("SCHEMA_CHANGED");
        for (Map.Entry<Path,String> schema:live.schemaHashes.entrySet()) {
            requireActive(request.cancelled);
            Path path=schema.getKey();
            try {
                BasicFileAttributes observed=live.schemaIdentities.get(path).current(path);
                if (!currentHash(path,FileInput.MAX_BYTES,observed,request.cancelled).equals(schema.getValue()))
                    throw new IOException("SCHEMA_CHANGED");
            } catch (InterruptedIOException | java.nio.channels.ClosedByInterruptException | AccessDeniedException interrupted) {
                throw interrupted;
            } catch (IOException | SecurityException changed) {
                throw new IOException("SCHEMA_CHANGED",changed);
            }
        }
        requireActive(request.cancelled);
        guard.requireIdentity();
        return guard;
    }

    static boolean hasOtherLinks(Path file,boolean requireProof) throws IOException {
        return FileInput.hasOtherLinks(file,requireProof);
    }

    static BasicFileAttributes identity(Path path) throws IOException {
        return FileInput.identity(path);
    }

    static byte[] unchanged(Path path,int limit,BasicFileAttributes expected) throws IOException {
        return unchanged(path,limit,expected,()->false);
    }

    static byte[] unchanged(Path path,int limit,BasicFileAttributes expected,BooleanSupplier cancelled) throws IOException {
        return readStable(path,expected,stream->FileInput.readExact(stream,limit,expected.size(),cancelled));
    }

    static String currentHash(Path path,int limit,BasicFileAttributes expected,BooleanSupplier cancelled)
            throws IOException {
        return readStable(path,expected,stream->FileInput.hash(stream,limit,expected.size(),cancelled));
    }

    private interface Reader<T> { T read(InputStream input) throws IOException; }

    private static <T> T readStable(Path path,BasicFileAttributes expected,Reader<T> reader) throws IOException {
        if (expected==null) throw new IOException("SOURCE_IDENTITY_UNAVAILABLE");
        checkIdentity(expected,identity(path));
        T result;
        try (InputStream stream=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) { result=reader.read(stream); }
        checkIdentity(expected,identity(path));
        return result;
    }

    static void checkIdentity(BasicFileAttributes expected,BasicFileAttributes observed) throws IOException {
        FileInput.checkIdentity(expected,observed);
    }

    static void requireActive(BooleanSupplier cancelled) throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new InterruptedIOException("CANCELLED");
    }
}
