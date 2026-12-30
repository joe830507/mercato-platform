package io.github.joe830507.mercato.iam.internal.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.github.joe830507.mercato.iam.internal.account.InvalidFieldException;
import io.github.joe830507.mercato.iam.internal.account.InvalidFieldException.Code;
import org.junit.jupiter.api.Test;

class ReasonRequestTest {

    private static final String EMOJI = "\uD83D\uDE00";

    @Test
    void lengthIsCheckedInCodePointsWithoutSurroundingWhitespace() {
        assertThat(new ReasonRequest(" \n離職\t停用處 ").validReason()).isEqualTo("離職\t停用處");
        assertThat(new ReasonRequest(EMOJI.repeat(500)).validReason()).isEqualTo(EMOJI.repeat(500));

        assertThat(codeOf("  1234  ")).isEqualTo(Code.TOO_SHORT);
        assertThat(codeOf(EMOJI.repeat(4))).isEqualTo(Code.TOO_SHORT);
        assertThat(codeOf(EMOJI.repeat(501))).isEqualTo(Code.TOO_LONG);
    }

    @Test
    void missingAndUnprintableReasonsAreRejected() {
        assertThat(codeOf(null)).isEqualTo(Code.REQUIRED);
        assertThat(codeOf(" \n\t ")).isEqualTo(Code.REQUIRED);
        assertThat(codeOf("\u0001\u0001\u0001\u0001\u0001")).isEqualTo(Code.INVALID_FORMAT);
        assertThat(codeOf("valid\u0000reason")).isEqualTo(Code.INVALID_FORMAT);
    }

    private static Code codeOf(String reason) {
        return catchThrowableOfType(InvalidFieldException.class, () -> new ReasonRequest(reason).validReason()).code();
    }
}
