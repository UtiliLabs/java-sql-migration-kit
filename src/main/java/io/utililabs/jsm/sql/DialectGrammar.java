package io.utililabs.jsm.sql;

import java.util.*;
import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;

/** Server grammar for the SELECT productions accounted for by the CST/AST adapter. */
final class DialectGrammar {
    /** Version evidence for a specific production, independent of its type and session preconditions. */
    enum Production {
        SAVEPOINT_REPLACE(min(Dialect.MYSQL,8),min(Dialect.MARIADB,10,11)),
        SAVEPOINT_SHADOW(min(Dialect.POSTGRESQL,14)),
        WINDOW_RANK(min(Dialect.POSTGRESQL,8,4),min(Dialect.SQLSERVER,9)),
        WINDOW_VALUE(min(Dialect.ORACLE,19),min(Dialect.POSTGRESQL,14),min(Dialect.MYSQL,8),
                min(Dialect.MARIADB,10,2),min(Dialect.SQLSERVER,11),min(Dialect.TIBERO,7)),
        WINDOW_NUMERIC_RANGE(min(Dialect.ORACLE,19),min(Dialect.POSTGRESQL,14),min(Dialect.MYSQL,8),
                min(Dialect.MARIADB,10,2)),
        WINDOW_CAST_RANK(either(WINDOW_RANK,WINDOW_VALUE)),
        LATERAL(min(Dialect.POSTGRESQL,9,3),min(Dialect.MYSQL,8,0,14),min(Dialect.ORACLE,12)),
        MARKED_OUTER_JOIN(any(Dialect.ORACLE)),
        APPLY(any(Dialect.SQLSERVER),min(Dialect.ORACLE,12)),
        FETCH(min(Dialect.ORACLE,12),min(Dialect.SQLSERVER,11),min(Dialect.MARIADB,10,6),
                baseline(Dialect.TIBERO),min(Dialect.POSTGRESQL,8,4)),
        FETCH_TIES(min(Dialect.POSTGRESQL,13),min(Dialect.ORACLE,12),min(Dialect.MARIADB,10,6)),
        MINUS_KEYWORD(any(Dialect.ORACLE),any(Dialect.TIBERO)),
        EXCEPT_KEYWORD(min(Dialect.ORACLE,21),any(Dialect.TIBERO),any(Dialect.POSTGRESQL),any(Dialect.SQLSERVER),
                min(Dialect.MYSQL,8,0,31),min(Dialect.MARIADB,10,3)),
        SELECT_WITHOUT_FROM(min(Dialect.ORACLE,23),any(Dialect.POSTGRESQL),any(Dialect.MYSQL),
                any(Dialect.MARIADB),any(Dialect.SQLSERVER)),
        SYSTEM_DUAL(any(Dialect.ORACLE),baseline(Dialect.TIBERO)),
        UNPADDED_VARBINARY(min(Dialect.SQLSERVER,14),baseline(Dialect.MYSQL),baseline(Dialect.MARIADB)),
        FULL_OUTER_JOIN(any(Dialect.ORACLE),any(Dialect.POSTGRESQL),any(Dialect.SQLSERVER),any(Dialect.TIBERO)),
        NATIVE_TRUTH_TEST(any(Dialect.POSTGRESQL),any(Dialect.MYSQL),any(Dialect.MARIADB)),
        LIMITED_IN_DERIVED_TABLE(any(Dialect.MYSQL),any(Dialect.MARIADB)),
        DERIVED_COLUMN_LIST(any(Dialect.POSTGRESQL),any(Dialect.SQLSERVER),min(Dialect.MYSQL,8),min(Dialect.MARIADB,11,7)),
        TABLE_ALIAS_AS(any(Dialect.POSTGRESQL),any(Dialect.MYSQL),any(Dialect.MARIADB),any(Dialect.SQLSERVER)),
        FOREIGN_SET_DEFAULT(baseline(Dialect.POSTGRESQL),baseline(Dialect.SQLSERVER)),
        DROP_IF_EXISTS(baseline(Dialect.POSTGRESQL),baseline(Dialect.MYSQL),baseline(Dialect.MARIADB),
                min(Dialect.SQLSERVER,13),new Requirement(Dialect.ORACLE,"BASELINE 19c AND >=19.28",
                        p->!p.overlapsBaseline() || p.beforeVersion(192800)?Support.FORBIDDEN:
                                p.baselineFamily() && p.atLeast(19,28,0)?Support.ALLOWED:Support.UNKNOWN)),
        SET_DISTINCT(min(Dialect.MYSQL,8,0,31),min(Dialect.MARIADB,10,3),any(Dialect.POSTGRESQL),
                any(Dialect.SQLSERVER),any(Dialect.ORACLE),any(Dialect.TIBERO)),
        EXPLICIT_UNION_DISTINCT(any(Dialect.POSTGRESQL),any(Dialect.MYSQL),any(Dialect.MARIADB)),
        EXPLICIT_SET_DISTINCT(any(Dialect.POSTGRESQL),min(Dialect.MYSQL,8,0,31),min(Dialect.MARIADB,10,5)),
        SET_ALL(any(Dialect.POSTGRESQL),min(Dialect.MYSQL,8,0,31),min(Dialect.MARIADB,10,5),min(Dialect.ORACLE,21)),
        MYSQL_CTE(min(Dialect.MYSQL,8)),
        QUERY_CTE(min(Dialect.POSTGRESQL,8,4),min(Dialect.MARIADB,10,2,1),min(Dialect.MYSQL,8),
                any(Dialect.ORACLE),any(Dialect.TIBERO),any(Dialect.SQLSERVER)),
        EXPLICIT_RECURSIVE_CTE(min(Dialect.POSTGRESQL,8,4),min(Dialect.MARIADB,10,2,2),min(Dialect.MYSQL,8)),
        AGGREGATE_FILTER(min(Dialect.POSTGRESQL,9,4)),
        PG_EXACT_EXTRACT(min(Dialect.POSTGRESQL,14)),
        CONCAT_FUNCTION(min(Dialect.POSTGRESQL,9,1),any(Dialect.MYSQL),any(Dialect.MARIADB),
                min(Dialect.SQLSERVER,11),any(Dialect.ORACLE),any(Dialect.TIBERO)),
        CONCAT_WS(min(Dialect.POSTGRESQL,9,1),any(Dialect.MYSQL),any(Dialect.MARIADB),min(Dialect.SQLSERVER,14)),
        SEARCH_INSTR(any(Dialect.ORACLE),any(Dialect.TIBERO),any(Dialect.MYSQL),any(Dialect.MARIADB)),
        SEARCH_INSTR_START(any(Dialect.ORACLE)),
        SEARCH_INSTR_OCCURRENCE(any(Dialect.ORACLE)),
        SEARCH_STRPOS(any(Dialect.POSTGRESQL)),
        SEARCH_LOCATE(any(Dialect.MYSQL),any(Dialect.MARIADB)),
        SEARCH_POSITION(any(Dialect.POSTGRESQL),any(Dialect.MYSQL),any(Dialect.MARIADB)),
        SEARCH_CHARINDEX(any(Dialect.SQLSERVER)),
        SPACE_TRIM(any(Dialect.POSTGRESQL),any(Dialect.MYSQL),any(Dialect.MARIADB),
                any(Dialect.ORACLE),any(Dialect.TIBERO),min(Dialect.SQLSERVER,14)),
        DYNAMIC_JSON_PATH(min(Dialect.POSTGRESQL,9,4),min(Dialect.SQLSERVER,14)),
        DISTINCT_PREDICATE(any(Dialect.POSTGRESQL),min(Dialect.SQLSERVER,16)),
        STANDARD_GROUPING(min(Dialect.POSTGRESQL,9,5),any(Dialect.ORACLE),baseline(Dialect.SQLSERVER),any(Dialect.TIBERO)),
        GROUPING_INDICATOR(min(Dialect.POSTGRESQL,9,5),any(Dialect.ORACLE),any(Dialect.SQLSERVER),min(Dialect.MYSQL,8,0,11)),
        ORDERED_SUFFIX_ROLLUP(min(Dialect.MYSQL,8,0,12)),
        EXACT_ROUND_TRUNC(any(Dialect.POSTGRESQL),any(Dialect.ORACLE),any(Dialect.SQLSERVER),
                any(Dialect.MARIADB),any(Dialect.TIBERO),min(Dialect.MYSQL,8,0,21)),
        FUNCTION_DEFAULTS(min(Dialect.POSTGRESQL,16),min(Dialect.ORACLE,19)),
        PROCEDURE_DEFAULTS(min(Dialect.POSTGRESQL,16),min(Dialect.SQLSERVER,16)),
        PROCEDURE_IN_EXPRESSION(min(Dialect.ORACLE,19),any(Dialect.POSTGRESQL),any(Dialect.MYSQL),any(Dialect.MARIADB)),
        STATEMENT_UTC(any(Dialect.POSTGRESQL),any(Dialect.MYSQL),any(Dialect.MARIADB)),
        NUMERIC_EXTREME(any(Dialect.POSTGRESQL),any(Dialect.MYSQL),any(Dialect.MARIADB),
                any(Dialect.ORACLE),min(Dialect.SQLSERVER,16),baseline(Dialect.TIBERO)),
        NUMERIC_NULLIF(any(Dialect.POSTGRESQL),any(Dialect.MYSQL),any(Dialect.MARIADB),
                any(Dialect.ORACLE),any(Dialect.SQLSERVER)),
        STRING_AGGREGATE(min(Dialect.ORACLE,19),min(Dialect.POSTGRESQL,14),min(Dialect.MYSQL,8),
                min(Dialect.MARIADB,10,2),min(Dialect.SQLSERVER,14)),
        CIVIL_TRUNCATION(min(Dialect.POSTGRESQL,9),min(Dialect.SQLSERVER,16)),
        TEMPORAL_DIFFERENCE_BIG(min(Dialect.SQLSERVER,13)),
        TEMPORAL_DIFFERENCE(min(Dialect.SQLSERVER,10),min(Dialect.MYSQL,8),min(Dialect.MARIADB,10,2)),
        JSON_PATH_QUESTION(min(Dialect.POSTGRESQL,12)),
        JSON_PRESENCE(min(Dialect.POSTGRESQL,9,4),min(Dialect.MYSQL,5,7,8),baseline(Dialect.MARIADB),
                min(Dialect.SQLSERVER,16)),
        QUOTED_JSON_MEMBER(any(Dialect.ORACLE),min(Dialect.POSTGRESQL,9,4),min(Dialect.MYSQL,5,7,8),
                baseline(Dialect.MARIADB),baseline(Dialect.SQLSERVER)),
        JSON_SCALAR(any(Dialect.ORACLE),min(Dialect.POSTGRESQL,9,4),min(Dialect.MYSQL,8,0,21),
                baseline(Dialect.MARIADB),baseline(Dialect.SQLSERVER),baseline(Dialect.TIBERO)),
        SEQUENCE(any(Dialect.ORACLE),any(Dialect.POSTGRESQL),min(Dialect.MARIADB,10,3),
                min(Dialect.SQLSERVER,16),baseline(Dialect.TIBERO)),
        MULTI_ROW_VALUES(min(Dialect.POSTGRESQL,8,2),min(Dialect.ORACLE,23),any(Dialect.SQLSERVER),
                any(Dialect.MYSQL),any(Dialect.MARIADB)),
        ON_CONFLICT(min(Dialect.POSTGRESQL,9,5)),
        DUPLICATE_UPDATE(any(Dialect.MYSQL),any(Dialect.MARIADB)),
        RETURNING(min(Dialect.POSTGRESQL,8,2),min(Dialect.MARIADB,10,5)),
        OUTPUT(baseline(Dialect.SQLSERVER)),
        UPDATE_TARGET_ALIAS(min(Dialect.POSTGRESQL,14),min(Dialect.ORACLE,19),min(Dialect.MYSQL,8)),
        DELETE_TARGET_ALIAS(min(Dialect.POSTGRESQL,14),min(Dialect.ORACLE,19),min(Dialect.MYSQL,8,0,16)),
        MERGE(any(Dialect.ORACLE),min(Dialect.POSTGRESQL,15),baseline(Dialect.SQLSERVER),baseline(Dialect.TIBERO)),
        DESC_INDEX(any(Dialect.ORACLE),any(Dialect.POSTGRESQL),any(Dialect.SQLSERVER),
                min(Dialect.MYSQL,8),min(Dialect.MARIADB,10,8,2),baseline(Dialect.TIBERO));

