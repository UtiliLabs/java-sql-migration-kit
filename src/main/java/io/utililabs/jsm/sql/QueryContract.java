package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.*;

/** Query graph and proved token roles. Node ordinals are local to one statement. */
final class QueryContract {
    private final transient SqlSyntax input;

    // Paths run from the innermost consumer to its enclosing argument.
    // Equal runtime values do not make two physical slots interchangeable.
    enum ArgumentRole {
        INTERVAL_AMOUNT, INTERVAL_BASE, DIFFERENCE_START, DIFFERENCE_END, TEMPORAL_FIELD, TEMPORAL_TRUNCATION,
        NULLIF_INPUT, NULLIF_EXCLUDED, EXTREME_INPUT,
        DIVIDEND, DIVISOR, ROUNDING_INPUT, DATE_INPUT_TEXT, TIME_OUTPUT_VALUE, NUMBER_OUTPUT_VALUE,
        SLICE_POSITION, SLICE_LENGTH, PAD_WIDTH, REPEAT_COUNT, SEARCH_POSITION, ROUNDING_SCALE, POWER_BASE, POWER_EXPONENT,
        AGGREGATE_INPUT, AGGREGATE_FILTER, AGGREGATE_SEPARATOR, WINDOW_INPUT, WINDOW_DEFAULT,
        JSON_DOCUMENT, JSON_PATH, BINARY_INPUT, DATE_INPUT_MASK, TIME_OUTPUT_MASK, NUMBER_OUTPUT_MASK,
        CONCAT_INPUT, REPEAT_INPUT, REPLACE_INPUT,
        BETWEEN_INPUT, BETWEEN_LOWER, BETWEEN_UPPER, IN_INPUT, IN_MEMBER,
        CASE_SELECTOR, CASE_WHEN, CASE_THEN, CASE_ELSE, FALLBACK_INPUT, ROUTINE_INPUT, ABSOLUTE_INPUT,
        SLICE_INPUT, PAD_INPUT, LIKE_INPUT, LIKE_PATTERN, REPLACE_FIND, REPLACE_WITH, SEARCH_DATA, SEARCH_NEEDLE, PAD_FILL, JOIN_SEPARATOR
    }
    private final Map<Integer,List<String>> argumentRoles=new LinkedHashMap<>();
    private final Map<Integer,List<String>> consumers=new LinkedHashMap<>();
    private int cellOrdinal;

    void consumer(Node.Site site,int owner,int start,int end) {
        if (input.bindings.isEmpty() || site==Node.Site.SOURCES || site==Node.Site.GROUPS) return;
        // VALUES and SELECT ... UNION ALL are alternative spellings of the
        // same ordered insert cells. Count literal cells as well as parameters.
        boolean cell=site==Node.Site.PROJECTION || site==Node.Site.INSERT_VALUE;
        if (cell) cellOrdinal++;
        if (end<=start) return;
        String path=null;
        for (int slot=input.firstBindingAtOrAfter(start);slot<=input.bindings.size();slot++) {
            if (input.bindOffset(slot)>=end) break;
            if (path==null) path=cell && input.ast instanceof net.sf.jsqlparser.statement.insert.Insert?
                    "CELL["+cellOrdinal+"]":site.name()+"["+(owner+1)+"]";
            consumers.computeIfAbsent(slot,key->new ArrayList<>(2)).add(path);
        }
    }

    private void verifySlots(Map<Integer,List<String>> before,Map<Integer,List<String>> after,String kind)
            throws SqlProblem {
        if (before.equals(after)) return;
        for (int slot=1;slot<=input.bindings.size();slot++)
            if (!Objects.equals(before.get(slot),after.get(slot)))
                throw new SqlProblem("BIND_CONTRACT_CHANGED",input.bindOffset(slot),kind,
                        "BIND["+slot+"] "+before.getOrDefault(slot,Collections.emptyList())+
                        " → "+after.getOrDefault(slot,Collections.emptyList()));
        throw new SqlProblem("BIND_CONTRACT_CHANGED",input.sql.length());
    }

    void arguments(int start,int end,ArgumentRole role) throws SqlProblem {
        arguments(start,end,role,0);
    }

    void arguments(int start,int end,ArgumentRole role,int position) throws SqlProblem {
        if (input.bindings.isEmpty() || start==end) return;
        if (start<0 || end<start || end>input.sql.length()) throw new SqlProblem("BIND_ARGUMENT_RANGE_INVALID",0);
        String path=position==0?role.name():role.name()+"["+position+"]";
        for (int slot=input.firstBindingAtOrAfter(start);slot<=input.bindings.size();slot++) {
            int at=input.bindOffset(slot);
            if (at>=end) break;
            recordArgument(slot,path,at);
        }
    }

    void argument(int ordinal,ArgumentRole role,int at) throws SqlProblem {
        recordArgument(ordinal,role.name(),at);
    }

    private void recordArgument(int ordinal,String role,int at) throws SqlProblem {
        if (ordinal<1 || ordinal>input.bindings.size()) throw new SqlProblem("BIND_CONTRACT_CHANGED",at);
        argumentRoles.computeIfAbsent(ordinal,key->new ArrayList<>(2)).add(role);
    }

    private final Dialect destination;

    private final transient SchemaCatalog analyzedCatalog;
    private transient boolean grammarValidated;
    private transient Map<SqlPlan.Feature,Integer> operations;

    // Freeze after binding, before either profile is checked. A separately
    // parsed candidate computes its own operations and physical offsets.
    Map<SqlPlan.Feature,Integer> operations() {
        if (operations==null) operations=DialectGrammar.operations(this);
        return operations;
    }

    void requireGrammar() throws SqlProblem {
        if (grammarValidated) return;
        DialectGrammar.validate(input,this);
        grammarValidated=true;
    }

    final boolean argumentProjection;

    QueryContract(SqlSyntax input,Dialect destination,SchemaCatalog analyzedCatalog,boolean argumentProjection) {
        this.argumentProjection=argumentProjection;
        this.input=input;
        this.destination=destination;
        this.analyzedCatalog=analyzedCatalog;
    }

    // Reused target trees must resolve ownership against their own catalog,
    // never against a later caller's search path or a converter decision.
    boolean requiresQualification(List<String> identity) {
        return analyzedCatalog.requiresQualification(identity);
    }

    boolean analyzedFor(DialectProfile target) {
        return analyzedFor(target,target);
    }

    boolean analyzedFor(DialectProfile target,DialectProfile counterpart) {
        return target!=null && destination==target.dialect && input.matchesCounterpart(counterpart);
    }

    boolean hasParameters() { return !input.bindings.isEmpty(); }

    boolean describes(SqlSyntax syntax) { return input.sameInput(syntax); }

    // Identical text and binding evidence are allowed. A second reader over
    // the original live AST is not an independent target parse.
    boolean sharesParse(QueryContract other) {
        return this==other || input==other.input || input.ast!=null && input.ast==other.input.ast;
    }

    enum SetKind {
        UNION, UNION_ALL, INTERSECT, INTERSECT_ALL, DIFFERENCE, DIFFERENCE_ALL;

        boolean preservesConstraint(boolean left,boolean right) {
            return difference()?left:intersection()?left || right:left && right;
        }
        boolean intersection() { return this==INTERSECT || this==INTERSECT_ALL; }
        boolean difference() { return this==DIFFERENCE || this==DIFFERENCE_ALL; }
        boolean removesDuplicates() { return this==UNION || this==INTERSECT || this==DIFFERENCE; }
    }
    enum Kind { BLOCK, GROUP, SET, RECURSIVE }
    enum JoinKind { FROM, INNER, LEFT, RIGHT, FULL, CROSS }

