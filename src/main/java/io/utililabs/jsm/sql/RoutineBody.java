package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.DecodedOffsets;
import io.utililabs.jsm.source.Span;
import java.util.*;

/** Offline evidence for a protected routine. Never feed procedural code to a SQL executor. */
final class RoutineBody {
    // A full buffer is never a complete expression. Reserve the final
    // token as an overflow sentinel, including inside procedural blocks.
    private static final int COMMAND_LIMIT=128;
    private final SqlEngine engine;
    private final DialectProfile profile;
    private final DialectProfile target;
    private final Set<List<String>> relations=new HashSet<>();
    private final Set<List<String>> writeTargets=new HashSet<>();
    private final Set<String> functions=new HashSet<>(),unmatched=new HashSet<>();
    private final java.util.function.BooleanSupplier cancelled;
    private int analyzed,writes,verifiedWrites,statements,dynamic=-1,issueOffset=-1;
    private int literalReads,literalWrites,staticCalls,literalCalls;
    private String issue="",subject="";

    private RoutineBody(SqlEngine engine,DialectProfile profile,DialectProfile target,java.util.function.BooleanSupplier cancelled) {
        this.engine=engine;
        this.profile=profile;
        this.target=target;
        this.cancelled=cancelled;
    }

    static SqlProblem inspect(String raw,ScriptLayout.Unit unit,DialectProfile profile,DialectProfile target,SqlEngine engine,
                              java.util.function.BooleanSupplier cancelled) throws SqlProblem {
        String kind=unit.keyword;
        RoutineBody body=new RoutineBody(engine,profile,target,cancelled);
        try {
            body.checkCancellation(0);
            if (raw.length()>262144) body.unresolved("ROUTINE_LENGTH_LIMIT",0);
            else if (unit.atomicSql!=null) body.region(raw,unit.atomicSql.start,unit.atomicSql.end,true);
            else if (profile.dialect==Dialect.POSTGRESQL) body.postgres(raw,kind);
            else body.scan(raw,0,false);
        } catch (SqlProblem problem) {
            body.unresolved(problem.getMessage(),problem.offset);
        }
        return evidence(body,"ROUTINE_"+kind+"_CONTRACT_REQUIRED","ROUTINE_"+kind);
    }

    static SqlProblem dynamicCommand(String raw,DialectProfile profile,DialectProfile target,SqlEngine engine,
                                     java.util.function.BooleanSupplier cancelled) {
        RoutineBody body=new RoutineBody(engine,profile,target,cancelled);
        body.dynamic=0;
        if (raw.length()>262144) body.unresolved("ROUTINE_LENGTH_LIMIT",0);
        else try {
            body.checkCancellation(0);
            SqlLexer lexer=new SqlLexer(raw,profile,SqlLexer.Templates.NONE);
            List<Token> tokens=new ArrayList<>(8);
            while (lexer.position()<raw.length() && tokens.size()<COMMAND_LIMIT) {
                Token token=lexer.next();
                if (!token.trivia()) tokens.add(token);
            }
            if (!tokens.isEmpty()) body.inspectLiteral(tokens,raw,0);
        } catch (SqlProblem problem) {
            body.unresolved(problem.getMessage(),problem.offset);
        }
        return evidence(body,"DYNAMIC_EXECUTION_CONTRACT_REQUIRED","");
    }

