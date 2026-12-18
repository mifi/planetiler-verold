package org.openmaptiles.search;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Text as names are compared, the same as the app's {@code folded()} (packages/schema/src/names.ts): lower case,
 * decomposed, marks dropped, and the letters with no accent to take off written as they are typed without them
 * ("tromso" for Tromsø, "strasse" for Straße), and final sigma as sigma. Build and client must agree, so this changes
 * only with that function.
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
}
