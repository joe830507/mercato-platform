package io.github.joe830507.mercato.search.internal;

import io.github.joe830507.mercato.search.api.SearchModuleApi;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Lets an operator rebuild the index until there is an admin API for it. */
@Component
@ConditionalOnProperty(name = "mercato.search.rebuild-on-startup", havingValue = "true")
class IndexRebuildRunner implements ApplicationRunner {

    private final SearchModuleApi search;

    IndexRebuildRunner(SearchModuleApi search) {
        this.search = search;
    }

    @Override
    public void run(ApplicationArguments args) {
        search.rebuildIndex();
    }
}
