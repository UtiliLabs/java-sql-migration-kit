package io.utililabs.jsm.sql;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import static io.utililabs.jsm.sql.Token.Kind.*;
import static io.utililabs.jsm.sql.Dialect.Feature.*;

/** Reads one source at a time. No normalized strings are used as patch coordinates. */
public final class SqlLexer {
    static final int TOKEN_LIMIT=500000;
    // Reserve room for token objects, their spans and the parallel syntax
    // indexes. A streaming consumer does not retain the complete sequence.
    static final int RETAINED_TOKENS=(int)Math.min(TOKEN_LIMIT,Runtime.getRuntime().maxMemory()/1024L);
    public enum Templates {
        NONE(null,null,(char)0,null),
        MYBATIS("#{","${",'}',"UNCLOSED_PLACEHOLDER"),
        IBATIS("#",null,'#',"IBATIS_BIND_CONTRACT_REQUIRED");

        final String bind,substitution,problem;
        final char close;

        Templates(String bind,String substitution,char close,String problem) {
            this.bind=bind;
            this.substitution=substitution;
            this.close=close;
            this.problem=problem;
        }

        Token.Kind marker(String text,int at) {
            if (bind!=null && text.startsWith(bind,at)) return BIND;
            return substitution!=null && text.startsWith(substitution,at)?SUBSTITUTION:null;
        }

        int end(String text,int at,Token.Kind kind) throws SqlProblem {
            int body=at+(kind==BIND?bind:substitution).length();
            int end=body;
            while (end<text.length() && text.charAt(end)!=close) {
                if ((end&4095)==4095) SqlSyntax.checkpoint(end);
                end++;
            }
            if (end>=text.length() || end==body && this==IBATIS) throw new SqlProblem(problem,at);
            return end+1;
        }
    }

    private final transient String sql;
    private final Dialect db;
    private final Templates templates;
    private final ParameterStyle parameters;
    private final boolean prepared;
    private final DialectProfile.Backslash backslash;
    private final boolean doubleQuotedText;
    private int pos;
    private transient String clientDelimiter;

    public SqlLexer(String sql, Dialect db, Templates templates) {
        this(sql,db,templates,null);
    }
    SqlLexer(String sql,Dialect db,Templates templates,ParameterStyle parameters) {
        this(sql,db,templates,parameters,false);
    }
    SqlLexer(String sql,Dialect db,Templates templates,ParameterStyle parameters,boolean prepared) {
        this(sql,db,templates,parameters,prepared,DialectProfile.Backslash.UNKNOWN,false);
    }
    /**
     * Reads prepared statement text with the supplied framework delimiters.
     * Driver escapes retain their physical coordinates.
     * @param sql original SQL
     * @param profile source dialect settings
     * @param templates framework marker grammar
     * @return lexer for physical JDBC slots
     */
    public static SqlLexer preparedTemplate(String sql,DialectProfile profile,Templates templates) {
        return new SqlLexer(sql,profile,templates,null,true);
    }

    public SqlLexer(String sql,DialectProfile profile,Templates templates) {
        this(sql,profile,templates,null,false);
    }
    SqlLexer(String sql,DialectProfile profile,Templates templates,ParameterStyle parameters,boolean prepared) {
        this(sql,profile==null?null:profile.dialect,templates,parameters,prepared,profile==null?null:profile.backslash,
                profile!=null && profile.doubleQuote==DialectProfile.DoubleQuote.STRING);
    }
    private SqlLexer(String sql,Dialect db,Templates templates,ParameterStyle parameters,boolean prepared,
                     DialectProfile.Backslash backslash,boolean doubleQuotedText) {
        if (sql==null || db==null || templates==null) throw new IllegalArgumentException("SQL_INPUT_REQUIRED");
        this.backslash=backslash;
        this.doubleQuotedText=doubleQuotedText;
        this.prepared=prepared;
        this.sql = sql;
        this.db = db;
        this.templates = templates;
        this.parameters=parameters;
    }

