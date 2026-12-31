package io.github.joe830507.mercato.catalog.internal;

import javax.sql.DataSource;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.impl.DefaultConfiguration;
import org.springframework.boot.jooq.autoconfigure.ExceptionTranslatorExecuteListener;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;

/** Like the application's: joins the Spring transaction and throws Spring's exceptions. */
final class TestDsl {

    private TestDsl() {
    }

    static DSLContext of(DataSource dataSource) {
        DefaultConfiguration configuration = new DefaultConfiguration();
        configuration.set(SQLDialect.POSTGRES);
        configuration.set(new TransactionAwareDataSourceProxy(dataSource));
        configuration.set(ExceptionTranslatorExecuteListener.DEFAULT);
        return DSL.using(configuration);
    }
}
