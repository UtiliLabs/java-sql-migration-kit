package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Client directives have their own spans and never become SQL statements. */
public final class ScriptLayout {
    public enum Kind { SQL, TRIVIA, TERMINATOR, BATCH, CLIENT_COMMAND, ROUTINE }

    public static final class Unit {
        public final Kind kind;
        public final Span span;
        /** First executable token for diagnostics. The full span still owns leading trivia. */
        public final int diagnosticOffset;
        final String keyword;
        final Span atomicSql;
        final int nesting,nestingOffset,transactionOffset,limitOffset;
        final String transactionContract;
        final boolean changesProfile,changesTransaction,conditional;
        final boolean endsWithCommentCr;
        Unit(Kind kind,int start,int end) { this(kind,start,end,"",null,false); }
        Unit(Kind kind,int start,int end,String keyword,Span atomicSql,boolean changesProfile) {
            this(kind,start,end,keyword,atomicSql,changesProfile,false);
        }
        Unit(Kind kind,int start,int end,String keyword,Span atomicSql,boolean changesProfile,boolean changesTransaction) {
            this(kind,start,end,keyword,atomicSql,changesProfile,changesTransaction,false,0,0,"",0,-1,start,false);
        }
        Unit(Kind kind,int start,int end,String keyword,Span atomicSql,boolean changesProfile,boolean changesTransaction,
             boolean conditional,int nesting,int nestingOffset,String transactionContract,int transactionOffset,int limitOffset,
             int firstActive,boolean endsWithCommentCr) {
            this.endsWithCommentCr=endsWithCommentCr;
            this.diagnosticOffset=firstActive>=start && firstActive<end?firstActive:start;
            this.limitOffset=limitOffset;
            this.transactionContract=transactionContract;
            this.transactionOffset=transactionOffset;
            this.nesting=nesting;
            this.nestingOffset=nestingOffset;
            this.conditional=conditional;
            this.changesTransaction=changesTransaction;
            this.atomicSql=atomicSql;
            this.changesProfile=changesProfile;
            this.kind=kind; this.span=new Span(start,end); this.keyword=keyword;
        }
    }

    private static final Pattern DELIMITER = Pattern.compile("(?:(?i)DELIMITER|\\\\d)[ \\t]+([^\\s]+)[ \\t]*");
    private static final Set<String> SQLPLUS = new HashSet<>(Arrays.asList("REM","REMARK","PROMPT","SPOOL","WHENEVER","SET","START","DEFINE","UNDEFINE","COLUMN","ACCEPT","CONNECT","EXIT"));
    private static final Set<String> ORACLE_COMMANDS=new HashSet<>(Arrays.asList(
            "ARCHIVE","ATTRIBUTE","BREAK","BTITLE","CLEAR","COMPUTE","COPY","DESCRIBE","DESC",
            "DISCONNECT","HOST","PAUSE","PRINT","REPFOOTER","REPHEADER","RUN","SHOW","TIMING",
            "TTITLE","VARIABLE","VAR","XQUERY","QUIT"));
    // SQL*Plus accepts every prefix from the documented minimum to the
    // full spelling. Do not transfer its abbreviations to tbSQL.
    private static final Map<String,String> ORACLE_PREFIXES=commandPrefixes(
            "ACC[ept]","CL[ear]","COL[umn]","CONN[ect]","DEF[ine]","DESC[ribe]","DISC[onnect]",
            "HO[st]","PAU[se]","PRO[mpt]","REM[ark]","SHO[w]","SPO[ol]","STA[rt]","UNDEF[ine]","VAR[iable]");

    private static Map<String,String> commandPrefixes(String... forms) {
        Map<String,String> names=new HashMap<>();
        for (String form:forms) {
            int minimum=form.indexOf('[');
            String full=Token.keyword(form.substring(0,minimum)+form.substring(minimum+1,form.length()-1));
            for (int length=minimum;length<full.length();length++)
                names.put(full.substring(0,length),full);
        }
        return Collections.unmodifiableMap(names);
    }

    private static String commandName(Dialect db,String word) {
        return db.has(Dialect.Feature.SQLPLUS_COMMANDS)?ORACLE_PREFIXES.getOrDefault(word,word):word;
    }

    private static final Set<String> SQLCMD=new HashSet<>(Arrays.asList("SETVAR","CONNECT","R","OUT","ERROR",
            "PERFTRACE","ON","LIST","LISTVAR","RESET","EXIT","QUIT","SERVERLIST","HELP","ED","XML"));
    private static final Set<String> ROUTINES = new HashSet<>(Arrays.asList("PROCEDURE","FUNCTION","TRIGGER","PACKAGE","TYPE"));
    private final transient String sql;
    private final Dialect dialect;
    private final DialectProfile profile;
    private final List<Unit> units = new ArrayList<>();
    private int start,firstActive=-1,commentCr=-1;
    private boolean hasCode,copyInput;
    private final Deque<Boolean> conditionalElse=new ArrayDeque<>();
    private static final Set<String> STARTERS=new HashSet<>(Arrays.asList("SELECT","WITH","INSERT","UPDATE","DELETE",
            "MERGE","REPLACE","VALUES","CREATE","ALTER","DROP","TRUNCATE","COMMENT","DECLARE","CALL","EXEC",
            "EXECUTE","SET","LOCK","UNLOCK",
            "GRANT","REVOKE","EXPLAIN","COPY","DO","PREPARE","DEALLOCATE"));

    /** Check the leading word against both server grammar and client commands. */
    public static boolean reservedHead(String word,DialectProfile profile) {
        return word==null || word.isEmpty() || profile==null ||
                IdentifierRules.requiresQuotes(word,profile.dialect,profile,IdentifierRules.Position.NAME) ||
                looksLikeScript(word,profile.dialect);
    }

    // Client and structural keywords are bounded. A long identifier
    // remains a word but must never allocate a second full-size string.
    private static String structuralWord(Token token,String text) {
        if (token.kind!=Token.Kind.WORD) return "";
        return token.span.end-token.span.start>32?"<identifier>":Token.keyword(token.span.in(text));
    }

