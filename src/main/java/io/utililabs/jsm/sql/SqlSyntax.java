package io.utililabs.jsm.sql;

import net.sf.jsqlparser.statement.create.table.CreateTable;

import io.utililabs.jsm.source.Span;
import java.sql.JDBCType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import net.sf.jsqlparser.parser.CCJSqlParserTokenManager;
import net.sf.jsqlparser.parser.SimpleCharStream;
import net.sf.jsqlparser.parser.StringProvider;
import java.util.concurrent.*;
import net.sf.jsqlparser.parser.CCJSqlParser;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.parser.ParseException;
import net.sf.jsqlparser.parser.TokenMgrException;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.JdbcParameter;

/** A CST retains every character including trivia. The parser view is never emitted. */
final class SqlSyntax {
    final Dialect dialect;
    final DialectProfile profile;
    // Store only executable edges. Moving an edge across a physical bind is
    // observable even when expression depth and the JDBC type sequence agree.
    private static final class ExecutionEdge {
        final int depth,choices,markers;
        final Token token;
        final boolean containsCode;
        ExecutionEdge(Token token,int depth,int choices,int markers,boolean containsCode) {
            this.token=token;
            this.depth=depth;
            this.choices=choices;
            this.markers=markers;
            this.containsCode=containsCode;
        }
        boolean matches(ExecutionEdge other,String source,String target) {
            return containsCode==other.containsCode && depth==other.depth && choices==other.choices && markers==other.markers &&
                    token.span.in(source).equals(other.token.span.in(target));
        }
    }
    private List<ExecutionEdge> executableScopes=Collections.emptyList();

    void verifyExecutableScopes(SqlSyntax target) throws SqlProblem {
        for (int i=0;i<executableScopes.size();i++) {
            ExecutionEdge edge=executableScopes.get(i);
            if (i>=target.executableScopes.size() || !edge.matches(target.executableScopes.get(i),sql,target.sql))
                throw new SqlProblem("COMMENT_EXECUTION_SCOPE_CHANGED",edge.token.span.start);
        }
        if (executableScopes.size()!=target.executableScopes.size())
            throw new SqlProblem("COMMENT_EXECUTION_SCOPE_CHANGED",sql.length());
    }
    final boolean prepared;
    private final DialectProfile counterpart;

    boolean emptyInputIsNull(Dialect target,boolean binding,int at) throws SqlProblem {
        return emptyInputIsNull(target,binding,at,0);
    }

    private boolean emptyInputIsNull(Dialect target,boolean binding,int at,int slot) throws SqlProblem {
        DialectProfile.EmptyInput input=profile.emptyInput();
        DialectProfile.EmptyInput output=target==dialect?input:DialectProfile.defaultEmptyInput(target);
        if (counterpart!=null && counterpart.dialect==target) output=counterpart.emptyInput();
        boolean unknown=input==DialectProfile.EmptyInput.UNKNOWN || output==DialectProfile.EmptyInput.UNKNOWN;
        if (unknown || input!=output || binding && input==DialectProfile.EmptyInput.SQL_NULL) {
            String code=unknown?"TEXT_EMPTY_STRING_SESSION_REQUIRED":
                    binding?"CHARACTER_EMPTY_NULL_CONFLICT":"TEXT_EMPTY_STRING_DOMAIN_REQUIRED";
            String origin=slot>0?"BIND["+slot+"]":binding?"BIND":"LITERAL";
            throw new SqlProblem(code,at,origin,origin+" EMPTY_INPUT "+dialect.id()+"="+input+
                    " → "+target.id()+"="+output);
        }
        return input==DialectProfile.EmptyInput.SQL_NULL;
    }

    boolean standardNullComparison(Dialect target) {
        if (!profile.standardNullComparison()) return false;
        if (target!=Dialect.SQLSERVER) return true;
        if (counterpart!=null && counterpart.dialect==target) return counterpart.standardNullComparison();
        // The independent target reader resolves expressions against its own dialect.
        return target==dialect;
    }
    final String sql;
    final List<Token> tokens;

    /** First physical token whose end lies beyond the source offset. */
    int activeIndexAt(int offset) throws SqlProblem {
        int from=0,to=active.size()-1;
        while (from<=to) {
            int mid=(from+to)>>>1;
            int at=active.get(mid).span.start;
            if (at==offset) return mid;
            if (at<offset) from=mid+1; else to=mid-1;
        }
        throw new SqlProblem("QUERY_SOURCE_RANGE_REQUIRED",offset);
    }
    int tokenIndexAt(int offset) {
        int low=0,high=tokens.size();
        while (low<high) {
            int mid=(low+high)>>>1;
            if (tokens.get(mid).span.end<=offset) low=mid+1;
            else high=mid;
        }
        return low;
    }
    private final java.util.EnumSet<SqlPlan.Feature> observedFeatures;
    void observe(SqlPlan.Feature feature) { observedFeatures.add(feature); }
    void collectFeatures(java.util.Set<SqlPlan.Feature> output) { output.addAll(observedFeatures); }
    final List<Token> active;
    final Statement ast;
    // Local proof tied to the exact source diagnostic. Never reused for
    // an error raised while checking a different statement or candidate.
    SqlProblem isolatedProjection;
    final int maxDepth;
    // Parser nesting and explicit work stacks may exceed the depth that
    // recursive semantic readers can safely share on a worker thread.
    private int recursiveFrames;
    void enterReader(int at) throws SqlProblem {
        if (recursiveFrames>=256) throw new SqlProblem("PARSE_DEPTH_LIMIT",at);
        if ((recursiveFrames&31)==0) checkpoint(at);
        recursiveFrames++;
    }
    void leaveReader() { recursiveFrames--; }
    final List<BindContract> bindings;
    // Both indexes are in physical driver order, independent of AST traversal.
    private final int[] markerIndices,markerStarts;

    int firstBindingAtOrAfter(int start) {
        int offset=java.util.Arrays.binarySearch(markerStarts,start);
        return offset<0?-offset:offset+1;
    }

    boolean hasBinding(int start,int end) {
        int ordinal=firstBindingAtOrAfter(start);
        return ordinal<=markerStarts.length && markerStarts[ordinal-1]<end;
    }

    int requireBinding(Span range) throws SqlProblem {
        int ordinal=firstBindingAtOrAfter(range.start);
        if (ordinal>markerIndices.length || !active.get(markerIndices[ordinal-1]).span.equals(range))
            throw new SqlProblem("BIND_CONTRACT_CHANGED",range.start,"EXPRESSION","BIND EXPRESSION RANGE");
        return ordinal;
    }

    /** Resolve pre-visit evidence in physical order. Parser coordinates, when present,
     * must identify the very same marker in the length-preserving parser view. */
    BindContract binding(JdbcParameter marker) {
        if (marker==null) return null;
        Integer number=marker.getIndex();
        if (marker.isUseFixedIndex() || number==null || number<1 || number>markerStarts.length) return null;
        if (marker.getASTNode()!=null && marker.getASTNode().jjtGetFirstToken()!=null) {
            int offset=marker.getASTNode().jjtGetFirstToken().absoluteBegin-1;
            if (offset!=markerStarts[number-1]) return null;
        }
        return bindings.get(number-1);
    }

    // Used also for function arguments read directly as units, keys and
    // format literals, before the general expression visitor sees them.
    static void requireLeaf(Expression value,int at) throws SqlProblem {
        if (value instanceof Column) {
            String name=((Column)value).getColumnName();
            if (name==null || name.isEmpty()) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        } else if (value instanceof LongValue) {
            String digits=((LongValue)value).getStringValue();
            if (digits==null || digits.isEmpty()) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        } else if (value instanceof StringValue && ((StringValue)value).getValue()==null)
            throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
    }

    static <T> T astPart(Object value,Class<T> type,int at) throws SqlProblem {
        if (!type.isInstance(value)) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        if (value instanceof Expression) requireLeaf((Expression)value,at);
        return type.cast(value);
    }

    // Read erased parser lists before their typed accessors perform implicit casts.
    static <T> T astAt(List<?> parts,int index,Class<T> type,int at) throws SqlProblem {
        try {
            int count=parts==null?-1:parts.size();
            if (index<0 || index>=count || count>SqlLexer.TOKEN_LIMIT)
                throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
            T result=astPart(parts.get(index),type,at);
            if (parts.size()!=count) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
            return result;
        } catch (IndexOutOfBoundsException | java.util.ConcurrentModificationException |
                 java.util.NoSuchElementException | ClassCastException invalid) {
            throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        }
    }

    // Validate erased parser collections before typed dispatch. Only retain a
    // snapshot when a later pass needs the same nodes in the same order.
    static <T> void astParts(java.util.Collection<?> parts,Class<T> type,Object owner,int at,List<T> snapshot) throws SqlProblem {
        visitParts(parts,owner,at,part->{
            T value=astPart(part,type,at);
            if (snapshot!=null) snapshot.add(value);
        });
    }

    // Preserve the row shape, then validate each cell at its own token.
    static List<?> astCells(List<?> parts,int at) throws SqlProblem {
        List<Object> snapshot=new ArrayList<>();
        visitParts(parts,null,at,snapshot::add);
        return snapshot;
    }

    interface PartVisitor { void accept(Object part) throws SqlProblem; }

    static void visitParts(java.util.Collection<?> parts,Object owner,int at,PartVisitor visitor) throws SqlProblem {
        try {
            int expected=parts==null?-1:parts.size();
            if (expected<0 || expected>SqlLexer.TOKEN_LIMIT) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
            int seen=0;
            java.util.Iterator<?> iterator=parts.iterator();
            if (iterator==null) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
            while (iterator.hasNext()) {
                if ((seen&255)==0) checkpoint(at);
                if (seen>=expected) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
                Object part=iterator.next();
                if (part==parts || owner!=null && part==owner || parts instanceof List<?> &&
                        parts instanceof java.util.RandomAccess && part!=((List<?>)parts).get(seen))
                    throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
                visitor.accept(part);
                seen++;
            }
            if (expected!=seen || expected!=parts.size()) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        } catch (IndexOutOfBoundsException | java.util.ConcurrentModificationException |
                 java.util.NoSuchElementException | ClassCastException invalid) {
            throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        }
    }

    static <T> List<T> astSnapshot(java.util.Collection<?> parts,Class<T> type,int at) throws SqlProblem {
        List<T> result=new ArrayList<>();
        astParts(parts,type,null,at,result);
        return result;
    }

    static String namePart(List<?> parts,int index,int at) throws SqlProblem {
        String part=astAt(parts,index,String.class,at);
        if (part.isEmpty()) throw new SqlProblem("IDENTIFIER_PROFILE_REQUIRED",at);
        return part;
    }

