package io.utililabs.jsm.sql;

import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;

import io.utililabs.jsm.internal.InputSnapshot;
import java.util.*;

/** Validated names in the source and destination dialects. Keys are resolved schema objects. */
public final class ObjectMappings {
    private static final ObjectMappings EMPTY=new ObjectMappings(Collections.emptyMap(),Collections.emptyMap(),Collections.emptyMap(),false);
    private final Map<List<String>,List<String>> schemas,tables,columns;
    private final boolean checkColumnCase;
    private final Map<List<String>,Map<String,String>> originalColumns=new HashMap<>();

    private ObjectMappings(Map<List<String>,List<String>> schemas,Map<List<String>,List<String>> tables,
                           Map<List<String>,List<String>> columns,boolean checkColumnCase) {
        this.checkColumnCase=checkColumnCase;
        this.schemas=schemas; this.tables=tables; this.columns=columns;
        columns.forEach((source,destination)->originalColumns.computeIfAbsent(owner(source),unused->new HashMap<>())
                .put(destination.get(destination.size()-1),source.get(source.size()-1)));
    }

    public static ObjectMappings empty() {
        return EMPTY;
    }

    public static ObjectMappings of(Dialect from,Dialect to,Map<String,String> schema,Map<String,String> table,
                                    Map<String,String> column) {
        String issue="OBJECT_MAPPING_IDENTIFIER_REQUIRED";
        if (from==null || to==null) throw new InvalidInput(issue);
        schema=InputSnapshot.map(schema,String.class,String.class,Integer.MAX_VALUE,issue);
        table=InputSnapshot.map(table,String.class,String.class,Integer.MAX_VALUE,issue);
        column=InputSnapshot.map(column,String.class,String.class,Integer.MAX_VALUE,issue);
        if (schema.isEmpty() && table.isEmpty() && column.isEmpty()) return EMPTY;
        try {
            ObjectMappings mappings=new ObjectMappings(parse(schema,from,to,1),parse(table,from,to,2),parse(column,from,to,3),
                    to==Dialect.SQLSERVER || to.has(Dialect.Feature.COLUMN_CASE_REVIEW));
            for (Map.Entry<List<String>,List<String>> entry:mappings.columns.entrySet()) {
                List<String> origin=owner(entry.getKey()),target=owner(entry.getValue());
                if (!mappings.table(origin).equals(target)) throw new InvalidInput("OBJECT_MAPPING_COLUMN_OWNER_REQUIRED");
            }
            return mappings;
        } catch (SqlProblem invalid) { throw new InvalidInput("OBJECT_MAPPING_IDENTIFIER_REQUIRED"); }
    }

    /**
     * Validate both physical names against their effective compatibility settings.
     * @param source profile used to read the original schema
     * @param target profile used to emit the mapped schema
     * @return this immutable mapping after both sets of checks
     */
    public ObjectMappings validatedFor(DialectProfile source,DialectProfile target) {
        if (source==null || target==null) throw new InvalidInput("OBJECT_MAPPING_IDENTIFIER_REQUIRED");
        // Other dialects already enforce their fixed limits in identifierPath.
        if (source.dialect!=Dialect.ORACLE && target.dialect!=Dialect.ORACLE) return this;
        try {
            for (Map<List<String>,List<String>> map:Arrays.asList(schemas,tables,columns))
                for (Map.Entry<List<String>,List<String>> entry:map.entrySet()) {
                    IdentifierRules.requirePath(entry.getKey(),source,0);
                    IdentifierRules.requirePath(entry.getValue(),target,0);
                }
            return this;
        } catch (SqlProblem invalid) {
            throw new InvalidInput("OBJECT_MAPPING_IDENTIFIER_REQUIRED");
        }
    }

    List<String> table(List<String> name) {
        List<String> explicit=tables.get(name);
        if (explicit!=null) return explicit;
        if (name.size()!=2) return name;
        List<String> schema=schemas.get(Collections.singletonList(name.get(0)));
        return schema==null?name:Arrays.asList(schema.get(0),name.get(1));
    }

    String column(List<String> table,String identifier) {
        if (columns.isEmpty()) return identifier;
        List<String> key=new ArrayList<>(table);
        key.add(identifier);
        List<String> mapped=columns.get(key);
        return mapped==null?identifier:mapped.get(mapped.size()-1);
    }

