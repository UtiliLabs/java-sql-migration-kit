package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.ContentHash;
import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.nio.charset.StandardCharsets;
import java.sql.DatabaseMetaData;

import java.util.*;

/** A fully qualified scalar call whose owner explicitly paired both signatures. */
final class MappedFunction implements TypedValue {
    private final MetadataInput.Routine signature;
    final List<TypedValue> arguments;
    final List<Span> names;
    private final List<Integer> argumentOffsets;
    private final Nullability resultState;

    MappedFunction(MetadataInput.Routine signature,List<Span> names,List<TypedValue> arguments,
                   List<Integer> offsets,Dialect dialect,int at) throws SqlProblem {
        this.signature=signature;
        if (signature==null || names==null || names.isEmpty() || offsets==null || arguments==null ||
                offsets.size()!=arguments.size() || offsets.stream().anyMatch(Objects::isNull) ||
                names.stream().anyMatch(Objects::isNull) || arguments.stream().anyMatch(Objects::isNull))
            throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        if (signature.approvedContract==null || signature.approvedContract.isEmpty())
            throw new SqlProblem("FUNCTION_TARGET_MAPPING_AND_EFFECTS_REQUIRED",at);
        this.argumentOffsets=Collections.unmodifiableList(new ArrayList<>(offsets));
        this.names=Collections.unmodifiableList(new ArrayList<>(names));
        this.arguments=Collections.unmodifiableList(new ArrayList<>(arguments));
        checkSignature(signature,arguments,dialect,at);
        resultState=returnState(signature,this.arguments);
    }

    String contractId() { return signature.approvedContract; }

    private void checkSignature(MetadataInput.Routine routine,List<TypedValue> args,Dialect db,int at) throws SqlProblem {
        if (routine.packageConflict) throw problem(routine,"FUNCTION_PACKAGE_OWNERSHIP_REQUIRED",at);
        if (routine.conflictingResult) throw problem(routine,"FUNCTION_RESULT_SHAPE_CONFLICT",at);
        if (!routine.orderedParameters()) throw problem(routine,"FUNCTION_PARAMETER_CONTRACT_REQUIRED",at);
        MetadataInput.Routine.Parameter result=routine.returns;
        if (result==null) throw problem(routine,"FUNCTION_OWNERSHIP_OR_RETURN_CONTRACT_REQUIRED",at);
        requireCharacterEvidence(routine,result,at);
        boolean qualified=routine.name.size()==2 || db.has(Dialect.Feature.PACKAGES) && routine.name.size()==3;
        if (!qualified || routine.overload.isEmpty() || !routine.scalarResult() ||
                !result.supports(db) || !knownNullability(result) || systemOwner(routine.name.get(0)))
            throw problem(routine,"FUNCTION_OWNERSHIP_OR_RETURN_CONTRACT_REQUIRED",at);
        if (result.type.temporal() && !routine.temporalEvidence(result.type))
            throw problem(routine,"FUNCTION_TEMPORAL_RANGE_REQUIRED",at);
        if (!routine.acceptsArity(args.size())) {
            int shared=Math.min(args.size(),routine.arguments.size());
            boolean missing=shared==args.size();
            String code=missing?"FUNCTION_DEFAULT_CONTRACT_REQUIRED":"FUNCTION_PARAMETER_CONTRACT_REQUIRED";
            int location=missing?at:argumentOffsets.get(shared);
            throw argumentIssue(problem(routine,code,at),shared+1,location,
                    (missing?"MISSING DEFAULT":"EXTRA INPUT")+" SUPPLIED "+args.size()+" DECLARED "+routine.arguments.size());
        }
        for (int i=0;i<routine.arguments.size();i++) {
            MetadataInput.Routine.Parameter parameter=routine.arguments.get(i+1);
            try { checkArgument(routine,args,db,i,at,result,parameter); }
            catch (SqlProblem issue) {
                boolean supplied=i<args.size();
                String input=supplied?args.get(i).domainEvidence():"DEFAULT "+routine.defaultState(i);
                String expected=parameter==null || parameter.type==null?"UNKNOWN":SqlType.evidence(parameter.type);
                throw argumentIssue(issue,i+1,supplied?argumentOffsets.get(i):at,input+" -> "+expected);
            }
        }
    }

