package io.github.joe830507.mercato.search.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SearchTextTest {

    @ParameterizedTest
    @CsvSource(textBlock = """
            無線藍牙耳機,            無線藍牙耳機
            '  iPhone 15   Pro ',    iphone 15 pro
            ＵＳＢ－Ｃ６５Ｗ,         usb c65w
            WH-1000XM5(黑),          wh 1000xm5 黑
            "100%_純棉\\'T恤",        100 純棉 t恤
            😀耳機🎧,                耳機
            😀🎧!?,                  ''
            二〇二六,                二〇二六
            𠮷野家,                  𠮷野家
            """, quoteCharacter = '\'', delimiter = ',')
    void normalizesToLowerCaseWords(String text, String expected) {
        assertThat(SearchText.normalize(text)).isEqualTo(expected);
    }

    @Test
    void differentUnicodeSpellingsBecomeTheSame() {
        assertThat(SearchText.normalize("Cafe\u0301")).isEqualTo(SearchText.normalize("CAF\u00c9")).isEqualTo("caf\u00e9");
        assertThat(SearchText.normalize("耳\u200b機\u0000")).isEqualTo("耳機");
    }

    @Test
    void indexesCharactersAndAdjacentPairsWithinWords() {
        assertThat(SearchText.indexTokens("藍牙耳機 x5"))
                .containsExactlyInAnyOrder("藍", "牙", "耳", "機", "藍牙", "牙耳", "耳機", "x", "5", "x5");
        assertThat(SearchText.indexTokens("𠮷野")).containsExactlyInAnyOrder("𠮷", "野", "𠮷野");
        assertThat(SearchText.indexTokens("")).isEmpty();
    }

    @Test
    void queriesByPairsExceptForSingleCharacters() {
        assertThat(SearchText.queryTokens(List.of("藍牙耳機", "鍋"))).containsExactlyInAnyOrder("藍牙", "牙耳", "耳機", "鍋");
        assertThat(SearchText.isProvenByTokens("耳機")).isTrue();
        assertThat(SearchText.isProvenByTokens("𠮷野")).isTrue();
        assertThat(SearchText.isProvenByTokens("藍耳機")).isFalse();
    }
}