    static final class Relation {
        final List<String> identity;
        final String localName;
        final int sourceQuery,groupStart,aliasColumnCount;
        final Span aliasTail;
        boolean partialAliases() { return aliasColumnCount>0 && aliasColumnCount<sourceColumns.size(); }
        final boolean lateral,atMostOne;
        final JoinKind kind;
        final Condition on;
        final Span aliasAs;
        final int sourceStart;
        final Map<String,String> keyAliases;
        final List<String> sourceColumns;
        String keyName(String name) { return keyAliases.getOrDefault(name,name); }
        final List<Set<String>> candidateKeys;
        final Map<Set<String>,Set<String>> nullableKeys;
        Relation(List<String> identity,String localName,int sourceQuery,JoinKind kind,Condition on,Span aliasAs,List<Set<String>> candidateKeys,
                 Map<Set<String>,Set<String>> nullableKeys,boolean lateral,boolean atMostOne,int sourceStart,Map<String,String> keyAliases,
                 Collection<String> sourceColumns,int groupStart,int aliasColumnCount,Span aliasTail) {
            this.aliasTail=aliasTail;
            this.aliasColumnCount=aliasColumnCount;
            this.groupStart=groupStart;
            this.sourceColumns=Collections.unmodifiableList(new ArrayList<>(sourceColumns));
            this.keyAliases=keyAliases;
            this.nullableKeys=nullableKeys;
            this.sourceStart=sourceStart;
            this.identity=identity; this.localName=localName; this.sourceQuery=sourceQuery;
            this.kind=kind; this.on=on; this.aliasAs=aliasAs;
            this.candidateKeys=candidateKeys;
            this.lateral=lateral;
            this.atMostOne=atMostOne;
        }
        void verify(Relation other,int ordinal,String code) throws SqlProblem {
            String role="RELATION "+ordinal;
            if (other==null) throw new SqlProblem(code,sourceStart,"MISSING",role+" MISSING");
            if (kind!=other.kind) throw new SqlProblem(code,sourceStart,"JOIN",role+" "+kind+" → "+other.kind);
            Condition.Difference condition=Condition.difference(on,other.on);
            if (condition!=null) throw new SqlProblem(code,condition.offset(sourceStart),"ON",role+" ON "+condition.description);
            String reason;
            if (!identity.equals(other.identity)) reason="IDENTITY";
            else if (!Objects.equals(localName,other.localName)) reason="ALIAS";
            else if (groupStart!=other.groupStart) reason="JOIN_GROUP";
            else if (aliasColumnCount!=other.aliasColumnCount &&
                    !(partialAliases() && other.aliasColumnCount==sourceColumns.size())) reason="ALIAS_COLUMNS";
            else if (sourceQuery!=other.sourceQuery) reason="SOURCE_QUERY";
            else if (!sourceColumns.equals(other.sourceColumns)) {
                int i=0;
                while (i<sourceColumns.size() && i<other.sourceColumns.size() &&
                        Objects.equals(sourceColumns.get(i),other.sourceColumns.get(i))) i++;
                throw new SqlProblem(code,sourceStart,"COLUMN_ORDER",role+" COLUMN["+(i+1)+"]");
            } else if (!keyAliases.equals(other.keyAliases)) reason="KEY_MAPPING";
            else if (atMostOne!=other.atMostOne) reason="CARDINALITY";
            else if (lateral!=other.lateral) reason="CORRELATION";
            else return;
            throw new SqlProblem(code,sourceStart,reason,role+" "+reason);
        }
    }
    static final class Column implements TypedValue {
        private final boolean printable;
        @Override public boolean printableKey() { return printable; }
        final TypedValue value;
        final String label;
        final Span labelSpan;
        int labelOffset(int fallback) { return labelSpan==null?fallback:labelSpan.start; }
        final TypedValue.Nullability nullability;
        final boolean rowConstant;
        final NumericRange range;
        final boolean finite;
        Column(TypedValue value,String label,Span span) {
            this(value,label,span,value.nullability(),value instanceof Scalar && ((Scalar)value).constant());
        }
        Column(TypedValue value,String label,Span span,TypedValue.Nullability nullability,boolean rowConstant) {
            this(value,label,span,nullability,rowConstant,NumericRange.projected(value));
        }
        Column(TypedValue value,String label,Span span,TypedValue.Nullability nullability,boolean rowConstant,NumericRange range) {
            this(value,label,span,nullability,rowConstant,range,value.excludesEmptyText(),value.civilRange());
        }
        final boolean binaryOrder;
        @Override public String domainEvidence() {
            String domain=TypedValue.super.domainEvidence();
            if (!(value instanceof SubqueryValue)) return domain;
            return domain+" SCALAR "+((SubqueryValue)value).cardinality.name();
        }
        @Override public boolean portableBinaryOrder() { return binaryOrder; }
        private final TextBounds lengths;
        private final String exactText;
        final TemporalValue.TimeBounds times;
        @Override public java.time.LocalTime timeBound(boolean upper) { return times==null?null:times.bound(upper); }
        private final Set<BinaryValue.Key> byteValues;

        @Override public Set<BinaryValue.Key> binaryDomain() { return byteValues; }
        boolean disjointBytes(Column other) {
            return !byteValues.isEmpty() && !other.byteValues.isEmpty() && Collections.disjoint(byteValues,other.byteValues);
        }
        boolean sameSingleBytes(Column other) {
            return byteValues.size()==1 && byteValues.equals(other.byteValues);
        }

        Column matchingBytes(Set<BinaryValue.Key> allowed,boolean exclude) {
            Set<BinaryValue.Key> retained=new HashSet<>(byteValues);
            if (exclude) retained.removeAll(allowed);
            else if (retained.isEmpty()) retained.addAll(allowed);
            else if (!allowed.isEmpty()) retained.retainAll(allowed);
            return new Column(value,label,labelSpan,Nullability.NOT_NULL,false,null,false,null,false,false,null,null,
                    Collections.unmodifiableSet(retained));
        }

        Column combineBytes(Column other,SetKind operation,Nullability state) {
            Set<BinaryValue.Key> domain=byteValues;
            if (operation.intersection()) {
                if (domain.isEmpty()) domain=other.byteValues;
                else if (!other.byteValues.isEmpty()) {
                    domain=new HashSet<>(domain);
                    domain.retainAll(other.byteValues);
                    if (domain.isEmpty() && state!=Nullability.NOT_NULL) state=Nullability.NULL_ONLY;
                }
            } else if (!operation.difference()) {
                if (nullability==Nullability.NULL_ONLY) domain=other.byteValues;
                else if (other.nullability!=Nullability.NULL_ONLY) {
                    if (domain.isEmpty() || other.byteValues.isEmpty()) domain=Collections.emptySet();
                    else {
                        domain=new HashSet<>(domain);
                        domain.addAll(other.byteValues);
                        if (domain.size()>64) domain=Collections.emptySet();
                    }
                }
            }
            return new Column(value,label,labelSpan,state,false,null,false,null,false,false,null,null,Collections.unmodifiableSet(domain));
        }
        @Override public String knownText() { return exactText; }
        @Override public TextBounds textBounds() { return lengths; }
        private final boolean nonempty;
        private final MetadataInput.CivilRange civil;
        Column(TypedValue value,String label,Span span,Nullability nullability,boolean rowConstant,NumericRange range,
               boolean nonempty,MetadataInput.CivilRange civil) {
            this(value,label,span,nullability,rowConstant,range,nonempty,civil,
                    value.portableBinaryOrder(),value.printableKey(),
                    value.type()!=null && (value.type().verifiedVarchar() || value.type().fullWidthLiteral(value.knownText()))?
                            value.textBounds():null,value.knownText());
        }
        Column(TypedValue value,String label,Span span,Nullability nullability,boolean rowConstant,NumericRange range,
               boolean nonempty,MetadataInput.CivilRange civil,boolean binaryOrder,boolean printable,TextBounds lengths) {
            this(value,label,span,nullability,rowConstant,range,nonempty,civil,binaryOrder,printable,lengths,null);
        }
        Column(TypedValue value,String label,Span span,Nullability nullability,boolean rowConstant,NumericRange range,
               boolean nonempty,MetadataInput.CivilRange civil,boolean binaryOrder,boolean printable,TextBounds lengths,String exactText) {
            this(value,label,span,nullability,rowConstant,range,nonempty,civil,binaryOrder,printable,lengths,exactText,
                    value.binaryDomain());
        }
        private Column(TypedValue value,String label,Span span,Nullability nullability,boolean rowConstant,NumericRange range,
                       boolean nonempty,MetadataInput.CivilRange civil,boolean binaryOrder,boolean printable,TextBounds lengths,
                       String exactText,Set<BinaryValue.Key> bytes) {
            this(value,label,span,nullability,rowConstant,range,nonempty,civil,binaryOrder,printable,lengths,exactText,
                    bytes,TemporalValue.TimeBounds.of(value));
        }
        private Column(TypedValue value,String label,Span span,Nullability nullability,boolean rowConstant,NumericRange range,
                       boolean nonempty,MetadataInput.CivilRange civil,boolean binaryOrder,boolean printable,TextBounds lengths,
                       String exactText,Set<BinaryValue.Key> bytes,TemporalValue.TimeBounds times) {
            this(value,label,span,nullability,rowConstant,range,nonempty,civil,binaryOrder,printable,lengths,
                    exactText,bytes,times,value instanceof Scalar && ((Scalar)value).field!=null &&
                            ((Scalar)value).field.finite && ((Scalar)value).inputType==value.type());
        }
        private Column(TypedValue value,String label,Span span,Nullability nullability,boolean rowConstant,NumericRange range,
                       boolean nonempty,MetadataInput.CivilRange civil,boolean binaryOrder,boolean printable,TextBounds lengths,
                       String exactText,Set<BinaryValue.Key> bytes,TemporalValue.TimeBounds times,boolean finite) {
            this.finite=range!=null || finite;
            this.times=nullability==Nullability.NULL_ONLY?null:times;
            this.byteValues=nullability==Nullability.NULL_ONLY?Collections.emptySet():bytes;
            this.exactText=nullability==Nullability.NOT_NULL && value.type()!=null &&
                    (value.type().verifiedVarchar() || value.type().fullWidthLiteral(exactText))?exactText:null;
            this.lengths=nullability==Nullability.NULL_ONLY?null:lengths;
            this.printable=printable;
            this.binaryOrder=binaryOrder;
            this.nonempty=nonempty;
            this.civil=nullability==Nullability.NULL_ONLY?null:civil;
            this.range=nullability==TypedValue.Nullability.NULL_ONLY || range==null?null:range.withChoiceType(value.type());
            this.value=value; this.label=label; this.labelSpan=span; this.nullability=nullability; this.rowConstant=rowConstant;
        }
        Column temporalProjection(Column source,Nullability state) {
            return new Column(value,label,labelSpan,state,rowConstant,null,false,source.civilRange(),
                    false,false,null,null,Collections.emptySet(),source.times);
        }