    private static SqlProblem evidence(RoutineBody body,String diagnostic,String scope) {
        if (body.fatal!=null) return body.fatal;
        StringJoiner flow=new StringJoiner(" → ");
        if (!scope.isEmpty()) flow.add(scope);
        if (body.analyzed>0) flow.add("STATIC_READ("+body.analyzed+")");
        if (body.verifiedWrites>0) flow.add("STATIC_WRITE("+body.verifiedWrites+")");
        if (!body.writeTargets.isEmpty()) flow.add("WRITE_TARGETS("+body.writeTargets.size()+")");
        if (body.staticCalls>0) flow.add("STATIC_CALL("+body.staticCalls+")");
        if (body.literalCalls>0) flow.add("DYNAMIC_LITERAL_CALL("+body.literalCalls+")");
        if (body.literalReads>0) flow.add("DYNAMIC_LITERAL_READ("+body.literalReads+")");
        if (body.literalWrites>0) flow.add("DYNAMIC_LITERAL_WRITE("+body.literalWrites+")");
        if (body.analyzed>0 || body.verifiedWrites>0 || body.literalReads>0 || body.literalWrites>0)
            flow.add("RELATIONS("+body.relations.size()+")").add("MAPPED_FUNCTIONS("+body.functions.size()+")");
        if (!body.functions.isEmpty()) flow.add("TARGET_SIGNATURE_MATCHES("+(body.functions.size()-body.unmatched.size())+")");
        if (body.writes>0) flow.add("WRITE_SITES("+body.writes+")");
        if (body.dynamic>=0) flow.add("DYNAMIC_EXECUTION");
        if (!body.issue.isEmpty()) flow.add(body.issue);
        int at=body.dynamic>=0?body.dynamic:Math.max(body.issueOffset,0);
        return new SqlProblem(diagnostic,at,body.dynamic>=0?"":body.subject,flow.toString());
    }

    private SqlProblem fatal;
    private void unresolved(String code,int at) {
        if (SqlProblem.interrupted(code) || code.endsWith("INTERNAL_FAILURE")) fatal=new SqlProblem(code,at);
        if (issueOffset<0) { issue=code; issueOffset=at; }
    }

    private void postgres(String raw,String kind) throws SqlProblem {
        SqlLexer lexer=new SqlLexer(raw,profile,SqlLexer.Templates.NONE);
        Token body=null;
        String prior="",language="";
        int ticks=0;
        while (lexer.position()<raw.length()) {
            if ((++ticks & 255)==0) checkCancellation(lexer.position());
            Token token=lexer.next();
            if (token.trivia()) continue;
            if (prior.equals("LANGUAGE")) language=word(token,raw);
            if (token.kind==Token.Kind.STRING && (prior.equals("AS") || kind.equals("BLOCK") ||
                    body!=null && prior.isEmpty())) {
                if (body!=null) { unresolved("ROUTINE_BODY_AMBIGUOUS",token.span.start); return; }
                body=token;
            }
            prior=word(token,raw);
        }
        if (body==null || !(language.equals("SQL") || language.equals("PLPGSQL") ||
                language.isEmpty() && kind.equals("BLOCK"))) {
            unresolved("ROUTINE_LANGUAGE_OR_BOUNDARY_REQUIRED",0);
            return;
        }
        char first=raw.charAt(body.span.start);
        if (first!='$') {
            if (first!='\'' && first!='e' && first!='E') {
                unresolved("ROUTINE_BODY_AMBIGUOUS",body.span.start);
                return;
            }
            if (first=='\'' && profile.backslash==DialectProfile.Backslash.UNKNOWN && body.span.in(raw).indexOf('\\')>=0)
                throw new SqlProblem("ROUTINE_BODY_AMBIGUOUS",body.span.start);
            DecodedOffsets offsets=new DecodedOffsets(body.span.start);
            StringBuilder decoded=new StringBuilder();
            LiteralQuotes.appendQuoted(body.span,raw,"ROUTINE_BODY_AMBIGUOUS",
                    first!='\'' || profile.backslash==DialectProfile.Backslash.ESCAPE,offsets,decoded);
            String text=decoded.toString();
            try { scan(text,0,language.equals("SQL")); }
            catch (SqlProblem problem) { unresolved(problem.getMessage(),problem.offset); }
            if (issueOffset>=0) issueOffset=offsets.start(Math.min(issueOffset,text.length()));
            if (dynamic>=0) dynamic=offsets.start(Math.min(dynamic,text.length()));
            if (fatal!=null) fatal=fatal.atOffset(offsets.start(Math.min(Math.max(0,fatal.offset),text.length())));
            return;
        }
        Span region=LiteralQuotes.rawBody(body.span,raw,profile.dialect);
        if (region==null) { unresolved("ROUTINE_BODY_AMBIGUOUS",body.span.start); return; }
        region(raw,region.start,region.end,language.equals("SQL"));
    }

