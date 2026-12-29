package io.github.joe830507.mercato.libs.testsupport;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Shared Testcontainers PostgreSQL 18.7 and Redis 7 container definitions for integration tests.
 */
public final class MercatoContainers {

    private static final DockerImageName POSTGRES_IMAGE = DockerImageName.parse("postgres:18.7-alpine");
    private static final DockerImageName REDIS_IMAGE = DockerImageName.parse("redis:7-alpine");

    private MercatoContainers() {
    }

    public static PostgreSQLContainer newPostgresContainer() {
        return new PostgreSQLContainer(POSTGRES_IMAGE)
                .withDatabaseName("mercato_test")
                .withUsername("mercato")
                .withPassword("mercato_test");
    }

    @SuppressWarnings("resource")
    public static GenericContainer<?> newRedisContainer() {
        return new GenericContainer<>(REDIS_IMAGE)
                .withExposedPorts(6379);
    }

    public static void registerProperties(
            DynamicPropertyRegistry registry,
            PostgreSQLContainer postgres,
            GenericContainer<?> redis
    ) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }
}
