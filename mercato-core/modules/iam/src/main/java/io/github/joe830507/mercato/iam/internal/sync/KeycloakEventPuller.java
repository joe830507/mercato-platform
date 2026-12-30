package io.github.joe830507.mercato.iam.internal.sync;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.internal.security.LogSanitizer;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakEventCursorRepository.Cursor;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import tools.jackson.databind.JsonNode;

/**
 * Copies login and admin events from Keycloak to the audit logs (ADR-0010). Several instances may run it: a lease
 * lets one at a time pull each kind of event of each realm. No transaction or lock is open while it calls Keycloak.
 *
 * <p>Runs on its own threads for the same reason as {@link KeycloakSyncWorker}.
 */
class KeycloakEventPuller implements DisposableBean {

    static final String LAG_METRIC = "mercato_iam_event_pull_lag_seconds";
    static final String GAP_METRIC = "mercato_iam_event_pull_gap_total";
    static final String SETTINGS_MISMATCH_METRIC = "mercato_iam_event_settings_mismatch_total";
    static final String LOGIN_FAILED_METRIC = "mercato_iam_login_failed_total";
    static final String ACCOUNT_LOCKED_METRIC = "mercato_iam_account_locked_total";

    /** How long Keycloak keeps events. Must match {@code eventsExpiration} and {@code adminEventsExpiration}. */
    static final Duration RETENTION = Duration.ofDays(7);
    static final int PAGE_SIZE = 100;

    /** Catches events that Keycloak stored a little after they happened. */
    private static final Duration OVERLAP = Duration.ofMinutes(5);
    /** Must be longer than two times {@link #STEP_TIMEOUT}, so only an instance that has stopped loses it. */
    private static final Duration LEASE = Duration.ofSeconds(60);
    /** Limits everything read from Keycloak for one page. */
    private static final Duration STEP_TIMEOUT = Duration.ofSeconds(20);
    /** Each UTC day is read again this long after it ended. */
    private static final Duration DAILY_CHECK_DELAY = Duration.ofHours(1);
    private static final Duration GAUGE_INTERVAL = Duration.ofSeconds(5);

    private static final Logger log = LoggerFactory.getLogger(KeycloakEventPuller.class);

    private record Source(ActorRealm realm, KeycloakEventStream stream) {
    }

    private final KeycloakEventCursorRepository cursors;
    private final KeycloakEventRecorder recorder;
    private final Map<ActorRealm, KeycloakAdminClient> readers;
    private final Map<ActorRealm, KeycloakAdminClient> syncClients;
    private final Duration pollInterval;
    private final Clock clock;
    private final MeterRegistry meters;
    private final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    private final List<Source> sources = new ArrayList<>();
    private final Map<Source, Instant> lastSuccess = new ConcurrentHashMap<>();
    /** Up to when anonymous login failures were logged, so that a repeated pull does not log them again. */
    private final Map<ActorRealm, Instant> loggedUntil = new ConcurrentHashMap<>();
    private volatile boolean stopping;

    /**
     * @param readers     clients that may read events
     * @param syncClients the clients with which this application changes Keycloak
     */
    KeycloakEventPuller(
            KeycloakEventCursorRepository cursors,
            KeycloakEventRecorder recorder,
            Map<ActorRealm, KeycloakAdminClient> readers,
            Map<ActorRealm, KeycloakAdminClient> syncClients,
            Duration pollInterval,
            Clock clock,
            MeterRegistry meters
    ) {
        this.cursors = cursors;
        this.recorder = recorder;
        this.readers = readers;
        this.syncClients = syncClients;
        this.pollInterval = pollInterval;
        this.clock = clock;
        this.meters = meters;
        Instant started = clock.instant();
        for (ActorRealm realm : ActorRealm.values()) {
            // Registered now, so that the first increment is visible as one.
            counter(LOGIN_FAILED_METRIC, realm);
            counter(ACCOUNT_LOCKED_METRIC, realm);
            for (KeycloakEventStream stream : KeycloakEventStream.values()) {
                Source source = new Source(realm, stream);
                sources.add(source);
                lastSuccess.put(source, started);
                streamCounter(GAP_METRIC, source);
                streamCounter(SETTINGS_MISMATCH_METRIC, source);
                Gauge.builder(LAG_METRIC, () -> lagSeconds(source))
                        .description("Time since Keycloak events were last pulled completely")
                        .tag("realm", realm.realmName())
                        .tag("stream", stream.name())
                        .register(meters);
            }
        }
        // One extra thread, so the gauge stays current while all others wait for Keycloak.
        scheduler.setPoolSize(sources.size() + 1);
        scheduler.setThreadNamePrefix("keycloak-events-");
        scheduler.setDaemon(true);
        // Lets a running pull end after its current page and release its lease.
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationMillis(STEP_TIMEOUT.plusSeconds(5).toMillis());
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        scheduler.initialize();
        for (Source source : sources) {
            scheduler.scheduleWithFixedDelay(() -> pull(source.realm(), source.stream()), pollInterval);
        }
        scheduler.scheduleWithFixedDelay(this::refreshLag, GAUGE_INTERVAL);
    }