    /** Identifies candidates by their first active token. Complete parsing and source coverage are still required. */
    public static boolean looksLikeScript(String text,Dialect dialect) {
        if (text==null || text.isEmpty() || dialect==null) return false;
        SqlEngine.checkAnalysisCancellation();
        SqlLexer lexer=new SqlLexer(text,dialect,SqlLexer.Templates.NONE);
        try {
            int scanned=0;
            while (lexer.position()<text.length()) {
                if ((++scanned&1023)==0) SqlEngine.checkAnalysisCancellation();
                Token first=lexer.next();
                if (first.trivia() || first.kind==Token.Kind.HINT) continue;
                if (first.kind==Token.Kind.EXECUTABLE_COMMENT) return true;
                int pos=first.span.start;
                String word=structuralWord(first,text);
                if (clientRole(dialect,text,pos,commandName(dialect,word))!=ClientRole.NONE) return true;
                if (first.span.end==pos+1 && (text.charAt(pos)==';' || text.charAt(pos)=='(')) continue;
                if (first.kind!=Token.Kind.WORD) return false;
                return STARTERS.contains(word) || TransactionCommand.recognizes(word,dialect) ||
                        TransactionCommand.databaseContext(word,dialect);
            }
        } catch (SqlProblem unresolved) {
            if ("CANCELLED".equals(unresolved.getMessage())) throw new java.util.concurrent.CancellationException();
            return false;
        }
        return false;
    }
    private static final Set<String> NON_ROUTINES=new HashSet<>(Arrays.asList("TABLE","VIEW","INDEX","SEQUENCE",
            "DATABASE","SCHEMA","USER","ROLE","SYNONYM","DOMAIN","EXTENSION","POLICY","TABLESPACE"));
    private boolean create;
    private String routine="";
    private boolean terminatedBody,afterAs,statementStart,atomicEnd;
    private int atomicLevel;
    private int atomicStart=-1,atomicStop=-1;
    private String language="";
    private int depth,peak,peakAt;

    // Track lexical nesting iteratively. A resource violation with a known
    // boundary belongs to the statement, not to the rest of the file.
    private void observeDepth(int pos) {
        int value=depth+atomicLevel+conditionalElse.size()+(block==null?0:block.stack.size());
        if (value>peak) {
            peak=value;
            peakAt=pos;
        }
    }
    private transient String previous="";
    private transient String keyword="";
    private transient String terminator = ";";
    private ServerBlock block;

    // Only propose boundaries here. Both statements and the reconstructed target
    // batch must verify before a zero-width separator can become a physical edit.
    private BatchBody batchBody=BatchBody.OTHER;
    private enum BatchBody {
        OTHER, CTE, INSERT_SOURCE, UPDATE_TARGET, QUERY, WRITE, SESSION;

        boolean separates(String word,String previous) {
            if (this!=QUERY && this!=WRITE && this!=SESSION) return false;
            // UPDATE_TARGET consumes its assignment SET before becoming WRITE.
            // A later session command must not disappear into the preceding query.
            if (word.equals("SET") || word.equals("USE") || word.equals("MERGE")) return true;
            if (previous.equals("UNION") || previous.equals("INTERSECT") || previous.equals("EXCEPT") ||
                    previous.equals("ALL") || previous.equals("DISTINCT") || previous.equals("FOR")) return false;
            return word.equals("SELECT") || word.equals("INSERT") || word.equals("UPDATE") || word.equals("DELETE");
        }

        BatchBody accept(String word,boolean first,boolean followsBody) {
            if (first && word.equals("WITH")) return CTE;
            if (first && (word.equals("SET") || word.equals("USE"))) return SESSION;
            if (first || this==CTE && followsBody) {
                switch (word) {
                    case "SELECT": return QUERY;
                    case "UPDATE": return UPDATE_TARGET;
                    case "DELETE": return WRITE;
                    case "INSERT": return INSERT_SOURCE;
                    case "MERGE": return OTHER;
                    default: return this;
                }
            }
            if (this==UPDATE_TARGET && word.equals("SET")) return WRITE;
            if (this==INSERT_SOURCE) {
                if (word.equals("SELECT")) return QUERY;
                if (word.equals("VALUES")) return WRITE;
                if (word.equals("EXEC") || word.equals("EXECUTE")) return OTHER;
            }
            return this;
        }
    }

    // Delimit only standalone T-SQL blocks. A procedure continues to own its batch.
    private static final class ServerBlock {
        private enum Scope { BLOCK, CASE, TRY, CATCH }
        private final Deque<Scope> stack=new ArrayDeque<>();
        private boolean begin=true,expectHandler,expectCatch,ambiguous;
        private Scope closing;

        boolean accept(String word) {
            if (ambiguous) return false;
            if (closing!=null) {
                if (!word.equals(closing.name())) ambiguous=true;
                expectHandler=closing==Scope.TRY;
                closing=null;
                return !ambiguous && !expectHandler && stack.isEmpty();
            }
            if (expectHandler) {
                if (!word.equals("BEGIN")) ambiguous=true;
                expectHandler=false;
                expectCatch=true;
                return false;
            }
            if (expectCatch) {
                if (!word.equals("CATCH")) ambiguous=true;
                stack.push(Scope.CATCH);
                expectCatch=false;
                return false;
            }
            if (begin) {
                begin=false;
                if (word.equals("TRY")) { stack.push(Scope.TRY); return false; }
                if (word.equals("CATCH") || word.equals("DIALOG") || word.equals("CONVERSATION") ||
                        word.equals("ATOMIC")) { ambiguous=true; return false; }
                if (!transaction(word)) stack.push(Scope.BLOCK);
            }
            if (stack.isEmpty()) { ambiguous=true; return false; }
            if (word.equals("BEGIN")) begin=true;
            else if (word.equals("CASE")) stack.push(Scope.CASE);
            else if (word.equals("END")) {
                Scope scope=stack.pop();
                if (scope==Scope.TRY || scope==Scope.CATCH) closing=scope;
                else if (scope==Scope.BLOCK && stack.isEmpty()) return true;
            }
            return false;
        }

        static boolean transaction(String word) {
            return word.equals("TRANSACTION") || word.equals("TRAN") || word.equals("DISTRIBUTED");
        }
    }

    private ScriptLayout(String sql, DialectProfile profile) { this.sql = sql; this.profile=profile; this.dialect = profile.dialect; }

    public static List<Unit> split(String sql, Dialect dialect) throws SqlProblem {
        if (dialect==null) throw new SqlProblem("SQL_INPUT_REQUIRED",0);
        return split(sql,new DialectProfile(dialect,null));
    }

    public static List<Unit> split(String sql, DialectProfile profile) throws SqlProblem {
        return split(sql,profile,null);
    }

    static List<Unit> split(String sql,DialectProfile profile,ParameterStyle parameters) throws SqlProblem {
        if (sql==null || profile==null) throw new SqlProblem("SQL_INPUT_REQUIRED",0);
        ScriptLayout script=inspect(sql,profile,parameters);
        if (script.failure!=null) throw script.failure;
        for (Unit unit:script.units) if (unit.limitOffset>=0)
            throw new SqlProblem("TOKEN_LIMIT",unit.span.start+unit.limitOffset);
        return script.completed();
    }

