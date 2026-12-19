package org.openmaptiles.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The word index's merge and lists, on a few parts. */
class WordIndexTest {
  @TempDir
  Path tmp;

  private static WordIndex.Part part(int kind, String type, String name, long numbers, long qid, double lat,
    double lon) {
    WordIndex.Part p = new WordIndex.Part();
    p.kind = kind;
    p.type = type;
    p.name = name;
    p.town = 0;
    p.qid = qid;
    p.numbers = numbers;
    p.points.add(new Shards.Point((int) Math.round(lon * 1e5), (int) Math.round(lat * 1e5)));
    if (numbers > 0) {
      p.refs.add(new WordIndex.Ref(p.points.getFirst(), 0, numbers));
    }
    return p;
  }

  @Test
  void testListsMergeAndWhatIsLeftOut() throws Exception {
    Path cities = tmp.resolve("cities500.txt");
    Files.writeString(cities, String.join("\t", "1001", "Alpha", "Alpha", "", "60.0", "10.0", "P", "PPL", "NO", "",
      "12", "", "", "", "50000", "", "", "Europe/Oslo", "2024-01-01") + "\n");
    Towns towns = Towns.load(cities, null);
    try (KeySort parts = new KeySort(tmp, "parts", 1 << 20); KeySort keys = new KeySort(tmp, "keys", 1 << 20)) {
      for (WordIndex.Part p : List.of(
        part(Shards.STREET, "residential", "Nedre gate", 2, 0, 60.01, 10.01),
        part(Shards.STREET, "residential", "Øvre gate", 1, 0, 60.02, 10.02),
        part(Shards.STREET, "residential", "Lille gate", 0, 0, 60.03, 10.03),
        part(Shards.PLACE, "hamlet", "Gate", 0, 0, 60.04, 10.04),
        // an address entry whose numbers join the street of its name and town
        part(Shards.ADDRESS, "", "Nedre gate", 3, 0, 60.05, 10.05),
        // paths and minor places with no numbers are left out, but a path with wikidata is kept
        part(Shards.STREET, "footway", "Stien", 0, 0, 60.06, 10.06),
        part(Shards.STREET, "footway", "Kongestien", 0, 99, 60.07, 10.07),
        part(Shards.PLACE, "locality", "Myra", 0, 0, 60.08, 10.08),
        // a village and a locality of its name and town, from two shards: one village
        part(Shards.PLACE, "locality", "Ekeberg", 0, 0, 60.09, 10.09),
        part(Shards.PLACE, "village", "Ekeberg", 0, 0, 60.10, 10.10))) {
        WordIndex.add(parts, p);
      }
      parts.finish();
      WordIndex words = new WordIndex(towns, (lon, lat) -> -1, 3, 200, 64_000, 0.5, tmp);
      words.merge(parts, keys, qid -> 0);
      keys.finish();
      Map<String, WordIndex.KeyList> lists = new HashMap<>();
      Map<String, WordIndex.Entry> entries = new HashMap<>();
      for (var list : words.lists(keys)) {
        lists.put(list.key(), list);
        list.kept().forEach(e -> entries.put(e.name, e));
      }
      // whole names first, then by importance; cut at most (3)
      var gate = lists.get("gate");
      assertEquals(List.of("Gate", "Nedre gate", "Øvre gate"), gate.kept().stream().map(e -> e.name).toList());
      assertEquals(4, gate.total());
      assertEquals(5, entries.get("Nedre gate").numbers);
      assertEquals(2, entries.get("Nedre gate").refs.size());
      assertFalse(entries.values().stream().anyMatch(e -> e.kind == Shards.ADDRESS), "the address entry is merged");
      assertFalse(entries.containsKey("Stien"));
      assertFalse(entries.containsKey("Myra"));
      assertEquals("village", entries.get("Ekeberg").type);
      // the importance bonus: a path -5, a path with wikidata +10; a tenth of its town's 50,000 is 37
      assertEquals(47, entries.get("Kongestien").importance);
      assertEquals(32, WordIndex.importance(Shards.STREET, "footway", 0, 0, 0, 50_000, 0));
      assertEquals(37, WordIndex.importance(Shards.STREET, "residential", 0, 0, 0, 50_000, 0));
      assertTrue(entries.get("Nedre gate").importance > entries.get("Øvre gate").importance);
    }
  }
}
