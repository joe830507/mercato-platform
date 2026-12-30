package io.github.joe830507.mercato.iam.internal.sync;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Clock;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Always present, even when neither worker is configured. The start time bounds first-sample alerts. */
@Component
class IamMonitoring implements MeterBinder {

    private final long started;
    private final boolean sync;
    private final boolean pull;

    IamMonitoring(Environment environment, Clock clock) {
        started = clock.instant().getEpochSecond();
        sync = environment.getProperty("mercato.iam.sync.enabled", Boolean.class, false);
        pull = environment.getProperty("mercato.iam.event-pull.enabled", Boolean.class, false);
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder("mercato_iam_started_seconds", this, monitor -> monitor.started)
                .tags("sync", Boolean.toString(sync), "pull", Boolean.toString(pull))
                .register(registry);
    }
}