    static List<Unit> splitCandidate(String source,String candidate,DialectProfile target,ParameterStyle parameters,
                                     List<io.utililabs.jsm.source.TextEdit> edits) throws SqlProblem {
        try { return split(candidate,target,parameters); }
        catch (SqlProblem failure) { throw SqlVerifier.rejectedTarget(failure,source,candidate,edits,null); }
    }

    private transient SqlProblem failure;
    private boolean sqlcmdScript;
    SqlProblem failure() { return failure; }
    List<Unit> completed() { return Collections.unmodifiableList(units); }

    // A lexical error invalidates the unclosed suffix, never a previously consumed delimiter.
    static ScriptLayout inspect(String sql,DialectProfile profile,ParameterStyle parameters) throws SqlProblem {
        return inspect(sql,profile,parameters,null);
    }

    static ScriptLayout inspect(String sql,DialectProfile profile,ParameterStyle parameters,Dialect target) throws SqlProblem {
        if (sql==null || profile==null) throw new SqlProblem("SQL_INPUT_REQUIRED",0);
        ScriptLayout script=new ScriptLayout(sql,profile);
        try { script.scan(parameters,target); }
        catch (SqlProblem problem) {
            problem.requireRetryable();
            script.failure=problem;
        }
        if (script.sqlcmdScript) {
            // Client interpolation precedes server lexing. A value can change
            // quotes, comment boundaries or even the number of statements.
            // Keep only complete physical units preceding the affected unit.
            int marker=sql.indexOf("$(");
            if (marker>=0 && (script.failure==null || marker<script.failure.offset)) {
                script.failure=new SqlProblem("CLIENT_VARIABLE_CONTEXT_REQUIRED",marker,"SQLCMD",
                        "SQLCMD_SUBSTITUTION \u2192 SQL_BOUNDARY");
                while (!script.units.isEmpty() && script.units.get(script.units.size()-1).span.end>marker)
                    script.units.remove(script.units.size()-1);
            }
        }
        return script;
    }

    private int tokensRead,limitAt=-1;

    // The lexer need only retain unit spans. After a large statement crosses
    // its parsing limit, allow one bounded scan window to find a real separator.
    // Never guess a terminator or pass the oversized slice to a semantic reader.
    private void account(int pos) throws SqlProblem {
        if (units.size()>=SqlLexer.TOKEN_LIMIT) throw new SqlProblem("TOKEN_LIMIT",pos);
        if (++tokensRead>SqlLexer.TOKEN_LIMIT) {
            if (limitAt<0) limitAt=pos;
            if (tokensRead>2*SqlLexer.TOKEN_LIMIT) throw new SqlProblem("TOKEN_LIMIT",limitAt);
        }
        if (tokensRead==1 || (tokensRead & 1023)==0) SqlSyntax.checkpoint(pos);
    }

    private TransactionCommand.SessionEffects settings;
    private String sessionChange;
    private boolean changesProfile,changesTransaction;

    // The first physical token can be an empty conditional comment or a
    // misplaced hint. Only executable code consumes the session command head.
    private boolean modeHead=true;
    private int transactionAt=-1;
    private void modeToken(Token part,String text,int base) {
        if (part.trivia() || part.kind==Token.Kind.HINT) return;
        if (modeHead || settings!=null) setting(part,text);
        if (transactionAt<0 && settings!=null && settings.transaction()) transactionAt=base+part.span.start;
        modeHead=false;
    }

    private void inspectMode(Token token,ParameterStyle parameters) throws SqlProblem {
        if (!hasCode) {
            if (sessionChange!=null) throw new SqlProblem(sessionChange,token.span.start);
            settings=null;
        }
        if (token.kind!=Token.Kind.EXECUTABLE_COMMENT) {
            modeToken(token,sql,0);
            return;
        }
        // An unknown version gate cannot establish an unchanged session. The
        // outer scanner has already skipped provably inactive bodies.
        String raw=token.span.in(sql);
        int prefix=profile.commentPrefix(raw);
        if (prefix>=raw.length()-2) return;
        String body=raw.substring(prefix,raw.length()-2);
        int offset=token.span.start+prefix;
        SqlLexer inner=new SqlLexer(body,profile,SqlLexer.Templates.NONE,parameters,false);
        boolean uncertain=profile.comment(raw)==DialectProfile.Execution.UNKNOWN;
        boolean optionalHead=modeHead && uncertain;
        TransactionCommand.SessionEffects before=settings;
        boolean awaiting=before!=null && before.awaitingName();
        int nesting=before==null?0:before.assignmentDepth();
        while (inner.position()<body.length()) {
            account(offset+inner.position());
            try {
                Token part=inner.next();
                modeToken(part,body,offset);
            }
            catch (SqlProblem problem) { throw problem.atOffset(offset+problem.offset); }
        }
        if (optionalHead && settings==null) modeHead=true;
        if (uncertain && settings!=null && sessionChange==null &&
                (before!=settings || awaiting!=settings.awaitingName() || nesting!=settings.assignmentDepth())) {
            // Both interpretations must agree on the following target. Keep
            // earlier statements, but do not lex a suffix under a guessed mode.
            sessionChange="EXECUTABLE_COMMENT_PROFILE_REQUIRED";
        }
    }

    private void setting(Token token,String text) {
        if (settings==null) {
            if (token.kind!=Token.Kind.WORD) return;
            String head=structuralWord(token,text);
            switch (head) {
                case "SET": case "LOCK": case "UNLOCK": case "USE": case "ALTER":
                case "RESET": case "DISCARD": break;
                default: return;
            }
            settings=new TransactionCommand.SessionEffects(head,dialect);
        } else settings.accept(token,text);
        changesTransaction|=settings.transaction();
        switch (settings.effect()) {
            case PROFILE: changesProfile=true; break;
            case SQL_MODE:
                changesTransaction=true;
                sessionChange="SQL_MODE_SESSION_CHANGE";
                break;
            default: break;
        }
        if (settings.lexical() && sessionChange==null && dialect.has(Dialect.Feature.SQL_MODE))
            sessionChange="SESSION_PROFILE_CHANGE";
    }

