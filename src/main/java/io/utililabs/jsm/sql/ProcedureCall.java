package io.utililabs.jsm.sql;

import io.utililabs.jsm.internal.InputSnapshot;
import io.utililabs.jsm.api.Limits;
import io.utililabs.jsm.source.*;
import java.sql.DatabaseMetaData;
import java.sql.JDBCType;
import java.util.*;

/** Native statements and JDBC escapes use separate approvals and share the resolved signature. */
final class ProcedureCall {
    static final int MAX_ARGUMENTS=1024;
    private static final String ISSUE="PROCEDURE_CALL_CONTRACT_REQUIRED";
    private final List<Token> active=new ArrayList<>();
    private final List<Token> comments=new ArrayList<>();
    private final List<Token> tokens;
    private final String sql;
    private int next;
    private final List<Span> names=new ArrayList<>(),dots=new ArrayList<>();
    private final MetadataInput.Routine signature;
    private final List<String> arguments=new ArrayList<>();
    private final int[] argumentStarts;
    private final BitSet explicitNulls=new BitSet();
    private final Map<Integer,Span> expressions=new LinkedHashMap<>();
    private QueryContract argumentContract;
    private SqlSyntax argumentSyntax;
    private final NavigableMap<Integer,Integer> viewToCall=new TreeMap<>(),callToView=new TreeMap<>();
    private final Map<Integer,Integer> argumentOrdinals=new HashMap<>();
    private final ParameterStyle parameters;
    private final Map<Integer,Integer> outputScales;
    private final boolean execute;
    private final Limits limits;
    private final DialectProfile profile;

    ProcedureCall(String sql,DialectProfile db,SchemaCatalog schema,List<BindContract> inputs,
                          List<JDBCType> outputs,boolean nativeCall,ParameterStyle parameters,
                          Map<Integer,Integer> outputScales) throws SqlProblem {
        this(sql,db,schema,inputs,outputs,nativeCall,parameters,outputScales,Limits.builder().build(),db,null);
    }

