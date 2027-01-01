package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.*;
import java.util.*;

/** The candidate is parsed anew under its own dialect and compared at the token and result levels. */
final class SqlVerifier {
    /** Compare untouched gaps and edit payloads before accepting grammar-specific ownership. */
    static final class PatchCursor {
        private final String source,target;
        private int prior,out;
        private TextEdit previous;

        PatchCursor(String source,String target) { this.source=source; this.target=target; }

        private static boolean orderedPair(TextEdit left,TextEdit right) {
            if (!right.followsEdit(left)) return false;
            if (left.rule.equals(Rule.NULL_ORDER.id)) return right.rule.equals(Rule.ROW_LIMIT.id);
            if (!left.rule.equals(Rule.POSTFIX_CAST.id)) return false;
            if (left.replacement.equals(")")) return right.rule.equals(Rule.PROJECTION_LABEL.id);
            return left.replacement.startsWith("CAST(") &&
                    (right.rule.equals(Rule.JOIN_KEY_QUALIFIER.id) || right.rule.equals(Rule.MAPPED_OBJECT.id));
        }

        Span accept(TextEdit edit) throws SqlProblem {
            SqlSyntax.checkpoint(prior);
            if (edit==null || edit.range==null) throw new SqlProblem("PATCH_CONFLICT",prior);
            if (!edit.matchesSource(source)) throw new SqlProblem("PATCH_UNOWNED_CONTENT",prior);
            Span range=edit.range;
            if (range.start<prior || previous!=null && range.equals(previous.range) &&
                    (range.start!=range.end || previous.replacement.isEmpty() || edit.replacement.isEmpty() ||
                    !orderedPair(previous,edit)))
                throw new SqlProblem("PATCH_CONFLICT",range.start);
            int gap=range.start-prior;
            if (!target.regionMatches(out,source,prior,gap)) throw new SqlProblem("PATCH_UNOWNED_CONTENT",prior);
            // Advance only after all checks. A rejected edit must not shift
            // the coordinate map for a subsequent independent candidate.
            int start=out+gap;
            if (!target.startsWith(edit.replacement,start)) throw new SqlProblem("PATCH_CANDIDATE_MISMATCH",range.start);
            if (edit.original.equals(edit.replacement) || !Rule.registered(edit.rule))
                throw new SqlProblem("PATCH_RULE_SCOPE_MISMATCH",range.start);
            previous=edit;
            prior=range.end;
            out=start+edit.replacement.length();
            return new Span(start,out);
        }

        void finish() throws SqlProblem {
            int tail=source.length()-prior;
            if (target.length()-out!=tail || !target.regionMatches(out,source,prior,tail))
                throw new SqlProblem("PATCH_UNOWNED_CONTENT",prior);
        }
    }
    private static boolean blockBoundaryChanged(String raw,DialectProfile destination) throws SqlProblem {
        try {
            Token token=new SqlLexer(raw,destination,SqlLexer.Templates.NONE).next();
            return token.span.end!=raw.length();
        } catch (SqlProblem error) {
            if ("UNCLOSED_COMMENT".equals(error.getMessage())) return true;
            throw error;
        }
    }

    private static boolean validLineOpening(String sql,int body,Dialect target,String candidate) {
        // A container can reserve '#'. Both alternatives must consume exactly
        // the declared delimiter, with the payload verified by the token walk.
        return target.hashComments() && candidate.equals("-- ") ||
                candidate.equals(CommentRules.lineDelimiter(sql,body,target));
    }

    static boolean ownsDelimiter(String sql,Token comment,DialectProfile destination,TextEdit edit) throws SqlProblem {
        Span range=edit.range;
        Dialect target=destination.dialect;
        if (comment.kind==Token.Kind.COMMENT && !target.has(Dialect.Feature.LF_LINE_COMMENT) &&
                range.start==range.end && range.start>comment.span.start && range.start<comment.span.end &&
                !sql.startsWith("/*",comment.span.start) && sql.charAt(range.start-1)=='\r')
            return edit.replacement.equals(CommentRules.lineDelimiter(sql,range.start,target));
        if ((comment.kind==Token.Kind.COMMENT || comment.kind==Token.Kind.EXECUTABLE_COMMENT) &&
                sql.startsWith("/*",comment.span.start) &&
                (range.start!=comment.span.start || CommentRules.endsLine(sql,comment))) {
            if (target.nestedComments() && comment.kind==Token.Kind.COMMENT &&
                    range.start==comment.span.end-2 && range.start==range.end && !edit.replacement.isEmpty() &&
                    !CommentRules.endsLine(sql,comment) && sql.charAt(range.start-1)!='/' &&
                    (edit.replacement.length()&1)==0 && edit.replacement.length()<=8192) {
                for (int i=0;i<edit.replacement.length();i+=2)
                    if (!edit.replacement.startsWith("*/",i)) return false;
                return blockBoundaryChanged(comment.span.in(sql),destination);
            }
            // The opening edge proves that the source block needs shielding. Interior
            // insertions must start physical lines. The target token walk checks every line.
            if (range.start!=comment.span.start) {
                int end=comment.span.end-2;
                if (range.start<comment.span.start+2 || range.start>end) return false;
                char prev=sql.charAt(range.start-1);
                boolean newline=prev=='\n' || prev=='\r' && !target.has(Dialect.Feature.LF_LINE_COMMENT) &&
                        sql.charAt(range.start)!='\n';
                boolean opening=validLineOpening(sql,range.start,target,edit.replacement);
                if (range.start==end) return range.end==comment.span.end && edit.original.equals("*/") &&
                        (newline?opening:edit.replacement.isEmpty());
                return newline && range.start==range.end && opening;
            }
            String raw=comment.span.in(sql);
            if (!blockBoundaryChanged(raw,destination) &&
                    !CommentRules.needsLineBoundary(raw,destination)) return false;
            return edit.original.equals("/*") && validLineOpening(raw,2,target,edit.replacement);
        }
        return comment.span.start==range.start &&
                (edit.original.equals("--") && target.hashComments() &&
                        validLineOpening(sql,range.end,target,edit.replacement) &&
                        !target.dashComment(comment.span.in(sql),2) ||
                 edit.original.equals("#") && !target.hashComments() &&
                         edit.replacement.equals(CommentRules.lineDelimiter(sql,range.end,target)) ||
                 edit.original.equals("--") && target.has(Dialect.Feature.LINE_HINT) &&
                         sql.startsWith("+",range.end) && edit.replacement.equals("-- "));
    }

    private static final class ShieldEnd {
        final int index,spaces,padding;
        ShieldEnd(int index,int spaces) { this(index,spaces,0); }
        ShieldEnd(int index,int spaces,int padding) {
            this.index=index; this.spaces=spaces; this.padding=padding;
        }
    }

    static boolean shielded(String source,Token a,String target,Token b,Dialect dialect) {
        return (a.kind==Token.Kind.COMMENT || a.kind==Token.Kind.EXECUTABLE_COMMENT) &&
                !target.startsWith("/*",b.span.start) &&
                (source.startsWith("/*",a.span.start) || !dialect.has(Dialect.Feature.LF_LINE_COMMENT) &&
                        a.span.in(source).indexOf('\r')>=0);
    }

    static int verifyShieldedCall(String source,Token comment,String target,Dialect dialect,
                                  List<Token> tokens,int start,int expectedEnd) throws SqlProblem {
        return verifyShield(source,comment,target,dialect,tokens,start,expectedEnd).index;
    }

    /** Match source payload and newline bytes to consecutive, independently lexed line comments. */
    private static ShieldEnd verifyShield(String source,Token block,String target,Dialect dialect,List<Token> tokens,int index,
                                          int expectedEnd) throws SqlProblem {
        if (index<0 || index>=tokens.size()) throw new SqlProblem("COMMENT_EXECUTION_BOUNDARY_CHANGED",block.span.start);
        ShieldEnd end=matchShield(source,block,target,dialect,tokens,index);
        int actual=end.spaces==0?tokens.get(end.index-1).span.end:tokens.get(end.index).span.start+end.spaces;
        if (actual-end.padding!=expectedEnd) throw new SqlProblem("COMMENT_EXECUTION_BOUNDARY_CHANGED",block.span.start);
        return end;
    }

    private static ShieldEnd matchShield(String source,Token block,String target,Dialect dialect,List<Token> tokens,int index)
            throws SqlProblem {
        boolean multiline=source.startsWith("/*",block.span.start);
        int cursor=tokens.get(index).span.start,body=block.span.start+(source.charAt(block.span.start)=='#'?1:2);
        int end=block.span.end-(multiline?2:0);
        while (index<tokens.size()) {
            SqlSyntax.checkpoint(cursor);
            String delimiter=dialect.hashComments()?(target.startsWith("-- ",cursor) ||
                    body<end && source.charAt(body)=='{'?"-- ":"#"):
                    dialect.has(Dialect.Feature.LINE_HINT) && body<end && source.charAt(body)=='+'?"-- ":"--";
            Token line=tokens.get(index++);
            if (line.kind!=Token.Kind.COMMENT || line.span.start!=cursor ||
                    !target.startsWith(delimiter,cursor)) break;
            int size=line.span.end-cursor-delimiter.length();
            if (multiline && size>end-body) {
                // The line lexer absorbs trailing spaces from the next source
                // token. Verify those bytes independently of the comment body.
                int padding=size-(end-body);
                if (padding!=CommentRules.paddingEnd(source,block.span.end)-block.span.end ||
                        !CommentRules.endsLine(source,block) || !CommentRules.endsLine(target,line) ||
                        !source.regionMatches(body,target,cursor+delimiter.length(),end-body) ||
                        !source.regionMatches(block.span.end,target,line.span.end-padding,padding)) break;
                return new ShieldEnd(index,0,padding);
            }
            if (size<0 || size>end-body || !source.regionMatches(body,target,cursor+delimiter.length(),size)) break;
            body+=size;
            // A trailing CR can join the following line terminator in the whitespace token.
            if (!multiline || dialect.has(Dialect.Feature.LF_LINE_COMMENT)) {
                int tail=body;
                while (tail<end && source.charAt(tail)=='\r') tail++;
                if (tail==end && tail>body && index<tokens.size() && CommentRules.endsLine(source,block)) {
                    Token space=tokens.get(index);
                    int length=tail-body;
                    if (space.kind!=Token.Kind.SPACE || space.span.start!=line.span.end ||
                            space.span.end-space.span.start<length ||
                            !source.regionMatches(body,target,line.span.end,length)) break;
                    return space.span.end-space.span.start==length?new ShieldEnd(index+1,0):new ShieldEnd(index,length);
                }
            }
            if (body==end) {
                if (CommentRules.endsLine(source,block) && CommentRules.endsLine(target,line)) return new ShieldEnd(index,0);
                break;
            }
            if (index==tokens.size()) break;
            Token gap=tokens.get(index++);
            if (gap.kind!=Token.Kind.SPACE || gap.span.start!=line.span.end) break;
            char c=source.charAt(body);
            if (c!='\n' && c!='\r') break;
            int length=c=='\r' && body+1<end && source.charAt(body+1)=='\n'?2:1;
            if (!multiline) while (body+length<end && source.charAt(body+length)=='\r') length++;
            if (gap.span.end-gap.span.start!=length || !source.regionMatches(body,target,gap.span.start,length)) break;
            body+=length;
            cursor=gap.span.end;
        }
        throw new SqlProblem("COMMENT_EXECUTION_BOUNDARY_CHANGED",block.span.start);
    }

    private static final class PatchTrivia {
        final Set<Span> removed=new HashSet<>(),generated=new HashSet<>();
        // A translated literal still participates in token attachment and order.
        final Map<Span,Span> literals=new HashMap<>();
    }

    /** Paired grammar slots from independent parses. A patch must consume exactly one changed role. */
    private static final class Roles {
        private final SqlSyntax source,target;
        private final Map<Span,Span> changes=new HashMap<>();
        private Map<Span,Span> deletions;
        private Map<Span,java.util.function.Consumer<Span>> evidence;
        Roles(SqlSyntax source,SqlSyntax target) {
            this.source=source;
            this.target=target;
        }
        void pair(Span original,Span candidate) throws SqlProblem {
            if (original==null && candidate==null) return;
            if (original==null || candidate==null || !Span.scalarRange(source.sql,original.start,original.end) ||
                    !Span.scalarRange(target.sql,candidate.start,candidate.end))
                throw new SqlProblem("PATCH_ROLE_CHANGED",original==null?0:original.start);
            int length=original.end-original.start;
            if (length==candidate.end-candidate.start &&
                    source.sql.regionMatches(original.start,target.sql,candidate.start,length)) return;
            if (source.dialect==target.dialect || deletions!=null && deletions.containsKey(original) ||
                    changes.putIfAbsent(original,candidate)!=null)
                throw new SqlProblem("PATCH_ROLE_CHANGED",original.start);
        }
        void pair(Span original,Span candidate,QueryContract before,TypedValue left,QueryContract after,TypedValue right)
                throws SqlProblem {
            pair(original,candidate);
            if (original!=null && changes.containsKey(original)) record(original,before,left,after,right);
        }
        void record(Span original,QueryContract before,TypedValue left,QueryContract after,TypedValue right) {
            if (evidence==null) evidence=new HashMap<>();
            evidence.put(original,candidate->{
                before.verifiedRoles.put(original,left.operationEvidence()+" -> "+left.domainEvidence());
                after.verifiedRoles.put(candidate,right.operationEvidence()+" -> "+right.domainEvidence());
            });
        }
        void pairEvidence(Span original,Span candidate,QueryContract before,java.util.function.Supplier<String> left,
                          QueryContract after,java.util.function.Supplier<String> right) throws SqlProblem {
            pair(original,candidate);
            if (original==null || !changes.containsKey(original)) return;
            if (evidence==null) evidence=new HashMap<>();
            evidence.put(original,accepted->{
                before.verifiedRoles.put(original,left.get());
                after.verifiedRoles.put(accepted,right.get());
            });
        }
        void deletedAfter(Span original,int anchor,QueryContract before,TypedValue left,
                          QueryContract after,TypedValue right) throws SqlProblem {
            deletedAfter(original,anchor);
            record(original,before,left,after,right);
        }

        void deletedAfter(Span original,int anchor) throws SqlProblem {
            if (original==null || original.start==original.end || !Span.scalarRange(source.sql,original.start,original.end) ||
                    !Span.scalarRange(target.sql,anchor,anchor))
                throw new SqlProblem("PATCH_ROLE_CHANGED",original==null?0:original.start);
            int lo=0,hi=target.active.size();
            while (lo<hi) {
                int mid=(lo+hi)>>>1;
                if (target.active.get(mid).span.start<anchor) lo=mid+1; else hi=mid;
            }
            if (lo==0 || target.active.get(lo-1).span.end!=anchor)
                throw new SqlProblem("PATCH_ROLE_CHANGED",original.start);
            int end=lo==target.active.size()?target.sql.length():target.active.get(lo).span.start;
            if (deletions==null) deletions=new HashMap<>();
            if (changes.containsKey(original) || deletions.putIfAbsent(original,new Span(anchor,end))!=null)
                throw new SqlProblem("PATCH_ROLE_CHANGED",original.start);
        }

        boolean consumes(Span original,Span candidate) {
            if (!match(original,candidate)) return false;
            if (evidence!=null) {
                java.util.function.Consumer<Span> accepted=evidence.remove(original);
                if (accepted!=null) accepted.accept(candidate);
            }
            return true;
        }
        private boolean match(Span original,Span candidate) {
            if (deletions!=null && candidate.start==candidate.end) {
                Span gap=deletions.get(original);
                if (gap!=null && gap.start<=candidate.start && candidate.start<=gap.end) {
                    deletions.remove(original);
                    return true;
                }
            }
            return changes.remove(original,candidate);
        }
        boolean isEmpty() { return changes.isEmpty() && (deletions==null || deletions.isEmpty()); }
        boolean contains(Span original) { return changes.containsKey(original); }
    }

    private static Map<Span,Integer> orderSlots(List<OrderKey> ordering) {
        Map<Span,Integer> slots=new HashMap<>();
        for (int i=0;i<ordering.size();i++) {
            OrderKey key=ordering.get(i);
            slots.put(new Span(key.anchor,key.anchor),i);
            if (key.rank!=null && key.rankExpression()!=null) slots.put(key.rank,i);
            if (key.keyword!=null) { slots.put(key.keyword,i); slots.put(key.placement,i); }
        }
        return slots;
    }

    private static void sameCount(List<?> left,List<?> right) throws SqlProblem {
        if (left.size()!=right.size()) throw new SqlProblem("PATCH_ROLE_CHANGED",0);
    }
    static QueryContract verify(SqlSyntax original, QueryContract expected, SqlSyntax target, SchemaCatalog schema,
                                List<TextEdit> edits) throws SqlProblem {
        return verify(original,expected,target,schema,edits,null);
    }

    static QueryContract verify(SqlSyntax original, QueryContract expected, SqlSyntax target, SchemaCatalog schema,
                                List<TextEdit> edits,SequenceValue.Session session) throws SqlProblem {
        requirePatchEntries(edits);
        verifyLexicalContract(original,target);
        if (schema==null && expected!=null) throw new SqlProblem("VERIFICATION_CONTRACT_MISMATCH",0);
        if ((original.ast==null)!=(expected==null) || expected!=null &&
                (expected.argumentProjection || !expected.describes(original) || !expected.analyzedFor(target.profile)))
            throw new SqlProblem("SOURCE_CONTRACT_MISMATCH",0);
        QueryContract actual=null;
        if (expected!=null) {
            expected.requireGrammar();
            // Direct verification callers must honor the same schema provenance
            // and expiration rules as migration sessions.
            schema.requireProfile(target.profile);
            requireSequenceSession(expected,session,original,target);
            try {
                actual=QueryReader.read(target,target.dialect,schema);
                actual.requireGrammar();
                requireSequenceSession(actual,session,original,target);
            } catch (SqlProblem problem) {
                problem.requireRetryable();
                throw rejectedTarget(problem,original.sql,target.sql,edits,schema);
            }
        }
        return verifyMatched(original,expected,target,actual,edits);
    }

    // A parser rejection has no verified target tree. Check the entire
    // coordinate map before using it to attribute the failure to the source.
    static SqlProblem rejectedTarget(SqlProblem problem,String source,String candidate,List<TextEdit> edits,
                                     SchemaCatalog schema) throws SqlProblem {
        if (problem==null || problem.getMessage()==null) return new SqlProblem("VERIFICATION_CONTRACT_MISMATCH",0);
        if (SqlProblem.interrupted(problem.getMessage()) || problem.getMessage().endsWith("INTERNAL_FAILURE"))
            return problem;
        if (source==null || candidate==null || edits==null) return new SqlProblem("PATCH_CONFLICT",0);
        PatchCursor failed=new PatchCursor(source,candidate);
        for (TextEdit edit:edits) failed.accept(edit);
        failed.finish();
        return problem.inSource(edits,schema);
    }

    // Validate list structure before profile dispatch. Payload, ownership and
    // coordinate checks stay in PatchCursor and run once on the selected path.
    private static void requirePatchEntries(List<TextEdit> edits) throws SqlProblem {
        if (edits==null) throw new SqlProblem("PATCH_CONFLICT",0);
        int prior=0,count=0;
        for (TextEdit edit:edits) {
            if ((++count&1023)==0) SqlSyntax.checkpoint(prior);
            if (edit==null || edit.range==null) throw new SqlProblem("PATCH_CONFLICT",prior);
            prior=Math.max(0,edit.range.end);
        }
    }

    private static void requireSequenceSession(QueryContract contract,SequenceValue.Session session,
                                               SqlSyntax original,SqlSyntax target) throws SqlProblem {
        for (SequenceValue value:contract.sequenceCalls.values())
            value.requireSession(session,original.profile,target.profile);
    }

    static void verifyLexicalContract(SqlSyntax original,SqlSyntax target) throws SqlProblem {
        if (original==null || target==null) throw new SqlProblem("VERIFICATION_CONTRACT_MISMATCH",0);
        if (!original.matchesCounterpart(target.profile))
            throw new SqlProblem("VERIFICATION_CONTRACT_MISMATCH",0,"TARGET_PROFILE","TARGET PROFILE");
        if (!target.matchesCounterpart(original.profile))
            throw new SqlProblem("VERIFICATION_CONTRACT_MISMATCH",0,"SOURCE_PROFILE","SOURCE PROFILE");
        original.verifyBindings(target);
        original.verifyExecutableScopes(target);
        // A missing statement has no semantic tree to compare. Diagnose the
        // execution change before dispatching the target to a statement reader.
        if (original.ast==null && target.ast!=null) throw new SqlProblem("INACTIVE_SQL_ACTIVATED",0);
        if (original.ast!=null && target.ast==null)
            throw new SqlProblem("ACTIVE_SQL_DEACTIVATED",original.active.get(0).span.start);
    }

