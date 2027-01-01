package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.*;

/** Explicit transaction control is a script contract, independent of SQL query evaluation. */
final class TransactionCommand {
    enum Action { BEGIN, COMMIT, ROLLBACK, SAVEPOINT, ROLLBACK_TO, RELEASE }
    private enum Completion { DEFAULT, CHAIN, NO_CHAIN }
    private enum Access { DEFAULT, READ_ONLY, READ_WRITE }
    private final Completion completion;
    private final Access access;
    private final List<Span> words;
    private final Action action;
    private final String savepoint;
    private final Span keywords;
    private final List<Token> comments;

    private TransactionCommand(Action action,String savepoint,Span keywords,List<Token> comments,Completion completion,
                               Access access,List<Span> words) {
        this.words=words;
        this.access=access;
        this.completion=completion;
        this.action=action; this.savepoint=savepoint; this.keywords=keywords; this.comments=comments;
    }

    static boolean recognizes(String keyword,Dialect dialect) {
        if (keyword==null) return false;
        if (dialect==Dialect.POSTGRESQL && ("END".equals(keyword) || "ABORT".equals(keyword))) return true;
        switch (keyword) {
            case "BEGIN": case "START": case "COMMIT": case "ROLLBACK": case "SAVE": case "SAVEPOINT": case "RELEASE":
                return true;
            default: return false;
        }
    }

    /** Track assignment targets only. A dump often saves @@sql_mode in a user
     * variable before changing it, and a comma in a function is not a new SET. */
    static final class SettingTargets {
        private boolean target=true;
        private int depth;

        String accept(Token token,String sql) {
            if (token.trivia()) return "";
            if (token.kind==Token.Kind.SYMBOL) {
                char c=sql.charAt(token.span.start);
                if (c=='(') depth++;
                else if (c==')' && depth>0) depth--;
                else if (depth==0 && c==',') target=true;
                else if (c=='=') target=false;
                return "";
            }
            if (!target || depth!=0) return "";
            // @@ followed by a quoted system-variable name is a separate
            // token. A single @ is a user variable and consumes the target.
            if (token.kind==Token.Kind.VARIABLE && token.span.end-token.span.start==2 &&
                    sql.startsWith("@@",token.span.start)) return "";
            String name=settingToken(token,sql);
            switch (name) {
                case "SET": case "SESSION": case "LOCAL": case "GLOBAL": case "PERSIST": case "PERSIST_ONLY": return "";
                default: target=false; return name;
            }
        }
    }

    private static String settingToken(Token token,String sql) {
        if (token.kind!=Token.Kind.WORD && token.kind!=Token.Kind.VARIABLE && token.kind!=Token.Kind.IDENTIFIER)
            return "";
        String text=token.span.in(sql);
        if (token.kind==Token.Kind.VARIABLE) {
            if (!text.startsWith("@@")) return "";
            text=text.substring(2);
        } else if (token.kind==Token.Kind.IDENTIFIER && text.length()>=2) {
            text=text.substring(1,text.length()-1);
        }
        return Token.keyword(text);
    }

    static boolean changesMySqlProfile(String name) {
        switch (name) {
            case "NAMES": case "CHARACTER": case "CHARACTER_SET_CLIENT": case "CHARACTER_SET_CONNECTION":
            case "CHARACTER_SET_RESULTS": case "COLLATION_CONNECTION": case "TIME_ZONE": case "TIMESTAMP":
            case "LC_TIME_NAMES": case "GROUP_CONCAT_MAX_LEN": case "CTE_MAX_RECURSION_DEPTH":
            case "MAX_RECURSIVE_ITERATIONS": case "DIV_PRECISION_INCREMENT":
            case "SQL_SELECT_LIMIT": case "SQL_AUTO_IS_NULL": case "SQL_SAFE_UPDATES":
            case "FOREIGN_KEY_CHECKS": case "UNIQUE_CHECKS": case "AUTO_INCREMENT_INCREMENT":
            case "AUTO_INCREMENT_OFFSET": case "DEFAULT_WEEK_FORMAT": case "SQL_NOTES": return true;
            default: return false;
        }
    }

    static boolean databaseContext(String word,Dialect dialect) {
        return dialect.has(Dialect.Feature.DATABASE_CONTEXT) && "USE".equals(word);
    }

    enum SessionChange { NONE, TRANSACTION, SQL_MODE, PROFILE }