    private ProcedureCall(String sql,DialectProfile db,SchemaCatalog schema,List<BindContract> inputs,
                          List<JDBCType> outputs,boolean nativeCall,ParameterStyle parameters,
                          Map<Integer,Integer> outputScales,Limits limits,DialectProfile destination,
                          DialectProfile counterpart) throws SqlProblem {
        this.profile=db;
        this.limits=limits;
        this.sql=sql;
        SqlSyntax.checkpoint(0);
        this.parameters=parameters;
        if (sql==null || db==null || schema==null || limits==null || destination==null)
            throw new SqlProblem(ISSUE,0);
        execute=nativeCall && db.dialect==Dialect.SQLSERVER;
        if (inputs==null || outputs==null || inputs.size()!=outputs.size() || inputs.size()>MAX_ARGUMENTS)
            throw new SqlProblem(ISSUE,0);
        this.outputScales=outputScaleSnapshot(outputScales,outputs);
        SqlLexer lexer=new SqlLexer(sql,db,SqlLexer.Templates.NONE,parameters,!nativeCall);
        tokens=new ArrayList<>();
        int markers=0;
        while (lexer.hasNextToken()) {
            Token token=lexer.nextToken();
            tokens.add(token);
            if (token.kind==Token.Kind.SPACE) continue;
            if (token.kind==Token.Kind.CUSTOM_SUBSTITUTION)
                throw new SqlProblem("CUSTOM_PARAMETER_SUBSTITUTION_REQUIRED",token.span.start);
            if (token.kind==Token.Kind.CUSTOM_ESCAPED)
                throw new SqlProblem("CUSTOM_PARAMETER_ESCAPED_LITERAL_REQUIRED",token.span.start);
            if (token.kind==Token.Kind.COMMENT) {
                String raw=token.span.in(sql);
                if (!nativeCall && (!raw.startsWith("/*") || raw.indexOf('?')>=0 ||
                        raw.indexOf('{')>=0 || raw.indexOf('}')>=0))
                    throw new SqlProblem(ISSUE,token.span.start);
                comments.add(token);
                continue;
            }
            if (token.kind==Token.Kind.HINT ||
                    token.kind==Token.Kind.EXECUTABLE_COMMENT || active.size()>2064)
                throw new SqlProblem(ISSUE,token.span.start);
            if (!nativeCall && token.kind==Token.Kind.QUESTION && ++markers>inputs.size())
                throw new SqlProblem(ISSUE,token.span.start,"MARKER")
                        .inArgument(token.span.start,"PROCEDURE_ARGUMENT",markers,"");
            active.add(token);
        }
        if (nativeCall) {
            if (active.isEmpty()) throw new SqlProblem(ISSUE,0);
            String verb=active.get(0).span.in(sql);
            if (!Token.sameWord("CALL",verb) && (!execute || active.size()<2 ||
                    active.get(1).kind!=Token.Kind.WORD && active.get(1).kind!=Token.Kind.IDENTIFIER))
                throw new SqlProblem("DYNAMIC_EXECUTION_CONTRACT_REQUIRED",0);
            if (execute && systemStatement(active,sql)>=0)
                throw new SqlProblem("DYNAMIC_EXECUTION_CONTRACT_REQUIRED",0);
            if (!db.baselineFamily()) throw new SqlProblem(ISSUE,0);
            if (execute && Token.sameWord(verb,"EXECUTE")) expect("EXECUTE");
            else expect(execute?"EXEC":"CALL");
        } else { expect("{"); expect("CALL"); }
        List<String> name=new ArrayList<>();
        for (;;) {
            Token part=take();
            if (part.kind!=Token.Kind.WORD && part.kind!=Token.Kind.IDENTIFIER || names.size()>=3)
                throw new SqlProblem(ISSUE,part.span.start);
            name.add(IdentifierRules.validate(part.span.in(sql),db,names.isEmpty()?
                    IdentifierRules.Position.NAME:IdentifierRules.Position.AFTER_DOT,part.span.start));
            names.add(part.span);
            if (execute && (next==active.size() || !".".equals(active.get(next).span.in(sql)))) break;
            Token delimiter=take();
            if ("(".equals(delimiter.span.in(sql))) break;
            if (!".".equals(delimiter.span.in(sql))) throw new SqlProblem(ISSUE,delimiter.span.start);
            dots.add(delimiter.span);
        }
        if (name.size()!=2 && !(name.size()==3 && db.dialect.has(Dialect.Feature.PACKAGES)))
            throw new SqlProblem(ISSUE,names.get(0).start);
        List<Integer> ends=nativeCall?argumentEnds():Collections.emptyList();
        int supplied=nativeCall?ends.size():inputs.size();
        if (!nativeCall && markers<supplied) {
            int at=active.get(active.size()-1).span.start;
            throw new SqlProblem(ISSUE,at,"MARKER").inArgument(at,"PROCEDURE_ARGUMENT",markers+1,"");
        }
        schema.requireProcedureEvidence(names.get(0).start);
        signature=schema.procedure(name,supplied);
        argumentStarts=new int[supplied];
        if (signature==null || signature.approvedContract==null || signature.approvedContract.isEmpty() ||
                signature.nativeCall!=nativeCall) throw new SqlProblem(ISSUE,names.get(0).start);
        if (nativeCall) {
            for (int i=1;i<=supplied;i++) {
                if (i>1) expect(",");
                try {
                    int end=ends.get(i-1);
                    nativeArgument(i,db,end);
                    if (next!=end) throw new SqlProblem(ISSUE,argumentStarts[i-1]);
                }
                catch (SqlProblem issue) { throw atArgument(issue,i); }
            }
            if (!execute) expect(")");
            for (int i=supplied+1;i<=signature.arguments.size();i++)
                if (!signature.acceptsDefaultRange(i)) throw numericIssue(i,names.get(0).start);
            if (!expressions.isEmpty()) argumentContract=readExpressions(db,schema,destination,counterpart);
            if (next<active.size()) throw new SqlProblem(ISSUE,active.get(next).span.start);
            return;
        }
        if (signature.arguments.size()!=inputs.size()) throw new SqlProblem(ISSUE,names.get(0).start);
        for (int i=0;i<inputs.size();i++) {
            if (i>0) expect(",");
            try { jdbcArgument(i,inputs.get(i),outputs.get(i)); }
            catch (SqlProblem issue) { throw atArgument(issue,i+1); }
        }
        expect(")"); expect("}");
        if (next<active.size()) throw new SqlProblem(ISSUE,active.get(next).span.start);
    }

    private static SqlProblem atArgument(SqlProblem issue,int ordinal) {
        return issue.inArgument(issue.offset,"PROCEDURE_ARGUMENT",ordinal,"");
    }