    static QueryContract verifyParsed(SqlSyntax original,QueryContract expected,SqlSyntax target,QueryContract actual,
                                      List<TextEdit> edits) throws SqlProblem {
        return verifyTrees(original,expected,target,actual,edits,false);
    }

    static void verifyArguments(SqlSyntax original,QueryContract expected,SqlSyntax target,QueryContract actual,
                                List<TextEdit> edits) throws SqlProblem {
        verifyTrees(original,expected,target,actual,edits,true);
    }

    private static QueryContract verifyTrees(SqlSyntax original,QueryContract expected,SqlSyntax target,
                                             QueryContract actual,List<TextEdit> edits,boolean arguments) throws SqlProblem {
        requirePatchEntries(edits);
        if (arguments && expected==null || original==null || target==null || (original.ast==null)!=(expected==null) || (target.ast==null)!=(actual==null) ||
                (expected==null)!=(actual==null) || expected!=null &&
                (expected==actual || original==target || expected.argumentProjection!=arguments || actual.argumentProjection!=arguments ||
                        !expected.describes(original) || !expected.analyzedFor(target.profile) ||
                        !actual.describes(target) || !actual.analyzedFor(target.profile,original.profile)))
            throw new SqlProblem("VERIFICATION_CONTRACT_MISMATCH",0);
        verifyLexicalContract(original,target);
        if (expected!=null) {
            expected.requireGrammar();
            actual.requireGrammar();
            // A pre-parsed procedure argument has no script allocation history.
            requireSequenceSession(expected,null,original,target);
            requireSequenceSession(actual,null,original,target);
        }
        return verifyMatched(original,expected,target,actual,edits);
    }

    private static QueryContract verifyMatched(SqlSyntax original,QueryContract expected,SqlSyntax target,QueryContract actual,
                                               List<TextEdit> edits) throws SqlProblem {
        if (expected==null) return compareParsed(original,null,target,null,edits);
        // A rejected candidate must not replace earlier evidence on a reused
        // source contract, even if some individual roles already matched.
        Map<Span,String> priorSource=expected.verifiedRoles,priorTarget=actual.verifiedRoles;
        expected.verifiedRoles=new HashMap<>();
        actual.verifiedRoles=new HashMap<>();
        boolean accepted=false;
        try {
            QueryContract verified=compareParsed(original,expected,target,actual,edits);
            accepted=true;
            return verified;
        } finally {
            if (!accepted) {
                expected.verifiedRoles=priorSource;
                actual.verifiedRoles=priorTarget;
            }
        }
    }

    private static QueryContract compareParsed(SqlSyntax original,QueryContract expected,SqlSyntax target,
                                               QueryContract actual,List<TextEdit> edits) throws SqlProblem {
        PatchTrivia trivia=verifyOwnedEdits(original,expected,target,actual,edits);
        if (expected!=null && (original.ast==target.ast || expected.sharesParse(actual)))
            throw new SqlProblem("VERIFICATION_CONTRACT_MISMATCH",0,"SHARED_AST","INDEPENDENT TARGET PARSE");
        List<Token> protectedTarget=new ArrayList<>();
        for (Token token:target.tokens) if (protectedToken(token) &&
                !trivia.generated.contains(token.span)) protectedTarget.add(token);
        CommentRules.Attachments attachments=new CommentRules.Attachments(edits);
        int index=0,spaceConsumed=0,padding=0;
        int visited=0;
        for (Token a:original.tokens) {
            if ((visited++ & 1023)==0) SqlSyntax.checkpoint(a.span.start);
            if (padding>0) {
                if (a.kind!=Token.Kind.SPACE || a.span.end-a.span.start<padding || trivia.removed.contains(a.span))
                    throw new SqlProblem("COMMENT_EXECUTION_BOUNDARY_CHANGED",a.span.start);
                int start=a.span.start+padding;
                padding=0;
                if (start==a.span.end) continue;
                a=new Token(Token.Kind.SPACE,start,a.span.end);
            }
            if (!protectedToken(a) || trivia.removed.contains(a.span)) continue;
            if (index==protectedTarget.size()) throw new SqlProblem("TOKEN_BOUNDARY_CHANGED",a.span.start);
            Token b=protectedTarget.get(index);
            if (attachments.mappedStart(a.span)!=b.span.start+spaceConsumed)
                throw new SqlProblem("TOKEN_ATTACHMENT_CHANGED",a.span.start);
            int length=a.span.end-a.span.start;
            if (a.kind==Token.Kind.SPACE && b.kind==Token.Kind.SPACE) {
                if (length>b.span.end-b.span.start-spaceConsumed ||
                        !original.sql.regionMatches(a.span.start,target.sql,b.span.start+spaceConsumed,length))
                    throw new SqlProblem("TRIVIA_OR_BIND_CHANGED",a.span.start);
                spaceConsumed+=length;
                if (b.span.start+spaceConsumed==b.span.end) { index++; spaceConsumed=0; }
                continue;
            }
            index++;
            if (original.inactiveComment(a) || target.inactiveComment(b) ||
                    a.kind==Token.Kind.EXECUTABLE_BOUNDARY || b.kind==Token.Kind.EXECUTABLE_BOUNDARY) {
                if (original.inactiveComment(a)!=target.inactiveComment(b))
                    throw new SqlProblem("COMMENT_EXECUTION_BOUNDARY_CHANGED",a.span.start);
                if (shielded(original.sql,a,target.sql,b,target.dialect)) {
                    ShieldEnd end=verifyShield(original.sql,a,target.sql,target.dialect,protectedTarget,index-1,attachments.mappedEnd(a,b));
                    index=end.index;
                    spaceConsumed=end.spaces;
                    padding=end.padding;
                } else attachments.verify(original.sql,a,target.sql,b,target.profile);
            } else {
                if (a.kind!=b.kind) throw new SqlProblem("TRIVIA_OR_BIND_CHANGED",a.span.start);
                if (length!=b.span.end-b.span.start || !original.sql.regionMatches(a.span.start,target.sql,b.span.start,length)) {
                    if (a.kind==Token.Kind.STRING && trivia.literals.remove(a.span,b.span)) continue;
                    FormattedTimestamp.Slot slot=expected==null?null:expected.formats.get(a.span);
                    if (a.kind!=Token.Kind.STRING || slot==null || slot.role!=FormattedTimestamp.Role.MASK ||
                            !slot.matches(actual.formats.get(b.span))) throw new SqlProblem("TRIVIA_OR_BIND_CHANGED",a.span.start);
                }
            }
        }
        if (!trivia.literals.isEmpty() || padding!=0 || index!=protectedTarget.size()) throw new SqlProblem("TOKEN_BOUNDARY_CHANGED",original.sql.length());
        if (expected==null) return null;
        expected.verify(actual);
        if (original.prepared) {
            expected.requirePreparedResult();
            try { actual.requirePreparedResult(); }
            catch (SqlProblem problem) { throw problem.inSource(edits,null); }
        }
        return actual;
    }