    @Override
    public void destroy() {
        stopping = true;
        scheduler.shutdown();
    }

    /**
     * Pulls everything since the last complete pull. After a failure the next call starts over from the same place,
     * and events stored already are skipped.
     *
     * @return whether the pull was complete
     */
    boolean pull(ActorRealm realm, KeycloakEventStream stream) {
        Source source = new Source(realm, stream);
        Cursor cursor = null;
        try {
            Optional<Cursor> claimed = stopping ? Optional.empty() : cursors.claim(realm, stream, pollInterval, LEASE);
            if (claimed.isEmpty()) {
                return false;
            }
            cursor = claimed.get();
            pull(source, cursor);
            return true;
        } catch (KeycloakEventRecorder.LeaseLostException ex) {
            log.warn("Keycloak event pull stopped, another instance has taken over: realm={}, stream={}",
                    realm.realmName(), stream);
            return false;
        } catch (KeycloakSyncException ex) {
            log.atLevel(ex.needsAttention() ? Level.ERROR : Level.WARN).log(
                    "KEYCLOAK_EVENT_PULL_FAILURE: realm={}, stream={}, error={}; trying again",
                    realm.realmName(), stream, ex.getMessage());
        } catch (RuntimeException ex) {
            log.error("KEYCLOAK_EVENT_PULL_FAILURE: could not store events; trying again: realm={}, stream={}",
                    realm.realmName(), stream, ex);
        }
        release(cursor);
        return false;
    }

    private void release(Cursor cursor) {
        if (cursor == null) {
            return;
        }
        try {
            cursors.release(cursor);
        } catch (RuntimeException ex) {
            log.warn("Could not release a Keycloak event lease, it will expire: {}", ex.getClass().getSimpleName());
        }
    }

    private void pull(Source source, Cursor cursor) {
        checkSettings(source);
        Instant until = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Instant retained = until.minus(RETENTION);
        Instant pulledUntil = cursor.pulledUntil();
        pullRange(source, cursor, pulledUntil == null ? retained : pulledUntil.minus(OVERLAP), until);
        if (pulledUntil != null && dayToCheck(pulledUntil).isBefore(dayToCheck(until))) {
            checkDay(source, cursor, dayToCheck(until));
        }

        boolean gap = pulledUntil != null && pulledUntil.isBefore(retained);
        recorder.complete(cursor, until, gap ? retained : null);
        if (gap) {
            streamCounter(GAP_METRIC, source).increment();
            log.error("AUDIT_EVENT_GAP: Keycloak events have expired before they were pulled:"
                    + " realm={}, stream={}, from={}, to={}",
                    source.realm().realmName(), source.stream(), pulledUntil, retained);
        }
    }

    /** The last UTC day that ended at least {@link #DAILY_CHECK_DELAY} before the given time. */
    private static LocalDate dayToCheck(Instant time) {
        return LocalDate.ofInstant(time.minus(DAILY_CHECK_DELAY), ZoneOffset.UTC).minusDays(1);
    }

    /** Reads a whole day again to find events that the regular pulls have missed. */
    private void checkDay(Source source, Cursor cursor, LocalDate day) {
        Instant from = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        int missed = pullRange(source, cursor, from, from.plus(Duration.ofDays(1)).minusMillis(1));
        if (missed > 0) {
            streamCounter(GAP_METRIC, source).increment(missed);
            log.error("AUDIT_EVENT_MISSED: the daily check has added {} Keycloak events that regular pulls missed:"
                    + " realm={}, stream={}, day={}", missed, source.realm().realmName(), source.stream(), day);
        }
    }

    /**
     * Stores all events of a period, page by page.
     *
     * <p>Each page starts at the time of the last event of the page before instead of skipping a number of events:
     * Keycloak deletes expired events meanwhile, which would shift all others and hide some. If a page holds nothing but one millisecond, it is read again in
     * twice the size.
     *
     * @return how many events were new
     */
    private int pullRange(Source source, Cursor cursor, Instant from, Instant to) {
        Instant logAfter = later(cursor.pulledUntil(), loggedUntil.get(source.realm()));
        Set<String> previousPage = Set.of();
        String syncUserId = null;
        int added = 0;
        int size = PAGE_SIZE;
        while (true) {
            if (stopping) {
                throw new KeycloakSyncException("STOPPED", false);
            }
            long deadline = System.nanoTime() + STEP_TIMEOUT.toNanos();
            KeycloakAdminClient.Events keycloak = readers.get(source.realm()).openEvents(deadline);
            List<JsonNode> page = source.stream() == KeycloakEventStream.USER
                    ? keycloak.userEvents(KeycloakEventRecorder.USER_EVENT_TYPES, from, to, size)
                    : keycloak.adminEvents(from, to, size);
            if (page.isEmpty()) {
                return added;
            }
            if (source.stream() == KeycloakEventStream.ADMIN && syncUserId == null) {
                syncUserId = syncClients.get(source.realm()).ownUserId(deadline);
            }

            List<JsonNode> stored = recorder.record(cursor, LEASE, page, syncUserId);
            added += stored.size();
            if (source.stream() == KeycloakEventStream.USER) {
                stored.forEach(event -> report(source.realm(), event));
                reportAnonymousFailures(source.realm(), page, previousPage, logAfter);
            }

            if (page.size() < size) {
                return added;
            }
            Instant last = KeycloakEventRecorder.timeOf(page.getLast());
            if (last.isAfter(from)) {
                from = last;
                size = PAGE_SIZE;
            } else {
                size *= 2;
            }
            previousPage = page.stream()
                    .map(event -> KeycloakEventRecorder.text(event, "id")).collect(Collectors.toSet());
        }
    }