    static SqlProblem argumentIssue(SqlProblem issue,int ordinal,int offset,String evidence) {
        return issue.inArgument(offset,"UDF_ARGUMENT",ordinal,evidence);
    }

    private static void checkArgument(MetadataInput.Routine routine,List<TypedValue> args,Dialect db,int i,int at,
                                      MetadataInput.Routine.Parameter result,MetadataInput.Routine.Parameter parameter)
            throws SqlProblem {
        if (parameter!=null) requireCharacterEvidence(routine,parameter,at);
        if (parameter==null || parameter.mode!=DatabaseMetaData.functionColumnIn ||
                !knownNullability(parameter) || !parameter.supports(db))
            throw problem(routine,"FUNCTION_PARAMETER_CONTRACT_REQUIRED",at);
        if (i>=args.size()) {
            if (!routine.acceptsDefaultRange(i+1))
                throw problem(routine,"FUNCTION_NUMERIC_INPUT_RANGE_REQUIRED",at);
            if (routine.defaultState(i)!=Nullability.NOT_NULL &&
                    (parameter.nullable==DatabaseMetaData.functionNoNulls ||
                            routine.strictNullInput && result.nullable==DatabaseMetaData.functionNoNulls))
                throw problem(routine,"FUNCTION_DEFAULT_NULLABILITY_REQUIRED",at);
            return;
        }
        TypedValue argument=args.get(i);
        // Resolve the call first. A bare NULL carries no overload evidence
        // and must remain untyped when resolving the other database.
        if (Scalar.bareNull(argument)) argument=Scalar.sqlNull(parameter.type);
        if (argument.nullability()==null || argument.nullability()==Nullability.UNKNOWN)
            throw problem(routine,"FUNCTION_PARAMETER_NULLABILITY_REQUIRED",at);
        if (!parameter.acceptsInput(argument.type(),db,true) ||
                argument instanceof Scalar && ((Scalar)argument).rawBind)
            throw problem(routine,"FUNCTION_PARAMETER_CONTRACT_REQUIRED",at);
        if (!routine.acceptsNumeric(i+1,argument))
            throw problem(routine,"FUNCTION_NUMERIC_INPUT_RANGE_REQUIRED",at);
        if (parameter.type.family==SqlType.Family.CHARACTER && argument.nullability()!=Nullability.NULL_ONLY &&
                !argument.excludesEmptyText())
            throw problem(routine,"FUNCTION_CHARACTER_INPUT_REQUIRED",at);
        if (parameter.type.temporal()) {
            if (!routine.temporalEvidence(parameter.type)) throw problem(routine,"FUNCTION_TEMPORAL_RANGE_REQUIRED",at);
            if (!routine.acceptsTemporal(argument)) throw problem(routine,"FUNCTION_TEMPORAL_INPUT_RANGE_REQUIRED",at);
        }
        if (argument.nullability()!=Nullability.NOT_NULL && (parameter.nullable==DatabaseMetaData.functionNoNulls ||
                routine.strictNullInput && result.nullable==DatabaseMetaData.functionNoNulls))
            throw problem(routine,"FUNCTION_PARAMETER_NULLABILITY_REQUIRED",at);
    }

    private static void requireCharacterEvidence(MetadataInput.Routine routine,MetadataInput.Routine.Parameter parameter,
                                                  int at) throws SqlProblem {
        if (parameter.type!=null && parameter.type.family==SqlType.Family.CHARACTER &&
                (!routine.preservesText || parameter.type.textWidth==DialectProfile.TextWidth.UNCONFIRMED))
            throw problem(routine,"FUNCTION_CHARACTER_DOMAIN_REQUIRED",at);
    }

    static boolean systemOwner(String name) {
        return name==null || name.isEmpty() || name.equalsIgnoreCase("pg_catalog") || name.equalsIgnoreCase("sys") || name.equalsIgnoreCase("information_schema");
    }

    static boolean sameDomain(SqlType left,SqlType right) {
        return left!=null && left.sameDomain(right);
    }

    private static boolean knownNullability(MetadataInput.Routine.Parameter parameter) {
        return parameter.nullable==DatabaseMetaData.functionNullable || parameter.nullable==DatabaseMetaData.functionNoNulls;
    }

