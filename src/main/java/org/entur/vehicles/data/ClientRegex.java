package org.entur.vehicles.data;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A regular expression written by a client, such as the {@code lineRef} and {@code lineName}
 * filters.
 *
 * <p>It can run for every vehicle in a query and every update in a subscription, on threads that
 * serve many other clients. With java.util.regex a few characters from one client could keep such
 * a thread busy for hours, or overflow its stack. RE2/J does not backtrack: its time is bounded
 * by the size of the expression times the length of the value. The size is bounded here.
 *
 * <p>Clients write java.util.regex syntax, as they always have. What RE2/J writes differently is
 * translated. What it lacks, or would silently read as something else, is rejected: lookaround,
 * backreferences, possessive quantifiers and atomic groups, intersections and unions of character
 * classes, and the flags x, d and U. One difference remains: (?i) also ignores the case of
 * letters outside ASCII, for which java.util.regex needs (?iu).
 */
public final class ClientRegex {

  /** Of an expression; plain lists are not limited */
  static final int MAX_LENGTH = 2_000;

  /**
   * In RE2/J instructions, at most a few per character. The slowest expressions of this size take
   * about 0.7 ms per value.
   */
  static final int MAX_SIZE = 1_000;

  /**
   * RE2/J writes out counted repeats before it can tell the size, and nested ones multiply:
   * ((a{1000}){1000}){1000} fills the heap. This bounds the instructions that can take.
   */
  private static final long MAX_EXPANSION = 500_000;

  /** Each \p class, also when repeated, can hold 3.5 kB for as long as the expression is in use */
  private static final long MAX_UNICODE_CLASSES = 100;

  /** Expressions larger than this are slow enough that their results are remembered */
  private static final int REMEMBER_RESULTS_SIZE = 50;

  /** More than twice the lines there are. Beyond it, expressions are matched every time. */
  private static final int MAX_REMEMBERED = 10_000;

  private static final String META_CHARACTERS = "\\^$.?*+()[]{}";

  private static final java.util.regex.Pattern REPEAT =
          java.util.regex.Pattern.compile("\\{([0-9]+)(?:,([0-9]*))?}");

  private static final String HORIZONTAL_SPACE =
          " \\t\\x{a0}\\x{1680}\\x{180e}\\x{2000}-\\x{200a}\\x{202f}\\x{205f}\\x{3000}";

  private static final Map<String, String> POSIX_CLASSES = Map.ofEntries(
          Map.entry("Lower", "lower"), Map.entry("Upper", "upper"), Map.entry("ASCII", "ascii"),
          Map.entry("Alpha", "alpha"), Map.entry("Digit", "digit"), Map.entry("Alnum", "alnum"),
          Map.entry("Punct", "punct"), Map.entry("Graph", "graph"), Map.entry("Print", "print"),
          Map.entry("Blank", "blank"), Map.entry("Cntrl", "cntrl"), Map.entry("XDigit", "xdigit"),
          Map.entry("Space", "space"));

  /** The alternatives of a plain list, A|B|C; null for an expression */
  private final Set<String> literals;
  private final Pattern pattern;
  /** null when matching is cheaper than remembering */
  private final Map<String, Boolean> results;

  private ClientRegex(Set<String> literals, Pattern pattern) {
    this.literals = literals;
    this.pattern = pattern;
    this.results = pattern != null && pattern.programSize() > REMEMBER_RESULTS_SIZE ? new ConcurrentHashMap<>() : null;
  }

  /**
   * @param argument the GraphQL argument it came from, for the error message
   * @return null if {@code regex} is null
   * @throws IllegalArgumentException if it is malformed, not supported or too large; clients get
   *                                  the message as a BAD_REQUEST
   */
  public static ClientRegex compile(String argument, String regex) {
    if (regex == null) {
      return null;
    }
    if (regex.chars().noneMatch(c -> META_CHARACTERS.indexOf(c) >= 0)) {
      return new ClientRegex(Set.copyOf(Arrays.asList(regex.split("\\|", -1))), null);
    }
    if (regex.length() > MAX_LENGTH || expandsTooMuch(regex)) {
      throw tooLarge(argument);
    }
    Pattern pattern;
    try {
      pattern = Pattern.compile(new Translation(regex).translate());
    } catch (PatternSyntaxException | UnsupportedSyntaxException e) {
      throw new IllegalArgumentException(
              "Invalid or unsupported regular expression in " + argument + ": " + e.getMessage(), e);
    } catch (StackOverflowError e) {
      throw tooLarge(argument);
    }
    if (pattern.programSize() > MAX_SIZE) {
      throw tooLarge(argument);
    }
    return new ClientRegex(null, pattern);
  }

  /**
   * An upper bound, as if all repeats were nested in each other around the whole expression. It
   * looks at the text only: working out the nesting could be fooled, with the heap at stake.
   */
  private static boolean expandsTooMuch(String regex) {
    long repeats = 1;
    var matcher = REPEAT.matcher(regex);
    while (matcher.find()) {
      String max = matcher.group(2) == null || matcher.group(2).isEmpty() ? matcher.group(1) : matcher.group(2);
      if (max.length() > 6) {
        return true;
      }
      repeats *= Math.max(1, Integer.parseInt(max));
      if (repeats * regex.length() > MAX_EXPANSION) {
        return true;
      }
    }
    long unicodeClasses = regex.split("\\\\[pP]", -1).length - 1;
    return unicodeClasses * repeats > MAX_UNICODE_CLASSES;
  }