    /**
     * These have no audit log that would tell whether they were seen before. So only those after the last complete
     * pull are logged. One that Keycloak stored just after that pull, but which happened before, is left out.
     */
    private void reportAnonymousFailures(ActorRealm realm, List<JsonNode> page, Set<String> previousPage,
                                         Instant after) {
        page.stream()
                .filter(KeycloakEventRecorder::isAnonymousLoginFailure)
                .filter(event -> after == null || KeycloakEventRecorder.timeOf(event).isAfter(after))
                .filter(event -> !previousPage.contains(KeycloakEventRecorder.text(event, "id")))
                .forEach(event -> report(realm, event));
        loggedUntil.merge(realm, KeycloakEventRecorder.timeOf(page.getLast()), KeycloakEventPuller::later);
    }

    /** The log is what alerts on many failures from one address are built on, so it needs the address. */
    private void report(ActorRealm realm, JsonNode event) {
        String type = KeycloakEventRecorder.text(event, "type");
        if (type.equals("USER_DISABLED_BY_TEMPORARY_LOCKOUT")) {
            counter(ACCOUNT_LOCKED_METRIC, realm).increment();
        } else if (type.equals("LOGIN_ERROR")) {
            counter(LOGIN_FAILED_METRIC, realm).increment();
            log.warn("LOGIN_FAILED: realm={}, ip={}, error={}, account_known={}, occurred_at={}, event=kc_{}",
                    realm.realmName(),
                    LogSanitizer.sanitize(KeycloakEventRecorder.text(event, "ipAddress")),
                    LogSanitizer.sanitize(KeycloakEventRecorder.text(event, "error")),
                    !KeycloakEventRecorder.isAnonymousLoginFailure(event),
                    KeycloakEventRecorder.timeOf(event),
                    LogSanitizer.sanitize(KeycloakEventRecorder.text(event, "id")));
        }
    }

    /** Someone may have switched events off or keeps more personal data than intended. Pulls what there is anyway. */
    private void checkSettings(Source source) {
        JsonNode settings = readers.get(source.realm())
                .openEvents(System.nanoTime() + STEP_TIMEOUT.toNanos()).settings();
        List<String> wrong = new ArrayList<>();
        if (source.stream() == KeycloakEventStream.USER) {
            if (!settings.path("eventsEnabled").asBoolean(false)) {
                wrong.add("eventsEnabled");
            }
            if (settings.path("eventsExpiration").asLong(0) != RETENTION.toSeconds()) {
                wrong.add("eventsExpiration");
            }
            Set<String> types = settings.path("enabledEventTypes").valueStream()
                    .map(type -> type.asString("")).collect(Collectors.toSet());
            if (!types.containsAll(KeycloakEventRecorder.USER_EVENT_TYPES)) {
                wrong.add("enabledEventTypes");
            }
        } else {
            if (!settings.path("adminEventsEnabled").asBoolean(false)) {
                wrong.add("adminEventsEnabled");
            }
            if (settings.path("adminEventsDetailsEnabled").asBoolean(true)) {
                wrong.add("adminEventsDetailsEnabled");
            }
        }
        if (!wrong.isEmpty()) {
            streamCounter(SETTINGS_MISMATCH_METRIC, source).increment();
            log.error("KEYCLOAK_EVENT_SETTINGS_MISMATCH: audit logs may be incomplete until fixed:"
                    + " realm={}, settings={}", source.realm().realmName(), wrong);
        }
    }

    /** Keeps the last value when the database is unavailable, so the lag goes on rising. */
    void refreshLag() {
        try {
            for (Source source : sources) {
                cursors.lastSuccessAt(source.realm(), source.stream())
                        .ifPresent(time -> lastSuccess.put(source, time));
            }
        } catch (RuntimeException ex) {
            log.warn("Could not read when Keycloak events were last pulled: {}", ex.getClass().getSimpleName());
        }
    }

    private double lagSeconds(Source source) {
        return Math.max(0, Duration.between(lastSuccess.get(source), clock.instant()).toMillis() / 1000.0);
    }

    private Counter counter(String name, ActorRealm realm) {
        return meters.counter(name, "realm", realm.realmName());
    }

    private Counter streamCounter(String name, Source source) {
        return meters.counter(name, "realm", source.realm().realmName(), "stream", source.stream().name());
    }

    private static Instant later(Instant a, Instant b) {
        if (a == null || b == null) {
            return a == null ? b : a;
        }
        return a.isAfter(b) ? a : b;
    }
}
