package io.utililabs.jsm.sql;

import io.utililabs.jsm.api.Limits;
import io.utililabs.jsm.source.TextEdit;
import io.utililabs.jsm.source.Span;
import java.math.BigDecimal;
import java.sql.JDBCType;
import java.time.temporal.TemporalAccessor;
import java.time.LocalDateTime;
import java.util.*;

/** Isolated JDBC admission for bounded, read-only queries over closed relations. */
public final class VerifiedRead {
    /** Local civil ordering only. Keys do not replace JDBC values or introduce a session time zone. */
    public static BigDecimal civilKey(TemporalAccessor value) {
        if (value==null) return null;
        if (value instanceof java.time.LocalDate) return BigDecimal.valueOf(((java.time.LocalDate)value).toEpochDay());
        if (value instanceof java.time.LocalTime) return BigDecimal.valueOf(((java.time.LocalTime)value).toNanoOfDay());
        if (!(value instanceof LocalDateTime)) throw new IllegalArgumentException("TEMPORAL_ORDER_TYPE_REQUIRED");
        LocalDateTime stamp=(LocalDateTime)value;
        return civilKey(stamp.toLocalDate()).multiply(BigDecimal.valueOf(86400000000000L))
                .add(civilKey(stamp.toLocalTime()));
    }

    // Read tuples from the source relation in declaration order. CTE column
    // lists can rename or swap names without moving the corresponding slots.
    private static RowBounds.Constants projectedRows(QueryContract graph,QueryContract.Node node,int depth) throws SqlProblem {
        if (node.recursive || node.relations.size()!=1 || node.grouping!=null || node.predicate!=null ||
                node.columns.size()>64) return null;
        QueryContract.Relation relation=node.relations.get(0);
        if (relation.lateral || relation.on!=null || relation.sourceQuery<0 ||
                relation.sourceQuery>=graph.nodes.size()) return null;
        QueryContract.Node input=graph.nodes.get(relation.sourceQuery);
        if (input.recursive || input.columns.size()!=relation.sourceColumns.size() || input.columns.size()>64) return null;
        int[] positions=new int[node.columns.size()];
        for (int i=0;i<positions.length;i++) {
            TypedValue value=node.columns.get(i).value;
            if (!(value instanceof Scalar)) return null;
            Scalar scalar=(Scalar)value;
            if (scalar.scopeDepth!=0 || scalar.field==null || scalar.type!=scalar.inputType) return null;
            int index=relation.sourceColumns.indexOf(scalar.field.name);
            if (index<0 || !scalar.type.sameDomain(input.columns.get(index).type())) return null;
            positions[i]=index;
        }
        RowBounds.Constants rows=literalRows(graph,input,depth+1,Collections.emptyMap(),Collections.emptyMap());
        if (rows==null) return null;
        rows=rows.selectPositions(positions,node.distinct);
        return rows==null || node.limit==null?rows:rows.limit(node.limit,node.ordering);
    }

    private static RowBounds.Constants literalRows(QueryContract graph,QueryContract.Node node,int depth,
                                                  Map<Integer,CharacterColumn> characters,Map<Integer,BinaryColumn> binaries) throws SqlProblem {
        if (depth>64) return null;
        if (node.resultRows==0) return new RowBounds.Constants();
        if (node.kind==QueryContract.Kind.BLOCK) {
            if (characters.isEmpty() && binaries.isEmpty() && !node.relations.isEmpty()) {
                RowBounds.Constants projected=projectedRows(graph,node,depth);
                if (projected!=null) return projected;
            }
            if (node.minimumRows!=node.resultRows) return null;
            List<BigDecimal> row=new ArrayList<>();
            for (QueryContract.Column column:node.columns) {
                BigDecimal value;
                if (column.nullability==TypedValue.Nullability.NULL_ONLY) value=null;
                else if (binaries.containsKey(row.size()+1)) {
                    if (!knownBinary(column.value) || column.nullability!=TypedValue.Nullability.NOT_NULL) return null;
                    value=binaries.get(row.size()+1).register(column.value);
                }
                else if (characters.containsKey(row.size()+1)) {
                    String text=column.value.knownText();
                    if (text==null || column.nullability!=TypedValue.Nullability.NOT_NULL) return null;
                    value=characters.get(row.size()+1).register(text);
                }
                else if (column.value instanceof KnownTemporal) value=civilKey(((KnownTemporal)column.value).temporal());
                else if (column.nullability==TypedValue.Nullability.NOT_NULL && column.type()!=null &&
                        column.type().temporal()) {
                    TemporalAccessor point=TemporalColumn.singleton(column);
                    if (point==null) return null;
                    value=civilKey(point);
                }
                else if (column.nullability==TypedValue.Nullability.NOT_NULL && column.range!=null &&
                        column.range.exact()!=null) value=column.range.exact();
                else return null;
                row.add(value==null?null:value.stripTrailingZeros());
            }
            return RowBounds.Constants.repeatedRow(row,node.resultRows);
        }
        if (node.kind!=QueryContract.Kind.GROUP && node.kind!=QueryContract.Kind.SET ||
                node.operands.size()!=node.operators.size()+1) return null;
        RowBounds.Constants rows=literalRows(graph,graph.nodes.get(node.operands.get(0)),depth+1,characters,binaries);
        for (int i=0;i<node.operators.size() && rows!=null;i++) {
            RowBounds.Constants right=literalRows(graph,graph.nodes.get(node.operands.get(i+1)),depth+1,characters,binaries);
            if (right==null) return null;
            rows=rows.combine(right,node.operators.get(i));
        }
        return rows==null || node.limit==null?rows:rows.limit(node.limit,node.ordering);
    }

