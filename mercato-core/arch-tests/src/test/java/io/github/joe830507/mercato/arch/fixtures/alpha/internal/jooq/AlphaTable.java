package io.github.joe830507.mercato.arch.fixtures.alpha.internal.jooq;

import org.jooq.Record;
import org.jooq.impl.DSL;
import org.jooq.impl.TableImpl;

/**
 * Synthetic fixture standing in for a generated jOOQ table in its correct package.
 */
public final class AlphaTable extends TableImpl<Record> {

    public AlphaTable() {
        super(DSL.name("fixture"));
    }
}