        private final Map<Dialect,Requirement> rules=new EnumMap<>(Dialect.class);
        final Map<String,String> versions;
        Production(Requirement... entries) {
            Map<String,String> labels=new LinkedHashMap<>();
            for (Requirement entry:entries) {
                if (rules.put(entry.db,entry)!=null) throw new IllegalArgumentException("Duplicate dialect");
                labels.put(entry.db.id(),entry.label);
            }
            versions=Collections.unmodifiableMap(labels);
        }
        boolean declaredFor(Dialect dialect) { return rules.containsKey(dialect); }
        boolean accepts(DialectProfile profile) {
            return support(profile)==Support.ALLOWED;
        }
        Support support(DialectProfile profile) {
            Requirement requirement=rules.get(profile.dialect);
            return requirement==null?Support.FORBIDDEN:requirement.support.apply(profile);
        }
        SqlProblem rejection(DialectProfile profile,int at,String code) {
            Support state=support(profile);
            if (state==Support.ALLOWED) return new SqlProblem("GRAMMAR_INTERNAL_FAILURE",at);
            String db=profile.dialect.name();
            String expected=versions.get(profile.dialect.id());
            // Keep the supplied version and session strings out of reports.
            // Only stable enum names and registered production bounds are public.
            return new SqlProblem(code,at,"GRAMMAR_"+name()+"_"+db+"_"+state.name(),
                    "GRAMMAR "+name()+" → "+db+" "+state.name()+
                    (expected==null?"":" → "+expected));
        }
        private static final class Requirement {
            final Dialect db;
            final String label;
            final java.util.function.Function<DialectProfile,Support> support;
            Requirement(Dialect db,String label,java.util.function.Function<DialectProfile,Support> support) {
                this.db=db; this.label=label; this.support=support;
            }
        }
        // An explicit numeric cast can use the native bigint ranking path
        // or a wider window result. Preserve unknown version boundaries.
        private static Requirement[] either(Production first,Production second) {
            List<Requirement> entries=new ArrayList<>();
            for (Dialect db:Dialect.values()) {
                Requirement left=first.rules.get(db),right=second.rules.get(db);
                if (left==null && right==null) continue;
                if (left==null || right==null) entries.add(left==null?right:left);
                else entries.add(new Requirement(db,left.label+" OR "+right.label,profile->{
                    Support a=first.support(profile),b=second.support(profile);
                    if (a==Support.ALLOWED || b==Support.ALLOWED) return Support.ALLOWED;
                    return a==Support.UNKNOWN || b==Support.UNKNOWN?Support.UNKNOWN:Support.FORBIDDEN;
                }));
            }
            return entries.toArray(new Requirement[0]);
        }

