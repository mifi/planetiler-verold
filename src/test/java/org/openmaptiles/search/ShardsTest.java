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

  private static final Shards.Region AKERSHUS = new Shards.Region("Akershus", "", 3162656);
  private static final Shards.Region MAINE = new Shards.Region("Maine", "ME", 4971068);

  private static Shards.Entry entry(String name, int kind, String type, List<String> aliases, List<Integer> labels,
    long numbers, List<Shards.Point> points, List<Shards.NumberRef> refs, int importance, long population) {
    return new Shards.Entry(name, kind, type, aliases, labels, numbers, points, refs, importance, population);
  }

  @Test
  void testNameShardRoundTrip() {
    var shard = new Shards.NameShard(new Cells.Cell(10, 543, 297), List.of(
      new Shards.Label("Lillestrøm", 3147465, "NO", AKERSHUS), new Shards.Label("LILLESTRØM", 0, "NO", null),
      new Shards.Label("Volla", 0, "NO", null), new Shards.Label("Portland", 4975802, "US", MAINE),
      new Shards.Label("", 0, "", null)),
      List.of(
        entry("Storgata", Shards.STREET, "primary", List.of("Storgt."), List.of(0, 2), 92,
          List.of(p(1_104_720, 5_995_457), p(1_105_100, 5_995_900)),
          List.of(new Shards.NumberRef(p(1_104_720, 5_995_457), 0, 7), new Shards.NumberRef(p(1_104_747, 5_995_562),
            4, 85)),
          63, 0),
        entry("Storgata", Shards.ADDRESS, "", List.of(), List.of(0), 255,
          List.of(p(-980_062, -5_900_669)), List.of(new Shards.NumberRef(p(-980_062, -5_900_669), 0, 7),
            new Shards.NumberRef(p(980_076, 5_900_075), 0, 248)),
          0, 0),
        entry("Volla", Shards.PLACE, "suburb", List.of(), List.of(0, 1), 0, List.of(p(18_000_000, -8_500_000)),
          List.of(), 255, 12_000),
        entry("Congress Street", Shards.STREET, "secondary", List.of(), List.of(3), 0,
          List.of(p(-17_999_999, 4_365_000)), List.of(), 1, 0)));
    byte[] raw = Shards.encode(shard);
    assertEquals(shard, Shards.decodeNames(raw));
    assertEquals(shard, Shards.decodeNames(Shards.gunzip(Shards.gzip(raw))));
  }

  @Test
  void testWordBucketRoundTrip() {
    var bucket = new Shards.WordBucket(41, List.of(new Shards.CutKey("gate", 3155), new Shards.CutKey("gata", 2001)),
      List.of(new Shards.Label("Oslo", 3143244, "NO", null), new Shards.Label("Paris", 2988507, "FR",
        new Shards.Region("Île-de-France", "", 3012874))),
      List.of(
        entry("Oslo", Shards.TOWN, "PPLC", List.of("Christiania"), List.of(0), 0, List.of(p(1_074_610, 5_991_270)),
          List.of(), 70, 1_082_575),
        entry("Tour Eiffel", Shards.POI, "attraction", List.of("Eiffel Tower"), List.of(1), 0,
          List.of(p(229_450, 4_885_830)), List.of(), 66, 0),
        entry("0150", Shards.POSTCODE, "postcode", List.of(), List.of(0), 412, List.of(p(1_075_000, 5_990_900)),
          List.of(), 42, 0),
        entry("Karl Johans gate", Shards.STREET, "pedestrian", List.of(), List.of(0), 120,
          List.of(p(1_074_200, 5_991_300)), List.of(new Shards.NumberRef(p(1_074_200, 5_991_300), 0, 120)), 57, 0)));
    byte[] raw = new Bytes.Out().raw(Shards.wordsHeader(41), false).raw(Shards.wordsBody(bucket), false).bytes();
    assertEquals(bucket, Shards.decodeWords(raw));
    assertEquals(bucket, Shards.decodeWords(Shards.gunzip(Shards.gzip(raw))));
  }

  @Test
  void testKeyListRoundTrip() {
    List<String> keys = List.of("", "0", "a", "al", "ala", "b", "ø", "丁", "丁目");
    assertEquals(keys, Shards.decodeKeys(Shards.encodeKeys(keys)));
    assertThrows(IllegalArgumentException.class, () -> Shards.decodeWords(Shards.encodeKeys(keys)));
  }

  @Test
  void testStringsFrontCoded() {
    // a shared prefix may end inside a character: "Øya" and "Østre" share one byte of Ø's two
    List<String> strings = List.of("", "Storgata", "Storgata", "Storgate", "Stor", "Øya", "Ørje", "Østre", "瀬田", "瀬");
    Bytes.Out out = new Bytes.Out();
    Shards.strs(out, strings);
    assertEquals(strings, Shards.strs(new Bytes.In(out.bytes()), strings.size()));
  }

  @Test
  void testNumberShardRoundTrip() {
    List<String> numbers = List.of("", "A", "0", "01", "1", "2", "2A", "2 B", "3-5", "3;4", "10", "10", "7", "١٢",
      "12345678901", "999999999", "1000000000", "4294967296");
    List<Shards.HouseNumber> houses = new ArrayList<>();
    for (int i = 0; i < numbers.size(); i++) {
      houses.add(new Shards.HouseNumber(numbers.get(i), p(1_074_957 + i, 5_991_118 - i)));
    }
    var shard = new Shards.NumberShard(new Cells.Cell(15, 17_390, 9_525), List.of(
      new Shards.NumberEntry("Karl Johans gate", 3143244, houses),
      new Shards.NumberEntry("Karl Johans gate", 0, List.of(new Shards.HouseNumber("1", p(-1, -1)))),
      new Shards.NumberEntry("Ærøgade", 0, List.of(new Shards.HouseNumber("12 B", p(-1, -1)))),
      new Shards.NumberEntry("Ærøvej", 0, List.of())));
    assertEquals(shard, Shards.decodeNumbers(Shards.encode(shard)));
  }

  @Test
  void testHouseNumbersAsDifferences() {
    Bytes.Out out = new Bytes.Out();
    long last = Shards.writeNumber(out, "2", 0);
    last = Shards.writeNumber(out, "2A", last);
    last = Shards.writeNumber(out, "10", last);
    last = Shards.writeNumber(out, "07", last);
    Shards.writeNumber(out, "9", last);
    // 2 = 0 + 2, no rest: 1 + 2·2; 2A: 1 + 2·0 + 1, "A"; 10: 1 + 2·8; 07: verbatim; 9 is below 10: verbatim
    assertArrayEquals(new byte[]{5, 2, 1, 'A', 17, 0, 2, '0', '7', 0, 1, '9'}, out.bytes());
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
