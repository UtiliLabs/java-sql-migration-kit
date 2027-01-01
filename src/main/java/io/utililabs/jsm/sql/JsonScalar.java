package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.*;
import net.sf.jsqlparser.expression.*;

/** Scalar JSON extraction with the document and every path segment tied to original tokens. */
final class JsonScalar implements TypedValue {
    final Span function,documentPrefix,documentSuffix;
    final Span pathSpan;
    final Span pathSuffix;
    final List<Span> pathPrefixes;
    private final List<Integer> segmentBindings;
    private final int pathOrdinal;
    boolean dynamicPath() { return pathOrdinal>0; }
    private final boolean memberPath;
    final List<Span> pathLiterals;
    final List<JsonPath> contracts;
    final List<TextValue> outcomes;

    private JsonScalar(Span function,Span documentPrefix,Span documentSuffix,Span pathSpan,List<Span> pathLiterals,List<JsonPath> contracts,
                       List<Integer> bindings,List<Span> prefixes,Span suffix,boolean memberPath) {
        segmentBindings=Collections.unmodifiableList(bindings);
        pathOrdinal=bindings.stream().filter(index->index>0).findFirst().orElse(0);
        this.memberPath=memberPath;
        pathPrefixes=Collections.unmodifiableList(prefixes);
        pathSuffix=suffix;
        this.function=function; this.documentPrefix=documentPrefix; this.documentSuffix=documentSuffix;
        this.pathSpan=pathSpan; this.pathLiterals=Collections.unmodifiableList(pathLiterals); this.contracts=Collections.unmodifiableList(contracts);
        List<TextValue> values=new ArrayList<>(contracts.size());
        for (JsonPath contract:contracts) values.add(TextValue.json(contract,pathOrdinal,memberPath));
        outcomes=Collections.unmodifiableList(values);
    }

    @Override public SqlType type() { return SqlType.text(); }
    @Override public Nullability nullability() { return TypedValue.alternativeNullability(outcomes); }
    @Override public boolean sameValue(TypedValue other) {
        if (!(other instanceof JsonScalar)) return false;
        JsonScalar scalar=(JsonScalar)other;
        return segmentBindings.equals(scalar.segmentBindings) && memberPath==scalar.memberPath && contracts.equals(scalar.contracts);
    }
    @Override public String domainEvidence() { return "CHARACTER "+nullability(); }
    @Override public String operationEvidence() {
        if (pathOrdinal==0 && outcomes.size()==1) return outcomes.get(0).operationEvidence();
        EnumSet<JsonPath.State> states=EnumSet.noneOf(JsonPath.State.class);
        for (JsonPath path:contracts) states.add(path.state);
        return "JSON_SCALAR("+(pathOrdinal>0?"BOUND_PATH":"BOUND_DOCUMENT")+","+states.toString().replace(" ","")+")";
    }

    static boolean recognizes(String form,Dialect db) { return Token.sameWord(function(db),form); }

    private static String function(Dialect db) {
        return db==Dialect.POSTGRESQL?"pg_catalog.jsonb_extract_path_text":"JSON_VALUE";
    }

