package io.github.joe830507.mercato.catalog.internal;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import org.flywaydb.core.Flyway;
import org.jooq.codegen.GenerationTool;
import org.jooq.meta.jaxb.Configuration;
import org.jooq.meta.jaxb.Database;
import org.jooq.meta.jaxb.ForcedType;
import org.jooq.meta.jaxb.Generate;
import org.jooq.meta.jaxb.Generator;
import org.jooq.meta.jaxb.Jdbc;
import org.jooq.meta.jaxb.Target;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Fails if the committed jOOQ classes differ from what the migrations produce. To regenerate them:
 * {@code ./mvnw -pl modules/catalog -am test -Dtest=JooqCodegenTest -Dsurefire.failIfNoSpecifiedTests=false
 * -Djooq.regenerate=true}
 */
class JooqCodegenTest {

    private static final String MODULE = "catalog";
    private static final String PACKAGE = "io.github.joe830507.mercato." + MODULE + ".internal.jooq";
    private static final Path SOURCES = Path.of("src/main/java").toAbsolutePath();

    @Test
    void committedClassesMatchTheMigrations(@TempDir Path temp) throws Exception {
        boolean regenerate = Boolean.getBoolean("jooq.regenerate");
        Path target = regenerate ? SOURCES : temp;
        try (PostgreSQLContainer postgres = MercatoContainers.newPostgresContainer()) {
            postgres.start();
            Flyway.configure()
                    .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                    .schemas("mercato_" + MODULE).locations("classpath:db/migration/" + MODULE)
                    .load().migrate();
            GenerationTool.generate(configuration(postgres, target));
        }

        assertThat(filesIn(target)).isNotEmpty().isEqualTo(filesIn(SOURCES));
    }

    private static Configuration configuration(PostgreSQLContainer postgres, Path target) {
        return new Configuration()
                .withJdbc(new Jdbc().withUrl(postgres.getJdbcUrl())
                        .withUser(postgres.getUsername()).withPassword(postgres.getPassword()))
                .withGenerator(new Generator()
                        .withDatabase(new Database()
                                .withInputSchema("mercato_" + MODULE)
                                .withExcludes("flyway_schema_history")
                                .withForcedTypes(
                                        new ForcedType().withName("INSTANT")
                                                .withIncludeTypes("(?i:timestamp.* with time zone|timestamptz.*)"),
                                        enumType(ProductStatus.class, "product\\.status"),
                                        enumType(SkuStatus.class, "sku\\.status")))
                        .withGenerate(new Generate().withImplicitJoinPathsToOne(false).withImplicitJoinPathsToMany(false)
                                .withImplicitJoinPathsManyToMany(false))
                        .withTarget(new Target().withPackageName(PACKAGE).withDirectory(target.toString())));
    }

    private static ForcedType enumType(Class<?> type, String column) {
        return new ForcedType().withUserType(type.getName()).withEnumConverter(true)
                .withIncludeExpression(".*\\." + column);
    }

    /** Line endings are normalized because Git may check files out with CRLF on Windows. */
    private static Map<String, String> filesIn(Path root) throws IOException {
        Path directory = root.resolve(PACKAGE.replace('.', '/'));
        Map<String, String> files = new TreeMap<>();
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                files.put(directory.relativize(path).toString(), Files.readString(path).replace("\r\n", "\n"));
            }
        }
        return files;
    }
}
