package org.openmaptiles.search;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * The search archive's tiles, as docs/search-format.md describes them: a name shard, a number shard, a word bucket and
 * the key list, each written column by column (all of one field, then the next) so that gzip finds like next to like.
 * Name shards and word buckets end with the same entry columns. Positions are in 1e-5 degrees, each written as the
 * difference from the one before it in its column.
 */
public final class Shards {
  /** The format number, in each tile and in the archive's metadata; a change a reader would misread bumps it. */
  public static final int FORMAT = 2;
  public static final int NAMES = 1, NUMBERS = 2, WORDS = 4, KEYS = 5;
  /** What an entry is. Name shards hold the first four; word buckets all. */
  public static final int STREET = 0, SQUARE = 1, PLACE = 2, ADDRESS = 3, TOWN = 4, POI = 5, POSTCODE = 6;

  private Shards() {}

  /** A position in 1e-5 degrees. */
  public record Point(int lon5, int lat5) {}

  /** A GeoNames first-level region: its name, its common abbreviation or "", its GeoNames id. */
  public record Region(String name, String abbr, long geonameId) {}

  /**
   * A label: its text, the GeoNames id of a cities500 town or 0, its country (ISO 3166-1 alpha-2) and region (or null).
   */
  public record Label(String text, long geonameId, String country, Region region) {}

  /**
   * Where {@code count} of an entry's house numbers are: the number shard at this point, its entry of this name
   * (nameKey) and of the geonameId of the label {@code label} (an index into the tile's label table).
   */
  public record NumberRef(Point point, int label, long count) {}

  /**
   * One entry. {@code labels} index the tile's label table, the nearest town's first; {@code points} has one at least.
   */
  public record Entry(String name, int kind, String type, List<String> aliases, List<Integer> labels, long numbers,
    List<Point> points, List<NumberRef> refs, int importance, long population) {}

  public record NameShard(Cells.Cell cell, List<Label> labels, List<Entry> entries) {}

  public record HouseNumber(String number, Point point) {}

  /** The house numbers of one street (or place) name around one town, in natural order. */
  public record NumberEntry(String name, long geonameId, List<HouseNumber> numbers) {}

  public record NumberShard(Cells.Cell cell, List<NumberEntry> entries) {}

  /** A key of a word bucket that lists only its first entries, and how many it has in all. */
  public record CutKey(String key, long total) {}

  public record WordBucket(int index, List<CutKey> cut, List<Label> labels, List<Entry> entries) {}

  private static final class Deltas {
    long lon = 0, lat = 0;

    void write(Bytes.Out out, Point p) {
      out.s(p.lon5() - lon).s(p.lat5() - lat);
      lon = p.lon5();
      lat = p.lat5();
    }

    Point read(Bytes.In in) {
      lon += in.s();
      lat += in.s();
      return new Point((int) lon, (int) lat);
    }
  }

  private static Bytes.Out header(int layer, Cells.Cell cell) {
    return new Bytes.Out().u(FORMAT).u(layer).u(cell.z()).u(cell.x()).u(cell.y());
  }

  private static void checkHeader(Bytes.In in, int layer) {
    long format = in.u(), got = in.u();
    if (format != FORMAT || got != layer) {
      throw new IllegalArgumentException(
        "not a format " + FORMAT + " tile of layer " + layer + ": " + format + "/" + got);
    }
  }

  private static Cells.Cell readCell(Bytes.In in, int layer) {
    checkHeader(in, layer);
    return new Cells.Cell(in.ui(), in.ui(), in.ui());
  }

  /** A sorted list of strings, front-coded: each as the bytes it shares with the one before and what it adds. */
  static void strs(Bytes.Out out, List<String> strings) {
    byte[] prev = new byte[0];
    for (String s : strings) {
      byte[] b = s.getBytes(StandardCharsets.UTF_8);
      int shared = Arrays.mismatch(prev, b);
      shared = shared < 0 ? b.length : shared;
      out.u(shared).raw(Arrays.copyOfRange(b, shared, b.length), true);
      prev = b;
    }
  }

