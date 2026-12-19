package org.openmaptiles.search;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Text as names are compared, the same as the app's {@code folded()} (packages/schema/src/names.ts): lower case,
 * decomposed, marks dropped, and the letters with no accent to take off written as they are typed without them
 * ("tromso" for Tromsø, "strasse" for Straße), and final sigma as sigma; and the words of a name, its one identity
 * ({@link #nameKey}) and its word-index keys. Build and client must agree (docs/search-format.md, Names and identity;
 * the corpora folded.tsv and words.tsv), so these change only with the format.
 */
public final class Fold {
  private static final Pattern MARKS = Pattern.compile("\\p{M}");

  private Fold() {}

  public static String folded(String text) {
    String decomposed = MARKS.matcher(Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFD))
      .replaceAll("");
    StringBuilder out = null;
    for (int i = 0; i < decomposed.length(); i++) {
      char c = decomposed.charAt(i);
      String plain = switch (c) {
        case 'ø' -> "o";
        case 'æ' -> "ae";
        case 'œ' -> "oe";
        case 'ß' -> "ss";
        case 'ł' -> "l";
        case 'đ', 'ð' -> "d";
        case 'þ' -> "th";
        case 'ı' -> "i";
        case 'ħ' -> "h";
        // final sigma: Java and JS lower-case a capital sigma before punctuation differently
        case 'ς' -> "σ";
        default -> null;
      };
      if (plain != null && out == null) {
        out = new StringBuilder(decomposed.length() + 4).append(decomposed, 0, i);
      }
      if (out != null) {
        if (plain != null) {
          out.append(plain);
        } else {
          out.append(c);
        }
      }
    }
    return out == null ? decomposed : out.toString();
  }

  /** The apostrophes {@link #words} splits at, and that a word with them inside is also a key joined across. */
  private static final String APOSTROPHES = "'\u2019\u02BC`\u00B4\u02BB\u2018";

  private static boolean apostrophe(int c) {
    return APOSTROPHES.indexOf(c) >= 0;
  }

  /** A letter ({@code \p{L}}) or a digit ({@code \p{N}}), as JS's regular expressions say. */
  private static boolean letterOrDigit(int c) {
    return switch (Character.getType(c)) {
      case Character.UPPERCASE_LETTER, Character.LOWERCASE_LETTER, Character.TITLECASE_LETTER, Character.MODIFIER_LETTER, Character.OTHER_LETTER, Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER -> true;
      default -> false;
    };
  }

  /**
   * {@code folded(text)} split at every run of apostrophes and of characters that are neither letters nor digits, empty
   * parts dropped: "St. Olavs gate" is st, olavs, gate; "Rue de l'Odéon" is rue, de, l, odeon.
   */
  public static List<String> words(String text) {
    return split(folded(text), true);
  }

  private static List<String> split(String folded, boolean atApostrophes) {
    List<String> out = new ArrayList<>();
    int start = -1;
    for (int i = 0; i < folded.length();) {
      int c = folded.codePointAt(i);
      boolean inWord = letterOrDigit(c) ? !(atApostrophes && apostrophe(c)) : !atApostrophes && apostrophe(c);
      if (inWord && start < 0) {
        start = i;
      } else if (!inWord && start >= 0) {
        out.add(folded.substring(start, i));
        start = -1;
      }
      i += Character.charCount(c);
    }
    if (start >= 0) {
      out.add(folded.substring(start));
    }
    return out;
  }

  /** A name's identity wherever two names are compared as the same: its words joined by spaces. */
  public static String nameKey(String text) {
    return String.join(" ", words(text));
  }

  /** Its words written together: the key a name is found by as a whole ("Karl Johans gate": karljohansgate). */
  public static String wholeKey(String text) {
    return String.join("", words(text));
  }

  /**
   * The word-index keys of a name, sorted: its words; for two or more, also the words joined; for a word with
   * apostrophes inside, its parts joined; and in each of these, runs of a script written without spaces as their
   * two-character pieces.
   */
  public static List<String> keys(String text) {
    String folded = folded(text);
    List<String> words = split(folded, true);
    Set<String> keys = new LinkedHashSet<>(words);
    if (words.size() > 1) {
      keys.add(String.join("", words));
    }
    for (String token : split(folded, false)) {
      List<String> parts = split(token, true);
      if (parts.size() > 1) {
        keys.add(String.join("", parts));
      }
    }
    Set<String> out = new TreeSet<>();
    for (String key : keys) {
      pieces(key, out);
    }
    return new ArrayList<>(out);
  }

  /** A letter of a script written without spaces (Unicode Script property), or the long vowel mark ー. */
  private static boolean unspaced(int c) {
    if (!Character.isLetter(c)) {
      return false;
    }
    if (c == 0x30FC) {
      return true;
    }
    return switch (Character.UnicodeScript.of(c)) {
      case HAN, HIRAGANA, KATAKANA, THAI, LAO, KHMER, MYANMAR -> true;
      default -> false;
    };
  }

  /**
   * Adds a key with its runs of two or more unspaced letters as their two-character pieces; a lone one stays in the
   * text around it ("jr東"), as does the rest.
   */
  private static void pieces(String key, Set<String> out) {
    List<String> run = new ArrayList<>();
    StringBuilder other = new StringBuilder();
    for (int i = 0; i < key.length();) {
      int c = key.codePointAt(i);
      i += Character.charCount(c);
      if (unspaced(c) && (!run.isEmpty() || (i < key.length() && unspaced(key.codePointAt(i))))) {
        if (!other.isEmpty()) {
          out.add(other.toString());
          other.setLength(0);
        }
        run.add(Character.toString(c));
      } else {
        flush(run, out);
        other.appendCodePoint(c);
      }
    }
    flush(run, out);
    if (!other.isEmpty()) {
      out.add(other.toString());
    }
  }

  private static void flush(List<String> run, Set<String> out) {
    for (int i = 0; i + 1 < run.size(); i++) {
      out.add(run.get(i) + run.get(i + 1));
    }
    run.clear();
  }
}