    private int boundaryTokens;
    /** Check successive physical marker positions without reparsing a block prefix. */
    public boolean blockBoundary(int start,int marker) throws SqlProblem {
        if (sql==null) throw new SqlProblem("SQL_INPUT_REQUIRED",0);
        if (start<0 || marker<start || marker>sql.length()) throw new SqlProblem("BLOCK_SQL_BOUNDARY_UNCERTAIN",0);
        if (pos<start) {
            pos=start;
            boundaryTokens=0;
        }
        while (pos<marker) {
            if (++boundaryTokens>TOKEN_LIMIT) throw new SqlProblem("TOKEN_LIMIT",pos);
            if ((boundaryTokens & 1023)==1) SqlSyntax.checkpoint(pos);
            next();
        }
        return pos==marker;
    }

    Token peekCode() throws SqlProblem {
        int saved=pos;
        try {
            for (int scanned=0;pos<sql.length();scanned++) {
                if (scanned>=TOKEN_LIMIT) throw new SqlProblem("TOKEN_LIMIT",pos);
                if ((scanned&1023)==0) SqlSyntax.checkpoint(pos);
                Token token=next();
                if (!token.trivia()) return token;
            }
            return null;
        } finally {
            pos=saved;
        }
    }

    int position() { return pos; }
    void resume(int offset, String delimiter) {
        pos = offset;
        clientDelimiter = delimiter;
    }

    Token next() throws SqlProblem {
        if (!hasNextToken()) throw new SqlProblem("SQL_TOKEN_EXPECTED",pos);
        int start = pos;
        Token.Kind kind = scan();
        if (pos<=start || pos>sql.length()) throw new IllegalStateException("SQL_LEXER_RANGE");
        // The lexer works in UTF-16 offsets. Even a non-grammar symbol must
        // remain one scalar for subsequent source mapping and diagnostics.
        if (kind==SYMBOL && pos==start+1 && Character.isHighSurrogate(sql.charAt(start)) &&
                pos<sql.length() && Character.isLowSurrogate(sql.charAt(pos))) pos++;
        // A two-character SQL operator or system-variable introducer can
        // consume the first character of an otherwise active custom marker.
        // Check only the operator suffix, never a quoted variable body.
        if (parameters!=null && kind==SYMBOL && pos==start+1 && pos<sql.length() &&
                db.operatorBoundary(sql.charAt(start),sql.charAt(pos))) requireOperatorBoundary(pos);
        if (parameters!=null && pos>start+1) {
            if (kind==VARIABLE && sql.startsWith("@@",start)) requireOperatorBoundary(start+1);
            else if ((kind==SYMBOL || kind==JDBC_OPERATOR) && sql.charAt(start)=='?' &&
                    sql.charAt(pos-1)=='&') requireOperatorBoundary(pos-1);
        }
        return new Token(kind, start, pos);
    }

    private void requireOperatorBoundary(int at) throws SqlProblem {
        if (parameters.starts(sql,at)) throw new SqlProblem("CUSTOM_PARAMETER_OPERATOR_CONFLICT",at);
    }

    /** Position-preserving input for read-only discovery. Never used to reconstruct a source file. */
    public static String discoveryView(String text,DialectProfile profile,boolean decoded) throws SqlProblem {
        return discoveryView(text,profile,decoded,false);
    }

    /** Read-only host inference may keep an ambiguous suffix. It must never rescan
     * earlier comments and string literals as if they were executable SQL. */
    public static String discoveryView(String text,DialectProfile profile,boolean decoded,boolean recover) throws SqlProblem {
        return discoveryView(text,profile,decoded,recover,null);
    }