    private final boolean temporalSet;
    public boolean hasExactTemporalSet() { return temporalSet; }

    public static final class TemporalColumn {
        public final JDBCType jdbcType;
        public final int scale;
        public final TemporalAccessor value;
        private final QueryContract.Column domain;

        public boolean matches(TemporalAccessor observed,boolean exactSet) {
            if (observed!=null) {
                int nanos=observed.isSupported(java.time.temporal.ChronoField.NANO_OF_SECOND)?
                        observed.get(java.time.temporal.ChronoField.NANO_OF_SECOND):0;
                for (int precision=9;precision>scale;precision--) {
                    if (nanos%10!=0) return false;
                    nanos/=10;
                }
            }
            // Set arms have distinct literal values. Their full tuples and
            // multiplicities are checked against the independent row evidence.
            if (exactSet) return true;
            if (domain==null) return Objects.equals(value,observed);
            if (observed==null) return domain.nullability!=TypedValue.Nullability.NOT_NULL;
            if (domain.nullability==TypedValue.Nullability.NULL_ONLY) return false;
            if (jdbcType==JDBCType.TIME) {
                if (!(observed instanceof java.time.LocalTime) || domain.times==null) return false;
                java.time.LocalTime time=(java.time.LocalTime)observed;
                return !time.isBefore(domain.times.first) && !time.isAfter(domain.times.last);
            }
            if (jdbcType==JDBCType.DATE?!(observed instanceof java.time.LocalDate):!(observed instanceof LocalDateTime))
                return false;
            java.time.LocalDate day=java.time.LocalDate.from(observed);
            MetadataInput.CivilRange range=domain.civilRange();
            return range!=null && !day.isBefore(range.min) && !day.isAfter(range.max);
        }
        private TemporalColumn(ClockValue clock,LocalDateTime fixedUtc,DialectProfile profile) throws SqlProblem {
            domain=null;
            jdbcType=JDBCType.TIMESTAMP;
            scale=clock.type().fractionDigits;
            // Derive the expected civil value from the external UTC fixture and
            // the actual declared session, independently of the lowering model.
            String zone=clock.sessionClock?profile.session.get("timezone"):"UTC";
            if (zone==null) throw new SqlProblem("JDBC_CONTROLLED_CLOCK_REQUIRED",clock.range.start);
            try {
                java.time.ZoneOffset offset="UTC".equalsIgnoreCase(zone)?java.time.ZoneOffset.UTC:
                        java.time.ZoneOffset.of(zone);
                LocalDateTime local=fixedUtc.atOffset(java.time.ZoneOffset.UTC).withOffsetSameInstant(offset).toLocalDateTime();
                if (local.getYear()<1000 || local.getYear()>9999)
                    throw new SqlProblem("JDBC_CONTROLLED_CLOCK_REQUIRED",clock.range.start);
                value=local;
            } catch (java.time.DateTimeException invalid) {
                throw new SqlProblem("JDBC_CONTROLLED_CLOCK_REQUIRED",clock.range.start);
            }
        }
        private static TemporalAccessor singleton(QueryContract.Column column) {
            if (column.type().family==SqlType.Family.TIME && column.times!=null &&
                    column.times.first.equals(column.times.last)) return column.times.first;
            MetadataInput.CivilRange range=column.civilRange();
            if (column.type().family==SqlType.Family.DATE && range!=null && range.min.equals(range.max))
                return range.min;
            return null;
        }