    // The verifier receives a candidate and a plan independently. Check both the untouched text
    // and the grammatical role of each rewritten span in the two independently parsed trees.
    private static PatchTrivia verifyOwnedEdits(SqlSyntax source,QueryContract before,SqlSyntax target,
                                         QueryContract after,List<TextEdit> edits) throws SqlProblem {
        PatchTrivia trivia=new PatchTrivia();
        SqlCursor targetIndex=new SqlCursor(target);
        Map<Span,Condition> directComparisons=new HashMap<>();
        Map<Span,String> nullComparisonEdits=verifiedNullComparisons(source,before,target,after,directComparisons);
        Roles rowLimitEdits=pageRoles(source,before,target,after);
        JoinProof joins=new JoinProof(source,before,target,after);
        Map<Span,String> requiredOwners=before==null?Collections.emptyMap():new HashMap<>(before.requiredOwners);
        // Resolve the destination search path again. A source-side owner
        // is not, by itself, permission to insert a schema qualifier.
        if (before!=null) for (Map.Entry<Span,List<String>> owner:before.implicitOwners.entrySet()) {
            if (after.requiresQualification(owner.getValue()))
                requiredOwners.put(owner.getKey(),owner.getValue().get(0));
        }
        Map<Span,String> usingKeys=before==null?Collections.emptyMap():new HashMap<>(before.usingKeyQualifiers);
        InsertProof inserts=new InsertProof(source,before,target,after);
        Roles mutationJoinEdits=new Roles(source,target);
        if (before!=null && before.mutationJoin!=null && target.dialect!=Dialect.POSTGRESQL) {
            MutationJoin x=before.mutationJoin;
            Span y=after==null?null:after.mutationPredicate;
            if (y==null || after.mutation==null || after.mutation.predicate==null ||
                    after.mutation.predicate.op!=Condition.Op.EXISTS || after.mutationJoin!=null)
                throw new SqlProblem("DML_ROW_CONTRACT_CHANGED",x.join.start);
            int start=targetIndex.indexAt(y.start);
            String prefix=x.join.in(source.sql).equals(x.join.in(source.sql).toLowerCase(Locale.ROOT))?
                    "where exists (select 1 from":"WHERE EXISTS (SELECT 1 FROM";
            if (start+5>=target.active.size() || target.active.get(start+5).span.end!=y.start+prefix.length() ||
                    !target.sql.startsWith(prefix,y.start) || target.sql.charAt(y.end-1)!=')')
                throw new SqlProblem("DML_ROW_CONTRACT_CHANGED",x.join.start);
            mutationJoinEdits.pair(x.join,new Span(y.start,y.start+prefix.length()));
            mutationJoinEdits.pair(x.end,new Span(y.end-1,y.end));
        }
        Roles returnedRowsEdits=returnRoles(source,before,target,after);
        Roles upsert=new Roles(source,target);
        if (before!=null && before.mutation!=null && before.mutation.upsert!=null) {
            before.mutation.upsert.verify(after==null || after.mutation==null?null:after.mutation.upsert);
            Upsert.Head x=before.mutation.upsert.head,y=after.mutation.upsert.head;
            if (source.dialect.has(Dialect.Feature.DUPLICATE_KEY_UPDATE)!=target.dialect.has(Dialect.Feature.DUPLICATE_KEY_UPDATE)) {
                String old=x.span.in(source.sql);
                String raw=y.span.in(target.sql);
                if (target.dialect==Dialect.POSTGRESQL) {
                    String start=Token.styleKeywords(old,"ON CONFLICT (");
                    int at=start.length();
                    if (!raw.startsWith(start)) throw new SqlProblem("DML_UPSERT_CONTRACT_CHANGED",x.span.start);
                    for (String key:x.key) {
                        if (at>start.length()) {
                            if (!raw.startsWith(", ",at)) throw new SqlProblem("DML_UPSERT_CONTRACT_CHANGED",x.span.start);
                            at+=2;
                        }
                        String spelling=SchemaCatalog.physicalSpelling(key,target.dialect);
                        if (!raw.startsWith(spelling,at)) throw new SqlProblem("DML_UPSERT_TARGET_KEY_REQUIRED",x.span.start);
                        at+=spelling.length();
                    }
                    if (!raw.substring(at).equals(Token.styleKeywords(old,") DO UPDATE SET")))
                        throw new SqlProblem("DML_UPSERT_CONTRACT_CHANGED",x.span.start);
                } else if (!raw.equals(Token.styleKeywords(old,"ON DUPLICATE KEY UPDATE")))
                    throw new SqlProblem("DML_UPSERT_CONTRACT_CHANGED",x.span.start);
                upsert.pair(x.span,y.span);
                List<Upsert.Incoming> original=before.mutation.upsert.incomingValues();
                List<Upsert.Incoming> candidate=after.mutation.upsert.incomingValues();
                sameCount(original,candidate);
                for (int index=0;index<original.size();index++) {
                    Upsert.Incoming a=original.get(index),b=candidate.get(index);
                    if (!a.sameValue(b)) throw new SqlProblem("DML_UPSERT_CONTRACT_CHANGED",a.qualifier.start);
                    upsert.pair(a.qualifier,b.qualifier);
                    upsert.pair(a.separator,b.separator);
                    if (b.closing.start==b.closing.end) upsert.deletedAfter(a.closing,b.closing.start);
                    else upsert.pair(a.closing,b.closing);
                }
            }
        }
        DefinitionProof definitionEdits=new DefinitionProof(source,before,target,after);
        Roles roundingEdits=new Roles(source,target),calendarEdits=new Roles(source,target);
        Roles powerEdits=new Roles(source,target);
        if (before!=null && after!=null) {
            sameCount(before.roundings,after.roundings);
            sameCount(before.powers,after.powers);
            for (int i=0;i<before.powers.size();i++) {
                NumericPower x=before.powers.get(i),y=after.powers.get(i);
                String original=x.function.in(source.sql),candidate=y.function.in(target.sql);
                if (!TypedValue.sameResult(x,y) || !FunctionContracts.localSpelling(original)
                        .equals(FunctionContracts.localSpelling(candidate)))
                    throw new SqlProblem("POWER_CONTRACT_CHANGED",x.function.start);
                powerEdits.pair(x.function,y.function,before,x,after,y);
            }
            sameCount(before.calendarFields,after.calendarFields);
            for (int i=0;i<before.roundings.size();i++) {
                NumericRounding x=before.roundings.get(i),y=after.roundings.get(i);
                if (!TypedValue.sameResult(x,y)) throw new SqlProblem("ROUNDING_CONTRACT_CHANGED",x.function.start);
                roundingEdits.pair(x.function,y.function,before,x,after,y);
                if (x.scaleArgument==null && y.scaleArgument!=null) {
                    roundingEdits.pair(new Span(x.closing,x.closing),new Span(y.scaleArgument.start,y.closing),before,x,after,y);
                } else if (x.third==null && y.third!=null) {
                    roundingEdits.pair(new Span(x.closing,x.closing),y.third,before,x,after,y);
                } else if (x.third!=null && y.third==null) {
                    int at=y.closing-(x.closing-x.third.end);
                    if (at<0) throw new SqlProblem("ROUNDING_CONTRACT_CHANGED",x.function.start);
                    roundingEdits.pair(x.third,new Span(at,at),before,x,after,y);
                }
            }
            for (int i=0;i<before.calendarFields.size();i++) {
                CalendarField x=before.calendarFields.get(i),y=after.calendarFields.get(i);
                if (!TypedValue.sameResult(x,y)) throw new SqlProblem("TEMPORAL_FIELD_CONTRACT_CHANGED",x.unit.start);
                calendarEdits.pair(x.function,y.function,before,x,after,y);
                calendarEdits.pair(x.unit,y.unit,before,x,after,y);
                Span role=y.separator;
                if (source.dialect==Dialect.SQLSERVER && target.dialect!=Dialect.SQLSERVER) {
                    int left=x.separator.start==x.unit.end?1:0;
                    int right=x.separator.end<source.sql.length() && Character.isLetter(source.sql.charAt(x.separator.end))?1:0;
                    if (role.start<left || role.end+right>target.sql.length())
                        throw new SqlProblem("TEMPORAL_FIELD_CONTRACT_CHANGED",x.separator.start);
                    role=new Span(role.start-left,role.end+right);
                }
                calendarEdits.pair(x.separator,role,before,x,after,y);
            }
        }
        Roles strings=new Roles(source,target);
        Map<Span,Span> oldSeparators=new HashMap<>(),newSeparators=new HashMap<>();
        if (before!=null && after!=null) {
            sameCount(before.stringAggregates,after.stringAggregates);
            for (int i=0;i<before.stringAggregates.size();i++) {
                StringAggregate x=before.stringAggregates.get(i),y=after.stringAggregates.get(i);
                if (!TypedValue.sameResult(x,y)) throw new SqlProblem("STRING_AGGREGATE_CONTRACT_CHANGED",x.function.start);
                strings.pair(x.function,y.function,before,x,after,y);
                if ((x.distinctToken==null)!=(y.distinctToken==null)) {
                    // sameResult already required independent uniqueness on both
                    // sides. Recheck the destination's actual parsed ordering.
                    if (x.distinctToken==null || target.dialect!=Dialect.SQLSERVER &&
                            !(target.dialect==Dialect.POSTGRESQL && !y.allKeysAreMeasure()))
                        throw new SqlProblem("STRING_AGGREGATE_CONTRACT_CHANGED",x.function.start);
                    strings.deletedAfter(x.distinctToken,y.argumentAnchor,before,x,after,y);
                }
                boolean oldGroup=StringAggregate.grouped(source.dialect),newGroup=StringAggregate.grouped(target.dialect);
                if (oldGroup!=newGroup) {
                    strings.pair(x.arguments,y.arguments,before,x,after,y);
                    Span targetTail=y.tail;
                    // Removing NULLS and FIRST/LAST leaves their trivia before the
                    // generated separator. Only the canonical suffix belongs to the move.
                    if (newGroup && y.separatorToken!=null && !x.order.isEmpty() &&
                            x.order.get(x.order.size()-1).keyword!=null) {
                        int start=y.separatorToken.start-"SEPARATOR ".length();
                        if (start>=y.tail.start && target.sql.startsWith("SEPARATOR ",start))
                            targetTail=new Span(start,y.tail.end);
                    }
                    strings.pair(x.tail,targetTail,before,x,after,y);
                    if (x.separatorToken!=null) oldSeparators.put(oldGroup?x.tail:x.arguments,x.separatorToken);
                    if (y.separatorToken!=null) newSeparators.put(newGroup?targetTail:y.arguments,y.separatorToken);
                    // Only an omitted GROUP_CONCAT delimiter may be materialized.
                    // Explicit literals must move intact, including original escaping.
                    String separator=x.separatorToken==null?"','":x.separatorToken.in(source.sql);
                    if (y.separatorToken==null || !separator.equals(y.separatorToken.in(target.sql)))
                        throw new SqlProblem("STRING_AGGREGATE_CONTRACT_CHANGED",x.function.start);
                } else strings.pair(x.orderBoundary,y.orderBoundary,before,x,after,y);
            }
        }
        Roles differences=new Roles(source,target);
        Roles truncations=new Roles(source,target);
        Roles groupOrders=new Roles(source,target),groupSorts=new Roles(source,target);
        Map<Span,Integer> groupOwners=new HashMap<>();
        Map<GroupingContract,String> groupEvidence=new IdentityHashMap<>();
        Roles shiftEdits=new Roles(source,target),remainderEdits=new Roles(source,target),groupingEdits=new Roles(source,target);
        Roles quotientEdits=new Roles(source,target);
        Map<Span,Span> removedIntervals=new HashMap<>();
        if (before!=null && after!=null) {
            sameCount(before.differences,after.differences);
            for (int i=0;i<before.differences.size();i++) {
                TemporalDifference x=before.differences.get(i),y=after.differences.get(i);
                NumericRange domain=x.numericRange();
                boolean wide=source.dialect==target.dialect?x.wide:target.dialect==Dialect.SQLSERVER &&
                        domain!=null && !domain.fits(SqlType.signed(IntegerType.INTEGER));
                if (!TypedValue.sameResult(x,y) || y.wide!=wide)
                    throw new SqlProblem("TEMPORAL_DIFFERENCE_CONTRACT_CHANGED",x.field.start);
                differences.pair(x.function,y.function,before,x,after,y);
                differences.pair(x.field,y.field,before,x,after,y);
            }
            sameCount(before.truncations,after.truncations);
            for (int i=0;i<before.truncations.size();i++) {
                TemporalTruncation x=before.truncations.get(i),y=after.truncations.get(i);
                if (!TypedValue.sameResult(x,y))
                    throw new SqlProblem("TEMPORAL_TRUNCATION_CONTRACT_CHANGED",x.field.start);
                truncations.pair(x.function,y.function,before,x,after,y);
                truncations.pair(x.field,y.field,before,x,after,y);
            }
            sameCount(before.temporalShifts,after.temporalShifts);
            sameCount(before.divisions,after.divisions);
            for (int i=0;i<before.temporalShifts.size();i++) {
                TemporalShift x=before.temporalShifts.get(i),y=after.temporalShifts.get(i);
                if (!TypedValue.sameResult(x,y)) throw new SqlProblem("TEMPORAL_SHIFT_CONTRACT_CHANGED",x.prefix.start);
                if (x.function!=null && y.function!=null) {
                    shiftEdits.pair(x.function,y.function,before,x,after,y);
                    shiftEdits.pair(x.unitSpan,y.unitSpan,before,x,after,y);
                    shiftEdits.pair(x.literalAmount,y.literalAmount,before,x,after,y);
                    shiftEdits.pair(x.scaleSuffix,y.scaleSuffix,before,x,after,y);
                }
                else if (x.function!=null || y.function!=null) {
                    shiftEdits.pair(x.prefix,y.prefix,before,x,after,y);
                    shiftEdits.pair(x.suffix,y.suffix,before,x,after,y);
                    if (x.intervalLiteral!=null) removedIntervals.put(x.suffix,x.intervalLiteral);
                }
            }
            for (int i=0;i<before.divisions.size();i++) {
                NumericDivision x=before.divisions.get(i),y=after.divisions.get(i);
                if (!TypedValue.sameResult(x,y)) throw new SqlProblem("DIVISION_CONTRACT_CHANGED",x.start);
                if (x.integerQuotient()) {
                    if (source.dialect.has(Dialect.Feature.DIV_OPERATOR)==target.dialect.has(Dialect.Feature.DIV_OPERATOR)) continue;
                    Span slot=y.separator;
                    if (target.dialect.has(Dialect.Feature.DIV_OPERATOR)) {
                        int start=slot.start,end=slot.end;
                        if (x.separator.start>0 && !Character.isWhitespace(source.sql.charAt(x.separator.start-1))) start--;
                        if (x.separator.end<source.sql.length() && !Character.isWhitespace(source.sql.charAt(x.separator.end))) end++;
                        if (start<0 || end>target.sql.length() || !slot.in(target.sql).equals("DIV") ||
                                start<slot.start && target.sql.charAt(start)!=' ' ||
                                end>slot.end && target.sql.charAt(end-1)!=' ')
                            throw new SqlProblem("DIVISION_CONTRACT_CHANGED",x.start);
                        slot=new Span(start,end);
                    }
                    quotientEdits.pair(x.separator,slot,before,x,after,y);
                    continue;
                }
                if (x.function==null && y.function==null) continue;
                if (x.function!=null && y.function==null &&
                        (x.dividend instanceof ArithmeticValue || x.divisor instanceof ArithmeticValue)) {
                    int op=y.separator.start;
                    if (!y.parenthesized || target.dialect!=Dialect.SQLSERVER ||
                            !target.sql.startsWith("(",y.start) || !target.sql.startsWith(")%(",op-1) ||
                            !target.sql.startsWith(")",y.end))
                        throw new SqlProblem("DIVISION_CONTRACT_CHANGED",x.start);
                    remainderEdits.pair(x.function,new Span(y.start,y.start+1),before,x,after,y);
                    remainderEdits.pair(x.separator,new Span(op-1,op+2),before,x,after,y);
                    remainderEdits.pair(new Span(x.end,x.end),new Span(y.end,y.end+1),before,x,after,y);
                    continue;
                }
                remainderEdits.pair(x.separator,y.separator,before,x,after,y);
                if (x.function==null) {
                    remainderEdits.pair(new Span(x.start,x.start),new Span(y.function.start,
                            y.function.end+(x.parenthesized?0:1)),before,x,after,y);
                    if (!x.parenthesized) remainderEdits.pair(new Span(x.end,x.end),new Span(y.end-1,y.end),before,x,after,y);
                } else if (y.function==null) {
                    if (!y.parenthesized) throw new SqlProblem("DIVISION_CONTRACT_CHANGED",x.start);
                    remainderEdits.pair(x.function,new Span(y.start,y.start),before,x,after,y);
                } else remainderEdits.pair(x.function,y.function,before,x,after,y);
            }
            if (!before.fixedRowsWith(after)) for (QueryContract.Node node:before.nodes) {
                GroupingContract x=node.grouping,y=after.nodes.get(node.id).grouping;
                if (x==null || y==null) continue;
                if (x.implicitOrder && !y.implicitOrder) {
                    QueryContract.Node output=after.nodes.get(node.id);
                    Span clause=new Span(y.groupEnd,output.orderEnd);
                    StringJoiner expected=new StringJoiner(", "," ORDER BY ","");
                    for (OrderKey key:output.ordering) {
                        if (!key.ascending || key.column<1 || key.rank!=null || key.expression!=null)
                            throw new SqlProblem("ORDER_CONTRACT_CHANGED",x.groupEnd);
                        expected.add(Integer.toString(key.column)+(key.keyword==null?"":" NULLS "+key.nulls.name()));
                    }
                    if (!Token.styleKeywords(x.groupStyle,expected.toString()).equals(clause.in(target.sql)))
                        throw new SqlProblem("ORDER_CONTRACT_CHANGED",x.groupEnd);
                    Span insertion=new Span(x.groupEnd,x.groupEnd);
                    groupSorts.pair(insertion,clause);
                    groupOwners.put(insertion,node.id);
                }
                if (x.orderSuppression!=null && y.orderSuppression==null) {
                    groupOrders.deletedAfter(x.orderSuppression,y.groupEnd);
                    groupOwners.put(x.orderSuppression,node.id);
                } else if (x.orderSuppression==null && y.orderSuppression!=null) {
                    if (!Token.styleKeywords(x.groupStyle," ORDER BY NULL").equals(y.orderSuppression.in(target.sql)))
                        throw new SqlProblem("GROUPING_ORDER_PROFILE_REQUIRED",x.groupEnd);
                    Span insertion=new Span(x.groupEnd,x.groupEnd);
                    groupOrders.pair(insertion,y.orderSuppression);
                    groupOwners.put(insertion,node.id);
                }
                if (!x.nestedDelimiters.isEmpty() && target.dialect!=Dialect.POSTGRESQL) {
                    if (source.dialect!=Dialect.POSTGRESQL || !y.nestedDelimiters.isEmpty() || !x.equals(y))
                        throw new SqlProblem("GROUP_CONTRACT_CHANGED",x.groupEnd);
                    for (Span delimiter:x.nestedDelimiters) groupOwners.put(delimiter,node.id);
                }
                if (x.suffixRollup==y.suffixRollup) continue;
                if (!x.equals(y)) throw new SqlProblem("GROUP_CONTRACT_CHANGED",0);
                groupingEdits.pair(x.rollupStart,y.rollupStart);
                groupingEdits.pair(x.rollupEnd,y.rollupEnd);
                if (groupingEdits.contains(x.rollupStart)) groupOwners.put(x.rollupStart,node.id);
                if (groupingEdits.contains(x.rollupEnd)) groupOwners.put(x.rollupEnd,node.id);
            }
        }
        Map<Span,TextPatch> searchEdits=verifiedSearches(source,before,target,after);
        Roles dateInputEdits=new Roles(source,target),jsonEdits=new Roles(source,target);
        Roles binaryEdits=new Roles(source,target),clockEdits=new Roles(source,target);
        Set<Span> dateMasks=new HashSet<>();
        Roles presenceEdits=new Roles(source,target);
        Map<Span,List<Span>> jsonPaths=new HashMap<>(),presenceParts=new HashMap<>();
        Map<Span,Span> oldHexOptions=new HashMap<>(),clockZones=new HashMap<>();
        if (before!=null && after!=null) {
            sameCount(before.dateInputs,after.dateInputs);
            sameCount(before.jsonScalars,after.jsonScalars);
            sameCount(before.jsonPredicates,after.jsonPredicates);
            for (int i=0;i<before.jsonPredicates.size();i++) {
                JsonPresence x=before.jsonPredicates.get(i),y=after.jsonPredicates.get(i);
                if (!TypedValue.sameResult(x,y)) throw new SqlProblem("JSON_PATH_CONTRACT_CHANGED",x.suffix.start);
                if (JsonPresence.function(source.dialect).equals(JsonPresence.function(target.dialect))) continue;
                presenceEdits.pair(x.prefix,y.prefix,before,x,after,y);
                presenceEdits.pair(x.suffix,y.suffix,before,x,after,y);
                jsonPaths.put(x.suffix,x.protectedParts);
                presenceParts.put(y.suffix,y.protectedParts);
                if (source.dialect!=Dialect.POSTGRESQL && target.dialect!=Dialect.POSTGRESQL) {
                    if (!x.lookup.in(source.sql).equals(y.lookup.in(target.sql)) ||
                            x.afterMarker!=null && (y.afterMarker==null ||
                                    !x.afterMarker.in(source.sql).equals(y.afterMarker.in(target.sql))))
                        throw new SqlProblem("JSON_PATH_CONTRACT_CHANGED",x.lookup.start);
                    continue;
                }
                if (!x.keyParts.isEmpty()) {
                    if (x.keyParts.size()!=y.keyParts.size()) throw new SqlProblem("JSON_PATH_CONTRACT_CHANGED",x.lookup.start);
                    for (int part=0;part<x.keyParts.size();part++) {
                        Span original=x.keyParts.get(part),candidate=y.keyParts.get(part);
                        presenceEdits.pair(original,candidate,before,x,after,y);
                        jsonPaths.put(original,x.keyLiterals.get(part)==null?Collections.emptyList():Collections.singletonList(x.keyLiterals.get(part)));
                        presenceParts.put(candidate,y.keyLiterals.get(part)==null?Collections.emptyList():Collections.singletonList(y.keyLiterals.get(part)));
                    }
                    continue;
                }
                presenceEdits.pair(x.lookup,y.lookup,before,x,after,y);
                presenceEdits.pair(x.afterMarker,y.afterMarker,before,x,after,y);
                jsonPaths.put(x.lookup,x.keyLiteral==null?Collections.emptyList():Collections.singletonList(x.keyLiteral));
                presenceParts.put(y.lookup,y.keyLiteral==null?Collections.emptyList():Collections.singletonList(y.keyLiteral));
            }
            sameCount(before.binaries,after.binaries);
            sameCount(before.clocks,after.clocks);
            for (int i=0;i<before.dateInputs.size();i++) {
                DateInput x=before.dateInputs.get(i),y=after.dateInputs.get(i);
                if (!TypedValue.sameResult(x,y) || x.literalMask()!=y.literalMask())
                    throw new SqlProblem("DATE_INPUT_CONTRACT_CHANGED",x.mask.start);
                dateInputEdits.pair(x.function,y.function,before,x,after,y);
                dateInputEdits.pair(x.typeArgument,y.typeArgument,before,x,after,y);
                if (x.literalMask()) {
                    dateMasks.add(x.mask);
                    dateInputEdits.pair(x.mask,y.mask,before,x,after,y);
                }
            }
            for (int i=0;i<before.jsonScalars.size();i++) {
                JsonScalar x=before.jsonScalars.get(i),y=after.jsonScalars.get(i);
                if (!x.sameValue(y)) throw new SqlProblem("JSON_PATH_CONTRACT_CHANGED",x.pathSpan.start);
                if ((source.dialect==Dialect.POSTGRESQL)==(target.dialect==Dialect.POSTGRESQL)) continue;
                jsonEdits.pair(x.function,y.function,before,x,after,y);
                jsonEdits.pair(x.documentPrefix,y.documentPrefix,before,x,after,y);
                // A postfix ::jsonb may follow trivia retained after the document operand.
                if (y.documentSuffix.start==y.documentSuffix.end) {
                    jsonEdits.deletedAfter(x.documentSuffix,y.documentSuffix.start);
                    jsonEdits.record(x.documentSuffix,before,x,after,y);
                } else jsonEdits.pair(x.documentSuffix,y.documentSuffix,before,x,after,y);
                if (x.pathPrefixes.isEmpty()) {
                    jsonEdits.pair(x.pathSpan,y.pathSpan,before,x,after,y);
                    jsonPaths.put(x.pathSpan,x.pathLiterals);
                } else {
                    sameCount(x.pathPrefixes,y.pathPrefixes);
                    for (int part=0;part<x.pathPrefixes.size();part++) {
                        Span prefix=x.pathPrefixes.get(part),changed=y.pathPrefixes.get(part);
                        if (target.dialect==Dialect.SQLSERVER) {
                            String step=y.contracts.get(0).segment(part,changed.start);
                            boolean array=step.startsWith("[");
                            String separator=(part==0?"$":"")+(array?"":".");
                            String required=(part==0?"CONCAT(":"")+"'"+separator+"', ";
                            if (array || step.startsWith(".\"")) required+="'"+(array?step:step.substring(1))+"'";
                            if (!changed.in(target.sql).equals(required))
                                throw new SqlProblem("JSON_PATH_CONTRACT_CHANGED",prefix.start);
                        }
                        jsonEdits.pair(prefix,changed,before,x,after,y);
                        jsonPaths.put(prefix,quotedSpans(source,prefix));
                    }
                    jsonEdits.pair(x.pathSuffix,y.pathSuffix,before,x,after,y);
                }
            }
            for (int i=0;i<before.binaries.size();i++) {
                BinaryValue x=before.binaries.get(i),y=after.binaries.get(i);
                if (!x.sameValue(y)) throw new SqlProblem("BINARY_VALUE_CHANGED",x.name.start);
                binaryEdits.pair(x.name,y.name,before,x,after,y);
                binaryEdits.pair(x.prefix,y.prefix,before,x,after,y);
                binaryEdits.pair(x.suffix,y.suffix,before,x,after,y);
                if (x.hexadecimalOption!=null) oldHexOptions.put(x.suffix,x.hexadecimalOption);
            }
            for (int i=0;i<before.clocks.size();i++) {
                ClockValue x=before.clocks.get(i),y=after.clocks.get(i);
                if (!x.sameValue(y)) throw new SqlProblem("CLOCK_EVALUATION_MISMATCH",x.range.start);
                boolean forceUtc=source.dialect.has(Dialect.Feature.UTC_TIMESTAMP) &&
                        x.statementUtc() && x.sessionClock && y.clockName!=null && !ClockValue.utcSession(target.profile);
                if (source.dialect==target.dialect) {
                    if (x.sessionClock!=y.sessionClock) throw new SqlProblem("CLOCK_ZONE_REQUIRED",x.range.start);
                    continue;
                }
                if (!x.statementTime() || !y.statementTime()) throw new SqlProblem("CLOCK_EVALUATION_MISMATCH",x.range.start);
                if (!source.profile.statementClockConfirmed || !target.profile.statementClockConfirmed)
                    throw new SqlProblem("CLOCK_SESSION_EVIDENCE_REQUIRED",x.range.start);
                if (forceUtc) {
                    if (y.sessionClock) throw new SqlProblem("CLOCK_ZONE_REQUIRED",x.range.start);
                    boolean bare=x.clockName.end==x.range.end;
                    String original=x.clockName.in(source.sql);
                    String expected=FunctionContracts.builtinCase(original,"UTC_TIMESTAMP");
                    if (!expected.equals(y.clockName.in(target.sql)) || bare && !(expected+"()").equals(y.range.in(target.sql)))
                        throw new SqlProblem("CLOCK_ZONE_REQUIRED",x.range.start);
                    clockEdits.pair(x.clockName,bare?y.range:y.clockName,before,x,after,y);
                } else if (source.dialect==Dialect.POSTGRESQL || target.dialect==Dialect.POSTGRESQL) {
                    boolean postgres=target.dialect==Dialect.POSTGRESQL;
                    if (y.sessionClock!=(!postgres && !x.statementUtc()) || postgres && y.zoneLiteral==null)
                        throw new SqlProblem("CLOCK_ZONE_REQUIRED",x.range.start);
                    // The two parsed contracts already agree on signed offset,
                    // precision and observation point. Check literal ownership
                    // and the target-specific clock form independently.
                    String expected;
                    if (postgres) expected="pg_catalog.statement_timestamp() AT TIME ZONE "+
                            (x.statementUtc()?"'UTC'":"INTERVAL "+y.zoneLiteral.in(target.sql));
                    else expected=x.statementUtc()?"UTC_TIMESTAMP(6)":"NOW(6)";
                    if (x.argumentGap!=null && x.argumentGap.start<x.argumentGap.end) {
                        // Patch ownership and Attachments check the gap, including any
                        // separately owned comment delimiter conversion.
                        if (y.argumentGap==null || y.argumentGap.start==y.argumentGap.end)
                            throw new SqlProblem("CLOCK_TRIVIA_REQUIRED",x.argumentGap.start);
                        Span prefix=new Span(y.range.start,y.argumentGap.start);
                        Span suffix=new Span(y.argumentGap.end,y.range.end);
                        int opening=expected.indexOf('(')+1;
                        if (prefix.end-prefix.start!=opening || !(prefix.in(target.sql)+suffix.in(target.sql)).equals(expected))
                            throw new SqlProblem("CLOCK_EVALUATION_MISMATCH",x.range.start);
                        Span head=new Span(x.range.start,x.argumentGap.start);
                        clockEdits.pair(head,prefix,before,x,after,y);
                        Span tail=new Span(x.argumentGap.end,x.range.end);
                        clockEdits.pair(tail,suffix,before,x,after,y);
                        if (x.zoneLiteral!=null) {
                            Span owner=x.zoneLiteral.end<=head.end?head:tail;
                            if (x.zoneLiteral.start<owner.start || x.zoneLiteral.end>owner.end)
                                throw new SqlProblem("CLOCK_ZONE_REQUIRED",x.zoneLiteral.start);
                            clockZones.put(owner,x.zoneLiteral);
                        }
                        continue;
                    }
                    if (!expected.equals(y.range.in(target.sql)))
                        throw new SqlProblem("CLOCK_EVALUATION_MISMATCH",x.range.start);
                    clockEdits.pair(x.range,y.range,before,x,after,y);
                } else if (y.sessionClock!=x.sessionClock)
                    throw new SqlProblem("CLOCK_EVALUATION_MISMATCH",x.range.start);
                if (x.zoneLiteral!=null) clockZones.put(x.range,x.zoneLiteral);
            }
        }
        Roles patterns=new Roles(source,target);
        if (before!=null && after!=null && Rule.DIGIT_PATTERN.applicable(source.dialect,target.dialect)) {
            sameCount(before.patternPredicates,after.patternPredicates);
            for (int i=0;i<before.patternPredicates.size();i++) {
                TextPattern.Predicate x=before.patternPredicates.get(i),y=after.patternPredicates.get(i);
                if (x.translated==null) continue;
                if (!Token.sameWord("LIKE",y.operator.in(target.sql)) ||
                        !("'"+x.translated+"'").equals(y.literal.in(target.sql)))
                    throw new SqlProblem("PATCH_ROLE_CHANGED",x.operator.start);
                patterns.pairEvidence(x.operator,y.operator,before,x::evidence,after,y::evidence);
                patterns.pairEvidence(x.literal,y.literal,before,x::evidence,after,y::evidence);
                if (patterns.contains(x.literal)) trivia.literals.put(x.literal,y.literal);
            }
        }
        Roles bitwiseEdits=maskRoles(source,before,target,after);
        Set<Span> postfixCasts=new HashSet<>();
        if (before!=null && source.dialect==Dialect.POSTGRESQL && target.dialect!=Dialect.POSTGRESQL) {
            postfixCasts.addAll(before.postfixOpenings.keySet());
            postfixCasts.addAll(before.postfixClosings);
            for (Span token:before.castTokens) if ("::".equals(token.in(source.sql))) postfixCasts.add(token);
        }
        Map<Span,QueryContract.PredicateCast> identityCasts=new HashMap<>();
        SqlCursor sourceIndex=new SqlCursor(source);
        if (before!=null) for (QueryContract.PredicateCast cast:before.predicateCasts) {
            Scalar result=cast.result;
            String type=cast.type.in(source.sql);
            boolean postfix=cast.opening.start==cast.opening.end;
            if (postfix) postfixCasts.remove(cast.separator);
            boolean syntaxValid=postfix?
                    source.dialect==Dialect.POSTGRESQL && "::".equals(cast.separator.in(source.sql)) &&
                    cast.closing.start==cast.closing.end:
                    before.castTokens.contains(cast.opening) && before.castTokens.contains(cast.closing) &&
                    (cast.declared.integer==null?!target.dialect.decimalCast(type):
                            IntegerType.resolve(target.dialect,type)!=cast.declared.integer);
            if (source.dialect==target.dialect || result.origin!=Scalar.Origin.COLUMN || result.field==null ||
                    !cast.declared.sameNumericDomain(result.field.type) || !cast.declared.sameNumericDomain(result.type) ||
                    result.nullability()!=result.field.nullability ||
                    !syntaxValid || !before.castTokens.contains(cast.separator) ||
                    !identityCastTokens(sourceIndex,cast,postfix) ||
                    cast.opening.end>=cast.separator.start ||
                    cast.separator.end>cast.type.start || cast.type.end>cast.closing.start ||
                    (!postfix && identityCasts.put(cast.opening,cast)!=null) ||
                    identityCasts.put(new Span(cast.separator.start,cast.closing.end),cast)!=null)
                throw new SqlProblem("PREDICATE_CAST_CONTRACT_CHANGED",cast.opening.start);
        }
        Set<Span> quoteEdits=new HashSet<>();
        if (before!=null && source.dialect!=target.dialect && !before.textLiterals.isEmpty())
            for (Token literal:source.tokens)
                if (before.textLiterals.containsKey(literal.span) && LiteralQuotes.alternative(literal,source.sql,source.dialect))
                    quoteEdits.add(literal.span);
        Roles truthTests=truthRoles(sourceIndex,before,targetIndex,after);
        Roles filterEdits=new Roles(source,target);
        Roles functionNames=new Roles(source,target);
        Roles mappedNames=new Roles(source,target);
        Set<Span> rootConstants=before==null || target.dialect==Dialect.ORACLE?Collections.emptySet():
                new HashSet<>(before.rootConstants);
        Set<Span> omittedDefaults=new HashSet<>();
        if (before!=null && after!=null) {
            pairMappedNames(source,before,target,after,mappedNames);
            pairFunctions(source,before.aggregates,target,after.aggregates,functionNames,"AGGREGATE");
            pairFunctions(source,before.indicators,target,after.indicators,functionNames,"GROUPING");
            pairFunctions(source,before.windows,target,after.windows,functionNames,"WINDOW");
            if (target.dialect==Dialect.MARIADB) {
                for (WindowValue window:before.windows.values()) omittedDefaults.addAll(window.omittedDefault);
            }
            Iterator<AggregateValue> destination=after.aggregateSlots().iterator();
            for (AggregateValue x:before.aggregateSlots()) {
                if (!destination.hasNext()) throw new SqlProblem("AGGREGATE_CONTRACT_CHANGED",0);
                AggregateValue y=destination.next();
                if (x.prefix==null || target.dialect==Dialect.POSTGRESQL) continue;
                if (y.prefix!=null || y.argument==null || y.guardEnd<0 || !x.sameValue(y) ||
                        x.input!=null && !x.input.safeToRepeat())
                    throw new SqlProblem("AGGREGATE_CONTRACT_CHANGED",x.prefix.start);
                int start=targetIndex.indexAt(y.argument.start);
                if (start<0 || start>=target.active.size()-1 || !target.is(target.active.get(start),"CASE") ||
                        !target.is(target.active.get(start+1),"WHEN") || y.guardEnd>=y.argument.end)
                    throw new SqlProblem("AGGREGATE_CONTRACT_CHANGED",x.prefix.start);
                Span opening=new Span(y.argument.start,target.active.get(start+1).span.end);
                int startValue=y.guardEnd+" THEN ".length(),endValue=y.argument.end-" END".length();
                if (!Token.sameWord(opening.in(target.sql),"CASE WHEN") || endValue<=startValue ||
                        !Token.matches(target.sql,y.guardEnd," THEN ") || !Token.matches(target.sql,endValue," END") ||
                        !(x.input==null?endValue==startValue+1 && target.sql.charAt(startValue)=='1':
                                sameMovedOperand(source,before,x.argument,target,after,startValue,endValue)))
                    throw new SqlProblem("AGGREGATE_CONTRACT_CHANGED",x.prefix.start);
                int close=sourceIndex.indexAt(x.argument.start);
                while (close<source.active.size() && source.active.get(close).span.start<x.argument.end) close++;
                if (close+3>=source.active.size() || source.active.get(close+3).span.end!=x.prefix.end)
                    throw new SqlProblem("AGGREGATE_CONTRACT_CHANGED",x.prefix.start);
                Span tail=new Span(x.argument.end,x.prefix.end);
                if (Token.sameWord(tail.in(source.sql),") FILTER (WHERE")) filterEdits.pair(x.prefix,opening,before,x,after,y);
                else {
                    Span delimiter=source.active.get(close).span;
                    if (delimiter.start<x.argument.end || !source.is(source.active.get(close),")"))
                        throw new SqlProblem("AGGREGATE_CONTRACT_CHANGED",x.argument.end);
                    boolean adjacent=delimiter.start==x.argument.end;
                    int previous=adjacent?delimiter.end:x.argument.end,anchor=opening.end;
                    filterEdits.pair(new Span(x.prefix.start,previous),opening,before,x,after,y);
                    for (int k=adjacent?close+1:close;k<=close+3;k++) {
                        Span removed=source.active.get(k).span;
                        int gap=removed.start-previous;
                        if (!target.sql.regionMatches(anchor,source.sql,previous,gap))
                            throw new SqlProblem("AGGREGATE_FILTER_TRIVIA_REQUIRED",previous);
                        anchor+=gap;
                        filterEdits.pair(removed,new Span(anchor,anchor),before,x,after,y);
                        previous=removed.end;
                    }
                }
                filterEdits.pair(new Span(x.guardEnd,x.guardEnd),new Span(y.guardEnd,y.argument.end),before,x,after,y);
            }
            if (destination.hasNext()) throw new SqlProblem("AGGREGATE_CONTRACT_CHANGED",0);
        }
        Map<Span,NumericDisplay> localeSlots=new HashMap<>();
        Roles localeEdits=numericRoles(source,before,target,after,localeSlots);
        Map<Span,TextPatch> textJoinEdits=verifiedTextJoins(source,before,target,after);
        Roles trimEdits=new Roles(source,target);
        Set<Span> trimLiterals=new HashSet<>();
        if (before!=null && after!=null) {
            sameCount(before.textTrims,after.textTrims);
            for (int i=0;i<before.textTrims.size();i++) {
                TextTrim x=before.textTrims.get(i),y=after.textTrims.get(i);
                if (!x.spec.equals(y.spec)) throw new SqlProblem("TEXT_TRIM_CONTRACT_CHANGED",x.name.start);
                boolean directional=x.directionalFunction ||
                        target.dialect==Dialect.SQLSERVER && x.spec.side!=TextTrim.Side.BOTH;
                String original=x.name.in(source.sql),name=original;
                if (directional) {
                    String nativeName=x.spec.side.function;
                    if (target.dialect==Dialect.POSTGRESQL) nativeName="pg_catalog."+nativeName.toLowerCase(Locale.ROOT);
                    if (!Token.sameWord(nativeName,original))
                        name=FunctionContracts.builtinCase(original,nativeName);
                }
                if (directional!=y.directionalFunction || !name.equals(y.name.in(target.sql)))
                    throw new SqlProblem("PATCH_RULE_SCOPE_MISMATCH",x.name.start);
                trimEdits.pair(x.name,y.name,before,x.result,after,y.result);
                if (target.dialect!=Dialect.SQLSERVER || x.directionalFunction) continue;
                int open=targetIndex.indexAt(y.name.start)+1;
                if (open>=target.active.size() || !target.is(target.active.get(open),"("))
                    throw new SqlProblem("TEXT_TRIM_CONTRACT_CHANGED",x.name.start);
                int anchor=target.active.get(open).span.end;
                if (x.side!=null && y.side==null) trimEdits.deletedAfter(x.side,anchor,before,x.result,after,y.result);
                if (x.character!=null && y.character==null) {
                    trimEdits.deletedAfter(x.character,anchor,before,x.result,after,y.result);
                    trimLiterals.add(x.character);
                }
                if (x.from!=null && y.from==null) trimEdits.deletedAfter(x.from,anchor,before,x.result,after,y.result);
            }
        }
        Roles recursion=new Roles(source,target);
        if (before!=null && after!=null) for (QueryContract.Node block:before.nodes) {
            if (block.recursiveKeyword==null) continue;
            if (block.id>=after.nodes.size() || after.nodes.get(block.id).recursiveKeyword==null)
                throw new SqlProblem("RECURSION_KEYWORD_TRIVIA_REQUIRED",block.recursiveKeyword.start);
            QueryContract.Node result=after.nodes.get(block.id);
            Span x=block.recursiveKeyword,y=result.recursiveKeyword;
            if ((x.start==x.end)!=(y.start==y.end)) {
                if (block.recursive!=result.recursive || (y.start!=y.end)!=RecursiveWalk.explicit(target.dialect) ||
                        (x.start==x.end && (!block.recursive || !Token.sameWord(y.in(target.sql)," RECURSIVE"))))
                    throw new SqlProblem("RECURSION_KEYWORD_TRIVIA_REQUIRED",x.start);
                if (y.start==y.end && !Token.sameWord(x.in(source.sql)," RECURSIVE")) {
                    int start=x.end-"RECURSIVE".length();
                    int gap=start-x.start;
                    if (gap<=0 || !Token.matches(source.sql,start,"RECURSIVE") ||
                            !target.sql.regionMatches(y.start,source.sql,x.start,gap))
                        throw new SqlProblem("RECURSION_KEYWORD_TRIVIA_REQUIRED",x.start);
                    Span word=source.active.get(sourceIndex.indexAt(start)).span;
                    if (word.end!=x.end) throw new SqlProblem("PATCH_ROLE_CHANGED",start);
                    x=word;
                    y=new Span(y.start+gap,y.start+gap);
                }
                recursion.pair(x,y);
            }
        }
        Map<Span,Integer> sortSlots=null;
        Map<Span,Integer> aliasSlots=new HashMap<>(),aliasTails=new HashMap<>();
        Map<Span,Integer> singletonSlots=new HashMap<>();
        if (before!=null) for (QueryContract.Node node:before.nodes)
            if (node.singletonFrom!=null) singletonSlots.put(node.singletonFrom,node.id);
        if (before!=null) for (int i=0;i<before.relations.size();i++) {
            Span as=before.relations.get(i).aliasAs;
            if (as!=null) aliasSlots.put(as,i);
            QueryContract.Relation relation=before.relations.get(i);
            if (relation.partialAliases() && relation.aliasTail!=null) aliasTails.put(relation.aliasTail,i);
        }
        PatchCursor patch=new PatchCursor(source.sql,target.sql);
        int token=0,visited=0;
        for (TextEdit edit:edits) {
            if ((visited++ & 1023)==0) SqlSyntax.checkpoint(patch.prior);
            Span changed=patch.accept(edit);
            Span range=edit.range;
            while (token<source.tokens.size() && source.tokens.get(token).span.end<=range.start) token++;
            boolean owned=false;
            if (edit.rule.equals(Rule.COMMENT_DELIMITER.id) && token<source.tokens.size()) {
                Token comment=source.tokens.get(token);
                owned=source.inactiveComment(comment) && ownsDelimiter(source.sql,comment,target.profile,edit);
            } else if (before!=null && after!=null) {
                QueryContract a=before,b=after;
                if (edit.rule.equals(Rule.MAPPED_OBJECT.id) && range.start==range.end) {
                    String expected=requiredOwners.remove(range);
                    owned=expected!=null && edit.replacement.equals(SchemaCatalog.quoteIdentifier(expected,target.dialect)+".") &&
                            expected.equals(b.names.get(new Span(changed.start,changed.end-1)));
                } else if (edit.rule.equals(Rule.IDENTIFIER.id) || edit.rule.equals(Rule.MAPPED_OBJECT.id)) {
                    String name=a.names.get(range);
                    owned=name!=null && name.equals(b.names.get(changed)) &&
                            edit.replacement.equals(SchemaCatalog.identifierSpelling(range.in(source.sql),name,
                                    target.dialect,target.profile,b.namePosition(changed))) &&
                            a.mappedNames.contains(range)==edit.rule.equals(Rule.MAPPED_OBJECT.id);
                } else if (edit.rule.equals(Rule.PROJECTION_LABEL.id)) {
                    String label=a.labelAliases.get(range);
                    if (label!=null && edit.replacement.equals(" AS "+SchemaCatalog.quoteIdentifier(label,target.dialect))) {
                        int start=changed.start+4;
                        Span alias=new Span(start,changed.end);
                        owned=label.equals(b.names.get(alias)) && b.namePosition(alias)==IdentifierRules.Position.AS_LABEL;
                        if (owned) collectWhitespace(target,new Span(changed.start,start),trivia.generated,"PROJECTION_LABEL_TRIVIA_REQUIRED");
                    }
                } else if (edit.rule.equals(Rule.LOGICAL_CAST.id)) {
                    ExpressionReader.LogicalCast left=a.logicalCasts.get(range),right=b.logicalCasts.get(changed);
                    QueryContract.OutputSite oldSite=a.outputSites.get(range),newSite=b.outputSites.get(changed);
                    boolean sameSite=oldSite==null?newSite==null:newSite!=null &&
                            oldSite.block==newSite.block && oldSite.first==newSite.first && oldSite.end==newSite.end;
                    owned=source.dialect!=target.dialect && left!=null && right!=null && sameSite &&
                            range.equals(left.name)==changed.equals(right.name) && TypedValue.sameResult(left,right);
                } else if (edit.rule.equals(Rule.BOUNDED_NUMBER_CAST.id)) {
                    SqlType.BoundedNumber bounded=SqlType.BoundedNumber.identify(edit.original,source.dialect);
                    SqlType type=a.casts.get(range);
                    String name=target.dialect.decimalCast;
                    SqlType output=name==null || name.length()>changed.end-changed.start?null:
                            b.casts.get(new Span(changed.start,changed.start+name.length()));
                    owned=bounded!=null && type!=null && output!=null && target.dialect!=source.dialect &&
                            bounded.envelope.sameNumericDomain(type) && type.knownNumericDomain(target.dialect) &&
                            Token.sameWord(edit.replacement,name+"("+type.precision+","+type.scale+")") &&
                            type.sameNumericDomain(output);
                    if (owned) {
                        a.verifiedRoles.put(range,"CAST "+bounded.name()+" -> "+SqlType.evidence(type));
                        b.verifiedRoles.put(changed,"CAST -> "+SqlType.evidence(output));
                    }
                } else if (edit.rule.equals(Rule.BINARY_FLOAT_CAST.id)) {
                    SqlType type=a.casts.get(range),result=b.casts.get(changed);
                    owned=source.dialect==Dialect.POSTGRESQL && target.dialect==Dialect.SQLSERVER &&
                            type!=null && type.binaryFloat() && type.sameDomain(result) &&
                            ("FLOAT4".equals(type.nativeName) && "REAL".equals(result.nativeName) ||
                             "FLOAT8".equals(type.nativeName) && "FLOAT".equals(result.nativeName));
                } else if (edit.rule.equals(Rule.SIGNED_CAST.id) || edit.rule.equals(Rule.EXACT_DECIMAL.id)) {
                    SqlType type=a.casts.get(range);
                    owned=type!=null && type.sameNumericDomain(b.casts.get(changed)) &&
                            (type.integer!=null)==edit.rule.equals(Rule.SIGNED_CAST.id) &&
                            necessaryCast(edit,type,target.dialect);
                } else if (edit.rule.equals(Rule.JOIN_USING.id) || edit.rule.equals(Rule.JOIN_MERGED_KEY.id) ||
                        edit.rule.equals(Rule.JOIN_EXPANDED_WILDCARD.id) || edit.rule.equals(Rule.MAPPED_WILDCARD.id)) {
                    if (edit.rule.equals(Rule.JOIN_USING.id)) owned=joins.using(range,changed);
                    else if (edit.rule.equals(Rule.JOIN_MERGED_KEY.id)) owned=joins.merged(range,changed);
                    else owned=joins.wildcard(range,changed,edit.rule.equals(Rule.JOIN_EXPANDED_WILDCARD.id));
                    if (owned) {
                        collectWhitespace(source,range,trivia.removed,"JOIN_USING_TRIVIA_REQUIRED",true);
                        collectWhitespace(target,changed,trivia.generated,"JOIN_USING_TRIVIA_REQUIRED",true);
                    }
                } else if (edit.rule.equals(Rule.JOIN_KEY_QUALIFIER.id)) {
                    String qualifier=usingKeys.remove(range);
                    owned=qualifier!=null && target.dialect==Dialect.SQLSERVER && edit.original.isEmpty() &&
                            edit.replacement.equals(SchemaCatalog.quoteIdentifier(qualifier,target.dialect)+".") &&
                            qualifier.equals(b.names.get(new Span(changed.start,changed.end-1)));
                } else if (edit.rule.equals(Rule.CHARACTER_CAST.id) || edit.rule.equals(Rule.FIXED_CHARACTER_CAST.id)) {
                    SqlType type=a.casts.get(range);
                    owned=type!=null && type.fixedWidth==edit.rule.equals(Rule.FIXED_CHARACTER_CAST.id) &&
                            type.sameCharacterDomain(b.casts.get(changed)) && necessaryCast(edit,type,target.dialect);
                } else if (edit.rule.equals(Rule.TIMESTAMP_CAST.id)) {
                    SqlType type=a.casts.get(range);
                    owned=false;
                    if (type!=null && type.temporal() && source.dialect!=target.dialect) {
                        String name=TemporalValue.targetType(type,target.dialect,range.start);
                        boolean explicit=type.implicitFraction && !type.fractionDigits.equals(target.dialect.implicitFraction(name));
                        String required=explicit?name+"("+type.fractionDigits+")":name;
                        if (builtinSpelling(edit,required)) {
                            Span role=new Span(changed.start,changed.start+name.length());
                            SqlType output=b.casts.get(role);
                            owned=type.sameTemporalDomain(output) && output.implicitFraction==(type.implicitFraction && !explicit);
                            if (owned && explicit) b.verifiedRoles.put(changed,"CAST -> "+SqlType.evidence(output));
                        }
                    }
                } else if (edit.rule.equals(Rule.NUMERIC_POWER.id)) {
                    owned=powerEdits.consumes(range,changed);
                } else if (edit.rule.equals(Rule.NUMERIC_ROUNDING.id)) {
                    owned=roundingEdits.consumes(range,changed);
                    if (owned) {
                        collectWhitespace(source,range,trivia.removed,"ROUNDING_ARGUMENT_TRIVIA_REQUIRED",true);
                        collectWhitespace(target,changed,trivia.generated,"ROUNDING_ARGUMENT_TRIVIA_REQUIRED",true);
                    }
                } else if (edit.rule.equals(Rule.TEMPORAL_FIELD.id)) {
                    owned=calendarEdits.consumes(range,changed);
                    if (owned) collectWhitespace(target,changed,trivia.generated,"TEMPORAL_FIELD_TRIVIA_REQUIRED");
                } else if (edit.rule.equals(Rule.STRING_AGGREGATE.id)) {
                    owned=strings.consumes(range,changed);
                    if (owned) {
                        String issue="STRING_AGGREGATE_TRIVIA_REQUIRED";
                        if (oldSeparators.containsKey(range))
                            collectQuotedFragment(source,range,Collections.singletonList(oldSeparators.get(range)),trivia.removed,issue);
                        else collectWhitespace(source,range,trivia.removed,issue);
                        if (newSeparators.containsKey(changed))
                            collectQuotedFragment(target,changed,Collections.singletonList(newSeparators.get(changed)),trivia.generated,issue);
                        else collectWhitespace(target,changed,trivia.generated,issue);
                    }
                } else if (edit.rule.equals(Rule.TEMPORAL_DIFFERENCE.id)) {
                    owned=differences.consumes(range,changed);
                } else if (edit.rule.equals(Rule.TEMPORAL_TRUNCATION.id)) {
                    owned=truncations.consumes(range,changed);
                    if (owned && edit.original.startsWith("'")) trivia.removed.add(range);
                    if (owned && edit.replacement.startsWith("'")) trivia.generated.add(changed);
                } else if (edit.rule.equals(Rule.TEMPORAL_SHIFT.id)) {
                    owned=shiftEdits.consumes(range,changed);
                    if (owned) {
                        String diagnostic="TEMPORAL_SHIFT_TRIVIA_REQUIRED";
                        Span literal=removedIntervals.get(range);
                        if (literal==null) collectWhitespace(source,range,trivia.removed,diagnostic);
                        else collectQuotedFragment(source,range,Collections.singletonList(literal),trivia.removed,diagnostic);
                        List<Span> generated=quotedSpans(target,changed);
                        if (generated.isEmpty()) collectWhitespace(target,changed,trivia.generated,diagnostic);
                        else collectQuotedFragment(target,changed,generated,trivia.generated,diagnostic);
                    }
                } else if (edit.rule.equals(Rule.DATE_INPUT.id)) {
                    owned=dateInputEdits.consumes(range,changed);
                    if (owned && dateMasks.contains(range)) {
                        if (edit.original.startsWith("'")) trivia.removed.add(range);
                        if (edit.replacement.startsWith("'")) trivia.generated.add(changed);
                    } else if (owned) {
                        collectWhitespace(source,range,trivia.removed,"DATE_PARSE_TRIVIA_REQUIRED");
                        collectWhitespace(target,changed,trivia.generated,"DATE_PARSE_TRIVIA_REQUIRED");
                    }
                } else if (edit.rule.equals(Rule.JSON_SCALAR.id) || edit.rule.equals(Rule.JSON_PRESENCE.id)) {
                    owned=(edit.rule.equals(Rule.JSON_SCALAR.id)?jsonEdits:presenceEdits).consumes(range,changed);
                    if (owned) {
                        List<Span> literals=jsonPaths.get(range);
                        String diagnostic="JSON_PATH_TRIVIA_REQUIRED";
                        if (literals==null) {
                            collectWhitespace(source,range,trivia.removed,diagnostic);
                            collectWhitespace(target,changed,trivia.generated,diagnostic);
                        } else {
                            collectQuotedFragment(source,range,literals,trivia.removed,diagnostic);
                            List<Span> parts=presenceParts.get(changed);
                            collectQuotedFragment(target,changed,parts==null?quotedSpans(target,changed):parts,
                                    trivia.generated,diagnostic);
                        }
                    }
                } else if (edit.rule.equals(Rule.BINARY_HEX.id)) {
                    owned=binaryEdits.consumes(range,changed);
                    if (owned) {
                        String diagnostic="BINARY_FORMAT_TRIVIA_REQUIRED";
                        Span format=oldHexOptions.get(range);
                        if (format==null) collectWhitespace(source,range,trivia.removed,diagnostic);
                        else collectQuotedFragment(source,range,Collections.singletonList(format),trivia.removed,diagnostic);
                        collectQuotedFragment(target,changed,quotedSpans(target,changed),trivia.generated,diagnostic);
                    }
                } else if (edit.rule.equals(Rule.CLOCK_UTC.id)) {
                    owned=clockEdits.consumes(range,changed);
                    if (owned) {
                        String diagnostic="CLOCK_TRIVIA_REQUIRED";
                        Span zone=clockZones.get(range);
                        if (zone==null) collectWhitespace(source,range,trivia.removed,diagnostic);
                        else collectQuotedFragment(source,range,Collections.singletonList(zone),trivia.removed,diagnostic);
                        collectQuotedFragment(target,changed,quotedSpans(target,changed),trivia.generated,diagnostic);
                    }
                } else if (edit.rule.equals(Rule.DIGIT_PATTERN.id)) {
                    owned=patterns.consumes(range,changed);
                } else if (edit.rule.equals(Rule.BITWISE.id)) {
                    owned=bitwiseEdits.consumes(range,changed);
                    if (owned) collectWhitespace(target,changed,trivia.generated,"BITWISE_GROUPING_REQUIRED");
                } else if (edit.rule.equals(Rule.POSTFIX_CAST.id)) {
                    owned=source.dialect==Dialect.POSTGRESQL && target.dialect!=Dialect.POSTGRESQL &&
                            postfixCasts.remove(range) && castProduction(source,range,before,target,changed,b);
                    if (owned) collectWhitespace(target,changed,trivia.generated,"CAST_TRIVIA_REQUIRED",true);
                } else if (edit.rule.equals(Rule.DROP_IDENTITY_CAST.id)) {
                    QueryContract.PredicateCast cast=identityCasts.remove(range);
                    owned=edit.replacement.isEmpty() && cast!=null;
                    if (owned) {
                        collectWhitespace(source,range,trivia.removed,"CAST_TRIVIA_REQUIRED",true);
                        String domain=SqlType.evidence(cast.declared)+" "+cast.result.nullability();
                        before.verifiedRoles.put(range,"PREDICATE_IDENTITY_CAST -> "+domain);
                        // Adjacent layers may collapse to the same empty target span.
                        // They must prove the same domain, even when their syntax differs.
                        String proof="PREDICATE_EQUIVALENT_DOMAIN -> "+domain;
                        String previous=after.verifiedRoles.putIfAbsent(changed,proof);
                        if (previous!=null && !previous.equals(proof))
                            throw new SqlProblem("PREDICATE_CAST_CONTRACT_CHANGED",range.start);
                    }
                } else if (edit.rule.equals(Rule.STRING_QUOTE.id)) {
                    String expected=before.textLiterals.get(range),actual=after.textLiterals.get(changed);
                    owned=quoteEdits.remove(range) && expected!=null && expected.equals(actual) &&
                            changed.end-changed.start>=2 && target.sql.charAt(changed.start)=='\'' &&
                            target.sql.charAt(changed.end-1)=='\'' &&
                            expected.equals(LiteralQuotes.quotedBody(changed,target.sql,"TEXT_LITERAL_CONTRACT_REQUIRED",false,null));
                    if (owned) { trivia.removed.add(range); trivia.generated.add(changed); }
                } else if (edit.rule.equals(Rule.BOOLEAN_TEST.id)) {
                    owned=truthTests.consumes(range,changed);
                    if (owned) {
                        collectWhitespace(source,range,trivia.removed,"BOOLEAN_TEST_TRIVIA_REQUIRED",true);
                        collectWhitespace(target,changed,trivia.generated,"BOOLEAN_TEST_TRIVIA_REQUIRED",true);
                    }
                } else if (edit.rule.equals(Rule.INTEGER_QUOTIENT.id)) {
                    owned=quotientEdits.consumes(range,changed);
                    if (owned) collectWhitespace(target,changed,trivia.generated,"DIVISION_CONTRACT_CHANGED");
                } else if (edit.rule.equals(Rule.NUMERIC_REMAINDER.id)) {
                    owned=remainderEdits.consumes(range,changed);
                } else if (edit.rule.equals(Rule.GROUPING_ORDER.id)) {
                    owned=groupSorts.consumes(range,changed);
                    if (owned) collectWhitespace(target,changed,trivia.generated,"GROUPING_TRIVIA_REQUIRED");
                } else if (edit.rule.equals(Rule.GROUPING_UNORDERED.id)) {
                    owned=groupOrders.consumes(range,changed);
                    if (owned) {
                        collectWhitespace(source,range,trivia.removed,"GROUPING_TRIVIA_REQUIRED");
                        collectWhitespace(target,changed,trivia.generated,"GROUPING_TRIVIA_REQUIRED");
                    }
                } else if (edit.rule.equals(Rule.GROUPING_FLATTEN.id)) {
                    Integer owner=groupOwners.get(range);
                    owned=owner!=null && edit.replacement.isEmpty() &&
                            before.nodes.get(owner).grouping.nestedDelimiters.contains(range);
                } else if (edit.rule.equals(Rule.GROUPING_ROLLUP.id)) {
                    owned=groupingEdits.consumes(range,changed);
                    if (owned) {
                        collectWhitespace(source,range,trivia.removed,"GROUPING_TRIVIA_REQUIRED",true);
                        collectWhitespace(target,changed,trivia.generated,"GROUPING_TRIVIA_REQUIRED");
                    }
                } else if (edit.rule.equals(Rule.RECURSIVE_KEYWORD.id)) {
                    owned=recursion.consumes(range,changed);
                    if (owned) {
                        collectWhitespace(source,range,trivia.removed,"RECURSION_KEYWORD_TRIVIA_REQUIRED");
                        collectWhitespace(target,changed,trivia.generated,"RECURSION_KEYWORD_TRIVIA_REQUIRED");
                    }
                } else if (edit.rule.equals(Rule.TEXT_CONCAT.id)) {
                    owned=TextPatch.consume(textJoinEdits,edit,changed,a,b);
                } else if (edit.rule.equals(Rule.STRING_TRIM.id)) {
                    owned=trimEdits.consumes(range,changed);
                    if (owned) {
                        if (trimLiterals.contains(range)) collectQuotedFragment(source,range,Collections.singletonList(range),
                                trivia.removed,"TEXT_TRIM_TRIVIA_REQUIRED");
                        else collectWhitespace(source,range,trivia.removed,"TEXT_TRIM_TRIVIA_REQUIRED");
                        collectWhitespace(target,changed,trivia.generated,"TEXT_TRIM_TRIVIA_REQUIRED");
                    }
                } else if (edit.rule.equals(Rule.TEMPORAL_INPUT.id)) {
                    TemporalValue original=a.temporals.get(range),candidate=b.temporals.get(changed);
                    owned=original!=null && original.sameValue(candidate) && !edit.original.equals(edit.replacement) &&
                            temporalLiteral(original,candidate,source,target);
                    if (owned) {
                        collectWhitespace(source,new Span(range.start,original.literal.start),
                                trivia.removed,"TIMESTAMP_LITERAL_TRIVIA_REQUIRED");
                        collectWhitespace(target,new Span(changed.start,candidate.literal.start),
                                trivia.generated,"TIMESTAMP_LITERAL_TRIVIA_REQUIRED");
                        trivia.removed.add(original.literal);
                        trivia.generated.add(candidate.literal);
                    }
                } else if (edit.rule.equals(Rule.STRING_PAD.id) && range.start==range.end) {
                    owned=a.paddingArguments.contains(range) && b.paddingArguments.contains(changed) &&
                            FunctionContracts.spacePadding(source.profile) && !FunctionContracts.spacePadding(target.profile) &&
                            Rule.STRING_PAD.applicable(source.dialect,target.dialect) && ", ' '".equals(edit.replacement);
                    if (owned) {
                        List<Span> literals=quotedSpans(target,changed);
                        if (literals.size()!=1 || !"' '".equals(literals.get(0).in(target.sql)))
                            throw new SqlProblem("TEXT_PADDING_DOMAIN_REQUIRED",range.start);
                        collectQuotedFragment(target,changed,literals,trivia.generated,"TEXT_PADDING_DOMAIN_REQUIRED");
                    }
                } else if (edit.rule.equals(Rule.STRING_SLICE.id) && a.slicePositions.containsKey(range)) {
                    Integer first=a.slicePositions.get(range);
                    owned=first.equals(b.slicePositions.get(changed)) && first.toString().equals(edit.replacement) &&
                            FunctionContracts.rewriteSlicePosition(edit.original,target.dialect);
                } else if (edit.rule.equals(Rule.STRING_REPLACE.id) ||
                        edit.rule.equals(Rule.STRING_SLICE.id) || edit.rule.equals(Rule.NUMERIC_DISPLAY.id) ||
                        edit.rule.equals(Rule.STRING_CASE.id) || edit.rule.equals(Rule.STRING_PAD.id)) {
                    TextValue text=a.characterCalls.get(range);
                    TextValue compared=b.characterCalls.get(changed);
                    Rule role=text==null?null:FunctionContracts.characterRule(text.op);
                    String required=role==null?null:FunctionContracts.characterSpelling(target.dialect,text.op);
                    owned=role!=null && role.id.equals(edit.rule) && role.applicable(source.dialect,target.dialect) &&
                            builtinSpelling(edit,required) &&
                            (role!=Rule.STRING_SLICE || !FunctionContracts.substring(target.dialect,edit.original)) &&
                            compared!=null && text.op==compared.op &&
                            (role==Rule.NUMERIC_DISPLAY?text.sameNumericPicture(compared):text.sameValue(compared));
                } else if (edit.rule.equals(Rule.NUMERIC_LOCALE.id)) {
                    NumericDisplay display=localeSlots.get(range);
                    owned=display!=null && localeEdits.consumes(range,changed);
                    if (owned && range.equals(display.mask)) {
                        trivia.removed.add(range);
                        trivia.generated.add(changed);
                    } else if (owned && range.equals(display.localeArgument)) {
                        collectQuotedFragment(source,range,Collections.singletonList(display.localeLiteral),
                                trivia.removed,"NUMERIC_FORMAT_LOCALE_TRIVIA_REQUIRED");
                    } else if (owned && (edit.replacement.equals(NumericDisplay.DECIMAL_REPLACEMENT) ||
                            edit.replacement.equals(NumericDisplay.SWAP_SEPARATORS) ||
                            display.exponent() && edit.replacement.equals(NumericDisplay.exponentSuffix(target.dialect)))) {
                        List<Span> generated=quotedSpans(target,changed);
                        if (generated.size()!=2) throw new SqlProblem("PATCH_LITERAL_RANGE_REQUIRED",range.start);
                        collectQuotedFragment(target,changed,generated,trivia.generated,"NUMERIC_FORMAT_LOCALE_TRIVIA_REQUIRED");
                    }
                } else if (edit.rule.equals(Rule.NUMERIC_DECIMAL_WRAPPER.id)) {
                    TextValue value=a.decimalReplacements.get(range);
                    boolean swap=FunctionContracts.sameNativeSpelling(edit.original,NumericDisplay.swapFunction(source.dialect));
                    String expected=swap?NumericDisplay.swapFunction(target.dialect):
                            NumericDisplay.replacementFunction(target.dialect);
                    owned=value!=null && (swap || FunctionContracts.sameNativeSpelling(edit.original,NumericDisplay.replacementFunction(source.dialect))) &&
                            expected!=null && !FunctionContracts.sameNativeSpelling(edit.original,expected) &&
                            edit.replacement.equals(FunctionContracts.builtinCase(edit.original,expected)) &&
                            value.sameValue(b.decimalReplacements.get(changed));
                } else if (edit.rule.equals(Rule.BINARY_COLLATION.id)) {
                    String expected=FunctionContracts.patternCollation(target.profile);
                    owned=a.binaryCollations.contains(range) && b.binaryCollations.contains(changed) &&
                            edit.replacement.equals(expected) && !FunctionContracts.isBinaryCollation(edit.original,target.dialect);
                } else if (edit.rule.equals(Rule.TEXT_SEARCH.id)) {
                    owned=TextPatch.consume(searchEdits,edit,changed,a,b);
                    if (owned) {
                        if (edit.original.startsWith("'")) trivia.removed.add(range);
                        else collectWhitespace(source,range,trivia.removed,"TEXT_SEARCH_TRIVIA_REQUIRED");
                        if (edit.replacement.startsWith("'")) trivia.generated.add(changed);
                        else collectWhitespace(target,changed,trivia.generated,"TEXT_SEARCH_TRIVIA_REQUIRED");
                    }
                } else if (edit.rule.equals(Rule.TEXT_LENGTH.id)) {
                    NumericChoices<TextLength> length=a.textLengths.get(range);
                    NumericChoices<TextLength> result=b.textLengths.get(changed);
                    owned=length!=null && length.sameValue(result) &&
                            !(length.values.get(0).preservesUnit(result.values.get(0)) &&
                                    length.values.get(0).acceptsOriginal(edit.original,target.dialect)) &&
                            builtinSpelling(edit,result.values.get(0).nativeName(target.dialect));
                } else if (edit.rule.equals(Rule.SEQUENCE_NEXT.id) || edit.rule.equals(Rule.SEQUENCE_CURRENT.id)) {
                    SequenceValue sequence=a.sequenceCalls.get(range),candidate=b.sequenceCalls.get(changed);
                    owned=sequence!=null && sequence.current==edit.rule.equals(Rule.SEQUENCE_CURRENT.id) &&
                            sequence.sameValue(candidate);
                    if (owned) {
                        collectSequenceReference(source,sequence,trivia.removed);
                        collectSequenceReference(target,candidate,trivia.generated);
                    }
                } else if (edit.rule.equals(Rule.FIRST_NON_NULL.id) || edit.rule.equals(Rule.ABSOLUTE.id)) {
                    ExpressionReader.Operation operation=edit.rule.equals(Rule.ABSOLUTE.id)?
                            ExpressionReader.Operation.ABSOLUTE:ExpressionReader.Operation.FIRST_NON_NULL;
                    FunctionContracts.Invocation call=a.functions.get(range);
                    FunctionContracts.Invocation candidate=b.functions.get(changed);
                    if (call!=null && call.operation==operation) call.verifyOutput(candidate,range.start);
                    owned=call!=null && call.operation==operation && call.equivalent(candidate);
                    if (operation==ExpressionReader.Operation.FIRST_NON_NULL) {
                        NullFallback fallback=a.nullFallbacks.get(range);
                        owned=(owned || fallback!=null && fallback.sameValue(b.nullFallbacks.get(changed))) &&
                                !FunctionContracts.acceptsNullFallback(edit.original,target.dialect) &&
                                builtinSpelling(edit,"COALESCE");
                    } else {
                        String local=FunctionContracts.localSpelling(edit.original);
                        owned=owned && !edit.original.equals(edit.replacement) &&
                                (target.dialect==Dialect.POSTGRESQL && edit.replacement.equals("pg_catalog."+local) ||
                                 target.dialect==Dialect.SQLSERVER && edit.replacement.equals(local));
                    }
                } else if (edit.rule.equals(Rule.TIMESTAMP_FORMAT.id)) {
                    FormattedTimestamp.Slot slot=a.formats.get(range);
                    owned=slot!=null && slot.matches(b.formats.get(changed)) && !edit.original.equals(edit.replacement) &&
                            !(source.dialect.has(Dialect.Feature.PERCENT_DATE_FORMAT) &&
                                    target.dialect.has(Dialect.Feature.PERCENT_DATE_FORMAT)) &&
                            (source.dialect!=target.dialect || source.profile.gregorianWeekStart!=target.profile.gregorianWeekStart);
                    if (owned && slot.role==FormattedTimestamp.Role.FUNCTION)
                        owned=!Token.sameWord(edit.original,edit.replacement) &&
                                edit.replacement.equals(FormattedTimestamp.functionName(target.dialect));
                } else if (edit.rule.equals(Rule.AGGREGATE.id) && filterEdits.contains(range)) {
                    owned=filterEdits.consumes(range,changed);
                    if (owned) {
                        collectWhitespace(source,range,trivia.removed,"AGGREGATE_FILTER_TRIVIA_REQUIRED",true);
                        collectWhitespace(target,changed,trivia.generated,"AGGREGATE_FILTER_TRIVIA_REQUIRED",true);
                    }
                } else if (edit.rule.equals(Rule.AGGREGATE.id)) {
                    owned=(a.indicators.containsKey(range) || a.aggregates.containsKey(range)) &&
                            functionNames.consumes(range,changed);
                } else if (edit.rule.equals(Rule.WINDOW_VALUE.id) && omittedDefaults.remove(range)) {
                    owned=edit.replacement.isEmpty();
                } else if (edit.rule.equals(Rule.WINDOW_RANK.id) || edit.rule.equals(Rule.WINDOW_CAST_RANK.id) ||
                        edit.rule.equals(Rule.WINDOW_VALUE.id) ||
                        edit.rule.equals(Rule.WINDOW_AGGREGATE.id)) {
                    WindowValue slot=a.windows.get(range);
                    owned=slot!=null && slot.rule().id.equals(edit.rule) && functionNames.consumes(range,changed);
                } else if (edit.rule.equals(Rule.MAPPED_FUNCTION.id)) {
                    owned=mappedNames.consumes(range,changed);
                } else if (edit.rule.equals(Rule.NULL_ORDER.id)) {
                    if (sortSlots==null) sortSlots=orderSlots(a.ordering);
                    Integer i=sortSlots.get(range);
                    if (i!=null && i<after.ordering.size()) {
                        OrderKey x=before.ordering.get(i),y=after.ordering.get(i);
                        if (x.sameOrder(y) && range.equals(x.rank) && edit.replacement.equals(x.rankExpression()) &&
                                changed.equals(y.rank) && edit.original.isEmpty()) {
                            collectWhitespace(target,changed,trivia.generated,"ORDER_NULL_RANK_MISMATCH",true);
                            owned=true;
                        } else if (x.sameOrder(y) && x.keyword==null && y.keyword!=null && changed.start==y.anchor &&
                                changed.end==y.placement.end && !x.matchesDefault(target.dialect) &&
                                edit.replacement.equals(x.placementText())) {
                            trivia.generated.add(new Span(changed.start,y.keyword.start));
                            trivia.generated.add(new Span(y.keyword.end,y.placement.start));
                            owned=true;
                        } else owned=x.sameOrder(y) && x.keyword!=null && y.keyword==null &&
                                !OrderKey.explicitNulls(target.dialect) && !edit.original.isEmpty() && edit.replacement.isEmpty();
                    }
                } else if (edit.rule.equals(Rule.DERIVED_COLUMNS.id)) {
                    Integer i=aliasTails.remove(range);
                    if (i!=null && i<after.relations.size() && source.dialect==Dialect.POSTGRESQL &&
                            target.dialect!=Dialect.POSTGRESQL) {
                        QueryContract.Relation x=before.relations.get(i),y=after.relations.get(i);
                        int pos=changed.start;
                        owned=x.sourceColumns.equals(y.sourceColumns) && y.aliasColumnCount==x.sourceColumns.size() &&
                                y.aliasTail!=null && y.aliasTail.start==changed.end;
                        for (int j=x.aliasColumnCount;owned && j<y.aliasColumnCount;j++) {
                            String name=x.sourceColumns.get(j);
                            String quoted=SchemaCatalog.quoteIdentifier(name,target.dialect);
                            int end=pos+2+quoted.length();
                            owned=end<=changed.end && target.sql.startsWith(", ",pos) && target.sql.startsWith(quoted,pos+2) &&
                                    name.equals(b.names.get(new Span(pos+2,end)));
                            pos=end;
                        }
                        owned&=pos==changed.end;
                        if (owned) collectWhitespace(target,changed,trivia.generated,"RELATION_ALIAS_TRIVIA_REQUIRED",true);
                    }
                } else if (edit.rule.equals(Rule.TABLE_ALIAS.id)) {
                    Integer i=aliasSlots.get(range);
                    owned=i!=null && i<after.relations.size() && after.relations.get(i).aliasAs==null &&
                            Token.sameWord(edit.original,"AS") && edit.replacement.isEmpty() &&
                            DialectGrammar.tableAliasAs(target.profile)==DialectGrammar.Support.FORBIDDEN;
                } else if (edit.rule.equals(Rule.SET_DIFFERENCE.id)) {
                    owned=a.setKeywords.get(range)==QueryContract.SetKind.DIFFERENCE &&
                            b.setKeywords.get(changed)==QueryContract.SetKind.DIFFERENCE &&
                            !DialectGrammar.differenceKeyword(target.profile,Token.sameWord(edit.original,"MINUS")) &&
                            builtinSpelling(edit,DialectGrammar.usesMinus(target.dialect)?"MINUS":"EXCEPT");
                } else if (edit.rule.equals(Rule.HIERARCHY_ROOT.id) && rootConstants.remove(range)) {
                    owned=source.dialect==Dialect.ORACLE && b.rootKeywords.isEmpty() && "1".equals(edit.replacement) &&
                            (Token.sameWord(edit.original,"LEVEL") || Token.sameWord(edit.original,"CONNECT_BY_ISLEAF"));
                } else if (edit.rule.equals(Rule.HIERARCHY_ROOT.id)) {
                    Boolean root=a.rootKeywords.get(range);
                    owned=root!=null && source.dialect==Dialect.ORACLE && target.dialect!=Dialect.ORACLE &&
                            b.rootKeywords.isEmpty() && (root?Token.sameWord(edit.original,"START") &&
                                    builtinSpelling(edit,"WHERE"):edit.replacement.isEmpty());
                } else if (edit.rule.equals(Rule.SET_MULTIPLICITY.id)) {
                    QueryContract.SetKind distinct=a.distinctModifiers.get(range);
                    owned=edit.replacement.isEmpty() && (distinct!=null?
                            !DialectGrammar.explicitDistinct(target.profile,distinct):
                            Boolean.TRUE.equals(a.setAllModifiers.get(range)) && !DialectGrammar.setAll(target.profile));
                } else if (edit.rule.equals(Rule.LEGACY_OUTER_JOIN.id)) {
                    owned=joins.legacy(range,changed);
                    if (owned) collectWhitespace(target,changed,trivia.generated,"LEGACY_JOIN_TRIVIA_REQUIRED",true);
                } else if (edit.rule.equals(Rule.LATERAL_JOIN.id)) {
                    owned=joins.lateral(range,changed);
                    if (owned) {
                        collectWhitespace(source,range,trivia.removed,"LATERAL_JOIN_TRIVIA_REQUIRED",true);
                        collectWhitespace(target,changed,trivia.generated,"LATERAL_JOIN_TRIVIA_REQUIRED",true);
                    }
                } else if (edit.rule.equals(Rule.ROW_LIMIT.id)) {
                    owned=rowLimitEdits.consumes(range,changed);
                    if (owned) {
                        collectWhitespace(source,range,trivia.removed,"ROW_LIMIT_TRIVIA_REWRITE_REQUIRED");
                        collectWhitespace(target,changed,trivia.generated,"ROW_LIMIT_TRIVIA_REWRITE_REQUIRED");
                    }
                } else if (edit.rule.equals(Rule.NULL_COMPARISON.id)) {
                    Condition direct=directComparisons.get(range);
                    owned=edit.replacement.equals(nullComparisonEdits.remove(range)) &&
                            (direct==null || direct.equals(after.comparisons.get(changed)));
                    if (owned) {
                        collectWhitespace(source,range,trivia.removed,"NULL_COMPARISON_TRIVIA_REQUIRED");
                        collectWhitespace(target,changed,trivia.generated,"NULL_COMPARISON_TRIVIA_REQUIRED");
                    }
                } else if (edit.rule.equals(Rule.SINGLETON_SOURCE.id)) {
                    Integer i=singletonSlots.get(range);
                    if (i!=null && i<after.nodes.size()) {
                        Span candidate=after.nodes.get(i).singletonFrom;
                        TextEdit required=DialectGrammar.singletonEdit(source,range,target.profile);
                        owned=candidate!=null && required!=null && edit.replacement.equals(required.replacement) &&
                                (edit.replacement.isEmpty()?candidate.start==candidate.end:candidate.equals(changed));
                        if (owned) {
                            collectWhitespace(source,range,trivia.removed,"SINGLE_ROW_RELATION_TRIVIA_REQUIRED");
                            collectWhitespace(target,changed,trivia.generated,"SINGLE_ROW_RELATION_TRIVIA_REQUIRED");
                        }
                    }
                } else if (edit.rule.equals(Rule.INSERT_ROWS.id)) {
                    owned=inserts.accepts(range,changed,false);
                    if (owned) {
                        collectWhitespace(source,range,trivia.removed,"DML_VALUES_TRIVIA_REQUIRED");
                        collectWhitespace(target,changed,trivia.generated,"DML_VALUES_TRIVIA_REQUIRED");
                    }
                } else if (edit.rule.equals(Rule.INSERT_DEFAULTS.id)) {
                    owned=inserts.accepts(range,changed,true);
                    if (owned) {
                        collectWhitespace(source,range,trivia.removed,"DML_VALUES_TRIVIA_REQUIRED");
                        collectWhitespace(target,changed,trivia.generated,"DML_VALUES_TRIVIA_REQUIRED");
                    }
                } else if (edit.rule.equals(Rule.DML_MATCHING_ROWS.id)) {
                    owned=mutationJoinEdits.consumes(range,changed);
                    if (owned) collectWhitespace(target,changed,trivia.generated,"DML_MATCH_TRIVIA_REQUIRED");
                } else if (edit.rule.equals(Rule.DML_RETURN_ROWS.id)) {
                    owned=returnedRowsEdits.consumes(range,changed);
                    if (owned) {
                        collectWhitespace(source,range,trivia.removed,"DML_RETURNING_TRIVIA_REQUIRED",true);
                        collectWhitespace(target,changed,trivia.generated,"DML_RETURNING_TRIVIA_REQUIRED",true);
                    }
                } else if (edit.rule.equals(Rule.DML_UPSERT.id)) {
                    owned=upsert.consumes(range,changed);
                    if (owned) {
                        collectWhitespace(source,range,trivia.removed,"DML_UPSERT_TRIVIA_REQUIRED",true);
                        collectWhitespace(target,changed,trivia.generated,"DML_UPSERT_TRIVIA_REQUIRED",true);
                    }
                } else if (edit.rule.equals(Rule.DDL_TYPE.id) || edit.rule.equals(Rule.DDL_FINITE.id) ||
                        edit.rule.equals(Rule.DDL_COMMENT.id) || edit.rule.equals(Rule.DDL_NULLABILITY.id) ||
                        edit.rule.equals(Rule.DDL_ADD_COLUMN.id) ||
                        edit.rule.equals(Rule.DDL_SEQUENCE.id) || edit.rule.equals(Rule.DDL_INDEX.id)) {
                    owned=definitionEdits.consumes(edit.rule,range,changed);
                    if (owned && (edit.rule.equals(Rule.DDL_TYPE.id) || edit.rule.equals(Rule.DDL_FINITE.id) || edit.rule.equals(Rule.DDL_NULLABILITY.id) ||
                            edit.rule.equals(Rule.DDL_ADD_COLUMN.id))) {
                        collectWhitespace(source,range,trivia.removed,"DDL_CONSTRAINT_TRIVIA_REQUIRED",true);
                        collectWhitespace(target,changed,trivia.generated,"DDL_CONSTRAINT_TRIVIA_REQUIRED",true);
                    }
                    if (owned && (edit.rule.equals(Rule.DDL_COMMENT.id) || edit.rule.equals(Rule.DDL_SEQUENCE.id))) {
                        collectWhitespace(source,range,trivia.removed,"DDL_COMMENT_TRIVIA_REQUIRED");
                        collectWhitespace(target,changed,trivia.generated,"DDL_COMMENT_TRIVIA_REQUIRED");
                    }
                }
            }
            if (!owned) throw new SqlProblem("PATCH_RULE_SCOPE_MISMATCH",range.start);
            if (edit.rule.equals(Rule.GROUPING_FLATTEN.id) || edit.rule.equals(Rule.GROUPING_ROLLUP.id) ||
                    edit.rule.equals(Rule.GROUPING_ORDER.id) || edit.rule.equals(Rule.GROUPING_UNORDERED.id)) {
                Integer owner=groupOwners.remove(range);
                if (owner==null) throw new SqlProblem("PATCH_ROLE_CHANGED",range.start);
                GroupingContract left=before.nodes.get(owner).grouping,right=after.nodes.get(owner).grouping;
                before.verifiedRoles.put(range,groupEvidence.computeIfAbsent(left,GroupingContract::evidence));
                after.verifiedRoles.put(changed,groupEvidence.computeIfAbsent(right,GroupingContract::evidence));
            }
        }
        if (!rootConstants.isEmpty() || !omittedDefaults.isEmpty() || !mappedNames.isEmpty() || !functionNames.isEmpty() || !filterEdits.isEmpty() || !trimEdits.isEmpty() || !nullComparisonEdits.isEmpty() ||
                !rowLimitEdits.isEmpty() || !joins.complete() || !inserts.complete() ||
                !returnedRowsEdits.isEmpty() || !definitionEdits.isEmpty() || !identityCasts.isEmpty() || !quoteEdits.isEmpty() ||
                !truthTests.isEmpty() || !searchEdits.isEmpty() || !postfixCasts.isEmpty() ||
                !localeEdits.isEmpty() || !mutationJoinEdits.isEmpty() || !quotientEdits.isEmpty() || !powerEdits.isEmpty() ||
                !roundingEdits.isEmpty() || !bitwiseEdits.isEmpty() || !patterns.isEmpty() || !remainderEdits.isEmpty() || !groupOwners.isEmpty() || !groupingEdits.isEmpty() || !groupOrders.isEmpty() || !groupSorts.isEmpty() || !calendarEdits.isEmpty() ||
                !strings.isEmpty() || !differences.isEmpty() || !truncations.isEmpty() || !shiftEdits.isEmpty() || !dateInputEdits.isEmpty() || !jsonEdits.isEmpty() || !presenceEdits.isEmpty() || !binaryEdits.isEmpty() ||
                !clockEdits.isEmpty() || !usingKeys.isEmpty() || !requiredOwners.isEmpty() ||
                !textJoinEdits.isEmpty() || !recursion.isEmpty() || !upsert.isEmpty())
            throw new SqlProblem("PATCH_RULE_SCOPE_MISMATCH",patch.prior);
        patch.finish();
        return trivia;
    }
    // Only row delimiters and proven direct bind boundaries may change. The target reader
    // independently proves every row, including duplicate rows, in its original order.
    private static final class InsertProof {
        private enum Boundary { SELECT, UNION, ADJACENT_UNION, SPACE, DUAL, DROP, DEFAULTS, CAST_OPEN, CAST_TYPE }
        private final Map<Span,Boundary> slots=new HashMap<>();
        private final Map<Integer,SqlType> castEnds=new HashMap<>();
        private final Map<Integer,Integer> markerEdges=new HashMap<>();
        private final Map<Integer,Span> literalNulls=new HashMap<>();
        private final SqlSyntax source,target;
        private final InsertRows input,output;
        InsertProof(SqlSyntax source,QueryContract before,SqlSyntax target,QueryContract after) throws SqlProblem {
            this.source=source;
            this.target=target;
            input=before==null || before.mutation==null?null:before.mutation.insertRows;
            output=after==null || after.mutation==null?null:after.mutation.insertRows;
            // Inspect all cells once per statement, never once per punctuation edit.
            if (input==null || source.dialect==target.dialect || after==null || !before.fixedRowsWith(after)) return;
            if (input.defaultColumns>0) {
                if (input.defaultKeyword!=null?InsertRows.standardDefaults(target.dialect):
                        target.dialect.has(Dialect.Feature.EMPTY_VALUES)) return;
                if (output==null || output.tuples.size()!=1)
                    throw new SqlProblem("DML_DEFAULT_ROW_PROFILE_REQUIRED",input.values.start);
                if (input.defaultKeyword!=null) {
                    slots.put(input.defaultKeyword,Boundary.DROP);
                    slots.put(input.values,Boundary.DEFAULTS);
                } else {
                    if (input.emptyColumnsOpen!=null) {
                        slots.put(input.emptyColumnsOpen,Boundary.DROP);
                        slots.put(input.emptyColumnsClose,Boundary.DROP);
                    }
                    slots.put(input.emptyValuesOpen,Boundary.DEFAULTS);
                }
            } else if (input.tuples.size()>DialectGrammar.valuesRowLimit(target.profile)) {
                boolean dual=DialectGrammar.requiresSingletonSource(target.profile);
                if (!input.compatible || dual && !DialectGrammar.systemDual(target.profile) || output!=null)
                    throw new SqlProblem("DML_VALUES_PROFILE_REQUIRED",input.values.start);
                slots.put(input.values,Boundary.SELECT);
                for (Span marker:input.assignmentCasts.keySet()) {
                    if (Token.sameWord(marker.in(source.sql),"NULL")) {
                        Token token=source.active.get(source.activeIndexAt(marker.start));
                        if (token.kind!=Token.Kind.WORD || !token.span.equals(marker))
                            throw new SqlProblem("DML_VALUES_PROFILE_REQUIRED",marker.start);
                        literalNulls.put(marker.start,marker);
                    } else {
                        int start=target.bindOffset(source.requireBinding(marker));
                        // Binding verification established spelling and ordinal.
                        markerEdges.put(marker.start,start);
                        markerEdges.put(marker.end,start+(marker.end-marker.start));
                    }
                    castEnds.put(marker.end,input.assignmentCasts.get(marker));
                    slots.put(new Span(marker.start,marker.start),Boundary.CAST_OPEN);
                    slots.put(new Span(marker.end,marker.end),Boundary.CAST_TYPE);
                }
                for (InsertRows.Tuple tuple:input.tuples) {
                    if (tuple.before!=null) {
                        int comma=tuple.before.start;
                        boolean priorSpace=!dual && comma>=2 && source.sql.charAt(comma-1)==')' &&
                                Character.isWhitespace(source.sql.charAt(comma-2));
                        slots.put(tuple.before,priorSpace?Boundary.ADJACENT_UNION:Boundary.UNION);
                    }
                    slots.put(tuple.open,Boundary.SPACE);
                    slots.put(tuple.close,dual?Boundary.DUAL:Boundary.DROP);
                }
            }
        }
        boolean accepts(Span range,Span changed,boolean defaults) {
            Boundary slot=slots.remove(range);
            if (slot==null || defaults!=(input.defaultColumns>0)) return false;
            String raw=changed.in(target.sql);
            boolean lower=input.values.in(source.sql).equals("values");
            switch (slot) {
                case CAST_OPEN:
                    if (!raw.equals(lower?"cast(":"CAST(")) return false;
                    Span literal=literalNulls.remove(range.start);
                    if (literal==null) return Objects.equals(markerEdges.remove(range.start),changed.end);
                    if (!target.sql.startsWith(literal.in(source.sql),changed.end)) return false;
                    markerEdges.put(literal.end,changed.end+literal.end-literal.start);
                    return true;
                case CAST_TYPE:
                    if (!Objects.equals(markerEdges.remove(range.start),changed.start)) return false;
                    SqlType domain=castEnds.remove(range.start);
                    if (domain==null || !domain.knownNumericDomain(target.dialect)) return false;
                    String suffix=" AS "+target.dialect.decimalCast+"("+domain.precision+","+domain.scale+"))";
                    return raw.equals(lower?suffix.toLowerCase(Locale.ROOT):suffix);
                case DROP: return raw.isEmpty();
                case DEFAULTS:
                    InsertRows.Tuple row=output.tuples.get(0);
                    boolean standard=input.defaultKeyword!=null;
                    if (changed.start!=(standard?output.values.start:row.open.start) ||
                            changed.end!=(standard?row.close.end:row.close.start)) return false;
                    int pos=0;
                    if (standard) {
                        if (!raw.startsWith(input.values.in(source.sql)+" (")) return false;
                        pos=input.values.end-input.values.start+2;
                    } else {
                        if (!raw.startsWith("(")) return false;
                        pos=1;
                    }
                    for (int i=0;i<input.defaultColumns;i++) {
                        if (i>0) {
                            if (!raw.startsWith(", ",pos)) return false;
                            pos+=2;
                        }
                        if (!raw.startsWith(lower?"default":"DEFAULT",pos)) return false;
                        pos+=7;
                    }
                    return standard?pos==raw.length()-1 && raw.endsWith(")"):pos==raw.length();
                case SPACE:
                    boolean adjacent=range.start>0 && range.end<source.sql.length() &&
                            (source.sql.charAt(range.start-1)==',' || range.start==input.values.end) &&
                            !Character.isWhitespace(source.sql.charAt(range.end));
                    return adjacent?" ".equals(raw):raw.isEmpty();
                case SELECT: return raw.equals(lower?"select":"SELECT");
                case ADJACENT_UNION: return raw.equals(lower?"union all select":"UNION ALL SELECT");
                case UNION: case DUAL:
                    int start=range.start>0 && Character.isWhitespace(source.sql.charAt(range.start-1))?0:1;
                    if (start==1 && !raw.startsWith(" ")) return false;
                    String words=slot==Boundary.UNION?"UNION ALL SELECT":"FROM SYS.DUAL";
                    return raw.substring(start).equals(lower?words.toLowerCase(Locale.ROOT):words);
                default: return false;
            }
        }
        boolean complete() { return slots.isEmpty() && castEnds.isEmpty() && markerEdges.isEmpty() && literalNulls.isEmpty(); }
    }

