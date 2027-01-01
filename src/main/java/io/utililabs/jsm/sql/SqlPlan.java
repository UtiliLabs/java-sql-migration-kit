package io.utililabs.jsm.sql;

import io.utililabs.jsm.internal.InputSnapshot;
import java.util.*;
import io.utililabs.jsm.source.TextEdit;

public final class SqlPlan {
    public enum Status { UNCHANGED, READY_STATIC, REVIEW_REQUIRED, FAILED }
    /** Direct grammar support, independent of rewrite eligibility and execution. */
    public static final class NativeCheck {
        public final String source,target,sourceContext,targetContext,production,sourceCondition,targetCondition,sourceSupport,targetSupport;
        public final Feature feature;
        /** Related catalog entries and direct grammar fixtures, independent of planned edits. */
        public final List<String> relatedRuleIds,grammarTestIds;
        private NativeCheck(Feature feature,DialectProfile from,DialectProfile to) {
            this.feature=feature;
            DialectGrammar.Production rule=feature.production;
            production=rule.name();
            relatedRuleIds=Rule.grammarRules(rule);
            grammarTestIds=Rule.grammarTests(rule);
            source=from.dialect.id()+"@"+from.version;
            target=to.dialect.id()+"@"+to.version;
            sourceContext=from.contextId();
            targetContext=to.contextId();
            sourceCondition=rule.versions.getOrDefault(from.dialect.id(),"");
            targetCondition=rule.versions.getOrDefault(to.dialect.id(),"");
            sourceSupport=rule.support(from).name();
            targetSupport=rule.support(to).name();
        }
    }