        private TemporalColumn(QueryContract.Column column) {
            TypedValue literal=column.value;
            domain=literal instanceof KnownTemporal?null:column;
            switch (column.type().family) {
                case DATE: jdbcType=JDBCType.DATE; break;
                case TIME: jdbcType=JDBCType.TIME; break;
                default: jdbcType=JDBCType.TIMESTAMP;
            }
            scale=literal.type().fractionDigits;
            value=literal instanceof KnownTemporal?((KnownTemporal)literal).temporal():singleton(column);
        }
    }
    public static final class BinaryColumn {
        private final byte[] expected;
        private BinaryColumn(TypedValue value) throws SqlProblem { expected=payload(value); }
        private static byte[] payload(TypedValue value) throws SqlProblem {
            if (value instanceof BinaryValue) return ((BinaryValue)value).bytes();
            Set<BinaryValue.Key> domain=value.binaryDomain();
            if (domain.size()!=1 || value.nullability()!=TypedValue.Nullability.NOT_NULL)
                throw new SqlProblem("BINARY_EXECUTION_INPUT_REQUIRED",0);
            return domain.iterator().next().copy();
        }
        // Compare bytes by content, including leading zeroes. The per-column key
        // only participates in the row multiset, never in SQL ordering.
        private final Map<java.nio.ByteBuffer,BigDecimal> identities=new HashMap<>();
        private BigDecimal register(TypedValue value) throws SqlProblem {
            java.nio.ByteBuffer key=java.nio.ByteBuffer.wrap(payload(value)).asReadOnlyBuffer();
            return identities.computeIfAbsent(key,k->BigDecimal.valueOf(identities.size()+1L));
        }
        public BigDecimal identity(java.nio.ByteBuffer actual) {
            return actual==null?null:identities.get(actual);
        }
        public boolean matches(byte[] actual) {
            return identities.isEmpty()?Arrays.equals(expected,actual):
                    actual==null || identities.containsKey(java.nio.ByteBuffer.wrap(actual));
        }
    }
    public static final class CharacterColumn {
        // Opaque per-column identities for exact UNION ALL copies. No numeric parsing or collation folding.
        private final Map<String,BigDecimal> identities=new HashMap<>();
        private BigDecimal register(String text) {
            return identities.computeIfAbsent(text,k->BigDecimal.valueOf(identities.size()+1L));
        }
        public BigDecimal identity(String text) { return text==null?null:identities.get(text); }
        public final JDBCType jdbcType;
        public final int length;
        private final String expected;
        private CharacterColumn(TypedValue value) {
            SqlType type=value.type();
            jdbcType=type.fixedWidth?JDBCType.CHAR:JDBCType.VARCHAR;
            length=type.length;
            expected=value.knownText();
        }
        public boolean matches(Object actual,String text) {
            if (!Objects.equals(actual,text)) return false;
            return identities.isEmpty()?Objects.equals(expected,text):text==null || identities.containsKey(text);
        }
    }
    public final String sourceSql, targetSql;
    public final DialectProfile from, to;
    public final List<Integer> orderColumns;
    public final Map<Integer,TemporalColumn> temporals;
    public final Map<Integer,BinaryColumn> binaries;
    public final Map<Integer,CharacterColumn> characters;
    public final int minRows,maxRows;
    public final List<ResultColumn> columns;
    private final List<OrderKey> ordering;
    private final RowBounds.Constants constants;
    private final transient List<BindContract> bindings;

    public void bind(java.sql.PreparedStatement statement) throws java.sql.SQLException {
        for (int i=0;i<bindings.size();i++) bind(bindings.get(i),statement,i+1);
    }

    private static boolean concrete(BindContract contract) {
        if (contract.jdbc==null) return false;
        switch (contract.jdbc) {
            case TINYINT: case SMALLINT: case INTEGER: case BIGINT: case DECIMAL:
                return contract.nullability==TypedValue.Nullability.NULL_ONLY ||
                        contract.nullability==TypedValue.Nullability.NOT_NULL && contract.range!=null && contract.range.exact()!=null;
            default: return false;
        }
    }

    private static void bind(BindContract contract,java.sql.PreparedStatement statement,int index) throws java.sql.SQLException {
        if (!concrete(contract)) throw new java.sql.SQLException("JDBC_BIND_VALUE_REQUIRED","07006");
        if (contract.nullability==TypedValue.Nullability.NULL_ONLY) {
            statement.setNull(index,contract.jdbc.getVendorTypeNumber());
            return;
        }
        BigDecimal value=contract.range.exact();
        switch (contract.jdbc) {
            case TINYINT: statement.setByte(index,value.byteValueExact()); break;
            case SMALLINT: statement.setShort(index,value.shortValueExact()); break;
            case INTEGER: statement.setInt(index,value.intValueExact()); break;
            case BIGINT: statement.setLong(index,value.longValueExact()); break;
            case DECIMAL: statement.setBigDecimal(index,value); break;
            default: throw new java.sql.SQLException("JDBC_BIND_TYPE_REQUIRED","07006");
        }
    }

    private static List<BindContract> fixture(List<BindContract> values,Limits limits) throws SqlProblem {
        if (values==null || values.isEmpty() || values.size()>Math.min(65535,io.utililabs.jsm.db.JdbcTestLimits.DEFAULT.bytes/128))
            throw new SqlProblem("JDBC_BIND_COUNT_REQUIRED",0);
        List<BindContract> copy=new ArrayList<>(values);
        for (BindContract contract:copy)
            if (contract==null || !concrete(contract)) throw new SqlProblem("JDBC_BIND_VALUE_REQUIRED",0);
        return Collections.unmodifiableList(copy);
    }