    private void nativeArgument(int i,DialectProfile db,int end) throws SqlProblem {
        if (i<1 || i>argumentStarts.length || end<=next || end>active.size())
            throw new SqlProblem(ISSUE,names.get(0).start,"ARGUMENT_BOUNDARY","PROCEDURE_ARGUMENT["+i+"]");
        Token token=take();
        argumentStarts[i-1]=token.span.start;
        MetadataInput.Routine.Parameter parameter=signature.arguments.get(i);
        if (parameter==null || parameter.type==null || parameter.mode!=DatabaseMetaData.procedureColumnIn)
            throw new SqlProblem(ISSUE,token.span.start);
        boolean negativeNumber=end==next+1 && token.kind==Token.Kind.SYMBOL && "-".equals(token.span.in(sql)) &&
                active.get(next).kind==Token.Kind.NUMBER;
        if (next<end && !negativeNumber) {
            if (execute) throw new SqlProblem(ISSUE,token.span.start);
            SqlPlan.Feature.PROCEDURE_IN_EXPRESSION.require(db,token.span.start);
            expressions.put(i,new Span(token.span.start,active.get(end-1).span.end));
            arguments.add("EXPRESSION");
            next=end;
            return;
        }
        if (token.kind==Token.Kind.WORD && "NULL".equals(Token.keyword(token.span.in(sql)))) {
            // Arity has already selected a single approved signature. A supplied
            // NULL consumes a slot and must never invoke its trailing default.
            if (parameter.nullable!=DatabaseMetaData.procedureNullable)
                throw new SqlProblem("PROCEDURE_NULL_INPUT_REQUIRED",token.span.start,"","SQL_NULL");
            explicitNulls.set(i);
            arguments.add(token.span.in(sql));
            return;
        }
        if (token.kind==Token.Kind.CUSTOM_BIND && parameters!=null) {
            JDBCType declared=parameters.type(token,sql);
            if (parameter.type.integer==null || declared==null || declared.getVendorTypeNumber()!=parameter.jdbcType ||
                    parameter.nullable!=DatabaseMetaData.procedureNullable)
                throw new SqlProblem(ISSUE,token.span.start);
            BindContract input=BindContract.typed(declared);
            requireInteger(input,parameter.type,token.span.start);
            checkNumeric(i,input.range,token.span.start);
            arguments.add(token.span.in(sql));
            return;
        }
        if (parameter.type.verifiedVarchar()) {
            int at=token.span.start;
            if (!signature.preservesText || token.kind!=Token.Kind.STRING || sql.charAt(at)!='\'' ||
                    token.span.end-at>1026) throw new SqlProblem("PROCEDURE_CHARACTER_INPUT_REQUIRED",at);
            String value=LiteralQuotes.quotedBody(token.span,sql,"PROCEDURE_CHARACTER_INPUT_REQUIRED",false,null);
            LiteralQuotes.requirePortableText(value,db,true,at);
            if (!BindContract.validText(value) || value.isEmpty() ||
                    !BindContract.varchar(value).fitsCharacterInput(parameter.type))
                throw new SqlProblem("PROCEDURE_CHARACTER_INPUT_REQUIRED",at);
            arguments.add(token.span.in(sql));
            return;
        }
        if (parameter.type.temporal()) throw new SqlProblem("PROCEDURE_TEMPORAL_INPUT_REQUIRED",token.span.start);
        String sign="";
        if (negativeNumber) {
            sign="-";
            token=take();
        }
        if (token.kind!=Token.Kind.NUMBER || token.span.end-token.span.start>39)
            throw new SqlProblem(ISSUE,token.span.start);
        String raw=token.span.in(sql);
        if (!raw.matches("[0-9]+(?:\\.[0-9]+)?")) throw new SqlProblem(ISSUE,token.span.start);
        java.math.BigDecimal number=new java.math.BigDecimal(sign+raw);
        NumericRange point=NumericRange.point(number);
        Integer scale=parameter.type.integer!=null?Integer.valueOf(0):parameter.type.scale;
        if (scale==null || raw.length()-(number.scale()>0?1:0)>38 || !point.fits(parameter.type) || number.scale()>scale)
            throw new SqlProblem(ISSUE,argumentStarts[i-1],"NUMERIC_DOMAIN","LITERAL → "+SqlType.evidence(parameter.type));
        checkNumeric(i,point,argumentStarts[i-1]);
        arguments.add(sign+raw);
    }

    private void jdbcArgument(int i,BindContract in,JDBCType out) throws SqlProblem {
        Token marker=take();
        argumentStarts[i]=marker.span.start;
        MetadataInput.Routine.Parameter parameter=signature.arguments.get(i+1);
        int at=marker.span.start;
        if (marker.kind!=Token.Kind.QUESTION || parameter==null || parameter.type==null)
            throw new SqlProblem(ISSUE,at,"MARKER","CALLABLE MARKER");
        if ((in!=null)!=(parameter.mode!=DatabaseMetaData.procedureColumnOut) ||
                (out!=null)!=(parameter.mode!=DatabaseMetaData.procedureColumnIn))
            throw new SqlProblem(ISSUE,at,"MODE","JDBC "+(in==null?out==null?"MISSING":"OUT":out==null?"IN":"INOUT")+
                    " → PARAMETER MODE "+parameter.mode);
        if (in!=null && (in.jdbc==null || in.jdbc.getVendorTypeNumber()!=parameter.jdbcType))
            throw new SqlProblem(ISSUE,at,"INPUT_TYPE","JDBC INPUT "+(in.jdbc==null?"UNKNOWN":in.jdbc.name())+
                    " → JDBC TYPE "+parameter.jdbcType);
        if (out!=null && out.getVendorTypeNumber()!=parameter.jdbcType)
            throw new SqlProblem(ISSUE,at,"OUTPUT_TYPE","JDBC OUTPUT "+out.name()+" → JDBC TYPE "+parameter.jdbcType);
        if (in!=null && parameter.nullable==DatabaseMetaData.procedureNoNulls &&
                in.nullability!=TypedValue.Nullability.NOT_NULL)
            throw new SqlProblem(ISSUE,at,"NULLABILITY","JDBC "+in.nullability+" → NOT_NULL");
        if (BindContract.fixedPoint(out) && (parameter.type.scale==null ||
                !parameter.type.scale.equals(this.outputScales.get(i+1))))
            throw new SqlProblem("PROCEDURE_OUTPUT_SCALE_REQUIRED",marker.span.start);
        if (in!=null && parameter.type.integer!=null) requireInteger(in,parameter.type,marker.span.start);
        if (in!=null && parameter.type.family==SqlType.Family.EXACT_DECIMAL && !in.nullDecimal() &&
                (in.domain==null || in.domain.scale==null || parameter.type.scale==null || in.domain.scale>parameter.type.scale ||
                        in.range==null || !in.range.fits(parameter.type)))
            throw new SqlProblem("PROCEDURE_DECIMAL_INPUT_REQUIRED",marker.span.start);
        if (in!=null && in.nullability!=TypedValue.Nullability.NULL_ONLY) checkNumeric(i+1,in.range,marker.span.start);
        if (in!=null && parameter.type.temporal())
            checkTemporal(new TemporalValue.Bound(i+1,in,parameter.type,marker.span.start),marker.span.start);
        if (in!=null && parameter.type.verifiedVarchar() && !in.fitsCharacterInput(parameter.type))
            throw new SqlProblem("PROCEDURE_CHARACTER_INPUT_REQUIRED",marker.span.start);
    }