        private static Requirement any(Dialect db) {
            return new Requirement(db,"PROFILE",p->Support.ALLOWED);
        }
        private static Requirement baseline(Dialect db) {
            return new Requirement(db,"BASELINE "+db.baseline,p->p.baselineFamily()?Support.ALLOWED:
                    p.overlapsBaseline()?Support.UNKNOWN:Support.FORBIDDEN);
        }
        private static Requirement min(Dialect db,int major) { return min(db,major,0,0); }
        private static Requirement min(Dialect db,int major,int minor) { return min(db,major,minor,0); }
        private static Requirement min(Dialect db,int major,int minor,int patch) {
            return new Requirement(db,">="+major+"."+minor+(patch==0?"":"."+patch),
                    p->p.atLeast(major,minor,patch)?Support.ALLOWED:
                            p.beforeVersion(major*10000+minor*100+patch)?Support.FORBIDDEN:Support.UNKNOWN);
        }
    }

    enum Support { ALLOWED, FORBIDDEN, UNKNOWN }
    static void requireDropGuard(DialectProfile profile,int at) throws SqlProblem {
        if (!Production.DROP_IF_EXISTS.accepts(profile))
            throw Production.DROP_IF_EXISTS.rejection(profile,at,"DDL_DROP_GUARD_VERSION_REQUIRED");
    }

