package io.utililabs.jsm.sql;

import io.utililabs.jsm.source.Span;
import io.utililabs.jsm.source.TextEdit;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** A joined write with target-only effects needs at least one matching input row. */
final class MutationJoin {
    final Span join;
    final Span end;

    MutationJoin(Span join,int end) {
        this.join=join;
        this.end=new Span(end,end);
    }

    List<TextEdit> edits(SqlSyntax source,Dialect target) {
        if (target==Dialect.POSTGRESQL) return Collections.emptyList();
        String keyword=join.in(source.sql);
        String exists="WHERE EXISTS (SELECT 1 FROM";
        if (keyword.equals(keyword.toLowerCase(Locale.ROOT))) exists=exists.toLowerCase(Locale.ROOT);
        return Arrays.asList(new TextEdit(join,keyword,exists,Rule.DML_MATCHING_ROWS.id),
                new TextEdit(end,"",")",Rule.DML_MATCHING_ROWS.id));
    }
}
