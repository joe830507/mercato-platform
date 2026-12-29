package io.github.joe830507.mercato.libs.testsupport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import org.flywaydb.core.Flyway;
import org.jooq.codegen.GenerationTool;
import org.jooq.meta.jaxb.Configuration;
import org.jooq.meta.jaxb.Database;
import org.jooq.meta.jaxb.ForcedType;
import org.jooq.meta.jaxb.Generate;
import org.jooq.meta.jaxb.Generator;
import org.jooq.meta.jaxb.Jdbc;
import org.jooq.meta.jaxb.Logging;
import org.jooq.meta.jaxb.Target;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Generates a module's jOOQ classes from its Flyway migrations and compares them with the committed ones in
 * {@code <module>.internal.jooq}. That package must hold generated classes only: regenerating deletes the rest.
 */
public final class JooqCodegen {

    private static final Path SOURCES = Path.of("src/main/java");
    private static final Path SCRATCH = Path.of("target/jooq-codegen");

    private JooqCodegen() {
    }

    /**
     * Fails if the committed classes are out of date, or rewrites them when {@code -Djooq.regenerate=true} is set.
     *
     * @param module      module name, such as {@code iam}
     * @param forcedTypes column types specific to the module; {@code TIMESTAMPTZ} is always mapped to {@code Instant}
     */
    public static void verifyCommittedClasses(String module, ForcedType... forcedTypes) throws Exception {
        if (!Files.isDirectory(SOURCES)) {
            throw new IllegalStateException("Run this test with the module as the working directory");
        }
        String packageName = "io.github.joe830507.mercato." + module + ".internal.jooq";
        boolean regenerate = Boolean.getBoolean("jooq.regenerate");
        Path target = regenerate ? SOURCES : SCRATCH;
        generate(module, packageName, target, forcedTypes);

        Map<String, String> generated = filesIn(target, packageName);
        if (generated.isEmpty()) {
            throw new AssertionError("jOOQ generated no classes for module '" + module + "'");
        }
        if (!regenerate) {
            requireSameFiles(module, generated, filesIn(SOURCES, packageName));
        }
    }

    /** Maps a text column to an enum by constant name. {@code column} is a regular expression for {@code table.column}. */
    public static ForcedType enumColumn(String column, Class<? extends Enum<?>> type) {
        return new ForcedType()
                .withUserType(type.getName())
                .withEnumConverter(true)
                .withIncludeExpression(".*\\." + column);
    }

    private static void generate(String module, String packageName, Path target, ForcedType... forcedTypes)
            throws Exception {
        String schema = "mercato_" + module;
        try (PostgreSQLContainer postgres = MercatoContainers.newPostgresContainer()) {
            postgres.start();
            Flyway.configure()
                    .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                    .schemas(schema)
                    .locations("classpath:db/migration/" + module)
                    .load()
                    .migrate();
            GenerationTool.generate(new Configuration()
                    .withLogging(Logging.WARN)
                    .withJdbc(new Jdbc()
                            .withUrl(postgres.getJdbcUrl())
                            .withUser(postgres.getUsername())
                            .withPassword(postgres.getPassword()))
                    .withGenerator(new Generator()
                            .withDatabase(new Database()
                                    .withInputSchema(schema)
                                    .withExcludes("flyway_schema_history")
                                    .withForcedTypes(new ForcedType()
                                            .withName("INSTANT")
                                            .withIncludeTypes("(?i:timestamp.* with time zone|timestamptz.*)"))
                                    .withForcedTypes(forcedTypes))
                            // Unused, and self-referencing foreign keys make their names clash.
                            .withGenerate(new Generate()
                                    .withImplicitJoinPathsToOne(false)
                                    .withImplicitJoinPathsToMany(false)
                                    .withImplicitJoinPathsManyToMany(false))
                            .withTarget(new Target()
                                    .withPackageName(packageName)
                                    .withDirectory(target.toString()))));
        }
    }

    private static void requireSameFiles(
            String module, Map<String, String> generated, Map<String, String> committed) {
        var differing = new TreeSet<>(generated.keySet());
        differing.addAll(committed.keySet());
        differing.removeIf(file -> Objects.equals(generated.get(file), committed.get(file)));
        if (!differing.isEmpty()) {
            throw new AssertionError("""
                    Committed jOOQ classes of module '%s' do not match its migrations: %s
                    Regenerate them with the command in docs/adr/ADR-0012 and commit the result.\
                    """.formatted(module, differing));
        }
    }

    /** Line endings are normalized because Git may check files out with CRLF on Windows. */
    private static Map<String, String> filesIn(Path root, String packageName) throws IOException {
        Path directory = root.resolve(packageName.replace('.', '/'));
        Map<String, String> files = new TreeMap<>();
        if (Files.isDirectory(directory)) {
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.filter(Files::isRegularFile).toList()) {
                    files.put(directory.relativize(path).toString(), Files.readString(path).replace("\r\n", "\n"));
                }
            }
        }
        return files;
    }
}