    Expression ungroup(Expression value,int at) throws SqlProblem {
        return value instanceof Parenthesis?groupedOperand(value,at).value:value;
    }

    static final class GroupedOperand {
        final Expression value;
        final int depth;
        GroupedOperand(Expression value,int depth) { this.value=value; this.depth=depth; }
    }

    GroupedOperand groupedOperand(Expression value,int at) throws SqlProblem {
        int depth=0;
        for (;value instanceof Parenthesis;depth++) {
            if (depth>=maxDepth) throw new SqlProblem("PARSE_DEPTH_LIMIT",at);
            if ((depth&31)==0) checkpoint(at);
            Expression inner=((Parenthesis)value).getExpression();
            if (inner==null || inner==value) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
            value=inner;
        }
        if (value==null) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        requireLeaf(value,at);
        return new GroupedOperand(value,depth);
    }

    // Inspect the parser spelling before invoking any numeric conversion.
    static java.math.BigInteger unsignedLiteral(LongValue value) {
        String digits=value==null?null:value.getStringValue();
        if (digits==null || digits.isEmpty() || digits.length()>20) return null;
        for (int i=0;i<digits.length();i++) if (digits.charAt(i)<'0' || digits.charAt(i)>'9') return null;
        return new java.math.BigInteger(digits);
    }

    int expressionOffset(Expression expression,int fallback) {
        if (expression==null || expression.getASTNode()==null) return fallback;
        net.sf.jsqlparser.parser.Token token=expression.getASTNode().jjtGetFirstToken();
        if (token==null || token.absoluteBegin<=0 || token.image==null || token.image.isEmpty()) return fallback;
        int start=token.absoluteBegin-1;
        return sql.startsWith(token.image,start)?start:fallback;
    }

    // Missing AST elements have no parser coordinates. Only on a malformed
    // edge, recover the slot from the original, trivia-free token partition.
    int listItemOffset(int start,String keyword,int slot) throws SqlProblem {
        int level=0;
        boolean opening=false,inside=false;
        for (int i=0;i<active.size();i++) {
            Token token=active.get(i);
            if ((i&1023)==0) checkpoint(token.span.start);
            if (token.span.start<start) continue;
            if (inside && level==1 && slot==0) return token.span.start;
            if (opening) {
                if (!is(token,"(")) return start;
                inside=true;
                opening=false;
            } else if (!inside && level==0 && token.kind==Token.Kind.WORD && is(token,keyword)) {
                opening=true;
                continue;
            }
            if (is(token,"(") || is(token,"[")) level++;
            else if (is(token,")") || is(token,"]")) {
                if (--level<0 || inside && level==0) break;
            } else if (is(token,",")) {
                if (inside && level==1) slot--;
                if (level==0) break;
            } else if (is(token,";")) break;
        }
        return start;
    }

    int markerOffset(JdbcParameter marker,int fallback) {
        return binding(marker)==null?fallback:markerStarts[marker.getIndex()-1];
    }

    int bindOrdinal(int activeIndex,JdbcParameter marker) throws SqlProblem {
        Integer hint=marker==null?null:marker.getIndex();
        int number=hint!=null && hint>0 && hint<=markerIndices.length && markerIndices[hint-1]==activeIndex?
                hint:bindOrdinal(activeIndex);
        if (marker==null) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",active.get(activeIndex).span.start);
        if (!Integer.valueOf(number).equals(marker.getIndex()) || marker.isUseFixedIndex() ||
                binding(marker)!=bindings.get(number-1))
            throw new SqlProblem("BIND_CONTRACT_CHANGED",active.get(activeIndex).span.start);
        return number;
    }

    // Physical order is fixed before an AST visitor enters a derived table or a subquery.
    int bindOrdinal(int activeIndex) throws SqlProblem {
        int index=Arrays.binarySearch(markerIndices,activeIndex);
        if (index<0)
            throw new SqlProblem("BIND_TYPE_AND_NULLABILITY_REQUIRED",
                    activeIndex<0 || activeIndex>=active.size()?sql.length():active.get(activeIndex).span.start);
        return index+1;
    }

    // The ordinary path reuses this syntax object. Independently built views
    // must agree on the source text, contextual lexer roles and bind positions.
    int targetValuesRowLimit(Dialect target) {
        return counterpart!=null && counterpart.dialect==target?
                DialectGrammar.valuesRowLimit(counterpart):DialectGrammar.valuesRowLimit(target);
    }

    boolean matchesCounterpart(DialectProfile target) {
        return counterpart==null || counterpart.sameParsingContext(target);
    }

    boolean sameInput(SqlSyntax other) {
        if (this==other) return true;
        if (other==null || !profile.sameParsingContext(other.profile) || !sql.equals(other.sql) ||
                prepared!=other.prepared || scriptSemicolon!=other.scriptSemicolon || inferredBindings!=other.inferredBindings ||
                (counterpart==null?other.counterpart!=null:!counterpart.sameParsingContext(other.counterpart)) ||
                !bindings.equals(other.bindings) || !Arrays.equals(markerIndices,other.markerIndices) ||
                tokens.size()!=other.tokens.size() || active.size()!=other.active.size()) return false;
        return sameTokens(tokens,other.tokens) && sameTokens(active,other.active);
    }

    private static boolean sameTokens(List<Token> left,List<Token> right) {
        for (int i=0;i<left.size();i++) {
            Token a=left.get(i),b=right.get(i);
            if (a.kind!=b.kind || !a.span.equals(b.span)) return false;
        }
        return true;
    }

    int bindOffset(int ordinal) {
        return ordinal>=1 && ordinal<=markerStarts.length?markerStarts[ordinal-1]:sql.length();
    }

    void verifyBindings(SqlSyntax target) throws SqlProblem {
        if (prepared!=target.prepared || inferredBindings!=target.inferredBindings)
            throw new SqlProblem("BIND_CONTRACT_CHANGED",0,"MODE","BIND MODE");
        int count=Math.min(markerIndices.length,target.markerIndices.length);
        for (int i=0;i<count;i++) {
            if ((i&1023)==0) checkpoint(markerStarts[i]);
            Token marker=active.get(markerIndices[i]),candidate=target.active.get(target.markerIndices[i]);
            int length=marker.span.end-marker.span.start;
            BindContract left=bindings.get(i),right=target.bindings.get(i);
            if (left==null || right==null)
                throw new SqlProblem("BIND_CONTRACT_CHANGED",markerStarts[i],"MISSING","BIND["+(i+1)+"] MISSING");
            BindContract.Difference reason=left.difference(right);
            if (reason!=BindContract.Difference.NONE)
                throw new SqlProblem("BIND_CONTRACT_CHANGED",markerStarts[i],reason.name(),
                        "BIND["+(i+1)+"] "+reason+" "+left.jdbc+" "+left.nullability+" → "+right.jdbc+" "+right.nullability);
            if (marker.kind!=candidate.kind || length!=candidate.span.end-candidate.span.start ||
                    !sql.regionMatches(markerStarts[i],target.sql,target.markerStarts[i],length))
                throw new SqlProblem("BIND_CONTRACT_CHANGED",markerStarts[i],"EXPRESSION","BIND["+(i+1)+"] EXPRESSION");
        }
        if (markerIndices.length!=target.markerIndices.length)
            throw new SqlProblem("BIND_CONTRACT_CHANGED",count<markerStarts.length?markerStarts[count]:sql.length(),
                    "COUNT","BIND COUNT "+markerIndices.length+" → "+target.markerIndices.length+
                            " BIND["+(count+1)+"] "+(count<markerStarts.length?"MISSING":"EXTRA"));
    }
    final boolean inferredBindings;
    private final boolean scriptSemicolon;