    private void verifyArgumentContracts(MetadataInput.Routine destination,int at) throws SqlProblem {
        if (signature.arguments.size()!=destination.arguments.size())
            throw argumentProblem(ISSUE,Math.min(signature.arguments.size(),destination.arguments.size())+1,at,"ARITY");
        for (int ordinal=explicitNulls.nextSetBit(1);ordinal>=0;ordinal=explicitNulls.nextSetBit(ordinal+1)) {
            MetadataInput.Routine.Parameter target=destination.arguments.get(ordinal);
            if (target==null) throw argumentProblem(ISSUE,ordinal,at,"MISSING");
            if (target.nullable!=DatabaseMetaData.procedureNullable)
                throw argumentProblem("PROCEDURE_NULL_INPUT_REQUIRED",ordinal,at,"SQL_NULL");
        }
        int omitted=signature.nativeCall?signature.defaultMismatch(destination,arguments.size()):0;
        if (omitted!=0) throw new SqlProblem(ISSUE,at).inArgument(at,"PROCEDURE_ARGUMENT",omitted,"DEFAULT");
        int numeric=signature.numericMismatch(destination);
        if (numeric!=0) throw argumentProblem("PROCEDURE_NUMERIC_CONTRACT_CHANGED",numeric,at,"NUMERIC DOMAIN");
        if (signature.preservesText!=destination.preservesText || !signature.sameTemporalEvidence(destination))
            throw new SqlProblem(ISSUE,at,"",signature.preservesText!=destination.preservesText?
                    "PROCEDURE CHARACTER DOMAIN":"PROCEDURE TEMPORAL RANGE");
        for (int i=1;i<=signature.arguments.size();i++)
            if (!MappedFunction.sameParameter(signature.arguments.get(i),destination.arguments.get(i)))
                throw argumentProblem(ISSUE,i,at,MappedFunction.parameterEvidence(
                        signature.arguments.get(i),destination.arguments.get(i)));
    }

    private SqlProblem argumentProblem(String code,int ordinal,int fallback,String evidence) {
        int at=ordinal>0 && ordinal<=argumentStarts.length?argumentStarts[ordinal-1]:fallback;
        return new SqlProblem(code,at).inArgument(at,"PROCEDURE_ARGUMENT",ordinal,evidence);
    }

    private void checkNumeric(int ordinal,NumericRange actual,int offset) throws SqlProblem {
        NumericRange required=signature.numericArguments.get(ordinal);
        if (required!=null && !required.coversRange(actual)) throw new SqlProblem("PROCEDURE_NUMERIC_INPUT_RANGE_REQUIRED",offset);
    }

    private static SqlProblem numericIssue(int ordinal,int offset) {
        return new SqlProblem("PROCEDURE_NUMERIC_INPUT_RANGE_REQUIRED",offset)
                .inArgument(offset,"PROCEDURE_ARGUMENT",ordinal,"");
    }

    private static void requireInteger(BindContract input,SqlType type,int offset) throws SqlProblem {
        if (!input.fitsIntegerInput(type)) throw new SqlProblem("PROCEDURE_INTEGER_INPUT_REQUIRED",offset);
    }

    private void checkTemporal(TypedValue input,int at) throws SqlProblem {
        if (!signature.temporalEvidence(input.type()) || !signature.acceptsTemporal(input))
            throw new SqlProblem("PROCEDURE_TEMPORAL_INPUT_REQUIRED",at);
    }

    // The generated SELECT, labels and separators have no writable coordinates.
    private TextEdit translate(TextEdit edit,boolean intoCall) throws SqlProblem {
        Map.Entry<Integer,Integer> origin=(intoCall?viewToCall:callToView).floorEntry(edit.range.start);
        if (origin==null) throw new SqlProblem("PATCH_RULE_SCOPE_MISMATCH",edit.range.start);
        int delta=origin.getValue()-origin.getKey();
        int callStart=intoCall?origin.getValue():origin.getKey();
        Span argument=expressions.get(argumentOrdinals.get(callStart));
        if (argument==null || (long)edit.range.end+(intoCall?delta:0)>argument.end)
            throw new SqlProblem("PATCH_RULE_SCOPE_MISMATCH",edit.range.start);
        return edit.remap(new Span(edit.range.start+delta,edit.range.end+delta),edit.original,edit.replacement);
    }