    /** Optional diagnostics are relative to the same decoded input as the returned view. */
    public static String discoveryView(String text,DialectProfile profile,boolean decoded,boolean recover,
                                       java.util.function.Consumer<SqlProblem> issues) throws SqlProblem {
        if (text==null || profile==null) throw new SqlProblem("SQL_INPUT_REQUIRED",0);
        ActiveTokens cursor=new ActiveTokens(text,profile,Scan.ALL);
        char[] view=null;
        while (cursor.hasNext()) {
            Token token;
            try { token=cursor.next(); }
            catch (SqlProblem problem) {
                String code=problem.getMessage();
                problem.requireRetryable();
                if (!recover || "TOKEN_LIMIT".equals(code)) throw problem;
                if (code.startsWith("EXECUTABLE_COMMENT_")) {
                    if (issues==null) throw problem;
                    issues.accept(problem);
                    if (view==null) view=discoveryBuffer(text);
                    maskDiscovery(view,cursor.boundary,cursor.outer.pos);
                    cursor.resumeOuter();
                    continue;
                }
                if (cursor.active!=cursor.outer || "UNCLOSED_COMMENT".equals(code) || decoded && ("UNCLOSED_QUOTE".equals(code) ||
                        "UNCLOSED_DOLLAR_QUOTE".equals(code) || "UNCLOSED_Q_QUOTE".equals(code))) {
                    if (view==null) view=discoveryBuffer(text);
                    maskDiscovery(view,cursor.boundary,cursor.limit());
                }
                if (cursor.resumeOuter()) continue;
                break;
            }
            int start=token.span.start,end=token.span.end;
            if (decoded && (token.kind==STRING || token.kind==IDENTIFIER)) {
                start++;
                end--;
            } else if (decoded && (token.kind==BIND || token.kind==VARIABLE)) {
                // Preserve the marker for SELECT :x and SELECT @x shapes, but
                // never infer another statement from the parameter name.
                start++;
            } else if (token.kind!=HINT && !token.inactiveComment(text,profile)) continue;
            if (view==null) view=discoveryBuffer(text);
            maskDiscovery(view,start,end);
        }
        return view==null?text:new String(view);
    }

    private static char[] discoveryBuffer(String text) throws SqlProblem {
        SqlSyntax.checkedViewLength(text.length(),0);
        return text.toCharArray();
    }

    private static void maskDiscovery(char[] view,int start,int end) throws SqlProblem {
        for (int i=start;i<end;i++) {
            if ((i&4095)==0) SqlSyntax.checkpoint(i);
            if (view[i]!='\r' && view[i]!='\n') view[i]=' ';
        }
    }

    /** The framework replaces each line break or tab with one space. Compare server
     * token boundaries in lockstep without materializing either token stream. */
    public static void verifyLegacyWhitespace(String rendered,String normalized,DialectProfile profile) throws SqlProblem {
        if (rendered==null || normalized==null || profile==null) throw new SqlProblem("SQL_INPUT_REQUIRED",0);
        String issue="IBATIS_TEXT_NORMALIZATION_REQUIRED";
        if (rendered.length()!=normalized.length()) throw new SqlProblem(issue,0);
        // Token kinds and endpoints alone cannot detect an edited comment
        // body or a changed trailing delimiter. Check the allowed operation too.
        int end=0;
        boolean changed=false;
        for (int i=0;i<rendered.length();i++) {
            if ((i&4095)==0) SqlSyntax.checkpoint(i);
            char c=rendered.charAt(i);
            char expected=c=='\r' || c=='\n' || c=='\t'?' ':c;
            if (normalized.charAt(i)!=expected) throw new SqlProblem(issue,i);
            if (expected>' ') end=i+1;
            if (expected!=c) changed=true;
        }
        if (!changed) return;
        SqlLexer before=new SqlLexer(rendered,profile,Templates.IBATIS);
        SqlLexer after=new SqlLexer(normalized,profile,Templates.IBATIS);
        int tokens=0;
        while (before.position()<end) {
            int at=before.position();
            if (++tokens>TOKEN_LIMIT) throw new SqlProblem("TOKEN_LIMIT",at);
            if ((tokens & 1023)==1) SqlSyntax.checkpoint(at);
            Token original=before.next();
            Token candidate=after.next();
            if (original.kind!=candidate.kind || Math.min(end,before.position())!=Math.min(end,after.position()))
                throw new SqlProblem(issue,at);
            if (original.kind!=SPACE && original.kind!=COMMENT &&
                    !rendered.regionMatches(at,normalized,at,original.span.end-at))
                throw new SqlProblem(issue,at);
        }
    }

    /** First active question mark whose role can change between statement and prepared execution. */
    public static int firstJdbcMarker(String text,DialectProfile profile) throws SqlProblem {
        // An escaped operator is itself evidence of a different execution
        // contract when a literal is shared with an ordinary Statement.
        return marker(text,profile,1,Scan.JDBC);
    }

    /** Locate an ordinal in JDBC call syntax, skipping literals and inactive comments. */
    public static int jdbcMarker(String text,DialectProfile profile,int ordinal) throws SqlProblem {
        return marker(text,profile,ordinal,Scan.PREPARED);
    }