    /** A single immutable physical row, supplied by the fixture owner, never inferred from the plan. */
    public static VerifiedRead prepareBound(String sql,DialectProfile from,DialectProfile to,Limits limits,
                                            List<BindContract> values) throws SqlProblem {
        List<BindContract> bindings=fixture(values,limits);
        SqlPlan plan=new SqlEngine(SchemaCatalog.empty(),SchemaCatalog.empty(),limits).planBindings(sql,from,to,bindings,false);
        if (!plan.diagnostic.isEmpty()) throw new SqlProblem(plan.diagnostic,plan.offset);
        return check(sql,plan.candidate,plan.edits,from,to,limits,bindings);
    }

    public int firstOrderViolation(List<List<BigDecimal>> groups) {
        for (int i=1;i<groups.size();i++) {
            for (int j=0;j<ordering.size();j++) {
                BigDecimal previous=groups.get(i-1).get(j),current=groups.get(i).get(j);
                OrderKey key=ordering.get(j);
                if (previous==null && current==null) continue;
                if (previous==null || current==null) {
                    if (key.nulls==OrderKey.Nulls.IRRELEVANT || (previous==null)!=(key.nulls==OrderKey.Nulls.FIRST))
                        return i+1;
                    break;
                }
                int comparison=previous.compareTo(current);
                if (comparison==0) continue;
                if ((comparison<0)!=key.ascending) return i+1;
                break;
            }
        }
        return 0;
    }

    public static final class ExpectedRows {
        private final Map<List<BigDecimal>,Integer> remaining;
        private ExpectedRows(RowBounds.Constants constants) { remaining=constants.counts(); }
        public boolean consume(List<BigDecimal> values,int copies) {
            List<BigDecimal> key=new ArrayList<>(values.size());
            for (BigDecimal n:values) key.add(n==null?null:n.stripTrailingZeros());
            int count=remaining.getOrDefault(key,0);
            if (copies<=0 || count<copies) return false;
            if (count==copies) remaining.remove(key);
            else remaining.put(key,count-copies);
            return true;
        }
        public boolean complete() { return remaining.isEmpty(); }
    }

    public Optional<ExpectedRows> expectedRows() {
        return constants==null?Optional.empty():Optional.of(new ExpectedRows(constants));
    }

    /** The source projection remains an independent constraint even if both drivers agree. */
    public static final class ResultColumn {
        private final String label;
        private final SqlType numeric;
        private final BigDecimal constant;
        private final NumericRange range;
        private final TypedValue.Nullability nullability;
        private ResultColumn(QueryContract.Column column,Dialect source) {
            label=column.label;
            SqlType type=column.value.type();
            numeric=type!=null && type.knownNumericDomain(source)?type:null;
            nullability=column.nullability;
            range=column.numericRange();
            constant=numeric!=null && column.rowConstant?column.value.knownNumber():null;
        }
        public boolean matchesMetadata(String name,int jdbc,int precision,int scale) {
            if (label==null || !label.equals(name)) return false;
            if (numeric==null) return true;
            if (!numeric.matchesNumericJdbc(jdbc)) return false;
            return numeric.integer!=null?scale==0:Integer.valueOf(precision).equals(numeric.precision) &&
                    Integer.valueOf(scale).equals(numeric.scale);
        }
        public boolean matchesValue(boolean sqlNull,BigDecimal number) {
            if (sqlNull) return nullability!=TypedValue.Nullability.NOT_NULL && constant==null;
            if (nullability==TypedValue.Nullability.NULL_ONLY) return false;
            if (numeric==null) return true;
            if (number==null || constant!=null && constant.compareTo(number)!=0) return false;
            if (range!=null && (number.compareTo(range.min)<0 || number.compareTo(range.max)>0 ||
                    number.stripTrailingZeros().scale()>range.scale)) return false;
            if (numeric.integer!=null)
                return number.scale()==0 && numeric.integer.contains(number.toBigIntegerExact());
            return numeric.precision!=null && numeric.scale!=null &&
                    number.scale()==numeric.scale && number.precision()<=numeric.precision;
        }
    }
    public final int maxRecursionRows;
    private final transient List<List<String>> fixtureRows;

    /** Independently authored JDBC display rows. A missing fixture differs from an expected empty result. */
    public VerifiedRead withExpectedRows(List<List<String>> rows,int byteLimit) throws SqlProblem {
        if (rows==null || rows.size()>maxRows || rows.size()<minRows)
            throw new SqlProblem("JDBC_EXPECTED_ROW_COUNT_REQUIRED",0);
        long remaining=byteLimit;
        List<List<String>> copy=new ArrayList<>();
        for (List<String> row:rows) {
            if (row==null || row.size()!=columns.size()) throw new SqlProblem("JDBC_EXPECTED_COLUMN_COUNT_REQUIRED",0);
            remaining-=128+192L*row.size();
            for (String value:row) if (value!=null) remaining-=2L*value.length();
            if (remaining<0) throw new SqlProblem("JDBC_RESULT_LIMIT",0);
            copy.add(Collections.unmodifiableList(new ArrayList<>(row)));
        }
        return new VerifiedRead(this,Collections.unmodifiableList(copy));
    }