    SqlSyntax(String sql, DialectProfile profile) throws SqlProblem {
        this(sql,profile,io.utililabs.jsm.api.Limits.builder().build());
    }
    SqlSyntax(String sql, DialectProfile profile, io.utililabs.jsm.api.Limits limits) throws SqlProblem {
        this(sql,profile,limits,Collections.emptyList());
    }
    SqlSyntax(String sql,DialectProfile profile,io.utililabs.jsm.api.Limits limits,List<java.sql.JDBCType> bindings) throws SqlProblem {
        this(sql,profile,limits,bindings,false);
    }
    SqlSyntax(String sql,DialectProfile profile,io.utililabs.jsm.api.Limits limits,List<java.sql.JDBCType> bindings,
              boolean inferredBindings) throws SqlProblem {
        this(sql,profile,limits,bindings,inferredBindings,false);
    }
    SqlSyntax(String sql,DialectProfile profile,io.utililabs.jsm.api.Limits limits,List<java.sql.JDBCType> bindings,
              boolean inferredBindings,boolean scriptSemicolon) throws SqlProblem {
        this(sql,profile,limits,bindings,inferredBindings,scriptSemicolon,null);
    }
    SqlSyntax(String sql,DialectProfile profile,io.utililabs.jsm.api.Limits limits,List<JDBCType> bindings,
              boolean inferredBindings,boolean scriptSemicolon,ParameterStyle parameters) throws SqlProblem {
        this(sql,profile,limits,bindings,inferredBindings,scriptSemicolon,parameters,null);
    }
    SqlSyntax(String sql,DialectProfile profile,io.utililabs.jsm.api.Limits limits,List<JDBCType> bindings,
              boolean inferredBindings,boolean scriptSemicolon,ParameterStyle parameters,DialectProfile counterpart) throws SqlProblem {
        this(sql,profile,limits,BindContract.statementSlots(sql,bindings,true),inferredBindings,scriptSemicolon,null,
                parameters,counterpart,java.util.EnumSet.noneOf(SqlPlan.Feature.class));
    }
    SqlSyntax(String sql,DialectProfile profile,io.utililabs.jsm.api.Limits limits,List<JDBCType> bindings,
              boolean inferredBindings,boolean scriptSemicolon,ParameterStyle parameters,DialectProfile counterpart,
              boolean prepared) throws SqlProblem {
        this(sql,profile,limits,BindContract.statementSlots(sql,bindings,true),inferredBindings,scriptSemicolon,prepared,parameters,counterpart);
    }
    SqlSyntax(String sql,DialectProfile profile,io.utililabs.jsm.api.Limits limits,List<BindContract> bindings,
              boolean inferredBindings,boolean scriptSemicolon,boolean prepared,ParameterStyle parameters,DialectProfile counterpart)
            throws SqlProblem {
        this(sql,profile,limits,bindings,inferredBindings,scriptSemicolon,prepared,parameters,counterpart,
                java.util.EnumSet.noneOf(SqlPlan.Feature.class));
    }
    SqlSyntax(String sql,DialectProfile profile,io.utililabs.jsm.api.Limits limits,List<BindContract> bindings,
              boolean inferredBindings,boolean scriptSemicolon,Boolean preparedMode,ParameterStyle parameters,DialectProfile counterpart,
              java.util.EnumSet<SqlPlan.Feature> observations) throws SqlProblem {
        observedFeatures=observations;
        if (sql==null || profile==null || limits==null) throw new SqlProblem("SQL_INPUT_REQUIRED",0);
        checkedViewLength(sql.length(),0);
        bindings=BindContract.statementSlots(sql,bindings,false);
        if (bindings==null) throw new SqlProblem("BIND_TYPE_AND_NULLABILITY_REQUIRED",0);
        boolean prepared=preparedMode==null?!bindings.isEmpty():preparedMode;
        this.scriptSemicolon=scriptSemicolon;
        this.counterpart=counterpart;
        this.profile = profile;
        this.prepared=prepared;
        this.dialect = profile.dialect;
        this.sql = sql;
        this.maxDepth = limits.maxParseDepth;
        List<Token> scanned=new SqlLexer(sql,profile,SqlLexer.Templates.NONE,parameters,prepared).read();
        tokens=CommentRules.classifyHints(sql,counterpart==null?scanned:executionTokens(scanned,counterpart,parameters),profile);
        char[] view = sql.toCharArray();
        List<Token> code = new ArrayList<>();
        List<JDBCType> named=parameters==null?Collections.emptyList():new ArrayList<>();
        boolean nativeBind=false,unmappedBind=false;
        int namedAt=-1;
        int depth=0,peakDepth=0,choices=0,prefixes=0,markers=0;
        // Only PostgreSQL has executable array delimiters here. Track their
        // nesting with parentheses rather than accepting crossed pairs.
        boolean[] arrayAt=null;
        int covered=0,bodyStart=-1;
        for (int tokenIndex=0;tokenIndex<tokens.size();tokenIndex++) {
            Token token=tokens.get(tokenIndex);
            Span range=token.span;
            if (range.start!=covered || range.end<=covered || range.end>sql.length())
                throw new IllegalStateException("SQL_TOKEN_PARTITION");
            // Container decoding and the String API can supply isolated UTF-16
            // halves even when the file decoder has rejected malformed bytes.
            for (int i=covered;i<range.end;i++) {
                if ((i&16383)==0) checkpoint(i);
                char c=sql.charAt(i);
                if (Character.isSurrogate(c)) {
                    if (!Character.isHighSurrogate(c) || i+1==range.end || !Character.isLowSurrogate(sql.charAt(i+1)))
                        throw new SqlProblem("SQL_UNICODE_BOUNDARY_INVALID",i);
                    i++;
                }
            }
            covered=range.end;
            char leader=sql.charAt(token.span.start);
            if (token.kind==Token.Kind.STRING && (leader=='U' || leader=='u')) {
                if (!LiteralQuotes.literalBackslash(profile))
                    throw new SqlProblem("ESCAPE_SESSION_REQUIRED",range.start);
                int next=tokenIndex+1;
                while (next<tokens.size() && tokens.get(next).trivia()) next++;
                if (next<tokens.size() && tokens.get(next).kind==Token.Kind.WORD &&
                        tokens.get(next).span.end-tokens.get(next).span.start==7 &&
                        sql.regionMatches(true,tokens.get(next).span.start,"UESCAPE",0,7))
                    throw new SqlProblem("UNICODE_ESCAPE_CLAUSE_REQUIRED",tokens.get(next).span.start);
            }
            switch (token.kind) {
                case IDENTIFIER:
                    if (leader=='[') observations.add(SqlPlan.Feature.BRACKET_IDENTIFIER);
                    if (leader==96) observations.add(SqlPlan.Feature.BACKTICK_IDENTIFIER);
                    break;
                case STRING:
                    if (leader=='$') observations.add(SqlPlan.Feature.DOLLAR_STRING);
                    if (leader=='q' || leader=='Q') observations.add(SqlPlan.Feature.Q_STRING);
                    break;
                case COMMENT:
                    if (leader=='#') observations.add(SqlPlan.Feature.HASH_COMMENT);
                    break;
                case HINT: observations.add(SqlPlan.Feature.HINT); break;
                default: break;
            }
            if (token.kind==Token.Kind.EXECUTABLE_BOUNDARY) {
                observedFeatures.add(SqlPlan.Feature.ACTIVE_COMMENT);
                if (executableScopes.isEmpty()) executableScopes=new ArrayList<>();
                // A balanced expression can move entirely outside the guard
                // without changing the depth or physical marker count.
                boolean opening=leader=='/';
                if (opening!=(bodyStart<0)) throw new SqlProblem("EXECUTABLE_COMMENT_BOUNDARY_REQUIRED",range.start);
                executableScopes.add(new ExecutionEdge(token,depth,choices,markers,!opening && code.size()>bodyStart));
                bodyStart=opening?code.size():-1;
            }
            // Expose a binary question expression to the parser. Only
            // JsonPresence can consume the original path operator span.
            if ((token.kind==Token.Kind.SYMBOL || token.kind==Token.Kind.JDBC_OPERATOR) &&
                    token.span.end-token.span.start>=2 && sql.startsWith("@?",token.span.start)) {
                observedFeatures.add(SqlPlan.Feature.JSON_PATH_QUESTION);
                SqlPlan.Feature.JSON_PATH_QUESTION.require(profile,token.span.start);
                view[token.span.start]=' ';
            }
            switch (token.kind) {
                case EXECUTABLE_COMMENT:
                    DialectProfile.Execution state=profile.comment(token.span.in(sql));
                    if (counterpart==null) observeGuard(token,state);
                    if (state!=DialectProfile.Execution.INACTIVE)
                        throw new SqlProblem(state==DialectProfile.Execution.ACTIVE ? "EXECUTABLE_COMMENT_BODY_REQUIRED"
                                : "EXECUTABLE_COMMENT_PROFILE_REQUIRED", token.span.start);
                    // Inactive for this exact server family and version range.
                case EXECUTABLE_BOUNDARY:
                case COMMENT:
                    if (token.kind==Token.Kind.COMMENT) observedFeatures.add(SqlPlan.Feature.COMMENT);
                    // Parser input uses the same UTF-16 positions, even for nested or # comments.
                    for (int i = token.span.start; i < token.span.end; i++) {
                        if (view[i] != '\r' && view[i] != '\n') view[i] = ' ';
                    }
                    break;
                case HINT:
                    throw CommentRules.hintProblem(sql,token.span.start);
                case SPACE:
                    break;
                case CUSTOM_SUBSTITUTION:
                    throw new SqlProblem("CUSTOM_PARAMETER_SUBSTITUTION_REQUIRED",token.span.start);
                case CUSTOM_ESCAPED:
                    throw new SqlProblem("CUSTOM_PARAMETER_ESCAPED_LITERAL_REQUIRED",token.span.start);
                case JDBC_OPERATOR:
                    observedFeatures.add(SqlPlan.Feature.JDBC_OPERATOR);
                    // Collapse only the parser view. Keep the two original driver escape bytes protected.
                    view[sql.charAt(token.span.start)=='@'?token.span.end-1:token.span.start]=' ';
                    prefixes=0;
                    code.add(token);
                    break;
                case CUSTOM_BIND:
                    observedFeatures.add(SqlPlan.Feature.CUSTOM_BIND);
                    markers++;
                    prefixes=0;
                    named.add(parameters.type(token,sql));
                    if (namedAt<0) namedAt=token.span.start;
                    view[token.span.start]='?';
                    blank(view,token.span.start+1,token.span.end);
                    code.add(token);
                    break;
                case QUESTION: case BIND:
                    // The lexer preserves '?' until the expression boundary is known.
                    // Prepared SQL requires a driver escape, never infer one from its context.
                    if (token.kind==Token.Kind.QUESTION && !prepared && dialect.has(Dialect.Feature.JSON_QUESTION_OPERATOR)
                            && jsonOperatorPosition(code,tokenIndex)) {
                        code.add(new Token(Token.Kind.SYMBOL,token.span.start,token.span.end));
                        prefixes=0;
                        break;
                    }
                    markers++;
                    nativeBind=true;
                    if (token.kind==Token.Kind.BIND) unmappedBind=true;
                    // Both parameter kinds remain significant parser tokens.
                default:
                    if (token.kind==Token.Kind.WORD) IdentifierRules.requireStableWord(sql,token.span.start,token.span.end);
                    if (token.kind==Token.Kind.IDENTIFIER && (view[token.span.start]=='U' || view[token.span.start]=='u'))
                        throw new SqlProblem("UNICODE_IDENTIFIER_CONTRACT_REQUIRED",token.span.start);
                    if (token.kind==Token.Kind.IDENTIFIER && view[token.span.start]=='"' &&
                            profile.doubleQuote==DialectProfile.DoubleQuote.UNKNOWN)
                        throw new SqlProblem("IDENTIFIER_PROFILE_REQUIRED",token.span.start);
                    if (LiteralQuotes.alternative(token,sql,dialect)) {
                        blank(view,token.span.start,token.span.end);
                        String placeholder=token.span.end-token.span.start==2?"''":"'0'";
                        placeholder.getChars(0,placeholder.length(),view,token.span.start);
                    }
                    code.add(token);
                    if (token.kind==Token.Kind.SYMBOL) {
                        if (dialect==Dialect.POSTGRESQL) {
                            // JSqlParser uses ^ for BitwiseXor. Adapt only a standalone
                            // operator in its parser view. JSON #> and #>> stay untouched.
                            if (is(token,"#") && !sql.startsWith("#>",token.span.start) &&
                                    !sql.startsWith("#-",token.span.start) && !sql.startsWith("#+",token.span.start))
                                view[token.span.start]='^';
                        }
                        boolean arrayOpen=dialect==Dialect.POSTGRESQL && is(token,"[");
                        if (arrayOpen || is(token,"(")) {
                            if (depth>=maxDepth) throw new SqlProblem("PARSE_DEPTH_LIMIT",token.span.start);
                            if (arrayOpen && arrayAt==null) arrayAt=new boolean[Math.min(maxDepth,tokens.size())];
                            if (arrayAt!=null) arrayAt[depth]=arrayOpen;
                            peakDepth=Math.max(peakDepth,++depth);
                        } else {
                            boolean arrayClose=dialect==Dialect.POSTGRESQL && is(token,"]");
                            if (arrayClose || is(token,")")) {
                                if (depth==0 || arrayClose!=(arrayAt!=null && arrayAt[depth-1]))
                                    throw new SqlProblem("UNBALANCED_PAREN",token.span.start);
                                depth--;
                            }
                        }
                        prefixes=is(token,"+") || is(token,"-") || is(token,"~")?prefixes+1:0;
                    } else if (token.kind==Token.Kind.WORD) {
                        if (is(token,"CASE")) choices++;
                        if (choices>0 && is(token,"END")) choices--;
                        prefixes=is(token,"NOT")?prefixes+1:0;
                    } else prefixes=0;
                    if (depth+choices>maxDepth || prefixes>maxDepth)
                        throw new SqlProblem("PARSE_DEPTH_LIMIT",token.span.start);
            }
        }
        if (bodyStart>=0) throw new SqlProblem("EXECUTABLE_COMMENT_BOUNDARY_REQUIRED",covered);
        if (covered!=sql.length()) throw new IllegalStateException("SQL_TOKEN_PARTITION");
        boolean explicitOrder=!named.isEmpty() && (nativeBind || !bindings.isEmpty());
        if (explicitOrder && (!prepared || inferredBindings || bindings.isEmpty() || unmappedBind))
            throw new SqlProblem("CUSTOM_PARAMETER_MIXED_BINDING_REQUIRED",namedAt);
        this.bindings=!named.isEmpty() && !explicitOrder?BindContract.types(named):bindings;
        if (this.bindings==null) throw new SqlProblem("BIND_TYPE_AND_NULLABILITY_REQUIRED",0);
        markerIndices=new int[this.bindings.size()];
        int scanLength=this.bindings.isEmpty() && !(prepared && nativeBind)?0:code.size();
        markerStarts=new int[this.bindings.size()];
        int ordinal=0,custom=0;
        java.util.Map<String,Integer> repeated=explicitOrder?new java.util.HashMap<>():Collections.emptyMap();
        for (int i=0;i<scanLength;i++) {
            if ((i & 1023)==0) checkpoint(code.get(i).span.start);
            Token.Kind kind=code.get(i).kind;
            if (kind==Token.Kind.QUESTION || kind==Token.Kind.CUSTOM_BIND) {
                if (ordinal<markerStarts.length) {
                    int offset=code.get(i).span.start;
                    BindContract input=this.bindings.get(ordinal);
                    if (input==null || input.jdbc==null)
                        throw new SqlProblem("BIND_TYPE_AND_NULLABILITY_REQUIRED",offset,"MISSING",
                                "BIND["+(ordinal+1)+"] MISSING");
                    if (input.mayBeEmpty) emptyInputIsNull(counterpart==null?dialect:counterpart.dialect,true,offset,ordinal+1);
                    if (explicitOrder && kind==Token.Kind.CUSTOM_BIND) {
                        JDBCType declared=named.get(custom++);
                        if (input.jdbc!=declared)
                            throw new SqlProblem("CUSTOM_PARAMETER_TYPE_CONFLICT",offset,"JDBC_TYPE",
                                    "BIND["+(ordinal+1)+"] "+declared+" → "+input.jdbc);
                        Integer first=repeated.putIfAbsent(code.get(i).span.in(sql),ordinal);
                        if (first!=null) {
                            BindContract.Difference reason=this.bindings.get(first).difference(input);
                            if (reason!=BindContract.Difference.NONE)
                                throw new SqlProblem("CUSTOM_PARAMETER_REPEAT_CONFLICT",offset,reason.name(),
                                        "BIND["+(first+1)+"] → BIND["+(ordinal+1)+"] "+reason);
                        }
                    }
                    markerStarts[ordinal]=offset;
                } else throw new SqlProblem(explicitOrder?"BIND_COUNT_CONFLICT":"BIND_TYPE_AND_NULLABILITY_REQUIRED",
                        code.get(i).span.start,"MISSING","BIND["+(ordinal+1)+"] MISSING");
                markerIndices[ordinal++]=i;
            }
        }
        if (ordinal<this.bindings.size())
            throw new SqlProblem("BIND_COUNT_CONFLICT",sql.length(),"EXTRA","BIND["+(ordinal+1)+"] EXTRA");
        // Explicit slots already passed the name, setter and repeat checks.
        // Only a style without caller evidence infers types from declarations.
        this.inferredBindings=inferredBindings || !named.isEmpty() && !explicitOrder;
        if (depth!=0) throw new SqlProblem("UNBALANCED_PAREN", sql.length());
        active = Collections.unmodifiableList(code);
        if (code.isEmpty()) {
            ast = null;
            return;
        }
        checkEnvironment(code);
        // The parser utility counts parentheses in quoted data. Use the lexer depth
        // from the same pass that validates the executable token stream.
        boolean complex=peakDepth<=CCJSqlParserUtil.ALLOWED_NESTING_DEPTH &&
                (needsComplexCall(code) || hasTruthTest(code));
        if (dialect.has(Dialect.Feature.NULL_SAFE_EQUAL)) maskNullSafeOperator(code,view);
        mixedGroupingView(code,view);
        sequenceParserView(code,view);
        dropParserView(code,view);
        indexFilterParserView(code,view);
        setQuantifierParserView(code,view);
        if (dialect==Dialect.SQLSERVER) outputParserView(code,view);
        binaryDefaultsParserView(code,view);
        insertDefaultsParserView(code,view);
        if (dialect==Dialect.POSTGRESQL) collationParserView(code,view);
        Map<Integer,String> names=bracketNames(code,view);
        ast=parse(addColumnParserView(code,view,names),names,complex,limits.statementTimeoutSeconds,code.get(0).span.start);
        if (ast == null) throw new SqlProblem("SQL_PARSE_INCOMPLETE", code.get(0).span.start);
        if (ast instanceof CreateTable) SchemaCatalog.requireTableParts((CreateTable)ast,code.get(0).span.start);
    }