    private void scan(ParameterStyle parameters,Dialect target) throws SqlProblem {
        if (sql.isEmpty()) SqlSyntax.checkpoint(0);
        SqlLexer lexer=new SqlLexer(sql,profile,SqlLexer.Templates.NONE,parameters,false);
        int lastEscape=profile.backslash==DialectProfile.Backslash.UNKNOWN?-1:sql.lastIndexOf('\\');
        boolean pgSettingCall=false,pgObjectTarget=false,pgObjectPart=false,pgEscape=false;
        Token pgName=null;
        int lastCode=-1;
        boolean modeSensitive=dialect.has(Dialect.Feature.SQL_MODE);
        while (lexer.position() < sql.length()) {
            int pos = lexer.position();
            account(pos);
            char c = sql.charAt(pos);
            boolean inline=c=='\\' && (dialect.has(Dialect.Feature.PSQL_COMMANDS) ||
                    clientSend(dialect,sql,pos) || shortQuit(dialect,sql,pos) || clientSessionCommand(dialect,sql,pos,""));
            boolean batch=dialect.has(Dialect.Feature.SQLCMD_BATCH) && sql.regionMatches(true,pos,"GO",0,2);
            if ((inline || batch || Character.isLetter(c) || c=='/' || c=='@' || c==':' || c=='!' || c=='\\') &&
                    (inline || firstOnLine(pos) || batch && noCodeOnLine(lastCode,pos))) {
                int end = clientLine(pos,parameters);
                if (end > pos) {
                    lastCode=end-1;
                    lexer.resume(end, terminator);
                    continue;
                }
            }
            if ((routine.isEmpty() || terminatedBody || !";".equals(terminator)) && sql.startsWith(terminator, pos)) {
                if (parameters!=null && !";".equals(terminator)) {
                    for (int i=pos;i<pos+terminator.length();i++)
                        if (parameters.starts(sql,i) || parameters.escaped(sql,i))
                            throw new SqlProblem("CUSTOM_PARAMETER_DELIMITER_CONFLICT",i);
                }
                boolean data=copyInput;
                cut(pos);
                start = pos + terminator.length();
                lastCode=start-1;
                units.add(new Unit(Kind.TERMINATOR, pos, start));
                if (data) {
                    start=copyAfterHeader(start);
                    lastCode=start-1;
                }
                lexer.resume(start, terminator);
                continue;
            }
            Token token = lexer.next();
            if (token.kind==Token.Kind.SPACE) continue;
            if (token.inactiveComment(sql,profile)) {
                // A terminator immediately after CR is outside the standalone
                // parser's slice. Retain that boundary without a second lex.
                int end=token.span.end;
                if (end<sql.length() && sql.charAt(end)=='\r' && !sql.startsWith("/*",token.span.start))
                    commentCr=end;
                continue;
            }
            if (modeSensitive) {
                inspectMode(token,parameters);
                if (sessionChange!=null && pos<lastEscape)
                    throw new SqlProblem("STRING_ESCAPE_SESSION_CHANGE",pos);
            }
            String word=structuralWord(token,sql);
            if (dialect.has(Dialect.Feature.SET_CONFIG_CALL)) {
                // UESCAPE belongs to the preceding Unicode name, even
                // across comments. Do not lose a qualified object owner.
                if (hasCode && pgName!=null && !pgEscape && word.equals("UESCAPE")) {
                    pgEscape=true;
                    lastCode=token.span.end-1;
                    continue;
                }
                if (hasCode && pgName!=null && !pgEscape && !pgObjectPart && c=='(')
                    pgSettingCall=IdentifierRules.unicodeNameEquals(sql,pgName,'\\',"set_config");
                if (hasCode && pgName!=null && pgEscape && token.kind==Token.Kind.STRING) {
                    boolean plain=token.span.end-pos==3 && c=='\'';
                    pgSettingCall=!pgObjectPart && (!plain ||
                            IdentifierRules.unicodeNameEquals(sql,pgName,sql.charAt(pos+1),"set_config"));
                    pgName=null;
                    pgEscape=false;
                    lastCode=token.span.end-1;
                    continue;
                }
                pgEscape=false;
                pgName=token.kind==Token.Kind.IDENTIFIER && (c=='U' || c=='u')?token:null;
                // The function can be nested in a data expression. A column
                // with the same identifier or a quoted literal has no effect.
                if (hasCode && pgSettingCall && c=='(' && routine.isEmpty()) {
                    changesProfile=true;
                    if (pos<lastEscape) throw new SqlProblem("STRING_ESCAPE_SESSION_CHANGE",pos);
                }
                // A qualified INSERT column list or a routine declaration
                // is not a function invocation.
                boolean identifier=token.kind==Token.Kind.IDENTIFIER || token.kind==Token.Kind.WORD;
                boolean objectName=hasCode && pgObjectTarget && identifier;
                pgSettingCall=hasCode && !objectName && ("SET_CONFIG".equals(word) ||
                        token.kind==Token.Kind.IDENTIFIER && token.span.end-pos==12 &&
                                sql.startsWith("\"set_config\"",pos));
                pgObjectTarget=hasCode && pgObjectPart && c=='.' ||
                        objectName && ("ONLY".equals(word) || "IF".equals(word) || "NOT".equals(word) || "EXISTS".equals(word)) ||
                        "INTO".equals(word) || "TABLE".equals(word) || "FUNCTION".equals(word) ||
                        "PROCEDURE".equals(word) || "AS".equals(word);
                pgObjectPart=objectName;
            }
            if (dialect.has(Dialect.Feature.TSQL_BATCH_BODY) && depth==0 && !word.isEmpty()) {
                // Only the outer END (or the paired END CATCH) can release a
                // subsequent statement. Keep an unfinished routine opaque.
                boolean closedBlock=block!=null && terminatedBody &&
                        (STARTERS.contains(word) || word.equals("BEGIN") || word.equals("USE"));
                if (closedBlock || routine.isEmpty() && batchBody.separates(word,previous) &&
                        (!word.equals("MERGE") || mergeStatement(lexer))) {
                    int boundary=lastCode+1;
                    cut(boundary);
                    units.add(new Unit(Kind.TERMINATOR,boundary,boundary));
                    start=boundary;
                }
                if (routine.isEmpty())
                    batchBody=batchBody.accept(word,!hasCode,lastCode>=start && sql.charAt(lastCode)==')');
            }
            lastCode=token.span.end-1;
            if (!modeSensitive && (!hasCode || settings!=null && settings.readsTarget())) {
                setting(token,sql);
                if (settings!=null && settings.lexical() && pos<lastEscape)
                    throw new SqlProblem("STRING_ESCAPE_SESSION_CHANGE",pos);
            }
            if (!hasCode) {
                keyword=word;
                create=word.equals("CREATE") || word.equals("ALTER");
                if (dialect.has(Dialect.Feature.PL_BLOCK) && (word.equals("BEGIN") || word.equals("DECLARE")) ||
                        dialect.has(Dialect.Feature.PG_ROUTINE_BODY) && word.equals("DO")) routine="BLOCK";
            } else if (create && depth==0 && !word.isEmpty()) {
                if (dialect.has(Dialect.Feature.PG_ROUTINE_BODY) && word.equals("TYPE")) create=false;
                else if (ROUTINES.contains(word) || dialect.has(Dialect.Feature.TSQL_BATCH_BODY) && word.equals("PROC")) {
                    routine=word.equals("PROC")?"PROCEDURE":word;
                    create=false;
                } else if (NON_ROUTINES.contains(word)) create=false;
            }
            if (dialect.has(Dialect.Feature.PG_ROUTINE_BODY) && !routine.isEmpty() && depth==0) {
                // A SQL-standard body owns its final semicolon. Only END at a
                // statement boundary closes it. CASE ... END is an expression.
                if (atomicLevel==0 && previous.equals("LANGUAGE")) language=word;
                if (previous.equals("BEGIN") && word.equals("ATOMIC")) {
                    if (atomicLevel++==0) atomicStart=token.span.end;
                    statementStart=true;
                    terminatedBody=false;
                } else if (atomicLevel>0) {
                    if (atomicEnd && c==';') {
                        if (--atomicLevel==0) {
                            cut(token.span.end);
                            start=token.span.end;
                            continue;
                        }
                    }
                    atomicEnd=statementStart && word.equals("END");
                    if (atomicEnd && atomicLevel==1) atomicStop=pos;
                    statementStart=c==';';
                } else if (token.kind==Token.Kind.STRING && (afterAs || keyword.equals("DO")) ||
                        word.equals("RETURN") && routine.equals("FUNCTION") ||
                        keyword.equals("ALTER") || routine.equals("TRIGGER")) {
                    terminatedBody=true;
                }
                afterAs=word.equals("AS");
            }
            if (dialect.has(Dialect.Feature.TSQL_BATCH_BODY) && keyword.equals("BEGIN") && depth==0) {
                if (block==null && previous.equals("BEGIN") && !ServerBlock.transaction(word)) {
                    routine="BLOCK";
                    block=new ServerBlock();
                }
                if (block!=null) terminatedBody=block.accept(word);
            }
            if (token.kind==Token.Kind.SYMBOL) {
                if (sql.charAt(pos)=='(') depth++;
                if (sql.charAt(pos)==')' && depth>0) depth--;
            }
            if (dialect.has(Dialect.Feature.PSQL_COMMANDS) && keyword.equals("COPY") && copyFromStdin(depth,previous,word))
                copyInput=true;
            observeDepth(pos);
            previous=word;
            if (!hasCode) firstActive=token.span.start;
            hasCode = true;
        }
        if (atomicEnd && atomicLevel==1) atomicLevel=0;
        // A virtual boundary before trailing trivia cannot be swallowed by a line comment.
        if (hasCode && "MERGE".equals(keyword) && routine.isEmpty() && depth==0 &&
                conditionalElse.isEmpty() && DialectGrammar.requiresMergeTerminator(dialect,target)) {
            int boundary=lastCode+1;
            cut(boundary);
            units.add(new Unit(Kind.TERMINATOR,boundary,boundary,"MERGE",null,false));
            start=boundary;
        }
        cut(sql.length());
        if (!conditionalElse.isEmpty()) throw new SqlProblem("CLIENT_CONDITIONAL_BOUNDARY_REQUIRED",sql.length());
    }

