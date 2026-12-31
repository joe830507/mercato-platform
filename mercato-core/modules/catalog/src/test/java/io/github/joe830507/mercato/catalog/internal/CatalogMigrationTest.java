package io.github.joe830507.mercato.catalog.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

class CatalogMigrationTest {

    @Test
    void v3PreservesLegacyProductsAndSkusWhenUpgradeIsRefused() {
        try (PostgreSQLContainer postgres = MercatoContainers.newPostgresContainer()) {
            postgres.start();
            var dataSource = new DriverManagerDataSource(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            var flyway = Flyway.configure().dataSource(dataSource).schemas("mercato_catalog")
                    .locations("classpath:db/migration/catalog");
            flyway.target(MigrationVersion.fromVersion("2")).load().migrate();
            JdbcClient jdbc = JdbcClient.create(dataSource);
            jdbc.sql("""
                    INSERT INTO mercato_catalog.category (category_id, name, path, created_at)
                    VALUES ('cat_old', 'old', '{cat_old}', now())
                    """).update();
            jdbc.sql("""
                    INSERT INTO mercato_catalog.product
                        (product_id, category_id, title, description, status, version, created_at, updated_at)
                    VALUES ('prd_old', 'cat_old', 'old', '', 'DRAFT', 1, now(), now())
                    """).update();
            jdbc.sql("""
                    INSERT INTO mercato_catalog.sku
                        (sku_id, product_id, position, seller_id, spec_name, status,
                         price_minor, currency, price_version, created_at, updated_at)
                    VALUES ('sku_old', 'prd_old', 1, 'sel_self_operated', 'old', 'ACTIVE', 100, 'TWD', 1, now(), now())
                    """).update();

            String snapshot = """
                    SELECT jsonb_build_array(to_jsonb(c), to_jsonb(p), to_jsonb(s))::text
                      FROM mercato_catalog.category c
                      JOIN mercato_catalog.product p USING (category_id)
                      JOIN mercato_catalog.sku s USING (product_id)
                    """;
            String before = jdbc.sql(snapshot).query(String.class).single();
            assertThatThrownBy(() -> flyway.target(MigrationVersion.LATEST).load().migrate())
                    .isInstanceOf(FlywayException.class)
                    .hasMessageContaining("reset the development database");
            assertThat(jdbc.sql(snapshot).query(String.class).single()).isEqualTo(before);
            assertThat(jdbc.sql("""
                    SELECT version FROM mercato_catalog.flyway_schema_history
                     WHERE type = 'SQL' ORDER BY installed_rank
                    """).query(String.class).list()).containsExactly("1", "2");
        }
    }

    @Test
    void v3StopsOnOldDataAndLeavesEverythingAsItWas() {
        try (PostgreSQLContainer postgres = MercatoContainers.newPostgresContainer()) {
            postgres.start();
            var dataSource = new DriverManagerDataSource(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            var flyway = Flyway.configure().dataSource(dataSource).schemas("mercato_catalog")
                    .locations("classpath:db/migration/catalog");
            flyway.target(MigrationVersion.fromVersion("2")).load().migrate();
            JdbcClient jdbc = JdbcClient.create(dataSource);
            jdbc.sql("""
                    INSERT INTO mercato_catalog.category (category_id, name, path, created_at)
                    VALUES ('cat_old', 'old', '{cat_old}', now())
                    """).update();

            assertThatThrownBy(() -> flyway.target(MigrationVersion.LATEST).load().migrate())
                    .isInstanceOf(FlywayException.class)
                    .hasMessageContaining("reset the development database");

            assertThat(jdbc.sql("""
                    SELECT count(*) FROM information_schema.columns
                     WHERE table_schema = 'mercato_catalog' AND column_name IN ('name_key', 'sku_code', 'brand')
                    """).query(Long.class).single()).isZero();
            assertThat(jdbc.sql("SELECT name FROM mercato_catalog.category").query(String.class).list())
                    .containsExactly("old");

            jdbc.sql("DELETE FROM mercato_catalog.category").update();
            flyway.target(MigrationVersion.LATEST).load().migrate();
        }
    }
}