    boolean exposes(SchemaCatalog.Relation relation,String label) {
        Map<String,String> renamed=originalColumns.get(relation.name);
        if (renamed==null) return relation.fields.containsKey(label);
        String original=renamed.get(label);
        return original!=null && relation.fields.containsKey(original) ||
                relation.fields.containsKey(label) && label.equals(column(relation.name,label));
    }

    List<String> columns(List<String> table,Collection<String> fields) {
        List<String> result=new ArrayList<>(fields.size());
        for (String name:fields) result.add(column(table,name));
        return result;
    }

    boolean changes(List<String> table,Collection<String> fields) {
        if (!table(table).equals(table)) return true;
        for (String field:fields) if (!column(table,field).equals(field)) return true;
        return false;
    }

    SchemaCatalog.Relation relation(SchemaCatalog.Relation source) {
        if (!changes(source.name,source.fields.keySet())) return source;
        Map<String,SchemaCatalog.Field> fields=new LinkedHashMap<>();
        for (SchemaCatalog.Field original:source.fields.values()) {
            String name=column(source.name,original.name);
            fields.put(name,original.renamed(name));
        }
        Set<String> key=new LinkedHashSet<>();
        for (String field:source.primaryKey) key.add(column(source.name,field));
        List<Set<String>> unique=new ArrayList<>();
        for (List<Set<String>> keys:Arrays.asList(source.candidateKeys,source.nullableKeys)) for (Set<String> candidate:keys) {
            Set<String> mapped=new LinkedHashSet<>();
            for (String field:candidate) mapped.add(column(source.name,field));
            if (mapped.size()==candidate.size()) unique.add(mapped);
        }
        return source.remapped(this,fields,key,unique);
    }

    boolean isEmpty() { return schemas.isEmpty() && tables.isEmpty() && columns.isEmpty(); }
    boolean explicitlyMaps(List<String> owner) {
        return tables.containsKey(owner) || originalColumns.containsKey(owner);
    }

