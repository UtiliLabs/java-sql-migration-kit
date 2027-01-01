package io.utililabs.jsm.extract;

import io.utililabs.jsm.sql.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Read-only candidate discovery in text whose container contract is unknown. No offsets here authorize edits. */
public final class EmbeddedQueries {
    private static final int MAX_CANDIDATES=8192;
    private static final String LIMIT="EMBEDDED_CANDIDATE_LIMIT";

    /** One allowance per host document, including all decoded values. */
    static final class Budget {
        private int count;
        private boolean exhausted;
        boolean exhausted() { return exhausted; }

        boolean add(List<UnitPlan> output,UnitPlan candidate,String id,int offset,String review) {
            if (exhausted) return false;
            exhausted=count>=MAX_CANDIDATES || LIMIT.equals(candidate.diagnostic);
            String reason=exhausted?LIMIT:candidate.diagnostic.startsWith("EXECUTABLE_COMMENT_")?
                    candidate.diagnostic:review;
            output.add(new UnitPlan(id,offset,reason,Collections.emptyList(),"","",-1));
            count++;
            return !exhausted;
        }
    }

    private static final Pattern HEAD=Pattern.compile("(?i)(?<![\\p{L}\\p{N}_])(?:SELECT|WITH|VALUES|INSERT|UPDATE|DELETE|MERGE|REPLACE|CREATE|ALTER|DROP|TRUNCATE|COMMENT|GRANT|REVOKE|CALL|EXEC(?:UTE)?|WHERE|HAVING|(ORDER|GROUP)(?:\\s++BY)?|JOIN)\\b");
    private static final Pattern ROUTINE=Pattern.compile("(?i)(?:[\\p{L}_$#][\\p{L}\\p{N}_$#]*+|\"[^\"]++\"|\\[[^\\]]++\\])(?:\\h*+\\.\\h*+(?:[\\p{L}_$#][\\p{L}\\p{N}_$#]*+|\"[^\"]++\"|\\[[^\\]]++\\]))*+\\h*+(?:\\(|[?@:0-9']|$)");
    private static final Pattern OBJECT=Pattern.compile("(?i)(?:(?:OR\\s+REPLACE|TEMPORARY|UNIQUE|MATERIALIZED)\\s+)*(?:TABLE|VIEW|PROCEDURE|FUNCTION|INDEX|SEQUENCE|TRIGGER|SCHEMA|DATABASE|PACKAGE|SYNONYM|TYPE)\\s+\\S");
    private static final Pattern HOST=Pattern.compile("\\A\\s*+(?:(\\{\\s*+\"|\\[\\s*+[\"\\[{])|(?:---\\h*+(?:\\r|\\n)|%YAML\\h))");
    // Require a structured value or nested mapping, not an arbitrary prose label.
    private static final Pattern YAML_ENTRY=Pattern.compile(
            "\\h*+(?:-\\h++)?(?:[\\p{L}_][\\p{L}\\p{M}\\p{N}_.-]*+|\"[^\"\\r\\n]++\"|'[^'\\r\\n]++')"+
            "\\h*+:(?:\\h++|(?=\\r|\\n))(?=[\"'\\[{]|[|>][+\\-1-9]{0,2}(?:\\h|\\r|\\n|$)|(?:#[^\\r\\n]*+)?\\R\\h++\\S)");
    private static final Pattern TAIL=Pattern.compile("(?is)\\s*(?:DISTINCT\\s+|ALL\\s+)?(?:[?*:@$#(0-9'\"\\[]|[\\p{L}_][\\p{L}\\p{M}\\p{N}_.$]*\\s*(?:\\(|,|\\bAS\\b|\\bFROM\\b|=))");
    private static final Pattern CLAUSE=Pattern.compile("(?is)\\b(?:FROM|INTO|VALUES|SET|JOIN|AS|TABLE|VIEW|PROCEDURE|INDEX)\\b");
    private static final String JAVA_NAME="\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*+";
    private static final Pattern JAVA_HEADER=Pattern.compile(
            "(package|import|class|interface|enum|record|public|private|protected|abstract|final|static|sealed|non-sealed|strictfp)(?!\\p{javaJavaIdentifierPart})");
    private static final Pattern JAVA_IDENTIFIER=Pattern.compile(JAVA_NAME);
    private static final Pattern JAVA_ANNOTATION=Pattern.compile(JAVA_NAME+"(?:\\s*+\\.\\s*+"+JAVA_NAME+")*+");
    private static final Pattern NEXT_CLAUSE=Pattern.compile("(?i)(?:FROM|INTO|VALUES|SET|JOIN|AS|ON|USING|WHERE|RETURNING)\\b|,");
    private static final Pattern FILTER=Pattern.compile("(?is)\\s*[\\p{L}\\p{M}\\p{N}_.\"\\x60\\[\\]]+\\s*(?:[<>=!]|\\b(?:IS|LIKE|IN|BETWEEN)\\b)");
    private static final Pattern JOIN_CONDITION=Pattern.compile("(?i)\\b(?:ON|USING)\\b");
    private EmbeddedQueries() {}