    static int valuesRowLimit(DialectProfile profile) {
        if (!Production.MULTI_ROW_VALUES.accepts(profile)) return 1;
        return profile.dialect==Dialect.SQLSERVER?1000:Integer.MAX_VALUE;
    }

    static boolean insertRowsCandidate(Dialect from,Dialect to) {
        if (!Production.MULTI_ROW_VALUES.rules.containsKey(from)) return false;
        return to==Dialect.ORACLE || to==Dialect.POSTGRESQL || to==Dialect.TIBERO ||
                to==Dialect.SQLSERVER && from!=Dialect.SQLSERVER;
    }

    static int valuesRowLimit(Dialect db) {
        if (db.has(Dialect.Feature.SINGLE_VALUES_ROW)) return 1;
        return db==Dialect.SQLSERVER?1000:Integer.MAX_VALUE;
    }

    static boolean requiresMembershipTable(Dialect db) {
        return Production.LIMITED_IN_DERIVED_TABLE.rules.containsKey(db);
    }

    static boolean nativeTruthTest(Dialect db) {
        return Production.NATIVE_TRUTH_TEST.rules.containsKey(db);
    }

    static Support tableAliasAs(DialectProfile profile) {
        if (Production.TABLE_ALIAS_AS.accepts(profile)) return Support.ALLOWED;
        if (profile.dialect==Dialect.ORACLE && profile.version.equals("unspecified") ||
                profile.dialect.has(Dialect.Feature.DUAL_REQUIRED) && profile.baselineFamily()) return Support.FORBIDDEN;
        return Support.UNKNOWN;
    }

