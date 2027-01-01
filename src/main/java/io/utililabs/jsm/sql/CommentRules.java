package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.List;

/** Delimiter edits only. The target CST must independently retain each comment and its attachment. */
final class CommentRules {
    /** Keep the lexer lossless. Only the server grammar can classify a hint-shaped comment. */
    static List<Token> classifyHints(String sql,List<Token> tokens,DialectProfile profile) throws SqlProblem {
        if (!profile.dialect.has(Dialect.Feature.BLOCK_HINT)) return tokens;
        List<Token> changed=null;
        Token previous=null;
        for (int i=0;i<tokens.size();i++) {
            Token token=tokens.get(i);
            if ((i&1023)==0) SqlSyntax.checkpoint(token.span.start);
            Token classified=classifyHint(sql,token,previous,profile);
            if (classified!=token) {
                if (changed==null) changed=new java.util.ArrayList<>(tokens);
                changed.set(i,classified);
            }
            if (!token.trivia() && token.kind!=Token.Kind.HINT && token.kind!=Token.Kind.EXECUTABLE_BOUNDARY)
                previous=token;
        }
        return changed==null?tokens:java.util.Collections.unmodifiableList(changed);
    }

    static Token classifyHint(String sql,Token token,Token previous,DialectProfile profile) {
        return token.kind==Token.Kind.HINT && !hintPosition(sql,previous,profile)?
                new Token(Token.Kind.COMMENT,token.span.start,token.span.end):token;
    }

    static SqlProblem hintProblem(String sql,int at) {
        return new SqlProblem("HINT_TARGET_EVIDENCE_REQUIRED",at,sql.startsWith("--+",at)?"LINE_HINT":"BLOCK_HINT");
    }

    private static boolean hintPosition(String sql,Token previous,DialectProfile profile) {
        switch (profile.dialect) {
            case MARIADB: return profile.blockHintsPossible();
            case ORACLE: case MYSQL:
                // A run of comments can share one very long identifier.
                // Bound the lookup before copying or folding any source text.
                if (previous==null || previous.kind!=Token.Kind.WORD ||
                        previous.span.end-previous.span.start>7) return false;
                switch (Token.keyword(previous.span.in(sql))) {
                    case "SELECT": case "INSERT": case "UPDATE": case "DELETE": return true;
                    case "MERGE": return profile.dialect==Dialect.ORACLE;
                    case "REPLACE": return profile.dialect==Dialect.MYSQL;
                    default: return false;
                }
            default: return true;
        }
    }

    static boolean needsLineBoundary(String raw,DialectProfile destination) {
        return raw.startsWith("/*+") && destination.blockHintsPossible() ||
                destination.comment(raw)!=DialectProfile.Execution.INACTIVE;
    }

    // A complete source block may close early or stay open in the destination.
    // Keep the payload opaque, including inner delimiters and disabled SQL.
    static boolean differentBlockEnd(String raw,Dialect target) {
        if (!raw.startsWith("/*")) return false;
        // A source lexer already consumed exactly one complete token. In a
        // flat block the first close is final, even with an unmatched opener.
        boolean innerClose=raw.indexOf("*/",2)!=raw.length()-2;
        return target.nestedComments()?!innerClose && raw.indexOf("/*",2)>=0:innerClose;
    }

    // A flat source block may contain unmatched openers. At an inline boundary
    // a line comment would swallow live SQL. Close only the extra nesting levels.
    private static String extraClosers(String raw,int position) throws SqlProblem {
        int end=raw.length()-2;
        if (raw.charAt(end-1)=='/') throw new SqlProblem("COMMENT_EXECUTION_BOUNDARY_CHANGED",position);
        StringBuilder closers=new StringBuilder();
        for (int i=2;i<end-1;i++) {
            if ((i&8191)==0) SqlSyntax.checkpoint(position+i);
            if (raw.startsWith("/*",i)) {
                if (closers.length()>=8192) throw new SqlProblem("COMMENT_EXECUTION_BOUNDARY_CHANGED",position+i);
                closers.append("*/");
                i++;
            }
        }
        return closers.toString();
    }