    enum Setting {
        AUTOCOMMIT, IMPLICIT_START, COMPLETION, ERROR_HANDLING, LOCK_WAIT, LOCK, UNLOCK,
        ISOLATION, ACCESS_MODE, DEFERRABLE, TRANSACTION_MODE;

        static Setting of(String name) {
            switch (name) {
                case "AUTOCOMMIT": return AUTOCOMMIT;
                case "IMPLICIT_TRANSACTIONS": return IMPLICIT_START;
                case "COMPLETION_TYPE": return COMPLETION;
                case "XACT_ABORT": return ERROR_HANDLING;
                case "LOCK_TIMEOUT": case "INNODB_LOCK_WAIT_TIMEOUT": return LOCK_WAIT;
                case "TRANSACTION_ISOLATION": case "TX_ISOLATION": case "DEFAULT_TRANSACTION_ISOLATION":
                    return ISOLATION;
                case "TRANSACTION_READ_ONLY": case "TX_READ_ONLY": case "DEFAULT_TRANSACTION_READ_ONLY":
                    return ACCESS_MODE;
                case "DEFAULT_TRANSACTION_DEFERRABLE": return DEFERRABLE;
                case "TRANSACTION": case "CHARACTERISTICS": return TRANSACTION_MODE;
                default: return null;
            }
        }
    }

    /** Accumulate effects while lexing, even when planning the statement
     * itself is precluded by a conditional branch or a resource limit. */
    static final class SessionEffects {
        private final Dialect db;
        private final SettingTargets targets;
        private boolean alter;
        private boolean lexical,transactionModes;
        private final EnumSet<Setting> controls=EnumSet.noneOf(Setting.class);
        boolean lexical() { return lexical; }
        boolean transaction() { return !controls.isEmpty(); }
        String contract() {
            StringJoiner names=new StringJoiner("+");
            for (Setting setting:controls) names.add(setting.name());
            return names.toString();
        }
        private SessionChange effect=SessionChange.NONE;

        SessionEffects(String keyword,Dialect db) {
            this.db=db;
            targets="SET".equals(keyword) || db==Dialect.POSTGRESQL &&
                    ("RESET".equals(keyword) || "DISCARD".equals(keyword))?new SettingTargets():null;
            alter="ALTER".equals(keyword) && (db==Dialect.ORACLE || db==Dialect.TIBERO);
            if ("LOCK".equals(keyword) || "UNLOCK".equals(keyword)) {
                controls.add("LOCK".equals(keyword)?Setting.LOCK:Setting.UNLOCK);
                effect=SessionChange.TRANSACTION;
            }
            if (databaseContext(keyword,db) || db==Dialect.POSTGRESQL &&
                    ("RESET".equals(keyword) || "DISCARD".equals(keyword))) effect=SessionChange.PROFILE;
        }

        boolean readsTarget() { return alter || targets!=null; }

        // A version guard can change whether the next word is an assignment
        // target, even when the guarded fragment names no session option.
        boolean awaitingName() { return targets!=null && targets.target; }
        int assignmentDepth() { return targets==null?0:targets.depth; }
        SessionChange effect() { return effect; }

        void accept(Token token,String sql) {
            if (token.trivia()) return;
            if (alter) {
                alter=false;
                if ("SESSION".equals(settingToken(token,sql))) effect=SessionChange.PROFILE;
            } else if (targets!=null) {
                if (transactionModes) {
                    // SET [SESSION CHARACTERISTICS AS] TRANSACTION modes are
                    // keywords, not variable assignments. Never record their values.
                    if (token.kind==Token.Kind.WORD) switch (settingToken(token,sql)) {
                        case "ISOLATION": controls.add(Setting.ISOLATION); break;
                        case "READ":
                            if (!controls.contains(Setting.ISOLATION)) controls.add(Setting.ACCESS_MODE);
                            break;
                        case "ONLY": case "WRITE": controls.add(Setting.ACCESS_MODE); break;
                        case "DEFERRABLE": controls.add(Setting.DEFERRABLE); break;
                        default: break;
                    }
                    return;
                }
                String name=targets.accept(token,sql);
                if (name.isEmpty()) return;
                if (db==Dialect.POSTGRESQL) {
                    switch (name) {
                        case "ALL": case "SQL_MODE": case "STANDARD_CONFORMING_STRINGS":
                        case "BACKSLASH_QUOTE": case "CLIENT_ENCODING": case "NAMES": lexical=true; break;
                        default: break;
                    }
                } else if (db.has(Dialect.Feature.SQL_MODE)) {
                    switch (name) {
                        case "NAMES": case "CHARACTER": case "CHARACTER_SET_CLIENT":
                        case "CHARACTER_SET_CONNECTION": case "SQL_MODE": lexical=true; break;
                        default: break;
                    }
                }
                SessionChange next=classify(name);
                if (next==SessionChange.SQL_MODE || next==SessionChange.PROFILE && effect!=SessionChange.SQL_MODE ||
                        effect==SessionChange.NONE) effect=next;
            }
        }

