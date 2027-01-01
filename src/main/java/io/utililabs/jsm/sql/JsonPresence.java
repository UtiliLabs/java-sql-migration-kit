package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.*;
import net.sf.jsqlparser.expression.*;

/** Object membership, distinct from scalar extraction and from array membership. */
final class JsonPresence implements TypedValue {
    private final JsonScalar.Document document;
    private final List<String> members;
    private final int ordinal;
    private enum Match { SINGLE, ANY, ALL }
    private final Match match;
    // A key's alternatives describe one bind, never extra keys. Keep marker
    // spans outside the owned edits so even adjacent binds cannot be reordered.
    private static final class Key {
        final List<String> values;
        final int ordinal;
        final Span literal,marker,range;
        final boolean nested;
        Key(Expression expr,ExpressionReader reader,SchemaCatalog schema,int documents,boolean pg) throws SqlProblem {
            SqlCursor cursor=reader.cursor;
            int start=cursor.position();
            if (pg?expr instanceof JdbcParameter:expr instanceof Function) {
                JsonScalar.BoundPath path=JsonScalar.boundPath(expr,reader,schema,documents);
                values=path.values;
                ordinal=path.ordinal;
                marker=path.marker;
                literal=path.literal;
            } else {
                String value=JsonScalar.literal(expr,reader,false,68);
                values=Collections.singletonList(pg?value:presenceKey(value,cursor,start));
                ordinal=0;
                marker=null;
                literal=new Span(start,cursor.previousEnd());
            }
            if (values==null || values.isEmpty() || values.get(0)==null)
                throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",start);
            nested=!pg && marker==null && values.get(0).startsWith("$");
            for (String value:values) if (value==null || !nested && !(marker==null?JsonPath.field(value):JsonPath.member(value)))
                throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",start);
            range=new Span(start,cursor.previousEnd());
        }
        boolean same(Key other) { return ordinal==other.ordinal && values.equals(other.values); }
    }
    private final List<Key> keys;
    final List<Span> keyLiterals=new ArrayList<>(),keyParts=new ArrayList<>();
    final Span afterMarker;
    final Span prefix,suffix,lookup;
    final Span keyLiteral;
    final List<Span> protectedParts;
    final Condition.Truth truth;
    private final String operation;

    private JsonPresence(JsonScalar.Document document,List<String> members,JsonScalar.BoundPath binding,Span prefix,Span suffix,Span lookup,List<Span> protectedParts,
                         Condition.Truth truth,Match match,List<Key> keys,String notation) {
        int binds=binding==null?0:1;
        for (Key key:keys) if (key.marker!=null) binds++;
        operation="JSON_MEMBER_EXISTS("+notation+","+(document.ordinal==0?"DOCUMENT_LITERAL":"DOCUMENT_BIND")+
                ","+match+",SELECTORS="+(keys.isEmpty()?1:keys.size())+",BOUND="+binds+")";
        this.match=match;
        this.keys=keys;
        for (int i=0;i<keys.size();i++) {
            Key key=keys.get(i);
            int first=i==0?lookup.start:key.range.start,last=i==keys.size()-1?lookup.end:key.range.end;
            keyLiterals.add(key.literal);
            if (key.marker==null) keyParts.add(new Span(first,last));
            else {
                keyParts.add(new Span(first,key.marker.start));
                keyParts.add(new Span(key.marker.end,last));
                keyLiterals.add(null);
            }
        }
        this.document=document;
        this.members=members;
        this.ordinal=binding==null?0:binding.ordinal;
        this.afterMarker=binding==null?null:new Span(binding.marker.end,lookup.end);
        this.prefix=prefix;
        this.suffix=suffix;
        this.lookup=binding==null?lookup:new Span(lookup.start,binding.marker.start);
        this.keyLiteral=match!=Match.SINGLE?null:binding==null?protectedParts.remove(protectedParts.size()-1):binding.literal;
        this.protectedParts=Collections.unmodifiableList(protectedParts);
        this.truth=truth;
    }

    static boolean supported(Dialect db) {
        return db==Dialect.POSTGRESQL || db==Dialect.MYSQL || db==Dialect.MARIADB || db==Dialect.SQLSERVER;
    }

    static String function(Dialect db) {
        if (db==Dialect.POSTGRESQL) return "?";
        return db==Dialect.SQLSERVER?"JSON_PATH_EXISTS":"JSON_CONTAINS_PATH";
    }