    /** Redacted semantic inventory, independent of whether a patch was necessary. */
    public enum Feature {
        BACKTICK_IDENTIFIER, BRACKET_IDENTIFIER, HASH_COMMENT, MARIA_COMMENT, VERSION_COMMENT, DOLLAR_STRING, Q_STRING,
        COMMENT, ACTIVE_COMMENT, INACTIVE_CONDITIONAL_COMMENT, UNRESOLVED_CONDITIONAL_COMMENT, HINT, JDBC_OPERATOR, CUSTOM_BIND, CLIENT_COMMAND, BATCH, TRANSACTION, SESSION_CHANGE, DYNAMIC_SQL, LOCK,
        REMOTE_RELATION, TEMPORARY_RELATION, SYNONYM, PARTITION_SELECTION, RELATION_HISTORY, QUERY_OUTPUT_STORAGE, RELATION_SAMPLING, PROCEDURE_CALL,
        QUERY, DML, DDL,
        DDL_DROP_GUARD(DialectGrammar.Production.DROP_IF_EXISTS), BIND, JOIN, FILTER, COLUMN_EXPRESSION_PREDICATE, GROUP, AGGREGATE, WINDOW, SET, ORDER, PAGE,
        DISTINCT, NESTED_QUERY_BLOCKS, MEMBERSHIP_PAGE_WRAPPER, RECURSION, CAST,
        TEMPORAL_TRUNCATION(DialectGrammar.Production.CIVIL_TRUNCATION,"TEMPORAL_TRUNCATION_PROFILE_REQUIRED"), TEMPORAL_SHIFT,
        TEMPORAL_DIFFERENCE(DialectGrammar.Production.TEMPORAL_DIFFERENCE,"TEMPORAL_DIFFERENCE_PROFILE_REQUIRED"), TEMPORAL_FIELD, TEMPORAL_FORMAT, NUMERIC_FORMAT, TEXT,
        COLLATION, JSON, BINARY,
        SEQUENCE(DialectGrammar.Production.SEQUENCE,"SEQUENCE_VERSION_EVIDENCE_REQUIRED"), SEQUENCE_NEXT, SEQUENCE_CURRENT, CLOCK,
        CLOCK_STATEMENT(DialectGrammar.Production.STATEMENT_UTC,"CLOCK_EVALUATION_MISMATCH"), CLOCK_TRANSACTION,
        CLOCK_CALL, CLOCK_SQLSERVER_NATIVE, SESSION_CLOCK, RANDOM_STATE, SESSION_FUNCTION, XML_FUNCTION, ROUTINE, NULL_COMPARISON,
        WINDOW_RANK(DialectGrammar.Production.WINDOW_RANK,"WINDOW_SERVER_PROFILE_REQUIRED"),
        WINDOW_CAST_RANK(DialectGrammar.Production.WINDOW_CAST_RANK,"WINDOW_SERVER_PROFILE_REQUIRED"),
        WINDOW_VALUE(DialectGrammar.Production.WINDOW_VALUE,"WINDOW_SERVER_PROFILE_REQUIRED"),
        WINDOW_NUMERIC_RANGE(DialectGrammar.Production.WINDOW_NUMERIC_RANGE,"WINDOW_FRAME_PROFILE_REQUIRED"),
        JSON_PRESENCE(DialectGrammar.Production.JSON_PRESENCE,"JSON_SCALAR_VERSION_REQUIRED"),
        JSON_PATH_QUESTION(DialectGrammar.Production.JSON_PATH_QUESTION,"JSON_SCALAR_VERSION_REQUIRED"),
        JSON_SCALAR(DialectGrammar.Production.JSON_SCALAR,"JSON_SCALAR_VERSION_REQUIRED"),
        DYNAMIC_JSON_PATH(DialectGrammar.Production.DYNAMIC_JSON_PATH,"JSON_PATH_CONTRACT_REQUIRED"),
        QUOTED_JSON_MEMBER(DialectGrammar.Production.QUOTED_JSON_MEMBER,"JSON_PATH_CONTRACT_REQUIRED"),
        CONCAT_FUNCTION(DialectGrammar.Production.CONCAT_FUNCTION,"TEXT_CONCAT_SIGNATURE_REQUIRED"),
        STANDARD_GROUPING(DialectGrammar.Production.STANDARD_GROUPING,"GROUPING_TARGET_PROFILE_REQUIRED"),
        SEARCH_INSTR(DialectGrammar.Production.SEARCH_INSTR,"TEXT_SEARCH_SIGNATURE_REQUIRED"),
        SEARCH_INSTR_START(DialectGrammar.Production.SEARCH_INSTR_START,"TEXT_SEARCH_SIGNATURE_REQUIRED"),
        SEARCH_INSTR_OCCURRENCE(DialectGrammar.Production.SEARCH_INSTR_OCCURRENCE,"TEXT_SEARCH_SIGNATURE_REQUIRED"),
        SEARCH_STRPOS(DialectGrammar.Production.SEARCH_STRPOS,"TEXT_SEARCH_SIGNATURE_REQUIRED"),
        SEARCH_LOCATE(DialectGrammar.Production.SEARCH_LOCATE,"TEXT_SEARCH_SIGNATURE_REQUIRED"),
        SEARCH_POSITION(DialectGrammar.Production.SEARCH_POSITION,"TEXT_SEARCH_SIGNATURE_REQUIRED"),
        SEARCH_CHARINDEX(DialectGrammar.Production.SEARCH_CHARINDEX,"TEXT_SEARCH_SIGNATURE_REQUIRED"),
        CONCAT_WS(DialectGrammar.Production.CONCAT_WS,"TEXT_CONCAT_SIGNATURE_REQUIRED"),
        DERIVED_COLUMN_LIST(DialectGrammar.Production.DERIVED_COLUMN_LIST,"DERIVED_COLUMN_LIST_PROFILE_REQUIRED"),
        FULL_OUTER_JOIN(DialectGrammar.Production.FULL_OUTER_JOIN,"FULL_JOIN_PROFILE_REQUIRED"),
        STRING_AGGREGATE(DialectGrammar.Production.STRING_AGGREGATE,"STRING_AGGREGATE_PROFILE_REQUIRED"),
        TEMPORAL_DIFFERENCE_BIG(DialectGrammar.Production.TEMPORAL_DIFFERENCE_BIG,"TEMPORAL_DIFFERENCE_PROFILE_REQUIRED"),
        NUMERIC_EXTREME(DialectGrammar.Production.NUMERIC_EXTREME,"NULL_CHOICE_VERSION_REQUIRED"),
        NUMERIC_NULLIF(DialectGrammar.Production.NUMERIC_NULLIF,"NULL_CHOICE_TYPE_OR_EVALUATION_REQUIRED"),
        SET_DISTINCT(DialectGrammar.Production.SET_DISTINCT,"SET_OPERATOR_VERSION_REQUIRED"),
        SET_ALL(DialectGrammar.Production.SET_ALL),
        EXPLICIT_UNION_DISTINCT(DialectGrammar.Production.EXPLICIT_UNION_DISTINCT),
        EXPLICIT_SET_DISTINCT(DialectGrammar.Production.EXPLICIT_SET_DISTINCT),
        MINUS_KEYWORD(DialectGrammar.Production.MINUS_KEYWORD),
        EXCEPT_KEYWORD(DialectGrammar.Production.EXCEPT_KEYWORD),
        FETCH(DialectGrammar.Production.FETCH),
        FETCH_TIES(DialectGrammar.Production.FETCH_TIES),
        TABLE_ALIAS_AS(DialectGrammar.Production.TABLE_ALIAS_AS),
        MARKED_OUTER_JOIN(DialectGrammar.Production.MARKED_OUTER_JOIN),
        APPLY(DialectGrammar.Production.APPLY),
        LATERAL(DialectGrammar.Production.LATERAL),
        RETURNING(DialectGrammar.Production.RETURNING),
        OUTPUT(DialectGrammar.Production.OUTPUT),
        MULTI_ROW_VALUES(DialectGrammar.Production.MULTI_ROW_VALUES),
        ON_CONFLICT(DialectGrammar.Production.ON_CONFLICT,"DML_UPSERT_VERSION_REQUIRED"),
        DUPLICATE_UPDATE(DialectGrammar.Production.DUPLICATE_UPDATE),
        DISTINCT_PREDICATE(DialectGrammar.Production.DISTINCT_PREDICATE),
        MERGE(DialectGrammar.Production.MERGE),
        SELECT_WITHOUT_FROM(DialectGrammar.Production.SELECT_WITHOUT_FROM),
        SYSTEM_DUAL(DialectGrammar.Production.SYSTEM_DUAL),
        UNPADDED_VARBINARY(DialectGrammar.Production.UNPADDED_VARBINARY),
        NATIVE_TRUTH_TEST(DialectGrammar.Production.NATIVE_TRUTH_TEST),
        LIMITED_IN_DERIVED_TABLE(DialectGrammar.Production.LIMITED_IN_DERIVED_TABLE),
        FOREIGN_SET_DEFAULT(DialectGrammar.Production.FOREIGN_SET_DEFAULT,"DDL_FOREIGN_ACTION_REQUIRED"),
        MYSQL_CTE(DialectGrammar.Production.MYSQL_CTE),
        QUERY_CTE(DialectGrammar.Production.QUERY_CTE,"CTE_VERSION_EVIDENCE_REQUIRED"),
        EXPLICIT_RECURSIVE_CTE(DialectGrammar.Production.EXPLICIT_RECURSIVE_CTE,"CTE_VERSION_EVIDENCE_REQUIRED"),
        PG_EXACT_EXTRACT(DialectGrammar.Production.PG_EXACT_EXTRACT,"TEMPORAL_FIELD_VERSION_REQUIRED"),
        AGGREGATE_FILTER(DialectGrammar.Production.AGGREGATE_FILTER,"AGGREGATE_FILTER_PROFILE_REQUIRED"),
        SPACE_TRIM(DialectGrammar.Production.SPACE_TRIM),
        GROUPING_INDICATOR(DialectGrammar.Production.GROUPING_INDICATOR),
        ORDERED_SUFFIX_ROLLUP(DialectGrammar.Production.ORDERED_SUFFIX_ROLLUP,"GROUPING_ORDER_PROFILE_REQUIRED"),
        EXACT_ROUND_TRUNC(DialectGrammar.Production.EXACT_ROUND_TRUNC,"ROUNDING_VERSION_REQUIRED"),
        FUNCTION_DEFAULTS(DialectGrammar.Production.FUNCTION_DEFAULTS),
        PROCEDURE_DEFAULTS(DialectGrammar.Production.PROCEDURE_DEFAULTS),
        PROCEDURE_IN_EXPRESSION(DialectGrammar.Production.PROCEDURE_IN_EXPRESSION,"PROCEDURE_CALL_CONTRACT_REQUIRED"),
        UPDATE_TARGET_ALIAS(DialectGrammar.Production.UPDATE_TARGET_ALIAS),
        DELETE_TARGET_ALIAS(DialectGrammar.Production.DELETE_TARGET_ALIAS),
        DESC_INDEX(DialectGrammar.Production.DESC_INDEX),
        DDL_IMPLICIT_COMMIT, IDENTITY_ALLOCATION,
        SAVEPOINT_REPLACE(DialectGrammar.Production.SAVEPOINT_REPLACE,"TRANSACTION_SAVEPOINT_REUSE_REQUIRED"),
        SAVEPOINT_SHADOW(DialectGrammar.Production.SAVEPOINT_SHADOW,"TRANSACTION_SAVEPOINT_REUSE_REQUIRED");