        private SessionChange classify(String name) {
            Setting control=Setting.of(name);
            if (control!=null) {
                controls.add(control);
                transactionModes=control==Setting.TRANSACTION_MODE;
                return SessionChange.TRANSACTION;
            }
            if (db.has(Dialect.Feature.SQL_MODE)) {
                if ("SQL_MODE".equals(name)) return SessionChange.SQL_MODE;
                if (changesMySqlProfile(name)) return SessionChange.PROFILE;
            }
            if (db==Dialect.POSTGRESQL) {
                switch (name) {
                    case "TIME": case "TIMEZONE": case "DATESTYLE": case "INTERVALSTYLE":
                    case "STANDARD_CONFORMING_STRINGS": case "BACKSLASH_QUOTE": case "SEARCH_PATH":
                    case "NAMES": case "SCHEMA": case "CLIENT_ENCODING": case "LC_TIME": case "LC_NUMERIC":
                    case "ROLE": case "AUTHORIZATION": case "EXTRA_FLOAT_DIGITS": case "BYTEA_OUTPUT":
                    case "TRANSFORM_NULL_EQUALS": case "ROW_SECURITY": case "SESSION_REPLICATION_ROLE":
                    case "SESSION_AUTHORIZATION": case "XMLBINARY": case "XMLOPTION": return SessionChange.PROFILE;
                    default: break;
                }
            } else if (db==Dialect.SQLSERVER) {
                switch (name) {
                    case "QUOTED_IDENTIFIER": case "LANGUAGE": case "DATEFIRST": case "DATEFORMAT":
                    case "ANSI_DEFAULTS": case "ANSI_NULLS": case "ANSI_WARNINGS": case "ANSI_PADDING":
                    case "ARITHABORT": case "ARITHIGNORE": case "NUMERIC_ROUNDABORT":
                    case "CONCAT_NULL_YIELDS_NULL": case "ROWCOUNT": case "TEXTSIZE": case "NOCOUNT":
                    case "IDENTITY_INSERT": case "FMTONLY": case "NOEXEC": case "PARSEONLY":
                    case "SHOWPLAN_ALL": case "SHOWPLAN_TEXT": case "SHOWPLAN_XML": return SessionChange.PROFILE;
                    default: break;
                }
            }
            return SessionChange.NONE;
        }
    }

    static SessionChange sessionChange(String keyword,String sql,DialectProfile profile) throws SqlProblem {
        SessionEffects effects=new SessionEffects(keyword,profile.dialect);
        if (!effects.readsTarget()) return effects.effect();
        SqlLexer.ActiveTokens tokens=new SqlLexer.ActiveTokens(sql,profile);
        if (tokens.nextCode()==null) return effects.effect();
        while (effects.readsTarget()) {
            Token token=tokens.nextCode();
            if (token==null) break;
            effects.accept(token,sql);
        }
        return effects.effect();
    }

    static boolean requiresSessionContract(String keyword,String sql,DialectProfile profile) throws SqlProblem {
        return sessionChange(keyword,sql,profile)!=SessionChange.NONE;
    }

    static final class Flow {
        private final boolean scriptOwnsTransaction;
        private enum Boundary { IDLE, ACTIVE, DDL_COMMITTED }
        private Boundary boundary=Boundary.IDLE;
        private String invalidatedBy;
        // Track live names and declaration order independently. A released or invalidated
        // name can be declared again without ambiguity on either endpoint.
        private final NavigableMap<Long,String> savepoints=new TreeMap<>();
        private final Map<String,Long> positions=new HashMap<>();
        private final Map<Long,Long> shadows=new HashMap<>();
        private long sequence;

        private void clearSavepoints() {
            savepoints.clear();
            positions.clear();
            shadows.clear();
            sequence=0;
        }

        private void discard(long position) {
            String name=savepoints.remove(position);
            String key=name.toUpperCase(Locale.ROOT);
            Long prior=shadows.remove(position);
            if (prior==null) positions.remove(key);
            else positions.put(key,prior);
        }