    static String lineDelimiter(String sql,int body,Dialect target) {
        // A newly adjacent hash and opening brace would create a MyBatis
        // parameter before the server ever sees the comment.
        if (target.hashComments()) return sql.startsWith("{",body)?"-- ":"#";
        // The separator belongs to the new delimiter. Never consume a byte
        // of the original body, including an initial plus or space.
        return target.has(Dialect.Feature.LINE_HINT) && sql.startsWith("+",body)?"-- ":"--";
    }

    // Only horizontal padding may follow a protected block. A terminator,
    // another comment or any executable token must remain outside it.
    static int paddingEnd(String sql,int end) {
        while (end<sql.length() && (sql.charAt(end)==' ' || sql.charAt(end)=='\t')) {
            if ((end&8191)==0) SqlEngine.checkAnalysisCancellation();
            end++;
        }
        return end;
    }

    private static boolean lineEnd(String sql,int end) {
        return end==sql.length() || sql.charAt(end)=='\r' || sql.charAt(end)=='\n';
    }

    private static boolean continuesAfterCr(String sql,int end,Dialect target) {
        return target.has(Dialect.Feature.LF_LINE_COMMENT) && end+1<sql.length() &&
                sql.charAt(end)=='\r' && sql.charAt(end+1)!='\n';
    }

    // Re-lex a retained client-command comment in its destination dialect.
    // The comment slice excludes the newline, so independently check the
    // surrounding script for a lone CR which could swallow the next query.
    static void verifySubmission(String body,String candidate,int end,DialectProfile target,int at) throws SqlProblem {
        if (end<body.length() || end>candidate.length() || !candidate.startsWith(body,end-body.length()) ||
                !lineEnd(candidate,end) || continuesAfterCr(candidate,end,target.dialect))
            throw new SqlProblem("COMMENT_EXECUTION_BOUNDARY_CHANGED",at);
        SqlLexer lexer=new SqlLexer(body,target,SqlLexer.Templates.NONE);
        Token token=lexer.next();
        if (token==null || token.kind!=Token.Kind.COMMENT || token.span.end!=body.length())
            throw new SqlProblem("COMMENT_EXECUTION_BOUNDARY_CHANGED",at);
    }

    static void verifyContainerEnd(String container,ScriptLayout.Unit unit,List<TextEdit> edits,Dialect target) throws SqlProblem {
        int start=unit.span.start;
        if (unit.endsWithCommentCr && continuesAfterCr(container,unit.span.end-1,target))
            throw new SqlProblem("COMMENT_EXECUTION_BOUNDARY_CHANGED",unit.span.end-1-start);
        verifyContainerEnd(container,start,edits,target);
    }

    static void verifyContainerEnd(String container,int start,List<TextEdit> edits,Dialect target) throws SqlProblem {
        for (TextEdit edit:edits) {
            if (!edit.rule.equals(Rule.COMMENT_DELIMITER.id) || !edit.original.equals("*/")) continue;
            int end=paddingEnd(container,start+edit.range.end);
            if (!lineEnd(container,end) || continuesAfterCr(container,end,target))
                throw new SqlProblem("COMMENT_EXECUTION_BOUNDARY_CHANGED",edit.range.start);
        }
    }

    static boolean endsLine(String sql,Token token) {
        return lineEnd(sql,paddingEnd(sql,token.span.end));
    }