  static List<String> strs(Bytes.In in, int n) {
    List<String> out = new ArrayList<>(n);
    byte[] prev = new byte[0];
    for (int i = 0; i < n; i++) {
      int shared = in.ui();
      byte[] added = in.bytes();
      byte[] b = Arrays.copyOf(prev, shared + added.length);
      System.arraycopy(added, 0, b, shared, added.length);
      out.add(new String(b, StandardCharsets.UTF_8));
      prev = b;
    }
    return out;
  }

  // ---- the entry columns: the end of a name shard and of a word bucket ----

  private static void encodeEntries(Bytes.Out out, List<Label> labels, List<Entry> entries) {
    Map<Region, Integer> regions = new LinkedHashMap<>();
    for (Label l : labels) {
      if (l.region() != null) {
        regions.putIfAbsent(l.region(), regions.size());
      }
    }
    out.u(regions.size());
    regions.keySet().forEach(r -> out.str(r.name()).str(r.abbr()).u(r.geonameId()));
    out.u(labels.size());
    labels.forEach(l -> out.str(l.text()).u(l.geonameId()).str(l.country()));
    labels.forEach(l -> out.u(l.region() == null ? 0 : 1 + regions.get(l.region())));
    Map<String, Integer> types = new LinkedHashMap<>();
    for (Entry e : entries) {
      types.putIfAbsent(e.type(), types.size());
    }
    out.u(types.size());
    types.keySet().forEach(out::str);
    out.u(entries.size());
    strs(out, entries.stream().map(Entry::name).toList());
    entries.forEach(e -> out.u(e.kind()).u(types.get(e.type())));
    for (Entry e : entries) {
      out.u(e.aliases().size());
      e.aliases().forEach(out::str);
    }
    for (Entry e : entries) {
      out.u(e.labels().size());
      e.labels().forEach(out::u);
    }
    entries.forEach(e -> out.u(e.numbers()));
    Deltas points = new Deltas();
    for (Entry e : entries) {
      out.u(e.points().size());
      e.points().forEach(p -> points.write(out, p));
    }
    for (Entry e : entries) {
      out.u(e.refs().size());
      Point first = e.points().getFirst();
      for (NumberRef r : e.refs()) {
        out.s(r.point().lon5() - first.lon5()).s(r.point().lat5() - first.lat5()).u(r.label()).u(r.count());
      }
    }
    entries.forEach(e -> out.u(e.importance()));
    entries.forEach(e -> out.u(e.population()));
  }

  private record Entries(List<Label> labels, List<Entry> entries) {}

