package io.github.joe830507.mercato.iam.internal.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class AuditTextSanitizerTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            憑證 eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2ln 已撤銷 | 憑證 [REDACTED] 已撤銷
            eyJhbGciOiJub25lIn0.eyJzdWIiOiIxIn0.                | [REDACTED]
            使用 Bearer abc.def-1，已撤銷                        | 使用 Bearer [REDACTED]，已撤銷
            header basic dXNlcjpwYXNz                            | header basic [REDACTED]
            Authorization: Bearer abc                            | Authorization: [REDACTED]
            token=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2ln      | token=[REDACTED]
            password=a,b;c!d 已重設                               | password=[REDACTED] 已重設
            Password：abc123，已重設                              | Password：[REDACTED]，已重設
            pass-word ＝ abc                                      | pass-word ＝ [REDACTED]
            {"clientSecret":"a b"}                               | {"clientSecret":[REDACTED]}
            password='a b' done                                  | password=[REDACTED] done
            Cookie: a=1; b=2 done                                | Cookie: [REDACTED] done
            recovery codes: ab-cd, ef-gh done                    | recovery codes: [REDACTED] done
            otp code: 123 456 done                               | otp code: [REDACTED] done
            cvv=123                                              | cvv=[REDACTED]
            card number: 4111 1111 1111 1112                     | card number: [REDACTED]
            卡號4111111111111111請退款                            | 卡號[REDACTED]請退款
            訂單 2026 4111-1111-1111-1111 7                      | 訂單 2026 [REDACTED] 7
            4222222222222                                        | [REDACTED]
            6304000000000000000                                  | [REDACTED]
            """)
    void redactsCredentialsInTheReason(String reason, String expected) {
        assertThat(AuditTextSanitizer.sanitizeReason(reason)).isEqualTo(new AuditTextSanitizer.Result(expected, 1));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "依工單 INC-20261230 申請處理", "4111111111111112", "411111111111", "41111111111111111111",
            "使用者忘記密碼", "token 已過期", "password reset requested", "已重設", "電話 0912-345-678"
    })
    void keepsOrdinaryReasons(String reason) {
        assertThat(AuditTextSanitizer.sanitizeReason(reason)).isEqualTo(new AuditTextSanitizer.Result(reason, 0));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            GET /x/eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2ln/y | GET /x/[REDACTED]/y
            GET /x/eyJhbGciOiJIUzI1NiJ9.eyJzdW                 | GET /x/[REDACTED]
            GET /x/eyJhbGciOiJI                                | GET /x/[REDACTED]
            GET /x/Bearer%20abc.def                            | GET /x/Bearer%20[REDACTED]
            """)
    void redactsTokensInPathsEvenWhenCutOff(String path, String expected) {
        assertThat(AuditTextSanitizer.redactTokens(path)).isEqualTo(new AuditTextSanitizer.Result(expected, 1));
    }

    @Test
    void redactsEveryCredentialAndCountsThem() {
        assertThat(AuditTextSanitizer.sanitizeReason("password=a token: b 4111111111111111 Bearer c"))
                .isEqualTo(new AuditTextSanitizer.Result(
                        "password=[REDACTED] token: [REDACTED] [REDACTED] Bearer [REDACTED]", 4));
    }

    @Test
    void redactsAPasswordThatContainsATokenCompletely() {
        assertThat(AuditTextSanitizer.sanitizeReason("password=eyJhbGciOi.eyJzdWIi.c2ln!tail").text())
                .isEqualTo("password=[REDACTED]");
    }

    @Test
    void controlCharactersCannotHideACredential() {
        assertThat(AuditTextSanitizer.sanitizeReason("pass\u0007word=a\u0000b\r\nnext\tline\u0085end").text())
                .isEqualTo("password=[REDACTED] next line end");
    }

    @Test
    void keepsNull() {
        assertThat(AuditTextSanitizer.sanitizeReason(null)).isEqualTo(new AuditTextSanitizer.Result(null, 0));
    }

    @Test
    void longHostileTextIsHandledQuickly() {
        for (String part : List.of("eyJ", "eyJaaaaa.", "1 ", "password", "p a s s w o r d ", "cookie=a; ", "Bearer ", "token=\"", "token ")) {
            assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> AuditTextSanitizer.sanitizeReason(part.repeat(2_000)), part);
        }
    }
}