    private static boolean builtinSpelling(TextEdit edit,String name) {
        return name!=null && !Token.sameWord(edit.original,name) &&
                edit.replacement.equals(FunctionContracts.builtinCase(edit.original,name));
    }

    private static boolean sameMovedOperand(SqlSyntax source,QueryContract before,Span operand,
                                            SqlSyntax target,QueryContract after,int start,int end) throws SqlProblem {
        int length=operand.end-operand.start;
        if (length==end-start && source.sql.regionMatches(operand.start,target.sql,start,length)) return true;
        int at=source.activeIndexAt(operand.start),out=target.activeIndexAt(start);
        if (at<0 || out<0) return false;
        int left=operand.start,right=start;
        while (left<operand.end && at<source.active.size() && out<target.active.size()) {
            Span a=source.active.get(at++).span,b=target.active.get(out++).span;
            if (a.end>operand.end || b.end>end || a.start-left!=b.start-right ||
                    !source.sql.regionMatches(left,target.sql,right,a.start-left)) return false;
            String old=a.in(source.sql),changed=b.in(target.sql);
            if (!old.equals(changed)) {
                SqlType type=before.casts.get(a),candidate=after.casts.get(b);
                if (type==null || candidate==null || !type.sameDomain(candidate) ||
                        !necessaryCast(new TextEdit(a,old,changed,Rule.AGGREGATE.id),type,target.dialect)) return false;
            }
            left=a.end;
            right=b.end;
        }
        return left==operand.end && right==end;
    }