    private static int marker(String text,DialectProfile profile,int ordinal,Scan scan) throws SqlProblem {
        if (text==null || profile==null || ordinal<1) throw new SqlProblem("SQL_INPUT_REQUIRED",0);
        if (text.indexOf('?')<0) return -1;
        ActiveTokens cursor=new ActiveTokens(text,profile,scan);
        while (cursor.hasNext()) {
            Token token=cursor.next();
            if (scan==Scan.JDBC && token.kind==SYMBOL && text.startsWith("@?",token.span.start)
                    && token.span.end-token.span.start==2) return token.span.start+1;
            if (text.charAt(token.span.start)=='?' &&
                    (token.kind==QUESTION || token.kind==BIND || token.kind==SYMBOL) && --ordinal==0) return token.span.start;
        }
        return -1;
    }

    /** First named or numbered parameter in executable code. Anonymous
     * JDBC markers and operators are deliberately handled by their own consumers. */
    public static int firstExplicitBind(String text,DialectProfile profile) throws SqlProblem {
        if (text==null || profile==null) throw new SqlProblem("SQL_INPUT_REQUIRED",0);
        if (!mayContainBind(text)) return -1;
        ActiveTokens cursor=new ActiveTokens(text,profile,Scan.EXPLICIT);
        while (cursor.hasNext()) {
            Token token=cursor.next();
            if (token.kind==BIND) return token.span.start;
        }
        return -1;
    }

    private static boolean mayContainBind(String text) {
        return text.indexOf('?')>=0 || text.indexOf(':')>=0 || text.indexOf('$')>=0;
    }

    private enum Scan { ALL, JDBC, PREPARED, EXPLICIT }

    /** Read-only scans share one budget and translate inner tokens back to host coordinates.
     * Keep the guard visible to discovery while shielding quoted SQL inside its active body. */
    static final class ActiveTokens {
        ActiveTokens(String text,DialectProfile profile) { this(text,profile,Scan.ALL); }

        Token nextCode() throws SqlProblem {
            while (hasNext()) {
                Token token=next();
                if (!token.trivia() && token.kind!=HINT && token.kind!=EXECUTABLE_COMMENT) return token;
            }
            return null;
        }

        private final SqlLexer outer;
        private final DialectProfile profile;
        private final Scan mode;
        private SqlLexer active;
        private int base,count,boundary;

        private ActiveTokens(String text,DialectProfile profile,Scan mode) {
            active=outer=new SqlLexer(text,profile,Templates.NONE,null,mode==Scan.PREPARED);
            this.profile=profile;
            this.mode=mode;
        }

        boolean hasNext() {
            if (active.pos==active.sql.length()) resumeOuter();
            return active.pos<active.sql.length();
        }

        int limit() { return base+active.sql.length(); }

        boolean resumeOuter() {
            if (active==outer) return false;
            active=outer;
            base=0;
            return true;
        }

        Token next() throws SqlProblem {
            boundary=base+active.pos;
            Token token;
            try { token=active.checkedNext(count++); }
            catch (SqlProblem problem) { throw problem.atOffset(base+problem.offset); }
            if (active!=outer) {
                if (token.kind==EXECUTABLE_COMMENT)
                    throw new SqlProblem("EXECUTABLE_COMMENT_BOUNDARY_REQUIRED",boundary);
                return new Token(token.kind,boundary,base+token.span.end);
            }
            if (token.kind!=EXECUTABLE_COMMENT) return token;
            String raw=token.span.in(outer.sql);
            if ((mode==Scan.JDBC || mode==Scan.PREPARED) && raw.indexOf('?')<0 || mode==Scan.EXPLICIT && !mayContainBind(raw)) return token;
            DialectProfile.Execution state=profile.comment(raw);
            if (state==DialectProfile.Execution.INACTIVE) return token;
            if (state==DialectProfile.Execution.UNKNOWN)
                throw new SqlProblem("EXECUTABLE_COMMENT_PROFILE_REQUIRED",boundary);
            base=boundary+profile.executableBodyStart(raw,boundary);
            active=new SqlLexer(outer.sql.substring(base,token.span.end-2),profile,Templates.NONE,null,mode==Scan.PREPARED);
            return token;
        }
    }

    private Token checkedNext(int count) throws SqlProblem {
        if (count>=TOKEN_LIMIT) throw new SqlProblem("TOKEN_LIMIT",pos);
        if ((count&1023)==0) SqlSyntax.checkpoint(pos);
        return next();
    }