        Flow(boolean scriptOwnsTransaction) { this.scriptOwnsTransaction=scriptOwnsTransaction; }

        boolean needsClosedBody() { return boundary==Boundary.ACTIVE; }

        boolean commitsBody(SqlPlan plan,Dialect target) {
            return needsClosedBody() && plan.diagnostic.isEmpty() && plan.features.contains(SqlPlan.Feature.DDL_IMPLICIT_COMMIT) &&
                    target.has(Dialect.Feature.DDL_COMMIT);
        }

        void acceptBody(SqlPlan plan,Dialect target) {
            if (!commitsBody(plan,target)) return;
            clearSavepoints();
            boundary=Boundary.DDL_COMMITTED;
        }

        void invalidate(String cause) {
            // Keep the first failed prerequisite across dependent control
            // statements. Never retain SQL or connection metadata here.
            if (invalidatedBy==null)
                invalidatedBy=cause!=null && cause.matches("[A-Z][A-Z_0-9]{0,95}")?cause:"PRIOR_STATEMENT";
            clearSavepoints();
        }

        boolean uncertain() { return invalidatedBy!=null; }

        void requireContext(int at,String operation) throws SqlProblem {
            if (uncertain()) throw new SqlProblem("TRANSACTION_CONTEXT_UNCERTAIN",at,
                    invalidatedBy,invalidatedBy+" → TRANSACTION_CONTEXT → "+operation);
        }

        SqlPlan plan(String source,DialectProfile from,DialectProfile to) throws SqlProblem {
            TransactionCommand command=read(source,from);
            if (!scriptOwnsTransaction) throw new SqlProblem("TRANSACTION_SCOPE_REQUIRED",command.keywords.start);
            requireContext(command.keywords.start,command.action.name());
            SqlPlan lowered=command.lower(source,from,to);
            EnumSet<SqlPlan.Feature> observed=EnumSet.noneOf(SqlPlan.Feature.class);
            try {
                advance(command,from,to,observed);
            } catch (SqlProblem problem) {
                if (observed.isEmpty()) throw problem;
                observed.addAll(lowered.features);
                return SqlPlan.unresolved(source,problem,false,null,null,observed);
            }
            if (observed.isEmpty()) return lowered;
            observed.addAll(lowered.features);
            return lowered.withScriptEvidence(observed,lowered.sqlShapes);
        }

        private void advance(TransactionCommand command,DialectProfile origin,DialectProfile destination,
                             Set<SqlPlan.Feature> observed) throws SqlProblem {
            Dialect from=origin.dialect,to=destination.dialect;
            int at=command.keywords.start;
            if (command.action==Action.BEGIN) {
                if (needsClosedBody()) throw new SqlProblem("TRANSACTION_NESTED_BEGIN_REQUIRED",at);
                boundary=Boundary.ACTIVE;
                return;
            }
            if (boundary==Boundary.DDL_COMMITTED)
                throw new SqlProblem("TRANSACTION_BEGIN_REQUIRED",at,"DDL_IMPLICIT_COMMIT",
                        "DDL_IMPLICIT_COMMIT → "+command.action.name());
            if (!needsClosedBody()) throw new SqlProblem("TRANSACTION_BEGIN_REQUIRED",at);
            switch (command.action) {
                case COMMIT: case ROLLBACK:
                    boundary=command.chains()?Boundary.ACTIVE:Boundary.IDLE;
                    clearSavepoints();
                    break;
                case SAVEPOINT:
                    String key=command.savepoint.toUpperCase(Locale.ROOT);
                    Long old=positions.get(key);
                    if (old!=null) {
                        if (!command.savepoint.equals(savepoints.get(old)))
                            throw new SqlProblem("TRANSACTION_SAVEPOINT_REUSE_REQUIRED",at);
                        // Replacing a name also changes its position in the
                        // rollback order. A shadow instead revives on release.
                        SqlPlan.Feature policy;
                        if (DialectGrammar.Production.SAVEPOINT_REPLACE.accepts(origin))
                            policy=SqlPlan.Feature.SAVEPOINT_REPLACE;
                        else if (DialectGrammar.Production.SAVEPOINT_SHADOW.accepts(origin))
                            policy=SqlPlan.Feature.SAVEPOINT_SHADOW;
                        else throw new SqlProblem("TRANSACTION_SAVEPOINT_REUSE_REQUIRED",at);
                        observed.add(policy);
                        policy.require(destination,at);
                        if (policy==SqlPlan.Feature.SAVEPOINT_REPLACE) discard(old);
                        else shadows.put(sequence,old);
                    }
                    positions.put(key,sequence);
                    savepoints.put(sequence++,command.savepoint);
                    break;
                case ROLLBACK_TO: case RELEASE:
                    Long position=positions.get(command.savepoint.toUpperCase(Locale.ROOT));
                    if (position==null || !command.savepoint.equals(savepoints.get(position)))
                        throw new SqlProblem("TRANSACTION_SAVEPOINT_REQUIRED",at);
                    boolean latest=position.equals(savepoints.lastKey());
                    if (command.action==Action.RELEASE && from.has(Dialect.Feature.RELEASE_NAMED_ONLY)) {
                        if (to==Dialect.POSTGRESQL && !latest)
                            throw new SqlProblem("TRANSACTION_SAVEPOINT_LIFETIME_REQUIRED",at);
                        discard(position);
                    } else {
                        if (!latest && (command.action==Action.RELEASE && to.has(Dialect.Feature.RELEASE_NAMED_ONLY) ||
                                command.action==Action.ROLLBACK_TO && (from==Dialect.SQLSERVER || to==Dialect.SQLSERVER)))
                            throw new SqlProblem("TRANSACTION_SAVEPOINT_LIFETIME_REQUIRED",at);
                        while (savepoints.lastKey()>position) {
                            if ((savepoints.size()&255)==0) SqlEngine.checkAnalysisCancellation();
                            discard(savepoints.lastKey());
                        }
                        if (command.action==Action.RELEASE) discard(position);
                    }
                    break;
                default: throw new SqlProblem("TRANSACTION_FORM_REQUIRED",at);
            }
        }
    }

