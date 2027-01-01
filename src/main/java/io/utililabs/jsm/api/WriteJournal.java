package io.utililabs.jsm.api;

import com.google.gson.*;
import io.utililabs.jsm.source.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Immutable write-ahead manifest. Mutable state is a separate atomic record. */
final class WriteJournal {
    static final int SCHEMA=1;
    static final class Record {
        final String key,before,after,permissionsHash;
        final long modifiedNanos;
        Record(String key,String before,String after,FileTime modified,String permissionsHash) {
            this.permissionsHash=permissionsHash;
            this.key=key; this.before=before; this.after=after;
            modifiedNanos=modified.to(TimeUnit.NANOSECONDS);
        }
        FileTime modified() { return FileTime.from(modifiedNanos,TimeUnit.NANOSECONDS); }
    }

    final Path directory;
    final UUID id;
    final String planHash;
    private final String manifestHash;
    final List<Record> records;
    private WriteJournal(Path directory,UUID id,String planHash,List<Record> records,String manifestHash) {
        this.manifestHash=manifestHash;
        this.directory=directory; this.id=id; this.planHash=planHash;
        this.records=Collections.unmodifiableList(new ArrayList<>(records));
    }
    Path manifest() { return directory.resolve("journal.json"); }
    Path original(int i) { return directory.resolve(String.format(Locale.ROOT,"%08d.before",i)); }
    Path candidate(int i) { return directory.resolve(String.format(Locale.ROOT,"%08d.after",i)); }
    String state() throws IOException {
        Path path=directory.resolve("state");
        try {
            String state=new String(FileInput.readLocal(path,32),StandardCharsets.US_ASCII);
            if (state.startsWith("PREPARED:")) {
                recoveryCount(state);
                return state;
            }
            if (!Arrays.asList("PREPARED","COMMITTED","ABORTED","RECOVERED").contains(state))
                throw new IOException("JOURNAL_STATE_INVALID");
            return state;
        } catch (NoSuchFileException incomplete) { return ""; }
    }

    // The write-ahead cursor includes the move about to start. Legacy
    // PREPARED journals have no cursor and require a full digest comparison.
    int recoveryCount(String state) throws IOException {
        if (!state.startsWith("PREPARED:")) return records.size();
        String digits=state.substring("PREPARED:".length());
        if (!digits.matches("0|[1-9][0-9]{0,9}")) throw new IOException("JOURNAL_STATE_INVALID");
        long count=Long.parseLong(digits);
        if (count>records.size()) throw new IOException("JOURNAL_STATE_INVALID");
        return (int)count;
    }

    void arm(int count) throws IOException {
        if (count<0 || count>records.size()) throw new IOException("JOURNAL_STATE_INVALID");
        mark("PREPARED:"+count);
    }

    static WriteJournal prepare(Path directory,UUID id,String planHash,List<Record> records) throws IOException {
        return prepare(directory,id,planHash,records,()->false);
    }

    static WriteJournal prepare(Path directory,UUID id,String planHash,List<Record> records,
                                java.util.function.BooleanSupplier cancelled) throws IOException {
        // Stream directly to the private journal. Before the receipts and
        // PREPARED state exist, a partial manifest has no write authority.
        Map<String,Object> manifest=new LinkedHashMap<>();
        manifest.put("schemaVersion",SCHEMA);
        manifest.put("transaction",id.toString());
        manifest.put("planSha256",planHash);
        manifest.put("files",records);
        java.security.MessageDigest digest=ContentHash.sha256();
        Path path=directory.resolve("journal.json");
        BasicFileAttributes created=null;
        int[] written={0};
        try (FileChannel channel=LocalOutput.createFile(path)) {
            created=WriteSet.identity(path);
            if (created.size()!=0) throw new IOException("SOURCE_CHANGED");
            OutputStream output=new OutputStream() {
                @Override public void write(int b) throws IOException { write(new byte[]{(byte)b},0,1); }
                @Override public void write(byte[] data,int offset,int length) throws IOException {
                    WriteSet.requireActive(cancelled);
                    ByteBuffer bytes=ByteBuffer.wrap(data,offset,length);
                    try { writeFully(channel,bytes); }
                    finally {
                        int count=bytes.position()-offset;
                        digest.update(data,offset,count);
                        written[0]=Math.addExact(written[0],count);
                    }
                }
            };
            try { PlanVerifier.writeReplay(manifest,output); }
            catch (IOException failure) {
                if (FileInput.hasCode(failure,"REPLAY_DOCUMENT_LIMIT")) throw new IOException("JOURNAL_SIZE_LIMIT");
                throw failure;
            }
            channel.force(true);
        } catch (IOException | RuntimeException failure) {
            if (created!=null && created.size()==0)
                discardManifest(path,created,written[0],digest,failure);
            throw failure;
        }
        try {
            forceDirectory(directory);
        } catch (IOException | RuntimeException failure) {
            discardManifest(path,created,written[0],digest,failure);
            throw failure;
        }
        return new WriteJournal(directory,id,planHash,records,ContentHash.hex(digest.digest()));
    }

