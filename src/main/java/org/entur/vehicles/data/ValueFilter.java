package org.entur.vehicles.data;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A client's filter on a ref or a name, such as {@code lineRef}: an exact value, a list of values
 * separated by |, or values with * as a wildcard for any text, also none. It is case-sensitive.
 *
 * <p>These were regular expressions, though that was never documented. They run for every vehicle
 * in a query and every update in a subscription, on threads that serve many other clients, and a
 * few characters from one client could keep such a thread busy for hours. {@code .*} is still
 * read as *, as the likeliest use. Other regular expression syntax is rejected where it can be
 * told apart from a value, so that clients using it are told rather than left without results.
 * It cannot always be: in a name, "." and "[ab]" are now literal, and "10*" starts with 10.
 */
public final class ValueFilter {

  /** Values with a wildcard are each tried in turn; plain ones are looked up, and not limited */
  static final int MAX_WILDCARD_VALUES = 100;

  /** Refs have letters, digits and : _ - only */
  private static final String NOT_IN_REFS = "\\^$?+{}()[].";
  /** Names can have full stops, and places in parentheses: Launes (Hidra) - Kvellandstran */
  private static final String NOT_IN_NAMES = "\\^$?+{}";

  private static final Pattern WILDCARDS = Pattern.compile("\\*{2,}");

  private final Set<String> values;
  private final List<String> wildcards;

  private ValueFilter(Set<String> values, List<String> wildcards) {
    this.values = values;
    this.wildcards = wildcards;
  }

  /**
   * A filter on a ref or a codespace id.
   *
   * @param argument the GraphQL argument it came from, for the error message
   * @return null if {@code filter} is null
   * @throws IllegalArgumentException if it is not supported; clients get the message as a
   *                                  BAD_REQUEST
   */
  public static ValueFilter forRef(String argument, String filter) {
    return parse(argument, filter, NOT_IN_REFS);
  }

  /** A filter on a name; otherwise as {@link #forRef} */
  public static ValueFilter forName(String argument, String filter) {
    return parse(argument, filter, NOT_IN_NAMES);
  }

  private static ValueFilter parse(String argument, String filter, String notAllowed) {
    if (filter == null) {
      return null;
    }
    // A run of * means the same as one, but would be walked for every value
    String simplified = WILDCARDS.matcher(filter.replace(".*", "*")).replaceAll("*");
    if (simplified.chars().anyMatch(c -> notAllowed.indexOf(c) >= 0)) {
      throw notSupported(argument, "The characters " + notAllowed + " are not allowed; use * in their place");
    }
    Set<String> values = new HashSet<>();
    List<String> wildcards = new ArrayList<>();
    String[] list = simplified.split("\\|", -1);
    for (String value : list) {
      // (A|B) is not a list of two names. A single name can be unbalanced: some are cut off
      if (list.length > 1 && (!balanced(value, '(', ')') || !balanced(value, '[', ']'))) {
        throw notSupported(argument, "Parentheses and brackets must be closed within each value of a list");
      }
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

  private static IllegalArgumentException notSupported(String argument, String reason) {
    return new IllegalArgumentException(argument + " does not support regular expressions. Use an exact value, "
            + "a list of values separated by |, or * as a wildcard. " + reason);
  }

  private static boolean balanced(String value, char open, char close) {
    int depth = 0;
    for (int i = 0; i < value.length() && depth >= 0; i++) {
      char c = value.charAt(i);
      depth += c == open ? 1 : c == close ? -1 : 0;
    }
    return depth == 0;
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
   * could take instead, the last one can too. The time is bounded by the length of the value
   * squared, however long the wildcard is: under 2 µs for the longest line name, 75 characters.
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