    private void region(String raw,int begin,int end,boolean sqlBody) {
        try { scan(raw.substring(begin,end),begin,sqlBody); }
        catch (SqlProblem problem) { unresolved(problem.getMessage(),begin+problem.offset); }
    }

    private static String word(Token token,String text) {
        return token.kind==Token.Kind.WORD && token.span.end-token.span.start<=32?
                Token.keyword(token.span.in(text)):"";
    }

    private void scan(String text,int base,boolean sqlBody) throws SqlProblem {
        SqlLexer lexer=new SqlLexer(text,profile,SqlLexer.Templates.NONE);
        boolean boundary=sqlBody,entered=sqlBody;
        int start=-1,nesting=0;
        boolean afterOpen=false,cursorName=false,cursorQuery=false;
        String previous="";
        List<Token> command=null;
        int ticks=0;
        while (lexer.position()<text.length()) {
            if ((++ticks & 255)==0) checkCancellation(lexer.position());
            Token token=lexer.next();
            if (token.trivia()) continue;
            int at=token.span.start;
            if (token.kind==Token.Kind.EXECUTABLE_COMMENT || token.kind==Token.Kind.EXECUTABLE_BOUNDARY)
                throw new SqlProblem("ROUTINE_EXECUTABLE_COMMENT",at);
            if (token.kind==Token.Kind.SYMBOL && text.charAt(at)==';') {
                if (nesting>0) unresolved("ROUTINE_BODY_AMBIGUOUS",base+start);
                else if (start>=0) inspectStatement(text,start,at,base);
                if (command!=null) inspectCommand(command,text,at,base,sqlBody);
                command=null;
                if (fatal!=null) return;
                start=-1;
                boundary=entered;
                previous="";
                cursorName=cursorQuery=false;
                nesting=0;
                afterOpen=false;
                continue;
            }
            boolean symbol=token.kind==Token.Kind.SYMBOL;
            boolean open=symbol && text.charAt(at)=='(';
            if (start>=0) {
                if (nesting>0) {
                    if (open) nesting++;
                    else if (symbol && text.charAt(at)==')' && --nesting==0) {
                        inspectStatement(text,start,at,base);
                        if (fatal!=null) return;
                        start=-1;
                        previous="";
                        cursorName=cursorQuery=false;
                        afterOpen=false;
                    }
                }
                continue;
            }
            if (command!=null) {
                if (command.size()<COMMAND_LIMIT) command.add(token);
                continue;
            }
            String current=word(token,text);
            // A scalar subquery belongs to the enclosing expression, not the next
            // semicolon. Nested SELECTs inside a captured statement stay with its AST.
            boolean query=current.equals("SELECT") || current.equals("WITH");
            if (cursorQuery && !query && !open) {
                // OPEN ... FOR EXECUTE / OPEN ... FOR expression: capture the
                // operand as one command. Only a complete literal expression is inspectable.
                if (dynamic<0) dynamic=base+at;
                command=new ArrayList<>(8);
                command.add(token);
                boundary=false;
            } else if (query && (afterOpen || cursorQuery)) {
                countStatement(at);
                start=at;
                nesting=afterOpen?1:0;
                boundary=false;
            } else if (current.equals("BEGIN") || !entered && current.equals("AS") && profile.dialect==Dialect.SQLSERVER ||
                    entered && (current.equals("THEN") || current.equals("ELSE") || current.equals("LOOP") ||
                    previous.equals("RETURN") && current.equals("QUERY"))) {
                boundary=entered=true;
            } else if (boundary) {
                switch (current) {
                    case "EXEC": case "EXECUTE": case "PREPARE":
                        command=new ArrayList<>(8);
                        command.add(token);
                        break;
                    case "INSERT": case "UPDATE": case "DELETE": case "MERGE":
                    case "WITH": case "SELECT": case "CALL":
                        if (!current.equals("WITH") && !current.equals("SELECT") && !current.equals("CALL")) writes++;
                        countStatement(at);
                        start=at;
                        break;
                    default: break;
                }
                boundary=false;
            }
            afterOpen=open;
            cursorQuery=current.equals("FOR") && (previous.equals("CURSOR") || cursorName) ||
                    current.equals("IS") && cursorName;
            cursorName=(previous.equals("OPEN") || previous.equals("CURSOR")) &&
                    (token.kind==Token.Kind.WORD || token.kind==Token.Kind.IDENTIFIER);
            previous=current;
        }
        if (nesting>0) unresolved("ROUTINE_BODY_AMBIGUOUS",base+start);
        else if (start>=0) inspectStatement(text,start,text.length(),base);
        if (command!=null) inspectCommand(command,text,text.length(),base,sqlBody);
    }

