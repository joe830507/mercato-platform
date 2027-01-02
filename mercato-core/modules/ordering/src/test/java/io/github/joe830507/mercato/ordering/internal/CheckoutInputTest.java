package io.github.joe830507.mercato.ordering.internal;

import static org.assertj.core.api.Assertions.*;

import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

class CheckoutInputTest {
    private final ObjectMapper json = new ObjectMapper();
    private final CheckoutLimits limits = new CheckoutLimits(50, 99);
    private static final String LINE = """
            {"skuId":"sku","quantity":99,"expectedPriceMinor":100}
            """;
    private static final String BODY = """
            {"items":[%s],"recipient":{"name":" 王 ","phone":"＋８８６ ９１２-３４５-６７８","address":" 12345 "}}
            """;

    CheckoutInput parse(String body) {
        return CheckoutInput.parse("buyer", "key", json.readTree(body), limits);
    }

    void invalid(String body) {
        assertThatThrownBy(() -> parse(body)).isInstanceOf(CheckoutInput.Invalid.class);
    }

    @Test
    void canonicalContentAndRedaction() {
        String other = LINE.replace("\"sku\"", "\"b\"");
        var a = parse(BODY.formatted(LINE + "," + other));
        var b = parse(BODY.formatted(other + "," + LINE).replace("＋８８６ ９１２-３４５-６７８", "0912345678")
                .replace(" 王 ", "王").replace("\"items\"", "\"buyerId\":\"x\",\"expectedPriceVersion\":3,\"items\""));
        assertThat(a.hash()).isEqualTo(b.hash());
        assertThat(a.recipient().phone()).isEqualTo("0912345678");
        assertThat(a.toString() + a.recipient()).doesNotContain("王", "0912345678", "12345");
        assertThat(parse(BODY.formatted(LINE)).hash()).isNotEqualTo(parse(BODY.formatted(LINE)
                .replace("12345", "123456")).hash());
        for (String key : new String[]{null, "", "bad/key", "a b", "a".repeat(65)}) {
            assertThatThrownBy(() -> CheckoutInput.parse("buyer", key, json.readTree(BODY.formatted(LINE)), limits))
                    .isInstanceOf(CheckoutInput.Invalid.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "1.0", "1e0", "true", "null", "\"1\"", "9223372036854775808"})
    void onlyPositiveIntegralNumbers(String value) {
        invalid(BODY.formatted(LINE.replace("99", value)));
        invalid(BODY.formatted(LINE.replace("100", value)));
    }

    @Test
    void itemAndUnicodeLimits() {
        String lines = IntStream.range(0, 50).mapToObj(i -> LINE.replace("\"sku\"", "\"sku" + i + "\""))
                .collect(Collectors.joining(","));
        assertThat(parse(BODY.formatted(lines)).items()).hasSize(50);
        invalid(BODY.formatted(lines + "," + LINE));
        invalid(BODY.formatted(""));
        invalid(BODY.formatted(LINE + "," + LINE));
        invalid(BODY.formatted(LINE.replace("99", "100")));
        invalid(BODY.formatted(LINE.replace("expectedPriceMinor", "expectedPriceVersion")));
        invalid(BODY.formatted(LINE.replace("\"sku\"", "\"bad/sku\"")));
        var body = BODY.formatted(LINE);
        parse(body.replace("王", "😀".repeat(50)).replace("12345", "a".repeat(200)));
        for (String name : new String[]{" ", "😀".repeat(51), "x\\u0000", "x\\t"}) {
            invalid(body.replace("王", name));
        }
        for (String address : new String[]{"1234", "x".repeat(201), "abc\\nxyz"}) {
            invalid(body.replace("12345", address));
        }
        for (String phone : new String[]{"0212345678", "091234567", "09123456789", "+15678912345", "0812345678"}) {
            invalid(body.replace("＋８８６ ９１２-３４５-６７８", phone));
        }
        assertThatThrownBy(() -> new CheckoutLimits(null, 99)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new CheckoutLimits(101, 99)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new CheckoutLimits(50, 1000)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new CheckoutLimits(50, 0)).isInstanceOf(IllegalStateException.class);
    }
}