    public static boolean javaSource(String text) {
        if (text==null || text.isEmpty()) return false;
        CharSequence input=searchable(text);
        Matcher header=JAVA_HEADER.matcher(input),annotation=null;
        int end=input.length(),at=0;
        // A SQL client include may also start with @. Consume only Java
        // header productions, without looking inside annotation literals.
        while ((at=javaTrivia(input,at))<end) {
            if (input.charAt(at)=='@') {
                int name=javaTrivia(input,at+1);
                if (annotation==null) annotation=JAVA_ANNOTATION.matcher(input);
                if (!annotation.region(name,end).lookingAt()) return false;
                at=javaTrivia(input,annotation.end());
                if (annotation.end()-name==9 && text.startsWith("interface",name))
                    return at<end && Character.isJavaIdentifierStart(text.codePointAt(at));
                if (at<end && input.charAt(at)=='(') at=annotationEnd(input,at);
                continue;
            }
            if (!header.region(at,end).lookingAt()) return false;
            at=javaTrivia(input,header.end());
            switch (header.group()) {
                case "package": case "class": case "interface": case "enum": case "record":
                    return at<end && Character.isJavaIdentifierStart(text.codePointAt(at));
                case "import":
                    if (text.startsWith("static",at) && at+6<end &&
                            !Character.isJavaIdentifierPart(text.codePointAt(at+6))) at=javaTrivia(input,at+6);
                    Matcher first=JAVA_IDENTIFIER.matcher(input).region(at,end);
                    if (!first.lookingAt()) return false;
                    at=javaTrivia(input,first.end());
                    return at<end && input.charAt(at)=='.';
                default: break;
            }
        }
        return false;
    }

    private static int javaTrivia(CharSequence text,int at) {
        int end=text.length();
        while (at<end) {
            char c=text.charAt(at);
            if (Character.isWhitespace(c)) { at++; continue; }
            if (c!='/' || at+1>=end) break;
            char next=text.charAt(at+1);
            if (next=='/') {
                at+=2;
                while (at<end && text.charAt(at)!='\n' && text.charAt(at)!='\r') at++;
            } else if (next=='*') {
                at+=2;
                while (at+1<end && (text.charAt(at)!='*' || text.charAt(at+1)!='/')) at++;
                if (at+1>=end) return end;
                at+=2;
            } else break;
        }
        return at;
    }

    private static int annotationEnd(CharSequence text,int at) {
        int depth=1,end=text.length();
        at++;
        while ((at=javaTrivia(text,at))<end) {
            char c=text.charAt(at++);
            if (c=='(') depth++;
            else if (c==')' && --depth==0) return at;
            else if (c==';') return end;
            else if (c=='\'' || c=='"') {
                boolean block=c=='"' && at+1<end && text.charAt(at)=='"' && text.charAt(at+1)=='"';
                if (block) at+=2;
                while (at<end) {
                    char part=text.charAt(at++);
                    if (part=='\\') { if (at<end) at++; }
                    else if (part==c) {
                        if (!block) break;
                        if (at+1<end && text.charAt(at)=='"' && text.charAt(at+1)=='"') { at+=2; break; }
                    }
                }
            }
        }
        return end;
    }

    private static CharSequence searchable(String text) {
        SqlEngine.checkAnalysisCancellation();
        if (text.length()<4096) return text;
        // Pattern.find() may scan an entire file without returning a match.
        return new CharSequence() {
            private int remaining=4096;
            @Override public int length() { return text.length(); }
            @Override public char charAt(int index) {
                if (--remaining==0) {
                    SqlEngine.checkAnalysisCancellation();
                    remaining=4096;
                }
                return text.charAt(index);
            }
            @Override public CharSequence subSequence(int start,int end) { return text.subSequence(start,end); }
            @Override public String toString() { return text; }
        };
    }

