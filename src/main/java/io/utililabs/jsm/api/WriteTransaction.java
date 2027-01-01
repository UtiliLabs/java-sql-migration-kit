package io.utililabs.jsm.api;

import io.utililabs.jsm.source.*;
import java.io.*;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Stages all inputs before the first replacement and uses the same hash-based rollback for interruptions. */
final class WriteTransaction {
    private static final class Target implements Closeable {
        // Opening and closing a second descriptor can release another session's
        // process-wide lock on POSIX. Reserve the inode before opening a channel.
        private static final Set<Object> held=java.util.concurrent.ConcurrentHashMap.newKeySet();
        final Path path,parent,store,pending,lockPath;
        final Object lockKey;
        final FileChannel channel;
        final FileLock lock;
        final DirectoryStream<Path> opened;
        final SecureDirectoryStream<Path> source;
        final WindowsFiles windows;
        private String windowsKey;

        static void requireProvider(Path parent,DirectoryStream<Path> stream) throws IOException {
            if (!SourceScope.replacementProvider(parent,stream))
                throw new IOException("ATOMIC_SOURCE_REPLACEMENT_UNAVAILABLE");
        }

        Target(Path path,WindowsFiles pins) throws IOException {
            this.path=path; parent=path.getParent();
            windows=WindowsFiles.supports(parent)?pins:null;
            opened=Files.newDirectoryStream(parent);
            FileChannel file=null;
            Object reserved=null;
            boolean ready=false;
            try {
                requireProvider(parent,opened);
                source=windows==null?(SecureDirectoryStream<Path>)opened:null;
                if (windows!=null) windows.pin(parent);
                Path coordination=parent.resolve(".jsm").resolve("write-coordination");
                try { LocalOutput.createDirectory(coordination); }
                catch (FileAlreadyExistsException concurrent) { /* Check the shared coordination directory below. */ }
                LocalOutput.requirePrivateDirectory(coordination);
                store=coordination;
                if (windows!=null) windows.pin(store);
                String name=FileInput.hash(path.toString().getBytes(StandardCharsets.UTF_8));
                pending=store.resolve(name+".pending");
                lockPath=store.resolve(name+".lock");
                try {
                    if (windows==null) Files.createFile(lockPath,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                    else try (FileChannel created=LocalOutput.createFile(lockPath)) { created.force(true); }
                }
                catch (FileAlreadyExistsException existing) { /* Verify the existing coordination file below. */ }
                lockKey=coordinationIdentity();
                if (!held.add(lockKey)) throw new IOException("SOURCE_LOCKED");
                reserved=lockKey;
                file=FileChannel.open(lockPath,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
                try { lock=file.tryLock(); }
                catch (OverlappingFileLockException busy) { throw new IOException("SOURCE_LOCKED"); }
                if (lock==null) throw new IOException("SOURCE_LOCKED");
                channel=file;
                requireLock();
                ready=true;
            } finally {
                if (!ready) {
                    try { if (file!=null) file.close(); }
                    finally {
                        if (reserved!=null) held.remove(reserved);
                        opened.close();
                    }
                }
            }
        }

        private boolean closed;
        public synchronized void close() throws IOException {
            // A late second close must never release a successor's reservation.
            if (closed) return;
            closed=true;
            try { channel.close(); }
            finally {
                held.remove(lockKey);
                opened.close();
            }
        }

        private Object coordinationIdentity() throws IOException {
            BasicFileAttributes attrs=WriteSet.identity(lockPath);
            if (windows!=null && attrs.size()==0) return WindowsFiles.key(lockPath);
            if (attrs.fileKey()==null || attrs.size()!=0 || WriteSet.hasOtherLinks(lockPath,true))
                throw new IOException("SOURCE_LOCKED");
            return attrs.fileKey();
        }

        private void requireLock() throws IOException {
            if (!lock.isValid() || !lockKey.equals(coordinationIdentity())) throw new IOException("SOURCE_LOCKED");
        }

        private static <V extends FileAttributeView> V requiredView(SecureDirectoryStream<Path> directory,
                                                                   Path name,Class<V> type) throws IOException {
            V view=directory.getFileAttributeView(name,type,LinkOption.NOFOLLOW_LINKS);
            if (view==null) throw new IOException("SOURCE_ATTRIBUTES_UNCONFIRMED");
            return view;
        }

        BasicFileAttributes identity() throws IOException {
            requireLock();
            BasicFileAttributes absolute=WriteSet.identity(path);
            if (windows!=null) {
                String key=WindowsFiles.key(path);
                if (windowsKey!=null && !windowsKey.equals(key)) throw new IOException("SOURCE_CHANGED");
                windowsKey=key;
                return absolute;
            }
            BasicFileAttributes anchored=requiredView(source,path.getFileName(),BasicFileAttributeView.class).readAttributes();
            if (absolute.fileKey()==null) throw new IOException("SOURCE_IDENTITY_UNAVAILABLE");
            if (!absolute.fileKey().equals(anchored.fileKey())) throw new IOException("SOURCE_SCOPE_CHANGED");
            if (WriteSet.hasOtherLinks(path,true))
                throw new IOException("SOURCE_LINK_COUNT_CONFLICT");
            requirePlainAttributes(source,path,absolute);
            return absolute;
        }

        private static void requirePlainAttributes(SecureDirectoryStream<Path> directory,Path path,
                                                   BasicFileAttributes expected) throws IOException {
            Object modeValue=Files.getAttribute(path,"unix:mode",LinkOption.NOFOLLOW_LINKS);
            if (!(modeValue instanceof Integer)) throw new IOException("SOURCE_ATTRIBUTES_UNCONFIRMED");
            int mode=(Integer)modeValue;
            UserDefinedFileAttributeView extensions=directory.getFileAttributeView(path.getFileName(),
                    UserDefinedFileAttributeView.class,LinkOption.NOFOLLOW_LINKS);
            // Some secure directory providers expose only basic and POSIX
            // views, even when the same store supports user attributes.
            if (extensions==null && path.getFileSystem().supportedFileAttributeViews().contains("user"))
                extensions=Files.getFileAttributeView(path,UserDefinedFileAttributeView.class,LinkOption.NOFOLLOW_LINKS);
            if ((mode&07000)!=0 || extensions!=null && !extensions.list().isEmpty())
                throw new IOException("SOURCE_ATTRIBUTES_UNCONFIRMED");
            WriteSet.checkIdentity(expected,WriteSet.identity(path));
        }

        void verifyExtendedPermissions(BooleanSupplier cancelled) throws IOException {
            if (windows!=null) WindowsFiles.permissions(path);
            else verifyExtendedPermissions(path,cancelled);
        }

        private static void verifyExtendedPermissions(Path path,BooleanSupplier cancelled) throws IOException {
            Path utility=Paths.get("/usr/bin/ls");
            if (!Files.isExecutable(utility)) utility=Paths.get("/bin/ls");
            if (!Files.isExecutable(utility)) throw new IOException("SOURCE_ATTRIBUTES_UNCONFIRMED");
            ProcessBuilder probe=new ProcessBuilder(utility.toString(),"-ldn","--",path.toString()).directory(path.getParent().toFile());
            probe.environment().put("LC_ALL","C");
            String mode=process(probe,"SOURCE_ATTRIBUTES_UNCONFIRMED",cancelled);
            if (mode.length()<11 || mode.charAt(0)!='-' || mode.charAt(10)!=' ')
                throw new IOException("SOURCE_ATTRIBUTES_UNCONFIRMED");
        }

        Path receipt(UUID id) {
            String name=pending.getFileName().toString().replace(".pending","."+id+".receipt");
            return store.resolve(name);
        }

        private static String permissions(PosixFileAttributes attrs) {
            String owner=attrs.owner().getName(),group=attrs.group().getName();
            String encoded=owner.length()+":"+owner+group.length()+":"+group+PosixFilePermissions.toString(attrs.permissions());
            return FileInput.hash(encoded.getBytes(StandardCharsets.UTF_8));
        }

        String permissions(BasicFileAttributes current) throws IOException {
            if (windows!=null) {
                verifyIdentity(current,identity());
                return WindowsFiles.permissions(path);
            }
            PosixFileAttributes attrs=requiredView(source,path.getFileName(),PosixFileAttributeView.class).readAttributes();
            verifyIdentity(current,attrs);
            return permissions(attrs);
        }

        void requirePermissions(BasicFileAttributes current,String expected) throws IOException {
            if (expected!=null && !expected.equals(permissions(current))) throw new IOException("SOURCE_ATTRIBUTES_CHANGED");
        }

        private static void requireDraftIdentity(BasicFileAttributes created,BasicFileAttributes observed)
                throws IOException {
            if (created.fileKey()==null || !FileInput.sameWrittenFile(created,observed))
                throw new IOException("STAGED_SOURCE_CHANGED");
        }

        // Some secure-directory providers write only microseconds. Exercise
        // the exact restore path on a private draft before installing a change.
        private void draftTime(Path temp,BasicFileAttributes created,PosixFileAttributeView anchored,
                               FileTime requested) throws IOException {
            Path absolute=store.resolve(temp);
            requireTimeTarget(absolute,created,anchored);
            anchored.setTimes(requested,null,null);
            if (!requested.equals(anchored.readAttributes().lastModifiedTime())) {
                // The path view may support finer precision. Never use this
                // fallback on a source path or after an application callback.
                requireTimeTarget(absolute,created,anchored);
                Files.setAttribute(absolute,"basic:lastModifiedTime",requested,LinkOption.NOFOLLOW_LINKS);
            }
            requireTimeTarget(absolute,created,anchored);
            if (!requested.equals(anchored.readAttributes().lastModifiedTime()))
                throw new IOException("SOURCE_ATTRIBUTES_UNCONFIRMED");
        }

        private void requireTimeTarget(Path absolute,BasicFileAttributes created,PosixFileAttributeView anchored)
                throws IOException {
            requireLock();
            LocalOutput.requirePrivateDirectory(store);
            requireDraftIdentity(created,anchored.readAttributes());
            requireDraftIdentity(created,WriteSet.identity(absolute));
            if (WriteSet.hasOtherLinks(absolute,true)) throw new IOException("SOURCE_LINK_COUNT_CONFLICT");
        }

        private void requireDraft(SecureDirectoryStream<Path> staging,Path temp,PosixFileAttributes ready,
                                  String digest,BooleanSupplier cancelled) throws IOException {
            PosixFileAttributeView view=requiredView(staging,temp,PosixFileAttributeView.class);
            WriteSet.checkIdentity(ready,view.readAttributes());
            Path absolute=store.resolve(temp);
            WriteSet.checkIdentity(ready,WriteSet.identity(absolute));
            if (WriteSet.hasOtherLinks(absolute,true)) throw new IOException("SOURCE_LINK_COUNT_CONFLICT");
            Set<OpenOption> options=new HashSet<>(Arrays.asList(StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS));
            try (InputStream input=Channels.newInputStream(staging.newByteChannel(temp,options))) {
                if (!digest.equals(FileInput.hash(input,FileInput.MAX_BYTES,ready.size(),cancelled)))
                    throw new IOException("STAGED_SOURCE_CHANGED");
            }
            // A new draft can inherit a default ACL even when its owner,
            // group and nine mode bits match the source exactly.
            verifyExtendedPermissions(absolute,cancelled);
            requirePlainAttributes(staging,absolute,ready);
            PosixFileAttributes checked=view.readAttributes();
            WriteSet.checkIdentity(ready,checked);
            if (!permissions(ready).equals(permissions(checked))) throw new IOException("SOURCE_ATTRIBUTES_CHANGED");
        }

        void requireMarkers(WriteJournal journal,String authority) throws IOException {
            if (!authority.equals(readText(receipt(journal.id))) || !authority.equals(readText(pending)))
                throw new IOException("JOURNAL_AUTHORITY_MISMATCH");
        }

        private interface Action { void run() throws IOException; }

        private void commit(BasicFileAttributes current,FileTime restored,WriteJournal.Record record,
                            BooleanSupplier cancelled,ReplacementCount replaced,WriteJournal journal,String authority,
                            String recoveryState,WriteSet.SchemaGuard schemas,GitGuard git,String originalPermissions,
                            Action check,Action move) throws IOException {
            WriteSet.requireActive(cancelled);
            verifyIdentity(current,identity());
            requirePermissions(current,originalPermissions);
            String cursor=recoveryState;
            if (cursor==null) {
                replaced.arm(journal,replaced.count+1);
                cursor=replaced.cursor;
            }
            WriteSet.requireActive(cancelled);
            // No application callbacks between the final content checks
            // and move. A callback can change bytes in place and restore
            // timestamps without changing the file key or length.
            BooleanSupplier interrupted=Thread.currentThread()::isInterrupted;
            if (recoveryState==null) journal.requireRecoveryData(replaced.count,interrupted);
            if (git!=null) git.requireCurrent(interrupted);
            verifyExtendedPermissions(interrupted);
            if (schemas!=null) schemas.requireIdentity();
            verifyIdentity(current,identity());
            requireCurrent(path,current,restored==null?record.before:record.after,interrupted);
            check.run();
            verifyIdentity(current,identity());
            requirePermissions(current,originalPermissions);
            WriteSet.requireActive(interrupted);
            requireMarkers(journal,authority);
            if (!cursor.equals(journal.state())) throw new IOException("JOURNAL_AUTHORITY_MISMATCH");
            if (git!=null) requireNoResult(git.veto);
            replaced.inFlight=true;
            move.run();
            replaced.inFlight=false;
            replaced.count++;
        }

        void replace(byte[] data,BasicFileAttributes current,FileTime restored,WriteJournal.Record record,
                     BooleanSupplier cancelled,ReplacementCount replaced,WriteJournal journal,String authority,String recoveryState,
                     WriteSet.SchemaGuard schemas,GitGuard git) throws IOException {
            WriteJournal.requireSpace(store,data.length);
            String expected=record.permissionsHash;
            Path temp=parent.getFileSystem().getPath(".jsm-"+UUID.randomUUID()+".tmp");
            if (windows!=null) {
                Path draft=parent.resolve(temp);
                String original=permissions(current);
                requirePermissions(current,expected);
                String created=null;
                try {
                    try (FileChannel output=FileChannel.open(draft,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,
                            LinkOption.NOFOLLOW_LINKS)) {
                        created=WindowsFiles.key(draft);
                        if (!original.equals(WindowsFiles.permissions(draft))) throw new IOException("SOURCE_ATTRIBUTES_CHANGED");
                        java.nio.ByteBuffer buffer=java.nio.ByteBuffer.wrap(data);
                        while (buffer.hasRemaining()) {
                            WriteSet.requireActive(cancelled);
                            if (output.write(buffer)<=0) throw new IOException("SOURCE_SYNC_UNAVAILABLE");
                        }
                        output.force(true);
                    }
                    final String key=created;
                    if (restored!=null) Files.setLastModifiedTime(draft,restored);
                    BasicFileAttributes ready=WriteSet.identity(draft);
                    if (restored!=null && !restored.equals(ready.lastModifiedTime()))
                        throw new IOException("SOURCE_ATTRIBUTES_UNCONFIRMED");
                    commit(current,restored,record,cancelled,replaced,journal,authority,recoveryState,schemas,git,original,()->{
                        requireCurrent(draft,ready,restored==null?record.after:record.before,Thread.currentThread()::isInterrupted);
                        if (!original.equals(WindowsFiles.permissions(draft))) throw new IOException("SOURCE_ATTRIBUTES_CHANGED");
                    },()->{
                        if (!key.equals(WindowsFiles.key(draft)) || !windowsKey.equals(WindowsFiles.key(path)))
                            throw new IOException("SOURCE_CHANGED");
                        WindowsFiles.publish(draft,path);
                        windowsKey=key;
                    });
                    created=null;
                } finally {
                    if (created!=null && Files.exists(draft,LinkOption.NOFOLLOW_LINKS) && created.equals(WindowsFiles.key(draft)))
                        Files.delete(draft);
                }
                return;
            }
            Path name=path.getFileName();
            PosixFileAttributes previous=requiredView(source,name,PosixFileAttributeView.class).readAttributes();
            verifyIdentity(current,previous);
            String originalPermissions=permissions(previous);
            if (expected!=null && !expected.equals(originalPermissions)) throw new IOException("SOURCE_ATTRIBUTES_CHANGED");
            verifyExtendedPermissions(cancelled);
            Set<OpenOption> options=new HashSet<>(Arrays.asList(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS));
            BasicFileAttributes created=null;
            try (SecureDirectoryStream<Path> state=source.newDirectoryStream(parent.getFileSystem().getPath(".jsm"),LinkOption.NOFOLLOW_LINKS);
                 SecureDirectoryStream<Path> staging=state.newDirectoryStream(parent.getFileSystem().getPath("write-coordination"),LinkOption.NOFOLLOW_LINKS)) {
                try {
                    PosixFileAttributes ready;
                    try (SeekableByteChannel output=staging.newByteChannel(temp,options,
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
                        created=requiredView(staging,temp,BasicFileAttributeView.class).readAttributes();
                        if (created.fileKey()==null || !created.isRegularFile() || created.size()!=0)
                            throw new IOException("SOURCE_IDENTITY_UNAVAILABLE");
                        if (!(output instanceof FileChannel)) throw new IOException("SOURCE_SYNC_UNAVAILABLE");
                        java.nio.ByteBuffer buffer=java.nio.ByteBuffer.wrap(data);
                        while (buffer.position()<data.length) {
                            WriteSet.requireActive(cancelled);
                            buffer.limit(buffer.position()+Math.min(65536,data.length-buffer.position()));
                            if (output.write(buffer)<=0) throw new IOException("SOURCE_SYNC_UNAVAILABLE");
                        }
                        PosixFileAttributeView attributes=requiredView(staging,temp,PosixFileAttributeView.class);
                        PosixFileAttributes draft=attributes.readAttributes();
                        requireDraftIdentity(created,draft);
                        if (!draft.owner().equals(previous.owner())) attributes.setOwner(previous.owner());
                        if (!draft.group().equals(previous.group())) attributes.setGroup(previous.group());
                        attributes.setPermissions(previous.permissions());
                        if (restored!=null) draftTime(temp,created,attributes,restored);
                        else {
                            FileTime modified=attributes.readAttributes().lastModifiedTime();
                            draftTime(temp,created,attributes,record.modified());
                            draftTime(temp,created,attributes,modified);
                        }
                        ((FileChannel)output).force(true);
                        ready=attributes.readAttributes();
                        requireDraftIdentity(created,ready);
                        if (!originalPermissions.equals(permissions(ready)) ||
                                restored!=null && !restored.equals(ready.lastModifiedTime()))
                            throw new IOException("SOURCE_ATTRIBUTES_UNCONFIRMED");
                    }
                    commit(current,restored,record,cancelled,replaced,journal,authority,recoveryState,schemas,git,
                            originalPermissions,()->requireDraft(staging,temp,ready,restored==null?record.after:record.before,
                                    Thread.currentThread()::isInterrupted),()->staging.move(temp,source,name));
                    created=null;
                    WriteJournal.forceDirectory(parent);
                    WriteJournal.forceDirectory(store);
                } finally {
                    if (created!=null) {
                        requireDraftIdentity(created,requiredView(staging,temp,BasicFileAttributeView.class).readAttributes());
                        staging.deleteFile(temp);
                    }
                }
            }
        }
    }

    private static final class Locked implements AutoCloseable {
        private ApplyResult outcome;
        private final WindowsFiles pins=new WindowsFiles();
        final Map<String,Target> byKey=new LinkedHashMap<>();
        Locked(Map<String,Path> paths,SourceScope scope,BooleanSupplier cancelled) throws IOException {
            preflight(paths.values(),scope,cancelled);
            List<Map.Entry<String,Path>> sorted=new ArrayList<>(paths.entrySet());
            sorted.sort(Map.Entry.comparingByValue());
            try {
                for (Map.Entry<String,Path> item:sorted) {
                    WriteSet.requireActive(cancelled);
                    byKey.put(item.getKey(),new Target(item.getValue(),pins));
                }
            } catch (IOException | RuntimeException ex) {
                try { close(); }
                catch (IOException | RuntimeException close) { if (close!=ex) ex.addSuppressed(close); }
                throw ex;
            }
        }
        public void close() throws IOException {
            try { closeTargets(byKey.values()); }
            finally { pins.close(); }
        }
    }

    // Probe each store before creating coordination files. Target repeats the
    // provider check on the actual open handle, since mounts can change.
    static void preflight(Collection<Path> files,SourceScope scope,BooleanSupplier cancelled) throws IOException {
        Set<Path> protectedRoots=new HashSet<>(),reserved=new HashSet<>();
        for (String reference:scope.references) {
            WriteSet.requireActive(cancelled);
            Path declared=Paths.get(reference);
            protectedRoots.add(declared);
            for (Path ancestor=declared;ancestor!=null;ancestor=ancestor.getParent())
                if (ancestor.endsWith("write-coordination")) reserved.add(ancestor);
        }
        Set<Path> parents=new LinkedHashSet<>();
        for (Path file:files) {
            WriteSet.requireActive(cancelled);
            Path parent=file.getParent();
            if (parent==null) throw new IOException("SOURCE_AUTHORITY_CONFLICT");
            if (!parents.add(parent)) continue;
            Path directory=parent.resolve(".jsm").resolve("write-coordination");
            if (reserved.contains(directory)) throw new IOException("SOURCE_AUTHORITY_CONFLICT");
            for (Path ancestor=directory;ancestor!=null;ancestor=ancestor.getParent())
                if (protectedRoots.contains(ancestor)) throw new IOException("SOURCE_AUTHORITY_CONFLICT");
        }
        for (Path parent:parents) {
            WriteSet.requireActive(cancelled);
            try (DirectoryStream<Path> stream=Files.newDirectoryStream(parent)) {
                Target.requireProvider(parent,stream);
            }
            WriteJournal.forceDirectory(parent);
        }
    }

    // Keep releasing independent locks even when a provider fails on close.
    // Rethrow the first internal defect in preference to a secondary I/O error.
    static void closeTargets(Collection<? extends Closeable> targets) throws IOException {
        IOException io=null;
        RuntimeException defect=null;
        for (Closeable target:targets) {
            try { target.close(); }
            catch (IOException ex) {
                if (io==null) io=ex;
                else if (io!=ex && io.getSuppressed().length<8) io.addSuppressed(ex);
            } catch (RuntimeException ex) {
                if (defect==null) defect=ex;
                else if (defect!=ex && defect.getSuppressed().length<8) defect.addSuppressed(ex);
            }
        }
        if (defect!=null) {
            if (io!=null) defect.addSuppressed(io);
            throw defect;
        }
        if (io!=null) throw io;
    }

    private interface LockedWork { ApplyResult run(Locked locked) throws IOException; }

    private static ApplyResult withLocks(Map<String,Path> paths,SourceScope scope,BooleanSupplier cancelled,LockedWork work) throws IOException {
        Locked locks=new Locked(paths,scope,cancelled);
        try (Locked held=locks) {
            held.outcome=work.run(held);
        } catch (IOException failure) {
            if (locks.outcome==null) throw failure;
            return locks.outcome.cleanupFailure();
        } catch (RuntimeException failure) {
            if (locks.outcome==null) throw failure;
            return locks.outcome.cleanupFailure().defect(failure);
        }
        return locks.outcome;
    }

    // A committed result can veto another write, never authorize one.
    // Use the stable path identity, not a run-local root number or an inode
    // replaced by the atomic move. Never follow a path supplied by a marker.
    static Path resultMarker(Path store,Path file,MigrationRequest request,String digest) {
        String identity=file.toString()+'\0'+request.to.dialect.name()+'\0'+digest;
        return store.resolve(FileInput.hash(identity.getBytes(StandardCharsets.UTF_8))+".result");
    }

    private static void requireNoResult(Path marker) throws IOException {
        if (!Files.notExists(marker,LinkOption.NOFOLLOW_LINKS)) throw new IOException("TARGET_RESULT_CONFLICT");
    }

    private static void rememberResult(Target target,MigrationRequest request,String digest) throws IOException {
        Path marker=resultMarker(target.store,target.path,request,digest);
        try {
            WriteJournal.store(marker,digest.getBytes(StandardCharsets.US_ASCII));
        } catch (FileAlreadyExistsException previous) {
            BasicFileAttributes attrs=Files.readAttributes(marker,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.size()!=digest.length() || !digest.equals(readText(marker)))
                throw new IOException("RESULT_MARKER_INVALID");
        }
        WriteJournal.forceDirectory(target.store);
    }

    private static ApplyResult recorded(ApplyResult result,List<WriteJournal.Record> records,String disposition) {
        Map<String,String> outcomes=new HashMap<>();
        for (WriteJournal.Record record:records) outcomes.put(record.key,disposition);
        return result.withFiles(outcomes);
    }

    private static ApplyResult unchanged(PlanVerifier.Guard guard,WriteSet set,MigrationRequest request,
                                         MigrationResult live) throws IOException {
        WriteSet.SchemaGuard schemas=WriteSet.requireSchemas(request,live);
        guard.requirePublication(request,live,Collections.emptySet());
        schemas.requireCurrent();
        return new ApplyResult(set.partial?"PARTIAL":"SKIPPED","NO_CHANGES",null,0);
    }

    static ApplyResult apply(PlanVerifier.Guard guard,WriteSet set,MigrationRequest request,MigrationResult live,
                             boolean allowDirty, ProgressTracker progress) throws IOException {
        if (set.files.isEmpty()) return unchanged(guard,set,request,live);
        UUID id=UUID.randomUUID();
        Map<String,Path> paths=new TreeMap<>();
        for (WriteSet.FilePatch file:set.files) {
            WriteSet.requireActive(request.cancelled);
            // A schema used to verify this run must still have its original
            // digest at commit. Reject overlap before creating locks or backups.
            if (live.schemaHashes.containsKey(file.path)) throw new IOException("SCHEMA_WRITE_CONFLICT");
            if (file.originalIdentity.size()>FileInput.MAX_BYTES) throw new IOException("BACKUP_SIZE_LIMIT");
            paths.put(file.key,file.path);
        }
        return withLocks(paths,live.scope,request.cancelled,locked->{
            for (Target target:locked.byKey.values()) {
                if (!Files.notExists(target.pending,LinkOption.NOFOLLOW_LINKS)) throw new IOException("RECOVERY_REQUIRED");
                WriteJournal.forceDirectory(target.parent);
            }
            for (WriteSet.FilePatch patch:set.files) {
                WriteSet.requireActive(request.cancelled);
                Target target=locked.byKey.get(patch.key);
                verifyIdentity(patch.originalIdentity,target.identity());
                Path marker=resultMarker(target.store,target.path,request,patch.originalHash);
                requireNoResult(marker);
            }
            Path dir=guard.plan.getParent().resolve("write-"+id);
            List<WriteJournal.Record> records=new ArrayList<>();
            List<BasicFileAttributes> prepared=new ArrayList<>();
            List<GitGuard> gitGuards=new ArrayList<>();
            WriteJournal journal;
            try (OutputDraft draft=new OutputDraft(dir)) {
                for (WriteSet.FilePatch file:set.files) {
                    WriteSet.requireActive(request.cancelled);
                    progress.task(file.key,"BACKUP");
                    Target target=locked.byKey.get(file.key);
                    BasicFileAttributes identity=target.identity();
                    target.verifyExtendedPermissions(request.cancelled);
                    verifyIdentity(file.originalIdentity,identity);
                    byte[] before=WriteSet.unchanged(target.path,request.limits.maxFileBytes,identity,request.cancelled);
                    byte[] after=file.candidate(before,request,live);
                    WriteSet.requireActive(request.cancelled);
                    String afterHash=FileInput.hash(after);
                    if (file.originalHash.equals(afterHash)) continue;
                    if (after.length>FileInput.MAX_BYTES) throw new IOException("PATCH_SIZE_LIMIT");
                    gitGuards.add(new GitGuard(file,allowDirty,before,request,live,
                            resultMarker(target.store,target.path,request,file.originalHash)));
                    int slot=records.size();
                    // A no-op plan has no recovery data and must leave no journal directory.
                    draft.open();
                    WriteJournal.requireSpace(dir,(long)before.length+after.length);
                    draft.add(String.format(Locale.ROOT,"%08d.before",slot),before,file.originalHash,request.cancelled);
                    draft.add(String.format(Locale.ROOT,"%08d.after",slot),after,afterHash,request.cancelled);
                    prepared.add(identity);
                    WriteJournal.Record record=new WriteJournal.Record(file.key,file.originalHash,afterHash,
                            identity.lastModifiedTime(),target.permissions(identity));
                    if (!record.modified().equals(identity.lastModifiedTime())) throw new IOException("SOURCE_ATTRIBUTES_UNCONFIRMED");
                    records.add(record);
                }
                if (records.isEmpty()) return unchanged(guard,set,request,live);
                WriteSet.requireActive(request.cancelled);
                journal=WriteJournal.prepare(dir,id,guard.hash,records,request.cancelled);
                // The durable manifest now owns its backups. Never discard
                // them on a later failure, including receipt creation.
                draft.published=true;
            }
            String authority=journal.authority();
            Set<Target> marked=new HashSet<>();
            boolean committed=false;
            ReplacementCount written=new ReplacementCount();
            try {
                // A cancellation after publication must leave an explicit
                // ABORTED state even before the first receipt is installed.
                journal.requireRecoveryData(request.cancelled);
                requireAuthority(journal,authority,written.cursor);
                for (WriteJournal.Record record:records) {
                    WriteSet.requireActive(request.cancelled);
                    Target target=locked.byKey.get(record.key);
                    WriteJournal.store(target.receipt(id),authority.getBytes(StandardCharsets.UTF_8));
                    WriteJournal.store(target.pending,authority.getBytes(StandardCharsets.UTF_8));
                    marked.add(target);
                    WriteJournal.forceDirectory(target.store);
                }
                requireArmed(journal,marked,authority,"");
                written.arm(journal,0);
                Map<String,BasicFileAttributes> installed=new HashMap<>();
                WriteSet.SchemaGuard schemas=WriteSet.requireSchemas(request,live);
                for (int i=0;i<records.size();i++) {
                    WriteSet.requireActive(request.cancelled);
                    WriteJournal.Record record=records.get(i);
                    Target target=locked.byKey.get(record.key);
                    progress.task(record.key,"REPLACE");
                    byte[] after=blob(journal.candidate(i),record.after);
                    if (i==0) {
                        guard.requireCurrent(request,live);
                        WriteSet.requireInventory(request,live);
                    }
                    target.replace(after,prepared.get(i),null,record,request.cancelled,written,journal,authority,null,
                            schemas,gitGuards.get(i));
                    installed.put(record.key,target.identity());
                }
                for (WriteJournal.Record record:records) {
                    WriteSet.requireActive(request.cancelled);
                    Target target=locked.byKey.get(record.key);
                    BasicFileAttributes expected=installed.get(record.key);
                    verifyIdentity(expected,target.identity());
                    target.requirePermissions(expected,record.permissionsHash);
                }
                guard.requirePublication(request,live,installed.keySet());
                // No application callbacks after this point. In particular the last
                // cancellation poll can race the checks on earlier replacements.
                journal.authority();
                for (WriteJournal.Record record:records) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("CANCELLED");
                    Target target=locked.byKey.get(record.key);
                    BasicFileAttributes expected=installed.get(record.key);
                    verifyIdentity(expected,target.identity());
                    target.requirePermissions(expected,record.permissionsHash);
                    target.verifyExtendedPermissions(Thread.currentThread()::isInterrupted);
                    requireCurrent(target.path,expected,record.after,Thread.currentThread()::isInterrupted);
                    requireNoResult(resultMarker(target.store,target.path,request,record.before));
                }
                schemas.requireCurrent();
                // Later files may have run application callbacks after an earlier
                // replacement. Recheck the full recovery set before committing.
                journal.requireRecoveryData(Thread.currentThread()::isInterrupted);
                requireArmed(journal,marked,authority,"PREPARED:"+records.size());
                // Once publication starts, a failed directory sync leaves the
                // durable state uncertain. Recovery must decide from disk.
                committed=true;
                journal.mark("COMMITTED");
                for (WriteJournal.Record record:records)
                    rememberResult(locked.byKey.get(record.key),request,record.after);
                clearPending(marked,authority);
                return recorded(new ApplyResult(set.partial?"PARTIAL":"APPLIED","",journal.manifest(),written.count),
                        records,"APPLIED");
            } catch (IOException | RuntimeException failure) {
                // Once committed, a cleanup failure must never reverse files after
                // some of their pending markers may already have been removed.
                if (committed) return new ApplyResult("RECOVERY_REQUIRED","COMMIT_CLEANUP_REQUIRED",journal.manifest(),written.count);
                // An exception from the move itself does not prove whether the
                // directory entry changed. Leave the journal armed for recovery.
                if (written.inFlight)
                    return new ApplyResult("RECOVERY_REQUIRED","WRITE_RECOVERY_REQUIRED",journal.manifest(),written.count);
                boolean interrupted=Thread.interrupted();
                boolean changing=written.count>0;
                try {
                    // The uninstalled suffix may have been edited concurrently,
                    // even to the same bytes as a candidate. It is not ours to undo.
                    // A replaced manifest or cursor is not authority to regress
                    // the journal or to disarm a transaction we no longer own.
                    requireAuthority(journal,authority,written.cursor);
                    if (changing) {
                        if (!written.cursor.equals("PREPARED:"+written.count)) written.arm(journal,written.count);
                        rollback(journal,locked,authority,progress,()->false,new ReplacementCount(),written.count,Collections.emptyList(),"PREPARED:"+written.count);
                    } else {
                        journal.mark("ABORTED");
                        clearPending(marked,authority);
                    }
                    if (failure instanceof MigrationRequest.SignalFailure)
                        return new ApplyResult(changing?"ROLLED_BACK":"ERROR","CANCELLATION_SIGNAL_FAILED",journal.manifest(),0);
                    if (failure instanceof RuntimeException)
                        return new ApplyResult(changing?"ROLLED_BACK":"ERROR","WRITE_INTERNAL_FAILURE",journal.manifest(),0)
                                .defect((RuntimeException)failure);
                    String code=interrupted?"CANCELLED":ApplyResult.failureCode((IOException)failure,"WRITE_FAILED");
                    String status=changing?"ROLLED_BACK":ApplyResult.failureStatus(code);
                    return new ApplyResult(status,code,journal.manifest(),0);
                } catch (RuntimeException rollback) {
                    return new ApplyResult("RECOVERY_REQUIRED","ROLLBACK_INTERNAL_FAILURE",journal.manifest(),written.count)
                            .defect(rollback);
                } catch (IOException rollback) {
                    return new ApplyResult("RECOVERY_REQUIRED",ApplyResult.recoveryCode(rollback,"WRITE_RECOVERY_REQUIRED"),
                            journal.manifest(),written.count);
                } finally {
                    if (interrupted) Thread.currentThread().interrupt();
                }
            }
        });
    }

    static ApplyResult export(Path requested,PlanVerifier.Guard guard,WriteSet set,MigrationRequest request,MigrationResult live,
                              ProgressTracker progress) throws IOException {
        if (set.files.isEmpty()) return unchanged(guard,set,request,live);
        Path output=FileInput.checkedAbsolute(requested),parent=output.getParent();
        if (parent==null || !Files.isDirectory(parent) || !parent.equals(parent.toRealPath()) ||
                Files.exists(output,LinkOption.NOFOLLOW_LINKS)) throw new IOException("EXPORT_OUTPUT_CONFLICT");
        List<Path> schemas=new ArrayList<>(Arrays.asList(request.sourceSchema,request.targetSchema));
        for (SourceProfile profile:request.sourceProfiles.keySet()) if (profile.schema!=null) schemas.add(profile.schema);
        if (SourceScope.outputConflict(output,request.sources,request.referenceRoots,true,schemas.toArray(new Path[0])))
            throw new IOException("EXPORT_SCOPE_CONFLICT");
        try (OutputDraft tree=new OutputDraft(parent.resolve(".jsm-export-"+UUID.randomUUID()))) {
            Map<String,String> exported=new HashMap<>();
            for (WriteSet.FilePatch patch:set.files) {
                WriteSet.requireActive(request.cancelled);
                progress.task(patch.key,"EXPORT");
                byte[] original=WriteSet.unchanged(patch.path,request.limits.maxFileBytes,patch.originalIdentity,request.cancelled);
                byte[] candidate=patch.candidate(original,request,live);
                String digest=FileInput.hash(candidate);
                if (!digest.equals(patch.originalHash)) {
                    tree.add(patch.key,candidate,digest,request.cancelled);
                    exported.put(patch.key,"EXPORTED");
                }
            }
            WriteSet.requireActive(request.cancelled);
            if (exported.isEmpty()) return unchanged(guard,set,request,live);
            WriteSet.SchemaGuard evidence=WriteSet.requireSchemas(request,live);
            guard.requirePublication(request,live,Collections.emptySet());
            tree.publish(output,()->Thread.currentThread().isInterrupted(),evidence);
            return ApplyResult.exported(output,tree.digests.size(),set.partial).withFiles(exported);
        }
    }

    /** Only successfully created entries belong to this run. A collision must
     * never enter the cleanup list, even when CREATE_NEW loses a race. */
    private static final class OutputDraft implements AutoCloseable {
        final Path root;
        private final BasicFileAttributes parentIdentity;
        private final Map<Path,BasicFileAttributes> owned=new LinkedHashMap<>();
        private final Map<Path,String> digests=new HashMap<>();
        private boolean published;

        OutputDraft(Path requested) throws IOException {
            parentIdentity=directory(requested.getParent());
            root=requested;
        }

        private void open() throws IOException {
            if (!owned.isEmpty()) return;
            requireDirectory(root.getParent(),parentIdentity);
            LocalOutput.createDirectory(root);
            owned.put(root,directory(root));
        }

        private static BasicFileAttributes directory(Path path) throws IOException {
            BasicFileAttributes attrs=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isDirectory() || attrs.isOther() || !path.equals(path.toRealPath()))
                throw new IOException("EXPORT_SCOPE_CONFLICT");
            return attrs;
        }

        private static void requireDirectory(Path path,BasicFileAttributes expected) throws IOException {
            BasicFileAttributes current=directory(path);
            if (expected==null || !expected.isDirectory() || !Objects.equals(expected.fileKey(),current.fileKey()) ||
                    (expected.fileKey()==null && !expected.creationTime().equals(current.creationTime()))) throw new IOException("EXPORT_SCOPE_CONFLICT");
        }

        void add(String key,byte[] data,String digest,BooleanSupplier cancelled) throws IOException {
            open();
            Path target=root.resolve(key).normalize();
            if (target.equals(root) || !target.startsWith(root)) throw new IOException("EXPORT_SCOPE_CONFLICT");
            Path current=root;
            requireDirectory(root,owned.get(root));
            for (Path part:root.relativize(target.getParent())) {
                if (part.toString().isEmpty()) continue;
                current=current.resolve(part);
                if (owned.containsKey(current)) requireDirectory(current,owned.get(current));
                else {
                    if (!Files.notExists(current,LinkOption.NOFOLLOW_LINKS)) throw new IOException("EXPORT_PATH_COLLISION");
                    LocalOutput.createDirectory(current);
                    owned.put(current,directory(current));
                }
            }
            if (owned.containsKey(target)) throw new IOException("EXPORT_PATH_COLLISION");
            WriteJournal.requireSpace(current,data.length);
            try { owned.put(target,WriteJournal.storeOwned(target,data,cancelled)); }
            catch (FileAlreadyExistsException collision) { throw new IOException("EXPORT_PATH_COLLISION"); }
            digests.put(target,digest);
        }

        private void check(Path path,BasicFileAttributes expected,BooleanSupplier cancelled) throws IOException {
            if (expected.isDirectory()) requireDirectory(path,expected);
            else if (WriteSet.hasOtherLinks(path,false) ||
                    !WriteSet.currentHash(path,FileInput.MAX_BYTES,expected,cancelled).equals(digests.get(path)))
                throw new IOException("EXPORT_CONTENT_CHANGED");
        }

        void verify(BooleanSupplier cancelled) throws IOException {
            requireDirectory(root.getParent(),parentIdentity);
            for (Map.Entry<Path,BasicFileAttributes> entry:owned.entrySet()) {
                WriteSet.requireActive(cancelled);
                check(entry.getKey(),entry.getValue(),cancelled);
            }
        }

        void publish(Path output,BooleanSupplier cancelled,WriteSet.SchemaGuard schemas) throws IOException {
            // Hash after the last application callback. An in-place edit can
            // retain both the file key and the original modification time.
            verify(cancelled);
            // Recheck membership after hashing. An unexpected file, directory
            // or link may not ride along with the verified output.
            for (Map.Entry<Path,BasicFileAttributes> entry:owned.entrySet()) {
                WriteSet.requireActive(cancelled);
                Path path=entry.getKey();
                BasicFileAttributes attrs=entry.getValue();
                if (!attrs.isDirectory()) {
                    WriteSet.checkIdentity(attrs,WriteSet.identity(path));
                    LocalOutput.requirePrivateFile(path);
                    continue;
                }
                requireDirectory(path,attrs);
                LocalOutput.requirePrivateDirectory(path);
                try (DirectoryStream<Path> children=Files.newDirectoryStream(path)) {
                    int visited=0;
                    for (Path child:children) {
                        if ((visited++&63)==0) WriteSet.requireActive(cancelled);
                        if (!owned.containsKey(child)) throw new IOException("EXPORT_PATH_COLLISION");
                    }
                } catch (DirectoryIteratorException failure) { throw failure.getCause(); }
            }
            schemas.requireCurrent();
            requireDirectory(root.getParent(),parentIdentity);
            if (!Files.notExists(output,LinkOption.NOFOLLOW_LINKS)) throw new IOException("EXPORT_OUTPUT_CONFLICT");
            Files.move(root,output);
            published=true;
        }

        @Override public void close() throws IOException {
            if (published || owned.isEmpty()) return;
            // A cancelled caller still owns the private draft. Restore its
            // interrupt flag after checking our own files, even on cleanup IO.
            boolean interrupted=Thread.interrupted();
            try {
                requireDirectory(root.getParent(),parentIdentity);
                List<Path> cleanup=new ArrayList<>(owned.keySet());
                IOException failure=null;
                for (int i=cleanup.size()-1;i>=0;i--) {
                    Path path=cleanup.get(i);
                    try {
                        requireDirectory(path.getParent(),path.equals(root)?parentIdentity:owned.get(path.getParent()));
                        check(path,owned.get(path),()->false);
                        Files.delete(path);
                    } catch (IOException problem) {
                        if (failure==null) failure=problem;
                        else if (failure.getSuppressed().length<8) failure.addSuppressed(problem);
                    }
                }
                if (failure!=null) throw failure;
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    static ApplyResult recover(Path path,SourceScope scope,BooleanSupplier cancelled,ProgressTracker progress) throws IOException {
        WriteJournal journal=WriteJournal.read(path,cancelled);
        LocalOutput.requirePrivateDirectory(journal.directory);
        Map<String,Path> files=new TreeMap<>();
        Set<Path> seen=new HashSet<>();
        for (WriteJournal.Record record:journal.records) {
            WriteSet.requireActive(cancelled);
            Path target=scope.resolveWork(record.key);
            if (target==null || !seen.add(target)) throw new IOException("JOURNAL_SCOPE_MISMATCH");
            files.put(record.key,target);
        }
        ApplyResult result=withLocks(files,scope,cancelled,locked->{
            String authority=journal.authority();
            String state=journal.state();
            boolean complete=!state.isEmpty() && !state.equals("ABORTED");
            Set<Target> marked=new HashSet<>();
            for (Target target:locked.byKey.values()) {
                Path receipt=target.receipt(journal.id);
                if (Files.exists(receipt,LinkOption.NOFOLLOW_LINKS)) {
                    if (!authority.equals(readText(receipt))) throw new IOException("JOURNAL_AUTHORITY_MISMATCH");
                    marked.add(target);
                } else if (complete) throw new IOException("JOURNAL_AUTHORITY_MISMATCH");
                if (Files.exists(target.pending,LinkOption.NOFOLLOW_LINKS) &&
                        (!marked.contains(target) || !authority.equals(readText(target.pending))))
                    throw new IOException("JOURNAL_AUTHORITY_MISMATCH");
            }
            if (state.equals("RECOVERED") || state.equals("ABORTED")) {
                clearPending(marked,authority);
                return new ApplyResult("SKIPPED","ALREADY_RECOVERED",journal.manifest(),0);
            }
            ReplacementCount restored=new ReplacementCount();
            try {
                if (!complete) {
                    // The transaction must durably arm every file before it can replace any file.
                    if (marked.isEmpty()) throw new IOException("JOURNAL_AUTHORITY_MISMATCH");
                    // A missing state is not proof that no replacement occurred.
                    // Never disarm a damaged journal over an installed candidate.
                    WriteSet.requireActive(cancelled);
                    BooleanSupplier interrupted=Thread.currentThread()::isInterrupted;
                    for (WriteJournal.Record record:journal.records) {
                        WriteSet.requireActive(interrupted);
                        Target target=locked.byKey.get(record.key);
                        if (!WriteSet.currentHash(target.path,FileInput.MAX_BYTES,target.identity(),interrupted).equals(record.before))
                            return new ApplyResult("RECOVERY_REQUIRED","JOURNAL_STATE_MISSING",journal.manifest(),0);
                    }
                    requireAuthority(journal,authority,state);
                    for (Target target:marked)
                        if (!authority.equals(readText(target.receipt(journal.id))))
                            throw new IOException("JOURNAL_AUTHORITY_MISMATCH");
                    requirePending(marked,authority);
                    journal.mark("ABORTED");
                    clearPending(marked,authority);
                    return new ApplyResult("SKIPPED","TRANSACTION_NOT_ARMED",journal.manifest(),0);
                }
                int count=journal.recoveryCount(state);
                // A damaged or stale cursor must never clear an outstanding
                // change, nor authorize a write outside the recorded prefix.
                List<BasicFileAttributes> untouched=new ArrayList<>(journal.records.size()-count);
                for (int i=count;i<journal.records.size();i++) {
                    WriteSet.requireActive(cancelled);
                    WriteJournal.Record record=journal.records.get(i);
                    Target target=locked.byKey.get(record.key);
                    BasicFileAttributes original=target.identity();
                    requireCurrent(target.path,original,record.before,cancelled);
                    untouched.add(original);
                }
                rollback(journal,locked,authority,progress,cancelled,restored,count,untouched,state);
                return recorded(new ApplyResult("RECOVERED","",journal.manifest(),restored.count),journal.records,"ORIGINAL_VERIFIED");
            } catch (MigrationRequest.SignalFailure failure) {
                return new ApplyResult("RECOVERY_REQUIRED","CANCELLATION_SIGNAL_FAILED",journal.manifest(),restored.count);
            } catch (IOException ex) {
                String code=ApplyResult.recoveryCode(ex,"RECOVERY_CONFLICT_OR_IO");
                return new ApplyResult("RECOVERY_REQUIRED",code,journal.manifest(),restored.count);
            } catch (RuntimeException defect) {
                return new ApplyResult("RECOVERY_REQUIRED","RECOVERY_INTERNAL_FAILURE",journal.manifest(),restored.count).defect(defect);
            }
        });
        return result.status.equals("RECOVERY_REQUIRED")?recorded(result,journal.records,"CHECK_JOURNAL"):result;
    }

    private static final class ReplacementCount {
        int count;
        boolean inFlight;
        String cursor="";

        void arm(WriteJournal journal,int next) throws IOException {
            if (!cursor.equals(journal.state())) throw new IOException("JOURNAL_AUTHORITY_MISMATCH");
            journal.arm(next);
            cursor="PREPARED:"+next;
        }
    }

    private static void rollback(WriteJournal journal,Locked locked,String authority,ProgressTracker progress,
                                 BooleanSupplier cancelled,ReplacementCount restored,int installedCount,
                                 List<BasicFileAttributes> untouched,String state) throws IOException {
        List<BasicFileAttributes> identities=new ArrayList<>();
        List<Boolean> needsRestore=new ArrayList<>();
        for (int i=0;i<installedCount;i++) {
            WriteSet.requireActive(cancelled);
            WriteJournal.Record record=journal.records.get(i);
            Target target=locked.byKey.get(record.key);
            BasicFileAttributes identity=target.identity();
            String actual=WriteSet.currentHash(target.path,FileInput.MAX_BYTES,identity,cancelled);
            if (!actual.equals(record.before) && !actual.equals(record.after)) throw new IOException("RECOVERY_SOURCE_CHANGED");
            // Identical bytes can be a later user edit. Never stamp a
            // different file with the journal time to manufacture a match.
            if (actual.equals(record.before) && !record.modified().equals(identity.lastModifiedTime()))
                throw new IOException("SOURCE_ATTRIBUTES_CHANGED");
            target.requirePermissions(identity,record.permissionsHash);
            target.verifyExtendedPermissions(cancelled);
            WriteJournal.requireBlob(journal.original(i),record.before,cancelled);
            identities.add(identity);
            needsRestore.add(actual.equals(record.after));
        }
        // Explicit recovery can start long after COMMITTED removed its markers.
        // Arm the complete set before replacing anything, including paths already
        // restored during a previous attempt. Cancellation leaves a resumable set.
        requireAuthority(journal,authority,state);
        // A locked but byte-identical file has no journal record or receipt.
        List<Target> armed=new ArrayList<>(journal.records.size());
        for (WriteJournal.Record record:journal.records) {
            WriteSet.requireActive(cancelled);
            Target target=locked.byKey.get(record.key);
            armed.add(target);
            if (!authority.equals(readText(target.receipt(journal.id)))) throw new IOException("JOURNAL_AUTHORITY_MISMATCH");
            if (Files.notExists(target.pending,LinkOption.NOFOLLOW_LINKS))
                WriteJournal.store(target.pending,authority.getBytes(StandardCharsets.UTF_8));
            if (!authority.equals(readText(target.pending))) throw new IOException("JOURNAL_AUTHORITY_MISMATCH");
            WriteJournal.forceDirectory(target.store);
        }
        for (int i=installedCount-1;i>=0;i--) if (needsRestore.get(i)) {
            WriteSet.requireActive(cancelled);
            WriteJournal.Record record=journal.records.get(i);
            Target target=locked.byKey.get(record.key);
            progress.task(record.key,"RESTORE");
            WriteSet.requireActive(cancelled);
            BasicFileAttributes current=identities.get(i);
            target.replace(blob(journal.original(i),record.before),current,record.modified(),record,cancelled,restored,journal,authority,state,null,null);
            identities.set(i,target.identity());
        }
        // The last application callback must precede every final hash check.
        // Explicit recovery checks the untouched suffix too. Automatic rollback
        // owns only the prefix that this transaction actually replaced.
        WriteSet.requireActive(cancelled);
        BooleanSupplier interrupted=Thread.currentThread()::isInterrupted;
        identities.addAll(untouched);
        for (int i=0;i<identities.size();i++) {
            WriteSet.requireActive(interrupted);
            WriteJournal.Record record=journal.records.get(i);
            Target target=locked.byKey.get(record.key);
            BasicFileAttributes current=identities.get(i);
            verifyIdentity(current,target.identity());
            if (!record.modified().equals(current.lastModifiedTime())) throw new IOException("SOURCE_ATTRIBUTES_CHANGED");
            target.requirePermissions(current,record.permissionsHash);
            target.verifyExtendedPermissions(interrupted);
            requireCurrent(target.path,current,record.before,interrupted);
        }
        requireArmed(journal,armed,authority,state);
        journal.mark("RECOVERED");
        clearPending(armed,authority);
    }

    private static void requireAuthority(WriteJournal journal,String authority,String state) throws IOException {
        if (!authority.equals(journal.authority()) || !state.equals(journal.state()))
            throw new IOException("JOURNAL_AUTHORITY_MISMATCH");
    }

    private static void requireArmed(WriteJournal journal,Collection<Target> targets,String authority,String state)
            throws IOException {
        for (Target target:targets) target.requireMarkers(journal,authority);
        requireAuthority(journal,authority,state);
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("CANCELLED");
    }

    private static void requirePending(Collection<Target> targets,String authority) throws IOException {
        for (Target target:targets)
            if (!Files.notExists(target.pending,LinkOption.NOFOLLOW_LINKS) && !authority.equals(readText(target.pending)))
                throw new IOException("JOURNAL_AUTHORITY_MISMATCH");
    }

    private static String readText(Path path) throws IOException {
        return new String(FileInput.readLocal(path,8192),StandardCharsets.UTF_8);
    }
    private static void clearPending(Collection<Target> targets,String authority) throws IOException {
        requirePending(targets,authority);
        for (Target target:targets) if (!Files.notExists(target.pending,LinkOption.NOFOLLOW_LINKS)) {
            if (!authority.equals(readText(target.pending))) throw new IOException("JOURNAL_AUTHORITY_MISMATCH");
            Files.delete(target.pending);
            WriteJournal.forceDirectory(target.store);
        }
    }
    private static byte[] blob(Path file,String expected) throws IOException {
        byte[] bytes=PlanVerifier.read(file);
        requireDigest(bytes,expected);
        return bytes;
    }
    private static void requireCurrent(Path path,BasicFileAttributes current,String expected,BooleanSupplier cancelled)
            throws IOException {
        if (!WriteSet.currentHash(path,FileInput.MAX_BYTES,current,cancelled).equals(expected))
            throw new IOException("SOURCE_OR_BACKUP_HASH_MISMATCH");
    }
    private static void requireDigest(byte[] value,String expected) throws IOException {
        if (!FileInput.hash(value).equals(expected)) throw new IOException("SOURCE_OR_BACKUP_HASH_MISMATCH");
    }
    private static void verifyIdentity(BasicFileAttributes expected,BasicFileAttributes actual) throws IOException {
        if (expected==null || expected.fileKey()==null && File.separatorChar!='\\') throw new IOException("SOURCE_CHANGED");
        WriteSet.checkIdentity(expected,actual);
    }
    // A second valid diff is not proof that the user left the index alone.
    // Retain only the tracked entry and status, never source or diff contents.
    private static final class GitGuard {
        final WriteSet.FilePatch file;
        final boolean allowDirty;
        final MigrationRequest request;
        final MigrationResult live;
        final Path veto;
        final String snapshot;

        GitGuard(WriteSet.FilePatch file,boolean allowDirty,byte[] before,MigrationRequest request,
                 MigrationResult live,Path veto) throws IOException {
            this.file=file;
            this.allowDirty=allowDirty;
            this.request=request;
            this.live=live;
            this.veto=veto;
            snapshot=checkGit(file,allowDirty,before,request,live,request.cancelled);
        }

        void requireCurrent(BooleanSupplier interrupted) throws IOException {
            if (!snapshot.equals(checkGit(file,allowDirty,null,request,live,interrupted)))
                throw new IOException("GIT_SOURCE_DIRTY");
        }
    }

    // Git check-attr echoes the spelling supplied, while the index always uses '/'.
    private static String gitPath(Path relative) {
        return relative.toString().replace(File.separatorChar,'/');
    }

    private static String checkGit(WriteSet.FilePatch file,boolean allowDirty,byte[] before,
                                   MigrationRequest request,MigrationResult live,BooleanSupplier cancelled) throws IOException {
        Path path=file.path;
        for (Path dir=path.getParent();dir!=null;dir=dir.getParent()) {
            WriteSet.requireActive(cancelled);
            BasicFileAttributes marker;
            try { marker=Files.readAttributes(dir.resolve(".git"),BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS); }
            catch (NoSuchFileException absent) { continue; }
            catch (IOException | SecurityException denied) { throw new IOException("GIT_STATUS_UNAVAILABLE"); }
            if (marker.isSymbolicLink() || marker.isOther() || !(marker.isDirectory() || marker.isRegularFile()))
                throw new IOException("GIT_STATUS_UNAVAILABLE");
            Path relative=dir.relativize(path);
            List<String> attributes=Arrays.asList("check-attr","-z","filter","working-tree-encoding","--",gitPath(relative));
            String filter=git(dir,cancelled,attributes);
            java.nio.charset.Charset encoding=requireGitAttributes(filter,relative);
            List<String> index=Arrays.asList("ls-files","-v","--stage","-z","--",gitPath(relative));
            String tracked=git(dir,cancelled,index);
            requireTrackedFile(tracked,relative);
            List<String> status=Arrays.asList("status","--porcelain=v2","-z","--untracked-files=all","--",gitPath(relative));
            String dirty=git(dir,cancelled,status);
            String changes="";
            if (!dirty.isEmpty()) {
                if (!allowDirty) throw new IOException("GIT_SOURCE_DIRTY");
                changes=requireDirtyFile(dirty,relative,tracked);
            }
            if (!dirty.isEmpty() || encoding!=null) {
                byte[] original=before!=null?before:WriteSet.unchanged(path,request.limits.maxFileBytes,
                        WriteSet.identity(path),cancelled);
                SourceDocument text;
                try { text=file.document(original,request,live); }
                catch (java.nio.charset.CharacterCodingException ex) { throw new IOException("GIT_DIRTY_COORDINATE_UNAVAILABLE"); }
                if (encoding!=null && !text.matchesEncoding(encoding)) throw new IOException("GIT_FILTER_CONTEXT_REQUIRED");
                if (!dirty.isEmpty()) verifyGitDiff(dir,relative,changes,original,text,file.edits,cancelled);
                if (!dirty.equals(git(dir,cancelled,status))) throw new IOException("GIT_SOURCE_DIRTY");
            }
            if (!tracked.equals(git(dir,cancelled,index)) || !filter.equals(git(dir,cancelled,attributes)))
                throw new IOException("GIT_SOURCE_DIRTY");
            return dir.toString()+'\0'+tracked+dirty+filter;
        }
        return "";
    }

    private static void verifyGitDiff(Path dir,Path relative,String dirty,byte[] original,SourceDocument text,
                                      List<TextEdit> edits,BooleanSupplier cancelled) throws IOException {
        requireGitLines(original,text.text,cancelled);
        String working=dirty.charAt(1)=='M'?diff(dir,relative,cancelled,false):null;
        String staged=dirty.charAt(0)=='M'?diff(dir,relative,cancelled,true):null;
        validateDirtyRanges(text.text,working,staged,edits,cancelled);
    }

    // All Git responses are NUL-delimited and must describe the same
    // literal path, including embedded tabs, spaces and newlines.
    // Porcelain v2 ordinary record. Keep the entire record in the guard:
    // identical XY flags can describe different HEAD blobs after a checkout.
    // Splitting only the fixed header preserves spaces and tabs in the path.
    static String requireDirtyFile(String status,Path relative,String tracked) throws IOException {
        String path=gitPath(relative);
        String[] fields=status==null?new String[0]:status.split(" ",9);
        if (fields.length!=9 || !"1".equals(fields[0]) || !"N...".equals(fields[2]) ||
                !Arrays.asList(".M","M.","MM").contains(fields[1]) ||
                !fields[3].matches("100(?:644|755)") || !fields[4].matches("100(?:644|755)") ||
                !fields[5].matches("100(?:644|755)") || !fields[6].matches("[0-9a-f]{40}|[0-9a-f]{64}") ||
                fields[6].length()!=fields[7].length() || !fields[8].equals(path+'\0') ||
                !("H "+fields[4]+" "+fields[7]+" 0\t"+fields[8]).equals(tracked))
            throw new IOException("GIT_SOURCE_DIRTY");
        if (fields[1].charAt(0)=='.' && (!fields[3].equals(fields[4]) || !fields[6].equals(fields[7])))
            throw new IOException("GIT_SOURCE_DIRTY");
        return fields[1];
    }

    static java.nio.charset.Charset requireGitAttributes(String attributes,Path relative) throws IOException {
        java.nio.charset.Charset encoding=null;
        String path=gitPath(relative);
        int offset=0;
        for (String key:Arrays.asList("filter","working-tree-encoding")) {
            String prefix=path+'\0'+key+'\0';
            if (attributes==null || !attributes.startsWith(prefix,offset)) throw new IOException("GIT_FILTER_CONTEXT_REQUIRED");
            offset+=prefix.length();
            int end=attributes.indexOf('\0',offset);
            if (end<0) throw new IOException("GIT_FILTER_CONTEXT_REQUIRED");
            String mode=attributes.substring(offset,end);
            if (!mode.equals("unspecified") && !mode.equals("unset")) {
                if (key.equals("filter")) throw new IOException("GIT_FILTER_CONTEXT_REQUIRED");
                try { encoding=SourceDocument.encoding(mode); }
                catch (IllegalArgumentException invalid) { throw new IOException("GIT_FILTER_CONTEXT_REQUIRED"); }
            }
            offset=end+1;
        }
        if (offset!=attributes.length()) throw new IOException("GIT_FILTER_CONTEXT_REQUIRED");
        return encoding;
    }

    static void requireTrackedFile(String tracked,Path relative) throws IOException {
        // ls-files -v --stage -z. Require one ordinary, stage-zero entry;
        // retain the full path even when it contains tabs or line breaks.
        int tab=tracked.indexOf('\t');
        String path=gitPath(relative);
        if (tab<0 || tab>80 || path.indexOf('\uFFFD')>=0 ||
                !tracked.substring(0,tab).matches("H 100(?:644|755) (?:[0-9a-f]{40}|[0-9a-f]{64}) 0") ||
                !tracked.substring(tab+1).equals(path+'\0'))
            throw new IOException("GIT_SOURCE_TRACKING_REQUIRED");
    }

    // Git hunk positions count raw LF bytes. Reject binary or multi-byte
    // line boundaries that cannot be reconciled with the decoded document.
    static void requireGitLines(byte[] bytes,String text,BooleanSupplier cancelled) throws IOException {
        int offset=0;
        String failure="GIT_DIRTY_COORDINATE_UNAVAILABLE";
        for (int i=0;i<bytes.length;i++) {
            if ((i&65535)==0) WriteSet.requireActive(cancelled);
            if (bytes[i]==0) throw new IOException(failure);
            if (bytes[i]!='\n') continue;
            int lf=text.indexOf('\n',offset);
            if (lf<0) throw new IOException(failure);
            offset=lf+1;
        }
        if (text.indexOf('\n',offset)>=0 || text.indexOf('\0')>=0 ||
                (bytes.length>0 && bytes[bytes.length-1]=='\n')!=text.endsWith("\n")) throw new IOException(failure);
    }

    private static String diff(Path directory,Path relative,BooleanSupplier cancelled,boolean staged) throws IOException {
        List<String> args=new ArrayList<>(Arrays.asList("diff","--no-ext-diff","--no-textconv","--no-color",
                "--no-renames","--unified=0","--inter-hunk-context=0"));
        if (staged) args.add("--cached");
        args.add("--");
        args.add(gitPath(relative));
        return git(directory,cancelled,args);
    }

    /** Translate unchanged working-tree lines to the index, then to HEAD.
     * Keep both comparisons even if one user edit cancels the other. */
    static void validateDirtyRanges(String text,String working,String staged,List<TextEdit> edits) throws IOException {
        validateDirtyRanges(text,working,staged,edits,()->false);
    }

    static void validateDirtyRanges(String text,String working,String staged,List<TextEdit> edits,
                                    BooleanSupplier cancelled) throws IOException {
        WriteSet.requireActive(cancelled);
        List<Span> lines=new ArrayList<>(edits.size());
        int offset=0,line=0;
        for (TextEdit edit:edits) {
            if (edit==null || !edit.matchesSource(text) || edit.range.start<offset)
                throw new IOException("GIT_DIRTY_COORDINATE_UNAVAILABLE");
            line=scanLines(text,offset,edit.range.start,line,cancelled);
            int first=line;
            line=scanLines(text,edit.range.start,edit.range.end,line,cancelled);
            offset=edit.range.end;
            // Include the following line when an edit removes its leading newline.
            lines.add(new Span(first,line+1));
        }
        line=scanLines(text,offset,text.length(),line,cancelled);
        int count=line+(text.isEmpty() || text.endsWith("\n")?0:1);
        if (working!=null) count=translateCleanLines(working,lines,count,cancelled);
        if (staged!=null) translateCleanLines(staged,lines,count,cancelled);
    }

    private static int scanLines(String text,int start,int end,int line,BooleanSupplier cancelled) throws IOException {
        for (int i=start;i<end;i++) {
            if ((i&65535)==0) WriteSet.requireActive(cancelled);
            if (text.charAt(i)=='\n') line++;
        }
        return line;
    }

    private static final java.util.regex.Pattern HUNK=java.util.regex.Pattern.compile(
            "(?dm)^@@ -([0-9]+)(?:,([0-9]+))? [+]([0-9]+)(?:,([0-9]+))? @@");
    private static int translateCleanLines(String diff,List<Span> edits,int lineCount,BooleanSupplier cancelled) throws IOException {
        java.util.regex.Matcher hunk=HUNK.matcher(diff);
        String invalid="GIT_DIRTY_COORDINATE_UNAVAILABLE";
        int previousNew=0,previousOld=0,next=0,inspected=0;
        boolean found=false;
        while (hunk.find()) {
            if ((inspected++&255)==0) WriteSet.requireActive(cancelled);
            found=true;
            int oldCount=parseCoordinate(hunk.group(2)),newCount=parseCoordinate(hunk.group(4));
            int oldStart=parseCoordinate(hunk.group(1))-(oldCount==0?0:1);
            int newStart=parseCoordinate(hunk.group(3))-(newCount==0?0:1);
            if (oldStart<previousOld || newStart<previousNew || oldStart-previousOld!=newStart-previousNew ||
                    (long)newStart+newCount>lineCount || (long)oldStart+oldCount>FileInput.MAX_BYTES ||
                    oldCount==0 && newCount==0) throw new IOException(invalid);
            while (next<edits.size()) {
                Span edit=edits.get(next);
                if (edit.start>=newStart+newCount && !(newCount==0 && edit.start==newStart)) break;
                if (edit.end>newStart || newCount==0 && edit.end==newStart) throw new IOException("GIT_PATCH_OVERLAP");
                edits.set(next++,shift(edit,previousOld-previousNew));
            }
            previousNew=newStart+newCount;
            previousOld=oldStart+oldCount;
        }
        if (!found || (long)lineCount+previousOld-previousNew>FileInput.MAX_BYTES) throw new IOException(invalid);
        for (;next<edits.size();next++) edits.set(next,shift(edits.get(next),previousOld-previousNew));
        return lineCount+previousOld-previousNew;
    }

    private static Span shift(Span lines,int delta) {
        return delta==0?lines:new Span(lines.start+delta,lines.end+delta);
    }

    private static int parseCoordinate(String text) throws IOException {
        if (text==null) return 1;
        try { return Integer.parseInt(text); }
        catch (NumberFormatException invalid) { throw new IOException("GIT_DIRTY_COORDINATE_UNAVAILABLE"); }
    }

    private static String git(Path directory,BooleanSupplier cancelled,List<String> args) throws IOException {
        List<String> command=new ArrayList<>(Arrays.asList("git","--no-optional-locks","--literal-pathspecs","-c","core.fsmonitor=false","-C",directory.toString()));
        command.addAll(args);
        ProcessBuilder builder=new ProcessBuilder(command);
        builder.environment().keySet().removeIf(name->name.regionMatches(true,0,"GIT_",0,4));
        builder.environment().put("GIT_NO_LAZY_FETCH","1");
        builder.environment().put("GIT_TERMINAL_PROMPT","0");
        return process(builder,"GIT_STATUS_UNAVAILABLE",cancelled,"diff".equals(args.get(0)));
    }

    // Keep only zero-context hunk coordinates. Payload and function context
    // can contain private data or use an encoding different from the index.
    static final class HunkHeaders {
        private final StringBuilder headers=new StringBuilder();
        private final StringBuilder header=new StringBuilder(56);
        private boolean skip;
        void accept(byte[] bytes,int count) throws IOException {
            for (int i=0;i<count;i++) {
                int ch=bytes[i]&255;
                if (ch=='\n') {
                    if (header.length()!=0) throw invalid();
                    skip=false;
                } else if (!skip) {
                    int n=header.length();
                    if (n==0 && ch!='@') { skip=true; continue; }
                    if (n>=56 || ch>127) throw invalid();
                    header.append((char)ch);
                    if (n>2 && ch=='@' && header.charAt(n-1)=='@') {
                        if (!HUNK.matcher(header).matches()) throw invalid();
                        headers.append(header).append('\n');
                        header.setLength(0);
                        skip=true;
                    }
                }
            }
        }
        String finish() throws IOException {
            if (header.length()!=0) throw invalid();
            return headers.toString();
        }
        private static IOException invalid() { return new IOException("GIT_DIRTY_COORDINATE_UNAVAILABLE"); }
    }

    private static String process(ProcessBuilder builder,String failureCode,BooleanSupplier cancelled) throws IOException {
        return process(builder,failureCode,cancelled,false);
    }

    private static String process(ProcessBuilder builder,String failureCode,BooleanSupplier cancelled,boolean diff)
            throws IOException {
        WriteSet.requireActive(cancelled);
        // Diagnostics cannot be parsed as status records or patch hunk headers.
        builder.redirectErrorStream(false);
        Process child=builder.start();
        try (InputStream stream=child.getInputStream(); InputStream errors=child.getErrorStream()) {
            child.getOutputStream().close();
            ByteArrayOutputStream text=new ByteArrayOutputStream();
            HunkHeaders headers=diff?new HunkHeaders():null;
            int received=0;
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            byte[] buffer=new byte[8192];
            while (child.isAlive() || stream.available()>0) {
                WriteSet.requireActive(cancelled);
                if (errors.available()>0 || System.nanoTime()-deadline>=0) throw new IOException(failureCode);
                int available=stream.available();
                if (available>0) {
                    int count=stream.read(buffer,0,Math.min(available,buffer.length));
                    if (count<=0 || count>FileInput.MAX_BYTES-received) throw new IOException(failureCode);
                    received+=count;
                    if (headers!=null) headers.accept(buffer,count);
                    else text.write(buffer,0,count);
                }
                else child.waitFor(20,TimeUnit.MILLISECONDS);
            }
            WriteSet.requireActive(cancelled);
            if (child.exitValue()!=0 || errors.available()>0) throw new IOException(failureCode);
            if (headers!=null) return headers.finish();
            return new String(text.toByteArray(),StandardCharsets.UTF_8);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("CANCELLED");
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                boolean interrupted=Thread.interrupted();
                try { child.waitFor(1,TimeUnit.SECONDS); }
                catch (InterruptedException stop) { interrupted=true; }
                finally { if (interrupted) Thread.currentThread().interrupt(); }
            }
        }
    }
}
