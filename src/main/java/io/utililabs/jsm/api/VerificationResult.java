package io.utililabs.jsm.api;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import io.utililabs.jsm.source.FileInput;
import io.utililabs.jsm.sql.DialectProfile;
import java.util.*;

/** Comparison of a stored plan and a fresh analysis of its inputs. */
public final class VerificationResult {
    /** Identity and integrity evidence for the verified plan. */
    public static final class Evidence {
        /** Evidence format version. */
        public final int version=1;
        /** Plan, configuration, schema and environment identities and checksum. */
        public final String planId,configurationHash,schemaHash,environmentHash,checksum;

        Evidence(String planId,String configurationHash,String schemaHash,VerificationResult result) {
            this.planId=planId;
            this.configurationHash=configurationHash;
            this.schemaHash=schemaHash;
            Gson json=new Gson();
            this.environmentHash=hash(json.toJsonTree(result.environment));
            this.checksum=checksum(json.toJsonTree(result).getAsJsonObject(),planId,configurationHash,schemaHash,environmentHash);
        }

        static boolean valid(JsonObject result,JsonObject evidence) {
            if (!PlanVerifier.exact(new JsonPrimitive(1),evidence.get("version")) ||
                    !digest(result.get("planHash"))) return false;
            for (String key:Arrays.asList("planId","configurationHash","schemaHash","environmentHash","checksum"))
                if (!digest(evidence.get(key))) return false;
            JsonElement environment=result.get("environment");
            if (environment==null || !environment.isJsonObject()) return false;
            JsonObject sorted=new JsonObject();
            for (String key:new TreeSet<>(environment.getAsJsonObject().keySet())) {
                JsonElement value=environment.getAsJsonObject().get(key);
                if (!text(value)) return false;
                sorted.add(key,value);
            }
            String environmentHash=evidence.get("environmentHash").getAsString();
            if (!hash(sorted).equals(environmentHash)) return false;
            return checksum(result,evidence.get("planId").getAsString(),evidence.get("configurationHash").getAsString(),
                    evidence.get("schemaHash").getAsString(),environmentHash).equals(evidence.get("checksum").getAsString());
        }

        private static String checksum(JsonObject result,String id,String configuration,String schema,String environment) {
            JsonObject identity=new JsonObject();
            identity.addProperty("planId",id);
            identity.addProperty("configurationHash",configuration);
            identity.addProperty("schemaHash",schema);
            identity.addProperty("environmentHash",environment);
            for (String key:Arrays.asList("planHash","fixtureHash","verification","reason","staticVerified","compared"))
                identity.add(key,result.get(key));
            if (result.has("scope")) identity.add("scope",result.get("scope"));
            if (result.has("replayDifference")) identity.add("replayDifference",result.get("replayDifference"));
            JsonElement omissions=result.get("unverifiedScopes");
            if (omissions!=null && omissions.isJsonObject()) {
                JsonObject sorted=new JsonObject();
                for (String key:new TreeSet<>(omissions.getAsJsonObject().keySet()))
                    sorted.add(key,omissions.getAsJsonObject().get(key));
                identity.add("unverifiedScopes",sorted);
            } else if (omissions!=null) identity.add("unverifiedScopes",omissions);
            // Older evidence has no location projection. Preserve its original digest.
            JsonElement details=result.get("unverifiedLocations");
            if (details!=null && details.isJsonArray()) {
                com.google.gson.JsonArray ordered=new com.google.gson.JsonArray();
                for (JsonElement item:details.getAsJsonArray()) ordered.add(sorted(item));
                identity.add("unverifiedLocations",ordered);
            } else if (details!=null) identity.add("unverifiedLocations",details);
            if (result.has("staticInputs")) identity.add("staticInputs",sorted(result.get("staticInputs")));
            if (result.has("omittedLocations")) identity.add("omittedLocations",result.get("omittedLocations"));
            JsonElement mismatch=result.get("mismatch");
            if (mismatch!=null && mismatch.isJsonObject()) {
                JsonObject location=new JsonObject();
                for (String key:new TreeSet<>(mismatch.getAsJsonObject().keySet()))
                    location.add(key,mismatch.getAsJsonObject().get(key));
                identity.add("mismatch",location);
            } else if (mismatch!=null) identity.add("mismatch",mismatch);
            return hash(identity);
        }

        private static JsonElement sorted(JsonElement item) {
            if (!item.isJsonObject()) return item;
            JsonObject source=item.getAsJsonObject(),sorted=new JsonObject();
            for (String key:new TreeSet<>(source.keySet())) sorted.add(key,source.get(key));
            return sorted;
        }
        // JsonElement.toString() writes null fields and does not HTML-escape.
        // Preserve those bytes without a second full string and UTF-8 array.
        private static final Gson IDENTITY=new com.google.gson.GsonBuilder().disableHtmlEscaping().serializeNulls().create();
        static String hash(JsonElement canonical) {
            return FileInput.hashUtf8(writer->IDENTITY.toJson(canonical,writer));
        }
        private static boolean digest(JsonElement value) {
            return text(value) && value.getAsString().length()==64 && value.getAsString().matches("[0-9a-f]{64}");
        }
        private static boolean text(JsonElement value) { return value!=null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString(); }
    }