    private SqlProblem originalProblem(SqlProblem problem) {
        Map.Entry<Integer,Integer> origin=viewToCall.floorEntry(problem.offset);
        if (origin==null) return problem.atOffset(viewToCall.isEmpty()?0:viewToCall.firstEntry().getValue());
        Integer ordinal=argumentOrdinals.get(origin.getValue());
        Span argument=expressions.get(ordinal);
        if (argument==null) return problem.atOffset(origin.getValue());
        int relative=Math.min(argument.end-argument.start,problem.offset-origin.getKey());
        return problem.inArgument(argument.start+relative,"PROCEDURE_ARGUMENT",ordinal,"");
    }

    private void planExpressions(DialectProfile destination,SchemaCatalog target,List<TextEdit> edits) throws SqlProblem {
        if (argumentContract==null) return;
        List<TextEdit> changes=new ArrayList<>();
        try {
            SqlEngine.scalarEdits(argumentSyntax,destination,target,argumentContract,changes);
            for (TextEdit edit:changes) edits.add(translate(edit,true));
        } catch (SqlProblem problem) { throw originalProblem(problem); }
    }

    // One parser view per call. Only closed, row-independent inputs may cross this boundary.
    private QueryContract readExpressions(DialectProfile profile,SchemaCatalog schema,DialectProfile destination,DialectProfile counterpart) throws SqlProblem {
        StringBuilder view=new StringBuilder("SELECT ");
        for (Map.Entry<Integer,Span> entry:expressions.entrySet()) {
            if (!viewToCall.isEmpty()) view.append(", ");
            Span span=entry.getValue();
            viewToCall.put(view.length(),span.start);
            callToView.put(span.start,view.length());
            argumentOrdinals.put(span.start,entry.getKey());
            view.append(entry.getValue().in(sql)).append(" AS jsm_arg_").append(entry.getKey());
        }
        QueryContract parsed;
        try {
            argumentSyntax=new SqlSyntax(view.toString(),profile,limits,Collections.emptyList(),false,false,false,parameters,counterpart);
            parsed=QueryReader.readArguments(argumentSyntax,destination.dialect,schema);
            parsed.requireGrammar();
            DialectGrammar.requireOperations(destination,parsed);
        } catch (SqlProblem problem) { throw originalProblem(problem); }
        QueryContract.Node row=parsed.nodes.size()==1?parsed.nodes.get(0):null;
        if (row==null || row.kind!=QueryContract.Kind.BLOCK || row.columns==null ||
                row.columns.size()!=expressions.size() || row.resultRows!=1 || !row.relations.isEmpty() ||
                row.singletonFrom!=null || row.predicate!=null || row.grouping!=null || row.limit!=null ||
                row.distinct || !row.ordering.isEmpty())
            throw new SqlProblem(ISSUE,expressions.values().iterator().next().start);
        int index=0;
        for (Map.Entry<Integer,Span> entry:expressions.entrySet()) {
            MetadataInput.Routine.Parameter parameter=signature.arguments.get(entry.getKey());
            QueryContract.Column column=row.columns.get(index++);
            Span span=entry.getValue();
            Integer start=callToView.get(span.start);
            if (start==null || parameter==null || parameter.type==null)
                throw argumentProblem(ISSUE,entry.getKey(),span.start,"ARGUMENT_CONTRACT");
            int expectedLabel=start+(span.end-span.start)+" AS ".length();
            if (column==null || column.value==null || column.labelSpan==null || column.labelSpan.start!=expectedLabel ||
                    !("jsm_arg_"+entry.getKey()).equals(column.labelSpan.in(argumentSyntax.sql)))
                throw argumentProblem(ISSUE,entry.getKey(),span.start,"EXPRESSION_BOUNDARY");
            TypedValue input=column.value;
            // The entire numeric or civil input domain must fit the IN slot.
            // JDBC markers and OUT slots keep their own types.
            boolean compatible=parameter.acceptsInput(input.type(),profile.dialect,false);
            // A typed numeric CAST propagates a NULL marker unchanged. Only
            // admit unknown marker nullability when the slot accepts both
            // cases and the entire non-null domain has been established.
            boolean acceptsEither=parameter.nullable==DatabaseMetaData.procedureNullable &&
                    input instanceof Scalar && ((Scalar)input).provenNumericBind(profile.dialect);
            if (!compatible || !InsertRows.rowExpression(input) || input.nullability()==null ||
                    input.nullability()==TypedValue.Nullability.UNKNOWN && !acceptsEither ||
                    parameter.type.verifiedVarchar() && (!signature.preservesText || !input.excludesEmptyText()) ||
                    parameter.nullable==DatabaseMetaData.procedureNoNulls && input.nullability()!=TypedValue.Nullability.NOT_NULL)
                throw argumentProblem(ISSUE,entry.getKey(),entry.getValue().start,"EXPRESSION");
            if (!signature.acceptsNumeric(entry.getKey(),input)) throw numericIssue(entry.getKey(),entry.getValue().start);
            if (parameter.type.temporal()) {
                try { checkTemporal(input,entry.getValue().start); }
                catch (SqlProblem issue) { throw atArgument(issue,entry.getKey()); }
            }
        }
        return parsed;
    }