    // A scope belongs to the calling analysis thread. Only the execution thread is
    // reused. Each attempt gets a fresh parser, input stream, options and deadline.
    private static final ThreadLocal<ParserWorker> WORKER=new ThreadLocal<>();

    static boolean cancellationRequested() {
        if (Thread.currentThread().isInterrupted()) return true;
        ParserWorker worker=WORKER.get();
        return worker!=null && worker.signalled();
    }

    static void checkpoint(int at,java.util.function.BooleanSupplier signal) throws SqlProblem {
        checkpoint(at);
        ParserWorker worker=WORKER.get();
        if (signal!=null && (worker==null || !worker.contains(signal)) && signal.getAsBoolean())
            throw new SqlProblem("CANCELLED",at);
    }

    static void checkpoint(int at) throws SqlProblem {
        if (cancellationRequested()) throw new SqlProblem("CANCELLED",at);
        ParserWorker worker=WORKER.get();
        if (worker!=null && worker.deadline!=null && worker.deadline.expires-System.nanoTime()<=0)
            throw new SqlProblem("SQL_PARSE_TIME_LIMIT",at);
    }

    // One statement owns both parser attempts, source and target, and any
    // nested semantic checks. Restore the outer budget for the next sibling.
    static final class Deadline implements AutoCloseable {
        final long expires;
        private final ParserWorker owner;
        private final Deadline outer;

        private final boolean ownsWorker;

        Deadline(io.utililabs.jsm.api.Limits limits) {
            this(TimeUnit.SECONDS.toNanos(limits.statementTimeoutSeconds));
        }

        Deadline(long nanos) {
            ParserWorker existing=WORKER.get();
            ownsWorker=existing==null;
            owner=ownsWorker?new ParserWorker(null):existing;
            if (ownsWorker) WORKER.set(owner);
            outer=owner.deadline;
            long now=System.nanoTime();
            expires=outer==null || outer.expires-now>nanos?now+nanos:outer.expires;
            owner.deadline=this;
        }

        @Override public void close() {
            owner.deadline=outer;
            if (ownsWorker) {
                WORKER.remove();
                owner.shutdown();
            }
        }
    }

    static <T> T scoped(java.util.function.Supplier<T> work) {
        return scoped(work,null);
    }

    static <T> T scoped(java.util.function.Supplier<T> work,java.util.function.BooleanSupplier cancelled) {
        ParserWorker previous=WORKER.get();
        if (previous!=null) {
            if (cancelled==null || previous.contains(cancelled)) return work.get();
            previous.signals.add(cancelled);
            try { return work.get(); }
            finally { previous.signals.remove(previous.signals.size()-1); }
        }
        ParserWorker local=new ParserWorker(cancelled);
        WORKER.set(local);
        try {
            return work.get();
        } finally {
            WORKER.remove();
            local.shutdown();
        }
    }

    private static final class ParserWorker {
        private ExecutorService executor;
        // Future.cancel() is not proof that the parser thread has exited.
        // One retiring parser may overlap a replacement within this worker.
        private final List<ExecutorService> retiring=new ArrayList<>(2);
        private Deadline deadline;
        // Keep each token once by identity. Nested scopes cannot shadow an
        // outer job or build a recursively evaluated chain of suppliers.
        private final List<java.util.function.BooleanSupplier> signals=new ArrayList<>(2);

        ParserWorker(java.util.function.BooleanSupplier cancelled) {
            if (cancelled!=null) signals.add(cancelled);
        }
        boolean contains(java.util.function.BooleanSupplier signal) {
            for (int i=signals.size()-1;i>=0;i--) if (signals.get(i)==signal) return true;
            return false;
        }
        private boolean polling;
        boolean signalled() {
            if (signals.isEmpty()) return false;
            if (polling) throw new IllegalStateException("CANCELLATION_SIGNAL_REENTRY");
            polling=true;
            try {
                for (int i=0;i<signals.size();i++) if (signals.get(i).getAsBoolean()) return true;
                return false;
            } finally { polling=false; }
        }

        Statement await(Future<Statement> pending,long deadline,int at)
                throws ExecutionException,InterruptedException,TimeoutException,SqlProblem {
            long interval=TimeUnit.MILLISECONDS.toNanos(100);
            while (true) {
                long left=deadline-System.nanoTime();
                if (left<=0) throw new TimeoutException();
                if (signals.isEmpty() || left<=interval) return pending.get(left,TimeUnit.NANOSECONDS);
                try { return pending.get(interval,TimeUnit.NANOSECONDS); }
                catch (TimeoutException tick) {
                    if (signalled()) throw new SqlProblem("CANCELLED",at);
                }
            }
        }