    /** Scope represented by this evidence. */
    public final String scope="STATIC";
    /** Verification state, reason, plan hash and first replay difference. */
    public final String verification,reason,planHash,replayDifference;
    /** Whether static verification succeeded. This does not certify live database results. */
    public final boolean staticVerified;
    /** Number of items compared. */
    public final int compared;
    /** No database environment is contacted during static replay. */
    public final Map<String,String> environment=Collections.emptyMap();
    /** Problems delivering verification progress. */
    public final List<String> progressDiagnostics;
    /** Evidence associated with the checked plan. */
    public final Evidence evidence;
    /** Scopes without complete verification. */
    public final Map<String,Integer> unverifiedScopes;
    /** Bounded list of locations needing additional verification. */
    public final List<Location> unverifiedLocations;
    /** Number of locations beyond the display limit. */
    public final int omittedLocations;
    /** Inputs used for static verification. */
    public final Map<String,String> staticInputs;

    static Map<String,String> inputs(MigrationRequest request) {
        return inputs(request,Collections.emptyList());
    }

    private static Map<String,String> inputs(MigrationRequest request,List<Diagnostic> diagnostics) {
        if (request==null) return Collections.emptyMap();
        Map<String,String> values=new TreeMap<>(schemaInputs(request,diagnostics));
        profileInputs(values,"source",request.from);
        profileInputs(values,"target",request.to);
        int ordinal=0;
        for (SourceProfile rule:request.sourceProfiles.keySet()) {
            String prefix="sourceProfile."+(++ordinal)+".";
            values.put(prefix+"dialect",rule.dialect.dialect.id()+"@"+rule.dialect.version);
            values.put(prefix+"scope",rule.queryId!=null?"QUERY":rule.namespace!=null?"NAMESPACE":"FILE");
            values.put(prefix+"root",rule.root==null?"ANY":"SELECTED");
            values.put(prefix+"schema",rule.schema!=null?
                    (MigrationRequest.isSchemaSnapshot(rule.schema)?"LOCAL_SNAPSHOT":"LOCAL_DDL"):
                    rule.effectiveSchema(request)==null?"ABSENT":"INHERITED");
            profileInputs(values,prefix,rule.dialect);
        }
        return Collections.unmodifiableMap(values);
    }

    private static void profileInputs(Map<String,String> values,String side,DialectProfile profile) {
        // The profile validates and sorts the key vocabulary. Never serialize
        // user-provided session values, masks or schema locations here.
        values.put(side+"SessionConstraints",String.join(",",profile.session.keySet()));
        values.put(side+"TextWidth",profile.textWidth.name());
        values.put(side+"Backslash",profile.backslash.name());
        values.put(side+"WeekStart",profile.gregorianWeekStart==null?"UNCONFIRMED":"DECLARED");
        values.put(side+"StatementClock",profile.statementClockConfirmed?"CONFIRMED":"UNCONFIRMED");
        values.put(side+"RecursionLimit",profile.recursionLimit==null?"UNCONFIRMED":"DECLARED");
    }

    static Map<String,String> schemaInputs(MigrationRequest request,List<Diagnostic> diagnostics) {
        Map<String,String> values=new TreeMap<>(legacyInputs(request));
        values.put("sourceSchemaKind",schemaKind(request.sourceSchema,"<source-schema>",diagnostics));
        values.put("targetSchemaKind",schemaKind(request.targetSchema,"<target-schema>",diagnostics));
        return Collections.unmodifiableMap(values);
    }

    private static String schemaKind(java.nio.file.Path path,String owner,List<Diagnostic> diagnostics) {
        if (path==null) return "ABSENT";
        boolean partial=false;
        for (Diagnostic problem:diagnostics) if (owner.equals(problem.path)) {
            if (!problem.conditionalDependency()) return "INVALID";
            partial=true;
        }
        if (partial) return "PARTIAL_DDL";
        return MigrationRequest.isSchemaSnapshot(path)?"LOCAL_SNAPSHOT":"LOCAL_DDL";
    }