    /** Offset of the first argument in the token list, or -1 for a normal procedure. */
    static int systemStatement(List<Token> tokens,String sql) {
        if (tokens.size()<2 || tokens.get(0).kind!=Token.Kind.WORD) return -1;
        String verb=Token.keyword(tokens.get(0).span.in(sql));
        if (!"EXEC".equals(verb) && !"EXECUTE".equals(verb)) return -1;
        int part=1;
        if (tokens.size()>=4 && ".".equals(tokens.get(2).span.in(sql))) {
            if (!systemName(tokens.get(1),sql,"sys")) return -1;
            part=3;
        }
        return systemName(tokens.get(part),sql,"sp_executesql")?part+1:-1;
    }

    private static boolean systemName(Token token,String sql,String name) {
        if (token.kind==Token.Kind.WORD) return Token.sameWord(name,token.span.in(sql));
        if (token.kind!=Token.Kind.IDENTIFIER) return false;
        String spelling=token.span.in(sql);
        return spelling.length()==name.length()+2 && Token.matches(spelling,1,name);
    }

    /** One physical boundary per supplied argument, shared by arity and typed consumption. */
    private List<Integer> argumentEnds() throws SqlProblem {
        List<Integer> ends=new ArrayList<>();
        int depth=0,start=next;
        for (int i=next;i<active.size();i++) {
            Token token=active.get(i);
            if ((i&255)==0) SqlSyntax.checkpoint(token.span.start);
            switch (token.kind) {
                case WORD: case NUMBER: case STRING: case IDENTIFIER: case CUSTOM_BIND: continue;
                case SYMBOL: break;
                default: throw atArgument(new SqlProblem(ISSUE,token.span.start),ends.size()+1);
            }
            String raw=token.span.in(sql);
            if (raw.equals("(")) {
                if (++depth>limits.maxParseDepth)
                    throw atArgument(new SqlProblem("PARSE_DEPTH_LIMIT",token.span.start),ends.size()+1);
                continue;
            }
            if (raw.equals(")") && depth>0) { depth--; continue; }
            boolean close=raw.equals(")");
            if (raw.equals(";") || close && execute) throw new SqlProblem(ISSUE,token.span.start);
            if (!close && (!raw.equals(",") || depth!=0)) continue;
            if (close && i==next) return ends;
            if (i==start || ends.size()>=MAX_ARGUMENTS)
                throw atArgument(new SqlProblem(ISSUE,token.span.start),ends.size()+1);
            ends.add(i);
            if (close) return ends;
            start=i+1;
        }
        if (!execute || depth!=0) throw new SqlProblem(ISSUE,sql.length());
        if (start<active.size()) {
            if (ends.size()>=MAX_ARGUMENTS) throw new SqlProblem(ISSUE,active.get(start).span.start);
            ends.add(active.size());
        } else if (!ends.isEmpty()) throw atArgument(new SqlProblem(ISSUE,sql.length()),ends.size()+1);
        return ends;
    }

    private Token take() throws SqlProblem {
        if (next>=active.size()) throw new SqlProblem(ISSUE,sql.length());
        return active.get(next++);
    }

    private void expect(String spelling) throws SqlProblem {
        Token token=take();
        if (!Token.sameWord(spelling,token.span.in(sql))) throw new SqlProblem(ISSUE,token.span.start);
    }

    // Protect callable verification from changing and erased caller maps.
    // Null output slots mark input-only arguments and cannot own a scale.
    private static Map<Integer,Integer> outputScaleSnapshot(Map<?,?> source,List<?> outputs) throws SqlProblem {
        if (source==null) throw new SqlProblem(ISSUE,0);
        String issue="PROCEDURE_OUTPUT_SCALE_REQUIRED";
        Map<Integer,Integer> copy;
        try { copy=InputSnapshot.map(source,Integer.class,Integer.class,MAX_ARGUMENTS,issue); }
        catch (InputSnapshot.InvalidInput invalid) { throw new SqlProblem(issue,0); }
        if (copy.size()>outputs.size()) throw new SqlProblem(ISSUE,0);
        for (Map.Entry<Integer,Integer> entry:copy.entrySet()) {
            int index=entry.getKey(),scale=entry.getValue();
            if (index<1 || index>outputs.size() || scale<0) throw new SqlProblem(issue,0);
            Object output=outputs.get(index-1);
            if (!(output instanceof JDBCType) || !BindContract.fixedPoint((JDBCType)output))
                throw new SqlProblem(issue,0);
        }
        return copy.isEmpty()?Collections.emptyMap():Collections.unmodifiableMap(copy);
    }