    @Override public NumericRange numericRange() {
        return nullability()==Nullability.NULL_ONLY?null:signature.numericResult;
    }

    @Override public java.math.BigDecimal knownNumber() {
        return type().knownResult(numericRange(),resultState);
    }

    @Override public java.time.LocalTime timeBound(boolean upper) {
        return resultState!=Nullability.NULL_ONLY && type().family==SqlType.Family.TIME && signature.times!=null?
                signature.times.bound(upper):null;
    }

    @Override public MetadataInput.CivilRange civilRange() {
        return resultState!=Nullability.NULL_ONLY && type().temporal() && type().family!=SqlType.Family.TIME?
                signature.civilRange:null;
    }
    @Override public boolean excludesEmptyText() { return signature.preservesText && type().verifiedVarchar(); }
    @Override public SqlType type() { return signature.returns.type; }
    @Override public boolean safeToRepeat() {
        return signature.approvedContract!=null && arguments.stream().allMatch(TypedValue::safeToRepeat);
    }
    @Override public Nullability nullability() { return resultState; }

    private static Nullability returnState(MetadataInput.Routine signature,List<TypedValue> arguments) {
        if (signature.strictNullInput) {
            for (TypedValue input:arguments) if (input.nullability()==Nullability.NULL_ONLY) return Nullability.NULL_ONLY;
            for (int i=arguments.size();i<signature.arguments.size();i++)
                if (signature.defaultState(i)==Nullability.NULL_ONLY) return Nullability.NULL_ONLY;
        }
        return signature.returns.nullable==DatabaseMetaData.functionNoNulls?Nullability.NOT_NULL:Nullability.NULLABLE;
    }

    MetadataInput.Routine targetSignature(Dialect target,SchemaCatalog schema,int at) throws SqlProblem {
        MetadataInput.Routine destination;
        try { destination=schema.targetRoutine(signature.approvedContract,arguments,target,at); }
        catch (SqlProblem missing) { throw problem(signature,missing.getMessage(),at); }
        // Snapshot names are physical identifiers. Restore delimiters before
        // checking builtins so quoted mixed-case user objects stay distinct.
        List<String> physical=new ArrayList<>(destination.name.size());
        for (String part:destination.name) physical.add(SchemaCatalog.quoteIdentifier(part,target));
        FunctionContracts.checkRuntimeContract(physical,target,at);
        if (signature.strictNullInput!=destination.strictNullInput)
            throw problem(signature,"FUNCTION_NULL_EVALUATION_CHANGED",at);
        int numeric=signature.numericMismatch(destination);
        if (numeric!=0) {
            int offset=numeric<=argumentOffsets.size()?argumentOffsets.get(numeric-1):at;
            throw argumentIssue(problem(signature,"FUNCTION_NUMERIC_INPUT_CONTRACT_CHANGED",at),numeric,offset,"NUMERIC DOMAIN");
        }
        checkSignature(destination,arguments,target,at);
        int omitted=signature.defaultMismatch(destination,arguments.size());
        if (omitted!=0)
            throw argumentIssue(problem(signature,"FUNCTION_DEFAULT_CONTRACT_CHANGED",at),omitted,at,"DEFAULT");
        if (!matchingSignature(destination)) {
            SqlProblem mismatch=problem(signature,"FUNCTION_TARGET_RETURN_CONTRACT_CHANGED",at);
            int ordinal=parameterMismatch(destination);
            if (ordinal!=0) {
                int offset=ordinal<=argumentOffsets.size()?argumentOffsets.get(ordinal-1):at;
                throw argumentIssue(mismatch,ordinal,offset,parameterEvidence(signature.arguments.get(ordinal),
                        destination.arguments.get(ordinal)));
            }
            throw new SqlProblem(mismatch.getMessage(),at,mismatch.subject,"UDF_RETURN "+returnEvidence(destination));
        }
        return destination;
    }