    private void countStatement(int start) throws SqlProblem {
        if (++statements>Math.min(32,engine.limits.maxVariants))
            throw new SqlProblem("ROUTINE_STATEMENT_LIMIT",start);
    }

    private void inspectCommand(List<Token> command,String text,int end,int base,boolean sqlBody) throws SqlProblem {
        int start=command.get(0).span.start;
        if (profile.dialect==Dialect.SQLSERVER && command.size()>=4 &&
                ProcedureCall.systemStatement(command,text)<0 &&
                !word(command.get(0),text).equals("PREPARE") && command.get(2).span.in(text).equals(".") &&
                (command.get(1).kind==Token.Kind.WORD || command.get(1).kind==Token.Kind.IDENTIFIER)) {
            countStatement(start);
            inspectStatement(text,start,end,base);
            return;
        }
        if (dynamic<0) dynamic=base+start;
        if (!sqlBody) inspectLiteral(command,text,base);
    }

    // Dynamic commands remain read-only evidence. Never infer a statement
    // from the static prefix of an expression with unknown operands.
    private void inspectLiteral(List<Token> tokens,String text,int base) throws SqlProblem {
        String command=word(tokens.get(0),text);
        int n=tokens.size(),index;
        if (n>=COMMAND_LIMIT) {
            unresolved("ROUTINE_COMMAND_TOKEN_LIMIT",base+tokens.get(n-1).span.start);
            return;
        }
        if (n==1 && tokens.get(0).kind==Token.Kind.STRING && profile.dialect==Dialect.ORACLE)
            index=0;
        else switch (profile.dialect) {
            case POSTGRESQL:
                if (n<2 || !command.equals("EXECUTE")) return;
                if (n>2) { inspectConcatenation(tokens,1,n,text,base); return; }
                index=1;
                break;
            case SQLSERVER:
                int argument=ProcedureCall.systemStatement(tokens,text);
                if (argument>=0) {
                    if (n==argument+3 && tokens.get(argument).kind==Token.Kind.VARIABLE &&
                            Token.sameWord(tokens.get(argument).span.in(text),"@stmt") &&
                            "=".equals(tokens.get(argument+1).span.in(text))) argument+=2;
                    if (n!=argument+1 || tokens.get(argument).kind!=Token.Kind.STRING ||
                            !text.startsWith("N'",tokens.get(argument).span.start)) return;
                    index=argument;
                } else {
                    if (n<4 || !command.equals("EXEC") && !command.equals("EXECUTE") ||
                            !tokens.get(1).span.in(text).equals("(") || !tokens.get(n-1).span.in(text).equals(")")) return;
                    if (n>4) { inspectConcatenation(tokens,2,n-1,text,base); return; }
                    index=2;
                }
                break;
            case ORACLE: case MARIADB: case MYSQL:
                if ((profile.dialect==Dialect.ORACLE ||
                        profile.dialect==Dialect.MARIADB && profile.atLeast(10,11,0)) &&
                        n>3 && command.equals("EXECUTE") &&
                        word(tokens.get(1),text).equals("IMMEDIATE")) {
                    inspectConcatenation(tokens,2,n,text,base);
                    return;
                }
                if (profile.dialect!=Dialect.ORACLE && n==4 && command.equals("PREPARE") &&
                        tokens.get(1).kind==Token.Kind.WORD && word(tokens.get(2),text).equals("FROM")) index=3;
                else if (profile.dialect!=Dialect.MYSQL && n==3 && command.equals("EXECUTE") &&
                        word(tokens.get(1),text).equals("IMMEDIATE")) index=2;
                else return;
                break;
            default: return;
        }
        Token literal=tokens.get(index);
        if (literal.kind!=Token.Kind.STRING) return;
        int start=literal.span.start;
        countStatement(start);
        char first=text.charAt(start);
        Span region=LiteralQuotes.rawBody(literal.span,text,profile.dialect);
        if (region!=null) {
            if (region.start<region.end) inspectSql(region.in(text),base+region.start,null,true);
            return;
        }
        boolean escaped=profile.dialect==Dialect.POSTGRESQL && (first=='e' || first=='E');
        boolean national=profile.dialect==Dialect.SQLSERVER && (first=='N' || first=='n');
        boolean doubleQuoted=first=='"' && profile.doubleQuote==DialectProfile.DoubleQuote.STRING;
        if (first!='\'' && !escaped && !national && !doubleQuoted) return;
        if (!escaped && profile.backslash==DialectProfile.Backslash.UNKNOWN && literal.span.in(text).indexOf('\\')>=0)
            return;
        DecodedOffsets offsets=new DecodedOffsets(start);
        try {
            StringBuilder sql=new StringBuilder();
            LiteralQuotes.appendQuoted(literal.span,text,"ROUTINE_BODY_AMBIGUOUS",
                    escaped || profile.backslash==DialectProfile.Backslash.ESCAPE,offsets,sql);
            inspectSql(sql.toString(),base,offsets,true);
        } catch (SqlProblem problem) {
            unresolved(problem.getMessage(),base+problem.offset);
        }
    }