    static JsonPresence read(Expression expression,ExpressionReader reader,SchemaCatalog schema) throws SqlProblem {
        if (!(expression instanceof BinaryExpression)) return null;
        BinaryExpression binary=(BinaryExpression)expression;
        SqlCursor cursor=reader.cursor;
        Dialect db=cursor.syntax.dialect;
        if (!supported(db)) return null;
        boolean pg=db==Dialect.POSTGRESQL;
        boolean server=db==Dialect.SQLSERVER;
        Expression left=binary.getLeftExpression(),right=binary.getRightExpression();
        String operator=binary.getStringExpression();
        if (pg) {
            if (!"?".equals(operator) && !"?|".equals(operator) && !"?&".equals(operator)) return null;
        } else if (!"=".equals(operator) || !(left instanceof Function) ||
                !FunctionContracts.simple((Function)left,function(db))) return null;
        int start=cursor.position();
        require(cursor.syntax.profile,start);
        List<Span> protectedParts=new ArrayList<>();
        JsonScalar.Document doc;
        List<String> members;
        JsonScalar.BoundPath binding=null;
        int keyStart;
        boolean nested=false;
        String notation=function(db);
        Match match=Match.SINGLE;
        List<Key> paths=new ArrayList<>();
        if (pg) {
            doc=JsonScalar.document(left,reader,true);
            String pathOperator=cursor.syntax.prepared?"@??":"@?";
            boolean pathQuestion="?".equals(operator) && cursor.at(pathOperator);
            Token operatorToken=cursor.expect(pathQuestion?pathOperator:cursor.syntax.prepared?"?"+operator:operator);
            // Keep the operator family without the driver escape or the path text.
            notation=pathQuestion?"JSON_PATH_QUESTION":"?".equals(operator)?"KEY":"?&".equals(operator)?"ALL_KEYS":"ANY_KEY";
            if (operatorToken.kind!=(cursor.syntax.prepared?Token.Kind.JDBC_OPERATOR:Token.Kind.SYMBOL))
                throw cursor.problem("BIND_CONTRACT_CHANGED");
            protectedParts.add(operatorToken.span);
            keyStart=cursor.position();
            boolean array=!"?".equals(operator);
            List<? extends Expression> keys=Collections.singletonList(right);
            if (array) {
                if (!(right instanceof ArrayConstructor) || !((ArrayConstructor)right).isArrayKeyword())
                    throw cursor.problem("JSON_PATH_CONTRACT_REQUIRED");
                List<?> items=((ArrayConstructor)right).getExpressions();
                if (items==null || items.isEmpty() || items.size()>64) throw cursor.problem("JSON_PATH_CONTRACT_REQUIRED");
                keys=SqlSyntax.astSnapshot(items,Expression.class,keyStart);
                cursor.expect("ARRAY");
                cursor.expect("[");
            }
            if (keys.size()==1) {
                Expression key=SqlSyntax.astAt(keys,0,Expression.class,keyStart);
                if (pathQuestion) {
                    // Restrict lax JSONPath to explicit selectors. present() checks
                    // every intermediate container in every non-null document.
                    String member=presenceKey(literal(key,reader,protectedParts),cursor,keyStart);
                    nested=member.startsWith("$");
                    members=Collections.singletonList(member);
                } else if (key instanceof JdbcParameter) {
                    binding=JsonScalar.boundPath(key,reader,schema,doc.values.size());
                    members=binding.values;
                } else members=Collections.singletonList(literal(key,reader,protectedParts));
            } else {
                match="?&".equals(operator)?Match.ALL:Match.ANY;
                members=Collections.emptyList();
                for (Object element:keys) {
                    if (!paths.isEmpty()) cursor.expect(",");
                    Expression key=SqlSyntax.astPart(element,Expression.class,cursor.position());
                    paths.add(new Key(key,reader,schema,doc.values.size(),true));
                }
            }
            if (array) cursor.expect("]");
        } else {
            Function call=(Function)left;
            if (!(right instanceof LongValue)) throw cursor.problem("JSON_PATH_CONTRACT_REQUIRED");
            List<Expression> args=FunctionContracts.arguments(call,server?2:3,server?2:66,start,"JSON_PATH_CONTRACT_REQUIRED");
            Span name=reader.functionName(call,start);
            reader.requireTextCallBoundary(name);
            schema.requireBuiltin(call,db,Collections.nCopies(args.size(),SqlType.text()),start);
            doc=JsonScalar.document(args.get(0),reader,false);
            cursor.expect(",");
            if (!server) {
                String mode=literal(args.get(1),reader,protectedParts);
                if ("all".equals(mode)) match=args.size()>3?Match.ALL:Match.SINGLE;
                else if ("one".equals(mode)) match=args.size()>3?Match.ANY:Match.SINGLE;
                else throw cursor.problem("JSON_PATH_CONTRACT_REQUIRED");
                cursor.expect(",");
            }
            keyStart=cursor.position();
            Expression argument=args.get(args.size()-1);
            if (match!=Match.SINGLE) {
                members=Collections.emptyList();
                for (int i=2;i<args.size();i++) {
                    if (i>2) cursor.expect(",");
                    Key key=new Key(args.get(i),reader,schema,doc.values.size(),false);
                    nested|=key.nested;
                    paths.add(key);
                }
            } else if (argument instanceof Function) {
                binding=JsonScalar.boundPath(argument,reader,schema,doc.values.size());
                members=binding.values;
            } else {
                String path=literal(argument,reader,protectedParts);
                String member=presenceKey(path,cursor,keyStart);
                nested=member.startsWith("$");
                members=Collections.singletonList(member);
            }
            cursor.expect(")");
            cursor.expect("=");
            cursor.expect("1");
        }
        if (members==null || (match==Match.SINGLE?members.isEmpty():paths.isEmpty()))
            throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",keyStart);
        for (String key:members) if (key==null || !nested && !(binding==null?JsonPath.field(key):JsonPath.member(key)))
            throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",keyStart);
        EnumSet<Condition.Truth> outcomes=EnumSet.noneOf(Condition.Truth.class);
        int combinations=0;
        for (String value:doc.values) {
            if (value==null) outcomes.add(Condition.Truth.SQL_UNKNOWN);
            else {
                com.google.gson.JsonElement root=JsonPath.container(value,cursor.syntax.maxDepth,start);
                for (String key:members) {
                    if ((combinations++&63)==0) SqlSyntax.checkpoint(keyStart);
                    boolean exists=present(root,key,keyStart);
                    outcomes.add(exists?Condition.Truth.TRUE:Condition.Truth.FALSE);
                }
                if (match!=Match.SINGLE) {
                    boolean all=match==Match.ALL;
                    boolean possible=all,certain=all;
                    for (Key key:paths) {
                        boolean anyHit=false,everyHit=true;
                        for (String candidate:key.values) {
                            if ((combinations++&63)==0) SqlSyntax.checkpoint(key.range.start);
                            boolean hit=present(root,candidate,key.range.start);
                            anyHit|=hit;
                            everyHit&=hit;
                        }
                        possible=all?possible && anyHit:possible || anyHit;
                        certain=all?certain && everyHit:certain || everyHit;
                    }
                    if (possible) outcomes.add(Condition.Truth.TRUE);
                    if (!certain) outcomes.add(Condition.Truth.FALSE);
                }
            }
        }
        if (outcomes.isEmpty() || nested && outcomes.size()==1 && outcomes.contains(Condition.Truth.SQL_UNKNOWN))
            throw cursor.problem("JSON_DOCUMENT_BIND_REQUIRED");
        int operand=cursor.indexAt(doc.prefix.end);
        int keyIndex=cursor.indexAt(keyStart);
        if (keyIndex<1 || operand<1 && start!=doc.prefix.end) throw cursor.problem("JSON_PATH_CONTRACT_REQUIRED");
        int openEnd=start==doc.prefix.end?start:cursor.syntax.active.get(operand-1).span.end;
        int separatorEnd=cursor.syntax.active.get(keyIndex-1).span.end;
        return new JsonPresence(doc,members,binding,new Span(start,openEnd),new Span(doc.suffix.start,separatorEnd),
                new Span(keyStart,cursor.previousEnd()),protectedParts,outcomes.size()==1?outcomes.iterator().next():Condition.Truth.UNRESOLVED,match,paths,notation);
    }