    // MERGE can also qualify JOIN. Only claim an implicit boundary when
    // the next executable token proves the statement form. The main scan
    // retains ownership of all trivia and charges the normal token budget.
    private boolean mergeStatement(SqlLexer lexer) throws SqlProblem {
        Token next=lexer.peekCode();
        return next!=null && next.kind==Token.Kind.WORD && next.span.end-next.span.start==4 &&
                "INTO".equals(Token.keyword(next.span.in(sql)));
    }

    private boolean firstOnLine(int pos) {
        for (int i = pos - 1; i >= 0; i--) {
            char c = sql.charAt(i);
            if (c == '\r' || c == '\n') break;
            if (c != ' ' && c != '\t') return false;
        }
        return true;
    }

    private static boolean sqlcmd(String text,int pos) {
        if (text.startsWith("!!",pos) || text.startsWith(":!!",pos)) return true;
        if (text.charAt(pos)!=':') return false;
        int end=pos+1;
        while (end<text.length() && Character.isLetter(text.charAt(end))) {
            if (end-pos>32) return false;
            end++;
        }
        String command=Token.keyword(text.substring(pos+1,end));
        return (end==text.length() || Character.isWhitespace(text.charAt(end)) ||
                text.charAt(end)=='(' && command.equals("EXIT")) && SQLCMD.contains(command);
    }

    private static boolean psqlCommand(String text,int pos) {
        return text.charAt(pos)=='\\' && pos+1<text.length() &&
                (Character.isLetter(text.charAt(pos+1)) || "!?".indexOf(text.charAt(pos+1))>=0);
    }

    // Ordinary psql arguments end at another unquoted command or at a double
    // backslash returning control to SQL. Shell and copy commands own the line.
    private int psqlEnd(int start) throws SqlProblem {
        int pos=start+1;
        boolean opaque=sql.charAt(pos)=='!' || sql.regionMatches(true,pos,"copy",0,4) &&
                (pos+4==sql.length() || Character.isWhitespace(sql.charAt(pos+4)));
        char quote=0;
        int checked=start;
        while (pos<sql.length()) {
            if (pos-checked>=4096) {
                SqlSyntax.checkpoint(pos);
                checked=pos;
            }
            char c=sql.charAt(pos);
            if (c=='\r' || c=='\n') break;
            pos++;
            if (opaque) continue;
            if (quote!=0) {
                if (c==quote) {
                    if (pos<sql.length() && sql.charAt(pos)==quote) pos++;
                    else quote=0;
                } else if (c=='\\' && quote=='\'' && pos<sql.length() &&
                        sql.charAt(pos)!='\r' && sql.charAt(pos)!='\n') pos++;
            } else if (c=='\'' || c=='"' || c==96) quote=c;
            else if (c=='\\') {
                if (pos<sql.length() && sql.charAt(pos)==':') { pos++; continue; }
                if (pos<sql.length() && sql.charAt(pos)=='\\') return pos+1;
                if (psqlCommand(sql,pos-1)) return pos-1;
                throw new SqlProblem("CLIENT_CONTEXT_REQUIRED",pos-1);
            }
        }
        if (quote!=0) throw new SqlProblem("CLIENT_CONTEXT_REQUIRED",start);
        return pos;
    }

    // FROM in COPY (SELECT ... FROM stdin) TO ... belongs to the nested query.
    private static boolean copyFromStdin(int depth,String previous,String current) {
        return depth==0 && previous.equals("FROM") && current.equals("STDIN");
    }