    private VerifiedRead(VerifiedRead query,List<List<String>> rows) {
        sourceSql=query.sourceSql; targetSql=query.targetSql; from=query.from; to=query.to;
        orderColumns=query.orderColumns; ordering=query.ordering; columns=query.columns;
        temporals=query.temporals; binaries=query.binaries; characters=query.characters;
        minRows=query.minRows; maxRows=query.maxRows; maxRecursionRows=query.maxRecursionRows;
        bindings=query.bindings; constants=query.constants;
        temporalSet=query.temporalSet;
        fixtureRows=rows;
    }

    public Optional<List<List<String>>> fixtureRows() { return Optional.ofNullable(fixtureRows); }
    private VerifiedRead(String original,String candidate,DialectProfile from,DialectProfile to,List<Integer> orderColumns,
                         Map<Integer,TemporalColumn> temporals,Map<Integer,BinaryColumn> binaries,
                         Map<Integer,CharacterColumn> characters,int maxRows,int maxRecursionRows,QueryContract.Node root,
                         List<BindContract> bindings,RowBounds.Constants evidence) {
        this.bindings=bindings;
        fixtureRows=null;
        sourceSql=original; targetSql=candidate; this.from=from; this.to=to;
        this.orderColumns=Collections.unmodifiableList(orderColumns); this.maxRows=maxRows;
        this.temporals=Collections.unmodifiableMap(temporals);
        this.binaries=Collections.unmodifiableMap(binaries);
        this.characters=Collections.unmodifiableMap(characters);
        this.maxRecursionRows=maxRecursionRows;
        minRows=Math.toIntExact(root.minimumRows);
        ordering=Collections.unmodifiableList(new ArrayList<>(root.ordering));
        constants=evidence;
        temporalSet=!temporals.isEmpty() && root.kind!=QueryContract.Kind.BLOCK && evidence!=null;
        List<ResultColumn> projection=new ArrayList<>(root.columns.size());
        for (QueryContract.Column column:root.columns) projection.add(new ResultColumn(column,from.dialect));
        columns=Collections.unmodifiableList(projection);
    }
    public static VerifiedRead prepare(String original,DialectProfile from,DialectProfile to) throws SqlProblem {
        return prepare(original,from,to,Limits.builder().build());
    }
    public static VerifiedRead prepare(String original,DialectProfile from,DialectProfile to,Limits limits) throws SqlProblem {
        return prepare(original,from,to,limits,io.utililabs.jsm.db.JdbcTestLimits.DEFAULT.rows);
    }

    public static VerifiedRead prepare(String original,DialectProfile from,DialectProfile to,Limits limits,int maxRows) throws SqlProblem {
        SchemaCatalog empty=SchemaCatalog.empty();
        SqlPlan plan=new SqlEngine(empty,empty,limits).plan(original,from,to);
        if (!plan.diagnostic.isEmpty()) throw new SqlProblem(plan.diagnostic,plan.offset);
        return check(original,plan.candidate,plan.edits,from,to,limits,Collections.emptyList(),null,maxRows);
    }

    /** Admit the exact candidate from a replayed plan, without planning a second conversion. */
    public static VerifiedRead admit(String original,String candidate,List<TextEdit> edits,
                                     DialectProfile from,DialectProfile to,Limits limits) throws SqlProblem {
        return check(original,candidate,edits,from,to,limits,Collections.emptyList());
    }

    /** Render only lexer-owned bind tokens. Supplied data never becomes part of SQL. */
    public static VerifiedRead admitNamed(String original,String candidate,List<TextEdit> edits,
                                          DialectProfile from,DialectProfile to,Limits limits,ParameterStyle style,
                                          Map<String,String> row) throws SqlProblem {
        if (row==null) throw new SqlProblem("JDBC_BIND_DATASET_REQUIRED",0);
        return namedRows(original,candidate,edits,from,to,limits,style,Collections.singletonList(row)).get(0);
    }

    /** Share marker resolution and patch coordinates while retaining per-execution result proofs. */
    public static final class NamedRows {
        private final String source,target;
        private final List<TextEdit> edits;
        private final DialectProfile from,to;
        private final Limits limits;
        private final transient List<List<BindContract>> values;
        private NamedRows(String source,String target,List<TextEdit> edits,DialectProfile from,DialectProfile to,
                          Limits limits,List<List<BindContract>> values) {
            this.source=source; this.target=target; this.edits=edits;
            this.from=from; this.to=to; this.limits=limits; this.values=values;
        }
        public VerifiedRead get(int index) throws SqlProblem { return get(index,null); }
        public VerifiedRead get(int index,LocalDateTime fixedUtc) throws SqlProblem {
            if (index<0 || index>=values.size()) throw new SqlProblem("JDBC_BIND_COUNT_REQUIRED",0);
            return check(source,target,edits,from,to,limits,values.get(index),fixedUtc);
        }
    }