    private static TransactionCommand read(String sql,DialectProfile profile) throws SqlProblem {
        List<Token> tokens=new ArrayList<>(),comments=new ArrayList<>();
        SqlLexer lexer=new SqlLexer(sql,profile,SqlLexer.Templates.NONE);
        while (lexer.hasNextToken()) {
            Token previous=tokens.isEmpty()?null:tokens.get(tokens.size()-1);
            Token token=CommentRules.classifyHint(sql,lexer.nextToken(),previous,profile);
            switch (token.kind) {
                case SPACE: break;
                case EXECUTABLE_COMMENT:
                    if (profile.comment(token.span.in(sql))!=DialectProfile.Execution.INACTIVE)
                        throw new SqlProblem("EXECUTABLE_COMMENT_PROFILE_REQUIRED",token.span.start);
                    // Inactive in the declared server profile.
                case COMMENT: comments.add(token); break;
                case HINT: throw CommentRules.hintProblem(sql,token.span.start);
                default:
                    if (tokens.size()==7) throw new SqlProblem("TRANSACTION_FORM_REQUIRED",token.span.start);
                    tokens.add(token);
            }
        }
        if (tokens.isEmpty()) throw new SqlProblem("TRANSACTION_FORM_REQUIRED",0);
        List<String> code=new ArrayList<>();
        for (Token token:tokens) code.add(Token.keyword(token.span.in(sql)));
        boolean server=profile.dialect==Dialect.SQLSERVER;
        boolean implicit=profile.dialect.has(Dialect.Feature.IMPLICIT_TRANSACTION);
        List<String> tail=code.subList(1,code.size());
        Completion completion=Completion.DEFAULT;
        boolean postgres=profile.dialect==Dialect.POSTGRESQL;
        boolean releaseClause=profile.dialect.has(Dialect.Feature.START_TRANSACTION);
        boolean commit=code.get(0).equals("COMMIT") || postgres && code.get(0).equals("END");
        boolean rollback=code.get(0).equals("ROLLBACK") || postgres && code.get(0).equals("ABORT");
        if ((postgres || releaseClause) && (commit || rollback)) {
            int and=tail.indexOf("AND");
            int end=tail.size();
            if (releaseClause && end>=2 && tail.subList(end-2,end).equals(Arrays.asList("NO","RELEASE"))) {
                tail=tail.subList(0,end-2);
                // The script contract excludes implicit chaining and disconnection.
                completion=Completion.NO_CHAIN;
            }
            if (and>=0) {
                List<String> suffix=tail.subList(and+1,tail.size());
                if (suffix.equals(Collections.singletonList("CHAIN"))) completion=Completion.CHAIN;
                else if (suffix.equals(Arrays.asList("NO","CHAIN"))) completion=Completion.NO_CHAIN;
                else throw new SqlProblem("TRANSACTION_COMPLETION_REQUIRED",tokens.get(and+1).span.start);
                tail=tail.subList(0,and);
            }
        }
        Access access=Access.DEFAULT;
        int modeWords=0;
        if (tail.size()>=2 && tail.get(tail.size()-2).equals("READ") &&
                (code.get(0).equals("START") && (postgres || releaseClause) ||
                 code.get(0).equals("BEGIN") && postgres)) {
            String mode=tail.get(tail.size()-1);
            if (mode.equals("ONLY")) access=Access.READ_ONLY;
            else if (mode.equals("WRITE")) access=Access.READ_WRITE;
            else throw new SqlProblem("TRANSACTION_ACCESS_MODE_REQUIRED",tokens.get(tokens.size()-1).span.start);
            modeWords=2;
            tail=tail.subList(0,tail.size()-modeWords);
        }
        boolean transaction=tail.equals(Collections.singletonList("TRANSACTION"));
        boolean abbreviation=server && tail.equals(Collections.singletonList("TRAN"));
        boolean work=tail.equals(Collections.singletonList("WORK"));
        Action action=null;
        switch (code.get(0)) {
            case "START":
                if (!server && !implicit && transaction) action=Action.BEGIN;
                break;
            case "BEGIN":
                if (!implicit && (server?transaction || abbreviation:tail.isEmpty() || work ||
                        postgres && transaction)) action=Action.BEGIN;
                break;
            case "END": case "COMMIT":
                if (!commit) break;
                if (tail.isEmpty() || work || (server || postgres) && transaction || abbreviation) action=Action.COMMIT;
                break;
            case "ABORT": case "ROLLBACK":
                if (!rollback) break;
                if (tail.isEmpty() || work || (server || postgres) && transaction || abbreviation)
                    action=Action.ROLLBACK;
                else if (code.get(0).equals("ABORT")) break;
                else if (server && tail.size()==2 && (tail.get(0).equals("TRAN") || tail.get(0).equals("TRANSACTION")))
                    action=Action.ROLLBACK_TO;
                else if (!server) {
                    int to=0;
                    if (!tail.isEmpty() && ((postgres || releaseClause) && tail.get(0).equals("WORK") ||
                            postgres && tail.get(0).equals("TRANSACTION"))) to++;
                    int remaining=tail.size()-to;
                    if ((remaining==2 || remaining==3 && tail.get(to+1).equals("SAVEPOINT")) &&
                            tail.get(to).equals("TO")) action=Action.ROLLBACK_TO;
                }
                break;
            case "SAVE":
                if (server && tail.size()==2 && (tail.get(0).equals("TRAN") || tail.get(0).equals("TRANSACTION")))
                    action=Action.SAVEPOINT;
                break;
            case "SAVEPOINT":
                if (!server && tail.size()==1) action=Action.SAVEPOINT;
                break;
            case "RELEASE":
                if (postgres && tail.size()==1 || !server && !implicit && tail.size()==2 && tail.get(0).equals("SAVEPOINT"))
                    action=Action.RELEASE;
                break;
            default: break;
        }
        int start=tokens.get(0).span.start;
        if (action==null) throw new SqlProblem("TRANSACTION_FORM_REQUIRED",start);
        if (completion!=Completion.DEFAULT && action!=Action.COMMIT && action!=Action.ROLLBACK)
            throw new SqlProblem("TRANSACTION_COMPLETION_REQUIRED",start);
        boolean named=action==Action.SAVEPOINT || action==Action.ROLLBACK_TO || action==Action.RELEASE;
        int last=tokens.size()-1;
        String name=named?tokens.get(last).span.in(sql):null;
        if (named && (!name.matches("[A-Za-z][A-Za-z0-9_]{0,29}") ||
                IdentifierRules.requiresQuotes(name,profile.dialect,profile,IdentifierRules.Position.NAME)))
            throw new SqlProblem("TRANSACTION_SAVEPOINT_NAME_REQUIRED",tokens.get(last).span.start);
        int end=named?last-1:last-modeWords;
        List<Span> words=new ArrayList<>();
        for (int i=0;i<=end;i++) words.add(tokens.get(i).span);
        return new TransactionCommand(action,name,new Span(start,words.get(end).end),comments,completion,access,words);
    }