    void plan(String sql,DialectProfile target,SchemaCatalog schema,List<TextEdit> edits) throws SqlProblem {
        int at=names.get(0).start;
        List<String> parts=targetSignature(target.dialect,schema,at).name;
        if (parts.size()!=names.size()) {
            // A package can disappear or be introduced. Keep the owner's dot
            // and any surrounding comments outside the replacement.
            Span first=names.get(0),last=names.get(names.size()-1);
            rename(first,parts.get(0),sql,target,edits);
            if (names.size()==3) {
                Span pkg=names.get(1);
                if (!sql.substring(pkg.end,last.start).equals("."))
                    throw new SqlProblem("FUNCTION_QUALIFIER_TRIVIA_REQUIRED",pkg.end);
                Span removed=new Span(pkg.start,last.start);
                edits.add(new TextEdit(removed,removed.in(sql),"",Rule.MAPPED_FUNCTION.id));
            } else {
                String pkg=render(parts.get(1),null,target,last.start);
                edits.add(new TextEdit(new Span(last.start,last.start),"",pkg+".",Rule.MAPPED_FUNCTION.id));
            }
            rename(last,parts.get(parts.size()-1),sql,target,edits);
            return;
        }
        for (int i=0;i<parts.size();i++) rename(names.get(i),parts.get(i),sql,target,edits);
    }

    private void rename(Span span,String part,String sql,DialectProfile target,List<TextEdit> edits) throws SqlProblem {
        String raw=span.in(sql),desired=render(part,raw,target,span.start);
        if (!raw.equals(desired)) edits.add(new TextEdit(span,raw,desired,Rule.MAPPED_FUNCTION.id));
    }

    @Override public String operationEvidence() {
        StringJoiner inputs=new StringJoiner(",","UDF(",")");
        for (int i=0;i<arguments.size();i++) {
            TypedValue argument=arguments.get(i);
            SqlType declared=signature.arguments.get(i+1).type;
            SqlType type=Scalar.bareNull(argument)?declared:argument.type();
            String domain=SqlType.evidence(type);
            if (!sameDomain(declared,type)) domain+=" -> "+SqlType.evidence(declared);
            inputs.add(domain+" "+argument.nullability());
        }
        for (int i=arguments.size();i<signature.arguments.size();i++)
            inputs.add("DEFAULT "+SqlType.evidence(signature.arguments.get(i+1).type)+" "+signature.defaultState(i));
        return inputs+(signature.strictNullInput?" STRICT":" CALLED_ON_NULL");
    }

    private String render(String part,String original,DialectProfile target,int at) throws SqlProblem {
        return render(signature,part,original,target,at);
    }

    static String render(MetadataInput.Routine signature,String part,String original,DialectProfile profile,int at) throws SqlProblem {
        Dialect target=profile.dialect;
        try { IdentifierRules.requireLength(part,target,profile,IdentifierRules.Position.NAME,at); }
        catch (SqlProblem invalid) { throw problem(signature,"FUNCTION_IDENTIFIER_RANGE_REQUIRED",at); }
        if (target==Dialect.TIBERO && part.getBytes(StandardCharsets.UTF_8).length>63 ||
                part.chars().anyMatch(Character::isISOControl))
            throw problem(signature,"FUNCTION_IDENTIFIER_RANGE_REQUIRED",at);
        char open=target.identifierOpen,close=target.identifierClose;
        if (original!=null && !original.isEmpty() && (original.charAt(0)==open || bare(original,profile)) &&
                part.equals(SchemaCatalog.identifier(original,target))) return original;
        if (bare(part,profile) && part.equals(SchemaCatalog.identifier(part,target))) return part;
        return open+part.replace(String.valueOf(close),""+close+close)+close;
    }

    private static boolean bare(String part,DialectProfile profile) {
        return part.matches("[A-Za-z_][A-Za-z0-9_]*") &&
                !IdentifierRules.requiresQuotes(part,profile.dialect,profile,IdentifierRules.Position.NAME);
    }

    private boolean matchingSignature(MetadataInput.Routine other) {
        if (signature.strictNullInput!=other.strictNullInput || !signature.approvedContract.equals(other.approvedContract) || !signature.sameTemporalEvidence(other) ||
                !signature.numericArguments.equals(other.numericArguments) ||
                !Objects.equals(signature.numericResult,other.numericResult) ||
                signature.defaultMismatch(other,arguments.size())!=0 ||
                !sameParameter(signature.returns,other.returns) ||
                !signature.arguments.keySet().equals(other.arguments.keySet())) return false;
        return parameterMismatch(other)==0;
    }