    /** Stream physical SQL tokens with their original byte ranges. The caller
     * can resolve line and column lazily using SourceDocument.location.
     * Container adapters must map decoded fragments to the owner first. */
    public static void scanDocument(io.utililabs.jsm.source.SourceDocument document,DialectProfile profile,
                                    Templates templates,java.util.function.BiConsumer<Token,io.utililabs.jsm.source.Span> sink)
            throws SqlProblem,java.nio.charset.CharacterCodingException {
        if (document==null || profile==null || templates==null || sink==null)
            throw new SqlProblem("SQL_INPUT_REQUIRED",0);
        SqlLexer lexer=new SqlLexer(document.text,profile,templates);
        io.utililabs.jsm.source.SourceDocument.ByteCursor coordinates=document.byteCursor();
        int count=0;
        while (lexer.pos<lexer.sql.length()) {
            Token token=lexer.checkedNext(count++);
            sink.accept(token,coordinates.range(token.span));
        }
    }

    /** Stream the physical template without materializing the entire token list. */
    public boolean hasNextToken() { return pos<sql.length(); }

    public Token nextToken() throws SqlProblem {
        if (!hasNextToken()) throw new SqlProblem("SQL_TOKEN_EXPECTED",pos);
        return checkedNext(boundaryTokens++);
    }

    // Fixed productions (one identifier, owner.name, ...) never need a
    // token list proportional to the size of a malformed embedded literal.
    List<Token> readExact(int count,String diagnostic) throws SqlProblem {
        if (count<0 || count>RETAINED_TOKENS) throw new SqlProblem(diagnostic,pos);
        List<Token> tokens=new ArrayList<>(Math.min(count,16));
        while (hasNextToken() && tokens.size()<count) tokens.add(nextToken());
        if (tokens.size()!=count || hasNextToken()) throw new SqlProblem(diagnostic,0);
        return tokens;
    }

    public List<Token> read() throws SqlProblem {
        List<Token> tokens = new ArrayList<>();
        while (hasNextToken()) {
            if (tokens.size()>=RETAINED_TOKENS) throw new SqlProblem("TOKEN_LIMIT",pos);
            tokens.add(nextToken());
        }
        return Collections.unmodifiableList(tokens);
    }

    // Client terminators and template openers can interrupt unquoted tokens.
    private char continuation() {
        if (clientDelimiter!=null && sql.startsWith(clientDelimiter,pos)) return '\0';
        char c=peek();
        return templates!=Templates.NONE && templates.marker(sql,pos)!=null ? '\0' : c;
    }