        private static final int COUNT=values().length;

        static EnumSet<Feature> snapshot(Set<Feature> observed) {
            EnumSet<Feature> result=EnumSet.noneOf(Feature.class);
            String code="SQL_FEATURE_SET_INVALID";
            InputSnapshot.visit(observed,COUNT,code,element->{
                if (!(element instanceof Feature) || !result.add((Feature)element))
                    throw new InputSnapshot.InvalidInput(code);
            });
            return result;
        }

        public java.util.Optional<NativeCheck> nativeCheck(DialectProfile from,DialectProfile to) {
            DialectProfile.requireProfiles(from,to);
            return production==null?java.util.Optional.empty():java.util.Optional.of(new NativeCheck(this,from,to));
        }

        // Broad categories such as PAGE and JOIN do not imply a specific syntax.
        final DialectGrammar.Production production;
        final String rejection;
        /** Advisory only. A native syntax condition does not authorize a rewrite. */
        public String nativeCondition(DialectProfile target) {
            if (target==null) throw new InputSnapshot.InvalidInput("DIALECT_PROFILE_REQUIRED");
            if (production==null || production.accepts(target)) return "";
            String rule=production.versions.get(target.dialect.id());
            if (rule==null) return name()+" · 대상 방언의 직접 지원 근거가 없습니다. 대체 구문의 결과 계약을 별도로 확인하세요.";
            return name()+" · "+target.dialect.id()+" "+rule+
                    (production.support(target)==DialectGrammar.Support.UNKNOWN?
                            " 조건을 판단하려면 실제 서버의 세부 버전을 확인하세요.":
                            " 조건을 충족하지 않습니다. 배포 버전에서 가능한 대체 구문을 검토하세요.");
        }

        Feature() { this(null,null); }
        Feature(DialectGrammar.Production production) { this(production,null); }
        Feature(DialectGrammar.Production production,String rejection) {
            this.production=production;
            this.rejection=rejection;
        }
        void require(DialectProfile profile,int offset) throws SqlProblem {
            if (production==null || rejection==null) throw new SqlProblem("GRAMMAR_INTERNAL_FAILURE",offset);
            if (production.accepts(profile)) return;
            if ((this==WINDOW_RANK || this==WINDOW_CAST_RANK) && !WindowValue.signedBigint(profile.dialect))
                throw new SqlProblem("WINDOW_RESULT_TYPE_REQUIRED",offset);
            throw production.rejection(profile,offset,rejection);
        }
    }
    public final transient Set<Feature> features;

    // An environment check may reject the statement before a syntax tree exists.
    /** Classification only. Never use these keys for plan reuse or verification. */
    public final transient Set<String> sqlShapes;
    private static final Set<String> STRUCTURAL_WORDS=new HashSet<>(Arrays.asList(
            "SELECT","INSERT","UPDATE","DELETE","MERGE","CREATE","ALTER","DROP","WITH","RECURSIVE","INTO",
            "FROM","WHERE","GROUP","BY","ORDER","HAVING","JOIN","CROSS","LEFT","RIGHT","INNER","OUTER","FULL",
            "ON","USING","UNION","ALL","DISTINCT","EXCEPT","INTERSECT","MINUS","AND","OR","NOT","IS","IN",
            "BETWEEN","LIKE","EXISTS","CASE","WHEN","THEN","ELSE","END","OVER","PARTITION","RETURNING",
            "OUTPUT","SET","VALUES","FETCH","OFFSET","LIMIT","TOP","ROWS","RANGE","ASC","DESC","AS","CAST"));