        Future<Statement> submit(CCJSqlParser parser,int at) throws SqlProblem {
            if (executor==null) {
                retiring.removeIf(ExecutorService::isTerminated);
                if (retiring.size()>=2) throw new SqlProblem("SQL_PARSER_WORKER_LIMIT",at);
            }
            if (executor==null) executor=Executors.newSingleThreadExecutor(task->{
                Thread thread=new Thread(task,"jsm-sql-parser");
                thread.setDaemon(true);
                return thread;
            });
            return executor.submit(parser::Statement);
        }

        void retire() {
            if (executor==null) return;
            executor.shutdownNow();
            if (!executor.isTerminated()) retiring.add(executor);
            executor=null;
        }

        void shutdown() {
            // Completed tasks have no more parser work. Only wait for tasks
            // that were still running when the caller abandoned their Future.
            if (executor!=null) {
                executor.shutdownNow();
                executor=null;
            }
            if (retiring.isEmpty() || Thread.currentThread().isInterrupted()) return;
            long end=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(100);
            for (ExecutorService prior:retiring) {
                long left=end-System.nanoTime();
                if (left<=0) break;
                try { prior.awaitTermination(left,TimeUnit.NANOSECONDS); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    /** Both parser modes share one deadline. Only a grammar rejection can trigger the second pass. */
    // JSqlParser 4.9 ends [A]]B] at the first close. Hide interior closes
    // only in its scanner, restoring each image before the AST sees it.
    private Map<Integer,String> bracketNames(List<Token> code,char[] view) {
        if (dialect!=Dialect.SQLSERVER || !sql.contains("]]")) return Collections.emptyMap();
        Map<Integer,String> names=new HashMap<>();
        for (Token token:code) {
            Span span=token.span;
            if (token.kind!=Token.Kind.IDENTIFIER || view[span.start]!='[' || view[span.end-1]!=']') continue;
            for (int i=span.start+1;i<span.end-1;i++) {
                if (view[i]!=']') continue;
                names.put(span.start,span.in(sql));
                for (;i<span.end-1;i++) if (view[i]==']') view[i]='_';
            }
        }
        return names;
    }

    private static final class ParserTimeout extends CancellationException {
        private static final long serialVersionUID=1L;
    }

    // A single quoted literal or comment may span many scanner buffers. Check
    // the caller's absolute deadline on the parser thread, not its ThreadLocal.
    static final class ParserInput extends StringProvider implements java.io.Closeable {
        private final long deadline;
        ParserInput(String input,long deadline) {
            super(input);
            this.deadline=deadline;
        }
        @Override public int read(char[] buffer,int offset,int length) throws java.io.IOException {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            if (deadline-System.nanoTime()<=0) throw new ParserTimeout();
            return super.read(buffer,offset,Math.min(length,4096));
        }
    }

    private static CCJSqlParser parser(String input,Map<Integer,String> names,long deadline) {
        return new CCJSqlParser(new CCJSqlParserTokenManager(new SimpleCharStream(new ParserInput(input,deadline))) {
            private int remainingTokens;
            @Override public net.sf.jsqlparser.parser.Token getNextToken() {
                // A timed-out task may still be scanning even after its Future is cancelled.
                if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                if (remainingTokens--==0) {
                    if (deadline-System.nanoTime()<=0) throw new ParserTimeout();
                    remainingTokens=255;
                }
                net.sf.jsqlparser.parser.Token token=super.getNextToken();
                if (names.isEmpty()) return token;
                // JavaCC offsets are one-based, with an exclusive end.
                String raw=names.get(token.absoluteBegin-1);
                if (raw!=null && token.absoluteEnd-token.absoluteBegin==raw.length()) token.image=raw;
                return token;
            }
        });
    }

    private Statement parse(char[] view,Map<Integer,String> names,boolean complex,int seconds,int at) throws SqlProblem {
        checkpoint(at);
        ParserWorker shared=WORKER.get();
        ParserWorker worker=shared==null?new ParserWorker(null):shared;
        long now=System.nanoTime(),budget=TimeUnit.SECONDS.toNanos(seconds);
        long deadline=worker.deadline==null || worker.deadline.expires-now>budget?now+budget:worker.deadline.expires;
        String input=new String(view);
        try {
            for (boolean retry=false;;retry=true) {
                CCJSqlParser parser=parser(input,names,deadline);
                if (parser==null) throw new SqlProblem("SQL_PARSE_INCOMPLETE",at);
                parser.withSquareBracketQuotation(dialect==Dialect.SQLSERVER)
                        .withAllowComplexParsing(retry).withUnsupportedStatements(false);
                if (deadline-System.nanoTime()<=0) throw new SqlProblem("SQL_PARSE_TIME_LIMIT",at);
                if (retry) checkpoint(at);
                Future<Statement> pending=worker.submit(parser,at);
                try {
                    Statement result=worker.await(pending,deadline,at);
                    checkpoint(at);
                    return result;
                } catch (ExecutionException failure) {
                    Throwable cause=failure.getCause();
                    if (!retry && complex && cause instanceof ParseException) continue;
                    throw parserFailure(cause,view,at,names);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new SqlProblem("CANCELLED",at);
                } catch (TimeoutException timeout) {
                    checkpoint(at);
                    throw new SqlProblem("SQL_PARSE_TIME_LIMIT",at);
                } finally {
                    if (!pending.isDone()) {
                        parser.interrupted=true;
                        pending.cancel(true);
                        // Never queue the next independent statement behind a timed-out parser.
                        worker.retire();
                    }
                }
            }
        } finally {
            if (shared==null) worker.shutdown();
        }
    }

    static SqlProblem parserFailure(Throwable cause,char[] view,int at) {
        return parserFailure(cause,view,at,Collections.emptyMap());
    }

    static SqlProblem parserFailure(Throwable cause,char[] view,int at,Map<Integer,String> restored) {
        if (cause instanceof ParserTimeout) return new SqlProblem("SQL_PARSE_TIME_LIMIT",at);
        if (cause instanceof CancellationException) return new SqlProblem("CANCELLED",at);
        if (cause instanceof ParseException || cause instanceof TokenMgrException)
            return new SqlProblem("SQL_PARSE_INCOMPLETE",failureOffset(cause,view,at,restored));
        if (cause instanceof StackOverflowError) return new SqlProblem("PARSE_DEPTH_LIMIT",at);
        if (cause instanceof Error) throw (Error)cause;
        if (cause instanceof RuntimeException) throw (RuntimeException)cause;
        throw new IllegalStateException("SQL_PARSER_INTERNAL_FAILURE",cause);
    }

    private void observeGuard(Token token,DialectProfile.Execution execution) {
        if (token.kind!=Token.Kind.EXECUTABLE_COMMENT) {
            observedFeatures.add(SqlPlan.Feature.COMMENT);
            return;
        }
        observedFeatures.add(sql.startsWith("/*M!",token.span.start)?SqlPlan.Feature.MARIA_COMMENT:SqlPlan.Feature.VERSION_COMMENT);
        switch (execution) {
            case ACTIVE: observedFeatures.add(SqlPlan.Feature.ACTIVE_COMMENT); break;
            case INACTIVE: observedFeatures.add(SqlPlan.Feature.INACTIVE_CONDITIONAL_COMMENT); break;
            case UNKNOWN: observedFeatures.add(SqlPlan.Feature.UNRESOLVED_CONDITIONAL_COMMENT); break;
        }
    }

    // Keep the guard and terminator as protected tokens. Only the parser view blanks those spans.
    private List<Token> executionTokens(List<Token> scanned,DialectProfile counterpart,ParameterStyle parameters)
            throws SqlProblem {
        List<Token> expanded=null;
        int previous=0;
        for (int i=0;i<scanned.size();i++) {
            Token token=scanned.get(i);
            if ((i&1023)==0) checkpoint(token.span.start);
            if (token.kind!=Token.Kind.EXECUTABLE_COMMENT && (token.kind!=Token.Kind.COMMENT ||
                    !(sql.startsWith("/*!",token.span.start) || sql.startsWith("/*M!",token.span.start)))) continue;
            String raw=token.span.in(sql);
            DialectProfile.Execution here=profile.comment(raw),there=counterpart.comment(raw);
            observeGuard(token,here);
            // Only a proved inactive source can be shielded. Preserve its lexical
            // kind so a standalone source parse and the planner see the same CST.
            if (here==DialectProfile.Execution.INACTIVE && counterpart.dialect.hashComments() &&
                    CommentRules.endsLine(sql,token) &&
                    (token.kind==Token.Kind.COMMENT || there==DialectProfile.Execution.ACTIVE)) continue;
            if (here==DialectProfile.Execution.UNKNOWN || there==DialectProfile.Execution.UNKNOWN)
                throw new SqlProblem("EXECUTABLE_COMMENT_PROFILE_REQUIRED",token.span.start);
            if (here!=there) throw new SqlProblem("EXECUTABLE_COMMENT_BODY_REQUIRED",token.span.start);
            if (here==DialectProfile.Execution.INACTIVE) continue;
            int at=token.span.start;
            int prefix=profile.executableBodyStart(raw,at);
            if (prefix!=counterpart.executableBodyStart(raw,at))
                throw new SqlProblem("EXECUTABLE_COMMENT_BOUNDARY_REQUIRED",at);
            int start=at+prefix,end=token.span.end-2;
            if (expanded==null) expanded=new ArrayList<>(scanned.size());
            expanded.addAll(scanned.subList(previous,i));
            // Count both boundary tokens even when the body has no tokens.
            if (expanded.size()+scanned.size()-i>=SqlLexer.RETAINED_TOKENS)
                throw new SqlProblem("TOKEN_LIMIT",at);
            expanded.add(new Token(Token.Kind.EXECUTABLE_BOUNDARY,at,start));
            SqlLexer body=new SqlLexer(sql.substring(start,end),profile,SqlLexer.Templates.NONE,parameters,false);
            while (start+body.position()<end) {
                Token inner;
                try { inner=body.next(); }
                catch (SqlProblem error) { throw error.atOffset(start+error.offset); }
                int offset=start+inner.span.start;
                if (expanded.size()+scanned.size()-i>=SqlLexer.RETAINED_TOKENS) throw new SqlProblem("TOKEN_LIMIT",offset);
                if ((expanded.size()&1023)==0) checkpoint(offset);
                switch (inner.kind) {
                    case WORD: case IDENTIFIER: case NUMBER: case STRING: case SPACE: break;
                    case SYMBOL: if (sql.charAt(offset)!=';') break;
                    default: throw new SqlProblem("EXECUTABLE_COMMENT_BOUNDARY_REQUIRED",offset);
                }
                expanded.add(new Token(inner.kind,offset,start+inner.span.end));
            }
            expanded.add(new Token(Token.Kind.EXECUTABLE_BOUNDARY,end,token.span.end));
            previous=i+1;
        }
        if (expanded==null) return scanned;
        expanded.addAll(scanned.subList(previous,scanned.size()));
        return Collections.unmodifiableList(expanded);
    }

    // The parser view has the source length. No parser messages or token images leave this method.
    private static int failureOffset(Throwable failure,char[] view,int fallback,Map<Integer,String> restored) {
        if (view==null) return fallback;
        for (int depth=0;failure!=null && depth<8;depth++,failure=failure.getCause()) {
            if (!(failure instanceof net.sf.jsqlparser.parser.ParseException)) continue;
            net.sf.jsqlparser.parser.Token current=((net.sf.jsqlparser.parser.ParseException)failure).currentToken;
            if (current==null || current.next==null) continue;
            net.sf.jsqlparser.parser.Token next=current.next;
            if (next.kind==0) return view.length;
            if (next.image==null || next.image.isEmpty()) continue;
            int at=next.absoluteBegin-1;
            // A recovered token may lack an absolute offset. Never search for
            // its spelling across the statement: repeated names are common.
            if (next.absoluteBegin<=0 && next.beginLine>0 && next.beginColumn>0) {
                at=0;
                int line=1;
                while (line<next.beginLine && at<view.length) {
                    char c=view[at++];
                    if (c=='\r') {
                        if (at<view.length && view[at]=='\n') at++;
                        line++;
                    } else if (c=='\n') line++;
                }
                if (line!=next.beginLine || next.beginColumn-1>view.length-at) continue;
                int end=at+next.beginColumn-1;
                while (at<end && view[at]!='\n' && view[at]!='\r' && view[at]!='\t' &&
                        !Character.isSurrogate(view[at])) at++;
                if (at!=end) continue;
            }
            if (at<0 || at>view.length-next.image.length()) continue;
            if (restored!=null && next.image.equals(restored.get(at))) return at;
            int i=0;
            while (i<next.image.length() && view[at+i]==next.image.charAt(i)) i++;
            if (i==next.image.length()) return at;
        }
        return fallback;
    }

    private boolean hasTruthTest(List<Token> code) {
        if (!DialectGrammar.nativeTruthTest(dialect)) return false;
        for (int i=1;i+1<code.size();i++) {
            if (!is(code.get(i),"IS")) continue;
            int value=is(code.get(i+1),"NOT")?i+2:i+1;
            if (value<code.size() && (is(code.get(value),"TRUE") || is(code.get(value),"FALSE"))) return true;
        }
        return false;
    }

    private boolean wordAt(List<Token> code,int index,String keyword) {
        return index>=0 && index<code.size() && code.get(index).kind==Token.Kind.WORD &&
                is(code.get(index),keyword);
    }

    // This suffix belongs to one relation, never to a parent query, window
    // specification or quoted text. Versioned reads change the row set.
    private void relationSuffix(List<Token> code,int index) throws SqlProblem {
        if (index>=code.size()) return;
        if ((dialect==Dialect.SQLSERVER || dialect==Dialect.MARIADB) &&
                wordAt(code,index,"FOR") && wordAt(code,index+1,"SYSTEM_TIME") ||
                dialect==Dialect.ORACLE && (wordAt(code,index,"AS") && wordAt(code,index+1,"OF") &&
                (wordAt(code,index+2,"SCN") || wordAt(code,index+2,"TIMESTAMP") || wordAt(code,index+2,"PERIOD")) ||
                wordAt(code,index,"VERSIONS") && (wordAt(code,index+1,"BETWEEN") || wordAt(code,index+1,"PERIOD"))))
            throw new SqlProblem("RELATION_HISTORY_CONTRACT_REQUIRED",code.get(index).span.start);
        if (dialect==Dialect.SQLSERVER && index+2<code.size() && is(code.get(index),"(") &&
                code.get(index+1).kind==Token.Kind.WORD && is(code.get(index+2),")")) {
            switch (Token.keyword(code.get(index+1).span.in(sql))) {
                case "NOLOCK": case "READUNCOMMITTED": case "UPDLOCK": case "REPEATABLEREAD":
                case "SERIALIZABLE": case "READCOMMITTED": case "TABLOCK": case "TABLOCKX":
                case "PAGLOCK": case "ROWLOCK": case "NOWAIT": case "READPAST": case "XLOCK":
                case "HOLDLOCK": case "NOEXPAND":
                    throw new SqlProblem("HINT_TARGET_EVIDENCE_REQUIRED",code.get(index+1).span.start,"TABLE_HINT");
                default: break;
            }
        }
    }

    // Inspect a qualified relation before parser normalization can discard a server
    // component or reject a table variable. Never scan inside quoted names or binds.
    private void checkObjectPath(List<Token> code,int start) throws SqlProblem {
        int index=start;
        if (index+1<code.size() && is(code.get(index),"IF")) {
            index++;
            if (is(code.get(index),"NOT")) index++;
            if (index>=code.size() || !is(code.get(index),"EXISTS")) return;
            index++;
        }
        for (int part=0;index<code.size();part++) {
            Token name=code.get(index++);
            if (dialect==Dialect.SQLSERVER && name.kind!=Token.Kind.CUSTOM_BIND &&
                    SchemaCatalog.temporaryName(name.span.in(sql)))
                throw new SqlProblem("TEMPORARY_RELATION_SCOPE_REQUIRED",name.span.start);
            if (name.kind!=Token.Kind.WORD && name.kind!=Token.Kind.IDENTIFIER) return;
            if (part>=2 || dialect==Dialect.SQLSERVER && name.kind==Token.Kind.WORD &&
                    index<code.size() && is(code.get(index),"(") &&
                    (is(name,"OPENQUERY") || is(name,"OPENROWSET") || is(name,"OPENDATASOURCE")))
                throw new SqlProblem("REMOTE_RELATION_CONTRACT_REQUIRED",name.span.start);
            if (index>=code.size()) return;
            Token separator=code.get(index++);
            if (dialect.has(Dialect.Feature.DATABASE_LINK) && sql.charAt(separator.span.start)=='@')
                throw new SqlProblem("REMOTE_RELATION_CONTRACT_REQUIRED",separator.span.start);
            if (!is(separator,".")) {
                if (start>0 && (wordAt(code,start-1,"FROM") || wordAt(code,start-1,"JOIN") ||
                        is(code.get(start-1),",") || is(code.get(start-1),"(")))
                    relationSuffix(code,index-1);
                return;
            }
            // In a SQL Server multipart name, an omitted schema retains its position.
            if (dialect==Dialect.SQLSERVER && index<code.size() && is(code.get(index),"."))
                throw new SqlProblem("REMOTE_RELATION_CONTRACT_REQUIRED",code.get(index).span.start);
        }
    }

    // Locate a DML owner after TOP without treating the count expression
    // or its subqueries as part of the qualified object name.
    private int relationHead(List<Token> code,int index,boolean writeHead) throws SqlProblem {
        if (dialect==Dialect.POSTGRESQL && wordAt(code,index,"ONLY")) return index+1;
        if (!writeHead || dialect!=Dialect.SQLSERVER || !wordAt(code,index,"TOP") ||
                index+1>=code.size() || !is(code.get(index+1),"(")) return index;
        int depth=1;
        index+=2;
        while (index<code.size() && depth>0) {
            Token part=code.get(index++);
            if ((index&255)==0) checkpoint(part.span.start);
            if (is(part,"(")) depth++;
            else if (is(part,")")) depth--;
        }
        if (wordAt(code,index,"PERCENT")) index++;
        if (wordAt(code,index,"FROM") || wordAt(code,index,"INTO")) index++;
        return index;
    }

    // Interpret only active words at their own query depth. Parenthesized expressions
    // (notably OVER and EXTRACT) do not inherit the enclosing table clause.
    private void checkEnvironment(List<Token> code) throws SqlProblem {
        Token first=code.get(0);
        boolean ddl=is(first,"CREATE") || is(first,"ALTER") || is(first,"DROP") || is(first,"TRUNCATE");
        if (ddl) {
            int i=1;
            if (i+1<code.size() && is(code.get(i),"OR") && is(code.get(i+1),"REPLACE")) i+=2;
            while (i<code.size() && (is(code.get(i),"PUBLIC") || is(code.get(i),"EDITIONABLE") ||
                    is(code.get(i),"NONEDITIONABLE"))) i++;
            if (i<code.size() && (is(code.get(i),"LOCAL") || is(code.get(i),"GLOBAL") || is(code.get(i),"PRIVATE"))) i++;
            if (i+1<code.size() && (is(code.get(i),"TEMPORARY") || is(code.get(i),"TEMP")) &&
                    (is(code.get(i+1),"TABLE") || is(code.get(i+1),"VIEW") || is(code.get(i+1),"SEQUENCE")))
                throw new SqlProblem("TEMPORARY_RELATION_SCOPE_REQUIRED",code.get(i).span.start);
            if (i+1<code.size() && is(code.get(i),"DATABASE") && is(code.get(i+1),"LINK"))
                throw new SqlProblem("REMOTE_RELATION_CONTRACT_REQUIRED",code.get(i).span.start);
            if (i<code.size() && is(code.get(i),"SYNONYM"))
                throw new SqlProblem("SYNONYM_TARGET_CONTRACT_REQUIRED",code.get(i).span.start);
        }
        int depth=0,relationAt=-1;
        boolean indexOwner=false;
        // A WITH prefix can precede a DML owner. Ignore verbs in CTE bodies
        // and action clauses (e.g. MERGE ... WHEN MATCHED THEN DELETE).
        Token command=null;
        byte[] clauses=new byte[Math.min(maxDepth,code.size())+1];
        boolean[] selects=new boolean[clauses.length];
        final byte projection=1,relations=2,other=3;
        for (int i=0;i<code.size();i++) {
            Token token=code.get(i);
            if (token.kind==Token.Kind.SYMBOL) {
                if (is(token,"(")) {
                    // A grouped join opens a new relation list. Function calls,
                    // window frames and ON expressions do not inherit that list.
                    boolean grouped=i==relationAt;
                    clauses[++depth]=grouped?relations:0;
                    selects[depth]=false;
                    if (grouped) { relationAt=i+1; checkObjectPath(code,relationAt); }
                } else if (is(token,")")) depth--;
                else if (clauses[depth]==relations && is(token,",")) {
                    relationAt=i+1;
                    checkObjectPath(code,relationAt);
                }
                continue;
            }
            if (token.kind!=Token.Kind.WORD) continue;
            boolean head=depth==0 && command==null &&
                    (is(token,"SELECT") || is(token,"MERGE") || is(token,"INSERT") ||
                            is(token,"DELETE") || is(token,"UPDATE"));
            if (head) command=token;
            if (is(token,"SELECT")) { clauses[depth]=projection; selects[depth]=true; continue; }
            if (is(token,"INTO") && selects[depth])
                throw new SqlProblem("QUERY_OUTPUT_STORAGE_CONTRACT_REQUIRED",token.span.start);
            boolean comparisonFrom=is(token,"FROM") && i>=2 && is(code.get(i-1),"DISTINCT") &&
                    (is(code.get(i-2),"IS") || i>=3 && is(code.get(i-2),"NOT") && is(code.get(i-3),"IS"));
            boolean directTarget=head && dialect==Dialect.SQLSERVER &&
                    (is(token,"DELETE") && !wordAt(code,i+1,"FROM") ||
                            (is(token,"INSERT") || is(token,"MERGE")) && !wordAt(code,i+1,"INTO"));
            boolean relationStart=directTarget || is(token,"FROM") && !comparisonFrom && (depth==0 || selects[depth]) ||
                    is(token,"JOIN") || dialect==Dialect.SQLSERVER && clauses[depth]==relations && is(token,"APPLY") ||
                    depth==0 && (is(token,"UPDATE") || is(token,"INTO") ||
                    is(token,"USING") && command!=null && (is(command,"MERGE") || is(command,"DELETE")));
            if (relationStart) clauses[depth]=relations;
            else if (clauses[depth]!=0 && (is(token,"WHERE") || is(token,"GROUP") || is(token,"ORDER") ||
                    is(token,"HAVING") || is(token,"SET") || is(token,"VALUES"))) clauses[depth]=other;
            if (i+1>=code.size()) continue;
            Token next=code.get(i+1);
            if (ddl && depth==0 && is(token,"INDEX")) indexOwner=true;
            if (relationStart) {
                relationAt=relationHead(code,i+1,head);
                checkObjectPath(code,relationAt);
            }
            else if (ddl && (depth==0 && (is(token,"TABLE") || is(token,"VIEW") ||
                    is(token,"SEQUENCE") || indexOwner && is(token,"ON")) ||
                    is(token,"REFERENCES"))) {
                checkObjectPath(code,i+1);
                if (depth==0) indexOwner=false;
            }
            else if (depth==0 && is(first,"TRUNCATE") && i==0 && !is(next,"TABLE"))
                checkObjectPath(code,i+1);
            if ((dialect==Dialect.MYSQL || dialect==Dialect.MARIADB) && clauses[depth]==relations &&
                    (is(token,"USE") || is(token,"FORCE") || is(token,"IGNORE")) &&
                    (is(next,"INDEX") || is(next,"KEY")))
                throw new SqlProblem("HINT_TARGET_EVIDENCE_REQUIRED",token.span.start,"INDEX_HINT");
            if (dialect==Dialect.SQLSERVER && is(next,"(") &&
                    (clauses[depth]==relations && is(token,"WITH") || clauses[depth]!=0 && is(token,"OPTION")))
                throw new SqlProblem("HINT_TARGET_EVIDENCE_REQUIRED",token.span.start,is(token,"WITH")?"TABLE_HINT":"QUERY_HINT");
            if (dialect==Dialect.SQLSERVER && depth==0 && is(first,"TRUNCATE") && is(token,"WITH") &&
                    is(next,"(") && wordAt(code,i+2,"PARTITIONS"))
                throw new SqlProblem("PARTITION_SELECTION_CONTRACT_REQUIRED",code.get(i+2).span.start);
            if (!is(token,"PARTITION") && !is(token,"SUBPARTITION")) continue;
            if (ddl && depth==0 && (is(next,"BY") || is(next,"OF") || is(first,"ALTER")) ||
                    clauses[depth]==relations && i>0 && !is(code.get(i-1),"FROM") && !is(code.get(i-1),"JOIN") &&
                    !is(code.get(i-1),".") && (is(next,"(") || is(next,"FOR")))
                throw new SqlProblem("PARTITION_SELECTION_CONTRACT_REQUIRED",token.span.start);
        }
    }

    boolean endsWithSemicolon() {
        return scriptSemicolon || !active.isEmpty() && is(active.get(active.size()-1),";");
    }

    // JSqlParser's collation production accepts a word but rejects the quoted built-in C name.
    String parserCollationName(String original) {
        return dialect==Dialect.POSTGRESQL && "\"C\"".equals(original)?"CCC":original;
    }

    static int checkedViewLength(long length,int at) throws SqlProblem {
        if (length<0 || length>Integer.MAX_VALUE-8L ||
                !io.utililabs.jsm.source.FileInput.fitsBuffer(2L*length))
            throw new SqlProblem("SQL_SIZE_LIMIT",at);
        return (int)length;
    }

    // Present a column list as individual ADD actions to the external parser.
    // The original tokens and coordinates remain authoritative for every delimiter.
    private char[] addColumnParserView(List<Token> code,char[] view,Map<Integer,String> names) throws SqlProblem {
        if (code.size()<6 || !is(code.get(0),"ALTER") || !is(code.get(1),"TABLE")) return view;
        int add=3;
        if (is(code.get(add),".")) add+=2;
        if (add+1>=code.size() || !is(code.get(add),"ADD")) return view;
        int start=add+1;
        if (is(code.get(start),"COLUMN")) start++;
        if (start>=code.size()) return view;
        boolean group=is(code.get(start),"(");
        if (!group && dialect!=Dialect.SQLSERVER) return view;
        int end=code.size()-1;
        if (is(code.get(end),";")) end--;
        if (group) {
            if (end<=start || !is(code.get(end),")")) return view;
            view[code.get(start++).span.start]=' ';
            view[code.get(end--).span.start]=' ';
        }
        int level=0,count=0;
        String insert=" ADD ";
        java.util.BitSet separators=null;
        Map<Integer,String> shifted=names.isEmpty()?Collections.emptyMap():new HashMap<>();
        for (int i=start;i<=end;i++) {
            Token token=code.get(i);
            if ((i&1023)==0) checkpoint(token.span.start);
            if (count!=0 && !names.isEmpty()) {
                String original=names.remove(token.span.start);
                if (original!=null) shifted.put(token.span.start+count*insert.length(),original);
            }
            if (is(token,"(")) level++;
            else if (is(token,")")) level--;
            else if (level==0 && is(token,",")) {
                if (separators==null) separators=new java.util.BitSet(end-start+1);
                separators.set(i-start);
                count++;
            }
        }
        if (separators==null) return view;
        int length=checkedViewLength(view.length+(long)count*insert.length(),code.get(add).span.start);
        char[] expanded=new char[length];
        int prior=0,dest=0;
        for (int bit=separators.nextSetBit(0);bit>=0;bit=separators.nextSetBit(bit+1)) {
            int stop=code.get(start+bit).span.end;
            System.arraycopy(view,prior,expanded,dest,stop-prior);
            dest+=stop-prior;
            insert.getChars(0,insert.length(),expanded,dest);
            dest+=insert.length();
            prior=stop;
        }
        System.arraycopy(view,prior,expanded,dest,view.length-prior);
        if (!shifted.isEmpty()) names.putAll(shifted);
        return expanded;
    }

    private void dropParserView(List<Token> code,char[] view) throws SqlProblem {
        if (code.size()<6 || !is(code.get(0),"DROP") ||
                !(is(code.get(1),"TABLE") || is(code.get(1),"SEQUENCE"))) return;
        int name=is(code.get(2),"IF") && is(code.get(3),"EXISTS")?4:2;
        int comma=name+3;
        if (comma>=code.size() || !is(code.get(name+1),".") || !is(code.get(comma),",")) return;
        int end=code.size();
        if (is(code.get(end-1),";")) end--;
        for (int i=comma;i<end;i+=4) {
            if (i+3>=end || !is(code.get(i),",") || !is(code.get(i+2),"."))
                throw new SqlProblem("DDL_DROP_FORM_REQUIRED",code.get(i).span.start);
        }
        blankTail(view,code.get(comma).span.start);
    }

    // The original WHERE production is consumed and checked against the key by DefinitionReader.
    private void indexFilterParserView(List<Token> code,char[] view) {
        if (code.size()<8 || !is(code.get(0),"CREATE")) return;
        int index=is(code.get(1),"UNIQUE") || is(code.get(1),"NONCLUSTERED")?2:1;
        if (dialect==Dialect.SQLSERVER && is(code.get(1),"UNIQUE") && is(code.get(2),"NONCLUSTERED") &&
                is(code.get(3),"INDEX")) {
            Span option=code.get(2).span;
            java.util.Arrays.fill(view,option.start,option.end,' ');
            index=3;
        }
        if (!is(code.get(index),"INDEX")) return;
        for (int i=index+1;i<code.size();i++) {
            if (is(code.get(i),"WHERE") && is(code.get(i-1),")")) {
                blankTail(view,code.get(i).span.start);
                return;
            }
        }
    }

    private static void blankTail(char[] view,int first) {
        for (int i=first;i<view.length;i++) if (view[i]!='\r' && view[i]!='\n') view[i]=' ';
    }

    private void collationParserView(List<Token> code,char[] view) {
        for (int i=1;i<code.size();i++) {
            Token name=code.get(i);
            if (name.kind==Token.Kind.IDENTIFIER && is(code.get(i-1),"COLLATE") && "\"C\"".equals(name.span.in(sql)))
                parserCollationName("\"C\"").getChars(0,3,view,name.span.start);
        }
    }

    // The external AST supplies the object name. The original modifiers, including signed
    // numbers and dialect spelling, are all consumed by the sequence definition reader.
    // JSqlParser 4.9 accepts GROUPING SETS only as the entire grouping clause.
    // Present mixed factors as calls of the same width. GroupingContract consumes
    // the real words, delimiters and empty sets from the unmodified token stream.
    private void mixedGroupingView(List<Token> code,char[] view) throws SqlProblem {
        for (int i=2;i+3<code.size();i++) {
            if (!is(code.get(i),"GROUPING") || !is(code.get(i+1),"SETS") || !is(code.get(i+2),"(")) continue;
            boolean leading=is(code.get(i-2),"GROUP") && is(code.get(i-1),"BY");
            if (!leading && !is(code.get(i-1),",")) continue;
            int depth=1,j=i+3;
            List<Integer> empty=null;
            List<Integer> nested=null;
            for (;j<code.size() && depth>0;j++) {
                Token token=code.get(j);
                if ((j&1023)==0) checkpoint(token.span.start);
                if (is(token,"GROUPING") && j+2<code.size() && is(code.get(j+1),"SETS") &&
                        is(code.get(j+2),"(")) {
                    if (nested==null) nested=new ArrayList<>();
                    if (nested.size()>=256) throw new SqlProblem("GROUPING_DIMENSION_LIMIT",token.span.start);
                    nested.add(j);
                }
                if (is(token,"(")) {
                    if (j+1<code.size() && is(code.get(j+1),")") &&
                            (is(code.get(j-1),"(") || is(code.get(j-1),","))) {
                        if (empty==null) empty=new ArrayList<>();
                        if (empty.size()>=256) throw new SqlProblem("GROUPING_DIMENSION_LIMIT",token.span.start);
                        empty.add(j);
                    }
                    depth++;
                } else if (is(token,")")) depth--;
            }
            if (depth==0 && (nested!=null || !leading || j<code.size() && is(code.get(j),","))) {
                groupingCall(code,view,i);
                if (nested!=null) for (int index:nested) groupingCall(code,view,index);
                if (empty!=null) for (int index:empty) {
                    view[code.get(index).span.start]='X';
                    view[code.get(index+1).span.start]=' ';
                }
            }
            i=j-1;
        }
    }

    private static void groupingCall(List<Token> code,char[] view,int index) {
        "JSMGSETS".getChars(0,8,view,code.get(index).span.start);
        Span sets=code.get(index+1).span;
        blank(view,sets.start,sets.end);
    }

    private void sequenceParserView(List<Token> code,char[] view) {
        // The external parser only exposes NEXT. The original cursor distinguishes reads from allocations.
        if (dialect==Dialect.MARIADB) for (int i=0;i+2<code.size();i++) {
            Token token=code.get(i);
            if (is(token,"PREVIOUS") && is(code.get(i+1),"VALUE") && is(code.get(i+2),"FOR"))
                "NEXT    ".getChars(0,8,view,token.span.start);
        }
        if (code.size()<3 || !is(code.get(0),"CREATE") || !is(code.get(1),"SEQUENCE")) return;
        int afterName=3;
        while (afterName+1<code.size() && is(code.get(afterName),".")) afterName+=2;
        blankTail(view,code.get(afterName-1).span.end);
    }

    // The external parser misreads SQL Server INSERT/DELETE OUTPUT in its native position.
    // The write reader consumes and validates the omitted projection with the original cursor.
    private void outputParserView(List<Token> code,char[] view) {
        boolean insert=is(code.get(0),"INSERT");
        if (!insert && !is(code.get(0),"DELETE")) return;
        int level=0,start=-1;
        for (int i=1;i<code.size();i++) {
            Token token=code.get(i);
            if (is(token,"(")) level++;
            if (is(token,")")) level--;
            if (level!=0 || is(code.get(i-1),".") || is(code.get(i-1),"AS")) continue;
            if (is(token,";") || (insert?is(token,"VALUES") || is(token,"SELECT") || is(token,"DEFAULT"):is(token,"WHERE"))) {
                if (start>=0) blank(view,start,token.span.start);
                return;
            }
            if (start<0 && i+2<code.size() && is(token,"OUTPUT") && is(code.get(i+2),".") &&
                    (is(code.get(i+1),"INSERTED") || is(code.get(i+1),"DELETED"))) start=token.span.start;
        }
        if (start>=0) blank(view,start,view.length);
    }

    private static void blank(char[] view,int start,int end) {
        for (int i=start;i<end;i++) if (view[i]!='\r' && view[i]!='\n') view[i]=' ';
    }

    // Keep quantifiers in the token stream when the external AST cannot represent them.
    private void setQuantifierParserView(List<Token> code,char[] view) {
        for (int i=1;i+1<code.size();i++) {
            Token operator=code.get(i),modifier=code.get(i+1);
            if (modifier.kind!=Token.Kind.WORD || operator.kind!=Token.Kind.WORD) continue;
            boolean distinct=is(modifier,"DISTINCT");
            if (distinct && is(operator,"UNION") || (distinct || is(modifier,"ALL")) &&
                    (is(operator,"INTERSECT") || is(operator,"EXCEPT") || is(operator,"MINUS")))
                blank(view,modifier.span.start,modifier.span.end);
        }
    }

    // Keep the AST's empty Values shape. The write reader checks the real production and all its tokens.
    // The generic CREATE parser splits a native 0x literal in a column
    // default. Present one scalar to that parser only. DefinitionReader
    // still consumes the original two adjacent tokens and checks capacity.
    private void binaryDefaultsParserView(List<Token> code,char[] view) throws SqlProblem {
        if (code.size()<5 || !(is(code.get(0),"CREATE") || is(code.get(0),"ALTER")) ||
                !is(code.get(1),"TABLE") || !(dialect==Dialect.SQLSERVER ||
                dialect==Dialect.MYSQL || dialect==Dialect.MARIADB)) return;
        for (int i=2;i+2<code.size();i++) {
            if (!is(code.get(i),"DEFAULT")) continue;
            int j=i+1;
            while (j+1<code.size() && is(code.get(j),"(")) j++;
            Token zero=code.get(j),digits=code.get(j+1);
            if (!is(zero,"0") || digits.kind!=Token.Kind.WORD || zero.span.end!=digits.span.start ||
                    !sql.startsWith("0x",zero.span.start)) continue;
            String raw=sql.substring(zero.span.start,digits.span.end);
            try { BinaryValue.storedLiteral(dialect,raw,raw.substring(2)); }
            catch (SqlProblem problem) { throw problem.atOffset(zero.span.start); }
            blank(view,digits.span.start,digits.span.end);
        }
    }

    private void insertDefaultsParserView(List<Token> code,char[] view) {
        if (code.size()<5 || !is(code.get(0),"INSERT") || !is(code.get(1),"INTO")) return;
        int afterName=3;
        while (afterName+1<code.size() && is(code.get(afterName),".")) afterName+=2;
        if (dialect.has(Dialect.Feature.EMPTY_VALUES)) {
            if (afterName+4<code.size() && is(code.get(afterName),"(") && is(code.get(afterName+1),")") &&
                    is(code.get(afterName+2),"VALUES") && is(code.get(afterName+3),"(") && is(code.get(afterName+4),")"))
                blank(view,code.get(afterName).span.start,code.get(afterName+1).span.end);
            return;
        }
        if (!InsertRows.standardDefaults(dialect)) return;
        int depth=0;
        for (int i=afterName;i+1<code.size();i++) {
            Token token=code.get(i);
            if (is(token,"(")) depth++;
            if (is(token,")")) depth--;
            if (depth!=0) continue;
            if (is(token,"VALUES") || is(token,"SELECT") || is(token,";")) return;
            Span next=code.get(i+1).span;
            if (is(token,"DEFAULT") && is(code.get(i+1),"VALUES")) {
                blank(view,token.span.start,token.span.end);
                "VALUES".getChars(0,6,view,token.span.start);
                blank(view,next.start,next.end);
                view[next.start]='(';
                view[next.start+1]=')';
                return;
            }
        }
    }

    // The AST adapter gives <=> the same precedence as = and keeps original UTF-16 coordinates.
    // The CST supplies its distinct NULL semantics and rejects separated operator characters.
    private void maskNullSafeOperator(List<Token> code,char[] view) {
        for (int i=0;i+2<code.size();i++) {
            Token first=code.get(i),second=code.get(i+1),third=code.get(i+2);
            int start=first.span.start;
            if (is(first,"<") && is(second,"=") && is(third,">") &&
                    second.span.start==start+1 && third.span.start==start+2) {
                view[start]='=';
                view[start+1]=view[start+2]=' ';
                i+=2;
            }
        }
    }

    /** JSqlParser's fast production cannot consume a wildcard in aggregate arguments. */
    private boolean needsComplexCall(List<Token> code) {
        for (int i=0;i+3<code.size();i++) {
            Token name=code.get(i);
            if (name.kind==Token.Kind.WORD && is(name,"POSITION") && is(code.get(i+1),"(")) return true;
            if (name.kind==Token.Kind.WORD && (is(name,"COUNT") || is(name,"COUNT_BIG")) &&
                    is(code.get(i+1),"(") && is(code.get(i+2),"*") && is(code.get(i+3),")")) return true;
        }
        return false;
    }

    // Lexical role only. Resolving the operator and proving the type of the
    // document remain the responsibility of the expression reader.
    private boolean jsonOperatorPosition(List<Token> code,int index) {
        if (code.isEmpty()) return false;
        if (followsJsonCast(code)) return true;
        Token left=code.get(code.size()-1);
        if (left.kind==Token.Kind.SYMBOL && is(left,"@") && left.span.end==tokens.get(index).span.start)
            return true;
        if (left.kind==Token.Kind.WORD) {
            boolean qualified=code.size()>1 && is(code.get(code.size()-2),".");
            if (!qualified && IdentifierRules.requiresQuotes(left.span.in(sql),dialect,profile,IdentifierRules.Position.NAME))
                return false;
        } else if (left.kind!=Token.Kind.IDENTIFIER && left.kind!=Token.Kind.STRING &&
                !is(left,")") && !is(left,"]")) return false;
        for (int i=index+1;i<tokens.size();i++) {
            Token right=tokens.get(i);
            if (right.trivia()) continue;
            switch (right.kind) {
                case STRING: case IDENTIFIER: case BIND: case CUSTOM_BIND: case QUESTION: return true;
                case WORD: return !IdentifierRules.requiresQuotes(right.span.in(sql),dialect,profile,IdentifierRules.Position.NAME);
                default: return is(right,"(");
            }
        }
        return false;
    }

    private boolean followsJsonCast(List<Token> code) {
        int n=code.size();
        // Redundant grouping belongs to the left operand. The AST reader
        // subsequently checks every opening and closing delimiter.
        while (n>0 && is(code.get(n-1),")")) n--;
        return n>=2 && is(code.get(n-1),"JSONB") &&
                (is(code.get(n-2),"::") || n<code.size() && is(code.get(n-2),"AS"));
    }

    boolean is(Token token, String spelling) {
        Span span = token.span;
        return span.end - span.start == spelling.length()
                && (token.kind==Token.Kind.IDENTIFIER || token.kind==Token.Kind.STRING
                    ? sql.startsWith(spelling,span.start) : Token.matches(sql,span.start,spelling));
    }

    boolean inactiveComment(Token token) {
        return token.inactiveComment(sql,profile);
    }
}