    private static String presenceKey(String path,SqlCursor cursor,int at) throws SqlProblem {
        String key=JsonPath.presenceKey(path,at);
        // Record the original selector before a single quoted field loses
        // its quotes. PostgreSQL ? takes a text key, not a JSONPath.
        if (path.indexOf('"')>=0) {
            cursor.syntax.observe(SqlPlan.Feature.QUOTED_JSON_MEMBER);
            SqlPlan.Feature.QUOTED_JSON_MEMBER.require(cursor.syntax.profile,at);
        }
        return key;
    }

    private static boolean present(com.google.gson.JsonElement root,String key,int at) throws SqlProblem {
        if (key.startsWith("$")) return JsonPath.present(root,key,at);
        if (!root.isJsonObject()) throw new SqlProblem("JSON_PATH_CONTAINER_REQUIRED",at);
        return root.getAsJsonObject().has(key);
    }

    private static String literal(Expression value,ExpressionReader reader,List<Span> slots) throws SqlProblem {
        int at=reader.cursor.position();
        String text=JsonScalar.literal(value,reader,false,68);
        slots.add(new Span(at,reader.cursor.previousEnd()));
        return text;
    }

    private static void require(DialectProfile profile,int at) throws SqlProblem {
        SqlPlan.Feature.JSON_PRESENCE.require(profile,at);
    }