  private static IllegalArgumentException tooLarge(String argument) {
    return new IllegalArgumentException("The regular expression in " + argument + " is too large");
  }

  /** Whether the whole of {@code value} matches */
  public boolean matches(String value) {
    if (literals != null) {
      return literals.contains(value);
    }
    if (results == null) {
      return pattern.matches(value);
    }
    Boolean known = results.get(value);
    if (known == null) {
      known = pattern.matches(value);
      if (results.size() < MAX_REMEMBERED) {
        results.put(value, known);
      }
    }
    return known;
  }

  private static final class UnsupportedSyntaxException extends RuntimeException {
    UnsupportedSyntaxException(String message) {
      super(message);
    }
  }

  /** Of one expression from java.util.regex to RE2/J syntax */
  private static final class Translation {

    private final String in;
    private final StringBuilder out = new StringBuilder();
    private int i;
    private boolean inClass;

    Translation(String in) {
      this.in = in;
    }

    String translate() {
      while (i < in.length()) {
        char c = in.charAt(i);
        if (c == '\\') {
          escape();
        } else if (inClass) {
          inClass(c);
        } else if (c == '[') {
          openClass();
        } else if (c == '(' && in.startsWith("(?", i)) {
          groupWithFlags();
        } else if (c == '{' && !REPEAT.matcher(in).region(i, in.length()).lookingAt()) {
          throw new UnsupportedSyntaxException("malformed repeat at " + i);
        } else {
          copy(1);
        }
      }
      return out.toString();
    }

    private void copy(int length) {
      out.append(in, i, i + length);
      i += length;
    }

    private void replace(int length, String with) {
      out.append(with);
      i += length;
    }

    private void openClass() {
      copy(in.startsWith("[^", i) ? 2 : 1);
      if (in.startsWith("]", i)) {
        throw new UnsupportedSyntaxException("] first in a character class; write \\]");
      }
      inClass = true;
    }

    private void inClass(char c) {
      if (c == '[') {
        throw new UnsupportedSyntaxException("[ in a character class; write \\[");
      }
      if (in.startsWith("&&", i)) {
        throw new UnsupportedSyntaxException("&& in a character class");
      }
      inClass = c != ']';
      copy(1);
    }

    private void groupWithFlags() {
      int end = i + 2;
      while (end < in.length() && (Character.isLetter(in.charAt(end)) || in.charAt(end) == '-')) {
        end++;
      }
      boolean flags = end > i + 2 && end < in.length() && (in.charAt(end) == ')' || in.charAt(end) == ':');
      if (!flags) {
        copy(2);
        return;
      }
      String letters = in.substring(i + 2, end);
      if (letters.matches(".*[xdU].*")) {
        throw new UnsupportedSyntaxException("flags in (?" + letters + ")");
      }
      // RE2/J always folds the case of all letters, which is what u asks for
      letters = letters.replace("u", "");
      if (letters.endsWith("-")) {
        letters = letters.substring(0, letters.length() - 1);
      }
      boolean group = in.charAt(end) == ':';
      replace(end + 1 - i, letters.isEmpty() && !group ? "" : "(?" + letters + (group ? ":" : ")"));
    }

    private void escape() {
      if (i + 1 == in.length()) {
        throw new UnsupportedSyntaxException("trailing \\");
      }
      switch (in.charAt(i + 1)) {
        case 'Q' -> quote();
        case 'u' -> unicodeEscape();
        case 'p', 'P' -> property();
        case 'h' -> replace(2, inClass ? HORIZONTAL_SPACE : "[" + HORIZONTAL_SPACE + "]");
        case 'Z' -> replace(2, "\\z");
        // Both read these, but differently
        case 'v', '0' -> throw new UnsupportedSyntaxException(in.substring(i, i + 2));
        default -> copy(2);
      }
    }

    private void quote() {
      if (inClass) {
        throw new UnsupportedSyntaxException("\\Q in a character class");
      }
      int end = in.indexOf("\\E", i + 2);
      String quoted = in.substring(i + 2, end < 0 ? in.length() : end);
      replace(quoted.length() + (end < 0 ? 2 : 4), Pattern.quote(quoted));
    }

    private void unicodeEscape() {
      String hex = in.substring(i + 2, Math.min(i + 6, in.length()));
      if (!hex.matches("[0-9a-fA-F]{4}")) {
        throw new UnsupportedSyntaxException("malformed \\u at " + i);
      }
      if (Character.isSurrogate((char) Integer.parseInt(hex, 16))) {
        throw new UnsupportedSyntaxException("surrogate \\u" + hex);
      }
      replace(6, "\\x{" + hex + "}");
    }

    private void property() {
      int end = in.indexOf('}', i);
      if (!in.startsWith("{", i + 2) || end < 0) {
        copy(2);
        return;
      }
      String name = in.substring(i + 3, end);
      boolean negated = in.charAt(i + 1) == 'P';
      String posix = POSIX_CLASSES.get(name);
      if (posix != null) {
        String item = "[:" + (negated ? "^" : "") + posix + ":]";
        replace(end + 1 - i, inClass ? item : "[" + item + "]");
      } else {
        // Scripts and categories; RE2/J rejects what it does not know
        replace(end + 1 - i, (negated ? "\\P{" : "\\p{") + (name.startsWith("Is") ? name.substring(2) : name) + "}");
      }
    }
  }
}