    static void validateSet(DialectProfile profile,QueryContract.SetKind kind,boolean minus,int offset) throws SqlProblem {
        if (kind==QueryContract.SetKind.UNION || kind==QueryContract.SetKind.UNION_ALL) return;
        if (!Production.SET_DISTINCT.accepts(profile))
            throw Production.SET_DISTINCT.rejection(profile,offset,"SET_OPERATOR_VERSION_REQUIRED");
        if (kind.difference() && !differenceKeyword(profile,minus))
            throw new SqlProblem("SET_DIFFERENCE_SYNTAX_REQUIRED",offset);
        if ((kind==QueryContract.SetKind.DIFFERENCE_ALL || kind==QueryContract.SetKind.INTERSECT_ALL) && !setAll(profile))
            throw new SqlProblem("SET_ALL_VERSION_REQUIRED",offset);
    }

    // A leading chain of intersections followed by UNION/EXCEPT has the
    // same left fold for equal precedence and for tighter INTERSECT. A later
    // intersection needs an explicit subtree, never a silent reassociation.
    static boolean leftFoldTransition(Dialect db,QueryContract.SetKind prior,QueryContract.SetKind next) {
        if (prior.intersection()==next.intersection()) return true;
        switch (db) {
            case POSTGRESQL: case SQLSERVER: case MYSQL: case MARIADB: case ORACLE:
                return prior.intersection();
            default: return false;
        }
    }