    private String returnEvidence(MetadataInput.Routine destination) {
        if (!sameParameter(signature.returns,destination.returns))
            return parameterEvidence(signature.returns,destination.returns);
        if (!signature.sameTemporalEvidence(destination)) return "TEMPORAL RANGE";
        if (!Objects.equals(signature.numericResult,destination.numericResult)) return "NUMERIC DOMAIN";
        if (signature.strictNullInput!=destination.strictNullInput) return "NULL EVALUATION";
        return "APPROVED CONTRACT";
    }

    private int parameterMismatch(MetadataInput.Routine other) {
        for (int index:signature.arguments.keySet())
            if (!sameParameter(signature.arguments.get(index),other.arguments.get(index))) return index;
        return 0;
    }

    static String parameterEvidence(MetadataInput.Routine.Parameter left,MetadataInput.Routine.Parameter right) {
        if (left==null || right==null) return "PARAMETER MISSING";
        if (left.mode!=right.mode) return "PARAMETER MODE";
        if (!sameDomain(left.type,right.type))
            return SqlType.evidence(left.type)+" -> "+SqlType.evidence(right.type);
        if (left.jdbcType!=right.jdbcType) return "JDBC TYPE "+left.jdbcType+" -> "+right.jdbcType;
        if (left.nullable!=right.nullable) return "NULLABILITY "+left.nullable+" -> "+right.nullable;
        return "PARAMETER CONTRACT";
    }

    static boolean sameParameter(MetadataInput.Routine.Parameter a,MetadataInput.Routine.Parameter b) {
        return a!=null && b!=null && a.mode==b.mode && a.jdbcType==b.jdbcType && a.nullable==b.nullable && sameDomain(a.type,b.type);
    }

    // Enrich only rejected candidates. No literal, identifier or approval ID
    // may escape into the diagnostic, even when both results are SQL NULL.
    SqlProblem explainMismatch(MappedFunction other,SqlProblem issue) {
        int shared=Math.min(arguments.size(),other.arguments.size());
        for (int i=0;i<shared;i++) {
            TypedValue left=arguments.get(i),right=other.arguments.get(i);
            TypedValue.Difference delta=TypedValue.difference(left,right);
            if (delta!=TypedValue.Difference.NONE) {
                SqlProblem detail=QueryContract.mismatch(issue.getMessage(),argumentOffsets.get(i),
                        "ARGUMENT",i+1,delta,left,right);
                return new SqlProblem(issue.getMessage(),detail.offset,delta.name(),issue.flow+" → "+detail.flow);
            }
        }
        if (arguments.size()!=other.arguments.size())
            return argumentIssue(issue,shared+1,shared<arguments.size()?argumentOffsets.get(shared):issue.offset,"");
        int numeric=signature.numericMismatch(other.signature);
        int defaults=signature.defaultMismatch(other.signature,shared);
        int ordinal=numeric!=0?numeric:defaults;
        if (ordinal==0) ordinal=parameterMismatch(other.signature);
        if (ordinal==0) return matchingSignature(other.signature)?issue:
                new SqlProblem(issue.getMessage(),issue.offset,issue.subject,
                        issue.flow+" → UDF_RETURN "+returnEvidence(other.signature),issue.inputYear);
        int at=ordinal<=argumentOffsets.size()?argumentOffsets.get(ordinal-1):issue.offset;
        String role=numeric!=0?"NUMERIC_DOMAIN":defaults!=0?"DEFAULT":"PARAMETER";
        String detail=numeric!=0 || defaults!=0?"":" "+parameterEvidence(signature.arguments.get(ordinal),
                other.signature.arguments.get(ordinal));
        return new SqlProblem(issue.getMessage(),at,role,issue.flow+" → "+role+"("+ordinal+")"+detail,issue.inputYear);
    }

    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof MappedFunction)) return false;
        MappedFunction call=(MappedFunction)other;
        if (resultState!=call.resultState || arguments.size()!=call.arguments.size() || !matchingSignature(call.signature)) return false;
        for (int i=0;i<arguments.size();i++) if (!TypedValue.sameResult(arguments.get(i),call.arguments.get(i))) return false;
        return true;
    }

    private static SqlProblem problem(MetadataInput.Routine routine,String code,int at) {
        return new SqlProblem(code,at,ContentHash.hash(routine.approvedContract.getBytes(StandardCharsets.UTF_8)));
    }
}