    private void inspectConcatenation(List<Token> tokens,int first,int end,String text,int base) throws SqlProblem {
        boolean server=profile.dialect==Dialect.SQLSERVER;
        boolean maria=profile.dialect==Dialect.MARIADB;
        // MariaDB EXECUTE IMMEDIATE accepts CONCAT expressions. Only commas
        // within a verified CONCAT call separate operands, never a USING list.
        BitSet calls=maria?new BitSet():null;
        int start=tokens.get(first).span.start;
        // Gaps between literals, including comments, consume no decoded storage.
        DecodedOffsets offsets=new DecodedOffsets(start);
        StringBuilder sql=new StringBuilder();
        int i=first,depth=0;
        // Parenthesized subexpressions may group the same concatenation.
        // EXEC's command-string grammar has its own outer parentheses only.
        while (i<end) {
            Token token=tokens.get(i++);
            boolean concat=maria && "CONCAT".equals(word(token,text));
            if (concat) {
                if (i==end || token.span.end!=tokens.get(i).span.start) return;
                token=tokens.get(i++);
                if (!"(".equals(token.span.in(text))) return;
            }
            if (!server && token.kind==Token.Kind.SYMBOL && "(".equals(token.span.in(text))) {
                if (maria) calls.set(depth,concat);
                if (++depth>engine.limits.maxParseDepth) {
                    unresolved("PARSE_DEPTH_LIMIT",base+token.span.start);
                    return;
                }
                if (i==end) return;
                continue;
            }
            if (token.kind!=Token.Kind.STRING) return;
            Span span=token.span;
            checkCancellation(span.start);
            Span raw=LiteralQuotes.rawBody(span,text,profile.dialect);
            int before=sql.length();
            if (raw!=null) {
                if (profile.dialect==Dialect.ORACLE && Token.upper(text.charAt(span.start))!='Q') return;
                offsets.start(before,raw.start);
                sql.append(text,raw.start,raw.end);
            } else {
                if (server?!text.startsWith("N'",span.start):text.charAt(span.start)!='\'') return;
                if (!server && profile.backslash==DialectProfile.Backslash.UNKNOWN && span.in(text).indexOf('\\')>=0) return;
                try {
                    LiteralQuotes.appendQuoted(span,text,"ROUTINE_BODY_AMBIGUOUS",
                            profile.backslash==DialectProfile.Backslash.ESCAPE,offsets,sql);
                } catch (SqlProblem invalid) {
                    unresolved(invalid.getMessage(),base+invalid.offset);
                    return;
                }
            }
            if (maria || profile.dialect==Dialect.ORACLE) {
                // Empty operands can be SQL NULL. Avoid inferring executable
                // text across a conversion with an unconfirmed character set.
                if (sql.length()==before) return;
                if (!maria && sql.length()>2000) {
                    unresolved("ROUTINE_LITERAL_LENGTH_LIMIT",base+span.start);
                    return;
                }
                for (int j=before;j<sql.length();j++) if (sql.charAt(j)>127) return;
            }
            if (server && sql.length()>4000) {
                unresolved("ROUTINE_LITERAL_LENGTH_LIMIT",base+span.start);
                return;
            }
            while (depth>0 && i<end && tokens.get(i).kind==Token.Kind.SYMBOL &&
                    ")".equals(tokens.get(i).span.in(text))) {
                depth--;
                i++;
            }
            if (i==end) break;
            Token operator=tokens.get(i++);
            if (operator.kind!=Token.Kind.SYMBOL || i>=end) return;
            if (maria) {
                if (depth==0 || !calls.get(depth-1) || !operator.span.in(text).equals(",")) return;
            } else if (server) {
                if (!operator.span.in(text).equals("+")) return;
            } else {
                Token second=tokens.get(i++);
                if (i>=end || operator.span.end!=second.span.start || !operator.span.in(text).equals("|") ||
                        !second.span.in(text).equals("|")) return;
            }
        }
        if (depth!=0 || sql.length()==0) return;
        countStatement(start);
        inspectSql(sql.toString(),base,offsets,true);
    }

