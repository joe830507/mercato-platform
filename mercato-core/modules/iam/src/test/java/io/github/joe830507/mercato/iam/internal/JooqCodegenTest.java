package io.github.joe830507.mercato.iam.internal;

import static io.github.joe830507.mercato.libs.testsupport.JooqCodegen.enumColumn;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.libs.testsupport.JooqCodegen;
import org.junit.jupiter.api.Test;

class JooqCodegenTest {

    @Test
    void committedClassesMatchTheMigrations() throws Exception {
        JooqCodegen.verifyCommittedClasses("iam", enumColumn("realm_type", ActorRealm.class));
    }
}