    static SqlPlan plan(String sql,DialectProfile from,DialectProfile to,SchemaCatalog source,SchemaCatalog target,
                        List<BindContract> inputs,List<JDBCType> outputs,boolean nativeCall,ParameterStyle parameters,
                        Map<Integer,Integer> outputScales,Limits limits) throws SqlProblem {
        try (SqlSyntax.Deadline budget=new SqlSyntax.Deadline(limits)) {
            SqlSyntax.checkpoint(0);
            ProcedureCall before=new ProcedureCall(sql,from,source,inputs,outputs,nativeCall,parameters,outputScales,limits,to,to);
            target.requireProcedureEvidence(before.names.get(0).start);
            MetadataInput.Routine destination=target.procedure(before.signature.approvedContract);
            int at=before.names.get(0).start;
            if (destination==null || nativeCall!=destination.nativeCall ||
                    destination.name.size()!=2 &&
                    !(destination.name.size()==3 && to.dialect.has(Dialect.Feature.PACKAGES)))
                throw new SqlProblem(ISSUE,at);
            before.verifyArgumentContracts(destination,at);
            List<TextEdit> edits=new ArrayList<>();
            if (nativeCall) CommentRules.plan(sql,before.comments,to,edits);

            before.planExpressions(to,target,edits);
            boolean execTarget=nativeCall && to.dialect==Dialect.SQLSERVER;
            if (before.execute!=execTarget) {
                Span verb=before.active.get(0).span;
                edits.add(new TextEdit(verb,verb.in(sql),Token.styleKeywords(verb.in(sql),execTarget?"EXEC":"CALL"),Rule.PROCEDURE_CALL.id));
                int end=before.names.get(before.names.size()-1).end;
                Span last=before.active.get(before.active.size()-1).span;
                if (execTarget) {
                    Span open=before.active.get(before.names.size()*2).span;
                    String separator=!before.arguments.isEmpty() && open.start==end &&
                            before.active.get(before.names.size()*2+1).span.start==open.end?" ":"";
                    edits.add(new TextEdit(open,"(",separator,Rule.PROCEDURE_CALL.id));
                    edits.add(new TextEdit(last,")","",Rule.PROCEDURE_CALL.id));
                } else {
                    edits.add(new TextEdit(new Span(end,end),"",before.arguments.isEmpty()?"()":"(",Rule.PROCEDURE_CALL.id));
                    if (!before.arguments.isEmpty())
                        edits.add(new TextEdit(new Span(last.end,last.end),"",")",Rule.PROCEDURE_CALL.id));
                }
            }
            for (int i=0;i<before.names.size();i++) {
                Span part=before.names.get(i);
                String spelling;
                if (i==1 && before.names.size()==3 && destination.name.size()==2) {
                    // Preserve spaces on either side of the separator when a package disappears.
                    Span dot=before.dots.get(1);
                    part=new Span(part.start,dot.end);
                    spelling=sql.substring(before.names.get(i).end,dot.start);
                } else {
                    int index=i==before.names.size()-1?destination.name.size()-1:i;
                    spelling=MappedFunction.render(destination,destination.name.get(index),part.in(sql),to,part.start);
                    if (i==1 && before.names.size()==2 && destination.name.size()==3)
                        spelling=MappedFunction.render(destination,destination.name.get(1),null,to,part.start)+"."+spelling;
                }
                String raw=part.in(sql);
                if (!raw.equals(spelling)) edits.add(new TextEdit(part,raw,spelling,Rule.PROCEDURE_CALL.id));
            }
            edits.sort(TextEdit.ORDER);
            TextEdit.Preview candidate=new TextEdit.Preview(sql,limits.maxFileBytes);
            for (TextEdit edit:edits) {
                SqlSyntax.checkpoint(edit.range.start);
                if (!candidate.append(edit)) throw new SqlProblem("COMMENT_EXECUTION_BOUNDARY_CHANGED",edit.range.start);
            }
            if (candidate.oversized()) throw new SqlProblem("PATCH_SIZE_LIMIT",0);
            String result=candidate.finish();
            ProcedureCall after=before.verify(result,to,target,inputs,outputs,edits);
            if (!edits.isEmpty()) {
                String origin=before.evidence(from),destinationEvidence=after.evidence(to);
                edits.replaceAll(edit->edit.withEvidence(origin,destinationEvidence));
            }
            EnumSet<SqlPlan.Feature> observed=EnumSet.of(SqlPlan.Feature.ROUTINE,SqlPlan.Feature.PROCEDURE_CALL);
            if (before.argumentStarts.length<before.signature.arguments.size()) observed.add(SqlPlan.Feature.PROCEDURE_DEFAULTS);
            if (!before.comments.isEmpty()) observed.add(SqlPlan.Feature.COMMENT);
            if (!inputs.isEmpty() || !outputs.isEmpty()) observed.add(SqlPlan.Feature.BIND);
            if (before.argumentSyntax!=null) {
                observed.add(SqlPlan.Feature.PROCEDURE_IN_EXPRESSION);
                before.argumentSyntax.collectFeatures(observed);
            }
            SqlSyntax.checkpoint(at);
            return SqlPlan.procedure(result,at,edits,observed);
        }
    }

    private String evidence(DialectProfile profile) {
        String header=profile.dialect.id()+"@"+profile.version+" "+(signature.nativeCall?"NATIVE_CALL":"JDBC_CALL");
        StringJoiner arguments=new StringJoiner(",","(",")");
        for (int i=1;i<=signature.arguments.size();i++) {
            MetadataInput.Routine.Parameter p=signature.arguments.get(i);
            String mode=p.mode==DatabaseMetaData.procedureColumnIn?"IN":p.mode==DatabaseMetaData.procedureColumnOut?"OUT":"INOUT";
            String input=explicitNulls.get(i)?" SQL_NULL":i>argumentStarts.length?" DEFAULT "+signature.defaultState(i-1):"";
            arguments.add(mode+" "+SqlType.evidence(p.type)+(p.nullable==DatabaseMetaData.procedureNullable?" NULLABLE":" NOT_NULL")+input);
        }
        String details=arguments.toString();
        if (details.length()>512)
            details="("+signature.arguments.size()+" PARAMETERS SHA256 "+
                    ContentHash.hash(details.getBytes(java.nio.charset.StandardCharsets.UTF_8))+")";
        return header+details+" -> NO_RESULT_SET";
    }