    // psql reads the next physical line as data on submission. A trailing
    // line comment belongs to the command, never to the first record.
    private int copyAfterHeader(int end) throws SqlProblem {
        int cursor=end;
        while (cursor<sql.length() && (sql.charAt(cursor)==' ' || sql.charAt(cursor)=='\t')) {
            if ((cursor&4095)==0) SqlSyntax.checkpoint(cursor);
            cursor++;
        }
        if (sql.startsWith("--",cursor)) {
            while (cursor<sql.length() && sql.charAt(cursor)!='\r' && sql.charAt(cursor)!='\n') {
                if ((cursor&4095)==0) SqlSyntax.checkpoint(cursor);
                cursor++;
            }
        }
        if (cursor<sql.length() && sql.charAt(cursor)!='\r' && sql.charAt(cursor)!='\n')
            throw new SqlProblem("CLIENT_COPY_BOUNDARY_REQUIRED",cursor);
        if (cursor>end) units.add(new Unit(Kind.TRIVIA,end,cursor));
        return copyData(cursor);
    }

    // COPY payload is opaque client data, even when a row looks like an entire SQL script.
    private int copyData(int begin) throws SqlProblem {
        int end=begin;
        while (end<sql.length()) {
            SqlSyntax.checkpoint(end);
            if (sql.charAt(end++)=='\r' && end<sql.length() && sql.charAt(end)=='\n') end++;
            int row=end;
            while (end<sql.length() && sql.charAt(end)!='\r' && sql.charAt(end)!='\n') {
                if ((end & 4095)==0) SqlSyntax.checkpoint(end);
                end++;
            }
            if (end-row==2 && sql.startsWith("\\.",row)) break;
        }
        if (end>begin) units.add(new Unit(Kind.CLIENT_COMMAND,begin,end,"COPY_DATA",null,false));
        return end;
    }

    private enum ClientRole { NONE, DELIMITER, GO, SLASH, PSQL, SEND, COMMAND, SESSION_COMMAND }

    // Discovery and segmentation share token ownership. Only segmentation may
    // consume command arguments, continuations or an inline data section.
    private static boolean clientSessionCommand(Dialect db,String text,int pos,String word) {
        if (!db.has(Dialect.Feature.CLIENT_BACKSLASH_SEND)) return false;
        // Long names are case insensitive. Short names are case sensitive:
        // \C changes the charset, whereas \c discards the query buffer.
        int end;
        if (text.charAt(pos)=='\\') {
            if (pos+1>=text.length() || ".rCu".indexOf(text.charAt(pos+1))<0) return false;
            end=pos+2;
        } else {
            if (!"SOURCE".equals(word) && !"CONNECT".equals(word) && !"CHARSET".equals(word)) return false;
            end=pos+word.length();
        }
        return end==text.length() || Character.isWhitespace(text.charAt(end)) || text.charAt(end)==';';
    }

    private static boolean clientSend(Dialect db,String text,int pos) {
        return db.has(Dialect.Feature.CLIENT_BACKSLASH_SEND) &&
                (text.startsWith("\\g",pos) || text.startsWith("\\G",pos)) &&
                (pos+2==text.length() || Character.isWhitespace(text.charAt(pos+2)));
    }

    private static boolean quitWord(String word) {
        return "EXIT".equals(word) || "QUIT".equals(word);
    }

    private static boolean shortQuit(Dialect db,String text,int pos) {
        return db.has(Dialect.Feature.CLIENT_BACKSLASH_SEND) && text.startsWith("\\q",pos) &&
                (pos+2==text.length() || Character.isWhitespace(text.charAt(pos+2)));
    }

    private static ClientRole clientRole(Dialect db,String text,int pos,String word) {
        if (clientSend(db,text,pos)) return ClientRole.SEND;
        if (shortQuit(db,text,pos)) return ClientRole.COMMAND;
        if (quitWord(word)) {
            int end=pos+word.length();
            boolean separated=end==text.length() || Character.isWhitespace(text.charAt(end));
            if (db.has(Dialect.Feature.SQLCMD_BATCH) && (separated || word.equals("EXIT") && text.charAt(end)=='(') ||
                    db.has(Dialect.Feature.CLIENT_BACKSLASH_SEND) && (separated || text.charAt(end)==';'))
                return ClientRole.COMMAND;
            if (!separated && text.charAt(end)!=';') return ClientRole.NONE;
        }
        if (db.has(Dialect.Feature.DELIMITER_COMMAND) && word.equals("DELIMITER") ||
                db.has(Dialect.Feature.SHORT_DELIMITER) && shortDelimiter(text,pos)) return ClientRole.DELIMITER;
        if (clientSessionCommand(db,text,pos,word)) return ClientRole.SESSION_COMMAND;
        if (db.has(Dialect.Feature.PSQL_COMMANDS) && psqlCommand(text,pos)) return ClientRole.PSQL;
        if (db.has(Dialect.Feature.SQLCMD_BATCH)) {
            if (word.equals("GO")) {
                int end=pos+2;
                if (end==text.length() || Character.isWhitespace(text.charAt(end)) || text.charAt(end)==';' ||
                        text.startsWith("/*",end) || text.startsWith("--",end)) return ClientRole.GO;
            }
            if (sqlcmd(text,pos)) return ClientRole.COMMAND;
        }
        if (db.has(Dialect.Feature.SLASH_COMMAND)) {
            if (text.charAt(pos)=='/') {
                int end=pos+1;
                while (end<text.length() && (text.charAt(end)==' ' || text.charAt(end)=='\t')) end++;
                if (end==text.length() || text.charAt(end)=='\n' || text.charAt(end)=='\r') return ClientRole.SLASH;
            }
            if (SQLPLUS.contains(word) || text.charAt(pos)=='@' ||
                    db.has(Dialect.Feature.SQLPLUS_COMMANDS) && ORACLE_COMMANDS.contains(word)) return ClientRole.COMMAND;
        }
        return ClientRole.NONE;
    }

