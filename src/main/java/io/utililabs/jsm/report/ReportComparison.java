package io.utililabs.jsm.report;

import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;

import com.google.gson.*;
import io.utililabs.jsm.sql.StrictJson;
import io.utililabs.jsm.source.*;
import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Matches a finding by source path and query ID; content hashes alone cannot identify a moved call. */
public final class ReportComparison {
    private ReportComparison() {}
    private static final java.util.regex.Pattern MODULE=java.util.regex.Pattern.compile("module-[0-9a-f]{64}");

    private static void checkpoint() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("CANCELLED");
    }

    public static final class Difference {
        public final String path,queryId,change;
        private Difference(String path,String queryId,String change) { this.path=path; this.queryId=queryId; this.change=change; }
    }

    public static List<Difference> compare(Path baseline,Path current) throws IOException {
        return compare(baseline,current,null);
    }

    public static List<Difference> compare(Path baseline,Path current,Path history) throws IOException {
        JsonObject before=read(baseline),after=read(current);
        compatible(before,after);
        Map<List<String>,Finding> a=index(before),b=index(after),past=Collections.emptyMap();
        if (history!=null) {
            JsonObject prior=read(history);
            compatible(before,prior);
            past=index(prior);
        }
        Set<List<String>> keys=new LinkedHashSet<>(a.keySet());
        keys.addAll(b.keySet());
        List<Difference> changes=new ArrayList<>();
        for (List<String> key:keys) {
            checkpoint();
            Finding x=a.get(key),y=b.get(key),old=past.get(key);
            String change;
            if (x==null) change="ADDED";
            else if (y==null) change="REMOVED";
            else if (!Objects.equals(x.profile,y.profile)) throw new InvalidInput("Incompatible report field: sourceProfile");
            else if (!x.context.equals(y.context)) change="UNCONFIRMED";
            else if (!x.known() || !y.known()) {
                if (x.entry.equals(y.entry) && x.sameEvidence(y) && x.offset==y.offset) continue;
                change="UNCONFIRMED";
            }
            else if (x.blocked() && !y.blocked()) change="RESOLVED";
            else if (!x.blocked() && y.blocked()) {
                boolean repeated=old!=null && old.blocked() && Objects.equals(old.profile,y.profile) &&
                        !Collections.disjoint(old.causes,y.causes) && !key.get(1).isEmpty() &&
                        old.context.equals(y.context) && x.context.equals(y.context);
                change=repeated?"RECURRED":"NEW_FINDING";
            }
            else if (x.offset>=0 && y.offset>=0 && x.offset!=y.offset && !key.get(1).isEmpty() &&
                    x.sameEvidence(y) && x.translatedRanges(y)) change="MOVED";
            else if (x.entry.equals(y.entry) && x.sameEvidence(y) && x.offset==y.offset) continue;
            else change="CHANGED";
            changes.add(new Difference(key.get(0),key.get(1),change));
        }
        return Collections.unmodifiableList(changes);
    }

    private static void compatible(JsonObject before,JsonObject after) {
        List<String> fields=new ArrayList<>();
        for (String key:Arrays.asList("schemaVersion","version","ruleVersion","from","to","fromVersion","toVersion",
                "fromRecursionLimit","toRecursionLimit","roots","source","sources","referenceRoots","configurationHash")) {
            if (!Objects.equals(before.get(key),after.get(key))) fields.add(key);
        }
        if (!fields.isEmpty()) throw new InvalidInput("Incompatible report fields: "+String.join(", ",fields));
    }

    private static final class Finding {
        final JsonObject entry;
        final String status;
        final Set<String> causes=new TreeSet<>();
        final Map<List<Object>,Integer> context=new HashMap<>();
        final Map<String,Set<String>> evidence=new HashMap<>();

        boolean sameEvidence(Finding other) {
            return status.equals(other.status) && causes.equals(other.causes) && evidence.equals(other.evidence);
        }

        boolean translatedRanges(Finding other) throws InterruptedIOException {
            JsonArray left=array(entry,"ranges"),right=array(other.entry,"ranges");
            if (left.size()!=right.size() || !Objects.equals(entry.get("changes"),other.entry.get("changes"))) return false;
            long shift=(long)other.offset-offset;
            Long byteShift=null;
            for (int i=0;i<left.size();i++) {
                checkpoint();
                JsonObject a=record(left.get(i)),b=record(right.get(i));
                for (String field:Arrays.asList("rule","beforeHash","afterHash","sourceContract","targetContract"))
                    if (!Objects.equals(a.get(field),b.get(field))) return false;
                for (String field:Arrays.asList("start","end","byteStart","byteEnd")) {
                    if (!a.has(field) && !b.has(field) && field.startsWith("byte")) continue;
                    long delta=(long)coordinate(b,field)-coordinate(a,field);
                    if (!field.startsWith("byte")) {
                        if (delta!=shift) return false;
                    } else if (byteShift==null) byteShift=delta;
                    else if (byteShift!=delta) return false;
                }
            }
            return true;
        }

        // Capture only immutable local evidence, never a neighbour's graph.
        // A cycle or repeated include must not recursively grow a comparison key.
        List<Object> local;
        void link(String direction,String kind,String path,String id,JsonObject ref,List<JsonObject> flows,
                  Finding peer,String module) {
            context.merge(Arrays.asList(direction,kind,path,id,ref.get("status"),ref.get("candidates"),flows,
                    module,peer==null?null:peer.local),1,Integer::sum);
        }
        String profile;
        int offset=-1;
        Finding(JsonObject entry) throws InterruptedIOException {
            this.entry=entry;
            status=string(entry,"status");
            JsonArray ranges=array(entry,"ranges");
            if (entry.has("changes") && coordinate(entry,"changes")!=ranges.size())
                throw new InvalidInput("Invalid report change count");
            for (JsonElement element:ranges) {
                checkpoint();
                JsonObject range=record(element);
                if (coordinate(range,"start")>coordinate(range,"end") ||
                        (range.has("byteStart") || range.has("byteEnd")) &&
                        coordinate(range,"byteStart")>coordinate(range,"byteEnd"))
                    throw new InvalidInput("Invalid report range");
            }
        }
        boolean blocked() {
            return status.equals("REVIEW_REQUIRED") || status.equals("FAILED") || status.equals("INVALID_INPUT");
        }
        boolean known() { return blocked() || status.equals("READY_STATIC") || status.equals("UNCHANGED"); }
    }

    private static JsonArray array(JsonObject report,String name) {
        if (!report.has(name)) return new JsonArray();
        if (!report.get(name).isJsonArray()) throw new InvalidInput("Invalid report collection");
        return report.getAsJsonArray(name);
    }

    private static JsonObject record(JsonElement element) {
        if (!element.isJsonObject()) throw new InvalidInput("Invalid report entry");
        return element.getAsJsonObject();
    }

    private static int coordinate(JsonObject record,String field) {
        JsonElement value=record.get(field);
        if (value!=null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                int number=Integer.parseInt(value.getAsString());
                if (number>=0 || number==-1 && field.equals("sourceOffset")) return number;
            } catch (NumberFormatException invalid) { throw new InvalidInput("Invalid report offset"); }
        }
        throw new InvalidInput("Invalid report offset");
    }

    private static List<String> key(JsonElement element) {
        if (!element.isJsonObject()) throw new InvalidInput("Invalid report entry");
        JsonObject item=element.getAsJsonObject();
        return Arrays.asList(string(item,"path"),string(item,"queryId"));
    }

    private static Set<String> evidenceSet(JsonObject owner,String key) throws InterruptedIOException {
        Set<String> values=new HashSet<>();
        for (JsonElement value:array(owner,key)) {
            checkpoint();
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
                throw new InvalidInput("Invalid assessment evidence");
            values.add(value.getAsString());
        }
        return values;
    }

    private static final java.util.regex.Pattern CONTEXT=java.util.regex.Pattern.compile("[0-9a-f]{64}");

    private static Map<List<String>,Finding> index(JsonObject report) throws InterruptedIOException {
        Map<List<String>,Finding> index=new LinkedHashMap<>();
        Map<String,String> modules=new HashMap<>();
        if (report.has("fileModules")) {
            JsonObject membership=record(report.get("fileModules"));
            for (String path:membership.keySet()) {
                checkpoint();
                String id=string(membership,path);
                if (path.isEmpty() || !MODULE.matcher(id).matches()) throw new InvalidInput("Invalid report module");
                modules.put(path,id);
            }
        }
        for (JsonElement element:array(report,"entries")) {
            checkpoint();
            if (index.put(key(element),new Finding(element.getAsJsonObject()))!=null)
                throw new InvalidInput("Ambiguous report identity");
        }
        Map<String,Set<String>> dependencies=new HashMap<>();
        if (report.has("dependencyReasons")) {
            JsonObject groups=record(report.get("dependencyReasons"));
            for (String id:groups.keySet()) {
                checkpoint();
                dependencies.put(id,evidenceSet(groups,id));
            }
        }
        Boolean scopedReport=null;
        Map<String,String> profiles=new HashMap<>();
        String destination=null;
        for (JsonElement element:array(report,"assessments")) {
            checkpoint();
            Finding item=index.get(key(element));
            if (item==null || item.profile!=null) throw new InvalidInput("Invalid assessment identity");
            JsonObject assessment=element.getAsJsonObject();
            item.profile=string(assessment,"source");
            String path=string(assessment,"path");
            if (assessment.has("module")) {
                String module=string(assessment,"module");
                if (module.startsWith("module-")) {
                    if (!MODULE.matcher(module).matches() || !module.equals(report.has("fileModules")?modules.get(path):modules.getOrDefault(path,module)))
                        throw new InvalidInput("Invalid report module");
                    modules.put(path,module);
                } else if (modules.containsKey(path) || !module.equals(string(assessment,"root")))
                    throw new InvalidInput("Invalid report module");
            }
            boolean scoped=assessment.has("sourceContext") || assessment.has("targetContext");
            if (scopedReport!=null && scopedReport!=scoped)
                throw new InvalidInput("Incomplete report profile evidence");
            scopedReport=scoped;
            String sourceId=null,targetId=null;
            if (scoped) {
                sourceId=string(assessment,"sourceContext");
                targetId=string(assessment,"targetContext");
                String target=string(assessment,"target");
                if (!target.equals(string(report,"to")+"@"+string(report,"toVersion")) ||
                        !CONTEXT.matcher(targetId).matches() || (destination!=null && !destination.equals(targetId)))
                    throw new InvalidInput("Inconsistent report target profile");
                destination=targetId;
                profiles.putIfAbsent(targetId,target);
                boolean unresolved="UNRESOLVED".equals(item.profile);
                if (!(unresolved?"UNRESOLVED".equals(sourceId):CONTEXT.matcher(sourceId).matches()) ||
                        !target.equals(profiles.get(targetId)) ||
                        !item.profile.equals(profiles.computeIfAbsent(sourceId,k->item.profile)))
                    throw new InvalidInput("Inconsistent report profile identity");
            }
            item.local=Arrays.asList("profile",item.profile,sourceId,targetId,
                    assessment.has("mapperPaths")?coordinate(assessment,"mapperPaths"):null,
                    assessment.has("javaPaths")?coordinate(assessment,"javaPaths"):null,
                    assessment.has("extraPaths")?coordinate(assessment,"extraPaths"):null,
                    assessment.get("sharedDefinition"),assessment.get("reference"));
            item.context.put(item.local,1);
            if (assessment.has("sourceOffset")) item.offset=coordinate(assessment,"sourceOffset");
            if (assessment.has("dependencyGroup")) {
                Set<String> reasons=dependencies.get(string(assessment,"dependencyGroup"));
                if (reasons!=null) item.evidence.put("dependencyReasons",reasons);
            }
            for (String field:Arrays.asList("features","rules","reasons","sqlShapes","sourceCandidates")) {
                Set<String> values=evidenceSet(assessment,field);
                if (!values.isEmpty()) item.evidence.put(field,values);
            }
        }
        // Legacy reports may omit session evidence entirely. Once a report
        // supplies it, dropping an assessment must not erase a SQL dependency.
        if (Boolean.TRUE.equals(scopedReport)) for (Finding row:index.values()) {
            checkpoint();
            if (row.profile==null && !row.status.equals("NO_SQL") && !row.status.equals("EXCLUDED_BINARY"))
                throw new InvalidInput("Missing report assessment");
        }
        if (!modules.isEmpty()) for (Map.Entry<List<String>,Finding> row:index.entrySet()) {
            checkpoint();
            String module=modules.get(row.getKey().get(0));
            if (module!=null) row.getValue().context.put(Arrays.asList("module",module),1);
        }
        for (JsonElement element:array(report,"diagnostics")) {
            checkpoint();
            Finding item=index.get(key(element));
            if (item!=null) item.causes.add(string(element.getAsJsonObject(),"group"));
        }
        for (JsonElement element:array(report,"references")) {
            checkpoint();
            List<String> caller=key(element);
            JsonObject ref=element.getAsJsonObject();
            String path=string(ref,"targetPath"),id=string(ref,"targetId"),kind=string(ref,"kind");
            Finding origin=index.get(caller),target=index.get(Arrays.asList(path,id));
            List<JsonObject> flows=new ArrayList<>();
            for (JsonElement flow:array(ref,"parameterFlows")) {
                checkpoint();
                JsonObject contract=record(flow);
                for (String field:Arrays.asList("producerLine","producerColumn","bindLine","bindColumn")) contract.remove(field);
                flows.add(contract);
            }
            if (origin!=null) origin.link("out",kind,path,id,ref,flows,target,modules.get(path));
            if (target!=null) target.link("in",kind,caller.get(0),caller.get(1),ref,flows,origin,modules.get(caller.get(0)));
        }
        return index;
    }

    private static String string(JsonObject entry,String key) {
        JsonElement v=entry.get(key);
        if (v==null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString()) throw new InvalidInput("Invalid report field");
        return v.getAsString();
    }
    private static JsonObject read(Path path) throws IOException {
        String json=SourceDocument.decode(FileInput.readLocal(path,FileInput.MAX_BYTES),StandardCharsets.UTF_8).text;
        JsonObject object;
        try { object=StrictJson.object(json); }
        catch (InvalidInput invalid) {
            if ("CANCELLED".equals(invalid.getMessage())) throw new InterruptedIOException("CANCELLED");
            throw invalid;
        }
        JsonElement schema=object.get("schemaVersion");
        if (schema==null || !schema.isJsonPrimitive() || !schema.getAsJsonPrimitive().isNumber() ||
                !("1".equals(schema.getAsString()) || "2".equals(schema.getAsString())) ||
                !object.has("entries") || !object.get("entries").isJsonArray())
            throw new InvalidInput("Unknown report schema");
        boolean scoped="2".equals(schema.getAsString());
        if (object.has("source") && (scoped || string(object,"source").isEmpty()))
            throw new InvalidInput("Invalid report source");
        // Older assessment-only reports can omit the roots entirely. Once
        // supplied, a scope must distinguish writable and reference paths.
        if (object.has("sources") || object.has("referenceRoots")) {
            if (!scoped || !object.has("referenceRoots") || array(object,"sources").size()==0)
                throw new InvalidInput("Invalid report roots");
            for (String field:Arrays.asList("sources","referenceRoots"))
                for (JsonElement root:array(object,field))
                    if (!root.isJsonPrimitive() || !root.getAsJsonPrimitive().isString() || root.getAsString().isEmpty())
                        throw new InvalidInput("Invalid report root");
        }
        string(object,"version"); string(object,"from"); string(object,"to");
        return object;
    }
}