    ProcedureCall verify(String result,DialectProfile to,SchemaCatalog target,List<BindContract> inputs,List<JDBCType> outputs,
                List<TextEdit> edits) throws SqlProblem {
        int at=names.get(0).start;
        if (edits==null) throw new SqlProblem("PATCH_CONFLICT",0);
        ProcedureCall after;
        try { after=new ProcedureCall(result,to,target,inputs,outputs,signature.nativeCall,parameters,outputScales,limits,to,profile); }
        catch (SqlProblem problem) { throw SqlVerifier.rejectedTarget(problem,sql,result,edits,target); }
        if (!after.signature.approvedContract.equals(signature.approvedContract) ||
                !arguments.equals(after.arguments) || !explicitNulls.equals(after.explicitNulls))
            throw new SqlProblem(ISSUE,at);
        verifyArgumentContracts(after.signature,at);
        if (!expressions.keySet().equals(after.expressions.keySet())) throw new SqlProblem(ISSUE,at);
        List<TextEdit> argumentEdits=new ArrayList<>();
        SqlVerifier.PatchCursor patch=new SqlVerifier.PatchCursor(sql,result);
        int comment=0;
        for (TextEdit edit:edits) {
            Span changed=patch.accept(edit);
            Integer start=callToView.floorKey(edit.range.start);
            Span argument=start==null?null:expressions.get(argumentOrdinals.get(start));
            if (argument!=null && edit.range.end<=argument.end) {
                argumentEdits.add(translate(edit,false));
                continue;
            }
            if (signature.nativeCall && Rule.COMMENT_DELIMITER.id.equals(edit.rule)) {
                while (comment<comments.size() && comments.get(comment).span.end<=edit.range.start) comment++;
                if (comment<comments.size() && SqlVerifier.ownsDelimiter(sql,comments.get(comment),to,edit)) continue;
            }
            if (!Rule.PROCEDURE_CALL.id.equals(edit.rule) || !owns(edit,changed,after))
                throw new SqlProblem("PATCH_RULE_SCOPE_MISMATCH",edit.range.start);
        }
        patch.finish();
        if (argumentContract!=null) {
            if (after.argumentContract==null) throw new SqlProblem(ISSUE,at);
            try {
                SqlVerifier.verifyArguments(argumentSyntax,argumentContract,after.argumentSyntax,after.argumentContract,argumentEdits);
            } catch (SqlProblem problem) { throw originalProblem(problem); }
        }
        verifyComments(after,edits,to);
        return after;
    }

    private boolean owns(TextEdit edit,Span changed,ProcedureCall after) {
        Span range=edit.range;
        int part=names.indexOf(range);
        if (part>=0) {
            if (part==1 && names.size()==2 && after.names.size()==3)
                return changed.equals(new Span(after.names.get(1).start,after.names.get(2).end)) &&
                        after.dots.get(1).start==after.names.get(1).end && after.dots.get(1).end==after.names.get(2).start;
            int index=part==names.size()-1?after.names.size()-1:part;
            return changed.equals(after.names.get(index));
        }
        if (names.size()==3 && after.names.size()==2 && range.equals(new Span(names.get(1).start,dots.get(1).end)))
            return edit.replacement.equals(sql.substring(names.get(1).end,dots.get(1).start));
        if (execute==after.execute) return false;
        if (range.equals(active.get(0).span)) return changed.equals(after.active.get(0).span);
        Span last=active.get(active.size()-1).span;
        if (!execute) return range.equals(last) && edit.replacement.isEmpty() ||
                range.equals(active.get(names.size()*2).span) && (edit.replacement.isEmpty() || edit.replacement.equals(" "));
        if (range.start!=range.end) return false;
        if (range.start==names.get(names.size()-1).end) return edit.replacement.equals(arguments.isEmpty()?"()":"(");
        return range.start==last.end && !arguments.isEmpty() && edit.replacement.equals(")");
    }

    private void verifyComments(ProcedureCall after,List<TextEdit> edits,DialectProfile destination) throws SqlProblem {
        CommentRules.Attachments attachments=new CommentRules.Attachments(edits);
        int index=0;
        for (Token comment:comments) {
            while (index<after.tokens.size() && after.tokens.get(index).kind!=Token.Kind.COMMENT) index++;
            if (index==after.tokens.size()) throw new SqlProblem("COMMENT_EXECUTION_BOUNDARY_CHANGED",comment.span.start);
            Token line=after.tokens.get(index);
            if (SqlVerifier.shielded(sql,comment,after.sql,line,destination.dialect)) {
                index=SqlVerifier.verifyShieldedCall(sql,comment,after.sql,destination.dialect,after.tokens,index,
                        attachments.mappedEnd(comment,line));
            } else {
                attachments.verify(sql,comment,after.sql,line,destination);
                index++;
            }
        }
        for (;index<after.tokens.size();index++) if (after.tokens.get(index).kind==Token.Kind.COMMENT)
            throw new SqlProblem("COMMENT_EXECUTION_BOUNDARY_CHANGED",sql.length());
    }
}