    private static boolean necessaryCast(TextEdit edit,SqlType type,Dialect target) {
        if (type.family==SqlType.Family.CHARACTER) {
            if (type.fixedWidth)
                return !target.has(Dialect.Feature.VARIABLE_CHAR_CAST) &&
                        !SqlType.fixedCharacterCast(target,edit.original) && builtinSpelling(edit,"CHAR");
            return !SqlType.variableCharacterCast(target,edit.original) &&
                    builtinSpelling(edit,SqlType.characterCastName(target));
        }
        if (type.integer!=null)
            return IntegerType.resolve(target,edit.original)!=type.integer &&
                    builtinSpelling(edit,type.integer.spelling(target));
        return type.knownNumericDomain(target) && !target.decimalCast(edit.original) &&
                builtinSpelling(edit,target.decimalCast);
    }

    private static boolean castProduction(SqlSyntax source,Span range,QueryContract original,
                                          SqlSyntax target,Span changed,QueryContract parsed) {
        String output=changed.in(target.sql);
        if (range.start!=range.end) {
            if (!"::".equals(range.in(source.sql)) || range.start==0 || range.end>=source.sql.length()) return false;
            int leading=Character.isWhitespace(source.sql.charAt(range.start-1))?0:1;
            int trailing=Character.isWhitespace(source.sql.charAt(range.end))?0:1;
            if (output.length()!=leading+2+trailing || !output.startsWith("AS",leading) ||
                    leading==1 && output.charAt(0)!=' ' || trailing==1 && !output.endsWith(" ")) return false;
            int at=changed.start+leading;
            return parsed.castTokens.contains(new Span(at,at+2));
        }
        if (original.postfixClosings.contains(range)) return ")".equals(output) && parsed.castTokens.contains(changed);
        Integer count=original.postfixOpenings.get(range);
        if (count==null || output.length()!=5*count) return false;
        for (int at=changed.start;at<changed.end;at+=5)
            if (!target.sql.startsWith("CAST(",at) || !parsed.castTokens.contains(new Span(at,at+5))) return false;
        return true;
    }

