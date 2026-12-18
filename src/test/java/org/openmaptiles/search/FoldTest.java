package org.openmaptiles.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class FoldTest {

  /** The corpus the app's words() and keys test too: each line's input, its words and its keys. */
  @Test
  void testWordsAndKeysAsTheApp() throws Exception {
    List<String> lines;
    try (var in = FoldTest.class.getResourceAsStream("/search/words.tsv")) {
      lines = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).lines()
        .filter(l -> !l.startsWith("#") && !l.isEmpty()).toList();
    }
    assertTrue(lines.size() > 40);
    for (String line : lines) {
      String[] cols = line.split("\t", -1);
      assertEquals(cols[1], Fold.nameKey(cols[0]), cols[0]);
      assertEquals(cols[1].isEmpty() ? List.of() : List.of(cols[1].split(" ")), Fold.words(cols[0]), cols[0]);
      assertEquals(cols[2].isEmpty() ? List.of() : List.of(cols[2].split(" ")), Fold.keys(cols[0]), cols[0]);
    }
  }

  @Test
  void testWholeKeyIsTheWordsTogether() {
    assertEquals("karljohansgate", Fold.wholeKey("Karl Johans gate"));
    assertEquals("karljohansgate", Fold.wholeKey("Karl Johansgate"));
    assertEquals("", Fold.wholeKey(" -- "));
  }
}