    private String evidence(DialectProfile profile) {
        return profile.dialect.id()+"@"+profile.version+" TRANSACTION "+action+" "+access+" "+completion;
    }

    private SqlPlan checked(String source,String candidate,DialectProfile from,DialectProfile to,
                            TransactionCommand verified,List<TextEdit> edits) throws SqlProblem {
        if (edits.isEmpty() || !matches(verified) || comments.size()!=verified.comments.size())
            throw new SqlProblem("TRANSACTION_CANDIDATE_CONTRACT_CHANGED",keywords.start);
        SqlVerifier.PatchCursor patch=new SqlVerifier.PatchCursor(source,candidate);
        List<TextEdit> result=new ArrayList<>(edits.size());
        String before=evidence(from),after=verified.evidence(to);
        for (TextEdit edit:edits) {
            Span changed=patch.accept(edit);
            if (!Rule.TRANSACTION_CONTROL.id.equals(edit.rule) || edit.range.start<keywords.start ||
                    edit.range.end>keywords.end || changed.start<verified.keywords.start ||
                    !edit.replacement.isEmpty() && changed.end>verified.keywords.end &&
                            !candidate.substring(verified.keywords.end,changed.end).trim().isEmpty())
                throw new SqlProblem("PATCH_RULE_SCOPE_MISMATCH",edit.range.start);
            result.add(edit.withEvidence(before,after));
        }
        patch.finish();
        int index=0,delta=0;
        for (int i=0;i<comments.size();i++) {
            Span a=comments.get(i).span,b=verified.comments.get(i).span;
            while (index<edits.size() && edits.get(index).range.end<=a.start) {
                TextEdit edit=edits.get(index++);
                delta+=edit.replacement.length()-edit.original.length();
            }
            if (index<edits.size() && edits.get(index).range.start<a.end ||
                    a.start+delta!=b.start || !a.in(source).equals(b.in(candidate)))
                throw new SqlProblem("TRANSACTION_CANDIDATE_CONTRACT_CHANGED",a.start);
        }
        return new SqlPlan(SqlPlan.Status.READY_STATIC,"",0,candidate,result);
    }

