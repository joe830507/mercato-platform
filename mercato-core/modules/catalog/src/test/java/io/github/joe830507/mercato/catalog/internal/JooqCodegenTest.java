package io.github.joe830507.mercato.catalog.internal;

import static io.github.joe830507.mercato.libs.testsupport.JooqCodegen.enumColumn;

import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import io.github.joe830507.mercato.libs.testsupport.JooqCodegen;
import org.junit.jupiter.api.Test;

class JooqCodegenTest {

    @Test
    void committedClassesMatchTheMigrations() throws Exception {
        JooqCodegen.verifyCommittedClasses(
                "catalog",
                enumColumn("product\\.status", ProductStatus.class),
                enumColumn("sku\\.status", SkuStatus.class));
    }
}