    private static void discardManifest(Path path,BasicFileAttributes created,int written,
                                        java.security.MessageDigest digest,Exception failure) {
        boolean interrupted=Thread.interrupted();
        try {
            requireOwnedDigest(path,created,written,ContentHash.hex(digest.digest()));
            Files.delete(path);
        } catch (IOException | SecurityException cleanup) {
            failure.addSuppressed(cleanup);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    void requireRecoveryData(java.util.function.BooleanSupplier cancelled) throws IOException {
        for (int i=0;i<records.size();i++) {
            WriteSet.requireActive(cancelled);
            requireRecoveryData(i,cancelled);
        }
    }

    void requireRecoveryData(int slot,java.util.function.BooleanSupplier cancelled) throws IOException {
        if (slot<0 || slot>=records.size()) throw new IOException("JOURNAL_STATE_INVALID");
        Record record=records.get(slot);
        requireBlob(original(slot),record.before,cancelled);
        requireBlob(candidate(slot),record.after,cancelled);
    }

    static void requireBlob(Path path,String expected,java.util.function.BooleanSupplier cancelled) throws IOException {
        if (!WriteSet.currentHash(path,FileInput.MAX_BYTES,WriteSet.identity(path),cancelled).equals(expected))
            throw new IOException("SOURCE_OR_BACKUP_HASH_MISMATCH");
    }

    static WriteJournal read(Path path) throws IOException { return read(path,()->false); }

    static WriteJournal read(Path path,java.util.function.BooleanSupplier cancelled) throws IOException {
        WriteSet.requireActive(cancelled);
        Path absolute=FileInput.checkedAbsolute(path);
        if (absolute.getFileName()==null || FileInput.linkedParent(absolute) || !absolute.equals(absolute.toRealPath()) || !absolute.getFileName().toString().equals("journal.json"))
            throw new IOException("JOURNAL_PATH_INVALID");
        JsonObject doc;
        byte[] contents=PlanVerifier.read(absolute,cancelled);
        try { doc=PlanVerifier.object(contents,cancelled); }
        catch (IllegalArgumentException ex) { throw new IOException("JOURNAL_FORMAT_INVALID"); }
        if (!PlanVerifier.exact(new JsonPrimitive(SCHEMA),doc.get("schemaVersion"))) throw new IOException("JOURNAL_FORMAT_INVALID");
        UUID id;
        try { id=UUID.fromString(string(doc,"transaction")); }
        catch (IllegalArgumentException ex) { throw new IOException("JOURNAL_FORMAT_INVALID"); }
        if (!id.toString().equals(string(doc,"transaction"))) throw new IOException("JOURNAL_FORMAT_INVALID");
        String plan=digest(doc,"planSha256");
        JsonElement files=doc.get("files");
        if (files==null || !files.isJsonArray() || files.getAsJsonArray().size()==0)
            throw new IOException("JOURNAL_FORMAT_INVALID");
        List<Record> records=new ArrayList<>();
        Set<String> keys=new HashSet<>();
        for (JsonElement file:files.getAsJsonArray()) {
            WriteSet.requireActive(cancelled);
            if (!file.isJsonObject()) throw new IOException("JOURNAL_FORMAT_INVALID");
            JsonObject row=file.getAsJsonObject();
            String key=string(row,"key");
            if (!keys.add(key)) throw new IOException("JOURNAL_DUPLICATE_SOURCE");
            String before=digest(row,"before"),after=digest(row,"after");
            if (before.equals(after)) throw new IOException("JOURNAL_FORMAT_INVALID");
            long time;
            JsonElement nanos=row.get("modifiedNanos");
            if (nanos==null || !nanos.isJsonPrimitive() || !nanos.getAsJsonPrimitive().isNumber())
                throw new IOException("JOURNAL_FORMAT_INVALID");
            try { time=Long.parseLong(nanos.getAsString()); }
            catch (NumberFormatException ex) { throw new IOException("JOURNAL_FORMAT_INVALID"); }
            if (!PlanVerifier.exact(new JsonPrimitive(time),row.get("modifiedNanos")))
                throw new IOException("JOURNAL_FORMAT_INVALID");
            records.add(new Record(key,before,after,FileTime.from(time,TimeUnit.NANOSECONDS),
                    row.has("permissionsHash")?digest(row,"permissionsHash"):null));
        }
        return new WriteJournal(absolute.getParent(),id,plan,records,FileInput.hash(contents));
    }

    String authority() throws IOException {
        if (!manifestHash.equals(FileInput.hash(PlanVerifier.read(manifest()))))
            throw new IOException("JOURNAL_AUTHORITY_MISMATCH");
        return manifest()+"\n"+manifestHash;
    }
    private static String digest(JsonObject doc,String key) throws IOException {
        String text=string(doc,key);
        if (!text.matches("[0-9a-f]{64}")) throw new IOException("JOURNAL_FORMAT_INVALID");
        return text;
    }
    private static String string(JsonObject doc,String key) throws IOException {
        JsonElement value=doc.get(key);
        if (value==null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw new IOException("JOURNAL_FORMAT_INVALID");
        return value.getAsString();
    }

    private static void writeFully(FileChannel channel,ByteBuffer bytes) throws IOException {
        while (bytes.hasRemaining()) if (channel.write(bytes)<=0) throw new IOException("JOURNAL_SYNC_UNAVAILABLE");
    }

    static void requireSpace(Path directory,long bytes) throws IOException {
        LocalOutput.requireSpace(directory,bytes);
    }

    static void store(Path path,byte[] contents) throws IOException {
        store(path,contents,()->false);
    }

    static void store(Path path,byte[] contents,java.util.function.BooleanSupplier cancelled) throws IOException {
        storeOwned(path,contents,cancelled);
    }

    static BasicFileAttributes storeOwned(Path path,byte[] contents,java.util.function.BooleanSupplier cancelled) throws IOException {
        WriteSet.requireActive(cancelled);
        ByteBuffer buffer=ByteBuffer.wrap(contents);
        BasicFileAttributes created=null;
        try (FileChannel channel=LocalOutput.createFile(path)) {
            created=WriteSet.identity(path);
            if (created.size()!=0) throw new IOException("SOURCE_CHANGED");
            while (buffer.position()<contents.length) {
                WriteSet.requireActive(cancelled);
                buffer.limit(buffer.position()+Math.min(65536,contents.length-buffer.position()));
                writeFully(channel,buffer);
            }
            channel.force(true);
            BasicFileAttributes completed=WriteSet.identity(path);
            if (!FileInput.sameWrittenFile(created,completed) || completed.size()!=contents.length ||
                    WriteSet.hasOtherLinks(path,false)) throw new IOException("SOURCE_CHANGED");
            return completed;
        } catch (IOException | RuntimeException failure) {
            if (created!=null && created.size()==0) {
                boolean interrupted=Thread.interrupted();
                try { discardPartial(path,created,contents,buffer.position()); }
                catch (IOException | SecurityException cleanup) { failure.addSuppressed(cleanup); }
                finally { if (interrupted) Thread.currentThread().interrupt(); }
            }
            throw failure;
        }
    }

    private static void requireOwnedBytes(Path path,BasicFileAttributes created,byte[] data,int written) throws IOException {
        java.security.MessageDigest digest=ContentHash.sha256();
        digest.update(data,0,written);
        requireOwnedDigest(path,created,written,ContentHash.hex(digest.digest()));
    }

    private static void requireOwnedDigest(Path path,BasicFileAttributes created,int written,String expected) throws IOException {
        BasicFileAttributes current=WriteSet.identity(path);
        if (!FileInput.sameWrittenFile(created,current) || current.size()!=written ||
                WriteSet.hasOtherLinks(path,false)) throw new IOException("SOURCE_CHANGED");
        if (!WriteSet.currentHash(path,written,current,()->false).equals(expected))
            throw new IOException("SOURCE_CHANGED");
        WriteSet.checkIdentity(current,WriteSet.identity(path));
    }

    private static void discardPartial(Path path,BasicFileAttributes created,byte[] data,int written) throws IOException {
        requireOwnedBytes(path,created,data,written);
        Files.delete(path);
    }

    void mark(String state) throws IOException {
        Path stage=directory.resolve("state-"+UUID.randomUUID()+".tmp");
        Path published=directory.resolve("state");
        byte[] payload=state.getBytes(StandardCharsets.US_ASCII);
        BasicFileAttributes created=storeOwned(stage,payload,()->false);
        try {
            requireOwnedBytes(stage,created,payload,payload.length);
            if (WindowsFiles.supports(directory)) WindowsFiles.publish(stage,published);
            else Files.move(stage,published,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException failure) {
            try { discardPartial(stage,created,payload,payload.length); }
            catch (IOException | SecurityException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        // The temporary path no longer belongs to us once move returns.
        forceDirectory(directory);
        requireOwnedBytes(published,created,payload,payload.length);
    }

    static void forceDirectory(Path directory) throws IOException {
        // NTFS publication uses MOVEFILE_WRITE_THROUGH after flushing the file.
        if (WindowsFiles.supports(directory)) return;
        try (FileChannel channel=FileChannel.open(directory,StandardOpenOption.READ)) { channel.force(true); }
    }
}