    private int clientLine(int pos,ParameterStyle parameters) throws SqlProblem {
        int wordEnd = pos;
        while (wordEnd<sql.length() && Character.isLetter(sql.charAt(wordEnd))) {
            if (wordEnd-pos>=32) return pos;
            wordEnd++;
        }
        if (wordEnd>pos && wordEnd<sql.length()) {
            char next=sql.charAt(wordEnd);
            if (Character.isDigit(next) || next=='_' || next=='$' || next=='#') return pos;
        }
        String word = commandName(dialect,Token.keyword(sql.substring(pos,wordEnd)));
        ClientRole role=clientRole(dialect,sql,pos,word);
        if (role==ClientRole.NONE) return pos;
        if (parameters!=null && (parameters.starts(sql,pos) || parameters.escaped(sql,pos)))
            throw new SqlProblem("CUSTOM_PARAMETER_CLIENT_CONFLICT",pos);
        if (role==ClientRole.SESSION_COMMAND && hasCode && word.isEmpty())
            throw new SqlProblem("CLIENT_CONTEXT_REQUIRED",pos);
        boolean go=role==ClientRole.GO,slash=role==ClientRole.SLASH;
        boolean psql=role==ClientRole.PSQL;
        boolean command=psql || role==ClientRole.COMMAND || role==ClientRole.SESSION_COMMAND;
        // sqlcmd interpolates the entire input before the server sees it.
        // A later boundary error must not leave earlier substitutions trusted.
        if (command && dialect.has(Dialect.Feature.SQLCMD_BATCH)) sqlcmdScript=true;
        int end = wordEnd;
        if (psql) end=psqlEnd(pos);
        else while (end < sql.length() && sql.charAt(end) != '\r' && sql.charAt(end) != '\n') {
            if ((end & 4095)==0) SqlSyntax.checkpoint(end);
            end++;
        }
        String line = sql.substring(pos, end);
        if (psql) conditionalCommand(line,pos);
        if (psql && copyInput) {
            // A metacommand can interrupt the query buffer without submitting
            // it. Only accept a complete standalone send command here.
            if (!line.trim().equals("\\g") && !line.trim().equals("\\gx"))
                throw new SqlProblem("CLIENT_COPY_BOUNDARY_REQUIRED",pos);
            cut(pos);
            units.add(new Unit(Kind.CLIENT_COMMAND,pos,end));
            start=copyData(end);
            return start;
        }
        if (psql && keyword.equals("COPY") && !line.matches("\\\\gx?(?:[ \\t].*)?"))
            throw new SqlProblem("CLIENT_COPY_BOUNDARY_REQUIRED",pos);
        boolean once=go && checkBatch(line,pos);
        if (role==ClientRole.DELIMITER) {
            Matcher match = DELIMITER.matcher(line);
            if (!match.matches() || match.group(1).length() > 32) throw new SqlProblem("CLIENT_DELIMITER_INVALID", pos);
            String next=match.group(1);
            char quote=next.charAt(0);
            if (dialect.has(Dialect.Feature.QUOTED_DELIMITER) && (quote=='\'' || quote=='"' || quote==96)) {
                if (next.length()<3 || next.indexOf(quote,1)!=next.length()-1)
                    throw new SqlProblem("CLIENT_DELIMITER_BOUNDARY_REQUIRED",pos);
                next=next.substring(1,next.length()-1);
            }
            if (hasCode || next.contains("\\") || next.startsWith("#") || next.startsWith("'") ||
                    next.startsWith("\"") || next.startsWith("`") || overlaps(next,"/*") || overlaps(next,"--"))
                throw new SqlProblem("CLIENT_DELIMITER_BOUNDARY_REQUIRED",pos);
            terminator=next;
        }
        // SET can be an UPDATE clause and START can be part of a hierarchy expression.
        boolean quit=command && termination(line,word,psql);
        if (command && quitWord(word) && !quit) return pos;
        if (command && !psql && (hasCode && (!quit || !word.isEmpty()) ||
                TransactionCommand.requiresSessionContract(word,line,profile))) return pos;
        if (psql && line.regionMatches(true,0,"\\copy",0,5) && line.length()>5 && Character.isWhitespace(line.charAt(5))) {
            if (hasCode) throw new SqlProblem("CLIENT_COPY_BOUNDARY_REQUIRED",pos);
            String header=line.substring(1);
            SqlLexer lexer=new SqlLexer(header,profile,SqlLexer.Templates.NONE);
            int nested=0;
            String prior="";
            while (lexer.position()<header.length()) {
                account(pos+1+lexer.position());
                Token token;
                try { token=lexer.next(); }
                catch (SqlProblem invalid) { throw invalid.atOffset(pos+1+invalid.offset); }
                if (token.trivia()) continue;
                String spelling=structuralWord(token,header);
                if (token.kind==Token.Kind.SYMBOL) {
                    char c=header.charAt(token.span.start);
                    if (c=='(') nested++;
                    else if (c==')' && --nested<0)
                        throw new SqlProblem("CLIENT_COPY_BOUNDARY_REQUIRED",pos+1+token.span.start);
                }
                if (copyFromStdin(nested,prior,spelling)) {
                    cut(pos);
                    units.add(new Unit(Kind.CLIENT_COMMAND,pos,end));
                    start=copyData(end);
                    return start;
                }
                prior=spelling;
            }
            if (nested!=0) throw new SqlProblem("CLIENT_COPY_BOUNDARY_REQUIRED",pos);
        }
        if (command && dialect.has(Dialect.Feature.SQLPLUS_COMMANDS)) end=oracleCommandEnd(pos,end);
        // An empty buffer may replay the previous command. Never remove that
        // boundary or treat vertical output / redirection as a plain send.
        boolean send=hasCode && routine.isEmpty() && conditionalElse.isEmpty() &&
                ((psql || role==ClientRole.SEND) && line.trim().equals("\\g") ||
                        slash && dialect.has(Dialect.Feature.SLASH_COMMAND) && line.trim().equals("/"));
        cut(pos);
        boolean external=quit || role==ClientRole.SESSION_COMMAND || command && externalContext(line,word);
        units.add(new Unit(go || slash ? Kind.BATCH : Kind.CLIENT_COMMAND,pos,end,once?"GO":send?"SEND":quit?"EXIT":"",null,external));
        start = end;
        return end;
    }

    // psql still scans skipped branches. Never infer their truth from a local
    // environment or let their SQL enter the unconditional statement stream.
    private void conditionalCommand(String line,int pos) throws SqlProblem {
        // The scanner keeps the SQL-resume marker in the physical command
        // span. It is neither a condition nor part of the command verb.
        int limit=line.endsWith("\\\\")?line.length()-2:line.length();
        int end=1;
        while (end<limit && !Character.isWhitespace(line.charAt(end))) {
            if (end>5) return;
            end++;
        }
        String command=line.substring(1,end);
        if (!command.equals("if") && !command.equals("elif") && !command.equals("else") && !command.equals("endif")) return;
        while (end<limit && Character.isWhitespace(line.charAt(end))) end++;
        boolean argument=end<limit;
        if (hasCode || argument!=(command.equals("if") || command.equals("elif")))
            throw new SqlProblem("CLIENT_CONDITIONAL_BOUNDARY_REQUIRED",pos);
        if (command.equals("if")) {
            if (conditionalElse.size()>=256) throw new SqlProblem("CLIENT_CONDITIONAL_BOUNDARY_REQUIRED",pos);
            conditionalElse.push(false);
        } else {
            if (conditionalElse.isEmpty()) throw new SqlProblem("CLIENT_CONDITIONAL_BOUNDARY_REQUIRED",pos);
            if (command.equals("endif")) conditionalElse.pop();
            else if (conditionalElse.peek()) throw new SqlProblem("CLIENT_CONDITIONAL_BOUNDARY_REQUIRED",pos);
            else if (command.equals("else")) {
                conditionalElse.pop();
                conditionalElse.push(true);
            }
        }
    }