        Column filteredTime(TemporalValue.TimeBounds bounds) {
            if (bounds==null) return this;
            return new Column(value,label,labelSpan,Nullability.NOT_NULL,false,null,false,null,false,false,null,null,
                    Collections.emptySet(),bounds);
        }

        boolean fullWidthLiterals() {
            SqlType domain=type();
            if (domain==null || !domain.fixedWidth || domain.family!=SqlType.Family.CHARACTER ||
                    nullability==Nullability.UNKNOWN) return false;
            if (nullability==Nullability.NULL_ONLY || domain.fullWidthLiteral(exactText)) return true;
            return lengths!=null && !lengths.alternatives.isEmpty() &&
                    lengths.alternatives.stream().allMatch(domain::fullWidthLiteral);
        }

        // A finite constraint need not supply explicit endpoints. Set output
        // carries the left label but its domain depends on both operands.
        Column combineNumeric(Column other,SetKind operation,Nullability state) {
            boolean leftNull=nullability==Nullability.NULL_ONLY;
            boolean rightNull=other.nullability==Nullability.NULL_ONLY;
            boolean proven=operation.preservesConstraint(leftNull || finite,rightNull || other.finite);
            NumericRange combined=range;
            if (operation.intersection()) {
                if (combined==null) combined=other.range;
                else if (other.range!=null) {
                    combined=combined.intersection(other.range);
                    if (combined==null && state!=Nullability.NOT_NULL) state=Nullability.NULL_ONLY;
                }
            } else if (!operation.difference()) {
                if (leftNull) combined=other.range;
                else if (!rightNull) combined=combined==null || other.range==null?null:combined.unionRows(other.range,type());
            }
            return new Column(value,label,labelSpan,state,false,combined,false,null,false,false,null,null,
                    Collections.emptySet(),null,proven);
        }

        Column combineTimes(Column other,SetKind operation,Nullability state) {
            boolean leftNull=nullability==Nullability.NULL_ONLY;
            boolean rightNull=other.nullability==Nullability.NULL_ONLY;
            TemporalValue.TimeBounds combined;
            if (operation.difference()) combined=times;
            else if (operation.intersection()) {
                // Only a proven empty intersection can imply SQL NULL.
                // Missing evidence on both sides cannot prove disjointness.
                combined=leftNull || rightNull?null:TemporalValue.TimeBounds.combine(times,other.times,operation);
                if (combined==null && state!=Nullability.NOT_NULL &&
                        (leftNull || rightNull || times!=null && other.times!=null))
                    state=Nullability.NULL_ONLY;
            } else if (leftNull || rightNull) combined=leftNull?other.times:times;
            else combined=TemporalValue.TimeBounds.combine(times,other.times,operation);
            return new Column(value,label,labelSpan,state,false,null,false,null,false,false,null,null,
                    Collections.emptySet(),combined);
        }

        Column groupedOutput(Column evidence) {
            return new Column(value,label,labelSpan,evidence.nullability,evidence.rowConstant,evidence.range,
                    evidence.nonempty,evidence.civil,evidence.binaryOrder,evidence.printable,evidence.lengths,
                    evidence.exactText,evidence.byteValues,evidence.times,evidence.finite);
        }

        // COUNT(DISTINCT) excludes NULL, but GROUP BY and tuple bounds include one NULL bucket.
        long distinctValues() {
            if (nullability==Nullability.NULL_ONLY) return 1;
            long count=distinctNonNull();
            if (count<1 || count==Long.MAX_VALUE) return RowBounds.UNKNOWN;
            return nullability==Nullability.NOT_NULL?count:count+1;
        }

        Difference difference(Column other) {
            if (other==null) return Difference.MISSING;
            if (!Objects.equals(label,other.label)) return Difference.LABEL;
            if (SubqueryValue.cardinalityChanged(value,other.value)) return Difference.SCALAR_CARDINALITY;
            if (nullability!=other.nullability) return Difference.NULLABILITY;
            Difference expression=TypedValue.difference(value,other.value);
            if (expression!=Difference.NONE) return expression;
            if (rowConstant!=other.rowConstant) return Difference.ROW_DEPENDENCE;
            if (!Objects.equals(range,other.range)) return Difference.NUMERIC_DOMAIN;
            if (!byteValues.equals(other.byteValues)) return Difference.BINARY_DOMAIN;
            if (!Objects.equals(exactText,other.exactText)) return Difference.VALUE;
            if (!Objects.equals(lengths,other.lengths) || nonempty!=other.nonempty || printable!=other.printable)
                return Difference.TEXT_DOMAIN;
            if (binaryOrder!=other.binaryOrder) return Difference.COLLATION;
            if (!Objects.equals(times,other.times) || !Objects.equals(civil,other.civil)) return Difference.TEMPORAL_DOMAIN;
            return Difference.NONE;
        }
        @Override public SqlType type() { return value.type(); }
        @Override public Nullability nullability() { return nullability; }
        @Override public NumericRange numericRange() { return range; }
        @Override public java.math.BigDecimal knownNumber() {
            SqlType domain=type();
            return domain==null?null:domain.knownResult(range,nullability);
        }
        @Override public boolean excludesEmptyText() { return nonempty; }
        @Override public MetadataInput.CivilRange civilRange() { return civil; }
        @Override public boolean sameValue(TypedValue other) {
            return other instanceof Column && difference((Column)other)==Difference.NONE;
        }
    }

    static final class OutputSite {
        final int block,first,end;
        OutputSite(int block,int first,int end) {
            this.block=block; this.first=first; this.end=end;
        }

        String evidence(QueryContract graph,String profile) throws SqlProblem {
            if (block<0 || block>=graph.nodes.size()) throw new SqlProblem("QUERY_STRUCTURE_CHANGED",0);
            Node node=graph.nodes.get(block);
            if (first<0 || end<=first || end>node.columns.size())
                throw new SqlProblem("PROJECTION_COUNT_CHANGED",node.sourceStart);
            StringBuilder text=new StringBuilder(profile).append(" BLOCK ").append(block+1);
            if (end-first>16) return expandedEvidence(node,text);
            for (int i=first;i<end;i++) {
                Column output=node.columns.get(i);
                text.append(" COLUMN ").append(i+1).append(" -> ").append(output.domainEvidence());
            }
            return text.toString();
        }

        // Keep readable type runs for wide projections. Commit every ordinal,
        // including the tail beyond the display limit, without hashing labels
        // or row values. Both sides derive their runs from their own graph.
        private String expandedEvidence(Node node,StringBuilder text) throws SqlProblem {
            text.append(" COLUMNS ").append(first+1).append("..").append(end)
                    .append(" ORDER LABEL TYPE NULLABILITY");
            String digest=io.utililabs.jsm.source.FileInput.<SqlProblem>hashUtf8Checked(out->{
                int runs=0;
                for (int i=first;i<end;) {
                    SqlSyntax.checkpoint(node.sourceStart);
                    String domain=node.columns.get(i).domainEvidence();
                    int stop=i+1;
                    while (stop<end && domain.equals(node.columns.get(stop).domainEvidence())) {
                        if ((stop&255)==0) SqlSyntax.checkpoint(node.sourceStart);
                        stop++;
                    }
                    String run=" "+(i+1)+".."+stop+" -> "+domain;
                    out.write(run);
                    if (++runs<=16) text.append(run);
                    else if (runs==17) text.append(" ...");
                    i=stop;
                }
            });
            return text.append(" DOMAINS_SHA256 ").append(digest).toString();
        }
    }

    // Source spans refer to output ordinals, never to a cached pre-filter
    // type. Resolve both sides only after the final graph comparison.
    final transient Map<Span,OutputSite> outputSites=new HashMap<>();