    public static NamedRows namedRows(String original,String candidate,List<TextEdit> edits,
                                      DialectProfile from,DialectProfile to,Limits limits,ParameterStyle style,
                                      List<Map<String,String>> rows) throws SqlProblem {
        if (style==null || rows==null || rows.isEmpty() || rows.size()>256)
            throw new SqlProblem("JDBC_BIND_DATASET_REQUIRED",0);
        SqlSyntax a=new SqlSyntax(original,from,limits,Collections.emptyList(),false,false,style);
        SqlSyntax b=new SqlSyntax(candidate,to,limits,Collections.emptyList(),false,false,style);
        a.verifyBindings(b);
        Set<String> used=new HashSet<>();
        List<List<BindContract>> values=new ArrayList<>(rows.size());
        for (Map<String,String> row:rows) {
            if (row==null || row.isEmpty()) throw new SqlProblem("JDBC_BIND_DATASET_REQUIRED",0);
            values.add(new ArrayList<>());
        }
        List<TextEdit> local=new ArrayList<>(edits);
        local.sort(TextEdit.ORDER);
        int i=0,removed=0;
        for (Token marker:a.tokens) if (marker.kind==Token.Kind.CUSTOM_BIND) {
            String name=style.key(marker,original);
            if (values.get(0).size()>=Math.min(65535,io.utililabs.jsm.db.JdbcTestLimits.DEFAULT.bytes/128)/rows.size())
                throw new SqlProblem("JDBC_BIND_COUNT_REQUIRED",marker.span.start);
            used.add(name);
            JDBCType type=style.type(marker,original);
            for (int n=0;n<rows.size();n++) {
                Map<String,String> row=rows.get(n);
                if (!row.containsKey(name)) throw new SqlProblem("JDBC_BIND_NAME_REQUIRED",marker.span.start);
                values.get(n).add(fixtureValue(type,row.get(name),marker.span.start));
            }
            while (i<local.size() && local.get(i).range.end<=marker.span.start) {
                shift(local,i++,removed);
            }
            if (i<local.size() && local.get(i).range.start<marker.span.end)
                throw new SqlProblem("JDBC_CANDIDATE_CONTRACT_CHANGED",marker.span.start);
            removed+=marker.span.end-marker.span.start-1;
        }
        for (int n=0;n<rows.size();n++) {
            if (!used.equals(rows.get(n).keySet())) throw new SqlProblem("JDBC_BIND_NAME_REQUIRED",0);
            values.set(n,fixture(values.get(n),limits));
        }
        while (i<local.size()) shift(local,i++,removed);
        return new NamedRows(render(a),render(b),local,from,to,limits,values);
    }

    private static void shift(List<TextEdit> edits,int index,int offset) throws SqlProblem {
        TextEdit edit=edits.get(index);
        if (edit.range.start<offset) throw new SqlProblem("JDBC_CANDIDATE_CONTRACT_CHANGED",0);
        edits.set(index,edit.remap(new Span(edit.range.start-offset,edit.range.end-offset),edit.original,edit.replacement));
    }

    private static String render(SqlSyntax syntax) throws SqlProblem {
        StringBuilder sql=new StringBuilder();
        int last=0;
        for (Token token:syntax.tokens) {
            if (token.kind==Token.Kind.CUSTOM_BIND) {
                sql.append(syntax.sql,last,token.span.start).append('?');
                last=token.span.end;
            } else if (token.kind==Token.Kind.EXECUTABLE_BOUNDARY || token.kind==Token.Kind.EXECUTABLE_COMMENT)
                throw new SqlProblem("JDBC_COMMENT_PROFILE_REQUIRED",token.span.start);
        }
        return sql.append(syntax.sql,last,syntax.sql.length()).toString();
    }

    private static BindContract fixtureValue(JDBCType type,String text,int at) throws SqlProblem {
        if (text==null) return BindContract.sqlNull(type);
        if (text.length()>40 || !text.matches("[+-]?[0-9]+([.][0-9]+)?"))
            throw new SqlProblem("JDBC_BIND_VALUE_REQUIRED",at);
        try {
            BigDecimal value=new BigDecimal(text);
            return type==JDBCType.DECIMAL?BindContract.decimal(value):BindContract.integer(type,value);
        } catch (IllegalArgumentException invalid) { throw new SqlProblem("JDBC_BIND_VALUE_REQUIRED",at); }
    }

    public static VerifiedRead admitBound(String original,String candidate,List<TextEdit> edits,
                                          DialectProfile from,DialectProfile to,Limits limits,
                                          List<BindContract> values) throws SqlProblem {
        return check(original,candidate,edits,from,to,limits,fixture(values,limits));
    }