    static JsonScalar read(Function call,ExpressionReader reader,SchemaCatalog schema) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        Dialect db=cursor.syntax.dialect;
        boolean postgres=db==Dialect.POSTGRESQL;
        List<Expression> args=FunctionContracts.arguments(call,2,postgres?17:2,cursor.position(),"JSON_SCALAR_FORM_REQUIRED");
        Span name=reader.functionName(call,cursor.position());
        reader.requireTextCallBoundary(name);
        Document doc=document(args.get(0),reader,postgres);
        List<String> documents=doc.values;
        int ordinal=doc.ordinal;
        Span prefix=doc.prefix,suffix=doc.suffix;
        cursor.expect(",");
        int pathStart=cursor.position();
        Expression first=args.get(1);
        boolean wrapper=!postgres && first instanceof Function && FunctionContracts.simple((Function)first,"CONCAT");
        boolean dynamic=wrapper || args.subList(1,args.size()).stream().anyMatch(JdbcParameter.class::isInstance);
        boolean members=dynamic && (postgres || wrapper);
        if (dynamic) SqlPlan.Feature.DYNAMIC_JSON_PATH.require(cursor.syntax.profile,pathStart);
        List<? extends Expression> parts=args.subList(1,args.size());
        if (wrapper) {
            Function concat=(Function)first;
            parts=FunctionContracts.arguments(concat,2,32,cursor.position(),"JSON_PATH_CONTRACT_REQUIRED");
            if (parts.size()%2!=0)
                throw cursor.problem("JSON_PATH_CONTRACT_REQUIRED");
            schema.requireBuiltin(concat,db,Collections.nCopies(parts.size(),SqlType.text()),pathStart);
            reader.requireTextCallBoundary(reader.functionName(concat,pathStart));
        }
        List<Integer> bindings=new ArrayList<>();
        List<Span> prefixes=new ArrayList<>(),literals=new ArrayList<>();
        Map<Integer,String> fixedSelectors=new HashMap<>();
        List<List<String>> alternatives=Collections.singletonList(Collections.emptyList());
        for (int i=0;i<parts.size();i++) {
            if (i>0) cursor.expect(",");
            int begin=i==0?pathStart:cursor.position();
            int segment=bindings.size();
            String separator=segment==0?"$.":".";
            boolean array=false;
            if (wrapper) {
                String delimiter=literal(parts.get(i++),reader,false,2);
                array=(segment==0?"$":"").equals(delimiter);
                if (!array && !separator.equals(delimiter)) throw cursor.problem("JSON_PATH_CONTRACT_REQUIRED");
                cursor.expect(",");
            }
            int at=cursor.position();
            Expression part=parts.get(i);
            boolean fixed=false;
            List<String> choices;
            if (part instanceof JdbcParameter) {
                if (array) throw cursor.problem("JSON_PATH_CONTRACT_REQUIRED");
                BoundPath bound=boundPath(part,reader,schema,documents.size());
                bindings.add(bound.ordinal);
                choices=bound.values;
            } else {
                String value=literal(part,reader,false,512);
                if (!dynamic) literals.add(new Span(at,cursor.previousEnd()));
                else {
                    bindings.add(0);
                    if (members && (array || !JsonPath.member(value))) {
                        fixed=true;
                        if (wrapper) {
                            String selector=array?value:"."+value;
                            if (value.length()<3 || value.charAt(0)!=(array?'[':'"') ||
                                    value.charAt(value.length()-1)!=(array?']':'"'))
                                throw cursor.problem("JSON_PATH_CONTRACT_REQUIRED");
                            value=value.substring(1,value.length()-1);
                            fixedSelectors.put(segment,selector);
                        }
                        if (!JsonPath.field(value) && !(postgres && JsonPath.fromEnd(value)))
                            throw cursor.problem("JSON_PATH_CONTRACT_REQUIRED");
                    }
                }
                choices=Collections.singletonList(value);
            }
            if (dynamic) prefixes.add(new Span(begin,fixed?cursor.previousEnd():at));
            if ((long)alternatives.size()*choices.size()*documents.size()>64)
                throw cursor.problem("JSON_PATH_CONTRACT_REQUIRED");
            List<List<String>> expanded=new ArrayList<>();
            for (List<String> prior:alternatives) for (String choice:choices) {
                if (choice==null || choice.length()>512 || members && !fixed && !JsonPath.member(choice) ||
                        choice.indexOf('"')>=0 && dynamic)
                    throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",at);
                if (choice.indexOf('"')>=0) SqlPlan.Feature.QUOTED_JSON_MEMBER.require(cursor.syntax.profile,at);
                List<String> path=new ArrayList<>(prior);
                path.add(choice);
                expanded.add(path);
            }
            alternatives=expanded;
        }
        if (wrapper && bindings.stream().noneMatch(index->index>0))
            throw cursor.problem("JSON_PATH_CONTRACT_REQUIRED");
        int last=cursor.previousEnd();
        if (wrapper) cursor.expect(")");
        Span suffixPath=dynamic?new Span(last,cursor.previousEnd()):null;
        Span pathSpan=new Span(pathStart,cursor.previousEnd());
        cursor.expect(")");
        schema.requireBuiltin(call,db,Collections.nCopies(args.size(),SqlType.text()),name.start);
        List<JsonPath> paths=new ArrayList<>();
        Map<String,com.google.gson.JsonElement> parsed=new HashMap<>();
        for (List<String> fields:alternatives)
            resolvePaths(documents,ordinal,fields,postgres || wrapper,cursor.syntax,pathStart,paths,parsed);
        // A wrapper's actual punctuation must agree with the container
        // observed on every path, including nullable document alternatives.
        for (Map.Entry<Integer,String> fixed:fixedSelectors.entrySet()) {
            int index=fixed.getKey(),at=prefixes.get(index).start;
            for (JsonPath path:paths) if (!fixed.getValue().equals(path.segment(index,at)))
                throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",at);
        }
        return new JsonScalar(name,prefix,suffix,pathSpan,literals,paths,bindings,prefixes,suffixPath,members);
    }

    private static void resolvePaths(List<String> documents,int ordinal,List<String> fields,boolean postgres,
                                     SqlSyntax syntax,int at,List<JsonPath> paths,
                                     Map<String,com.google.gson.JsonElement> parsed) throws SqlProblem {
        // Infer array/member roles from an actual document, not the ordering
        // of a nullable bind's alternatives. Preserve their original positions.
        if (documents==null || documents.isEmpty()) throw new SqlProblem("JSON_DOCUMENT_BIND_REQUIRED",at);
        String witness=null;
        for (String document:documents) if (document!=null) { witness=document; break; }
        JsonPath first=JsonPath.read(witness,ordinal,fields,postgres,syntax.maxDepth,at,parsed);
        for (String document:documents) {
            JsonPath path=document==null?first.nullDocument():document.equals(witness)?first:
                    JsonPath.read(document,ordinal,fields,postgres,syntax.maxDepth,at,parsed);
            requireResult(syntax.profile,path,at);
            if (!first.nativePath.equals(path.nativePath))
                throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",at);
            paths.add(path);
        }
    }

    static final class BoundPath {
        final int ordinal;
        final Span marker,literal;
        final List<String> values;
        BoundPath(int ordinal,Span marker,Span literal,List<String> values) {
            this.ordinal=ordinal; this.marker=marker; this.literal=literal; this.values=values;
        }
    }

    static BoundPath boundPath(Expression path,ExpressionReader reader,SchemaCatalog schema,int documents) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        Span literal=null;
        if (path instanceof Function && FunctionContracts.simple((Function)path,"CONCAT")) {
            Function call=(Function)path;
            List<Expression> inputs=FunctionContracts.arguments(call,2,2,cursor.position(),"JSON_PATH_CONTRACT_REQUIRED");
            int at=cursor.position();
            schema.requireBuiltin(call,cursor.syntax.dialect,Arrays.asList(SqlType.text(),SqlType.text()),at);
            reader.requireTextCallBoundary(reader.functionName(call,at));
            int start=cursor.position();
            if (!"$.".equals(literal(inputs.get(0),reader,false,2)))
                throw cursor.problem("JSON_PATH_CONTRACT_REQUIRED");
            literal=new Span(start,cursor.previousEnd());
            cursor.expect(",");
            path=inputs.get(1);
        }
        if (!(path instanceof JdbcParameter)) throw cursor.problem("JSON_PATH_CONTRACT_REQUIRED");
        int start=cursor.position();
        int ordinal=cursor.bindOrdinal((JdbcParameter)path);
        List<String> values=reader.consumeTextBind(ordinal,QueryContract.ArgumentRole.JSON_PATH).textAlternatives("JSON_PATH_CONTRACT_REQUIRED",start);
        Span marker=new Span(start,cursor.previousEnd());
        if (values.isEmpty() || (long)values.size()*documents>64) throw cursor.problem("JSON_PATH_CONTRACT_REQUIRED");
        if (literal!=null) cursor.expect(")");
        return new BoundPath(ordinal,marker,literal,values);
    }

    static final class Document {
        final Span prefix,suffix;
        final List<String> values;
        final int ordinal;
        Document(Span prefix,Span suffix,List<String> values,int ordinal) {
            this.prefix=prefix; this.suffix=suffix; this.values=values; this.ordinal=ordinal;
        }
    }

    static Document document(Expression argument,ExpressionReader reader,boolean postgres) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        int docStart=cursor.position();

        int groups=0;
        boolean postfix=false;
        if (postgres) {
            SqlSyntax.GroupedOperand operand=cursor.syntax.groupedOperand(argument,docStart);
            groups=operand.depth;
            for (int i=0;i<groups;i++) cursor.expect("(");
            argument=operand.value;
            cursor.requireOperand(argument);
            if (!(argument instanceof CastExpression)) throw cursor.problem("JSON_DOCUMENT_TYPE_REQUIRED");
            CastExpression cast=(CastExpression)argument;
            if (cast.getColDataType()==null || !Token.sameWord("JSONB",cast.getColDataType().getDataType()) ||
                    cast.getColDataType().getArgumentsStringList()!=null && !cast.getColDataType().getArgumentsStringList().isEmpty())
                throw cursor.problem("JSON_DOCUMENT_TYPE_REQUIRED");
            // JSON_VALUE consumes the document directly, so this wrapper belongs to the JSON rule.
            postfix=!cast.isUseCastKeyword();
            if (!postfix) { cursor.expect("CAST"); cursor.expect("("); }
            argument=cast.getLeftExpression();
        }
        Span prefix=new Span(docStart,cursor.position());
        List<String> documents;
        int ordinal=0;
        if (argument instanceof JdbcParameter) {
            ordinal=cursor.bindOrdinal((JdbcParameter)argument);
            BindContract bind=reader.consumeTextBind(ordinal,QueryContract.ArgumentRole.JSON_DOCUMENT);
            documents=bind.textAlternatives("JSON_DOCUMENT_BIND_REQUIRED",docStart);
            for (String document:documents)
                if (document!=null && (document.indexOf('\\')>=0 || !document.matches("[ -~]+")))
                    throw new SqlProblem("JSON_CHARACTER_CONTRACT_REQUIRED",docStart);
        } else documents=Collections.singletonList(literal(argument,reader,true,2048));
        int at=postfix?cursor.position():cursor.previousEnd();
        if (postgres) {
            cursor.expect(postfix?"::":"AS");
            cursor.expect("JSONB");
            if (!postfix) cursor.expect(")");
            for (int i=0;i<groups;i++) cursor.expect(")");
        }
        Span suffix=new Span(at,cursor.previousEnd());
        return new Document(prefix,suffix,documents,ordinal);
    }

    static String literal(Expression expression,ExpressionReader reader,boolean document,int limit) throws SqlProblem {
        SqlCursor cursor=reader.cursor;
        if (document && expression instanceof NullValue) { cursor.expect("NULL"); return null; }
        String code=document?"JSON_DOCUMENT_REQUIRED":"JSON_PATH_CONTRACT_REQUIRED";
        if (!(expression instanceof StringValue)) throw cursor.problem(code);
        Token token=cursor.take();
        if (!document && LiteralQuotes.alternative(token,cursor.syntax.sql,cursor.syntax.dialect))
            throw new SqlProblem(code,token.span.start);
        String value=LiteralQuotes.read(token,cursor.syntax,((StringValue)expression).getValue(),code);
        if (value.length()>limit || value.indexOf('\\')>=0 || !value.matches("[ -~]*"))
            throw new SqlProblem(code,token.span.start);
        if (document) reader.recordLiteral(token,value);
        return value;
    }

    private static void requireResult(DialectProfile profile,JsonPath path,int at) throws SqlProblem {
        Dialect db=profile.dialect;
        SqlPlan.Feature.JSON_SCALAR.require(profile,at);
        if (path.nativePath.indexOf('"')>=0) SqlPlan.Feature.QUOTED_JSON_MEMBER.require(profile,at);
        if (path.state==JsonPath.State.JSON_NULL && (db==Dialect.TIBERO || db==Dialect.MARIADB))
            throw new SqlProblem("JSON_NULL_CONTRACT_REQUIRED",at);
        if (path.state==JsonPath.State.INTEGER && db==Dialect.TIBERO ||
                path.state==JsonPath.State.DECIMAL && db!=Dialect.POSTGRESQL && db!=Dialect.SQLSERVER)
            throw new SqlProblem("JSON_NUMBER_FORMAT_REQUIRED",at);
        if (path.state==JsonPath.State.BOOLEAN && db!=Dialect.POSTGRESQL && db!=Dialect.ORACLE && db!=Dialect.SQLSERVER)
            throw new SqlProblem("JSON_BOOLEAN_FORMAT_REQUIRED",at);
    }

    List<TextEdit> edits(SqlSyntax source,DialectProfile target) throws SqlProblem {
        for (JsonPath path:contracts) requireResult(target,path,pathSpan.start);
        JsonPath contract=contracts.get(0);
        boolean sourcePostgres=source.dialect==Dialect.POSTGRESQL,targetPostgres=target.dialect==Dialect.POSTGRESQL;
        if (dynamicPath() && source.dialect!=target.dialect) {
            if (!memberPath) throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",pathSpan.start);
            SqlPlan.Feature.DYNAMIC_JSON_PATH.require(target,pathSpan.start);
        }
        if (sourcePostgres==targetPostgres) return Collections.emptyList();
        List<TextEdit> edits=new ArrayList<>();
        String before=function.in(source.sql),name=function(target.dialect);
        name=FunctionContracts.builtinCase(before,name);
        edits.add(new TextEdit(function,before,name,Rule.JSON_SCALAR.id));
        String path=targetPostgres?"'"+String.join("', '",contract.fields)+"'":"'"+contract.nativePath+"'";
        if (pathOrdinal==0) edits.add(new TextEdit(pathSpan,pathSpan.in(source.sql),path,Rule.JSON_SCALAR.id));
        else {
            for (int i=0;i<pathPrefixes.size();i++) {
                Span prefix=pathPrefixes.get(i);
                String replacement=targetPostgres?"":i==0?"CONCAT('$.', ":"'.', ";
                String field=contract.fields.get(i);
                if (!JsonPath.member(field)) {
                    String selector=contract.segment(i,prefix.start);
                    if (targetPostgres) replacement="'"+field+"'";
                    else if (selector.startsWith("[")) replacement=(i==0?"CONCAT('$', ":"'', ")+"'"+selector+"'";
                    else replacement+="'"+selector.substring(1)+"'";
                }
                edits.add(new TextEdit(prefix,prefix.in(source.sql),replacement,Rule.JSON_SCALAR.id));
            }
            edits.add(new TextEdit(pathSuffix,pathSuffix.in(source.sql),targetPostgres?"":")",Rule.JSON_SCALAR.id));
        }
        if (targetPostgres || documentPrefix.start!=documentPrefix.end)
            edits.add(new TextEdit(documentPrefix,documentPrefix.in(source.sql),targetPostgres?"CAST(":"",Rule.JSON_SCALAR.id));
        edits.add(new TextEdit(documentSuffix,documentSuffix.in(source.sql),targetPostgres?" AS jsonb)":"",Rule.JSON_SCALAR.id));
        return edits;
    }
}