    private static Roles maskRoles(SqlSyntax source,QueryContract before,SqlSyntax target,QueryContract after)
            throws SqlProblem {
        Roles roles=new Roles(source,target);
        if (before==null || after==null || source.dialect==target.dialect)
            return roles;
        sameCount(before.bitMasks,after.bitMasks);
        for (int i=0;i<before.bitMasks.size();i++) {
            QueryContract.BitMask x=before.bitMasks.get(i),y=after.bitMasks.get(i);
            if (x.operation!=y.operation) throw new SqlProblem("PATCH_ROLE_CHANGED",x.start);
            if (x.name==null && y.name==null) {
                if (x.separator.in(source.sql).equals(y.separator.in(target.sql))) continue;
                if (x.operation!=ArithmeticValue.Op.BIT_XOR) throw new SqlProblem("PATCH_ROLE_CHANGED",x.start);
                int end=y.separator.end;
                if (target.dialect==Dialect.POSTGRESQL && x.separator.end<source.sql.length() &&
                        "+-".indexOf(source.sql.charAt(x.separator.end))>=0) {
                    if (!target.sql.startsWith(" ",end)) throw new SqlProblem("PATCH_ROLE_CHANGED",x.start);
                    end++;
                }
                roles.pairEvidence(x.separator,new Span(y.separator.start,end),before,x::evidence,after,y::evidence);
            } else if (x.name==null && y.name!=null) {
                if (y.opening!=y.name.end) throw new SqlProblem("PATCH_ROLE_CHANGED",x.start);
                roles.pairEvidence(new Span(x.start,x.start),new Span(y.start,y.opening+1),before,x::evidence,after,y::evidence);
                roles.pairEvidence(new Span(x.end,x.end),new Span(y.end-1,y.end),before,x::evidence,after,y::evidence);
                roles.pairEvidence(x.separator,y.separator,before,x::evidence,after,y::evidence);
            } else if (x.name!=null && y.name==null) {
                int deletion=y.opening-(x.opening-x.name.end);
                if (deletion<0) throw new SqlProblem("PATCH_ROLE_CHANGED",x.start);
                roles.pairEvidence(x.name,new Span(deletion,deletion),before,x::evidence,after,y::evidence);
                int end=y.separator.end;
                if (x.separator.end<source.sql.length() && "+-".indexOf(source.sql.charAt(x.separator.end))>=0) {
                    if (!target.sql.startsWith(" ",end)) throw new SqlProblem("PATCH_ROLE_CHANGED",x.start);
                    end++;
                }
                roles.pairEvidence(x.separator,new Span(y.separator.start,end),before,x::evidence,after,y::evidence);
            } else throw new SqlProblem("PATCH_ROLE_CHANGED",x.start);
        }
        return roles;
    }

