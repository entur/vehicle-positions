package org.entur.vehicles.data;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * lineRef, lineName and the catalogue queries' codespaceId used to be regular expressions, which
 * let one client keep a thread busy for hours. They are now exact values, lists and wildcards.
 */
class ValueFilterTest {

  private static ValueFilter compile(String filter) {
    return ValueFilter.forRef("lineRef", filter);
  }

  @ParameterizedTest
  @CsvSource(quoteCharacter = '"', value = {
          // exact
          "TST:Line:1, TST:Line:1, true", "TST:Line:1, TST:Line:12, false", "TST:Line:1, XTST:Line:1, false",
          "tst, TST, false",
          // lists
          "TST:Line:1|TST:Line:2, TST:Line:2, true", "TST:Line:1|TST:Line:2, TST:Line:3, false",
          // wildcards
          "TST:Line:*, TST:Line:1, true", "TST:Line:*, TST:Line:, true", "TST:Line:*, SKY:Line:1, false",
          "*sentrum*, Bergen sentrum - Lagunen, true", "*sentrum*, Bergen, false", "*, anything, true", "*, \"\", true",
          "*:Line:1, TST:Line:1, true", "*:Line:1, TST:Line:12, false", "T*:L*:1*, TST:Line:12, true",
          "*ab, aab, true", "*aab*b, aaabxb, true", "a*a, a, false", "**a**, bab, true",
          "TST:Line:1|SKY:*, SKY:Line:7, true", "TST:Line:1|SKY:*, TST:Line:1, true", "TST:Line:1|SKY:*, TST:Line:7, false",
          // the wildcard clients used while this was a regular expression
          "TST:Line:.*, TST:Line:1, true", ".*sentrum.*, Bergen sentrum - Lagunen, true", ".*, anything, true"})
  void matches(String filter, String value, boolean expected) {
    assertThat(compile(filter).matches(value)).isEqualTo(expected);
  }

  @Test
  void noFilterIsNull() {
    assertThat(compile(null)).isNull();
  }

  @ParameterizedTest
  @ValueSource(strings = {"RUT:Line:(1|2)", "RUT:Line:[0-9]", "RUT:Line:1+", "RUT:Line:1?", "^RUT:Line:1", "RUT:Line:1.", "RUT:Line:..*", "RUT.Line.1", "RUT:Line:1$",
          "RUT:Line:\\d", "RUT:Line:1{2}", "(?i)sentrum", ".*?"})
  void otherRegularExpressionSyntaxIsRejectedWithAnExplanation(String filter) {
    assertThatThrownBy(() -> compile(filter))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("lineRef").hasMessageContaining("*").hasMessageContaining("|");
  }

  /** Of the 4,756 line names in December 2026, 45 have parentheses or brackets and 119 a full stop */
  @ParameterizedTest
  @CsvSource(quoteCharacter = '"', value = {
          "Launes (Hidra) - Kvellandstran, Launes (Hidra) - Kvellandstran, true",
          "Launes (Hidra) - Kvellandstran, Launes Hidra - Kvellandstran, false",
          "*(Hidra)*, Launes (Hidra) - Kvellandstran, true", "A [B] C|D (E), D (E), true",
          // cut off in the export
          "Svea - Buret - Høknes U (Østby, Svea - Buret - Høknes U (Østby, true", "Flisa-Kongsvinger Vestsiden), Flisa-Kongsvinger Vestsiden), true",
          "via fv. 800, via fv. 800, true", "via fv. 800, via fvX 800, false", "*fv. 8*, via fv. 800, true"})
  void namesTakeParenthesesBracketsAndFullStopsLiterally(String filter, String value, boolean expected) {
    assertThat(ValueFilter.forName("lineName", filter).matches(value)).isEqualTo(expected);
  }

  @ParameterizedTest
  @ValueSource(strings = {"(Oslo|Bergen)", "Oslo (S|Bussterminal).*", "[A|B]", "(?i)oslo", "Oslo.+", "Oslo \\(S\\)", "a{2}", "^Oslo$"})
  void namesStillRejectWhatLooksLikeARegularExpression(String filter) {
    assertThatThrownBy(() -> ValueFilter.forName("lineName", filter))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("lineName").hasMessageContaining("*").hasMessageContaining("|");
  }

  @Test
  void aListCanBeLong() {
    StringBuilder list = new StringBuilder("TST:Line:1");
    for (int i = 0; i < 5_000; i++) {
      list.append("|SKY:Line:").append(1000 + i);
    }
    assertThat(compile(list.toString()).matches("SKY:Line:5999")).isTrue();
    assertThat(compile(list.toString()).matches("SKY:Line:6000")).isFalse();
  }

  @Test
  void theNumberOfWildcardsInAListIsLimited() {
    // Unlike plain values, each of these is tried against every value
    String most = String.join("|", Collections.nCopies(ValueFilter.MAX_WILDCARD_VALUES, "RUT*"));
    assertThat(compile(most).matches("RUT:Line:1")).isTrue();
    assertThatThrownBy(() -> compile(most + "|SKY*")).isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("lineRef");
  }

  @ParameterizedTest
  @ValueSource(strings = {"*a", "*", "a*", "*.*"})
  void theWorstFilterIsStillFast(String repeated) {
    ValueFilter filter = ValueFilter.forName("lineName", repeated.repeat(1_000_000) + "b");
    String value = "a".repeat(200);
    assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
      for (int i = 0; i < 10_000; i++) {
        assertThat(filter.matches(value)).isFalse();
      }
    });
  }
}