    private SqlPlan lower(String original,DialectProfile from,DialectProfile target) throws SqlProblem {
        try {
            TransactionCommand unchanged=read(original,target);
            if (matches(unchanged) && sameComments(unchanged))
                return new SqlPlan(SqlPlan.Status.UNCHANGED,"",0,original,Collections.emptyList());
        } catch (SqlProblem differentGrammar) {
            differentGrammar.requireRetryable();
            // Only the control keywords can be lowered. The target is read again below.
        }
        if (access!=Access.DEFAULT && target.dialect!=Dialect.POSTGRESQL &&
                !target.dialect.has(Dialect.Feature.START_TRANSACTION))
            throw new SqlProblem("TRANSACTION_ACCESS_MODE_REQUIRED",keywords.start);
        String nativeText=nativeKeywords(target.dialect);
        // A completion alias can retain the entire qualifier and comment sequence
        // when the destination accepts it under the same transaction contract.
        Span head=words.get(0);
        String keyword=head.in(original);
        if (Token.sameWord(keyword,"END") || Token.sameWord(keyword,"ABORT")) {
            String verb=Token.styleKeywords(keyword,nativeText);
            String candidate=original.substring(0,head.start)+verb+original.substring(head.end);
            TransactionCommand parsed=null;
            try { parsed=read(candidate,target); }
            catch (SqlProblem differentQualifiers) { differentQualifiers.requireRetryable(); }
            if (parsed!=null && matches(parsed))
                return checked(original,candidate,from,target,parsed,
                        Collections.singletonList(new TextEdit(head,keyword,verb,Rule.TRANSACTION_CONTROL.id)));
        }
        if (completion!=Completion.DEFAULT && nativeText!=null) {
            if (target.dialect==Dialect.POSTGRESQL || target.dialect.has(Dialect.Feature.START_TRANSACTION)) {
                nativeText+=chains()?" AND CHAIN":" AND NO CHAIN";
                if (target.dialect.has(Dialect.Feature.START_TRANSACTION)) nativeText+=" NO RELEASE";
            } else if (chains()) nativeText=null;
        }
        if (nativeText==null) throw new SqlProblem("TRANSACTION_TARGET_FORM_REQUIRED",keywords.start);
        if (action==Action.ROLLBACK_TO && target.dialect.has(Dialect.Feature.START_TRANSACTION) &&
                words.size()>=3 && Token.sameWord(words.get(1).in(original),"TRANSACTION") &&
                Token.sameWord(words.get(2).in(original),"TO")) {
            nativeText=words.size()==4?"ROLLBACK WORK TO SAVEPOINT":"ROLLBACK WORK TO";
        }
        if (nativeText.split(" ").length==words.size() ||
                comments.stream().anyMatch(t->t.span.start>=keywords.start && t.span.end<=keywords.end))
            return lowerWords(original,nativeText,from,target);
        String before=keywords.in(original);
        nativeText=preserveSpacing(before,nativeText);
        String candidate=original.substring(0,keywords.start)+nativeText+original.substring(keywords.end);
        TransactionCommand verified=read(candidate,target);
        return checked(original,candidate,from,target,verified,
                Collections.singletonList(new TextEdit(keywords,before,nativeText,Rule.TRANSACTION_CONTROL.id)));
    }