    // The target reader already checked calendar fields, separators and precision.
    // Prove which parts of the two validated literals actually needed to change.
    private static boolean temporalLiteral(TemporalValue a,TemporalValue b,SqlSyntax source,SqlSyntax target) {
        if (a.temporal()==null || b.temporal()==null || a.literal.end!=a.input.end || b.literal.end!=b.input.end)
            return false;
        String kind=a.literalKind();
        String before=source.sql.substring(a.input.start,a.literal.start);
        String after=target.sql.substring(b.input.start,b.literal.start);
        if (!before.isEmpty() && !Token.sameWord(before,kind+" ") ||
                !after.isEmpty() && !after.equals(kind+" ")) return false;
        String left=a.literal.in(source.sql),right=b.literal.in(target.sql);
        boolean server=(source.dialect==Dialect.SQLSERVER)!=(target.dialect==Dialect.SQLSERVER);
        if (!server || "TIME".equals(kind)) return before.isEmpty()!=after.isEmpty() && left.equals(right);
        if ("DATE".equals(kind)) return left.replace("-","").equals(right.replace("-",""));
        return left.length()==right.length() && left.length()>12 && left.regionMatches(0,right,0,11) &&
                left.regionMatches(12,right,12,left.length()-12);
    }

    private static void pairMappedNames(SqlSyntax source,QueryContract before,SqlSyntax target,QueryContract after,
                                        Roles roles) throws SqlProblem {
        QueryContract.verifyCalls(before.mappedFunctions,after.mappedFunctions,"FUNCTION_EVALUATION_CONTRACT_CHANGED","CALL");
        Iterator<MappedFunction> calls=after.mappedFunctions.values().iterator();
        for (MappedFunction x:before.mappedFunctions.values()) {
            MappedFunction y=calls.next();
            List<Span> a=x.names,b=y.names;
            Span left=a.get(a.size()-1),right=b.get(b.size()-1);
            roles.pair(a.get(0),b.get(0),before,x,after,y);
            roles.pair(left,right,before,x,after,y);
            if (a.size()==3 && b.size()==3) roles.pair(a.get(1),b.get(1),before,x,after,y);
            else if (a.size()!=b.size()) {
                boolean drop=a.size()==3;
                Span owner=drop?a.get(1):b.get(1);
                int end=drop?left.start:right.start;
                String sql=drop?source.sql:target.sql;
                if (owner.end+1!=end || sql.charAt(owner.end)!='.')
                    throw new SqlProblem("FUNCTION_QUALIFIER_TRIVIA_REQUIRED",left.start);
                Span qualified=new Span(owner.start,end);
                roles.pair(drop?qualified:new Span(left.start,left.start),
                        drop?new Span(right.start,right.start):qualified,before,x,after,y);
            }
        }
    }

    // Match occurrences, not just the set of names. A valid SQL alias or an
    // equivalent spelling does not authorize a patch at a different call site.
    private static <T extends TypedValue> void pairFunctions(SqlSyntax source,Map<Span,T> before,
            SqlSyntax target,Map<Span,T> after,Roles names,String role) throws SqlProblem {
        QueryContract.verifyCalls(before,after,"PATCH_RULE_SCOPE_MISMATCH",role);
        Iterator<Map.Entry<Span,T>> candidates=after.entrySet().iterator();
        for (Map.Entry<Span,T> call:before.entrySet()) {
            Map.Entry<Span,T> candidate=candidates.next();
            Span from=call.getKey(),to=candidate.getKey();
            T result=candidate.getValue();
            String original=from.in(source.sql),raw=to.in(target.sql);
            if (original.equals(raw)) continue;
            if (Token.sameWord(original,raw) || !(result instanceof WindowValue?
                    windowName((WindowValue)result,original,raw,target.dialect):
                    aggregateName(result,original,raw,target.dialect)))
                throw new SqlProblem("PATCH_ROLE_CHANGED",from.start);
            names.pair(from,to);
        }
    }

    private static boolean aggregateName(TypedValue result,String original,String raw,Dialect db) {
        String name;
        if (result instanceof GroupingContract.Indicator) {
            boolean multi=((GroupingContract.Indicator)result).arguments.size()>1;
            name=multi && (db==Dialect.ORACLE || db==Dialect.SQLSERVER)?"GROUPING_ID":"GROUPING";
        } else if (result instanceof AggregateValue) {
            name=aggregateName((AggregateValue)result,db);
        } else return false;
        return raw.equals(FunctionContracts.builtinCase(original,name));
    }

    private static String aggregateName(AggregateValue aggregate,Dialect db) {
        if (db==Dialect.SQLSERVER && aggregate.operation==AggregateValue.Operation.COUNT &&
                aggregate.type().integer==IntegerType.BIGINT) return "COUNT_BIG";
        String name=aggregate.operation.name();
        return db==Dialect.POSTGRESQL?"pg_catalog."+name.toLowerCase(Locale.ROOT):name;
    }

    private static boolean windowName(WindowValue result,String original,String raw,Dialect db) {
        if (raw.equals(original)) return false;
        boolean catalog=db==Dialect.POSTGRESQL;
        if (catalog!=raw.startsWith("pg_catalog.")) return false;
        String name=catalog?raw.substring("pg_catalog.".length()):raw;
        if (result.aggregate==null && result.input!=null)
            return name.equals(FunctionContracts.localSpelling(original));
        if (result.aggregate!=null) return raw.equals(aggregateName(result.aggregate,db));
        String operation=result.operation.name();
        return name.equals(catalog?operation.toLowerCase(Locale.ROOT):operation);
    }

    private static Roles truthRoles(SqlCursor input,QueryContract before,SqlCursor output,QueryContract after)
            throws SqlProblem {
        SqlSyntax source=input.syntax,target=output.syntax;
        Roles roles=new Roles(source,target);
        if (before==null || after==null || DialectGrammar.nativeTruthTest(target.dialect)) return roles;
        sameCount(before.truthForms,after.truthForms);
        for (int i=0;i<before.truthForms.size();i++) {
            QueryContract.TruthForm x=before.truthForms.get(i),y=after.truthForms.get(i);
            if (x.suffix==null) continue;
            // Derive ownership from the independently parsed CASE, not from
            // the lengths of the proposed edits or the surrounding trivia.
            int first=input.indexAt(x.suffix.start),last=first+(x.negated?2:1);
            int end=output.indexAt(y.end),open=y.start-1;
            String prefix=x.positive?"(CASE WHEN (":"(CASE WHEN NOT (";
            if (y.suffix!=null || x.negated!=y.negated || end<8 || last>=source.active.size() ||
                    source.active.get(last).span.end!=x.suffix.end ||
                    !Token.matches(target.sql,open,prefix))
                throw new SqlProblem("PATCH_ROLE_CHANGED",x.start);
            roles.pair(new Span(x.start,x.start),new Span(open,open+prefix.length()));
            truthPart(roles,target,end-8,x.negated?end-7:end-5,source.active.get(first).span,
                    x.negated?") THEN":") THEN 1 ELSE");
            if (x.negated) truthPart(roles,target,end-6,end-5,source.active.get(first+1).span,"1 ELSE");
            truthPart(roles,target,end-4,end,source.active.get(last).span,x.negated?"0 END = 0)":"0 END = 1)");
        }
        return roles;
    }

    private static void truthPart(Roles roles,SqlSyntax target,int first,int last,Span original,String expected)
            throws SqlProblem {
        Span actual=new Span(target.active.get(first).span.start,target.active.get(last).span.end);
        if (!Token.sameWord(actual.in(target.sql),expected)) throw new SqlProblem("PATCH_ROLE_CHANGED",original.start);
        roles.pair(original,actual);
    }

    private static Roles returnRoles(SqlSyntax source,QueryContract before,SqlSyntax target,QueryContract after)
            throws SqlProblem {
        Roles roles=new Roles(source,target);
        Mutation left=before==null?null:before.mutation,right=after==null?null:after.mutation;
        DmlResult x=left==null?null:left.result,y=right==null?null:right.result;
        if (x==null && y==null) return roles;
        if (x==null) throw new SqlProblem("DML_RETURNING_CONTRACT_CHANGED",0,"EXTRA","RETURN ROW");
        x.verify(y);
        if (left.kind!=right.kind) throw new SqlProblem("DML_RETURNING_CONTRACT_CHANGED",x.keyword.start);
        x.requireContract(source,target.profile,left.kind,left.effects,right.effects);
        if (x.output!=y.output) {
            String raw=x.keyword.in(source.sql);
            String word=y.output?"OUTPUT":"RETURNING";
            if (raw.equals(raw.toLowerCase(Locale.ROOT))) word=word.toLowerCase(Locale.ROOT);
            if (!word.equals(y.keyword.in(target.sql)))
                throw new SqlProblem("DML_RETURNING_CONTRACT_CHANGED",x.keyword.start);
        }
        boolean moved=x.output!=y.output && (x.output?x.clause.end!=DmlResult.tail(source):x.preceding!=x.outputAnchor);
        if (moved) {
            int anchor=x.output?DmlResult.tail(source):x.outputAnchor;
            int start=x.clause.start==x.preceding+1 && source.sql.charAt(x.preceding)==' '?x.preceding:x.clause.start;
            if (y.clause.start!=y.preceding+1 || target.sql.charAt(y.preceding)!=' ')
                throw new SqlProblem("DML_RETURNING_TRIVIA_REQUIRED",start);
            roles.deletedAfter(new Span(start,x.clause.end),x.output?y.outputAnchor:DmlResult.tail(target));
            roles.pair(new Span(anchor,anchor),new Span(y.preceding,y.clause.end));
        } else if (x.output!=y.output) roles.pair(x.keyword,y.keyword);
        int a=x.keyword.end,b=y.keyword.end;
        for (int i=0;i<x.fields.size();i++) {
            DmlResult.Field p=x.fields.get(i),q=y.fields.get(i);
            int first=p.qualifier==null?p.name.start:p.qualifier.start;
            int second=q.qualifier==null?q.name.start:q.qualifier.start;
            boolean alias=p.alias==null && !p.column.equals(p.label);
            if ((p.alias!=null || alias)!=(q.alias!=null) ||
                    !SchemaCatalog.identifierSpelling(p.name.in(source.sql),p.column,target.dialect,target.profile,
                            y.output?IdentifierRules.Position.AFTER_DOT:IdentifierRules.Position.NAME).equals(q.name.in(target.sql)))
                throw new SqlProblem("DML_RETURNING_CONTRACT_CHANGED",p.name.start);
            if (!x.output && y.output && (!(x.before?"DELETED.":"INSERTED.").equals(q.qualifier.in(target.sql)) ||
                    q.qualifier.end!=q.name.start))
                throw new SqlProblem("DML_RETURNING_ROW_IMAGE_REQUIRED",p.name.start);
            if (alias && !target.sql.substring(q.name.end,q.alias.end).equals(" AS "+SchemaCatalog.quoteIdentifier(p.label,target.dialect)))
                throw new SqlProblem("DML_RETURNING_CONTRACT_CHANGED",p.name.start);
            if (p.alias!=null && (p.aliasPosition!=q.aliasPosition ||
                    !SchemaCatalog.identifierSpelling(p.alias.in(source.sql),p.label,target.dialect,
                            target.profile,p.aliasPosition).equals(q.alias.in(target.sql))))
                throw new SqlProblem("DML_RETURNING_CONTRACT_CHANGED",p.alias.start);
            if (moved) {
                String gap=source.sql.substring(a,first);
                if (p.qualifier!=null) gap+=source.sql.substring(p.qualifier.end,p.name.start);
                if (!gap.equals(target.sql.substring(b,second)) || p.alias!=null &&
                        !source.sql.substring(p.name.end,p.alias.start).equals(target.sql.substring(q.name.end,q.alias.start)))
                    throw new SqlProblem("DML_RETURNING_TRIVIA_REQUIRED",p.name.start);
            } else {
                if (x.output && !y.output) {
                    int at=q.name.start-(p.name.start-p.qualifier.end);
                    if (at<b) throw new SqlProblem("DML_RETURNING_TRIVIA_REQUIRED",p.name.start);
                    roles.pair(p.qualifier,new Span(at,at));
                }
                roles.pair(p.name,new Span(!x.output && y.output?second:q.name.start,alias?q.alias.end:q.name.end));
                if (p.alias!=null) roles.pair(p.alias,q.alias);
            }
            a=p.alias==null?p.name.end:p.alias.end;
            b=q.alias==null?q.name.end:q.alias.end;
        }
        return roles;
    }

    private static Roles numericRoles(SqlSyntax source,QueryContract before,SqlSyntax target,QueryContract after,
                                      Map<Span,NumericDisplay> slots) throws SqlProblem {
        Roles roles=new Roles(source,target);
        if (before==null || after==null || source.dialect==target.dialect) return roles;
        sameCount(before.numericLocales,after.numericLocales);
        for (int i=0;i<before.numericLocales.size();i++) {
            NumericDisplay x=before.numericLocales.get(i),y=after.numericLocales.get(i);
            if (x.currency()) {
                if (x.mask==null || y.mask==null || !x.fixedMask.equals(y.fixedMask) ||
                        !y.mask.in(target.sql).equals("'"+x.targetCurrency(target.dialect)+"'") ||
                        !x.display.sameValue(y.display))
                    throw new SqlProblem("NUMERIC_FORMAT_TARGET_REQUIRED",x.call.start);
                roles.pair(x.mask,y.mask,before,x.display,after,y.display);
                slots.put(x.mask,x);
                continue;
            }
            boolean exponent=x.exponent();
            if (!exponent && x.localeArgument==null) continue;
            if (y.localeArgument!=null || !x.fixedMask.equals(y.fixedMask) ||
                    !exponent && y.mask!=null && !y.mask.in(target.sql).equals("'"+x.fixedMask+"'"))
                throw new SqlProblem("NUMERIC_FORMAT_LOCALE_REQUIRED",x.call.start);
            if (!exponent) {
                roles.pair(x.mask,y.mask,before,x.display,after,y.display);
                if (x.mask!=null) slots.put(x.mask,x);
                roles.deletedAfter(x.localeArgument,y.maskEnd,before,x.display,after,y.display);
                slots.put(x.localeArgument,x);
            }
            boolean swap=x.fixedMask.indexOf(',')>=0;
            if (!exponent && (x.point!=',' || !swap && x.fixedMask.indexOf('.')<0)) continue;
            String name=swap?NumericDisplay.swapFunction(target.dialect):FunctionContracts.replaceName(target.dialect);
            if (name==null) throw new SqlProblem("NUMERIC_FORMAT_TARGET_REQUIRED",x.call.start);
            int start=y.call.start-name.length()-1;
            String suffix=exponent?NumericDisplay.exponentSuffix(target.dialect):
                    swap?NumericDisplay.SWAP_SEPARATORS:NumericDisplay.DECIMAL_REPLACEMENT;
            if (suffix==null) throw new SqlProblem("NUMERIC_EXPONENT_RENDERING_REQUIRED",x.call.start);
            TextValue adjusted=start<0?null:after.decimalReplacements.get(new Span(start,y.call.start-1));
            if (adjusted==null || !target.sql.startsWith(name+"(",start) ||
                    !target.sql.startsWith(suffix,y.call.end))
                throw new SqlProblem("NUMERIC_FORMAT_TARGET_REQUIRED",x.call.start);
            Span prefix=new Span(x.call.start,x.call.start),tail=new Span(x.call.end,x.call.end);
            roles.pair(prefix,new Span(start,y.call.start),before,x.display,after,adjusted);
            roles.pair(tail,new Span(y.call.end,y.call.end+suffix.length()),before,x.display,after,adjusted);
            slots.put(prefix,x);
            slots.put(tail,x);
        }
        return roles;
    }