    // A protected line needs a distinct comment token and a whitespace token
    // before each continuation. Count only tokens which cannot be coalesced.
    static final class ShieldBudget {
        private int remaining=SqlLexer.TOKEN_LIMIT;
        private final boolean reserveHash;
        ShieldBudget() { this(false); }
        ShieldBudget(boolean reserveHash) { this.reserveHash=reserveHash; }
        String delimiter(String sql,int body,Dialect target) {
            return reserveHash && target.hashComments()?"-- ":lineDelimiter(sql,body,target);
        }
        void start(int at) throws SqlProblem { consume(1,at); }
        void continuation(int at) throws SqlProblem { consume(2,at); }
        private void consume(int count,int at) throws SqlProblem {
            if (count>remaining) throw new SqlProblem("TOKEN_LIMIT",at);
            remaining-=count;
        }
    }

    // Keep all original bytes between the delimiters, including blank lines and CRLF pairs.
    private static void shield(String sql,Token token,Dialect target,List<TextEdit> edits,String delimiter,
                               ShieldBudget budget) throws SqlProblem {
        int start=token.span.start,end=token.span.end-2;
        budget.start(start);
        int count=0;
        String rule=Rule.COMMENT_DELIMITER.id;
        edits.add(new TextEdit(new Span(start,start+2),"/*",delimiter,rule));
        String last="";
        for (int i=start+2;i<end;i++) {
            if ((i&8191)==0) SqlEngine.checkAnalysisCancellation();
            char c=sql.charAt(i);
            if (c!='\n' && c!='\r') continue;
            if (c=='\r' && sql.charAt(i+1)=='\n') i++;
            else if (c=='\r' && target.has(Dialect.Feature.LF_LINE_COMMENT)) continue;
            SqlSyntax.checkpoint(i);
            if (++count>4096) throw new SqlProblem("COMMENT_SHIELD_LINE_LIMIT",i);
            budget.continuation(i);
            String next=budget.delimiter(sql,i+1,target);
            if (i+1==end) last=next;
            else edits.add(new TextEdit(new Span(i+1,i+1),"",next,rule));
        }
        edits.add(new TextEdit(new Span(end,end+2),"*/",last,rule));
    }

    static void plan(SqlSyntax source,DialectProfile destination,List<TextEdit> edits) throws SqlProblem {
        plan(source,destination,edits,false);
    }

    static void plan(SqlSyntax source,DialectProfile destination,List<TextEdit> edits,boolean hashReserved) throws SqlProblem {
        plan(source.sql,source.tokens,destination,edits,source.profile,hashReserved);
    }

    static void plan(String sql,List<Token> tokens,DialectProfile destination,List<TextEdit> edits) throws SqlProblem {
        plan(sql,tokens,destination,edits,null,false);
    }

    private static void plan(String sql,List<Token> tokens,DialectProfile destination,List<TextEdit> edits,DialectProfile origin,boolean hashReserved) throws SqlProblem {
        int mark=edits.size();
        try {
            planDelimiters(sql,tokens,destination,edits,origin,hashReserved);
        } catch (SqlProblem failure) {
            edits.subList(mark,edits.size()).clear();
            throw failure;
        }
    }