    static boolean explicitDistinct(DialectProfile profile,QueryContract.SetKind kind) {
        return (kind==QueryContract.SetKind.UNION?Production.EXPLICIT_UNION_DISTINCT:
                Production.EXPLICIT_SET_DISTINCT).accepts(profile);
    }

    static boolean setAll(DialectProfile profile) {
        return Production.SET_ALL.accepts(profile);
    }
    static boolean differenceKeyword(DialectProfile profile,boolean minus) {
        return (minus?Production.MINUS_KEYWORD:Production.EXCEPT_KEYWORD).accepts(profile);
    }
    static boolean usesMinus(Dialect dialect) { return Production.MINUS_KEYWORD.rules.containsKey(dialect); }

    static boolean requiresSingletonSource(DialectProfile profile) {
        return !Production.SELECT_WITHOUT_FROM.accepts(profile);
    }

    // A native singleton outside a certified profile is not a symbolic
    // business table. Resolve using the dialect's actual identifier folding.
    static boolean nativeDualName(Dialect dialect,List<String> name) {
        return Production.SYSTEM_DUAL.rules.containsKey(dialect) && name.size()==2 &&
                "SYS".equals(name.get(0)) && "DUAL".equals(name.get(1));
    }

    static boolean systemDual(DialectProfile profile) {
        return Production.SYSTEM_DUAL.accepts(profile);
    }

    static TextEdit singletonEdit(SqlSyntax source,Span range,DialectProfile target) throws SqlProblem {
        if (range==null) return null;
        if (range.start==range.end) {
            if (!requiresSingletonSource(target)) return null;
            if (!systemDual(target)) throw new SqlProblem("SINGLE_ROW_RELATION_PROFILE_REQUIRED",range.start);
            return new TextEdit(range,""," FROM SYS.DUAL",Rule.SINGLETON_SOURCE.id);
        }
        if (systemDual(target)) return null;
        if (requiresSingletonSource(target)) throw new SqlProblem("SINGLE_ROW_RELATION_PROFILE_REQUIRED",range.start);
        String original=range.in(source.sql);
        if (!original.matches("[A-Za-z. \\t]+")) throw new SqlProblem("SINGLE_ROW_RELATION_TRIVIA_REQUIRED",range.start);
        return new TextEdit(range,original,"",Rule.SINGLETON_SOURCE.id);
    }

    static Map<SqlPlan.Feature,Integer> operations(QueryContract contract) {
        Map<SqlPlan.Feature,Integer> offsets=new LinkedHashMap<>();
        for (QueryContract.Relation relation:contract.relations)
            if (relation.aliasColumnCount>0) {
                offsets.put(SqlPlan.Feature.DERIVED_COLUMN_LIST,relation.sourceStart);
                break;
            }
        for (QueryContract.Relation relation:contract.relations)
            if (relation.kind==QueryContract.JoinKind.FULL) {
                offsets.put(SqlPlan.Feature.FULL_OUTER_JOIN,relation.sourceStart);
                break;
            }
        if (!contract.truncations.isEmpty())
            offsets.put(SqlPlan.Feature.TEMPORAL_TRUNCATION,contract.truncations.get(0).function.start);
        if (!contract.stringAggregates.isEmpty())
            offsets.put(SqlPlan.Feature.STRING_AGGREGATE,contract.stringAggregates.get(0).function.start);
        if (!contract.differences.isEmpty())
            offsets.put(SqlPlan.Feature.TEMPORAL_DIFFERENCE,contract.differences.get(0).function.start);
        if (!contract.extremes.isEmpty())
            offsets.put(SqlPlan.Feature.NUMERIC_EXTREME,contract.extremes.get(0).position);
        if (!contract.nullGuards.isEmpty())
            offsets.put(SqlPlan.Feature.NUMERIC_NULLIF,contract.nullGuards.get(0).position);
        for (Map.Entry<Span,WindowValue> entry:contract.windows.entrySet())
            offsets.putIfAbsent(entry.getValue().operationFeature(),entry.getKey().start);
        for (JsonPresence predicate:contract.jsonPredicates)
            offsets.putIfAbsent(SqlPlan.Feature.JSON_PRESENCE,predicate.prefix.start);
        for (JsonScalar scalar:contract.jsonScalars) {
            offsets.putIfAbsent(SqlPlan.Feature.JSON_SCALAR,scalar.pathSpan.start);
            if (scalar.dynamicPath()) offsets.putIfAbsent(SqlPlan.Feature.DYNAMIC_JSON_PATH,scalar.pathSpan.start);
            for (JsonPath path:scalar.contracts)
                if (path.nativePath.indexOf('"')>=0) {
                    offsets.putIfAbsent(SqlPlan.Feature.QUOTED_JSON_MEMBER,scalar.pathSpan.start);
                    break;
                }
        }
        for (TextJoin join:contract.textJoins) {
            if (join.result.op==TextValue.Op.CONCAT_WS)
                offsets.putIfAbsent(SqlPlan.Feature.CONCAT_WS,join.start);
            else if (join.name!=null && join.result.op==TextValue.Op.CONCATENATE)
                offsets.putIfAbsent(SqlPlan.Feature.CONCAT_FUNCTION,join.start);
        }
        for (ClockValue clock:contract.clocks)
            if (clock.statementTime()) {
                offsets.put(SqlPlan.Feature.CLOCK_STATEMENT,clock.range.start);
                break;
            }
        return offsets.isEmpty()?Collections.emptyMap():Collections.unmodifiableMap(offsets);
    }

