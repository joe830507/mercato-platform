package io.github.joe830507.mercato.iam.internal.sync;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class IamMonitoringTest {

    @Test
    void reportsTheSameBooleanSwitchesAsTheWorkersAndAStableStartTime() {
        var environment = new MockEnvironment();
        check(environment, "false", "false");
        environment.setProperty("mercato.iam.sync.enabled", "yes");
        check(environment, "true", "false");
        environment.setProperty("mercato.iam.event-pull.enabled", "1");
        check(environment, "true", "true");
        environment.setProperty("mercato.iam.sync.enabled", "off");
        check(environment, "false", "true");
    }

    private static void check(MockEnvironment environment, String sync, String pull) {
        var registry = new SimpleMeterRegistry();
        try {
            var clock = Clock.fixed(Instant.ofEpochSecond(12345), ZoneOffset.UTC);
            var monitoring = new IamMonitoring(environment, clock);
            monitoring.bindTo(registry);
            var gauge = registry.get("mercato_iam_started_seconds").tags("sync", sync, "pull", pull).gauge();
            assertThat(gauge.value()).isEqualTo(12345);
        } finally {
            registry.close();
        }
    }
}
