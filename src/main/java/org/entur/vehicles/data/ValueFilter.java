package org.entur.vehicles.data;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A client's filter on a ref or a name, such as {@code lineRef}: an exact value, a list of values
 * separated by |, or values with * as a wildcard for any text, also none. It is case-sensitive.
 *
 * <p>These were regular expressions, though that was never documented. They run for every vehicle
 * in a query and every update in a subscription, on threads that serve many other clients, and a
 * few characters from one client could keep such a thread busy for hours. {@code .*} is still
 * read as *, as the likeliest use; other regular expression syntax is rejected, so that clients
 * using it are told rather than left without results.
 */
public final class ValueFilter {

  /** Values with a wildcard are each tried in turn; plain ones are looked up, and not limited */
  static final int MAX_WILDCARD_VALUES = 100;

  private static final String REGEX_CHARACTERS = "\\^$?+()[]{}";

  private final Set<String> values;
  private final List<String> wildcards;

  private ValueFilter(Set<String> values, List<String> wildcards) {
    this.values = values;
    this.wildcards = wildcards;
  }

  /**
   * @param argument the GraphQL argument it came from, for the error message
   * @return null if {@code filter} is null
   * @throws IllegalArgumentException if it is not supported; clients get the message as a
   *                                  BAD_REQUEST
   */
  public static ValueFilter compile(String argument, String filter) {
    if (filter == null) {
      return null;
    }
    if (filter.chars().anyMatch(c -> REGEX_CHARACTERS.indexOf(c) >= 0)) {
      throw new IllegalArgumentException(argument + " does not support regular expressions. Use an exact value, "
              + "a list of values separated by |, or * as a wildcard. The characters " + REGEX_CHARACTERS
              + " are not allowed; use * in their place");
    }
    Set<String> values = new HashSet<>();
    List<String> wildcards = new ArrayList<>();
    for (String value : filter.replace(".*", "*").split("\\|", -1)) {
      if (value.indexOf('*') < 0) {
        values.add(value);
      } else {
        wildcards.add(value);
      }
    }
    if (wildcards.size() > MAX_WILDCARD_VALUES) {
      throw new IllegalArgumentException(argument + " has more than " + MAX_WILDCARD_VALUES + " values with a wildcard");
    }
    return new ValueFilter(values, wildcards);
  }

  public boolean matches(String value) {
    if (values.contains(value)) {
      return true;
    }
    for (String wildcard : wildcards) {
      if (matches(wildcard, value)) {
        return true;
      }
    }
    return false;
  }

  /**
   * On a mismatch, only the last * needs to take one more character: whatever an earlier one
   * could take instead, the last one can too. So this takes at most the product of the lengths.
   */
  private static boolean matches(String wildcard, String value) {
    int w = 0;
    int v = 0;
    int lastStar = -1;
    int takenUntil = 0;
    while (v < value.length()) {
      if (w < wildcard.length() && wildcard.charAt(w) == '*') {
        lastStar = w++;
        takenUntil = v;
      } else if (w < wildcard.length() && wildcard.charAt(w) == value.charAt(v)) {
        w++;
        v++;
      } else if (lastStar >= 0) {
        w = lastStar + 1;
        v = ++takenUntil;
      } else {
        return false;
      }
    }
    while (w < wildcard.length() && wildcard.charAt(w) == '*') {
      w++;
    }
    return w == wildcard.length();
  }
}