    private static void planDelimiters(String sql,List<Token> tokens,DialectProfile destination,List<TextEdit> edits,DialectProfile origin,boolean hashReserved) throws SqlProblem {
        Dialect target=destination.dialect;
        ShieldBudget budget=new ShieldBudget(hashReserved);
        Token previous=null;
        int visited=0;
        for (Token token : tokens) {
            if ((visited++ & 1023)==0) SqlSyntax.checkpoint(token.span.start);
            if (token.kind!=Token.Kind.COMMENT && (origin==null || !token.inactiveComment(sql,origin))) {
                if (!token.trivia() && token.kind!=Token.Kind.HINT && token.kind!=Token.Kind.EXECUTABLE_BOUNDARY)
                    previous=token;
                continue;
            }
            String raw = token.span.in(sql);
            // A comment-only unit can also contain disabled SQL.
            boolean nested=differentBlockEnd(raw,target);
            if (!nested && origin!=null && raw.startsWith("/*+") && !hintPosition(sql,previous,destination)) continue;
            boolean block=raw.startsWith("/*");
            int end=token.span.end;
            if (nested && target.nestedComments() && token.kind==Token.Kind.COMMENT &&
                    !needsLineBoundary(raw,destination) && !endsLine(sql,token)) {
                String extra=extraClosers(raw,token.span.start);
                edits.add(new TextEdit(new Span(end-2,end-2),"",extra,Rule.COMMENT_DELIMITER.id));
                continue;
            }
            if (continuesAfterCr(sql,block?paddingEnd(sql,end):end,target) &&
                    (!block || nested || needsLineBoundary(raw,destination)))
                throw new SqlProblem("COMMENT_EXECUTION_BOUNDARY_CHANGED",end);
            if (!block && !target.has(Dialect.Feature.LF_LINE_COMMENT) && raw.indexOf('\r')>=0) {
                budget.start(token.span.start);
                int lines=0;
                for (int i=token.span.start;i<end;i++) {
                    if ((i&8191)==0) SqlEngine.checkAnalysisCancellation();
                    if (sql.charAt(i)!='\r') continue;
                    if (++lines>4096) throw new SqlProblem("COMMENT_SHIELD_LINE_LIMIT",i);
                    if (i+1<end && sql.charAt(i+1)!='\r') {
                        budget.continuation(i);
                        edits.add(new TextEdit(new Span(i+1,i+1),"",budget.delimiter(sql,i+1,target),Rule.COMMENT_DELIMITER.id));
                    }
                }
            }
            String before;
            String after;
            if (raw.startsWith("/*") && (nested || needsLineBoundary(raw,destination)) &&
                    endsLine(sql,token)) {
                String delimiter=budget.delimiter(raw,2,target);
                shield(sql,token,target,edits,delimiter,budget);
                continue;
            }
            if (raw.startsWith("#") && !target.hashComments()) {
                before = "#";
                after = lineDelimiter(raw,1,target);
            } else if (raw.startsWith("--+") && target.has(Dialect.Feature.LINE_HINT) &&
                    (origin==null || hintPosition(sql,previous,destination))) {
                before = "--";
                after = lineDelimiter(raw,2,target);
            } else if (raw.startsWith("--") && !target.dashComment(raw,2)) {
                before = "--";
                after = budget.delimiter(raw,2,target);
            } else continue;
            Span delimiter = new Span(token.span.start, token.span.start + before.length());
            edits.add(new TextEdit(delimiter, before, after, Rule.COMMENT_DELIMITER.id));
        }
    }

    /** Independently match the two edges of every protected comment against the ordered patch. */
    static final class Attachments {
        private final List<TextEdit> edits;
        private int index;
        private long delta;
        Attachments(List<TextEdit> edits) { this.edits=edits; }

        // All protected tokens use one monotonically advancing coordinate cursor.
        // Insertions at a token's start precede it. Insertions at its end do not.
        int mappedStart(Span original) throws SqlProblem {
            while (index<edits.size() && edits.get(index).range.end<=original.start) advance();
            return mapped(original.start);
        }

        private int mapped(int offset) throws SqlProblem {
            long position=offset+delta;
            if (position<0 || position>Integer.MAX_VALUE)
                throw new SqlProblem("TOKEN_ATTACHMENT_CHANGED",offset);
            return (int)position;
        }

        int mappedEnd(Token a,Token b) throws SqlProblem {
            Span original=a.span,actual=b.span;
            boolean boundary=a.kind==Token.Kind.EXECUTABLE_BOUNDARY;
            if (mappedStart(original)!=actual.start || boundary!=(b.kind==Token.Kind.EXECUTABLE_BOUNDARY))
                throw new SqlProblem("COMMENT_EXECUTION_BOUNDARY_CHANGED",original.start);
            while (index<edits.size() && edits.get(index).range.start<original.end) {
                TextEdit edit=edits.get(index);
                if (boundary || edit.range.start<original.start || edit.range.end>original.end ||
                        !Rule.COMMENT_DELIMITER.id.equals(edit.rule))
                    throw new SqlProblem("COMMENT_EXECUTION_BOUNDARY_CHANGED",original.start);
                advance();
            }
            return mapped(original.end);
        }

