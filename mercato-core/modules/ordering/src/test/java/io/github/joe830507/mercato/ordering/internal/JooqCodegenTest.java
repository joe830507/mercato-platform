package io.github.joe830507.mercato.ordering.internal;

import io.github.joe830507.mercato.libs.testsupport.JooqCodegen;
import org.junit.jupiter.api.Test;

class JooqCodegenTest {

    @Test
    void committedClassesMatchTheMigrations() throws Exception {
        JooqCodegen.verifyCommittedClasses("ordering");
    }
}