    OutputSite outputSite(TextEdit edit) {
        if (Rule.IDENTIFIER.id.equals(edit.rule) || Rule.MAPPED_OBJECT.id.equals(edit.rule) ||
                Rule.PROJECTION_LABEL.id.equals(edit.rule) || Rule.MAPPED_WILDCARD.id.equals(edit.rule) ||
                Rule.JOIN_EXPANDED_WILDCARD.id.equals(edit.rule) || Rule.LOGICAL_CAST.id.equals(edit.rule))
            return outputSites.get(edit.range);
        return null;
    }

    /** A scalar read and a membership predicate need the same completed
     * projection. EXISTS deliberately has no such column requirement. */
    static Column singleProjection(Node query) throws SqlProblem {
        int at=query==null?0:query.sourceStart;
        if (query==null || query.columns==null)
            throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        if (query.columns.size()!=1)
            throw new SqlProblem("SUBQUERY_SCALAR_COLUMN_REQUIRED",at);
        Column column=query.columns.get(0);
        if (column==null || column.value==null || column.nullability==null)
            throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",at);
        if (column.type()==null || column.type()==SqlType.UNRESOLVED_COLUMN)
            throw new SqlProblem("SUBQUERY_TYPE_EVIDENCE_REQUIRED",at);
        return column;
    }

    static final class Node {
        final int id;
        Span recursiveKeyword;
        boolean recursive;
        final List<String> declarations=new ArrayList<>();
        final List<Integer> definitions=new ArrayList<>(), operands=new ArrayList<>();
        final List<SetKind> operators=new ArrayList<>();
        final List<Integer> operatorOffsets=new ArrayList<>();
        final List<Relation> relations=new ArrayList<>();
        List<Column> columns;
        List<OrderKey> ordering=Collections.emptyList();
        Condition predicate;
        Span predicateSpan;
        int fromEnd=-1;
        GroupingContract grouping;
        GroupingContract.Domains groupDomains=GroupingContract.Domains.EMPTY;
        RowLimit limit;
        Span singletonFrom;
        Kind kind;
        long inputRows=RowBounds.UNKNOWN,resultRows=RowBounds.UNKNOWN,minimumRows;
        RowBounds.Constants constants;
        // Retain the closed multiset before a variable page discards its exact rows.
        // Together with the ordered keys and driver slots this fixes every peer boundary.
        RowBounds.Constants pageInput;
        RowBounds.Probe probe;
        RecursiveWalk recursion;
        boolean distinct;
        boolean groupedQueryUnique;
        // One sufficient (not necessarily minimal) subset of the output positions.
        // Positions are one-based like ORDER BY and independent of table aliases.
        BitSet projectedKey;

        BitSet outputKey() {
            if (resultRows==0 || resultRows==1) return new BitSet();
            if (projectedKey!=null) return (BitSet)projectedKey.clone();
            if (!uniqueRows()) return null;
            BitSet key=new BitSet();
            key.set(1,columns.size()+1);
            return key;
        }

        final int sourceStart;
        int groupStart=-1,orderEnd=-1;
        Node(int id) { this(id,0); }
        Node(int id,int sourceStart) {
            this.id=id;
            this.sourceStart=sourceStart;
        }

        private int columnOffset(int index) {
            if (index<0 || index>=columns.size()) return sourceStart;
            return columns.get(index).labelOffset(sourceStart);
        }

        // Keep only boundaries where an evaluation occurred. A moved call can have
        // identical global order and type but a different row population or output slot.
        enum Site { PROJECTION, SOURCES, JOIN, FILTER, GROUPS, HAVING, ORDER, ASSIGNMENT, CONFLICT, MATCH, BRANCH, INSERT_VALUE }
        static final class Evaluation {
            final Site site;
            final int owner,at,clocks,sequences,functions,extremes,guards,fallbacks;

            Evaluation(ExpressionReader reader,Site site,int owner,int at) {
                this.site=site;
                this.owner=owner;
                this.at=at;
                clocks=reader.clocks.size();
                sequences=reader.sequenceCalls.size();
                functions=reader.mappedFunctions.size();
                extremes=reader.extremes.size();
                guards=reader.nullGuards.size();
                fallbacks=reader.fallbackEvaluations.size();
            }

            Evaluation(Evaluation projected,int first,Evaluation priorRow) {
                site=Site.INSERT_VALUE;
                owner=first+projected.owner;
                at=projected.at;
                clocks=projected.clocks+(priorRow==null?0:priorRow.clocks);
                sequences=projected.sequences+(priorRow==null?0:priorRow.sequences);
                functions=projected.functions+(priorRow==null?0:priorRow.functions);
                extremes=projected.extremes+(priorRow==null?0:priorRow.extremes);
                guards=projected.guards+(priorRow==null?0:priorRow.guards);
                fallbacks=projected.fallbacks+(priorRow==null?0:priorRow.fallbacks);
            }

            String difference(Evaluation other) {
                if (clocks!=(other==null?0:other.clocks)) return "CLOCK_EVALUATION_MISMATCH";
                if (sequences!=(other==null?0:other.sequences)) return "SEQUENCE_EVALUATION_CONTRACT_CHANGED";
                if (functions!=(other==null?0:other.functions)) return "FUNCTION_EVALUATION_CONTRACT_CHANGED";
                if (extremes!=(other==null?0:other.extremes) || guards!=(other==null?0:other.guards) ||
                        fallbacks!=(other==null?0:other.fallbacks)) return "NULL_CHOICE_EVALUATION_CHANGED";
                return null;
            }
        }

        private List<Evaluation> evaluations=Collections.emptyList();

        void captureEvaluations(ExpressionReader reader) {
            reader.finishEvaluations(Site.ORDER,0,reader.cursor.position());
            evaluations=reader.evaluations;
        }

        void verifyEvaluations(Node other) throws SqlProblem {
            verifyEvaluations(evaluations,other.evaluations,sourceStart);
        }

        static void verifyEvaluations(List<Evaluation> evaluations,List<Evaluation> candidate,int sourceStart) throws SqlProblem {
            int common=Math.min(evaluations.size(),candidate.size());
            for (int i=0;i<common;i++) {
                Evaluation source=evaluations.get(i),target=candidate.get(i);
                String difference=source.difference(target);
                if (difference!=null) throw new SqlProblem(difference,source.at);
                if (source.site!=target.site || source.owner!=target.owner) throw new SqlProblem("EVALUATION_SCOPE_CHANGED",source.at);
            }
            if (evaluations.size()!=candidate.size()) {
                Evaluation extra=(common<evaluations.size()?evaluations:candidate).get(common);
                Evaluation previous=common==0?null:evaluations.get(common-1);
                String code=extra.difference(previous);
                throw new SqlProblem(code,common<evaluations.size()?extra.at:sourceStart);
            }
        }

        // Capture before LIMIT/OFFSET narrows row counts and constant domains.
        // A one-row page cannot supply proof that its input order was unique.
        private Boolean inputOrderUnique;
        void captureOrder() {
            if (!ordering.isEmpty()) inputOrderUnique=proveUniqueOrder();
        }

        boolean uniqueOrder() {
            return inputOrderUnique!=null?inputOrderUnique:proveUniqueOrder();
        }

        private boolean proveUniqueOrder() {
            if (ordering.isEmpty()) return false;
            if (constants!=null && constants.uniqueOrder(ordering)) return true;
            BitSet positions=new BitSet();
            Set<Scalar> keys=new HashSet<>();
            for (OrderKey key:ordering) {
                if (key.column<0) {
                    if (key.expression==null) return false;
                    keys.add(key.expression);
                    continue;
                }
                if (key.column==0 || key.column>columns.size()) return false;
                positions.set(key.column);
                TypedValue value=columns.get(key.column-1).value;
                if (value instanceof Scalar) keys.add((Scalar)value);
            }
            // A block may project the same scalar under several labels. A set
            // operation, in contrast, stores the first arm's expression only.
            if (kind==Kind.BLOCK && !keys.isEmpty()) {
                for (int i=0;i<columns.size();i++) {
                    TypedValue value=columns.get(i).value;
                    if (value instanceof Scalar && keys.contains(value)) positions.set(i+1);
                }
            }
            if (projectedKey!=null) {
                BitSet missing=(BitSet)projectedKey.clone();
                missing.andNot(positions);
                if (missing.isEmpty()) return true;
            }
            if (positions.cardinality()==columns.size() && uniqueRows()) return true;
            if (grouping!=null) return grouping.sets.size()==1 &&
                    groupDomains.canonical(keys).containsAll(grouping.varyingKeys(groupDomains));
            if (kind==Kind.BLOCK && relations.isEmpty()) return true;
            return RelationScope.uniqueKeys(relations,keys,predicate);
        }