    public String fingerprint() {
        if (isEmpty()) return "";
        List<String> transcriptions=new ArrayList<>();
        for (Map<List<String>,List<String>> group:Arrays.asList(schemas,tables,columns))
            group.forEach((source,target)->{
                StringBuilder text=new StringBuilder().append(source.size()).append(':');
                for (String part:source) text.append(part.length()).append(':').append(part);
                for (String part:target) text.append(part.length()).append(':').append(part);
                transcriptions.add(text.toString());
            });
        Collections.sort(transcriptions);
        return io.utililabs.jsm.source.ContentHash.hash(String.join("\n",transcriptions)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    boolean affectsWrite(QueryContract query,SchemaCatalog catalog) {
        if (isEmpty()) return false;
        if (query.mutation!=null && changes(query.mutation.table.name,query.mutation.table.fields.keySet())) return true;
        if (query.definition!=null) {
            Definition definition=query.definition;
            if (definition.kind==Definition.Kind.COLUMN_COMMENT) {
                List<String> owner=owner(definition.name);
                if (changes(owner,Collections.singletonList(definition.name.get(definition.name.size()-1)))) return true;
            } else if (changes(definition.name,definition.columns)) return true;
            for (Definition item:query.additionalDrops) if (changes(item.name,item.columns)) return true;
        }
        for (QueryContract.Relation access:query.relations)
            if (access.sourceQuery<0 && changes(access.identity,catalog.fieldNames(access.identity))) return true;
        return false;
    }

    // A session can analyze more than one destination profile. Build at
    // most one additional index and share it with all statement adapters.
    final class Owners {
        private final SchemaCatalog source;
        private final Set<List<String>> exact=new HashSet<>();
        private final Map<List<String>,String> issues;
        private Set<List<String>> folded;
        private volatile Map<List<String>,String> foldedIssues;

        Owners(SchemaCatalog source) {
            this.source=source;
            issues=indexOwners(source,exact,false);
        }

        Map<List<String>,String> issues(DialectProfile target) {
            if (!target.foldTargetOwners()) return issues;
            if (foldedIssues==null) synchronized (this) {
                if (foldedIssues==null) {
                    Set<List<String>> keys=new HashSet<>();
                    Map<List<String>,String> conflicts=indexOwners(source,keys,true);
                    folded=keys;
                    foldedIssues=conflicts;
                }
            }
            return foldedIssues;
        }

        boolean contains(List<String> name,DialectProfile target) {
            if (!target.foldTargetOwners()) return exact.contains(name);
            issues(target);
            return folded.contains(SchemaCatalog.tableKey(name));
        }
    }

    Map<List<String>,String> ownerConflicts(SchemaCatalog source) {
        return indexOwners(source,new HashSet<>(),false);
    }

    private Map<List<String>,String> indexOwners(SchemaCatalog source,Set<List<String>> identities,boolean fold) {
        if (!fold && isEmpty()) return Collections.emptyMap();
        Map<List<String>,String> issues=new LinkedHashMap<>();
        Map<List<String>,List<String>> first=fold?new HashMap<>():null;
        int visited=0;
        for (SchemaCatalog.Relation relation:source.tables()) {
            if ((visited++&255)==0) SqlEngine.checkAnalysisCancellation();
            List<String> destination=table(relation.name);
            List<String> key=fold?SchemaCatalog.tableKey(destination):destination;
            if (!identities.add(key)) {
                issues.put(destination,"OBJECT_MAPPING_TABLE_COLLISION");
                if (fold) issues.put(first.get(key),"OBJECT_MAPPING_TABLE_COLLISION");
            } else if (fold) first.put(key,destination);
            // Schema/table mappings also move unchanged column names into the
            // destination comparison domain. Preserve collisions on both owners.
            if (!fold && !checkColumnCase && !originalColumns.containsKey(relation.name)) continue;
            Set<String> names=fold || checkColumnCase?new TreeSet<>(String.CASE_INSENSITIVE_ORDER):new HashSet<>();
            for (String field:relation.fields.keySet()) {
                if ((visited++&255)==0) SqlEngine.checkAnalysisCancellation();
                if (!names.add(column(relation.name,field))) {
                    issues.putIfAbsent(destination,"OBJECT_MAPPING_COLUMN_COLLISION");
                    break;
                }
            }
        }
        return Collections.unmodifiableMap(issues);
    }

    private static Map<List<String>,List<String>> parse(Map<String,String> entries,Dialect from,Dialect to,int depth)
            throws SqlProblem {
        Map<List<String>,List<String>> result=new LinkedHashMap<>();
        Set<List<String>> destinations=new HashSet<>();
        for (Map.Entry<String,String> entry:entries.entrySet()) {
            List<String> left=identifierPath(entry.getKey(),from,depth);
            List<String> right=identifierPath(entry.getValue(),to,depth);
            if (!destinations.add(right) || result.putIfAbsent(left,right)!=null)
                throw new InvalidInput("OBJECT_MAPPING_COLLISION");
        }
        return Collections.unmodifiableMap(result);
    }

    private static List<String> identifierPath(String raw,Dialect dialect,int depth) throws SqlProblem {
        // A decoded character may occupy two UTF-16 units or a doubled
        // delimiter. Check the actual decoded limit separately for each part.
        int maximum=depth*(2*128+2)+depth-1;
        if (raw==null || raw.isEmpty() || raw.length()>Math.max(512,maximum))
            throw new SqlProblem("OBJECT_MAPPING_IDENTIFIER_REQUIRED",0);
        List<Token> tokens=new SqlLexer(raw,dialect,SqlLexer.Templates.NONE).read();
        List<String> names=new ArrayList<>();
        for (int i=0;i<tokens.size();i++) {
            Token token=tokens.get(i);
            if (i%2==0 && (token.kind==Token.Kind.WORD || token.kind==Token.Kind.IDENTIFIER)) {
                String name=SchemaCatalog.identifier(token.span.in(raw),dialect);
                if (name.isEmpty() || name.chars().anyMatch(Character::isISOControl))
                    throw new SqlProblem("OBJECT_MAPPING_IDENTIFIER_REQUIRED",token.span.start);
                IdentifierRules.requireMappedName(name,dialect,token.span.start);
                names.add(name);
            } else if (i%2==0 || token.kind!=Token.Kind.SYMBOL || !".".equals(token.span.in(raw)))
                throw new SqlProblem("OBJECT_MAPPING_IDENTIFIER_REQUIRED",token.span.start);
        }
        if (names.size()!=depth || tokens.size()!=depth*2-1)
            throw new SqlProblem("OBJECT_MAPPING_QUALIFIER_REQUIRED",0);
        return Collections.unmodifiableList(names);
    }

    private static List<String> owner(List<String> path) { return path.subList(0,path.size()-1); }
}