    static Map<String,String> legacyInputs(MigrationRequest request) {
        if (request==null) return Collections.emptyMap();
        Map<String,String> values=new TreeMap<>();
        values.put("source",request.from.dialect.id()+"@"+request.from.version);
        values.put("target",request.to.dialect.id()+"@"+request.to.version);
        values.put("sourceSchema",request.sourceSchema==null?"NOT_SUPPLIED":"LOCAL_INPUT");
        values.put("targetSchema",request.targetSchema==null?"NOT_SUPPLIED":"LOCAL_INPUT");
        values.put("sourceSessionKeys",Integer.toString(request.from.session.size()));
        values.put("targetSessionKeys",Integer.toString(request.to.session.size()));
        values.put("sourceProfileOverrides",Integer.toString(request.sourceProfiles.size()));
        values.put("mapperCollectionBounds",Integer.toString(request.mapperCollectionBounds.size()));
        values.put("transactionScope",request.scriptTransactions?"SCRIPT":"UNCONFIRMED");
        values.put("databaseExecution","NOT_PERFORMED");
        return Collections.unmodifiableMap(values);
    }

    /** An actionable location for a difference or unresolved check. */
    public static final class Location {
        /** Affected scope, reason, source and fragment references, stage and suggested action. */
        public final String scope,code,path,queryId,stage,category,action,fragmentLocation;
        /** Original editor coordinates when known. */
        public final int line,column;
        Location(Diagnostic diagnostic) {
            scope=diagnostic.verificationScope;
            code=diagnostic.code;
            path=diagnostic.path;
            queryId=diagnostic.queryId;
            stage=diagnostic.stage;
            category=diagnostic.category;
            action=diagnostic.action;
            line=diagnostic.line; column=diagnostic.column;
            fragmentLocation=diagnostic.fragmentLocation;
        }
    }

    static List<Location> locations(List<Diagnostic> diagnostics) {
        List<Location> locations=new ArrayList<>();
        for (Diagnostic diagnostic:diagnostics) {
            if (locations.size()==1024) break;
            locations.add(new Location(diagnostic));
        }
        return Collections.unmodifiableList(locations);
    }

    VerificationResult(String status,String reason,String planHash,boolean verified,int count,Map<String,Integer> omissions) {
        this(status,reason,planHash,verified,count,omissions,Collections.emptyList(),null);
    }

    VerificationResult(String status,String reason,String planHash,boolean verified,int count,Map<String,Integer> omissions,
                       List<Diagnostic> diagnostics,MigrationRequest request) {
        this(status,reason,planHash,verified,count,omissions,diagnostics,request,PlanVerifier.Difference.NONE);
    }

    VerificationResult(String status,String reason,String planHash,boolean verified,int count,Map<String,Integer> omissions,
                       List<Diagnostic> diagnostics,MigrationRequest request,PlanVerifier.Difference difference) {
        this(status,reason,planHash,verified,count,Collections.unmodifiableMap(new TreeMap<>(omissions)),
                Collections.emptyList(),null,locations(diagnostics),Math.max(0,diagnostics.size()-1024),inputs(request,diagnostics),difference.name());
    }

    private VerificationResult(String status,String reason,String planHash,boolean verified,int count,
                               Map<String,Integer> omissions,List<String> delivery,Evidence evidence,List<Location> locations,int omitted,Map<String,String> inputs,String replayDifference) {
        this.replayDifference=replayDifference;
        staticInputs=inputs;
        unverifiedLocations=locations;
        omittedLocations=omitted;
        verification=status;
        this.reason=reason;
        this.planHash=planHash;
        staticVerified=verified;
        compared=count;
        unverifiedScopes=omissions;
        progressDiagnostics=delivery;
        this.evidence=evidence;
    }

    VerificationResult withEvidence(String planId,String configurationHash,String schemaHash) {
        return new VerificationResult(verification,reason,planHash,staticVerified,compared,unverifiedScopes,
                progressDiagnostics,new Evidence(planId,configurationHash,schemaHash,this),unverifiedLocations,omittedLocations,staticInputs,replayDifference);
    }

    VerificationResult withDelivery(List<String> codes) {
        return codes.isEmpty()?this:new VerificationResult(verification,reason,planHash,staticVerified,compared,
                unverifiedScopes,Collections.unmodifiableList(new ArrayList<>(codes)),evidence,unverifiedLocations,omittedLocations,staticInputs,replayDifference);
    }
    /** Write the verification status and evidence consumed by apply, in UTF-8.
     * @param output caller-owned destination, flushed but never closed
     * @throws java.io.IOException on output failure. Discard any partial document.
     * @throws IllegalArgumentException if the destination is null
     */
    public void writeVerification(java.io.OutputStream output) throws java.io.IOException {
        PlanVerifier.writeReplay(this,MigrationRequest.required(output,"VERIFICATION_OUTPUT_REQUIRED"));
    }

    /**
     * Inspect the replay outcome.
     * @return CLI exit code, including 4 on mismatch and 5 on progress delivery failure
     */
    public int exitCode() {
        if (!progressDiagnostics.isEmpty()) return 5;
        if (verification.equals("PASSED")) return 0;
        if (verification.equals("MISMATCH")) return 4;
        if (verification.equals("ERROR")) return 5;
        return 3;
    }
}