        // Compute once while the block still owns its local relation indexes.
        // A key must survive projection and all joins, including fan-out.
        void captureProjectionKey() {
            captureInputKey();
            if (!distinct || kind!=Kind.BLOCK || columns.isEmpty()) return;
            // DISTINCT guarantees tuple uniqueness even when the input has no key.
            // Only drop positions fixed across every result row or exactly repeated.
            BitSet tuple=new BitSet();
            Set<Scalar> seen=new HashSet<>();
            for (int i=0;i<columns.size();i++) {
                Column column=columns.get(i);
                if (column.rowConstant || column.distinctValues()==1) continue;
                if (column.value instanceof Scalar && !seen.add((Scalar)column.value)) continue;
                tuple.set(i+1);
            }
            if (projectedKey==null || tuple.cardinality()<projectedKey.cardinality()) projectedKey=tuple;
        }

        // Called after all operands have been merged. Per-arm constants and
        // scalar identities are not evidence about a set's combined rows.
        void reduceOutputKey() {
            if (projectedKey!=null || uniqueRows()) reduceUniqueKey();
        }

        void reduceUniqueKey() {
            if (projectedKey==null) {
                projectedKey=new BitSet();
                projectedKey.set(1,columns.size()+1);
            }
            for (int i=projectedKey.nextSetBit(1);i>=0;i=projectedKey.nextSetBit(i+1))
                if (columns.get(i-1).distinctValues()==1) projectedKey.clear(i);
        }

        private void captureInputKey() {
            if (kind!=Kind.BLOCK || columns.isEmpty() || grouping==null && relations.isEmpty()) return;
            if (grouping==null) {
                projectedKey=RelationScope.projectedKey(relations,columns,predicate);
                if (projectedKey==null) for (int i=0;i<columns.size();i++) {
                    TypedValue value=columns.get(i).value;
                    if (value instanceof WindowValue && ((WindowValue)value).identifiesRow(relations,predicate)) {
                        projectedKey=new BitSet();
                        projectedKey.set(i+1);
                        break;
                    }
                }
                groupedQueryUnique=projectedKey!=null;
                return;
            }
            projectedKey=grouping.projectedKey(columns,groupDomains);
            groupedQueryUnique=projectedKey!=null;
        }

        boolean uniqueRows() {
            return distinct || groupedQueryUnique || resultRows!=RowBounds.UNKNOWN && resultRows<=1 ||
                    constants!=null && constants.unique() ||
                    kind==Kind.SET && !operators.isEmpty() && operators.get(operators.size()-1).removesDuplicates();
        }

        void verify(Node target) throws SqlProblem {
            verifyEvaluations(target);
            if (kind==Kind.SET && target.kind==Kind.SET && !operators.equals(target.operators)) {
                int at=0;
                while (at<operators.size() && at<target.operators.size() && operators.get(at)==target.operators.get(at)) at++;
                String left=at<operators.size()?operators.get(at).name():"ABSENT";
                String right=at<target.operators.size()?target.operators.get(at).name():"ABSENT";
                throw new SqlProblem("QUERY_STRUCTURE_CHANGED",at<operatorOffsets.size()?operatorOffsets.get(at):sourceStart,
                        "SET_OPERATOR","SET["+(at+1)+"] "+left+" -> "+right);
            }
            if (kind!=target.kind || recursive!=target.recursive || !declarations.equals(target.declarations) || !definitions.equals(target.definitions) ||
                    !operands.equals(target.operands) || !operators.equals(target.operators) || distinct!=target.distinct)
                throw new SqlProblem("QUERY_STRUCTURE_CHANGED",sourceStart);
            verifyRelations(relations,target.relations,"ROW_SOURCE_CHANGED",sourceStart);
            Condition.Difference filter=Condition.difference(predicate,target.predicate);
            if (filter!=null) throw new SqlProblem("PREDICATE_CONTRACT_CHANGED",
                    filter.offset(predicateSpan==null?sourceStart:predicateSpan.start),"FILTER","WHERE "+filter.description);
            if (!Objects.equals(grouping,target.grouping)) {
                int at=groupStart<0?sourceStart:groupStart;
                if (grouping!=null && target.grouping!=null) {
                    Condition.Difference having=Condition.difference(grouping.having,target.grouping.having);
                    if (having!=null) throw new SqlProblem("GROUP_CONTRACT_CHANGED",having.offset(at),"HAVING","HAVING "+having.description);
                }
                throw new SqlProblem("GROUP_CONTRACT_CHANGED",at);
            }
            if (!Objects.equals(recursion,target.recursion)) throw new SqlProblem("RECURSION_CONTRACT_CHANGED",sourceStart);
            if (limit==null?target.limit!=null:!limit.sameRows(target.limit)) throw new SqlProblem("ROW_LIMIT_CONTRACT_CHANGED",limit==null || limit.span==null?sourceStart:limit.span.start);
            boolean unique=uniqueRows();
            if (unique!=target.uniqueRows())
                throw new SqlProblem("QUERY_CARDINALITY_CHANGED",sourceStart,
                        unique?"TARGET_KEY_REQUIRED":"SOURCE_KEY_REQUIRED",
                        unique?"UNIQUE → UNPROVEN":"UNPROVEN → UNIQUE");
            if (minimumRows!=target.minimumRows || resultRows!=target.resultRows)
                throw new SqlProblem("QUERY_CARDINALITY_CHANGED",sourceStart,
                        minimumRows!=target.minimumRows?"MINIMUM_ROWS":"MAXIMUM_ROWS","");
            if (ordering.size()!=target.ordering.size()) throw new SqlProblem("ORDER_CONTRACT_CHANGED",ordering.size()>target.ordering.size()?ordering.get(target.ordering.size()).anchor:sourceStart);
            for (int i=0;i<ordering.size();i++) if (!ordering.get(i).sameOrder(target.ordering.get(i)))
                throw new SqlProblem("ORDER_CONTRACT_CHANGED",ordering.get(i).anchor);
            if (columns.size()!=target.columns.size())
                throw new SqlProblem("PROJECTION_COUNT_CHANGED",columnOffset(target.columns.size()),"",
                        "COLUMNS "+columns.size()+" → "+target.columns.size());
            for (int i=0;i<columns.size();i++) {
                Column before=columns.get(i),after=target.columns.get(i);
                if (before.type()!=null && before.type()!=SqlType.UNRESOLVED_COLUMN &&
                        after.type()==SqlType.UNRESOLVED_COLUMN)
                    throw new SqlProblem("TARGET_SCHEMA_REQUIRED",columnOffset(i));
                TypedValue.Difference reason=before.difference(after);
                if (reason!=TypedValue.Difference.NONE) {
                    SqlType input=before.type(),output=after.type();
                    boolean narrowerColumn=reason==TypedValue.Difference.TYPE &&
                            before.value instanceof Scalar && ((Scalar)before.value).field!=null &&
                            after.value instanceof Scalar && ((Scalar)after.value).field!=null &&
                            input!=null && output!=null && input.family==SqlType.Family.TIMESTAMP &&
                            output.family==input.family && input.zone==SqlType.Zone.NONE && output.zone==input.zone &&
                            input.fractionDigits!=null && output.fractionDigits!=null && output.fractionDigits<input.fractionDigits;
                    throw mismatch(narrowerColumn?"COLUMN_CIVIL_DOMAIN_REQUIRED":"RESULT_CONTRACT_CHANGED",
                            columnOffset(i),"COLUMN",i+1,reason,before,after);
                }
            }
            if (!ordering.isEmpty() && uniqueOrder()!=target.uniqueOrder())
                throw new SqlProblem("ORDER_UNIQUENESS_CHANGED",ordering.get(0).anchor,"",
                        "ORDER "+(uniqueOrder()?"UNIQUE → UNPROVEN":"UNPROVEN → UNIQUE"));
            if (pageInput==null?target.pageInput!=null:!pageInput.sameRows(target.pageInput))
                throw new SqlProblem("RESULT_MULTISET_CHANGED",limit==null || limit.span==null?sourceStart:limit.span.start);
            if (constants==null?target.constants!=null:!constants.sameRows(target.constants))
                throw new SqlProblem("RESULT_MULTISET_CHANGED",sourceStart);
        }
    }

