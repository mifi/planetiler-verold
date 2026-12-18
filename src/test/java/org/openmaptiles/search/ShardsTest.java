package org.openmaptiles.search;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ShardsTest {

  private static Shards.Point p(int lon5, int lat5) {
    return new Shards.Point(lon5, lat5);
  }

  @Test
  void testNameShardRoundTrip() {
    var shard = new Shards.NameShard(new Cells.Cell(10, 543, 297), List.of(
      new Shards.Label("Lillestrøm", 3147465), new Shards.Label("LILLESTRØM", 0), new Shards.Label("Volla", 0)),
      List.of(
        new Shards.NameEntry("Storgata", Shards.STREET, "primary", List.of("Storgt."), List.of(0, 2), 92,
          List.of(new Shards.NumberRef(p(1_104_747, 5_995_562), 0, 7)), List.of(p(1_104_720, 5_995_457),
            p(1_105_100, 5_995_900))),
        new Shards.NameEntry("Hyttesone H", Shards.ADDRESS, "", List.of(), List.of(0), 255,
          List.of(new Shards.NumberRef(p(-980_062, -5_900_669), 0, 7),
            new Shards.NumberRef(p(980_076, 5_900_075), 0, 7)),
          List.of(p(-980_062, -5_900_669))),
        new Shards.NameEntry("Volla", Shards.PLACE, "suburb", List.of(), List.of(0, 1), 0, List.of(),
          List.of(p(18_000_000, -8_500_000)))));
    byte[] raw = Shards.encode(shard);
    assertEquals(shard, Shards.decodeNames(raw));
    assertEquals(shard, Shards.decodeNames(Shards.gunzip(Shards.gzip(raw))));
  }

  @Test
  void testNumberShardRoundTrip() {
    var shard = new Shards.NumberShard(new Cells.Cell(15, 17_390, 9_525), List.of(
      new Shards.NumberEntry("Karl Johans gate", 3143244, List.of(new Shards.HouseNumber("1", p(1_074_957, 5_991_118)),
        new Shards.HouseNumber("22", p(1_074_033, 5_991_321)))),
      new Shards.NumberEntry("Ærøgade", 0, List.of(new Shards.HouseNumber("12 B", p(-1, -1))))));
    assertEquals(shard, Shards.decodeNumbers(Shards.encode(shard)));
  }

  @Test
  void testTownBucketRoundTrip() {
    var bucket = new Shards.TownBucket(41, List.of(
      new Shards.Town("Tromsø", "NO", "56", 41915, 3133880, p(1_895_510, 6_964_890)),
      new Shards.Town("Romsa", "", "", 0, 1, p(-17_999_999, -8_999_999))),
      List.of(new Shards.TownKey("romsa", 0), new Shards.TownKey("romsa", 1), new Shards.TownKey("tromso", 0)));
    assertEquals(bucket, Shards.decodeTowns(Shards.encode(bucket)));
  }

  @Test
  void testFormatAndLayerChecked() {
    var numbers = Shards.encode(new Shards.NumberShard(new Cells.Cell(0, 0, 0), List.of()));
    assertThrows(IllegalArgumentException.class, () -> Shards.decodeNames(numbers));
    byte[] future = numbers.clone();
    future[0] = (byte) (Shards.FORMAT + 1);
    assertThrows(IllegalArgumentException.class, () -> Shards.decodeNumbers(future));
  }

  @Test
  void testVarints() {
    long[] values = {0, 1, -1, 63, -64, 64, 127, 128, 300, -300, Integer.MAX_VALUE, Integer.MIN_VALUE, Long.MAX_VALUE,
      Long.MIN_VALUE};
    Bytes.Out out = new Bytes.Out();
    for (long v : values) {
      out.s(v);
    }
    out.u(Long.MAX_VALUE).str("").str("Straße").i32(-1_800_000_000);
    Bytes.In in = new Bytes.In(out.bytes());
    List<Long> back = new ArrayList<>();
    for (int i = 0; i < values.length; i++) {
      back.add(in.s());
    }
    assertEquals(List.of(0L, 1L, -1L, 63L, -64L, 64L, 127L, 128L, 300L, -300L, (long) Integer.MAX_VALUE,
      (long) Integer.MIN_VALUE, Long.MAX_VALUE, Long.MIN_VALUE), back);
    assertEquals(Long.MAX_VALUE, in.u());
    assertEquals("", in.str());
    assertEquals("Straße", in.str());
    assertEquals(-1_800_000_000, in.i32());
    // the zigzag order: 0, -1, 1, -2, 2
    assertArrayEquals(new byte[]{0, 1, 2, 3, 4}, new Bytes.Out().s(0).s(-1).s(1).s(-2).s(2).bytes());
  }

  @ParameterizedTest
  @CsvSource({
    "Tromsø, tromsø, tromso",
    "Straße, STRASSE, strasse",
    "Ærøskøbing, ærøskøbing, aeroskobing",
    "Łódź, lodz, lodz",
    "São Paulo, sao paulo, sao paulo",
    "Þingvellir, thingvellir, thingvellir",
    "Đakovo, dakovo, dakovo",
    "Karl Johans gate, karl johans gate, karl johans gate",
  })
  void testFolded(String a, String b, String folded) {
    assertEquals(folded, Fold.folded(a));
    assertEquals(folded, Fold.folded(b));
  }

  /** The corpus the app's folded() test checks too: each line's input and what both must fold it to. */
  @Test
  void testFoldedAsTheApp() throws Exception {
    List<String> lines;
    try (var in = ShardsTest.class.getResourceAsStream("/search/folded.tsv")) {
      lines = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).lines()
        .filter(l -> !l.startsWith("#") && !l.isEmpty()).toList();
    }
    assertTrue(lines.size() > 60);
    for (String line : lines) {
      String[] cols = line.split("\t", -1);
      assertEquals(cols[1], Fold.folded(cols[0]), cols[0]);
    }
  }

  @Test
  void testNaturalNumbers() {
    List<String> numbers = new ArrayList<>(List.of("10", "2B", "1", "2", "02A", "A", "2A", "100", "9"));
    numbers.sort(Shards::compareNumbers);
    assertEquals(List.of("A", "1", "2", "02A", "2A", "2B", "9", "10", "100"), numbers);
  }
}