    private boolean termination(String line,String word,boolean psql) {
        if (psql) {
            int end=1;
            while (end<line.length() && end<=5 && Character.isLetter(line.charAt(end))) end++;
            String verb=line.substring(1,end);
            return "q".equals(verb) || "quit".equals(verb);
        }
        if (dialect.has(Dialect.Feature.SQLCMD_BATCH) && line.charAt(0)==':')
            return line.length()>=5 && quitWord(Token.keyword(line.substring(1,5)));
        if (dialect.has(Dialect.Feature.CLIENT_BACKSLASH_SEND)) {
            if (shortQuit(dialect,line,0)) return true;
            if (!quitWord(word)) return false;
            // Do not steal an EXIT handler or a qualified SQL identifier.
            boolean ended=false;
            for (int i=word.length();i<line.length();i++) {
                if ((i&4095)==0) SqlEngine.checkAnalysisCancellation();
                char c=line.charAt(i);
                if (c==';' && !ended) ended=true;
                else if (!Character.isWhitespace(c)) return false;
            }
            return true;
        }
        return quitWord(word);
    }

    private boolean externalContext(String line,String word) {
        if (dialect.has(Dialect.Feature.PSQL_COMMANDS) || dialect.has(Dialect.Feature.SQLCMD_BATCH)) {
            int end=1;
            while (end<line.length() && (Character.isLetter(line.charAt(end)) ||
                    dialect.has(Dialect.Feature.PSQL_COMMANDS) && line.charAt(end)=='_')) {
                if (end>32) return false;
                end++;
            }
            String command=line.substring(1,end);
            if (dialect.has(Dialect.Feature.SQLCMD_BATCH))
                return "CONNECT".equals(Token.keyword(command)) || "R".equals(Token.keyword(command));
            // psql command names are case sensitive (e.g. \\C is a title).
            switch (command) {
                case "c": case "connect": case "i": case "include": case "ir": case "include_relative":
                case "encoding": case "gexec": return true;
                default: return false;
            }
        }
        return line.charAt(0)=='@' || "START".equals(word) || "CONNECT".equals(word) || "DISCONNECT".equals(word);
    }

    // Continuation text belongs to the SQL*Plus command, even when it looks like SQL.
    private int oracleCommandEnd(int begin,int end) throws SqlProblem {
        while (end>begin) {
            int last=end;
            while (last>begin && (sql.charAt(last-1)==' ' || sql.charAt(last-1)=='\t')) last--;
            if (last==begin || sql.charAt(last-1)!='-') break;
            if (end==sql.length()) throw new SqlProblem("CLIENT_CONTINUATION_REQUIRED",last-1);
            account(end);
            if (sql.charAt(end++)=='\r' && end<sql.length() && sql.charAt(end)=='\n') end++;
            begin=end;
            while (end<sql.length() && sql.charAt(end)!='\r' && sql.charAt(end)!='\n') {
                if ((end & 4095)==0) SqlSyntax.checkpoint(end);
                end++;
            }
        }
        return end;
    }

    private static boolean shortDelimiter(String text,int pos) {
        return text.startsWith("\\d",pos) && pos+2<text.length() &&
                (text.charAt(pos+2)==' ' || text.charAt(pos+2)=='\t');
    }

    private boolean noCodeOnLine(int lastCode,int pos) {
        if (lastCode<0) return true;
        for (int i=pos-1;i>lastCode;i--) if (sql.charAt(i)=='\r' || sql.charAt(i)=='\n') return true;
        return false;
    }

    // Interpret only the command line; never expand or execute a batch.
    // A trailing line comment cannot contain a count. Block comments
    // can split the command and its argument, so keep those for review.
    private boolean checkBatch(String line,int pos) throws SqlProblem {
        SqlLexer tokens=new SqlLexer(line,profile,SqlLexer.Templates.NONE);
        tokens.next();
        boolean count=false,once=true;
        while (tokens.position()<line.length()) {
            account(pos+tokens.position());
            Token token;
            try { token=tokens.next(); }
            catch (SqlProblem problem) { throw problem.atOffset(pos+problem.offset); }
            if (token.trivia()) {
                if (token.kind==Token.Kind.COMMENT) {
                    int at=token.span.start;
                    if (!line.startsWith("--",at) || at==0 || token.span.end!=line.length() ||
                            line.charAt(at-1)!=' ' && line.charAt(at-1)!='\t') once=false;
                }
                continue;
            }
            if (count || token.kind!=Token.Kind.NUMBER || !token.span.in(line).matches("[1-9][0-9]*"))
                throw new SqlProblem("CLIENT_BATCH_BOUNDARY_REQUIRED",pos);
            count=true;
            if (token.span.end-token.span.start!=1 || line.charAt(token.span.start)!='1') once=false;
        }
        return once;
    }

    private static boolean overlaps(String delimiter,String opener) {
        return delimiter.startsWith(opener) || opener.startsWith(delimiter);
    }

    private void cut(int end) {
        Span body=atomicLevel==0 && atomicStart>=start && atomicStop>=atomicStart && atomicStop<end &&
                keyword.equals("CREATE") && language.equals("SQL") &&
                (routine.equals("FUNCTION") || routine.equals("PROCEDURE"))?
                new Span(atomicStart-start,atomicStop-start):null;
        if (end>start) units.add(new Unit(!routine.isEmpty()?Kind.ROUTINE:hasCode?Kind.SQL:Kind.TRIVIA,
                start,end,routine.isEmpty()?keyword:routine,body,changesProfile,changesTransaction,!conditionalElse.isEmpty(),
                peak,peak==0?0:peakAt-start,settings!=null && settings.transaction()?settings.contract():"",
                transactionAt>=start && transactionAt<end?transactionAt-start:0,
                limitAt>=start && limitAt<end?limitAt-start:-1,firstActive,commentCr==end-1));
        commentCr=-1;
        tokensRead=0;
        limitAt=-1;
        transactionAt=-1;
        peak=peakAt=0;
        settings=null;
        modeHead=true;
        changesProfile=false;
        changesTransaction=false;
        hasCode = false;
        firstActive=-1;
        copyInput=false;
        create = false;
        routine="";
        block=null;
        terminatedBody=afterAs=statementStart=atomicEnd=false;
        atomicLevel=0;
        atomicStart=atomicStop=-1;
        language="";
        depth=0;
        previous="";
        keyword="";
        batchBody=BatchBody.OTHER;
    }
}