        void verify(String source,Token a,String target,Token b,DialectProfile destination) throws SqlProblem {
            Span original=a.span,actual=b.span;
            boolean boundary=a.kind==Token.Kind.EXECUTABLE_BOUNDARY;
            if (mappedEnd(a,b)!=actual.end || !(boundary?original.in(source).equals(actual.in(target)):
                    sameInactiveBody(source,a,target,b,destination)))
                throw new SqlProblem("COMMENT_EXECUTION_BOUNDARY_CHANGED",original.start);
        }

        private void advance() throws SqlProblem {
            TextEdit edit=edits.get(index++);
            if ((index&1023)==0) SqlSyntax.checkpoint(edit.range.start);
            delta+=edit.replacement.length()-edit.original.length();
        }
    }

    // Multi-line shielding is matched separately against a sequence of tokens.
    // Here the token must stay in its original role, including the last byte.
    private static boolean sameInactiveBody(String source,Token a,String target,Token b,DialectProfile destination) {
        int first=a.span.start,second=b.span.start;
        int left=a.span.end-first,right=b.span.end-second;
        // The target lexer has independently proved that exactly one inactive
        // block ends at the mapped edge. Only whole closing pairs may follow
        // the identical source bytes. A surplus pair becomes a separate token.
        if (right>left && destination.dialect.nestedComments() && a.kind==Token.Kind.COMMENT &&
                b.kind==Token.Kind.COMMENT && source.startsWith("/*",first) && source.startsWith("*/",a.span.end-2)) {
            if (!source.regionMatches(first,target,second,left) || ((right-left)&1)!=0) return false;
            for (int i=second+left;i<b.span.end;i+=2) if (!target.startsWith("*/",i)) return false;
            return true;
        }
        if (source.startsWith("/*",first) || target.startsWith("/*",second))
            return left>=4 && left==right && source.startsWith("/*",first) &&
                    source.startsWith("*/",a.span.end-2) && source.regionMatches(first,target,second,left);
        int prefix=linePrefix(source,first,left),replacement=linePrefix(target,second,right);
        if (prefix==0 || replacement==0) return false;
        int size=left-prefix;
        if (right-replacement==size+1 && target.startsWith("-- ",second) &&
                (destination.dialect.hashComments() || destination.dialect.has(Dialect.Feature.LINE_HINT) &&
                        size>0 && source.charAt(first+prefix)=='+')) replacement++;
        return size==right-replacement && source.regionMatches(first+prefix,target,second+replacement,size);
    }

    private static int linePrefix(String sql,int start,int length) {
        if (length>=1 && sql.charAt(start)=='#') return 1;
        return length>=2 && sql.startsWith("--",start)?2:0;
    }

    static boolean unchangedLexicalRoles(SqlSyntax source,DialectProfile target) throws SqlProblem {
        try {
            List<Token> tokens=classifyHints(source.sql,new SqlLexer(source.sql,target,SqlLexer.Templates.NONE).read(),target);
            if (tokens.size()!=source.tokens.size()) return false;
            for (int i=0;i<tokens.size();i++) {
                if ((i&255)==0) SqlSyntax.checkpoint(tokens.get(i).span.start);
                Token before=source.tokens.get(i),after=tokens.get(i);
                if (before.kind!=after.kind || !before.span.equals(after.span) ||
                        !LiteralQuotes.stableEscapes(before,source.sql,source.profile,target)) return false;
                if (before.kind==Token.Kind.EXECUTABLE_COMMENT &&
                        target.comment(after.span.in(source.sql))!=DialectProfile.Execution.INACTIVE) return false;
            }
            return true;
        } catch (SqlProblem incompatible) {
            incompatible.requireRetryable();
            return false;
        }
    }
}
