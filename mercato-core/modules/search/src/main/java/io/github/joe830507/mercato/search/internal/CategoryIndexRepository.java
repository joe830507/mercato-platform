package io.github.joe830507.mercato.search.internal;

import static io.github.joe830507.mercato.search.internal.jooq.Tables.CATEGORY_INDEX;

import java.util.Collection;
import java.util.List;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

/** The category names of the {@code mercato_search} schema. Callers own transactions. */
@Repository
class CategoryIndexRepository {

    private final DSLContext dsl;

    CategoryIndexRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    /**
     * Applies an event: writes the category unless the index already has this version or a newer one.
     * A deletion is never undone, as category IDs are not used again.
     */
    boolean upsertIfNewer(String categoryId, long version, String name, boolean deleted) {
        return dsl.insertInto(CATEGORY_INDEX)
                .set(CATEGORY_INDEX.CATEGORY_ID, categoryId)
                .set(CATEGORY_INDEX.VERSION, version)
                .set(CATEGORY_INDEX.NAME, name)
                .set(CATEGORY_INDEX.NAME_TEXT, SearchText.normalize(name))
                .set(CATEGORY_INDEX.DELETED, deleted)
                .onConflict(CATEGORY_INDEX.CATEGORY_ID)
                .doUpdate()
                .set(CATEGORY_INDEX.VERSION, DSL.excluded(CATEGORY_INDEX.VERSION))
                .set(CATEGORY_INDEX.NAME, DSL.excluded(CATEGORY_INDEX.NAME))
                .set(CATEGORY_INDEX.NAME_TEXT, DSL.excluded(CATEGORY_INDEX.NAME_TEXT))
                .set(CATEGORY_INDEX.DELETED, DSL.field(DSL.condition(CATEGORY_INDEX.DELETED)
                        .or(DSL.condition(DSL.excluded(CATEGORY_INDEX.DELETED)))))
                .where(CATEGORY_INDEX.VERSION.lt(DSL.excluded(CATEGORY_INDEX.VERSION)))
                .execute() == 1;
    }

    /** Locks every row until the transaction ends and returns their IDs, tombstones included. */
    List<String> lockAll() {
        return dsl.select(CATEGORY_INDEX.CATEGORY_ID)
                .from(CATEGORY_INDEX)
                .orderBy(CATEGORY_INDEX.CATEGORY_ID)
                .forUpdate()
                .fetch(CATEGORY_INDEX.CATEGORY_ID);
    }

    /**
     * Writes what the catalog holds now. Unlike an event it also repairs a row of the same version, but it
     * still leaves a newer one alone.
     */
    void rewrite(String categoryId, long version, String name) {
        dsl.insertInto(CATEGORY_INDEX)
                .set(CATEGORY_INDEX.CATEGORY_ID, categoryId)
                .set(CATEGORY_INDEX.VERSION, version)
                .set(CATEGORY_INDEX.NAME, name)
                .set(CATEGORY_INDEX.NAME_TEXT, SearchText.normalize(name))
                .set(CATEGORY_INDEX.DELETED, false)
                .onConflict(CATEGORY_INDEX.CATEGORY_ID)
                .doUpdate()
                .setAllToExcluded()
                .where(CATEGORY_INDEX.VERSION.le(DSL.excluded(CATEGORY_INDEX.VERSION)))
                .execute();
    }

    /** The version stays, so that the real deletion event, which is newer, still applies. */
    void markDeleted(Collection<String> categoryIds) {
        dsl.update(CATEGORY_INDEX)
                .set(CATEGORY_INDEX.DELETED, true)
                .where(CATEGORY_INDEX.CATEGORY_ID.in(categoryIds))
                .execute();
    }

    /**
     * For each term, the categories whose name contains it.
     *
     * @param terms normalized
     * @return in the order of {@code terms}
     */
    List<List<String>> findByTerms(List<String> terms) {
        if (terms.isEmpty()) {
            return List.of();
        }
        var matches = dsl.select(CATEGORY_INDEX.CATEGORY_ID, CATEGORY_INDEX.NAME_TEXT)
                .from(CATEGORY_INDEX)
                .where(CATEGORY_INDEX.DELETED.isFalse())
                .and(DSL.or(terms.stream().map(term -> DSL.position(CATEGORY_INDEX.NAME_TEXT, term).gt(0)).toList()))
                .fetch();
        return terms.stream()
                .map(term -> matches.stream()
                        .filter(match -> match.value2().contains(term))
                        .map(match -> match.value1())
                        .toList())
                .toList();
    }
}
