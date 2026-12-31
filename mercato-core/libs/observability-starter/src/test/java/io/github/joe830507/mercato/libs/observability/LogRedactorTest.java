package io.github.joe830507.mercato.libs.observability;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Every secret in these inputs contains {@code s3cr3t}, so one assertion finds any that is left. */
class LogRedactorTest {

    @ParameterizedTest
    @ValueSource(strings = {
        "password=s3cr3t",
        "password=s3cr3t,s3cr3t;s3cr3t",
        "new pwd: 's3cr3t with spaces' accepted",
        "client_secret => s3cr3t",
        "GET /callback?access_token=s3cr3t&state=1",
        "{\"refresh_token\":\"s3cr3t\",\"other\":1}",
        "{\"password\":\"abc\\\"s3cr3t\"}",
        "body={\\\"password\\\":\\\"s3cr3t\\\",\\\"a\\\":1}",
        "body={\\\"password\\\":\\\"abc\\\\\\\"s3cr3t\\\"}",
        "{\"password\":\"unterminated s3cr3t",
        "Authorization: Bearer s3cr3tTokenValue",
        "Authorization: Basic czNjcjN0czNjcjN0 s3cr3t",
        "Proxy-Authorization=Digest username=\"a\", response=\"s3cr3t\"",
        "{authorization=[Bearer s3cr3tTokenValue]}",
        "token=Bearer s3cr3t",
        "sent Bearer s3cr3tTokenValue upstream",
        "Cookie: theme=dark; JSESSIONID=s3cr3t; other=s3cr3t2",
        "Set-Cookie: a=1; Path=/; remember=s3cr3t",
        "X-Api-Key: s3cr3t",
        "headers[Authorization]=s3cr3t",
        "jdbc failed for postgres://mercato:s3cr3t@db:5432/mercato",
        "Parameters: [s3cr3t, 2]",
        "Batch entry 0 insert into t values ('s3cr3t') was aborted",
        "Key (email)=(s3cr3t) already exists.",
        "ERROR: bad row\n  Detail: Failing row contains (1, s3cr3t, (x),\ns3cr3t).",
        "Failing row contains (s3cr3t)",
    })
    void removesSecrets(String input) {
        assertThat(LogRedactor.redact(input)).contains("[REDACTED]").doesNotContain("s3cr3t").doesNotContain("czNj");
    }

    @Test
    void removesBase64CredentialsAndTokensWithoutAName() {
        String jwt = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ4In0.c2lnbmF0dXJl";

        assertThat(LogRedactor.redact("sent Basic dXNlcjpwYXNz")).isEqualTo("sent Basic [REDACTED]");
        assertThat(LogRedactor.redact("could not verify " + jwt)).isEqualTo("could not verify [REDACTED]");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "alice.smith+x@example.co.uk",
        "alice%40example.com",
        "使用者@example.com",
    })
    void removesEmailAddresses(String address) {
        for (String after : new String[] {" locked", ".", ". Next", "...", ".) done"}) {
            assertThat(LogRedactor.redact("account " + address + after))
                    .isEqualTo("account [REDACTED_EMAIL]" + after);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "ERROR: x Detail: Failing row contains (1, a). | ERROR: x Detail: Failing row contains [REDACTED]",
        "Failing row contains (1, a). | Failing row contains [REDACTED]",
        "DETAIL: Key (id)=(1) already exists. | DETAIL: [REDACTED]",
        "Authorization: Bearer abcdefgh123 | Authorization: [REDACTED]",
        "User[password=abc, name=bob] | User[password=[REDACTED], name=bob]",
    })
    void redactsEachPartOnce(String input, String expected) {
        assertThat(LogRedactor.redact(input)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Outbox event delivery failed; scheduled retry: event_id=0196, retry_count=1, last_error=IOException: reset",
        "Token expired",
        "Basic configuration loaded",
        "mercato.iam.sync.staff-client-secret is not set",
        "correlation_id=abc-123, partition_key=SKU-1",
    })
    void leavesOrdinaryMessagesAlone(String message) {
        assertThat(LogRedactor.redact(message)).isEqualTo(message);
    }

    @Test
    void staysFastOnLongInputThatAlmostMatches() {
        String word = "a".repeat(100_000);

        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            LogRedactor.redact(word);
            LogRedactor.redact(word + "@" + word);
            LogRedactor.redact("a.".repeat(50_000) + "@");
            LogRedactor.redact("x@" + "a.".repeat(50_000));
            LogRedactor.redact("password=".repeat(10_000));
            LogRedactor.redact("Basic ".repeat(10_000) + word);
        });
    }
}