  private static Entries decodeEntries(Bytes.In in) {
    List<Region> regions = new ArrayList<>();
    for (int i = in.ui(); i > 0; i--) {
      regions.add(new Region(in.str(), in.str(), in.u()));
    }
    int nl = in.ui();
    String[] text = new String[nl], country = new String[nl];
    long[] id = new long[nl];
    for (int i = 0; i < nl; i++) {
      text[i] = in.str();
      id[i] = in.u();
      country[i] = in.str();
    }
    List<Label> labels = new ArrayList<>(nl);
    for (int i = 0; i < nl; i++) {
      int r = in.ui();
      labels.add(new Label(text[i], id[i], country[i], r == 0 ? null : regions.get(r - 1)));
    }
    List<String> types = new ArrayList<>();
    for (int i = in.ui(); i > 0; i--) {
      types.add(in.str());
    }
    int n = in.ui();
    List<String> names = strs(in, n);
    int[] kinds = new int[n];
    String[] typeOf = new String[n];
    for (int i = 0; i < n; i++) {
      kinds[i] = in.ui();
      typeOf[i] = types.get(in.ui());
    }
    List<List<String>> aliases = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      List<String> a = new ArrayList<>();
      for (int k = in.ui(); k > 0; k--) {
        a.add(in.str());
      }
      aliases.add(a);
    }
    List<List<Integer>> labelsOf = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      List<Integer> a = new ArrayList<>();
      for (int k = in.ui(); k > 0; k--) {
        a.add(in.ui());
      }
      labelsOf.add(a);
    }
    long[] numbers = new long[n];
    for (int i = 0; i < n; i++) {
      numbers[i] = in.u();
    }
    Deltas pointDeltas = new Deltas();
    List<List<Point>> points = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      List<Point> a = new ArrayList<>();
      for (int k = in.ui(); k > 0; k--) {
        a.add(pointDeltas.read(in));
      }
      points.add(a);
    }
    List<List<NumberRef>> refs = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      List<NumberRef> a = new ArrayList<>();
      Point first = points.get(i).isEmpty() ? new Point(0, 0) : points.get(i).getFirst();
      for (int k = in.ui(); k > 0; k--) {
        int lon = (int) (first.lon5() + in.s()), lat = (int) (first.lat5() + in.s());
        a.add(new NumberRef(new Point(lon, lat), in.ui(), in.u()));
      }
      refs.add(a);
    }
    int[] importance = new int[n];
    for (int i = 0; i < n; i++) {
      importance[i] = in.ui();
    }
    List<Entry> entries = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      entries.add(new Entry(names.get(i), kinds[i], typeOf[i], aliases.get(i), labelsOf.get(i), numbers[i],
        points.get(i), refs.get(i), importance[i], in.u()));
    }
    return new Entries(labels, entries);
  }

  // ---- name shards ----

  public static byte[] encode(NameShard shard) {
    Bytes.Out out = header(NAMES, shard.cell());
    encodeEntries(out, shard.labels(), shard.entries());
    return out.bytes();
  }

  public static NameShard decodeNames(byte[] raw) {
    Bytes.In in = new Bytes.In(raw);
    Cells.Cell cell = readCell(in, NAMES);
    Entries e = decodeEntries(in);
    return new NameShard(cell, e.labels(), e.entries());
  }

  // ---- word buckets and the key list ----

  public static byte[] encode(WordBucket bucket) {
    return new Bytes.Out().raw(wordsHeader(bucket.index()), false).raw(wordsBody(bucket), false).bytes();
  }

  /** A word bucket's header: format, layer, its number. */
  static byte[] wordsHeader(int index) {
    return new Bytes.Out().u(FORMAT).u(WORDS).u(index).bytes();
  }

  /** A word bucket after its header: the cut table and the entry columns. */
  static byte[] wordsBody(WordBucket bucket) {
    Bytes.Out out = new Bytes.Out().u(bucket.cut().size());
    strs(out, bucket.cut().stream().map(CutKey::key).toList());
    bucket.cut().forEach(c -> out.u(c.total()));
    encodeEntries(out, bucket.labels(), bucket.entries());
    return out.bytes();
  }

  public static WordBucket decodeWords(byte[] raw) {
    Bytes.In in = new Bytes.In(raw);
    checkHeader(in, WORDS);
    int index = in.ui(), c = in.ui();
    List<String> keys = strs(in, c);
    List<CutKey> cut = new ArrayList<>(c);
    for (String key : keys) {
      cut.add(new CutKey(key, in.u()));
    }
    Entries e = decodeEntries(in);
    return new WordBucket(index, cut, e.labels(), e.entries());
  }

  /** The key list: bucket b's key, sorted. */
  public static byte[] encodeKeys(List<String> keys) {
    Bytes.Out out = new Bytes.Out().u(FORMAT).u(KEYS).u(keys.size());
    strs(out, keys);
    return out.bytes();
  }

  public static List<String> decodeKeys(byte[] raw) {
    Bytes.In in = new Bytes.In(raw);
    checkHeader(in, KEYS);
    return strs(in, in.ui());
  }

  // ---- number shards ----

  public static byte[] encode(NumberShard shard) {
    Bytes.Out out = header(NUMBERS, shard.cell());
    List<NumberEntry> entries = shard.entries();
    out.u(entries.size());
    strs(out, entries.stream().map(NumberEntry::name).toList());
    entries.forEach(e -> out.u(e.geonameId()));
    entries.forEach(e -> out.u(e.numbers().size()));
    for (NumberEntry e : entries) {
      long last = 0;
      for (HouseNumber h : e.numbers()) {
        last = writeNumber(out, h.number(), last);
      }
    }
    Deltas deltas = new Deltas();
    entries.forEach(e -> e.numbers().forEach(h -> deltas.write(out, h.point())));
    return out.bytes();
  }

  /** The length of a text's longest leading run of ASCII digits. */
  static int leadingDigits(String s) {
    int i = 0;
    while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
      i++;
    }
    return i;
  }

  /**
   * A house number as the difference of the number it starts with from {@code last}, and what follows it; verbatim
   * where it starts with no number, with 0, with more than 9 digits, or with a number below {@code last}. Returns the
   * new {@code last}.
   */
  static long writeNumber(Bytes.Out out, String number, long last) {
    int d = leadingDigits(number);
    long value = d == 0 || d > 9 || number.charAt(0) == '0' ? -1 : Long.parseLong(number.substring(0, d));
    if (value < last) {
      out.u(0).str(number);
      return last;
    }
    String rest = number.substring(d);
    out.u(1 + 2 * (value - last) + (rest.isEmpty() ? 0 : 1));
    if (!rest.isEmpty()) {
      out.str(rest);
    }
    return value;
  }

  public static NumberShard decodeNumbers(byte[] raw) {
    Bytes.In in = new Bytes.In(raw);
    Cells.Cell cell = readCell(in, NUMBERS);
    int n = in.ui();
    List<String> names = strs(in, n);
    long[] towns = new long[n];
    int[] counts = new int[n];
    for (int i = 0; i < n; i++) {
      towns[i] = in.u();
    }
    for (int i = 0; i < n; i++) {
      counts[i] = in.ui();
    }
    List<List<String>> numbers = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      List<String> a = new ArrayList<>();
      long last = 0;
      for (int k = 0; k < counts[i]; k++) {
        long v = in.u();
        if (v == 0) {
          a.add(in.str());
        } else {
          last += (v - 1) >> 1;
          a.add(((v - 1) & 1) == 1 ? last + in.str() : Long.toString(last));
        }
      }
      numbers.add(a);
    }
    Deltas deltas = new Deltas();
    List<NumberEntry> entries = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      List<HouseNumber> h = new ArrayList<>();
      for (String number : numbers.get(i)) {
        h.add(new HouseNumber(number, deltas.read(in)));
      }
      entries.add(new NumberEntry(names.get(i), towns[i], h));
    }
    return new NumberShard(cell, entries);
  }

  /** Gzip at the highest level, as the tiles are stored. */
  public static byte[] gzip(byte[] raw) {
    var bytes = new ByteArrayOutputStream(raw.length / 2 + 64);
    try (var out = new GZIPOutputStream(bytes) {
      {
        def.setLevel(Deflater.BEST_COMPRESSION);
      }
    }) {
      out.write(raw);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return bytes.toByteArray();
  }

  public static byte[] gunzip(byte[] gz) {
    try (var in = new GZIPInputStream(new java.io.ByteArrayInputStream(gz))) {
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * House numbers in natural order: by the number they start with (none first), then by the rest as text, so 2 &lt; 2A
   * &lt; 2B &lt; 10.
   */
  public static int compareNumbers(String a, String b) {
    int da = leadingDigits(a), db = leadingDigits(b);
    if ((da == 0) != (db == 0)) {
      return da == 0 ? -1 : 1;
    }
    String na = stripZeros(a.substring(0, da)), nb = stripZeros(b.substring(0, db));
    int c = na.length() != nb.length() ? Integer.compare(na.length(), nb.length()) : na.compareTo(nb);
    if (c == 0) {
      c = a.substring(da).compareTo(b.substring(db));
    }
    return c != 0 ? c : a.compareTo(b);
  }

  private static String stripZeros(String s) {
    int i = 0;
    while (i < s.length() - 1 && s.charAt(i) == '0') {
      i++;
    }
    return s.substring(i);
  }
}
