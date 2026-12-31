package io.github.joe830507.mercato.catalog.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import io.github.joe830507.mercato.catalog.api.CatalogText;
import io.github.joe830507.mercato.catalog.api.ProductImage;
import io.github.joe830507.mercato.catalog.api.SkuAttribute;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Normalization, spec keys and field rules; none of them needs a database. */
class CatalogRulesTest {

    @Test
    void normalizationFoldsWidthCaseAndEveryUnicodeSpace() {
        assertThat(CatalogText.normalize("\u3000ＡＢＣ\u00a0\u2003 Def\u0085")).isEqualTo("abc def");
        assertThat(CatalogText.normalize("① ㎏")).isEqualTo("1 kg");
        // U+001C is whitespace to Character.isWhitespace but not Unicode White_Space.
        assertThat(CatalogText.trim("\u2028 a b \u001c")).isEqualTo("a b \u001c");
        assertThat(CatalogText.trim("\u3000\u00a0")).isEmpty();
    }

    @Test
    void specKeyMatchesTheDocumentedValues() {
        assertThat(SpecKey.of(List.of()))
                .isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        String sizeAndColor = "47348feb4770060eaf09fee86978fe0971fdc59a9e4bbd2025f3c97e88708a1b";
        assertThat(SpecKey.of(List.of(new SkuAttribute("尺寸", "L"), new SkuAttribute("顏色", "黑"))))
                .isEqualTo(sizeAndColor);
        assertThat(SpecKey.of(List.of(new SkuAttribute(" 顏色 ", "黑"), new SkuAttribute("尺寸", "ｌ"))))
                .isEqualTo(sizeAndColor);
        assertThat(SpecKey.of(List.of(new SkuAttribute("a", "1:b"))))
                .isNotEqualTo(SpecKey.of(List.of(new SkuAttribute("a:1", "b"))));
    }

    @Test
    void textIsTrimmedAndCountedInCodePoints() {
        assertThat(Fields.title("\u3000" + "😀".repeat(200) + " ")).isEqualTo("😀".repeat(200));
        assertThatIllegalArgumentException().isThrownBy(() -> Fields.title("😀".repeat(201)));
        assertThatIllegalArgumentException().isThrownBy(() -> Fields.title("\u3000"));
        assertThatIllegalArgumentException().isThrownBy(() -> Fields.title("a\nb"));
        assertThatIllegalArgumentException().isThrownBy(() -> Fields.title("a\ud800"));
        assertThat(Fields.description("a\r\n\tb")).isEqualTo("a\r\n\tb");
        assertThatIllegalArgumentException().isThrownBy(() -> Fields.description("a\u0000"));
        assertThat(Fields.brand("\u00a0")).isNull();
        assertThatIllegalArgumentException().isThrownBy(
                () -> Fields.attributes(List.of(new SkuAttribute("a", "1"), new SkuAttribute("Ａ", "2"))));
        assertThatIllegalArgumentException().isThrownBy(() -> Fields.skuCode("a b"));
    }

    @Test
    void atMostTenImagesExactlyOnePrimary() {
        ProductImage primary = new ProductImage("https://images.example.com/a.jpg", true);
        ProductImage other = new ProductImage("https://images.example.com/b.jpg", false);

        assertThat(Fields.images(List.of())).isEmpty();
        assertThatIllegalArgumentException().isThrownBy(() -> Fields.images(List.of(other)));
        assertThatIllegalArgumentException().isThrownBy(() -> Fields.images(List.of(primary, primary)));
        assertThatIllegalArgumentException().isThrownBy(() -> Fields.images(
                java.util.stream.Stream.concat(java.util.stream.Stream.of(primary),
                        java.util.Collections.nCopies(10, other).stream()).toList()));
    }

    @ParameterizedTest
    @CsvSource({
        "https://images.example.com/a.jpg?w=1#x, https://images.example.com/a.jpg?w=1#x",
        "HTTPS://images.example.com:443/a, HTTPS://images.example.com:443/a",
        "https://圖片.example.com/a.jpg, https://xn--ldss64d.example.com/a.jpg"
    })
    void acceptableImageUrlsAreKeptWithAnAsciiHost(String url, String stored) {
        assertThat(Fields.imageUrl(url)).isEqualTo(stored);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "http://images.example.com/a", "//images.example.com/a", "https://user@images.example.com/a",
        "https://images.example.com:8443/a", "https://example/a", "https://127.0.0.1/a", "https://127.0.0.0x1/",
        "https://2130706433/", "https://[::1]/", "https://１２７.0.0.1/", "https://foo.localhost/",
        "https://a.local/", "https://a.INTERNAL/", "https://images.example.com./a", "https://images.example.com/a b",
        "https://images.example.com\\a", "https://images%2eexample.com/a", "https:images.example.com", ""
    })
    void unacceptableImageUrlsAreRejected(String url) {
        assertThatIllegalArgumentException().isThrownBy(() -> Fields.imageUrl(url));
    }

    @Test
    void imageUrlsHaveAtMost2048Characters() {
        String base = "https://images.example.com/";

        assertThat(Fields.imageUrl(base + "a".repeat(2048 - base.length()))).hasSize(2048);
        assertThatIllegalArgumentException().isThrownBy(
                () -> Fields.imageUrl(base + "a".repeat(2049 - base.length())));
    }
}