    private static VerifiedRead check(String original,String candidate,List<TextEdit> edits,DialectProfile from,
                                      DialectProfile to,Limits limits,List<BindContract> bindings) throws SqlProblem {
        return check(original,candidate,edits,from,to,limits,bindings,null);
    }

    public static VerifiedRead admitAt(String original,String candidate,List<TextEdit> edits,
                                       DialectProfile from,DialectProfile to,Limits limits,LocalDateTime fixedUtc) throws SqlProblem {
        return check(original,candidate,edits,from,to,limits,Collections.emptyList(),fixedUtc);
    }

    private static VerifiedRead check(String original,String candidate,List<TextEdit> edits,DialectProfile from,
                                      DialectProfile to,Limits limits,List<BindContract> bindings,LocalDateTime fixedUtc) throws SqlProblem {
        return check(original,candidate,edits,from,to,limits,bindings,fixedUtc,io.utililabs.jsm.db.JdbcTestLimits.DEFAULT.rows);
    }

    private static VerifiedRead check(String original,String candidate,List<TextEdit> edits,DialectProfile from,
                                      DialectProfile to,Limits limits,List<BindContract> bindings,LocalDateTime fixedUtc,int maxRows) throws SqlProblem {
        SchemaCatalog empty=SchemaCatalog.empty();
        SqlSyntax source=readSyntax(original,from,limits,bindings);
        QueryContract expected=QueryReader.read(source,to.dialect,empty);
        ensureRead(expected,source,fixedUtc);
        DialectGrammar.validate(source,expected);
        SqlSyntax target=readSyntax(candidate,to,limits,bindings);
        QueryContract verified;
        try { verified=SqlVerifier.verify(source,expected,target,empty,edits); }
        catch (SqlProblem mismatch) { throw new SqlProblem("JDBC_CANDIDATE_CONTRACT_CHANGED",mismatch.offset); }
        ensureRead(verified,target,fixedUtc);
        List<Integer> ordering=new ArrayList<>();
        Map<Integer,TemporalColumn> temporal=new LinkedHashMap<>();
        Map<Integer,BinaryColumn> binary=new LinkedHashMap<>();
        Map<Integer,CharacterColumn> character=new LinkedHashMap<>();
        QueryContract.Node root=expected.nodes.get(0);
        QueryContract.Node targetRoot=verified.nodes.get(0);
        if (root.columns.size()!=targetRoot.columns.size()) throw new SqlProblem("JDBC_RESULT_TYPE_REQUIRED",0);
        for (OrderKey key:root.ordering) ordering.add(key.column);
        for (int i=0;i<root.columns.size();i++) {
            TypedValue value=root.columns.get(i).value;
            if (value instanceof ClockValue) {
                TypedValue other=targetRoot.columns.get(i).value;
                if (!(other instanceof ClockValue)) throw new SqlProblem("CLOCK_EVALUATION_MISMATCH",0);
                TemporalColumn left=new TemporalColumn((ClockValue)value,fixedUtc,from);
                TemporalColumn right=new TemporalColumn((ClockValue)other,fixedUtc,to);
                if (left.scale!=right.scale || !left.value.equals(right.value))
                    throw new SqlProblem("CLOCK_EVALUATION_MISMATCH",((ClockValue)value).range.start);
                temporal.put(i+1,left);
            }
            else if (value.type()!=null && value.type().temporal())
                temporal.put(i+1,new TemporalColumn(root.columns.get(i)));
            if (knownBinary(value)) binary.put(i+1,new BinaryColumn(value));
            if (knownCharacter(value)) character.put(i+1,new CharacterColumn(value));
        }
        int bound=Math.max(rowBound(expected,maxRows),rowBound(verified,maxRows));
        int recursion=expected.nodes.stream().filter(node->node.recursion!=null).mapToInt(node->node.recursion.rows).max().orElse(0);
        if (root.minimumRows>bound) throw new SqlProblem("QUERY_CARDINALITY_CHANGED",0);
        RowBounds.Constants evidence=RowBounds.Constants.read(root);
        if (root.kind==QueryContract.Kind.BLOCK && !temporal.isEmpty() && character.isEmpty() && binary.isEmpty()) {
            RowBounds.Constants left=projectedRows(expected,root,0);
            RowBounds.Constants right=projectedRows(verified,targetRoot,0);
            if (left!=null || right!=null) {
                if (left==null || right==null || !left.sameRows(right))
                    throw new SqlProblem("JDBC_LITERAL_SET_CHANGED",0);
                evidence=left;
            }
        }
        if ((!temporal.isEmpty() || !character.isEmpty() || !binary.isEmpty()) && root.kind!=QueryContract.Kind.BLOCK) {
            evidence=literalRows(expected,root,0,character,binary);
            RowBounds.Constants actual=literalRows(verified,verified.nodes.get(0),0,character,binary);
            if (evidence==null || actual==null) throw new SqlProblem("JDBC_LITERAL_SET_EVIDENCE_REQUIRED",0);
            if (!evidence.sameRows(actual)) throw new SqlProblem("JDBC_LITERAL_SET_CHANGED",0);
        }
        return new VerifiedRead(original,candidate,from,to,ordering,temporal,binary,character,bound,recursion,root,bindings,evidence);
    }