    private Token.Kind scan() throws SqlProblem {
        char c = sql.charAt(pos++);
        if (space(c)) {
            while (pos < sql.length() && space(peek())) { checkpoint(); pos++; }
            return SPACE;
        }
        if (c == '-' && peek() == '-' && db.dashComment(sql,pos+1)) {
            boolean hint = db.has(LINE_HINT) && sql.startsWith("-+", pos);
            lineComment();
            return hint ? HINT : COMMENT;
        }
        if (c == '/' && peek() == '*') return blockComment();
        Token.Kind marker=templates.marker(sql,pos-1);
        if (marker!=null) {
            pos=templates.end(sql,pos-1,marker);
            return marker;
        }
        if (c == '#' && db.hashComments()) return lineComment();
        if (parameters!=null) {
            int start=pos-1;
            boolean escaped=c=='\\' && parameters.escaped(sql,start);
            if (escaped || parameters.starts(sql,start)) {
                pos=parameters.end(sql,start,escaped);
                parameters.checkDelimiter(sql,start,pos,clientDelimiter);
                return escaped?CUSTOM_ESCAPED:parameters.substitution()?CUSTOM_SUBSTITUTION:CUSTOM_BIND;
            }
        }
        if ((c=='U' || c=='u') && db.has(UNICODE_QUOTE) && peek()=='&' && pos+1<sql.length()) {
            char quote=sql.charAt(pos+1);
            if (quote=='"' || quote=='\'') {
                // U& uses doubled delimiters. Session validity belongs
                // to the statement, not the following script boundary.
                pos+=2;
                quoted(quote,false,false);
                return quote=='\''?STRING:IDENTIFIER;
            }
        }
        boolean national=(c=='n' || c=='N') && (peek()=='q' || peek()=='Q');
        if (db.qQuotes() && (national || c=='q' || c=='Q') && sql.startsWith("'",national?pos+1:pos)) {
            int start=pos-1;
            if (db.has(Q_LITERAL_REVIEW)) throw new SqlProblem("TIBERO_LITERAL_PROFILE_REQUIRED",start);
            if (national) pos++;
            return qQuote(start);
        }
        if ((c == 'N' || c == 'n') && peek() == '\'') {
            pos++;
            return quoted('\'', false, true);
        }
        if ((c == 'E' || c == 'e') && db.has(ESCAPE_STRING) && peek() == '\'') {
            pos++;
            return quoted('\'', true, true);
        }
        if (c == '\'') return quoted(c, false, true);
        if (c == '"') return quoted(c, false, doubleQuotedText);
        if (c == db.identifierOpen) return quoted(db.identifierClose, false, false);
        if (c == '$' && db.has(DOLLAR_STRING)) {
            if (digit(peek())) {
                while (digit(peek())) { checkpoint(); pos++; }
                return BIND;
            }
            int tag = pos;
            if (wordStart(peek())) {
                while (wordStart(peek()) || digit(peek())) { checkpoint(); pos++; }
            }
            if (peek() == '$') {
                int start=tag-1,width=++pos-start;
                // A tag cannot contain '$'. Each failed comparison stops before the next candidate.
                while (pos<=sql.length()-width) {
                    checkpoint();
                    if (peek()=='$' && sql.regionMatches(pos,sql,start,width)) {
                        pos+=width;
                        return STRING;
                    }
                    pos++;
                }
                throw new SqlProblem("UNCLOSED_DOLLAR_QUOTE",start);
            }
            pos = tag;
        }
        if (wordStart(c)) {
            char part;
            while (wordStart(part=continuation()) || digit(part) || part=='$' || part=='#' && db.has(HASH_IN_NAME)) {
                checkpoint();
                pos++;
            }
            return WORD;
        }
        if (digit(c) || (c == '.' && digit(continuation()))) {
            while (digit(continuation())) { checkpoint(); pos++; }
            if (c != '.' && continuation() == '.' && !sql.startsWith("..", pos)) {
                pos++;
                while (digit(continuation())) { checkpoint(); pos++; }
            }
            if (continuation() == 'e' || continuation() == 'E') {
                int save = pos++;
                if (continuation() == '+' || continuation() == '-') pos++;
                if (digit(continuation())) while (digit(continuation())) { checkpoint(); pos++; }
                else pos = save;
            }
            return NUMBER;
        }
        if (c == ':' && continuation() == ':') {
            pos++;
            return SYMBOL;
        }
        if (c == ':' && (parameterLetter(continuation()) || digit(continuation()))) {
            while (parameterLetter(continuation()) || digit(continuation())) { checkpoint(); pos++; }
            return BIND;
        }
        if (c=='@' && db.has(JSON_QUESTION_OPERATOR) && continuation()=='?') {
            // SQL @? occupies a single operator span. In a prepared
            // statement only the escaped pair belongs to this operator.
            pos++;
            if (!prepared) return SYMBOL;
            if (continuation()=='?') {
                pos++;
                return JDBC_OPERATOR;
            }
            pos--;
            return SYMBOL;
        }
        if (c=='?' && db.has(JSON_QUESTION_OPERATOR)) {
            if (prepared) {
                if (continuation()!='?') return QUESTION;
                pos++;
                if (continuation()=='|' || continuation()=='&') pos++;
                return JDBC_OPERATOR;
            }
            if (continuation()=='|' || continuation()=='&') {
                pos++;
                return SYMBOL;
            }
        }
        if (c == '?') {
            if (!digit(continuation())) return QUESTION;
            while (digit(continuation())) { checkpoint(); pos++; }
            return BIND;
        }
        if (c == '@' && db.has(AT_VARIABLE)) {
            boolean system=continuation()=='@';
            if (system) pos++;
            boolean user=!system && db.has(QUOTED_USER_VARIABLE);
            char quote=continuation();
            if (user && (quote=='\'' || quote=='"' || quote==db.identifierOpen)) {
                pos++;
                quoted(quote,false,quote=='\'');
                return VARIABLE;
            }
            char part;
            while (wordStart(part=continuation()) || digit(part) || part=='$' || user && part=='.') {
                checkpoint();
                pos++;
            }
            return VARIABLE;
        }
        return SYMBOL;
    }