    private void inspectStatement(String text,int start,int end,int base) {
        inspectSql(text.substring(start,end),base+start,null,false);
    }

    private void checkCancellation(int position) throws SqlProblem {
        SqlSyntax.checkpoint(position,cancelled);
    }

    private void inspectSql(String text,int base,DecodedOffsets offsets,boolean embedded) {
        java.util.function.IntUnaryOperator location=offset->{
            int index=Math.max(0,Math.min(text.length(),offset));
            return base+(offsets==null?index:offsets.start(index));
        };
        try {
            checkCancellation(0);
            SqlLexer lexer=new SqlLexer(text,profile,SqlLexer.Templates.NONE);
            while (lexer.position()<text.length()) {
                Token first=lexer.next();
                if (first.trivia()) continue;
                String keyword=word(first,text);
                if (keyword.equals("CALL") || profile.dialect==Dialect.SQLSERVER &&
                        (keyword.equals("EXEC") || keyword.equals("EXECUTE"))) {
                    engine.planNativeCall(text,profile,target);
                    if (embedded) literalCalls++;
                    else staticCalls++;
                    return;
                }
                break;
            }
            QueryContract query=engine.routineStatement(text,profile,
                    issue->unresolved(issue.getMessage(),location.applyAsInt(issue.offset)));
            for (QueryContract.Relation relation:query.relations)
                if (relation.sourceQuery<0) relations.add(relation.identity);
            // A shared contract may occur with different inputs and omitted defaults. Check each call.
            for (Map.Entry<Span,MappedFunction> entry:query.mappedFunctions.entrySet()) {
                Span span=entry.getKey();
                checkCancellation(span.start);
                MappedFunction call=entry.getValue();
                String id=call.contractId();
                functions.add(id);
                try {
                    engine.verifyRoutineDependency(call,target,span.start);
                } catch (SqlProblem failure) {
                    failure.requireRetryable();
                    unmatched.add(id);
                    if (issueOffset<0) subject=failure.subject;
                    unresolved(failure.getMessage(),location.applyAsInt(failure.offset));
                }
            }
            if (query.mutation==null) {
                if (embedded) literalReads++;
                else analyzed++;
            } else {
                if (embedded) literalWrites++;
                else verifiedWrites++;
                writeTargets.add(query.mutation.table.name);
            }
        } catch (SqlProblem problem) {
            if (issueOffset<0) subject=problem.subject;
            unresolved(problem.getMessage(),location.applyAsInt(problem.offset));
        } catch (RuntimeException defect) {
            SqlPlan failed=SqlPlan.internalFailure(text,defect,location.applyAsInt(0));
            fatal=new SqlProblem(failed.diagnostic,failed.offset,failed.subject);
        }
    }
}