    final List<Node> nodes=new ArrayList<>();
    Mutation mutation;
    MutationJoin mutationJoin;
    Span mutationPredicate;
    Relation mutationTarget;
    final List<Relation> updateSources=new ArrayList<>();
    Definition definition;
    // Definitions compare mapped identifiers. A later statement in the
    // same source script must still resolve the names that were written.
    List<String> declaredOwner;
    SchemaCatalog.Relation declaredView;
    Map<String,String> declaredNames=Collections.emptyMap();
    final List<Definition> additionalDrops=new ArrayList<>();
    final List<Node> completed=new ArrayList<>();
    final Map<Span,String> names=new LinkedHashMap<>();
    final Map<Span,IdentifierRules.Position> namePositions=new HashMap<>();
    IdentifierRules.Position namePosition(Span span) {
        return namePositions.getOrDefault(span,IdentifierRules.Position.NAME);
    }
    final Set<Span> mappedNames=new LinkedHashSet<>();
    final Map<Span,List<String>> implicitOwners=new LinkedHashMap<>();
    final Map<Span,String> requiredOwners=new LinkedHashMap<>();
    final Map<Span,String> labelAliases=new LinkedHashMap<>();
    final List<JoinUsing> usingJoins=new ArrayList<>();
    final Map<Span,Condition> joinPredicates=new HashMap<>();
    final List<LegacyOuterJoin> legacyJoins=new ArrayList<>();
    final List<LateralJoin> lateralJoins=new ArrayList<>();
    final List<JoinUsing.MergedColumn> mergedJoinColumns=new ArrayList<>();
    /** Parsed production boundaries, independent of the rewrite plan. */
    static final class BitMask {
        final Span name,separator;
        final int start,end,opening;
        final ArithmeticValue.Op operation;
        final ArithmeticValue.Node expression;
        BitMask(ArithmeticValue.Node expression,Span name,Span separator,int start,int end,int opening) {
            this.expression=expression;
            this.operation=expression.op;
            this.name=name; this.separator=separator; this.start=start; this.end=end; this.opening=opening;
        }
        String evidence() {
            return operation+"("+SqlType.evidence(expression.left.capacity)+","+SqlType.evidence(expression.right.capacity)+
                    ") -> "+SqlType.evidence(expression.capacity)+" "+expression.nulls;
        }
    }
    static final class TruthForm {
        final int start,end;
        final Span suffix;
        final boolean positive,negated;
        TruthForm(int start,int end,Span suffix,boolean positive,boolean negated) {
            this.start=start; this.end=end; this.suffix=suffix; this.positive=positive; this.negated=negated;
        }
    }
    final List<TextPattern.Predicate> patternPredicates=new ArrayList<>();
    final List<BitMask> bitMasks=new ArrayList<>();
    final List<TruthForm> truthForms=new ArrayList<>();
    final Set<Span> castTokens=new HashSet<>();
    static final class PredicateCast {
        final Span opening,separator,type,closing;
        final Scalar result;
        final SqlType declared;

        PredicateCast(Span opening,Span separator,Span type,Span closing,Scalar result,SqlType declared) {
            this.opening=opening; this.separator=separator; this.type=type; this.closing=closing;
            this.result=result; this.declared=declared;
        }
    }

    final List<PredicateCast> predicateCasts=new ArrayList<>();
    final Map<Span,Integer> postfixOpenings=new HashMap<>();
    final Set<Span> postfixClosings=new HashSet<>();
    final Map<Span,String> castSyntax=new LinkedHashMap<>();
    final Map<Span,String> textLiterals=new LinkedHashMap<>();
    static final class Wildcard {
        final Span marker;
        final boolean qualified,mergedKeys;
        final List<Column> columns;
        final Map<Integer,String> owners=new HashMap<>();

        Wildcard(Span marker,boolean qualified,boolean mergedKeys,List<Column> columns,
                 List<RelationScope.Binding> bindings) {
            this.marker=marker; this.qualified=qualified; this.mergedKeys=mergedKeys;
            this.columns=Collections.unmodifiableList(new ArrayList<>(columns));
            for (Column column:columns) {
                if (column.value instanceof NullFallback) {
                    for (TypedValue input:((NullFallback)column.value).inputs) remember(input,bindings);
                } else remember(column.value,bindings);
            }
        }
        private void remember(TypedValue value,List<RelationScope.Binding> bindings) {
            if (value instanceof Scalar) {
                int index=((Scalar)value).relation;
                if (index>=0 && index<bindings.size()) owners.put(index,bindings.get(index).mappedLocalName);
            }
        }
    }
    final List<Wildcard> namedJoinWildcards=new ArrayList<>();
    final Map<Span,NullFallback> nullFallbacks=new LinkedHashMap<>();
    final Map<Span,String> usingKeyQualifiers=new LinkedHashMap<>();
    final Map<Span,SqlType> casts=new LinkedHashMap<>();
    final Map<Span,ExpressionReader.LogicalCast> logicalCasts=new LinkedHashMap<>();
    final Map<Span,FunctionContracts.Invocation> functions=new LinkedHashMap<>();
    final Map<Span,FormattedTimestamp.Slot> formats=new LinkedHashMap<>();
    final Map<Span,TemporalValue> temporals=new LinkedHashMap<>();
    final List<CalendarField> calendarFields=new ArrayList<>();
    final List<TemporalDifference> differences=new ArrayList<>();
    final List<TemporalTruncation> truncations=new ArrayList<>();
    final List<TemporalShift> temporalShifts=new ArrayList<>();
    final List<DateInput> dateInputs=new ArrayList<>();
    final List<JsonPresence> jsonPredicates=new ArrayList<>();
    final List<JsonScalar> jsonScalars=new ArrayList<>();
    final List<BinaryValue> binaries=new ArrayList<>();
    final List<ClockValue> clocks=new ArrayList<>();
    final List<NumericRounding> roundings=new ArrayList<>();
    final List<NumericPower> powers=new ArrayList<>();
    final List<NumericExtreme> extremes=new ArrayList<>();
    final List<NumericNullIf> nullGuards=new ArrayList<>();
    final List<NullFallback> fallbackEvaluations=new ArrayList<>();
    final List<NumericDivision> divisions=new ArrayList<>();
    final List<TextJoin> textJoins=new ArrayList<>();
    final Map<Span,AggregateValue> aggregates=new LinkedHashMap<>();
    final List<StringAggregate> stringAggregates=new ArrayList<>();
    final Map<Span,GroupingContract.Indicator> indicators=new LinkedHashMap<>();
    final Map<Span,WindowValue> windows=new LinkedHashMap<>();

    // Keep group cardinality independent of window functions. Only the
    // delimiter editor and its verifier need both sets of aggregate slots.
    Collection<AggregateValue> aggregateSlots() {
        if (windows.isEmpty()) return aggregates.values();
        List<AggregateValue> slots=new ArrayList<>(aggregates.values());
        for (WindowValue window:windows.values()) if (window.aggregate!=null) slots.add(window.aggregate);
        return slots;
    }
    final Map<Span,RowLimit> limits=new LinkedHashMap<>();
    final Map<RowLimit,Span> outerCaps=new IdentityHashMap<>();
    final Map<RowLimit,Span> membershipPages=new IdentityHashMap<>();
    final Map<RowLimit,Span> pageOpenings=new IdentityHashMap<>(),pageClosings=new IdentityHashMap<>();

    List<TextEdit> limitEdits(SqlSyntax source,DialectProfile destination) throws SqlProblem {
        List<TextEdit> edits=new ArrayList<>();
        for (RowLimit limit:limits.values()) {
            Span cap=outerCaps.get(limit);
            if (cap!=null && limit.requiresRewrite(destination))
                edits.add(new TextEdit(cap,cap.in(source.sql),"",Rule.ROW_LIMIT.id));
            Span page=membershipPages.get(limit);
            if (page==null) edits.addAll(limit.edits(source,destination));
            else edits.addAll(limit.membershipEdits(source,destination,page));
        }
        return edits;
    }
    final Map<Span,MappedFunction> mappedFunctions=new LinkedHashMap<>();
    final List<NullComparison> nullComparisons=new ArrayList<>();
    final Map<Span,Condition> comparisons=new LinkedHashMap<>();
    final java.util.Set<Span> paddingArguments=new java.util.LinkedHashSet<>();
    final Map<Span,Integer> slicePositions=new LinkedHashMap<>();
    final Map<Span,TextValue> characterCalls=new LinkedHashMap<>();
    final List<TextTrim> textTrims=new ArrayList<>();
    final Map<Span,NumericChoices<TextLength>> textLengths=new LinkedHashMap<>();
    final Map<Span,NumericChoices<TextSearch>> searches=new LinkedHashMap<>();
    final Set<Span> binaryCollations=new LinkedHashSet<>();
    final List<NumericDisplay> numericLocales=new ArrayList<>();
    final Map<Span,TextValue> decimalReplacements=new LinkedHashMap<>();
    final Map<Span,SequenceValue> sequenceCalls=new LinkedHashMap<>();
    final Map<Span,SetKind> setKeywords=new LinkedHashMap<>();
    final Map<Span,SetKind> distinctModifiers=new LinkedHashMap<>();
    final Set<Span> rootConstants=new LinkedHashSet<>();
    final Map<Span,Boolean> rootKeywords=new LinkedHashMap<>();
    final Map<Span,Boolean> setAllModifiers=new LinkedHashMap<>();
    final List<OrderKey> ordering=new ArrayList<>();
    final List<Relation> relations=new ArrayList<>();