    private Token.Kind blockComment() throws SqlProblem {
        int start = pos - 1;
        pos++;
        Token.Kind kind = COMMENT;
        if (db.has(BLOCK_HINT) && peek() == '+') kind = HINT;
        if ((db.has(VERSION_COMMENT) && peek() == '!') ||
                (db.has(MARIA_COMMENT) && sql.startsWith("M!", pos))) kind = EXECUTABLE_COMMENT;
        int depth = 1;
        while (pos < sql.length()) {
            checkpoint();
            if (sql.startsWith("*/", pos)) {
                pos += 2;
                if (--depth == 0) return kind;
            } else if (db.nestedComments() && sql.startsWith("/*", pos)) {
                pos += 2;
                depth++;
            } else pos++;
        }
        throw new SqlProblem("UNCLOSED_COMMENT", start);
    }

    private Token.Kind lineComment() throws SqlProblem {
        // Both server scanners stop at LF (MY_LEX_COMMENT). Keep a CRLF
        // pair together as trivia. A bare CR inside the payload is not a boundary.
        while (pos<sql.length() && peek()!='\n') {
            if (peek()=='\r' && (!db.has(LF_LINE_COMMENT) || pos+1==sql.length() || sql.charAt(pos+1)=='\n')) break;
            checkpoint();
            pos++;
        }
        return COMMENT;
    }

    private Token.Kind qQuote(int start) throws SqlProblem {
        pos++;
        if (pos==sql.length() || space(peek())) throw new SqlProblem("INVALID_Q_QUOTE",start);
        int open=sql.codePointAt(pos);
        if (open>=Character.MIN_SURROGATE && open<=Character.MAX_SURROGATE)
            throw new SqlProblem("INVALID_Q_QUOTE",start);
        pos+=Character.charCount(open);
        int paired="([{<".indexOf(open);
        int close=paired<0?open:")]}>".charAt(paired);
        String end=new String(Character.toChars(close))+"'";
        while (pos<sql.length()) {
            checkpoint();
            if (sql.startsWith(end,pos)) {
                pos+=end.length();
                return STRING;
            }
            pos++;
        }
        throw new SqlProblem("UNCLOSED_Q_QUOTE",start);
    }

    // Quoted pairs, escaped characters and nested comment delimiters can
    // skip an exact multiple of 4096 indefinitely. A rewind starts a new scan.
    private int lastCheckpoint;
    private void checkpoint() throws SqlProblem {
        if (pos<lastCheckpoint || pos-lastCheckpoint>=4096) {
            SqlSyntax.checkpoint(pos);
            lastCheckpoint=pos;
        }
    }

    private Token.Kind quoted(char close, boolean escaped, boolean literal) throws SqlProblem {
        int start = pos - 1;
        while (pos < sql.length()) {
            checkpoint();
            char c = sql.charAt(pos++);
            if (c == close) {
                if (peek() != close) return literal ? STRING : IDENTIFIER;
                pos++;
            } else if (c == '\\') {
                if (literal && !escaped && backslash==DialectProfile.Backslash.LITERAL) continue;
                if ((escaped || literal && backslash==DialectProfile.Backslash.ESCAPE) && pos < sql.length()) pos++;
                else if (db.has(BACKSLASH_MODE) || (literal && db.has(ESCAPE_STRING) && !escaped)) {
                    throw new SqlProblem("ESCAPE_SESSION_REQUIRED", pos - 1);
                }
            }
        }
        throw new SqlProblem("UNCLOSED_QUOTE", start);
    }

    private char peek() { return pos < sql.length() ? sql.charAt(pos) : '\0'; }
    private static boolean digit(char c) { return c >= '0' && c <= '9'; }
    private static boolean parameterLetter(char c) { return c=='_' || Character.isLetter(c); }
    private boolean wordStart(char c) {
        return parameterLetter(c) || c>=128 && db.has(NON_ASCII_IDENTIFIERS);
    }
    private static boolean space(char c) { return c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\f'; }
}