    private SqlPlan lowerWords(String source,String replacement,DialectProfile from,DialectProfile target) throws SqlProblem {
        String[] desired=replacement.split(" ");
        if (desired.length!=words.size()) {
            // Only named commands have a stable right anchor (the savepoint).
            // Keep every separator, including the terminator of a line comment.
            if (savepoint==null) throw new SqlProblem("TRANSACTION_TRIVIA_REQUIRED",keywords.start);
            String[] aligned=new String[words.size()];
            Arrays.fill(aligned,"");
            int shared=Math.min(desired.length,aligned.length);
            System.arraycopy(desired,0,aligned,0,shared);
            for (int i=shared;i<desired.length;i++) aligned[shared-1]+=" "+desired[i];
            desired=aligned;
        }
        List<TextEdit> edits=new ArrayList<>();
        StringBuilder text=new StringBuilder(source);
        for (int i=words.size()-1;i>=0;i--) {
            Span span=words.get(i);
            String old=span.in(source),next=desired[i];
            if (Token.sameWord(old,next)) continue;
            next=Token.styleKeywords(old,next);
            text.replace(span.start,span.end,next);
            edits.add(new TextEdit(span,old,next,Rule.TRANSACTION_CONTROL.id));
        }
        Collections.reverse(edits);
        String candidate=text.toString();
        TransactionCommand verified=read(candidate,target);
        return checked(source,candidate,from,target,verified,edits);
    }

    private String preserveSpacing(String before,String replacement) throws SqlProblem {
        String[] words=replacement.split(" ");
        StringBuilder result=new StringBuilder();
        int index=0;
        for (int start=0;start<before.length();index++) {
            int end=start;
            while (end<before.length() && Character.isLetter(before.charAt(end))) end++;
            if (end==start) throw new SqlProblem("TRANSACTION_TRIVIA_REQUIRED",keywords.start+start);
            String old=before.substring(start,end);
            if (index<words.length) {
                String word=words[index];
                result.append(Token.sameWord(old,word)?old:
                        Token.styleKeywords(old,word));
            }
            start=end;
            while (start<before.length() && Character.isWhitespace(before.charAt(start))) start++;
            if (index+1<words.length || start-end>1 || start>end && before.charAt(end)!=' ')
                result.append(before,end,start);
        }
        while (index<words.length) {
            String word=words[index++];
            result.append(' ').append(Token.styleKeywords(before,word));
        }
        return result.toString();
    }

    private String nativeKeywords(Dialect db) {
        switch (action) {
            case BEGIN: return db.has(Dialect.Feature.IMPLICIT_TRANSACTION)?null:db.has(Dialect.Feature.START_TRANSACTION)?"START TRANSACTION":"BEGIN TRANSACTION";
            case COMMIT: return "COMMIT";
            case ROLLBACK: return "ROLLBACK";
            case SAVEPOINT: return db==Dialect.SQLSERVER?"SAVE TRANSACTION":"SAVEPOINT";
            case ROLLBACK_TO: return db==Dialect.SQLSERVER?"ROLLBACK TRANSACTION":"ROLLBACK TO SAVEPOINT";
            case RELEASE: return db==Dialect.SQLSERVER || db.has(Dialect.Feature.IMPLICIT_TRANSACTION)?null:"RELEASE SAVEPOINT";
            default: return null;
        }
    }

    private boolean chains() { return completion==Completion.CHAIN; }

    private boolean matches(TransactionCommand other) {
        return action==other.action && access==other.access && chains()==other.chains() && Objects.equals(savepoint,other.savepoint);
    }

    private boolean sameComments(TransactionCommand candidate) {
        if (comments.size()!=candidate.comments.size()) return false;
        for (int i=0;i<comments.size();i++) {
            if (!comments.get(i).span.equals(candidate.comments.get(i).span)) return false;
        }
        return true;
    }
}