    // Only verified role pairs are indexed. Both sides retain their own parsed types.
    Map<Span,String> verifiedRoles=Collections.emptyMap();

    String evidence(Span span,String profile) {
        if (definition!=null) {
            if (definition.index!=null) return profile+" INDEX KEYS "+definition.index.keyCount();
            if (definition.sequence!=null) return profile+" "+definition.sequence.evidence();
            if (definition.kind==Definition.Kind.TABLE || definition.kind==Definition.Kind.ADD_COLUMN)
                return profile+" "+definition.kind+" COLUMNS "+definition.fields.size();
            if (definition.kind!=Definition.Kind.VIEW) return profile+" "+definition.kind;
        }
        String role=verifiedRoles.get(span);
        if (role!=null) return profile+" "+role;

        Condition comparison=comparisons.get(span);
        if (comparison!=null) {
            boolean negated=comparison.op==Condition.Op.NOT;
            Condition operands=negated?comparison.first:comparison;
            if (operands==null) return profile+" PREDICATE";
            return profile+" "+(negated?"NOT ":"")+operands.op+"("+domain(operands.left)+","+
                    domain(operands.right)+") -> PREDICATE";
        }
        ExpressionReader.LogicalCast logical=logicalCasts.get(span);
        if (logical!=null) return profile+" CAST -> "+logical.domainEvidence();
        SqlType cast=casts.get(span);
        if (cast!=null) return profile+" CAST -> "+SqlType.evidence(cast);
        FunctionContracts.Invocation call=functions.get(span);
        if (call!=null) return profile+" "+call.evidence();
        NullFallback fallback=nullFallbacks.get(span);
        if (fallback!=null) return profile+" "+FunctionContracts.signature(ExpressionReader.Operation.FIRST_NON_NULL,
                fallback.inputs.size(),i->fallback.inputs.get(i).type())+" -> "+fallback.domainEvidence();
        TypedValue value=mappedFunctions.get(span);
        String input="";
        if (value!=null) {
            input=value.operationEvidence();
        } else if (windows.containsKey(span)) {
            WindowValue window=windows.get(span);
            value=window;
            input="WINDOW "+window.inputEvidence();
        } else if (indicators.containsKey(span)) {
            GroupingContract.Indicator indicator=indicators.get(span);
            value=indicator;
            input="GROUPING BITS "+indicator.arguments.size();
        } else if (aggregates.containsKey(span)) {
            AggregateValue aggregate=aggregates.get(span);
            value=aggregate;
            input=aggregate.inputEvidence();
        } else if (formats.containsKey(span)) {
            FormattedTimestamp.Slot slot=formats.get(span);
            value=slot.value;
            input=slot.role+" "+value.operationEvidence();
        }
        else if (temporals.containsKey(span)) value=temporals.get(span);
        else if (decimalReplacements.containsKey(span)) value=decimalReplacements.get(span);
        else if (characterCalls.containsKey(span)) value=characterCalls.get(span);
        else if (textLengths.containsKey(span)) value=textLengths.get(span);
        else if (searches.containsKey(span)) value=searches.get(span);
        else if (sequenceCalls.containsKey(span)) {
            SequenceValue sequence=sequenceCalls.get(span);
            value=sequence;
            input=sequence.current?"SEQUENCE_CURRENT":"SEQUENCE_NEXT";
        }
        if (value==null) return profile;
        if (input.isEmpty()) input=value.operationEvidence();
        return profile+" "+input+" -> "+value.domainEvidence();
    }

    private List<Node.Evaluation> writeEvaluations=Collections.emptyList();

    // A fixed SELECT row and its VALUES tuple share one logical slot per column.
    void registerProjectedRow(Node row,int first) throws SqlProblem {
        if (row.evaluations.isEmpty()) return;
        Node.Evaluation prior=writeEvaluations.isEmpty()?null:writeEvaluations.get(writeEvaluations.size()-1);
        if (prior==null) writeEvaluations=new ArrayList<>();
        for (Node.Evaluation evaluation:row.evaluations) {
            if (evaluation.site!=Node.Site.PROJECTION) throw new SqlProblem("EVALUATION_SCOPE_CHANGED",evaluation.at);
            writeEvaluations.add(new Node.Evaluation(evaluation,first,prior));
        }
    }

    void registerWrite(ExpressionReader expressions) {
        if (writeEvaluations.isEmpty()) writeEvaluations=expressions.evaluations;
        else writeEvaluations.addAll(expressions.evaluations);
        register(expressions);
    }

    void register(ExpressionReader expressions) {
        casts.putAll(expressions.casts);
        names.putAll(expressions.names);
        for (Span alias:expressions.tableAliases) namePositions.put(alias,IdentifierRules.Position.TABLE_ALIAS);
        mappedNames.addAll(expressions.mappedNames);
        implicitOwners.putAll(expressions.implicitOwners);
        requiredOwners.putAll(expressions.requiredOwners);
        functions.putAll(expressions.functions);
        formats.putAll(expressions.formats);
        temporals.putAll(expressions.temporals);
        calendarFields.addAll(expressions.calendarFields);
        differences.addAll(expressions.differences);
        truncations.addAll(expressions.truncations);
        temporalShifts.addAll(expressions.temporalShifts);
        dateInputs.addAll(expressions.dateInputs);
        jsonPredicates.addAll(expressions.jsonPredicates);
        jsonScalars.addAll(expressions.jsonScalars);
        binaries.addAll(expressions.binaries);
        clocks.addAll(expressions.clocks);
        roundings.addAll(expressions.roundings);
        powers.addAll(expressions.powers);
        patternPredicates.addAll(expressions.patternPredicates);
        bitMasks.addAll(expressions.bitMasks);
        truthForms.addAll(expressions.truthForms);
        predicateCasts.addAll(expressions.predicateCasts);
        textLiterals.putAll(expressions.textLiterals);
        extremes.addAll(expressions.extremes);
        nullGuards.addAll(expressions.nullGuards);
        fallbackEvaluations.addAll(expressions.fallbackEvaluations);
        divisions.addAll(expressions.divisions);
        textJoins.addAll(expressions.textJoins);
        aggregates.putAll(expressions.aggregates);
        stringAggregates.addAll(expressions.stringAggregates);
        indicators.putAll(expressions.indicators);
        windows.putAll(expressions.windows);
        mappedFunctions.putAll(expressions.mappedFunctions);
        nullComparisons.addAll(expressions.nullComparisons);
        comparisons.putAll(expressions.comparisons);
        for (NullComparison comparison:expressions.nullComparisons)
            comparisons.put(comparison.operator,comparison.condition());
        slicePositions.putAll(expressions.slicePositions);
        characterCalls.putAll(expressions.characterCalls);
        textTrims.addAll(expressions.textTrims);
        textLengths.putAll(expressions.textLengths);
        searches.putAll(expressions.searches);
        binaryCollations.addAll(expressions.binaryCollations);
        numericLocales.addAll(expressions.numericLocales);
        decimalReplacements.putAll(expressions.decimalReplacements);
        usingJoins.addAll(expressions.usingJoins);
        joinPredicates.putAll(expressions.joinPredicates);
        lateralJoins.addAll(expressions.lateralJoins);
        mergedJoinColumns.addAll(expressions.mergedJoinColumns);
        namedJoinWildcards.addAll(expressions.namedJoinWildcards);
        nullFallbacks.putAll(expressions.nullFallbacks);
        usingKeyQualifiers.putAll(expressions.usingKeyQualifiers);
        sequenceCalls.putAll(expressions.sequenceCalls);
        for (WindowValue window:expressions.windows.values()) ordering.addAll(window.order);
        for (StringAggregate aggregate:expressions.stringAggregates) ordering.addAll(aggregate.order);
    }

    // VALUES and the equivalent singleton SELECT arms have different syntax trees.
    // Their ordered cells are compared by Mutation.verify, not by query node ordinal.
    boolean fixedRowsWith(QueryContract target) {
        return mutation!=null && target.mutation!=null &&
                mutation.fixedInsertRows() && target.mutation.fixedInsertRows();
    }