    static void collectNativeForms(QueryContract graph,SqlSyntax syntax,java.util.Set<SqlPlan.Feature> found) {
        if (!graph.legacyJoins.isEmpty()) found.add(SqlPlan.Feature.MARKED_OUTER_JOIN);
        for (NumericChoices<TextSearch> choices:graph.searches.values())
            found.add(choices.values.get(0).nativeForm());
        for (TemporalDifference difference:graph.differences)
            if (difference.wide) {
                found.add(SqlPlan.Feature.TEMPORAL_DIFFERENCE_BIG);
                break;
            }
        for (QueryContract.Node node:graph.nodes) {
            for (QueryContract.SetKind kind:node.operators) {
                if (kind!=QueryContract.SetKind.UNION && kind!=QueryContract.SetKind.UNION_ALL)
                    found.add(SqlPlan.Feature.SET_DISTINCT);
            }
        }
        // Proven redundant ALL is normalized in the semantic operators, but
        // the source production still needs its own version evidence.
        if (!graph.setAllModifiers.isEmpty()) found.add(SqlPlan.Feature.SET_ALL);
        for (QueryContract.SetKind kind:graph.distinctModifiers.values())
            found.add(kind==QueryContract.SetKind.UNION?SqlPlan.Feature.EXPLICIT_UNION_DISTINCT:
                    SqlPlan.Feature.EXPLICIT_SET_DISTINCT);
        for (io.utililabs.jsm.source.Span keyword:graph.setKeywords.keySet())
            found.add(Token.sameWord("MINUS",keyword.in(syntax.sql))?SqlPlan.Feature.MINUS_KEYWORD:
                    SqlPlan.Feature.EXCEPT_KEYWORD);
        for (RowLimit page:graph.limits.values()) page.collectNativeForms(syntax.dialect,found);
        for (QueryContract.Relation relation:graph.relations)
            if (relation.aliasAs!=null) {
                found.add(SqlPlan.Feature.TABLE_ALIAS_AS);
                break;
            }
        for (LateralJoin join:graph.lateralJoins)
            found.add(join.apply?SqlPlan.Feature.APPLY:SqlPlan.Feature.LATERAL);
        for (NullComparison comparison:graph.nullComparisons)
            if (comparison.style==NullComparison.Style.DISTINCT) {
                found.add(SqlPlan.Feature.DISTINCT_PREDICATE);
                break;
            }
        Mutation mutation=graph.mutation;
        if (mutation==null) return;
        if (mutation.result!=null)
            found.add(mutation.result.output?SqlPlan.Feature.OUTPUT:SqlPlan.Feature.RETURNING);
        if (mutation.upsert!=null && syntax.ast instanceof net.sf.jsqlparser.statement.insert.Insert)
            found.add(Upsert.hasDuplicateUpdate((net.sf.jsqlparser.statement.insert.Insert)syntax.ast)?
                    SqlPlan.Feature.DUPLICATE_UPDATE:SqlPlan.Feature.ON_CONFLICT);
    }