    private static SqlSyntax readSyntax(String text,DialectProfile profile,Limits limits,List<BindContract> bindings) throws SqlProblem {
        SqlSyntax parsed=bindings.isEmpty()?new SqlSyntax(text,profile,limits):
                new SqlSyntax(text,profile,limits,bindings,false,false,true,null,null);
        if (parsed.ast==null) throw new SqlProblem("EMPTY_QUERY",0);
        if (!(parsed.ast instanceof net.sf.jsqlparser.statement.select.Select))
            throw new SqlProblem("JDBC_READ_STATEMENT_REQUIRED",0);
        // Proxies and drivers may process comments before the server.
        for (Token token:parsed.tokens)
            if (token.kind==Token.Kind.COMMENT || token.kind==Token.Kind.EXECUTABLE_COMMENT)
                throw new SqlProblem("JDBC_COMMENT_PROFILE_REQUIRED",token.span.start);
        return parsed;
    }

    private static void ensureRead(QueryContract graph,SqlSyntax syntax,LocalDateTime fixedUtc) throws SqlProblem {
        if (graph==null || graph.nodes.isEmpty()) throw new SqlProblem("JDBC_RESULT_TYPE_REQUIRED",0);
        if (!graph.clocks.isEmpty()) {
            QueryContract.Node root=graph.nodes.get(0);
            Set<TypedValue> projected=Collections.newSetFromMap(new IdentityHashMap<TypedValue,Boolean>());
            for (QueryContract.Column column:root.columns) projected.add(column.value);
            for (ClockValue clock:graph.clocks) {
                if (fixedUtc==null || !clock.statementTime() || !syntax.profile.statementClockConfirmed ||
                        root.minimumRows<1 || !projected.contains(clock))
                    throw new SqlProblem("JDBC_CONTROLLED_CLOCK_REQUIRED",clock.range.start);
                int unit=1;
                for (int n=clock.type().fractionDigits;n<9;n++) unit*=10;
                if (fixedUtc.getNano()%unit!=0) throw new SqlProblem("CLOCK_PRECISION_REQUIRED",clock.range.start);
            }
        }
        if (!graph.sequenceCalls.isEmpty()) throw new SqlProblem("JDBC_SEQUENCE_SIDE_EFFECT",0);
        if (!graph.mappedFunctions.isEmpty()) throw new SqlProblem("JDBC_EXTERNAL_FUNCTION_REQUIRED",0);
        for (QueryContract.Column col:graph.nodes.get(0).columns) {
            SqlType type=col.value.type();
            boolean numeric=type!=null && type.knownNumericDomain(syntax.dialect);
            boolean temporal=type!=null && type.temporal() && type.fractionDigits!=null &&
                    type.fractionDigits>=0 && type.fractionDigits<=9 && type.zone==SqlType.Zone.NONE &&
                    (col.value instanceof KnownTemporal || col.value instanceof ClockValue ||
                            col.nullability!=TypedValue.Nullability.UNKNOWN && col.provenCivilInput()) &&
                    !(type.family==SqlType.Family.TIMESTAMP && type.nativeName.equals("DATE"));
            if (!numeric && !temporal && !knownCharacter(col.value) && !knownBinary(col.value))
                throw new SqlProblem("JDBC_RESULT_TYPE_REQUIRED",col.labelOffset(graph.nodes.get(0).sourceStart));
        }
    }

    private static boolean knownBinary(TypedValue value) {
        return value instanceof BinaryValue || value.type()!=null && value.type().decodedBinary() &&
                value.nullability()==TypedValue.Nullability.NOT_NULL && value.binaryDomain().size()==1;
    }

    private static boolean knownCharacter(TypedValue value) {
        SqlType type=value.type();
        return type!=null && type.family==SqlType.Family.CHARACTER && type.length!=null &&
                (value.knownText()!=null || value.nullability()==TypedValue.Nullability.NULL_ONLY);
    }

    private static int rowBound(QueryContract graph,int maxRows) throws SqlProblem {
        for (QueryContract.Node node:graph.completed) {
            if (node.inputRows==RowBounds.UNKNOWN) throw new SqlProblem("JDBC_CLOSED_RELATION_REQUIRED",0);
            long rows=Math.max(node.inputRows,RowBounds.grouped(node));
            if (rows>maxRows || rows>io.utililabs.jsm.db.JdbcTestLimits.DEFAULT.bytes/(128+192L*node.columns.size()))
                throw new SqlProblem("JDBC_RESULT_LIMIT",0);
        }
        return (int)graph.nodes.get(0).resultRows;
    }
}
