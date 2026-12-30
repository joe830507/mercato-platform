package io.github.joe830507.mercato.arch.fixtures.beta.internal;

import org.jooq.Record;
import org.jooq.impl.DSL;
import org.jooq.impl.TableImpl;

/**
 * Synthetic fixture of a jOOQ table intentionally outside an internal.jooq package.
 */
public final class MisplacedTable extends TableImpl<Record> {

    public MisplacedTable() {
        super(DSL.name("fixture"));
    }
}