    private static Set<String> shapes(SqlSyntax syntax) {
        if (syntax==null || syntax.active.isEmpty()) return Collections.emptySet();
        java.security.MessageDigest digest=io.utililabs.jsm.source.ContentHash.sha256();
        for (Token token:syntax.active) {
            if (token.kind==Token.Kind.SPACE || token.kind==Token.Kind.COMMENT) continue;
            digest.update((byte)token.kind.name().length());
            for (int i=0;i<token.kind.name().length();i++) digest.update((byte)token.kind.name().charAt(i));
            String word="";
            if (token.span.end-token.span.start<=12) {
                if (token.kind==Token.Kind.WORD) {
                    String key=Token.keyword(syntax.sql.substring(token.span.start,token.span.end));
                    if (STRUCTURAL_WORDS.contains(key)) word=key;
                } else if (token.kind==Token.Kind.SYMBOL) {
                    String operator=syntax.sql.substring(token.span.start,token.span.end);
                    int i=0;
                    while (i<operator.length() && "(),.;+-*/%=<>!|&^~:".indexOf(operator.charAt(i))>=0) i++;
                    if (i==operator.length()) word=operator;
                }
            }
            digest.update((byte)word.length());
            for (int i=0;i<word.length();i++) digest.update((byte)word.charAt(i));
        }
        return Collections.singleton("S1-"+Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest()));
    }

    // Keep independently observed lexical features, including comments preceding a hint.
    private static Set<Feature> features(QueryContract graph,SqlSyntax source,Set<Feature> observed,String diagnostic) {
        EnumSet<Feature> found=EnumSet.noneOf(Feature.class);
        if (source==null) found.addAll(observed);
        if (graph==null && diagnostic!=null) {
            switch (diagnostic) {
                case "HINT_TARGET_EVIDENCE_REQUIRED": found.add(Feature.HINT); break;
                case "REMOTE_RELATION_CONTRACT_REQUIRED": found.add(Feature.REMOTE_RELATION); break;
                case "TEMPORARY_RELATION_SCOPE_REQUIRED": found.add(Feature.TEMPORARY_RELATION); break;
                case "SYNONYM_TARGET_CONTRACT_REQUIRED": found.add(Feature.SYNONYM); break;
                case "PARTITION_SELECTION_CONTRACT_REQUIRED": found.add(Feature.PARTITION_SELECTION); break;
                case "RELATION_HISTORY_CONTRACT_REQUIRED": found.add(Feature.RELATION_HISTORY); break;
                case "QUERY_OUTPUT_STORAGE_CONTRACT_REQUIRED": found.add(Feature.QUERY_OUTPUT_STORAGE); break;
                case "RELATION_SAMPLING_CONTRACT_REQUIRED": found.add(Feature.RELATION_SAMPLING); break;
                case "HIERARCHY_DIALECT_REQUIRED": case "HIERARCHY_NOCYCLE_REQUIRED":
                case "HIERARCHY_RETURN_CONTRACT_REQUIRED": case "HIERARCHY_SIBLING_ORDER_REQUIRED":
                case "HIERARCHY_EDGE_CONTRACT_REQUIRED": found.add(Feature.RECURSION); break;
                case "SESSION_FUNCTION_CONTRACT_REQUIRED": found.add(Feature.SESSION_FUNCTION); break;
                case "XML_FUNCTION_CONTRACT_REQUIRED": found.add(Feature.XML_FUNCTION); break;
                case "RANDOM_STATE_CONTRACT_REQUIRED": found.add(Feature.RANDOM_STATE); break;
                default: break;
            }
        }
        if (graph==null && source==null)
            return found.isEmpty()?Collections.emptySet():Collections.unmodifiableSet(found);
        if (source!=null) {
            source.collectFeatures(found);
            if (!source.bindings.isEmpty()) found.add(Feature.BIND);
        }
        if (graph==null) {
            Object ast=source.ast;
            if (ast instanceof net.sf.jsqlparser.statement.select.Select) found.add(Feature.QUERY);
            if (ast instanceof net.sf.jsqlparser.statement.insert.Insert || ast instanceof net.sf.jsqlparser.statement.update.Update ||
                    ast instanceof net.sf.jsqlparser.statement.delete.Delete || ast instanceof net.sf.jsqlparser.statement.merge.Merge)
                found.add(Feature.DML);
            if (ast instanceof net.sf.jsqlparser.statement.create.table.CreateTable ||
                    ast instanceof net.sf.jsqlparser.statement.create.index.CreateIndex ||
                    ast instanceof net.sf.jsqlparser.statement.create.view.CreateView ||
                    ast instanceof net.sf.jsqlparser.statement.alter.Alter || ast instanceof net.sf.jsqlparser.statement.drop.Drop)
                found.add(Feature.DDL);
            return Collections.unmodifiableSet(found);
        }
        if (graph.definition!=null) {
            found.add(Feature.DDL);
            // Only parsed persistent DDL carries this boundary. Never infer
            // it from a leading CREATE token or an unresolved temporary table.
            if (source!=null && source.dialect.has(Dialect.Feature.DDL_COMMIT)) {
                switch (graph.definition.kind) {
                    case TABLE: case VIEW: case INDEX: case ADD_COLUMN: case DROP_TABLE:
                        found.add(Feature.DDL_IMPLICIT_COMMIT);
                        break;
                    default: break;
                }
            }
            if (graph.definition.guardedDrop()) found.add(Feature.DDL_DROP_GUARD);
            if (graph.definition.kind==Definition.Kind.DROP_SEQUENCE) found.add(Feature.SEQUENCE);
        }
        if (graph.mutation!=null) {
            found.add(Feature.DML);
            if (graph.mutation.kind==Mutation.Kind.INSERT && graph.mutation.effects.identity!=null)
                found.add(Feature.IDENTITY_ALLOCATION);
            if (graph.mutation.kind==Mutation.Kind.MERGE) found.add(Feature.MERGE);
        }
        found.addAll(graph.operations().keySet());
        // Syntax that can be rewritten is evidence for the input profile only.
        // Requiring the original spelling on the target would prevent legal rewrites.
        if (source!=null) DialectGrammar.collectNativeForms(graph,source,found);
        if (graph.hasParameters()) found.add(Feature.BIND);
        if (!graph.nodes.isEmpty()) found.add(Feature.QUERY);
        if (graph.nodes.size()>1) found.add(Feature.NESTED_QUERY_BLOCKS);
        if (!graph.membershipPages.isEmpty()) found.add(Feature.MEMBERSHIP_PAGE_WRAPPER);
        for (QueryContract.Node node:graph.nodes) {
            if (node.relations.size()>1) found.add(Feature.JOIN);
            if (node.predicate!=null) found.add(Feature.FILTER);
            if (node.grouping!=null) found.add(Feature.GROUP);
            if (node.distinct) found.add(Feature.DISTINCT);
            if (node.kind==QueryContract.Kind.SET) found.add(Feature.SET);
            if (node.recursive || node.kind==QueryContract.Kind.RECURSIVE) found.add(Feature.RECURSION);
        }
        if (graph.mutationJoin!=null || !graph.updateSources.isEmpty()) found.add(Feature.JOIN);
        if (graph.mutationPredicate!=null) found.add(Feature.FILTER);
        if (!graph.aggregates.isEmpty() || !graph.stringAggregates.isEmpty()) found.add(Feature.AGGREGATE);
        if (!graph.windows.isEmpty()) found.add(Feature.WINDOW);
        if (!graph.ordering.isEmpty()) found.add(Feature.ORDER);
        if (!graph.limits.isEmpty()) found.add(Feature.PAGE);
        if (!graph.casts.isEmpty() || !graph.castTokens.isEmpty() || !graph.postfixOpenings.isEmpty() ||
                !graph.logicalCasts.isEmpty()) found.add(Feature.CAST);
        if (!graph.temporalShifts.isEmpty()) found.add(Feature.TEMPORAL_SHIFT);
        if (!graph.calendarFields.isEmpty()) found.add(Feature.TEMPORAL_FIELD);
        if (!graph.formats.isEmpty()) found.add(Feature.TEMPORAL_FORMAT);
        if (!graph.numericLocales.isEmpty()) found.add(Feature.NUMERIC_FORMAT);
        if (!graph.characterCalls.isEmpty() || !graph.textLengths.isEmpty() || !graph.textTrims.isEmpty() ||
                !graph.searches.isEmpty() || !graph.textJoins.isEmpty()) found.add(Feature.TEXT);
        if (!graph.binaryCollations.isEmpty()) found.add(Feature.COLLATION);
        if (!graph.jsonScalars.isEmpty() || !graph.jsonPredicates.isEmpty()) found.add(Feature.JSON);
        if (!graph.binaries.isEmpty()) found.add(Feature.BINARY);
        if (!graph.sequenceCalls.isEmpty()) found.add(Feature.SEQUENCE);
        if (!graph.clocks.isEmpty()) found.add(Feature.CLOCK);
        if (!graph.mappedFunctions.isEmpty()) found.add(Feature.ROUTINE);
        if (!graph.nullComparisons.isEmpty()) found.add(Feature.NULL_COMPARISON);
        return Collections.unmodifiableSet(found);
    }

    public final Status status;
    public final String diagnostic;
    public final String subject;
    public final String valueFlow;
    public final TemporalFormat.YearBasis inputYear;
    public final int offset;
    public final transient String candidate;
    public final List<TextEdit> edits;
    final boolean closedRead,independentRead;
    public final transient List<BindContract> generatedKeys;
    private final transient SchemaCatalog.WriteContract.Identity driverKey;
    private final transient long identityExecutions;

    private static long executionLimit(QueryContract graph) {
        Mutation write=graph==null?null:graph.mutation;
        if (write==null || write.kind!=Mutation.Kind.INSERT || write.effects.identity==null) return Long.MAX_VALUE;
        return write.effects.identity.executionLimit(write.table,write.values.size());
    }

    /** Check a consumer's execution count against verified identity domains without exposing keys. */
    public boolean acceptsIdentityExecutions(long count) {
        return status!=null && diagnostic!=null && diagnostic.isEmpty() && count>0 && count<=identityExecutions;
    }

    private final transient ResultColumns resultColumns;

    private static final class ResultColumns {
        final List<ReadColumn> ordered;
        final Map<String,ReadColumn> labels;
        ResultColumns(List<ReadColumn> columns) {
            ordered=columns;
            labels=columns.isEmpty()?Collections.emptyMap():new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (ReadColumn column:columns) {
                if (column.label==null || column.label.isEmpty()) continue;
                String key=IdentifierRules.collisionKey(column.label);
                labels.put(key,labels.containsKey(key)?null:column);
            }
        }

        ReadColumn named(String requested) {
            if (requested==null || requested.isEmpty()) return null;
            // The broad JDBC collision index may disqualify an ambiguous
            // label, but a Unicode case mapping is not a physical name match.
            ReadColumn result=labels.get(IdentifierRules.collisionKey(requested));
            if (result==null || !Token.sameWord(result.label,requested)) return null;
            if (result.source!=null && !Token.sameWord(result.source.label,requested)) return null;
            return result;
        }
    }

    private static final class ReadColumn {
        final String label;
        final SqlType type;
        final IntegerType receiver;
        private static final int INTEGRAL=1, ZERO_OR_ONE=2, FLOAT_EXACT=4, DOUBLE_EXACT=8;
        private final int numericShape;

        private static int numericShape(SqlType type,NumericRange bounds) {
            if (type==null || type.integer==null && type.family!=SqlType.Family.EXACT_DECIMAL && !type.binaryFloat()) return 0;
            if (type.binaryFloat()) return DOUBLE_EXACT |
                    (type.precision==24 || bounds!=null && bounds.exactInBinary(true)?FLOAT_EXACT:0);
            boolean integral=type.integer!=null || type.scale!=null && type.scale<=0 ||
                    bounds!=null && bounds.exactAtScale(0);
            int shape=integral?INTEGRAL:0;
            if (bounds==null) return shape;
            if (integral && bounds.min.signum()>=0 && bounds.max.compareTo(java.math.BigDecimal.ONE)<=0)
                return shape|ZERO_OR_ONE|FLOAT_EXACT|DOUBLE_EXACT;
            if (bounds.exactInBinary(true)) return shape|FLOAT_EXACT|DOUBLE_EXACT;
            return bounds.exactInBinary(false)?shape|DOUBLE_EXACT:shape;
        }
        final boolean nullable;
        final boolean onlyNull;
        final TypedValue.Nullability nullState;

        final ReadColumn source;

        ReadColumn(String label,SqlType type,TypedValue.Nullability state,NumericRange bounds,ReadColumn source) {
            this.label=label;
            this.type=type;
            this.source=source;
            nullState=state;
            nullable=state!=TypedValue.Nullability.NOT_NULL;
            onlyNull=state==TypedValue.Nullability.NULL_ONLY;
            if (bounds==null && type!=null && type.integer!=null) bounds=type.integer.range();
            receiver=IntegerType.signedReceiver(bounds);
            numericShape=numericShape(type,bounds);
        }

        private ReadColumn(String label,ReadColumn facts,ReadColumn source) {
            this.label=label;
            this.source=source;
            type=facts.type;
            receiver=facts.receiver;
            numericShape=facts.numericShape;
            nullable=facts.nullable;
            onlyNull=facts.onlyNull;
            nullState=facts.nullState;
        }

        ReadColumn destination(String name,SqlType target,TypedValue.Nullability state,NumericRange range) {
            if (Objects.equals(label,name) && nullState==state &&
                    (type==target || type!=null && target!=null && Objects.equals(type.nativeName,target.nativeName)
                            && type.sameDomain(target))) {
                NumericRange bounds=range==null && target!=null && target.integer!=null?target.integer.range():range;
                if (receiver==IntegerType.signedReceiver(bounds) && numericShape==numericShape(target,bounds)) return this;
            }
            return new ReadColumn(name,target,state,range,this);
        }

        // Untyped getObject has no explicit receiver conversion. Match the
        // default object family at both ends, including LOB vs ordinary text.
        private String objectFamily() {
            if (type==null) return null;
            if (type.family==SqlType.Family.LOGICAL) return "Boolean";
            if (type.binaryFloat()) return type.precision==24?"Float":"Double";
            if (type.family==SqlType.Family.EXACT_DECIMAL) return "BigDecimal";
            if (type.integer==IntegerType.INTEGER) return "Integer";
            if (type.integer==IntegerType.BIGINT) return "Long";
            if (type.family!=SqlType.Family.CHARACTER || type.nativeName==null) return null;
            switch (type.nativeName) {
                case "CLOB": case "NCLOB": return type.nativeName;
                case "CHAR": case "NCHAR": case "VARCHAR": case "NVARCHAR":
                case "VARCHAR2": case "NVARCHAR2": case "TEXT": case "NTEXT": return "String";
                default: return null;
            }
        }

        boolean acceptsRead(String getter,boolean observesNull,String jdbcType) {
            if ("getObject".equals(getter) && source!=null && !Objects.equals(objectFamily(),source.objectFamily()))
                return false;
            return matchesJdbcType(jdbcType) && (getter==null || accepts(getter,observesNull)) &&
                    (source==null || source.matchesJdbcType(jdbcType) &&
                            (getter==null || source.accepts(getter,observesNull)));
        }

        boolean matchesJdbcType(String declared) {
            if (declared==null) return true;
            if (type==null || declared.isEmpty() || declared.length()>32) return false;
            java.sql.JDBCType jdbc;
            try { jdbc=java.sql.JDBCType.valueOf(declared); }
            catch (IllegalArgumentException unknown) { return false; }
            switch (jdbc) {
                case CHAR: case NCHAR: case CLOB: case NCLOB:
                    return type.family==SqlType.Family.CHARACTER && declared.equals(type.nativeName);
                case VARCHAR: case NVARCHAR:
                    return type.family==SqlType.Family.CHARACTER &&
                            (declared.equals(type.nativeName) || (declared+"2").equals(type.nativeName));
                case BIT: return type.family==SqlType.Family.LOGICAL;
                case BINARY: return type.decodedBinary();
                case VARBINARY: return type.binaryCapacity();
                case DATE: return accepts("getDate",true);
                case TIME: return accepts("getObject(java.time.LocalTime)",true);
                case TIMESTAMP: return accepts("getTimestamp",true);
                default: return type.matchesNumericJdbc(jdbc.getVendorTypeNumber());
            }
        }

        boolean accepts(String getter,boolean observesNull) {
            if (type==null || getter==null) return false;
            switch (getter) {
                case "getString": return type.family==SqlType.Family.CHARACTER;
                case "getNString": return matchesJdbcType("NVARCHAR") || matchesJdbcType("NCHAR");
                case "getBytes": return type.family==SqlType.Family.BINARY;
                case "getObject(java.time.LocalDate)": case "getDate": return type.family==SqlType.Family.DATE && Integer.valueOf(0).equals(type.fractionDigits);
                case "getObject(java.time.LocalDateTime)": case "getTimestamp":
                    return type.family==SqlType.Family.TIMESTAMP && type.zone==SqlType.Zone.NONE &&
                            type.fractionDigits!=null && type.fractionDigits>=0 && type.fractionDigits<=9;
                case "getObject(java.time.LocalTime)": return type.family==SqlType.Family.TIME && type.zone==SqlType.Zone.NONE &&
                        type.fractionDigits!=null && type.fractionDigits>=0 && type.fractionDigits<=9;
                case "getTime": return type.family==SqlType.Family.TIME && type.zone==SqlType.Zone.NONE &&
                        Integer.valueOf(0).equals(type.fractionDigits);
                case "getTimestamp(java.util.Date)":
                    return accepts("getTimestamp",true) && type.fractionDigits<=3;
                case "getBigDecimal(java.math.BigInteger)":
                    return accepts("getBigDecimal",true) && (onlyNull || (numericShape&INTEGRAL)!=0);
                case "getFloat": case "getDouble":
                    int required="getFloat".equals(getter)?FLOAT_EXACT:DOUBLE_EXACT;
                    return (!nullable || observesNull) && ((numericShape&required)!=0 ||
                            onlyNull && accepts("getBigDecimal",true));
                case "getBoolean": return (!nullable || observesNull) && (type.family==SqlType.Family.LOGICAL ||
                        (numericShape&ZERO_OR_ONE)!=0 ||
                        onlyNull && accepts("getBigDecimal",true));
                case "getBigDecimal": return type.integer!=null || type.family==SqlType.Family.EXACT_DECIMAL;
                case "getObject": return objectFamily()!=null;
                default: break;
            }
            if (nullable && !observesNull || type.integer==null && type.family!=SqlType.Family.EXACT_DECIMAL) return false;
            IntegerType capacity;
            switch (getter) {
                case "getByte": capacity=IntegerType.TINYINT; break;
                case "getShort": capacity=IntegerType.SMALLINT; break;
                case "getInt": capacity=IntegerType.INTEGER; break;
                case "getLong": capacity=IntegerType.BIGINT; break;
                default: return false;
            }
            return onlyNull || capacity.covers(receiver);
        }
    }

    // A mutation returns only its OUTPUT/RETURNING row image. An INSERT
    // source SELECT is never a result set of its own for the caller.
    private static List<ReadColumn> verifiedColumns(QueryContract before,QueryContract after) {
        if (before==null || after==null) return Collections.emptyList();
        if (after.mutation!=null) {
            DmlResult result=after.mutation.result;
            if (result==null || before.mutation==null || before.mutation.result==null)
                return Collections.emptyList();
            List<DmlResult.Field> original=before.mutation.result.fields;
            if (original.size()!=result.fields.size()) return Collections.emptyList();
            return returnedColumns(after.mutation,returnedColumns(before.mutation,null));
        }
        if (before.nodes.isEmpty() || after.nodes.isEmpty() || after.definition!=null) return Collections.emptyList();
        List<QueryContract.Column> original=before.nodes.get(0).columns,result=after.nodes.get(0).columns;
        if (original==null || result==null || original.size()!=result.size()) return Collections.emptyList();
        List<ReadColumn> columns=new ArrayList<>(original.size());
        for (int i=0;i<original.size();i++) {
            QueryContract.Column a=original.get(i),b=result.get(i);
            ReadColumn first=new ReadColumn(a.label,a.type(),a.nullability,a.range,null);
            columns.add(first.destination(b.label,b.type(),b.nullability,b.range));
        }
        return columns;
    }

    // Only an unambiguous after-image inherits the assigned values. DELETE,
    // conflicts, untouched columns and generated keys retain schema evidence.
    private static List<ReadColumn> returnedColumns(Mutation write,List<ReadColumn> source) {
        Map<String,Integer> assigned=new HashMap<>();
        if (!write.result.before && write.upsert==null && !write.values.isEmpty() &&
                (write.kind==Mutation.Kind.INSERT || write.kind==Mutation.Kind.UPDATE)) {
            for (int i=0;i<write.columns.size();i++) assigned.put(write.columns.get(i),i);
        }
        List<ReadColumn> result=new ArrayList<>(write.result.fields.size());
        Map<String,ReadColumn> evidence=new HashMap<>();
        for (DmlResult.Field field:write.result.fields) {
            ReadColumn facts=evidence.get(field.column);
            if (facts==null) {
                TypedValue.Nullability state=field.domain.nullability;
                NumericRange range=field.domain.range;
                Integer index=assigned.get(field.column);
                if (index!=null) {
                    boolean nulls=false,values=false,complete=true;
                    NumericRange union=null;
                    for (List<TypedValue> row:write.values) {
                        TypedValue value=index<row.size()?row.get(index):null;
                        TypedValue.Nullability n=value==null?null:value.nullability();
                        if (n==null || n==TypedValue.Nullability.UNKNOWN) {
                            nulls=values=true;
                            complete=false;
                            break;
                        }
                        nulls|=n!=TypedValue.Nullability.NOT_NULL;
                        if (n==TypedValue.Nullability.NULL_ONLY) continue;
                        values=true;
                        NumericRange bounds=value.numericRange();
                        if (bounds==null) complete=false;
                        else if (complete) union=union==null?bounds:union.union(bounds);
                    }
                    if (!nulls) state=TypedValue.Nullability.NOT_NULL;
                    else if (!values) state=TypedValue.Nullability.NULL_ONLY;
                    if (complete && union!=null) range=union;
                }
                facts=new ReadColumn(field.label,field.domain.type,state,range,null);
                evidence.put(field.column,facts);
            }
            ReadColumn first=source==null?null:source.get(result.size());
            result.add(new ReadColumn(field.label,facts,first));
        }
        return result;
    }

    /** Retains only the verified column contract, never the SQL or its patches. */
    public java.util.function.BiPredicate<String,String> resultCheck() {
        return resultCheck(true);
    }

    /** Primitive receivers cannot represent SQL NULL without a separate null signal. */
    public java.util.function.BiPredicate<String,String> resultCheck(boolean observesNull) {
        ResultColumns columns=resultColumns;
        return (label,getter)->label!=null && matches(columns,0,label,getter,observesNull,null);
    }

    /** A typed query consumer reads exactly one verified result column. */
    public java.util.function.BiPredicate<String,Boolean> scalarCheck() {
        ResultColumns columns=resultColumns;
        if (columns==null || columns.ordered.size()!=1) return (getter,boxed)->false;
        return (getter,boxed)->getter!=null && boxed!=null && matches(columns,1,null,getter,boxed,null);
    }

    /** Physical parameters in the parsed statement. Unknown without syntax evidence. */
    public final transient int parameterCount;

    public int resultColumnCount() {
        if (resultColumns==null) throw new IllegalStateException("RESULT_CONTRACT_REQUIRED");
        return resultColumns.ordered.size();
    }

    /** A handler may deliver a boxed value to a caller which raises on null.
     * Require the independently verified null contract at both endpoints. */
    public boolean verifiesBoxedScalar(String getter) {
        if (resultColumns==null || resultColumns.ordered.size()!=1 || getter==null) return false;
        ReadColumn column=resultColumns.ordered.get(0);
        return !column.onlyNull && (column.source==null || column.nullState==column.source.nullState) &&
                column.acceptsRead(getter,true,null);
    }

    public boolean verifiesResultRead(int ordinal,String label,String getter,boolean observesNull) {
        return verifiesResultRead(ordinal,label,getter,observesNull,null);
    }

    /** The optional mapper JDBC declaration must agree with the very same selected column. */
    public boolean verifiesResultRead(int ordinal,String label,String getter,boolean observesNull,String jdbcType) {
        return matches(resultColumns,ordinal,label,getter,observesNull,jdbcType);
    }

    private static boolean matches(ResultColumns columns,int ordinal,String label,String getter,boolean observesNull,String jdbcType) {
        if (columns==null || ordinal<0 || ordinal>columns.ordered.size()) return false;
        ReadColumn match=ordinal==0?null:columns.ordered.get(ordinal-1);
        if (label!=null) {
            ReadColumn named=columns.named(label);
            if (ordinal!=0 && named!=match) return false;
            match=named;
        }
        return match!=null && match.acceptsRead(getter,observesNull,jdbcType);
    }

    /** A null column requests the driver's default key set. An explicit name must match exactly. */
    public boolean verifiesGeneratedKey(String column) {
        return driverKey!=null && (column==null?"RETURN_GENERATED_KEYS".equals(driverKey.request):
                "COLUMN_NAME".equals(driverKey.request) && driverKey.column.equals(column));
    }

    public boolean verifiesKeyRead(String label,String getter) {
        if (driverKey==null || getter==null || label!=null && !label.equals(driverKey.label)) return false;
        switch (getter) {
            case "getByte": return "TINYINT".equals(driverKey.jdbcType) &&
                    driverKey.next>=Byte.MIN_VALUE && driverKey.next<=Byte.MAX_VALUE;
            case "getShort": return ("SMALLINT".equals(driverKey.jdbcType) || "TINYINT".equals(driverKey.jdbcType)) &&
                    driverKey.next>=Short.MIN_VALUE && driverKey.next<=Short.MAX_VALUE;
            case "getInt": return !"BIGINT".equals(driverKey.jdbcType) &&
                    driverKey.next>=Integer.MIN_VALUE && driverKey.next<=Integer.MAX_VALUE;
            case "getLong": case "getBigDecimal": return true;
            default: return false;
        }
    }

    static SqlPlan invalidInput(String sql,String code) {
        return new SqlPlan(Status.FAILED,code,0,sql,Collections.emptyList());
    }

    static SqlPlan unresolved(String sql,SqlProblem problem,boolean isolatedRead) {
        return unresolved(sql,problem,isolatedRead,null,null);
    }
    static SqlPlan unresolved(String sql,SqlProblem problem,boolean isolatedRead,QueryContract original,SqlSyntax syntax) {
        return unresolved(sql,problem,isolatedRead,original,syntax,Collections.emptySet());
    }
    static SqlPlan unresolved(String sql,SqlProblem problem,boolean isolatedRead,QueryContract original,SqlSyntax syntax,
                              Set<Feature> observed) {
        return unresolved(sql,problem,isolatedRead,original,syntax,observed,false);
    }
    static SqlPlan unresolved(String sql,SqlProblem problem,boolean isolatedRead,QueryContract original,SqlSyntax syntax,
                              Set<Feature> observed,boolean isolatedProjection) {
        boolean failed=problem.getMessage().endsWith("INTERNAL_FAILURE");
        return new SqlPlan(failed?Status.FAILED:Status.REVIEW_REQUIRED,problem.getMessage(),problem.subject,
                problem.flow,problem.offset,sql,Collections.emptyList(),problem.inputYear,!failed && isolatedRead,
                Collections.emptyList(),null,null,original,syntax,observed,!failed && isolatedProjection);
    }

    static SqlPlan internalFailure(String sql,RuntimeException defect,int offset) {
        if (defect instanceof java.util.concurrent.CancellationException)
            return unresolved(sql,new SqlProblem("CANCELLED",offset),false);
        return new SqlPlan(Status.FAILED,"SQL_INTERNAL_FAILURE",defectSignature(defect),"",offset,sql,Collections.emptyList());
    }

    public static String defectSignature(RuntimeException defect) {
        // Library checks can fail at the same JDK frame for unrelated callers.
        // Include the first product frame, never the message, SQL, or file name.
        String site=defect.getClass().getName();
        StackTraceElement[] frames;
        try { frames=defect.getStackTrace(); }
        catch (RuntimeException unavailable) {
            // A custom exception may itself fail during inspection.
            frames=null;
            site+="/TRACE_UNAVAILABLE/"+unavailable.getClass().getName();
        }
        if (frames!=null) {
            boolean origin=true;
            for (StackTraceElement frame:frames) {
                if (frame==null) continue;
                boolean product=frame.getClassName().startsWith("io.utililabs.jsm.");
                if (origin || product) site+="/"+frame.getClassName()+"/"+frame.getMethodName()+"/"+frame.getLineNumber();
                if (product) break;
                origin=false;
            }
        }
        return io.utililabs.jsm.source.ContentHash.hash(site.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    SqlPlan(Status status, String diagnostic, int offset, String candidate, List<TextEdit> edits) {
        this(status,diagnostic,"","",offset,candidate,edits);
    }
    SqlPlan(Status status,String diagnostic,String subject,String valueFlow,int offset,String candidate,List<TextEdit> edits) {
        this(status,diagnostic,subject,valueFlow,offset,candidate,edits,TemporalFormat.YearBasis.UNKNOWN);
    }
    SqlPlan(Status status,String diagnostic,String subject,String valueFlow,int offset,String candidate,List<TextEdit> edits,TemporalFormat.YearBasis inputYear) {
        this(status,diagnostic,subject,valueFlow,offset,candidate,edits,inputYear,false);
    }
    SqlPlan(Status status,String diagnostic,String subject,String valueFlow,int offset,String candidate,List<TextEdit> edits,
            TemporalFormat.YearBasis inputYear,boolean closedRead) {
        this(status,diagnostic,subject,valueFlow,offset,candidate,edits,inputYear,closedRead,Collections.emptyList(),null,null);
    }
    SqlPlan(Status status,String diagnostic,String subject,String valueFlow,int offset,String candidate,List<TextEdit> edits,
            TemporalFormat.YearBasis inputYear,boolean closedRead,List<BindContract> generatedKeys,SchemaCatalog.WriteContract.Identity driverKey,
            QueryContract result) {
        this(status,diagnostic,subject,valueFlow,offset,candidate,edits,inputYear,closedRead,generatedKeys,driverKey,result,result,null);
    }
    SqlPlan(Status status,String diagnostic,String subject,String valueFlow,int offset,String candidate,List<TextEdit> edits,
            TemporalFormat.YearBasis inputYear,boolean closedRead,List<BindContract> generatedKeys,SchemaCatalog.WriteContract.Identity driverKey,
            QueryContract result,QueryContract original,SqlSyntax syntax) {
        this(status,diagnostic,subject,valueFlow,offset,candidate,edits,inputYear,closedRead,generatedKeys,driverKey,
                result,original,syntax,Collections.emptySet(),false);
    }
    // Script-level evidence is the union of confirmed units. Binding and
    // result contracts remain local to the individual statements.
    SqlPlan withScriptEvidence(Set<Feature> detected,Set<String> shapes) {
        if (features.equals(detected) && sqlShapes.equals(shapes)) return this;
        return new SqlPlan(this,detected,shapes);
    }

    private SqlPlan(SqlPlan plan,Set<Feature> detected,Set<String> shapes) {
        features=detected.isEmpty()?Collections.emptySet():Collections.unmodifiableSet(EnumSet.copyOf(detected));
        sqlShapes=shapes.isEmpty()?Collections.emptySet():Collections.unmodifiableSet(new LinkedHashSet<>(shapes));
        status=plan.status;
        diagnostic=plan.diagnostic;
        subject=plan.subject;
        valueFlow=plan.valueFlow;
        inputYear=plan.inputYear;
        offset=plan.offset;
        candidate=plan.candidate;
        edits=plan.edits;
        closedRead=plan.closedRead;
        independentRead=plan.independentRead;
        generatedKeys=plan.generatedKeys;
        driverKey=plan.driverKey;
        identityExecutions=plan.identityExecutions;
        resultColumns=plan.resultColumns;
        parameterCount=plan.parameterCount;
    }

    static SqlPlan procedure(String candidate,int offset,List<TextEdit> edits,Set<Feature> observed) {
        return new SqlPlan(edits.isEmpty()?Status.UNCHANGED:Status.READY_STATIC,"","","",offset,candidate,edits,
                TemporalFormat.YearBasis.UNKNOWN,false,Collections.emptyList(),null,null,null,null,observed,false);
    }

    private SqlPlan(Status status,String diagnostic,String subject,String valueFlow,int offset,String candidate,List<TextEdit> edits,
            TemporalFormat.YearBasis inputYear,boolean closedRead,List<BindContract> generatedKeys,SchemaCatalog.WriteContract.Identity driverKey,
            QueryContract result,QueryContract original,SqlSyntax syntax,Set<Feature> observed,boolean isolatedProjection) {
        parameterCount=syntax==null?-1:syntax.bindings.size();
        sqlShapes=shapes(syntax);
        this.features=features(original,syntax,observed,diagnostic);
        this.resultColumns=new ResultColumns(verifiedColumns(original,result));
        this.driverKey=driverKey;
        identityExecutions=Math.min(executionLimit(original),executionLimit(result));
        this.generatedKeys=generatedKeys;
        this.status = status;
        this.diagnostic = diagnostic;
        this.subject=subject;
        this.valueFlow=valueFlow;
        this.inputYear=inputYear;
        this.offset = offset;
        this.candidate = candidate;
        this.edits = InputSnapshot.freeze(edits);
        this.closedRead=closedRead;
        independentRead=closedRead || isolatedProjection || diagnostic.isEmpty() && syntax!=null &&
                syntax.bindings.isEmpty() && original!=null && original.independentSelect() &&
                result!=null && result.independentSelect();
    }
}