    private static Roles pageRoles(SqlSyntax source,QueryContract before,SqlSyntax target,QueryContract after) throws SqlProblem {
        Roles roles=new Roles(source,target);
        if (before==null || after==null || before.fixedRowsWith(after)) return roles;
        sameCount(before.nodes,after.nodes);
        Map<Integer,QueryContract.Node> owners=new HashMap<>();
        if (!before.outerCaps.isEmpty()) for (QueryContract.Node candidate:after.nodes) {
            if (candidate.relations.size()!=1) continue;
            int id=candidate.relations.get(0).sourceQuery;
            if (id>=0) owners.put(id,owners.containsKey(id)?null:candidate);
        }
        for (QueryContract.Node node:before.nodes) {
            RowLimit x=node.limit,y=after.nodes.get(node.id).limit;
            if (x==null && y==null) continue;
            if (x==null || !x.sameRows(y))
                throw new SqlProblem("ROW_LIMIT_CONTRACT_CHANGED",x==null?0:x.span.start);
            Span page=before.membershipPages.get(x);
            Span opening=after.pageOpenings.get(y),closing=after.pageClosings.get(y);
            if (page!=null) {
                if (opening==null || closing==null || !DialectGrammar.requiresMembershipTable(target.dialect))
                    throw new SqlProblem("IN_SUBQUERY_LIMIT_UNAVAILABLE",x.span.start);
                roles.pair(new Span(page.start,page.start),opening);
                if (x.syntax!=RowLimit.Syntax.TOP) roles.pair(new Span(page.end,page.end),closing);
            }
            if (!x.requiresRewrite(target.profile)) continue;
            if (x.syntax==RowLimit.Syntax.ROWNUM) {
                Span cap=before.outerCaps.get(x);
                QueryContract.Node owner=owners.get(node.id);
                if (cap==null || owner==null || owner.fromEnd<0 || owner.predicate!=null || owner.limit!=null ||
                        y.bound() || y.span.start==0 || target.sql.charAt(y.span.start-1)!=' ' ||
                        y.syntax!=RowLimit.Syntax.LIMIT && y.syntax!=RowLimit.Syntax.FETCH)
                    throw new SqlProblem("ROW_LIMIT_CONTRACT_CHANGED",x.tail);
                roles.pair(x.span,new Span(y.span.start-1,y.span.end));
                roles.deletedAfter(cap,owner.fromEnd);
            } else if (x.bound() || x.preserveOperands(source)) {
                RowLimit anchors=x.preserveOperands(source)?x:null;
                List<Span> left=x.clauseParts(source,anchors),right=y.clauseParts(target,anchors);
                if (left.size()!=right.size() || x.syntax==RowLimit.Syntax.TOP || y.syntax==RowLimit.Syntax.TOP)
                    throw new SqlProblem("BIND_CONTRACT_CHANGED",x.span.start);
                for (int i=0;i<left.size();i++) {
                    Span from=left.get(i),to=right.get(i);
                    if (page!=null && i==left.size()-1 && from.start==page.end && from.end==page.end &&
                            to.start<to.end && to.end==closing.start)
                        throw new SqlProblem("IN_SUBQUERY_LIMIT_UNAVAILABLE",from.start);
                    roles.pair(from,to);
                }
            } else if (x.syntax==RowLimit.Syntax.TOP || y.syntax==RowLimit.Syntax.TOP) {
                // TOP changes clause position. The new clause owns one leading space.
                int inserted=x.syntax==RowLimit.Syntax.TOP?x.tail:x.header;
                if (inserted<0 || y.span.start==0 ||
                        target.sql.charAt(y.span.start-1)!=' ')
                    throw new SqlProblem("ROW_LIMIT_CONTRACT_CHANGED",x.span.start);
                roles.deletedAfter(x.span,x.syntax==RowLimit.Syntax.TOP?y.header:y.tail);
                roles.pair(new Span(inserted,inserted),new Span(y.span.start-1,page==null?y.span.end:closing.end));
            } else roles.pair(x.span,y.span);
        }
        return roles;
    }

    private static Map<Span,TextPatch> verifiedSearches(SqlSyntax source,QueryContract before,
                                                      SqlSyntax target,QueryContract after) throws SqlProblem {
        if (before==null) return Collections.emptyMap();
        if (after==null || before.searches.size()!=after.searches.size())
            throw new SqlProblem("TEXT_SEARCH_STRUCTURE_CHANGED",0);
        Map<Span,TextPatch> slots=new HashMap<>();
        Iterator<NumericChoices<TextSearch>> candidates=after.searches.values().iterator();
        for (NumericChoices<TextSearch> original:before.searches.values()) {
            NumericChoices<TextSearch> candidate=candidates.next();
            TextSearch a=original.values.get(0),b=candidate.values.get(0);
            if (!original.sameValue(candidate)) throw new SqlProblem("TEXT_SEARCH_OPERANDS_CHANGED",a.name.start);
            if (a.dropsDefault(target.dialect) ||
                    a.form==b.form && b.suffix==null && a.keepNativeOrder(source,target.dialect)) {
                if (b.suffix!=null || !a.removableDefault(source.sql))
                    throw new SqlProblem("TEXT_SEARCH_TRIVIA_REQUIRED",a.name.start);
                TextPatch.record(slots,a.suffix,"",original,candidate);
            } else if ((a.suffix==null)!=(b.suffix==null)) {
                throw new SqlProblem("TEXT_SEARCH_OPERANDS_CHANGED",a.name.start);
            }
            if (a.occurrence!=null && !b.form.acceptsOccurrence(target.dialect)) {
                if (b.occurrence!=null || !a.removableOccurrence(source.sql))
                    throw new SqlProblem("TEXT_SEARCH_TRIVIA_REQUIRED",a.occurrence.start);
                TextPatch.record(slots,a.occurrence,"",original,candidate);
            } else if ((a.occurrence==null)!=(b.occurrence==null))
                throw new SqlProblem("TEXT_SEARCH_OPERANDS_CHANGED",a.name.start);
            if (a.form==b.form) continue;
            if (a.supported(a.form,target.dialect) || !a.supported(b.form,target.dialect))
                throw new SqlProblem("TEXT_SEARCH_UNNECESSARY_REWRITE",a.name.start);
            TextPatch.record(slots,a.name,b.name.in(target.sql),original,candidate);
            if (a.form==TextSearch.Form.POSITION) TextPatch.record(slots,a.separator,",",original,candidate);
            if (b.form==TextSearch.Form.POSITION) {
                String operator=(a.first.end==a.separator.start?" ":"")+b.separator.in(target.sql)+
                        (a.separator.end==a.last.start?" ":"");
                TextPatch.record(slots,a.separator,operator,original,candidate);
            }
            if (a.form.needleFirst==b.form.needleFirst) continue;
            for (TextSearch.Form form:TextSearch.Form.values())
                if (form.needleFirst==a.form.needleFirst && a.supported(form,target.dialect))
                    throw new SqlProblem("TEXT_SEARCH_UNNECESSARY_REWRITE",a.name.start);
            if (!a.canSwap(source) || !b.canSwap(target) ||
                    !a.first.in(source.sql).equals(b.last.in(target.sql)) ||
                    !a.last.in(source.sql).equals(b.first.in(target.sql)))
                throw new SqlProblem("TEXT_SEARCH_ARGUMENT_ORDER_REQUIRED",a.first.start);
            if (!a.first.in(source.sql).equals(a.last.in(source.sql))) {
                TextPatch.record(slots,a.first,b.first.in(target.sql),original,candidate);
                TextPatch.record(slots,a.last,b.last.in(target.sql),original,candidate);
            }
        }
        return slots;
    }

    // Match postorder nodes from both parses. Only grammatical delimiters may change.
    // Nested infix joins may acquire several opening or closing tokens
    // at one coordinate. Keep each parsed contract with the combined edit.
    private static final class TextPatch {
        final StringBuilder replacement=new StringBuilder();
        final StringJoiner left=new StringJoiner(" / "),right=new StringJoiner(" / ");
        int count;

        static boolean consume(Map<Span,TextPatch> patches,TextEdit edit,Span changed,QueryContract a,QueryContract b) {
            TextPatch patch=patches.remove(edit.range);
            if (patch==null || !edit.replacement.contentEquals(patch.replacement)) return false;
            a.verifiedRoles.put(edit.range,patch.left.toString());
            b.verifiedRoles.put(changed,patch.right.toString());
            return true;
        }

        static void record(Map<Span,TextPatch> patches,Span span,String text,TypedValue source,TypedValue target)
                throws SqlProblem {
            if (patches.containsKey(span)) throw new SqlProblem("PATCH_ROLE_CHANGED",span.start);
            TextPatch patch=new TextPatch();
            patch.replacement.append(text);
            patch.left.add(source.operationEvidence()+" -> "+source.domainEvidence());
            patch.right.add(target.operationEvidence()+" -> "+target.domainEvidence());
            patches.put(span,patch);
        }

        static void record(Map<Span,TextPatch> patches,Span span,String text,TextJoin source,TextJoin target)
                throws SqlProblem {
            TextPatch patch=patches.computeIfAbsent(span,key->new TextPatch());
            if (patch.count!=0 && span.start!=span.end)
                throw new SqlProblem("TEXT_CONCAT_PATCH_CONFLICT",span.start);
            patch.replacement.append(text);
            if (++patch.count<=16) {
                patch.left.add(source.evidence());
                patch.right.add(target.evidence());
            } else if (patch.count==17) {
                patch.left.add("...");
                patch.right.add("...");
            }
        }
    }

    private static Map<Span,TextPatch> verifiedTextJoins(SqlSyntax source,QueryContract before,
                                                       SqlSyntax target,QueryContract after) throws SqlProblem {
        if (before==null) return Collections.emptyMap();
        if (after==null || before.textJoins.size()!=after.textJoins.size())
            throw new SqlProblem("TEXT_JOIN_STRUCTURE_CHANGED",0);
        Map<Span,TextPatch> slots=new HashMap<>();
        for (int i=0;i<before.textJoins.size();i++) {
            TextJoin a=before.textJoins.get(i),b=after.textJoins.get(i);
            if (a==null || b==null || a.separator==null || b.separator==null)
                throw new SqlProblem("TEXT_JOIN_STRUCTURE_CHANGED",a==null?0:a.start);
            if ((i&127)==0) SqlSyntax.checkpoint(a.start);
            if (!a.sameOutcomes(b)) throw new SqlProblem("TEXT_JOIN_OPERANDS_CHANGED",a.start);
            boolean wasCall=a.name!=null,isCall=b.name!=null;
            if (wasCall!=isCall && (a.result.op!=TextValue.Op.CONCATENATE || a.matches(target.profile,wasCall)))
                throw new SqlProblem("TEXT_JOIN_UNNECESSARY_REWRITE",a.start);
            String spelling=isCall?b.name.in(target.sql):"";
            if (wasCall) {
                if (!Token.sameWord(a.name.in(source.sql),spelling)) TextPatch.record(slots,a.name,spelling,a,b);
                else if (!a.name.in(source.sql).equals(spelling)) throw new SqlProblem("TEXT_JOIN_CASE_CHANGED",a.name.start);
            } else if (isCall) {
                TextPatch.record(slots,new Span(a.start,a.start),spelling+"(",a,b);
                TextPatch.record(slots,new Span(a.end,a.end),")",a,b);
            }
            String separator=b.separator.in(target.sql);
            if (!separator.equals(a.separator.in(source.sql))) TextPatch.record(slots,a.separator,separator,a,b);
        }
        return slots;
    }

    // Validate both removed ranges against the original token stream, independently
    // of the planner's choice of edit boundaries. No inactive token may disappear.
    private static boolean identityCastTokens(SqlCursor index,QueryContract.PredicateCast cast,boolean postfix)
            throws SqlProblem {
        SqlSyntax syntax=index.syntax;
        List<Token> active=syntax.active;
        if (!postfix) {
            int start=index.indexAt(cast.opening.start);
            if (start+1>=active.size() || !syntax.is(active.get(start),"CAST") ||
                    !syntax.is(active.get(start+1),"(") || active.get(start+1).span.end!=cast.opening.end ||
                    !horizontalTrivia(syntax.sql,active.get(start).span.end,active.get(start+1).span.start)) return false;
        }
        int at=index.indexAt(cast.separator.start);
        if (at+1>=active.size() || !syntax.is(active.get(at),postfix?"::":"AS") ||
                !active.get(at).span.equals(cast.separator) || !active.get(at+1).span.equals(cast.type)) return false;
        SqlType domain=cast.declared;
        if (domain.integer==null && (domain.precision==null || domain.scale==null)) return false;
        boolean implicit=domain.integer==null && at+4<active.size() && syntax.is(active.get(at+4),")");
        int lastType=at+(domain.integer!=null?1:implicit?4:6);
        int last=postfix?lastType:lastType+1;
        if (last>=active.size() || active.get(last).span.end!=cast.closing.end) return false;
        if (!postfix && (!active.get(last).span.equals(cast.closing) || !syntax.is(active.get(last),")"))) return false;
        for (int i=at+1;i<=last;i++)
            if (!horizontalTrivia(syntax.sql,active.get(i-1).span.end,active.get(i).span.start)) return false;
        if (domain.integer!=null) return IntegerType.resolve(syntax.dialect,cast.type.in(syntax.sql))==domain.integer;
        return syntax.dialect.decimalCast(cast.type.in(syntax.sql)) && syntax.is(active.get(at+2),"(") &&
                SqlType.modifier(active.get(at+3),syntax.sql,domain.precision) && syntax.is(active.get(lastType),")") &&
                (implicit?domain.scale==0:syntax.is(active.get(at+4),",") &&
                        SqlType.modifier(active.get(at+5),syntax.sql,domain.scale));
    }

    private static boolean horizontalTrivia(String sql,int start,int end) {
        for (int i=start;i<end;i++) if (sql.charAt(i)!=' ' && sql.charAt(i)!='\t') return false;
        return start<=end;
    }

    private static Map<Span,String> verifiedNullComparisons(SqlSyntax source,QueryContract before,SqlSyntax target,QueryContract after,
                                                              Map<Span,Condition> direct)
            throws SqlProblem {
        if (before==null || before.nullComparisons.isEmpty() && after.nullComparisons.isEmpty()) return Collections.emptyMap();
        Map<Span,String> expected=new HashMap<>();
        Iterator<NullComparison> remaining=after.nullComparisons.iterator();
        for (NullComparison original:before.nullComparisons) {
            Condition operands=original.equality;
            boolean ordinary=operands.op==Condition.Op.EQ &&
                    (target.dialect==Dialect.SQLSERVER && !DialectGrammar.Production.DISTINCT_PREDICATE.accepts(target.profile) ||
                     original.style!=NullComparison.Style.DECODE &&
                             (target.dialect==Dialect.ORACLE || target.dialect==Dialect.TIBERO));
            if (ordinary) {
                if (operands.left.nullability()!=TypedValue.Nullability.NOT_NULL ||
                        operands.right.nullability()!=TypedValue.Nullability.NOT_NULL)
                    throw new SqlProblem("NULL_COMPARISON_CONTRACT_CHANGED",original.operator.start);
                Condition.Op op=original.negated?Condition.Op.NE:Condition.Op.EQ;
                direct.put(original.operator,Condition.test(op,operands.left,operands.right));
                comparisonSlot(source,expected,original.prefix,"");
                comparisonSlot(source,expected,original.operator,original.negated?"<>":"=");
                comparisonSlot(source,expected,original.suffix,"");
                continue;
            }
            if (!remaining.hasNext()) throw new SqlProblem("NULL_COMPARISON_CONTRACT_CHANGED",original.operator.start);
            NullComparison candidate=remaining.next();
            if (!operands.equals(candidate.equality) || original.negated!=candidate.negated ||
                    candidate.style!=NullComparison.style(target.profile,candidate.operator.start))
                throw new SqlProblem("NULL_COMPARISON_CONTRACT_CHANGED",original.operator.start);
            if (original.style==candidate.style) continue;
            // Use only the grammatical slots of the independently parsed predicate.
            String prefix=candidate.prefix.in(target.sql),infix=candidate.operator.in(target.sql),suffix=candidate.suffix.in(target.sql);
            if (candidate.style==NullComparison.Style.DISTINCT) {
                if (NullComparison.needsSeparator(source.sql,original.operator.start-1)) infix=" "+infix;
                if (NullComparison.needsSeparator(source.sql,original.operator.end)) infix+=" ";
            } else if (candidate.style==NullComparison.Style.DECODE) {
                if (!prefix.equals("DECODE(") || !suffix.matches(", 1, 0\\) = [01]"))
                    throw new SqlProblem("NULL_COMPARISON_TRIVIA_REQUIRED",original.operator.start);
                if (NullComparison.wordEdge(source.sql,original.suffix.end)) suffix+=" ";
            } else if (candidate.negated && !prefix.equals("NOT ("))
                throw new SqlProblem("NULL_COMPARISON_TRIVIA_REQUIRED",original.operator.start);
            comparisonSlot(source,expected,original.prefix,prefix);
            comparisonSlot(source,expected,original.operator,infix);
            comparisonSlot(source,expected,original.suffix,suffix);
        }
        if (remaining.hasNext()) throw new SqlProblem("NULL_COMPARISON_CONTRACT_CHANGED",0);
        return expected;
    }

    private static void comparisonSlot(SqlSyntax source,Map<Span,String> slots,Span range,String replacement)
            throws SqlProblem {
        String original=range.in(source.sql);
        if (original.equals(replacement)) return;
        if (!original.matches("[0-9A-Za-z!<=>(), \\t]*") || !replacement.matches("[0-9A-Za-z<=>(), ]*") ||
                replacement.contains("  ") || slots.put(range,replacement)!=null)
            throw new SqlProblem("NULL_COMPARISON_TRIVIA_REQUIRED",range.start);
    }

    private static void collectSequenceReference(SqlSyntax syntax,SequenceValue sequence,Set<Span> movable) throws SqlProblem {
        String diagnostic="SEQUENCE_REFERENCE_TRIVIA_REQUIRED";
        if (sequence.literal==null) collectWhitespace(syntax,sequence.range,movable,diagnostic,true);
        else collectQuotedFragment(syntax,sequence.range,Collections.singletonList(sequence.literal),movable,diagnostic);
    }

    private static void collectQuotedFragment(SqlSyntax syntax,Span range,List<Span> literals,Set<Span> movable,
                                              String diagnostic) throws SqlProblem {
        int start=range.start;
        for (Span literal:literals) {
            if (literal==null || literal.start<start || literal.end>range.end || literal.start==literal.end)
                throw new SqlProblem("PATCH_LITERAL_RANGE_REQUIRED",start);
            int index=syntax.tokenIndexAt(literal.start);
            if (index>=syntax.tokens.size() || !syntax.tokens.get(index).span.equals(literal))
                throw new SqlProblem("PATCH_LITERAL_RANGE_REQUIRED",literal.start);
            collectWhitespace(syntax,new Span(start,literal.start),movable,diagnostic,true);
            movable.add(literal);
            start=literal.end;
        }
        collectWhitespace(syntax,new Span(start,range.end),movable,diagnostic,true);
    }

    // Recover ownership from the independently lexed candidate. Quote pairs
    // inside one escaped literal must never become separate movable regions.
    private static List<Span> quotedSpans(SqlSyntax syntax,Span range) throws SqlProblem {
        List<Span> spans=new ArrayList<>();
        for (int i=syntax.tokenIndexAt(range.start);i<syntax.tokens.size();i++) {
            Token token=syntax.tokens.get(i);
            if (token.span.start>=range.end) break;
            if (token.kind!=Token.Kind.STRING) continue;
            if (token.span.start<range.start || token.span.end>range.end)
                throw new SqlProblem("PATCH_LITERAL_RANGE_REQUIRED",token.span.start);
            spans.add(token.span);
        }
        return spans;
    }

    private static void collectWhitespace(SqlSyntax syntax,Span range,Set<Span> movable,String diagnostic) throws SqlProblem {
        collectWhitespace(syntax,range,movable,diagnostic,false);
    }

    private static void collectWhitespace(SqlSyntax syntax,Span range,Set<Span> movable,String diagnostic,boolean identifier)
            throws SqlProblem {
        if (range.start==range.end) return;
        for (int i=syntax.tokenIndexAt(range.start);i<syntax.tokens.size();i++) {
            Token token=syntax.tokens.get(i);
            if (token.span.start>=range.end) break;
            if (token.span.start<range.start || token.span.end>range.end ||
                    token.kind!=Token.Kind.WORD && token.kind!=Token.Kind.NUMBER && token.kind!=Token.Kind.SYMBOL &&
                            token.kind!=Token.Kind.SPACE && !(identifier && token.kind==Token.Kind.IDENTIFIER))
                throw new SqlProblem(diagnostic,token.span.start);
            if (token.kind==Token.Kind.SPACE) {
                String space=token.span.in(syntax.sql);
                if (space.indexOf('\n')>=0 || space.indexOf('\r')>=0) throw new SqlProblem(diagnostic,token.span.start);
                movable.add(token.span);
            }
        }
    }

    private static boolean protectedToken(Token token) {
        switch (token.kind) {
            case WORD: case IDENTIFIER: case NUMBER: case SYMBOL: return false;
            default: return true;
        }
    }
}
