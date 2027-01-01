package io.utililabs.jsm.api;

import com.google.gson.*;
import io.utililabs.jsm.internal.InputSnapshot;
import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;
import io.utililabs.jsm.source.FileInput;
import io.utililabs.jsm.sql.StrictJson;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** Optional, read-only projection of JAA r9 records. Raw evidence and SQL never leave this adapter. */
public final class JaaImpact {
    private static final Pattern ID=Pattern.compile("[A-Z][A-Z0-9_]{0,31}-[0-9a-f]{64}");
    private static final Pattern VERSION=Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}");

    /** Independent identity mapping captured with the original report, not derived from current SQL. */
    public static final class Anchor {
        final String sqlId,path,queryId,sha256,module,reportSha256;
        final int offset;
        /**
         * Link a report record to its physical source and report snapshots.
         * @param sqlId JAA statement identity
         * @param module source module
         * @param path source file identity
         * @param queryId local query identity
         * @param sourceOffset original source position
         * @param sha256 source SHA-256
         * @param reportSha256 JAA report SHA-256
         */
        public Anchor(String sqlId,String module,String path,String queryId,int sourceOffset,String sha256,String reportSha256) {
            this.reportSha256=reportSha256;
            this.sqlId=sqlId; this.module=module; this.path=path; this.queryId=queryId;
            this.offset=sourceOffset; this.sha256=sha256;
        }
    }

    /** Association between a JAA fact and a migration input. */
    public static final class Link {
        /** Report identity, local statement location and matching status. */
        public final String sqlId,path,queryId,status;
        /** Original source position used for matching. */
        public final int sourceOffset;
        /** Related API and call IDs, candidate owners and hashed data dependencies. */
        public final Set<String> apiIds,callIds,serviceCandidates,fieldCandidates,tableHashes,columnHashes;
        private Link(MigrationResult.Entry entry,String id,String status,Facts evidence) {
            sourceOffset=entry.sourceOffset;
            path=entry.path; queryId=entry.queryId; sqlId=id; this.status=status;
            apiIds=view(evidence.apis); callIds=view(evidence.calls);
            serviceCandidates=view(evidence.callees); fieldCandidates=view(evidence.fields);
            tableHashes=view(evidence.tables); columnHashes=view(evidence.columns);
        }
        private static Set<String> view(Set<String> set) {
            return set.isEmpty()?Collections.emptySet():Collections.unmodifiableSet(set);
        }
    }

    /** Report validation state and declared analyzer and schema versions. */
    public final String status,analyzerVersion,schemaVersion;
    /** Associations found while validating the supplied anchors. */
    public final List<Link> links;
    /** Number of supplied anchors without a confirmed association. */
    public final int unmatchedAnchors;
    /** Number of SQL units without a matching anchor. */
    public final Long unanchoredSqlUnits;
    private final transient String runId;

    /**
     * Refuse evidence collected against another analysis, even when paths coincide.
     * @param owner analysis result that produced the matching anchors
     */
    public void requireOwner(MigrationResult owner) {
        if (owner==null || !owner.runId.equals(runId)) throw new IllegalArgumentException("JAA_ANALYSIS_MISMATCH");
    }

    private JaaImpact(String runId,String status,String version,String schema,List<Link> links,int unmatched,Long unanchored) {
        unanchoredSqlUnits=unanchored;
        this.runId=runId; this.status=status; analyzerVersion=version; schemaVersion=schema;
        this.links=Collections.unmodifiableList(links); unmatchedAnchors=unmatched;
    }

    private static final class Facts {
        String module;
        boolean duplicate,missing;
        final Set<String> apis=new TreeSet<>(),calls=new TreeSet<>(),callees=new TreeSet<>(),
                fields=new TreeSet<>(),tables=new TreeSet<>(),columns=new TreeSet<>();
        void candidates(Budget budget,JsonObject facts,String name,String key,Set<String> destination) {
            JsonElement list=facts.get(name);
            if (list==null || !list.isJsonArray()) { missing=true; return; }
            for (JsonElement item:list.getAsJsonArray()) {
                budget.consume();
                String id=item.isJsonObject()?string(item.getAsJsonObject(),key):"";
                if (ID.matcher(id).matches()) destination.add(id);
                else missing=true;
            }
        }
    }

    static JaaImpact read(String runId,List<MigrationResult.Entry> plan,String json,List<Anchor> anchors) {
        if (json==null || json.isEmpty()) return failure(runId,"MISSING");
        if (json.length()>16*1024*1024) return failure(runId,"LIMIT");
        checkpoint();
        List<Anchor> verified=new ArrayList<>();
        if (anchors!=null) {
            try {
                InputSnapshot.visit(anchors,100000,"INVALID_ANCHOR","LIMIT",value->{
                    checkpoint();
                    if (!(value instanceof Anchor)) throw new InvalidInput("INVALID_ANCHOR");
                    verified.add((Anchor)value);
                });
            } catch (InvalidInput malformed) {
                return failure(runId,"LIMIT".equals(malformed.getMessage())?"LIMIT":"INVALID_ANCHOR");
            }
        }
        try {
            JsonObject document=StrictJson.object(json);
            String version=string(document,"analyzerVersion"),schema=string(document,"schemaVersion");
            if (!VERSION.matcher(version).matches() || !VERSION.matcher(schema).matches()) return failure(runId,"VERSION_REQUIRED");
            if (!"r9".equals(schema)) return new JaaImpact(runId,"UNSUPPORTED_SCHEMA",version,schema,Collections.emptyList(),0,null);
            String reportStatus=string(document,"status");
            boolean partialReport="PARTIAL".equals(reportStatus);
            if (!partialReport && !"COMPLETE".equals(reportStatus))
                return new JaaImpact(runId,"INCOMPLETE_REPORT",version,schema,Collections.emptyList(),0,null);
            if (verified.isEmpty())
                return new JaaImpact(runId,"ANCHORS_REQUIRED",version,schema,Collections.emptyList(),0,null);
            String reportHash=FileInput.hash(json.getBytes(StandardCharsets.UTF_8));
            Map<List<String>,Anchor> byUnit=new HashMap<>();
            Set<List<String>> conflicts=new HashSet<>();
            Map<String,Facts> facts=new HashMap<>();
            for (Anchor anchor:verified) {
                checkpoint();
                if (anchor.sqlId==null || !anchor.sqlId.startsWith("SQL-") ||
                        !ID.matcher(anchor.sqlId).matches() || anchor.module==null || anchor.module.isEmpty() ||
                        anchor.offset<0 || anchor.path==null || anchor.queryId==null || anchor.sha256==null)
                    return failure(runId,"INVALID_ANCHOR");
                if (!reportHash.equals(anchor.reportSha256))
                    return new JaaImpact(runId,"REPORT_MISMATCH",version,schema,Collections.emptyList(),verified.size(),null);
                List<String> key=Arrays.asList(anchor.path,anchor.queryId);
                if (byUnit.putIfAbsent(key,anchor)!=null) conflicts.add(key);
                if (facts.putIfAbsent(anchor.sqlId,new Facts())!=null) facts.get(anchor.sqlId).duplicate=true;
            }
            boolean complete=collect(document,facts);
            List<Link> result=new ArrayList<>();
            int unmatched=verified.size();
            Set<List<String>> seen=new HashSet<>();
            for (MigrationResult.Entry entry:plan) {
                checkpoint();
                List<String> key=Arrays.asList(entry.path,entry.queryId);
                if (byUnit.containsKey(key) && !seen.add(key)) conflicts.add(key);
            }
            long unanchored=0;
            boolean partial=partialReport || !complete;
            Facts empty=new Facts();
            for (MigrationResult.Entry entry:plan) {
                checkpoint();
                List<String> key=Arrays.asList(entry.path,entry.queryId);
                Anchor anchor=byUnit.remove(key);
                if (anchor==null) { unanchored+=entry.migrationSqlUnits(); continue; }
                unmatched--;
                Facts info=facts.get(anchor.sqlId);
                String state=conflicts.contains(key) || info.duplicate?"AMBIGUOUS":
                        entry.sqlUnits!=1 || entry.sourceOffset!=anchor.offset || entry.sha256.isEmpty() ||
                        !entry.sha256.equals(anchor.sha256)?"SOURCE_MISMATCH":
                        info.module==null?"DECLARATION_MISSING":!info.module.equals(anchor.module)?"MODULE_MISMATCH":
                        partialReport || info.missing || info.calls.isEmpty()?"PARTIAL_EVIDENCE":"MATCHED";
                boolean usable=state.equals("MATCHED") || state.equals("PARTIAL_EVIDENCE");
                result.add(new Link(entry,anchor.sqlId,state,usable?info:empty));
                partial|=!state.equals("MATCHED");
            }
            return new JaaImpact(runId,partial || unmatched>0?"PARTIAL":"MATCHED",version,schema,result,unmatched,unanchored);
        } catch (Limit exceeded) { return failure(runId,"LIMIT"); }
        catch (InvalidInput invalid) {
            String reason=invalid.getMessage();
            if ("CANCELLED".equals(reason)) throw new java.util.concurrent.CancellationException();
            if ("JSON_DOCUMENT_VALUE_LIMIT".equals(reason) || "JSON_DOCUMENT_DEPTH_LIMIT".equals(reason))
                return failure(runId,"LIMIT");
            return failure(runId,"INVALID_REPORT");
        }
    }

    private static void checkpoint() {
        if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
    }

    private static final class Limit extends RuntimeException {
        private static final long serialVersionUID=1L;
    }

    private static final class Budget {
        private int remaining=200000;
        void consume() {
            if (--remaining<0) throw new Limit();
            checkpoint();
        }
    }

    private static boolean collect(JsonObject document,Map<String,Facts> wanted) {
        Budget budget=new Budget();
        boolean complete=true;
        Map<String,Set<Facts>> apiOwners=new HashMap<>();
        for (JsonElement row:array(document,"records")) {
            budget.consume();
            if (!row.isJsonObject() || !row.getAsJsonObject().has("fields") ||
                    !row.getAsJsonObject().get("fields").isJsonObject()) { complete=false; continue; }
            JsonObject record=row.getAsJsonObject(),fields=record.getAsJsonObject("fields");
            String id=string(fields,"ENTRY_ID");
            Facts declaration=wanted.get(id);
            boolean api="API".equals(string(fields,"ROW_TYPE"));
            if (id.isEmpty()) complete=false;
            if (declaration==null && !api) continue;
            JsonElement payload=record.get("facts");
            JsonObject facts=payload!=null && payload.isJsonObject()?payload.getAsJsonObject():new JsonObject();
            if (declaration!=null) {
                if (declaration.module!=null || api) declaration.duplicate=true;
                declaration.module=string(fields,"MODULE");
                JsonElement shapes=facts.get("sqlShapes");
                if (shapes==null || !shapes.isJsonArray()) { declaration.missing=true; continue; }
                boolean shaped=false;
                for (JsonElement shape:shapes.getAsJsonArray()) {
                    budget.consume();
                    if (!shape.isJsonObject()) { declaration.missing=true; continue; }
                    JsonObject sql=shape.getAsJsonObject();
                    if (!id.equals(string(sql,"sqlId"))) continue;
                    shaped=true;
                    declaration.missing|=!hashes(budget,sql,"tables","table",declaration.tables);
                    declaration.missing|=!hashes(budget,sql,"columns","column",declaration.columns);
                }
                if (!shaped) declaration.missing=true;
            }
            if (!api) continue;
            boolean validApi=id.startsWith("API-") && ID.matcher(id).matches();
            Set<Facts> touched=new HashSet<>();
            // Register the identity even when its payload is malformed. Replace
            // the owner set so each previous edge is invalidated at most once.
            Set<Facts> previous=validApi?apiOwners.put(id,touched):null;
            // One call may be reachable from multiple API entries. A duplicate
            // entry identity, however, cannot safely own either set of edges.
            if (previous!=null) for (Facts owner:previous) {
                budget.consume();
                owner.duplicate=true;
            }
            if (previous!=null || !validApi) complete=false;
            JsonElement calls=facts.get("sqlCalls");
            if (calls==null || !calls.isJsonArray()) { complete=false; continue; }
            for (JsonElement relation:calls.getAsJsonArray()) {
                budget.consume();
                if (!relation.isJsonObject()) { complete=false; continue; }
                JsonObject call=relation.getAsJsonObject();
                String sqlId=string(call,"sqlId");
                if (sqlId.isEmpty()) { complete=false; continue; }
                Facts info=wanted.get(sqlId);
                if (info==null) continue;
                if (previous!=null) { info.duplicate=true; continue; }
                String callId=string(call,"id");
                if (!validApi || !ID.matcher(callId).matches() ||
                        !(callId.startsWith("SQL_CALL-") || callId.startsWith("CALL-"))) {
                    info.missing=true;
                    continue;
                }
                info.calls.add(callId);
                info.apis.add(id);
                touched.add(info);
            }
            // Candidates are scoped to an API with a valid SQL call.
            for (Facts info:touched) {
                budget.consume();
                info.candidates(budget,facts,"callEdges","calleeId",info.callees);
                info.candidates(budget,facts,"fields","id",info.fields);
            }
        }
        return complete;
    }

    private static boolean hashes(Budget budget,JsonObject source,String array,String key,Set<String> output) {
        // An empty list is valid for a constant expression. A malformed item
        // is missing evidence only for this declaration, not unrelated SQL.
        JsonElement list=source.get(array);
        if (list==null || !list.isJsonArray()) return false;
        boolean complete=true;
        for (JsonElement item:list.getAsJsonArray()) {
            budget.consume();
            String identifier=item.isJsonObject()?string(item.getAsJsonObject(),key):"";
            if (identifier.trim().isEmpty() || identifier.indexOf('\0')>=0) complete=false;
            else output.add(FileInput.hash(identifier.getBytes(StandardCharsets.UTF_8)));
        }
        return complete;
    }
    private static String string(JsonObject obj,String key) {
        JsonElement value=obj.get(key);
        return value!=null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()?value.getAsString():"";
    }
    private static JsonArray array(JsonObject obj,String key) {
        JsonElement value=obj.get(key);
        if (value==null || !value.isJsonArray()) throw new InvalidInput("INVALID_REPORT");
        return value.getAsJsonArray();
    }
    private static JaaImpact failure(String runId,String status) {
        return new JaaImpact(runId,status,"","",Collections.emptyList(),0,null);
    }
}