    public static String structuredKind(String text) {
        if (text==null || text.isEmpty()) return "";
        Matcher header=HOST.matcher(searchable(text));
        if (header.find()) return header.start(1)<0?"yaml":"json";
        int start=0;
        while (start<text.length()) {
            if ((start&4095)==0) SqlEngine.checkAnalysisCancellation();
            char c=text.charAt(start);
            if (Character.isWhitespace(c)) { start++; continue; }
            if (c!='#') break;
            while (start<text.length() && text.charAt(start)!='\n' && text.charAt(start)!='\r') {
                if ((start&4095)==0) SqlEngine.checkAnalysisCancellation();
                start++;
            }
        }
        return YAML_ENTRY.matcher(searchable(text)).region(start,text.length()).lookingAt()?"yaml":"";
    }

    // JPQL/HQL calls cross into a database function or native SQL. This
    // discovery pass has no edit authority and never applies a server's
    // executable-comment, identifier-folding or placeholder rules.
    static UnitPlan ormDependency(String text,String id,java.util.function.IntUnaryOperator location) {
        CharSequence input=searchable(text);
        int pending=-1;
        boolean qualified=false;
        for (int i=0;i<text.length();) {
            int start=i;
            char c=input.charAt(i++);
            if (Character.isWhitespace(c)) continue;
            if (c=='/' && i<text.length() && input.charAt(i)=='*') {
                int end=i+1;
                while (end+1<input.length() && (input.charAt(end)!='*' || input.charAt(end+1)!='/')) end++;
                if (end+1>=input.length()) return UnitPlan.declaration(id,location.applyAsInt(start),"UNCLOSED_COMMENT");
                i=end+2;
                continue;
            }
            if (c=='(' && pending>=0)
                return UnitPlan.declaration(id,location.applyAsInt(pending),"ORM_FUNCTION_CONTRACT_REQUIRED");
            pending=-1;
            if (c=='\'' || c=='"' || c=='\u0060') {
                boolean closed=false;
                while (i<text.length()) {
                    char ch=input.charAt(i++);
                    if (ch=='\\' && c!='\'' && i<text.length()) { i++; continue; }
                    if (ch!=c) continue;
                    if (i<text.length() && input.charAt(i)==c) { i++; continue; }
                    closed=true;
                    break;
                }
                if (!closed) return UnitPlan.declaration(id,location.applyAsInt(start),"UNCLOSED_QUOTE");
            } else if (Character.isJavaIdentifierPart(c)) {
                while (i<text.length() && Character.isJavaIdentifierPart(input.charAt(i))) {
                    i++;
                }
                if (!qualified && (i-start==8 && text.regionMatches(true,start,"function",0,8) ||
                        i-start==3 && text.regionMatches(true,start,"sql",0,3) ||
                        i-start==6 && text.regionMatches(true,start,"column",0,6))) pending=start;
            }
            qualified=c=='.' || c==':';
        }
        return null;
    }

    // A decoded Java/XML/configuration value has already lost its host delimiters.
    // Mask protected SQL interiors only in the discovery view, retaining UTF-16 positions.
    static List<UnitPlan> candidates(String text,DialectProfile profile,boolean decoded) {
        if (text==null || text.isEmpty()) return Collections.emptyList();
        if (profile==null) return candidates(text);
        if (!HEAD.matcher(searchable(text)).find()) return Collections.emptyList();
        try {
            List<UnitPlan> issues=new ArrayList<>();
            String view=SqlLexer.discoveryView(text,profile,decoded,true,problem->{
                if (issues.size()<=MAX_CANDIDATES)
                    issues.add(new UnitPlan("candidate@"+problem.offset,problem.offset,problem.getMessage(),
                            Collections.emptyList(),"","",-1));
            });
            List<UnitPlan> found=candidates(view);
            if (issues.isEmpty()) return found;
            issues.addAll(found);
            issues.sort(Comparator.comparingInt(item->item.offset));
            if (issues.size()>MAX_CANDIDATES) {
                int offset=issues.get(MAX_CANDIDATES).offset;
                issues.subList(MAX_CANDIDATES,issues.size()).clear();
                issues.add(new UnitPlan("candidate-limit",offset,LIMIT,Collections.emptyList()));
            }
            return issues;
        } catch (SqlProblem malformed) {
            if ("CANCELLED".equals(malformed.getMessage())) throw new java.util.concurrent.CancellationException();
            if ("SQL_SIZE_LIMIT".equals(malformed.getMessage()))
                return Collections.singletonList(new UnitPlan("candidate-limit",malformed.offset,
                        malformed.getMessage(),Collections.emptyList()));
            if ("TOKEN_LIMIT".equals(malformed.getMessage()))
                return Collections.singletonList(new UnitPlan("candidate-limit",malformed.offset,
                        LIMIT,Collections.emptyList()));
            return Collections.singletonList(new UnitPlan("candidate@"+malformed.offset,malformed.offset,
                    "EMBEDDED_SQL_CONTEXT_REQUIRED",Collections.emptyList()));
        }
    }

