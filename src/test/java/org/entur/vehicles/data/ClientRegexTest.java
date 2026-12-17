package org.entur.vehicles.data;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Clients write these expressions. They must not be able to harm other clients, and an expression
 * that worked with java.util.regex must either mean the same or be rejected - never quietly match
 * something else.
 */
class ClientRegexTest {

  private static final List<String> VALUES = List.of(
          "", "a", "b", "z", "]", "TST:Line:1", "TST:Line:12", "ATB:Line:2_77", "SKY:Line:1",
          "Bergen sentrum - Lagunen", "BÆRUM - Sentrum", "Bærum - Sentrum", "Tromsø", "TROMSØ", "a b", "a\u00a0b",
          "A&B", "12", "x|y", "Linje 5 (ekspress)");

  private static ClientRegex compile(String regex) {
    return ClientRegex.compile("lineRef", regex);
  }

  // --- harm

  @ParameterizedTest
  @ValueSource(strings = {"((a{1000}){1000}){1000}", "((a{200}){200}){200}", "((((a{60}){60}){60}){60}){60}",
          "[]((a{1000}){1000}){1000}", "(((a{999,1000}){1000,}){1000})"})
  void nestedRepeatsAreRejectedBeforeTheyAreExpanded(String regex) {
    // Expanding the first one takes 5 s and then fails with an OutOfMemoryError on a 2 GB heap
    assertTimeoutPreemptively(Duration.ofMillis(500), () ->
            assertThatThrownBy(() -> compile(regex)).isInstanceOf(IllegalArgumentException.class));
  }

  @Test
  void anExpressionThatWouldHoldMegabytesIsRejected() {
    // Each \pL keeps its own table of ranges: 3 MB for as long as the subscription is open
    assertThatThrownBy(() -> compile("\\pL".repeat(900))).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void anExpensiveExpressionRunsOncePerValue() {
    // 0.7 ms per match: for every update of a subscription that would fill a thread
    ClientRegex regex = compile("(?:.*){1,300}z");
    String value = "Bergen sentrum - Lagunen via Danmarks plass og Nesttun";
    assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
      for (int i = 0; i < 100_000; i++) {
        assertThat(regex.matches(value)).isFalse();
      }
    });
    assertThat(regex.matches(value + "z")).isTrue();
  }

  // --- lists

  @Test
  void aPlainListHasNoPracticalSizeLimit() {
    String[] codespaces = {"RUT", "ATB", "SKY", "KOL", "VOT", "INN", "AKT"};
    StringBuilder list = new StringBuilder("TST:Line:1");
    for (int i = 0; i < 2_000; i++) {
      list.append('|').append(codespaces[i % codespaces.length]).append(":Line:").append(1000 + i);
    }
    ClientRegex regex = compile(list.toString());
    assertThat(regex.matches("TST:Line:1")).isTrue();
    assertThat(regex.matches("RUT:Line:1000")).isTrue();
    assertThat(regex.matches("RUT:Line:1001")).isFalse();
    assertThat(regex.matches("TST:Line:12")).isFalse();
  }

  // --- same meaning as java.util.regex

  @ParameterizedTest
  @ValueSource(strings = {
          "", "a", "a|", "|a", "a|b|z", "TST:Line:1", "TST:Line:.*", "(TST|SKY):Line:[0-9]+", "TST:Line:1|SKY:Line:.*",
          ".*Line.*", "(?i).*sentrum.*", "(?i)bergen.*", "^TST.*$", "\\ATST.*\\z", ".*\\Z", "[^a]", "[a-b]", "[\\]]", "[a\\[\\]]",
          "\\d+", "\\w+:\\w+:\\w+", "a\\sb", "a\\hb", "\\QA&B\\E", "\\Q12\\E|\\Qa\\E", "\\Qx|y\\E", "x\\|y", ".*\\(ekspress\\)",
          "(?iu).*ø", "(?u)a", "(?iu:troms)Ø", "(?i:tst):Line:1", "(?u-i)a", "Troms\\u00f8", "B\\u00e6rum.*", "[\\u00e6\\u00f8a]",
          "\\p{Upper}+:.*", "\\p{Lower}", "\\p{Alpha}", "[\\p{Upper}\\p{Digit}:]+Line:1", "\\P{Upper}", "[^\\p{Alpha}]", "\\p{Alnum}+", "\\p{Punct}",
          "\\p{L}+", "\\p{IsL}+", "\\p{Lu}.*", "\\p{IsLatin}+", "[\\p{L}]+", "[\\h]", "A&B", "[&]", "A[&]B", ".{2}", "[0-9]{1,2}", ".{1,}"})
  void theseExpressionsMeanTheSameAsInJava(String regex) {
    Pattern java = Pattern.compile(regex);
    ClientRegex client = compile(regex);
    for (String value : VALUES) {
      assertThat(client.matches(value)).as("%s on '%s'", regex, value).isEqualTo(java.matcher(value).matches());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {
          // Read differently by RE2/J, without an error
          "[a-z&&[^b]]", "[a-z&&a]", "[A-Z&&[^X]]+:Line:.*", "[a[bz]]", "[[:alpha:]]", "(?U)\\w+", "(?U:\\w+)", "\\v", "[\\v]", "\\ud83d\\ude00",
          // Not supported by it
          "(?!TST).*", "(?<=a)b", "(a)\\1", "a*+", "(?>a)", "(?x) a", "\\R", "\\p{javaUpperCase}", "\\p{IsAlphabetic}", "\\0101",
          // Malformed
          "(", "[A", "a{2", "\\", "\\u12", "\\p{Upper", "[\\Q"})
  void theseExpressionsAreRejectedWithAnExplanation(String regex) {
    assertThatThrownBy(() -> compile(regex))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("lineRef");
  }
}
