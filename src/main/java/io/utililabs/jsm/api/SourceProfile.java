package io.utililabs.jsm.api;

import io.utililabs.jsm.internal.InputSnapshot;
import io.utililabs.jsm.internal.InputSnapshot.InvalidInput;

import io.utililabs.jsm.source.RelativeGlob;
import io.utililabs.jsm.sql.Dialect;
import io.utililabs.jsm.sql.DialectProfile;
import io.utililabs.jsm.sql.ObjectMappings;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;

/** Declares the origin of files matched relative to a work root or a selected module. */
public final class SourceProfile {
    final RelativeGlob files;
    final DialectProfile dialect;
    final Path root,schema;
    final String namespace,queryId;
    private final NameMappings names;

    private SourceProfile(RelativeGlob files,DialectProfile dialect,Path root,Path schema,String namespace,String queryId,NameMappings names) {
        this.files=files;
        if (dialect==null) throw new InvalidInput("SOURCE_PROFILE_SELECTOR_REQUIRED");
        this.dialect=dialect;
        this.root=absolute(root);
        this.schema=schema==null?null:schema.toAbsolutePath();
        this.namespace=namespace;
        this.queryId=queryId;
        this.names=names;
    }

    boolean usesDefaultContext(MigrationRequest request) {
        return dialect.contextId().equals(request.from.contextId());
    }
    Path effectiveSchema(MigrationRequest request) {
        return schema==null && usesDefaultContext(request)?request.sourceSchema:schema;
    }

    /**
     * Choose a source dialect by file pattern.
     * @param glob root-relative file pattern
     * @param dialect source dialect and version
     * @return a profile scoped to matching files
     */
    public static SourceProfile files(String glob,DialectProfile dialect) {
        return new SourceProfile(new RelativeGlob(glob),dialect,null,null,null,null,null);
    }
    /**
     * Narrow this profile to a selected work root.
     * @param root root path
     * @return a scoped copy
     */
    public SourceProfile inRoot(Path root) { return new SourceProfile(files,dialect,MigrationRequest.required(root,"SOURCE_PROFILE_ROOT_REQUIRED"),schema,namespace,queryId,names); }
    /**
     * Attach offline source metadata.
     * @param schema DDL or JSON snapshot path
     * @return a copy with a schema source
     */
    public SourceProfile withSchema(Path schema) { return new SourceProfile(files,dialect,root,MigrationRequest.required(schema,"SOURCE_PROFILE_SCHEMA_REQUIRED"),namespace,queryId,names); }
    /**
     * Narrow the profile by at least one mapper selector.
     * @param namespace namespace or null
     * @param queryId statement ID or null
     * @return a scoped copy
     */
    public SourceProfile mapper(String namespace,String queryId) {
        if (namespace==null && queryId==null || namespace!=null && !selector(namespace) || queryId!=null && !selector(queryId))
            throw new InvalidInput("SOURCE_PROFILE_SELECTOR_REQUIRED");
        return new SourceProfile(files,dialect,root,schema,namespace,queryId,names);
    }
    /**
     * Choose object mappings for this profile.
     * @param schemas schema mappings
     * @param tables table mappings
     * @param columns column mappings
     * @return a copy with independent mapping settings
     */
    public SourceProfile withObjectMappings(Map<String,String> schemas,Map<String,String> tables,Map<String,String> columns) {
        return new SourceProfile(files,dialect,root,schema,namespace,queryId,new NameMappings(schemas,tables,columns));
    }

    ObjectMappings mappings(DialectProfile defaults,DialectProfile target,ObjectMappings defaultMappings) {
        if (names!=null) return ObjectMappings.of(dialect.dialect,target.dialect,names.schemas,names.tables,names.columns)
                .validatedFor(dialect,target);
        if (dialect.dialect!=defaults.dialect) return ObjectMappings.empty();
        return dialect==defaults || dialect.dialect!=Dialect.ORACLE?defaultMappings:
                defaultMappings.validatedFor(dialect,target);
    }

    private static final class NameMappings {
        final Map<String,String> schemas,tables,columns;
        NameMappings(Map<String,String> schemas,Map<String,String> tables,Map<String,String> columns) {
            this.schemas=copy(schemas);
            this.tables=copy(tables);
            this.columns=copy(columns);
        }
        private static Map<String,String> copy(Map<String,String> names) {
            return Collections.unmodifiableMap(MigrationRequest.checkedStrings(names,"OBJECT_MAPPING_IDENTIFIER_REQUIRED"));
        }
    }

    boolean statementScoped() { return namespace!=null || queryId!=null; }
    boolean matchesStatement(String actualNamespace,String id) {
        return matchesNamespace(actualNamespace) && (queryId==null || queryId.equals(id));
    }
    boolean matchesNamespace(String actualNamespace) { return namespace==null || namespace.equals(actualNamespace); }

    private static boolean selector(String value) {
        return value!=null && !value.isEmpty() && value.length()<=512 && value.equals(value.trim()) &&
                InputSnapshot.validSetting(value);
    }

    boolean matches(Path file,String relative) {
        if (file==null || file.getFileName()==null) return false;
        if (root!=null) {
            if (!file.startsWith(root)) return false;
            relative=root.equals(file)?file.getFileName().toString():root.relativize(file).toString().replace('\\','/');
        }
        return files.matches(relative);
    }

    private static Path absolute(Path path) { return path==null?null:path.toAbsolutePath().normalize(); }
}