    public static List<UnitPlan> candidates(String text) {
        if (text==null || text.isEmpty()) return Collections.emptyList();
        List<UnitPlan> found=new ArrayList<>();
        Matcher head=HEAD.matcher(searchable(text)), tail=TAIL.matcher(text), clause=CLAUSE.matcher(text);
        while (head.find()) {
            SqlEngine.checkAnalysisCancellation();
            int start=head.start(), end=head.end();
            if (start>0 && text.charAt(start-1)=='.') continue;
            // The cheap pre-scan runs before dialect comments are masked.
            // Only the coordinate-preserving view may establish ORDER/GROUP BY.
            if (head.start(1)>=0 && head.end(1)==end) continue;
            int first=end;
            while (first<text.length() && Character.isWhitespace(text.charAt(first))) {
                if ((++first&4095)==0) SqlEngine.checkAnalysisCancellation();
            }
            if (first==text.length() || text.charAt(first)==';') continue;
            int limit=first;
            while (limit<text.length() && limit-first<256 && text.charAt(limit)!=';' && text.charAt(limit)!='\n'
                    && text.charAt(limit)!='\r') limit++;
            // ORDER/GROUP and BY can be separated by the entire remaining
            // file. Never allocate or uppercase that whitespace.
            String keyword=head.group(head.start(1)<0?0:1).toUpperCase(Locale.ROOT);
            boolean shape;
            if (keyword.equals("WHERE") || keyword.equals("HAVING"))
                shape=FILTER.matcher(text).region(first,limit).lookingAt();
            else if (keyword.equals("ORDER") || keyword.equals("GROUP")) shape=first>end;
            else if (keyword.equals("VALUES")) {
                // A standalone row constructor can be a query inside a host value.
                // Avoid treating a method named values() as a SQL fragment.
                int row=first+1;
                while (row<limit && Character.isWhitespace(text.charAt(row))) row++;
                shape=text.charAt(first)=='(' && row<limit && text.charAt(row)!=')' &&
                        (first>end || start==0 || !Character.isJavaIdentifierPart(text.charAt(start-1)));
            }
            else if (keyword.equals("JOIN")) shape=JOIN_CONDITION.matcher(text).region(first,limit).find();
            else if (keyword.equals("CALL") || keyword.equals("EXEC") || keyword.equals("EXECUTE"))
                shape=first>end && ROUTINE.matcher(text).region(first,limit).lookingAt();
            else if (keyword.equals("CREATE") || keyword.equals("ALTER") || keyword.equals("DROP") || keyword.equals("TRUNCATE"))
                shape=OBJECT.matcher(text).region(first,limit).lookingAt() || clause.region(first,limit).find();
            else if (keyword.equals("COMMENT") || keyword.equals("GRANT") || keyword.equals("REVOKE"))
                shape=JOIN_CONDITION.matcher(text).region(first,limit).find();
            else shape=keyword.equals("SELECT") && tail.region(first,limit).lookingAt() ||
                    clause.region(first,limit).find();
            if (!shape && limit<text.length() && (text.charAt(limit)=='\r' || text.charAt(limit)=='\n') &&
                    (keyword.equals("SELECT") || keyword.equals("WITH") || keyword.equals("INSERT") ||
                    keyword.equals("UPDATE") || keyword.equals("DELETE") || keyword.equals("MERGE") || keyword.equals("JOIN"))) {
                int next=limit;
                while (next<text.length() && Character.isWhitespace(text.charAt(next))) {
                    if ((next&4095)==0) SqlEngine.checkAnalysisCancellation();
                    next++;
                }
                shape=NEXT_CLAUSE.matcher(text).region(next,text.length()).lookingAt();
            }
            if (shape) {
                if (found.size()>=MAX_CANDIDATES) {
                    found.add(new UnitPlan("candidate-limit",start,LIMIT,Collections.emptyList()));
                    break;
                }
                found.add(new UnitPlan("candidate@"+start,start,"EMBEDDED_SQL_CONTEXT_REQUIRED",Collections.emptyList()));
                // Consecutive clauses of the same physical statement share one review location.
                // A following semicolon or another quoted value begins a separate possible statement.
                int boundary=first;
                while (boundary<limit && text.charAt(boundary)!='"' && text.charAt(boundary)!='\'') boundary++;
                head.region(boundary,text.length());
            }
        }
        return found;
    }
}