    List<TextEdit> edits(SqlSyntax source,DialectProfile target) throws SqlProblem {
        require(target,prefix.start);
        if (function(source.dialect).equals(function(target.dialect))) return Collections.emptyList();
        boolean pg=target.dialect==Dialect.POSTGRESQL;
        if (match!=Match.SINGLE && target.dialect==Dialect.SQLSERVER)
            throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",lookup.start);
        boolean path=match==Match.SINGLE && afterMarker==null && members.get(0).startsWith("$");
        if (pg && path) SqlPlan.Feature.JSON_PATH_QUESTION.require(target,lookup.start);
        String open=pg?"CAST(":function(target.dialect)+"(";
        String close=pg?" AS jsonb) "+(path?"@":"")+(source.prepared?"??":"?"):
                target.dialect==Dialect.SQLSERVER?",":match==Match.ALL?", 'all',":", 'one',";
        if (pg && match!=Match.SINGLE) close+=match==Match.ALL?"&":"|";
        List<TextEdit> edits=new ArrayList<>();
        replace(edits,source,prefix,open);
        replace(edits,source,suffix,close);
        if (!pg && source.dialect!=Dialect.POSTGRESQL) return edits;
        if (match!=Match.SINGLE) {
            int part=0;
            for (int i=0;i<keys.size();i++) {
                Key key=keys.get(i);
                if (pg && key.nested) throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",key.range.start);
                String first=pg && i==0?"ARRAY[":"";
                String last=i==keys.size()-1?(pg?"]":") = 1"):"";
                if (key.marker!=null) {
                    replace(edits,source,keyParts.get(part++),pg?first:"CONCAT('$.', ");
                    replace(edits,source,keyParts.get(part++),(pg?"":")")+last);
                } else {
                    String next=keyLiteral(pg,key.values.get(0));
                    replace(edits,source,keyParts.get(part++),first+next+last);
                }
            }
        } else if (afterMarker==null) {
            String member=members.get(0);
            if (!path && !JsonPath.field(member)) throw new SqlProblem("JSON_PATH_CONTRACT_REQUIRED",lookup.start);
            replace(edits,source,lookup,(path?"'"+member+"'":keyLiteral(pg,member))+(pg?"":") = 1"));
        } else {
            replace(edits,source,lookup,pg?"":"CONCAT('$.', ");
            replace(edits,source,afterMarker,pg?"":")) = 1");
        }
        return edits;
    }

    private static String keyLiteral(boolean pg,String key) {
        return "'"+(pg?key:"$"+JsonPath.selector(key))+"'";
    }

    private static void replace(List<TextEdit> edits,SqlSyntax source,Span range,String next) {
        String current=range.in(source.sql);
        if (!current.equals(next)) edits.add(new TextEdit(range,current,next,Rule.JSON_PRESENCE.id));
    }

    @Override public SqlType type() { return null; }
    @Override public String domainEvidence() { return "PREDICATE"; }
    @Override public String operationEvidence() { return operation; }
    @Override public boolean sameValue(TypedValue value) {
        if (!(value instanceof JsonPresence)) return false;
        JsonPresence other=(JsonPresence)value;
        if (keys.size()!=other.keys.size()) return false;
        for (int i=0;i<keys.size();i++) if (!keys.get(i).same(other.keys.get(i))) return false;
        return match==other.match && document.ordinal==other.document.ordinal && document.values.equals(other.document.values) &&
                ordinal==other.ordinal && members.equals(other.members) && truth==other.truth;
    }
}
