package org.entur.vehicles.data;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;

/**
 * A regular expression written by a client, matched against a line's ref or name.
 *
 * <p>It runs for every vehicle in a query and every update in a subscription, on threads that
 * serve many other clients. With java.util.regex a few characters from one client could keep such
 * a thread busy for hours, or overflow its stack. RE2/J does not backtrack: its time is bounded
 * by the size of the expression times the length of the value. In return it has no lookaround,
 * backreferences or possessive quantifiers; expressions that use them are rejected.
 */
final class LineRegex {

  /**
   * In RE2/J instructions: at most a few per character. 130 refs of one operator's lines
   * separated by | are about 400, as common prefixes are shared. Large expressions are slow even
   * in linear time - the worst of this size take about half a millisecond per value - and
   * overflow the stack at some tens of thousands.
   */
  static final int MAX_SIZE = 1_000;

  private final Pattern pattern;

  private LineRegex(Pattern pattern) {
    this.pattern = pattern;
  }

  /**
   * @param argument the GraphQL argument it came from, for the error message
   * @return null if {@code regex} is null
   * @throws IllegalArgumentException if it is malformed, not supported or too large; clients get
   *                                  the message as a BAD_REQUEST
   */
  static LineRegex compile(String argument, String regex) {
    if (regex == null) {
      return null;
    }
    Pattern pattern;
    try {
      pattern = Pattern.compile(regex);
    } catch (PatternSyntaxException e) {
      throw new IllegalArgumentException("Invalid or unsupported regular expression in " + argument + ": "
              + e.getMessage(), e);
    } catch (StackOverflowError e) {
      // Thousands of nested groups
      throw tooLarge(argument);
    }
    if (pattern.programSize() > MAX_SIZE) {
      throw tooLarge(argument);
    }
    return new LineRegex(pattern);
  }

  private static IllegalArgumentException tooLarge(String argument) {
    return new IllegalArgumentException("The regular expression in " + argument + " is too large");
  }

  /** Whether the whole of {@code value} matches */
  boolean matches(String value) {
    return pattern.matches(value);
  }
}