    // Check every occurrence before fixed-row DML can return early. Equal result rows
    // alone cannot prove the evaluation count or the selected overload.
    static <T extends TypedValue> void verifyCalls(Map<Span,T> before,Map<Span,T> after,String code,String role)
            throws SqlProblem {
        if (before.isEmpty() && after.isEmpty()) return;
        Iterator<T> candidates=after.values().iterator();
        int ordinal=0;
        for (Map.Entry<Span,T> call:before.entrySet()) {
            T candidate=candidates.hasNext()?candidates.next():null;
            TypedValue.Difference reason=TypedValue.difference(call.getValue(),candidate);
            ordinal++;
            if (reason!=TypedValue.Difference.NONE) {
                SqlProblem issue=mismatch(code,call.getKey().start,role,ordinal,reason,call.getValue(),candidate);
                if (call.getValue() instanceof MappedFunction && candidate instanceof MappedFunction)
                    throw ((MappedFunction)call.getValue()).explainMismatch((MappedFunction)candidate,issue);
                throw issue;
            }
        }
        if (candidates.hasNext()) throw mismatch(code,0,role,ordinal+1,TypedValue.Difference.MISSING,null,candidates.next());
    }

    static SqlProblem mismatch(String code,int offset,String role,int ordinal,TypedValue.Difference reason,
                                       TypedValue before,TypedValue after) {
        return new SqlProblem(code,offset,reason.name(),
                role+" "+ordinal+" "+reason+" "+domain(before)+" → "+domain(after));
    }

    static String domain(TypedValue value) {
        if (value==null) return "MISSING";
        if (value instanceof Column || value instanceof SubqueryValue) return value.domainEvidence();
        return SqlType.evidence(value.type())+" "+value.nullability();
    }

    private static <T extends TypedValue> void verifyEvaluations(List<T> before,List<T> after,
            java.util.function.ToIntFunction<T> position,String code) throws SqlProblem {
        int common=Math.min(before.size(),after.size());
        for (int i=0;i<common;i++) {
            T original=before.get(i);
            T candidate=after.get(i);
            TypedValue.Difference reason=TypedValue.difference(original,candidate);
            if (reason!=TypedValue.Difference.NONE)
                throw mismatch(code,position.applyAsInt(original),"EVALUATION",i+1,reason,original,candidate);
        }
        if (before.size()!=after.size()) {
            T original=common<before.size()?before.get(common):null;
            throw mismatch(code,original==null?0:position.applyAsInt(original),"EVALUATION",common+1,
                    TypedValue.Difference.MISSING,original,common<after.size()?after.get(common):null);
        }
    }

    private static void verifyRelations(List<Relation> source,List<Relation> target,String code,int anchor) throws SqlProblem {
        for (int i=0;i<source.size();i++) source.get(i).verify(i<target.size()?target.get(i):null,i+1,code);
        if (target.size()>source.size())
            throw new SqlProblem(code,anchor,"ADDITIONAL","RELATION "+(source.size()+1)+" ADDITIONAL");
    }

    void verify(QueryContract target) throws SqlProblem {
        if (target==null || argumentProjection!=target.argumentProjection)
            throw new SqlProblem("QUERY_STRUCTURE_CHANGED",0);
        verifySlots(argumentRoles,target.argumentRoles,"ARGUMENT_ROLE");
        verifySlots(consumers,target.consumers,"EVALUATION_SITE");
        verifyCalls(mappedFunctions,target.mappedFunctions,"FUNCTION_EVALUATION_CONTRACT_CHANGED","CALL");
        verifyCalls(sequenceCalls,target.sequenceCalls,"SEQUENCE_EVALUATION_CONTRACT_CHANGED","CALL");
        verifyEvaluations(clocks,target.clocks,clock->clock.range.start,"CLOCK_EVALUATION_MISMATCH");
        verifyEvaluations(extremes,target.extremes,value->value.position,"NULL_CHOICE_EVALUATION_CHANGED");
        verifyEvaluations(nullGuards,target.nullGuards,guard->guard.position,"NULL_CHOICE_EVALUATION_CHANGED");
        verifyEvaluations(fallbackEvaluations,target.fallbackEvaluations,value->value.position,"NULL_CHOICE_EVALUATION_CHANGED");
        if (definition!=null) definition.verify(target.definition);
        else if (target.definition!=null) throw new SqlProblem("DDL_OBJECT_CONTRACT_CHANGED",0);
        if (additionalDrops.size()!=target.additionalDrops.size()) throw new SqlProblem("DDL_DROP_CONTRACT_CHANGED",0);
        for (int i=0;i<additionalDrops.size();i++) additionalDrops.get(i).verify(target.additionalDrops.get(i));
        if (mutation!=null) {
            mutation.verify(target.mutation);
            for (Set<String> key:mutation.table.nullableKeys) {
                Dialect.UniqueNulls policy=input.dialect.uniqueNulls(key.size(),true);
                if (policy==Dialect.UniqueNulls.UNKNOWN || policy!=target.input.dialect.uniqueNulls(key.size(),true))
                    throw new SqlProblem("DML_TABLE_CONTRACT_CHANGED",mutation.start,"KEYS","WRITE UNIQUE NULL POLICY");
            }
            Node.verifyEvaluations(writeEvaluations,target.writeEvaluations,mutation.start);
            if (mutationTarget!=null) mutationTarget.verify(target.mutationTarget,1,"DML_TARGET_RELATION_REQUIRED");
            else if (target.mutationTarget!=null)
                throw new SqlProblem("DML_TARGET_RELATION_REQUIRED",mutation.start,"ADDITIONAL","RELATION 1 ADDITIONAL");
            if (mutation.kind==Mutation.Kind.MERGE) {
                // Physical USING tables need an identity check even when there is no SELECT node.
                verifyRelations(relations,target.relations,"ROW_SOURCE_CHANGED",mutation.start);
            }
            verifyRelations(updateSources,target.updateSources,"DML_UPDATE_MATCH_SCOPE_REQUIRED",mutation.start);
            if ((!updateSources.isEmpty() || mutationJoin!=null && target.mutationJoin==null) && mutation.kind==Mutation.Kind.UPDATE &&
                    (mutation.effects.updatedRows.isEmpty() || !mutation.effects.updatedRows.equals(target.mutation.effects.updatedRows)))
                throw new SqlProblem("DML_UPDATE_COUNT_CONTRACT_REQUIRED",0);
            if (fixedRowsWith(target)) {
                // Pure row constructors may change shape. A clock or sequence
                // must still be evaluated in the same query block.
                if (!clocks.isEmpty() || !sequenceCalls.isEmpty()) {
                    if (nodes.size()!=target.nodes.size()) throw new SqlProblem("QUERY_STRUCTURE_CHANGED",0);
                    for (int i=0;i<nodes.size();i++) nodes.get(i).verifyEvaluations(target.nodes.get(i));
                }
                return;
            }
        }
        else if (target.mutation!=null) throw new SqlProblem("DML_ROW_CONTRACT_CHANGED",0);
        if (nodes.size()!=target.nodes.size()) {
            // An extra set arm can turn a scalar result into a multi-row
            // exception. Report that change even when graph sizes differ.
            if (!nodes.isEmpty() && !target.nodes.isEmpty()) {
                Node left=nodes.get(0),right=target.nodes.get(0);
                if (left.kind==right.kind && left.columns.size()==right.columns.size())
                    for (int i=0;i<left.columns.size();i++) {
                        Column a=left.columns.get(i),b=right.columns.get(i);
                        if (Objects.equals(a.label,b.label) && SubqueryValue.cardinalityChanged(a.value,b.value))
                            throw mismatch("RESULT_CONTRACT_CHANGED",left.columnOffset(i),"COLUMN",i+1,
                                    TypedValue.Difference.SCALAR_CARDINALITY,a,b);
                    }
            }
            throw new SqlProblem("QUERY_STRUCTURE_CHANGED",0);
        }
        for (int i=0;i<nodes.size();i++) nodes.get(i).verify(target.nodes.get(i));
    }

    // An unambiguous owner can support name resolution inside a query, but
    // cannot certify the JDBC type of a column delivered to the application.
    // Nested EXISTS projections are not part of the exposed result set.
    void requirePreparedResult() throws SqlProblem {
        if (definition!=null || mutation!=null || nodes.isEmpty()) return;
        Node output=nodes.get(0);
        if (output.columns==null) throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",output.sourceStart);
        for (int i=0;i<output.columns.size();i++) {
            Column column=output.columns.get(i);
            if (column==null || column.value==null)
                throw new SqlProblem("AST_EXPRESSION_INCOMPLETE",output.sourceStart);
            if (column.type()==SqlType.UNRESOLVED_COLUMN)
                throw new SqlProblem("COLUMN_TYPE_OR_ORIGIN_REQUIRED",column.labelOffset(output.sourceStart),
                        "JDBC_RESULT","RESULT_COLUMN("+(i+1)+")");
        }
    }

    boolean independentSelect() {
        return mutation==null && definition==null && !nodes.isEmpty() && mappedFunctions.isEmpty() &&
                clocks.isEmpty() && sequenceCalls.isEmpty();
    }

    boolean closedRead() {
        return independentSelect() && relations.stream().allMatch(relation->relation.sourceQuery>=0);
    }
}