    static void requireOperations(DialectProfile profile,QueryContract contract) throws SqlProblem {
        for (Map.Entry<SqlPlan.Feature,Integer> operation:contract.operations().entrySet())
            operation.getKey().require(profile,operation.getValue());
    }

    static void validate(SqlSyntax syntax,QueryContract contract) throws SqlProblem {
        if (contract==null) return;
        requireOperations(syntax.profile,contract);
        // Native search syntax can change during emission. Check only the
        // concrete spelling on this parse, not the source spelling on both DBs.
        for (NumericChoices<TextSearch> choices:contract.searches.values()) {
            TextSearch search=choices.values.get(0);
            search.nativeForm().require(syntax.profile,search.name.start);
        }
        // Native spellings are checked on each parsed side, never transferred
        // as a prerequisite for the equivalent operation on another dialect.
        for (TemporalDifference difference:contract.differences)
            if (difference.wide)
                SqlPlan.Feature.TEMPORAL_DIFFERENCE_BIG.require(syntax.profile,difference.function.start);
        Mutation mutation=contract.mutation;
        if (mutation!=null && mutation.kind==Mutation.Kind.MERGE) validateMerge(syntax);
        if (mutation!=null && mutation.insertRows!=null) {
            int rows=mutation.values.size();
            if (rows>valuesRowLimit(syntax.profile))
                throw new SqlProblem("DML_VALUES_PROFILE_REQUIRED",0);
        }
        if (requiresSingletonSource(syntax.profile))
            for (QueryContract.Node node:contract.nodes)
                if (node.singletonFrom!=null && node.singletonFrom.start==node.singletonFrom.end)
                    throw new SqlProblem("SINGLE_ROW_RELATION_REQUIRED",0);
        for (QueryContract.Relation binding:contract.relations) {
            if (binding.aliasAs!=null) {
                Support allowed=tableAliasAs(syntax.profile);
                if (allowed!=Support.ALLOWED) throw new SqlProblem(allowed==Support.UNKNOWN?
                        "TABLE_ALIAS_PROFILE_REQUIRED":"TABLE_ALIAS_AS_FORBIDDEN",binding.aliasAs.start);
            }
        }
        boolean dot=false;
        for (Token token:syntax.active) {
            if (dot && contract.names.containsKey(token.span))
                contract.namePositions.put(token.span,IdentifierRules.Position.AFTER_DOT);
            dot=token.span.end-token.span.start==1 && syntax.sql.charAt(token.span.start)=='.';
        }
        for (Span span:contract.names.keySet()) {
            String raw=span.in(syntax.sql);
            IdentifierRules.validate(raw,syntax.profile,contract.namePosition(span),span.start);
        }
    }

    static boolean requiresMergeTerminator(Dialect source,Dialect target) {
        return target==Dialect.SQLSERVER && source!=target && Production.MERGE.rules.containsKey(source);
    }

    private static void validateMerge(SqlSyntax syntax) throws SqlProblem {
        if (!Production.MERGE.rules.containsKey(syntax.dialect))
            throw new SqlProblem("DML_UPSERT_TARGET_FORM_REQUIRED",0);
        if (!Production.MERGE.accepts(syntax.profile)) throw Production.MERGE.rejection(syntax.profile,0,"DML_MERGE_VERSION_REQUIRED");
        if (syntax.dialect==Dialect.SQLSERVER && !syntax.endsWithSemicolon())
            throw new SqlProblem("DML_MERGE_TERMINATOR_REQUIRED",syntax.sql.length());
    }
    private DialectGrammar() {}
}
