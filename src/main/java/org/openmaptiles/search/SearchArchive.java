package org.openmaptiles.search;

import com.carrotsearch.hppc.LongArrayList;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onthegomap.planetiler.config.Arguments;
import com.onthegomap.planetiler.pmtiles.Pmtiles;
import com.onthegomap.planetiler.reader.osm.OsmBlockSource;
import com.onthegomap.planetiler.reader.osm.OsmInputFile;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;

/**
 * Builds {@code search.pmtiles}, the static street and address search, from an OpenStreetMap file, GeoNames' cities500
 * and first-level regions, and QRank: a name layer (streets, the names addresses use, squares and places, with points,
 * labels and number refs), a number layer (the house numbers of each street with their positions), each at a fixed zoom
 * with one directory entry per quadtree cell, and a word index (every entry, town, POI and postcode by the words of its
 * name, in numbered buckets). The format is docs/search-format.md.
 * <p>
 * {@code java -cp planetiler-openmaptiles-*-with-deps.jar org.openmaptiles.search.SearchArchive
 * --osm-path=planet.osm.pbf --cities=cities500.txt --admin1=admin1CodesASCII.txt --qrank=qrank.csv.gz
 * --output=search.pmtiles --tmpdir=tmp}
 */
public final class SearchArchive {
  /** How far a suburb or village labels an entry. */
  private static final double LABEL_KM = 5;
  static final int NAME_ZOOM = 14, NUMBER_ZOOM = 15, WORD_ZOOM = 9;
  /** The towns of this many people or more are found by their alternate names too; smaller ones by their own. */
  static final long TOWN_ALTERNATES_POPULATION = 15_000;
  private static final ObjectMapper JSON = new ObjectMapper();

  private final Towns towns;
  private final long target;
  private final double nameWeight, numberWeight;
  private final long alternatesFrom;
  private final Path tmp;
  private final Map<Long, List<Extract.LabelPlace>> labelGrid = new HashMap<>();
  private static final double LABEL_CELL = 0.05;
  private static final int LABEL_COLUMNS = (int) Math.round(360 / LABEL_CELL);
  /** The archive's entries: tile id, offset in its layer's data file, length, run length; by layer. */
  private final Map<Integer, List<long[]>> entries = new TreeMap<>();
  /** The number cells, in tile id order: their first tile ids and the ids after their last. */
  private long[] numberFirst = new long[0], numberEnd = new long[0];

  SearchArchive(Towns towns, long target, double nameWeight, double numberWeight, long alternatesFrom, Path tmp) {
    this.alternatesFrom = alternatesFrom;
    this.towns = towns;
    this.target = target;
    this.nameWeight = nameWeight;
    this.numberWeight = numberWeight;
    this.tmp = tmp;
  }

  public static void main(String[] args) throws Exception {
    run(Arguments.fromArgs(args));
  }

  /** Builds the archive the arguments say; whatever happens, leaves nothing of its own in the temp directory. */
  static void run(Arguments arguments) throws Exception {
    Path osm = arguments.inputFile("osm_path", "the OpenStreetMap .osm.pbf to read", null);
    run(arguments, osm.getFileName().toString(), () -> OsmInputFile.readFrom(osm));
  }

  /** Builds the archive from the blocks {@code file} gives, each time it is asked (once a pass). */
  static void run(Arguments arguments, String source, Supplier<OsmBlockSource> file) throws Exception {
    Path cities = arguments.inputFile("cities", "GeoNames' cities500.txt (unzipped)", null);
    Path admin1 = arguments.file("admin1", "GeoNames' admin1CodesASCII.txt, the towns' regions", null);
    Path qrank = arguments.file("qrank", "QRank's qrank.csv.gz, the POIs' importance", null);
    Path output = arguments.file("output", "the search archive to write", Path.of("search.pmtiles"));
    Path tmp = arguments.file("tmpdir", "where the sorts and the ways wait", Path.of("tmp-search"));
    int threads = arguments.getInteger("threads", "threads reading the OpenStreetMap file", 4);
    long target = arguments.getLong("shard_bytes", "a name or number shard's gzipped size to aim at", 100_000);
    long wordBytes = arguments.getLong("word_bytes", "a word bucket's gzipped size at most", 64_000);
    int most = arguments.getInteger("word_most", "the most entries a word lists", 2000);
    int top = arguments.getInteger("word_top", "the entries a split bucket keeps for its prefix", 200);
    double wordPlan = arguments.getDouble("word_plan", "a word bucket's gzipped size planned as a share of its raw",
      0.5);
    long sortBytes = arguments.getLong("sort_chunk_bytes", "how much a sort holds in memory", 512L << 20);
    double nameWeight = arguments.getDouble("name_weight", "gzipped bytes a name record is planned at", 6.5);
    double numberWeight = arguments.getDouble("number_weight", "gzipped bytes an address is planned at", 4.2);
    long alternatesFrom = arguments.getLong("town_alternates_population",
      "the towns of this many people or more are found by their alternate names too", TOWN_ALTERNATES_POPULATION);
    boolean madeTmp = !Files.exists(tmp);
    Files.createDirectories(tmp);
    removeOwn(tmp);
    Path partial = output.resolveSibling(output.getFileName() + ".partial");
    long t0 = System.nanoTime();
    try (
      KeySort names = new KeySort(tmp, "names", sortBytes);
      KeySort numbers = new KeySort(tmp, "numbers", sortBytes);
      KeySort postcodes = new KeySort(tmp, "postcodes", sortBytes);
      KeySort parts = new KeySort(tmp, "parts", sortBytes);
      KeySort keys = new KeySort(tmp, "keys", sortBytes)
    ) {
      Towns towns = Towns.load(cities, admin1);
      SearchArchive build = new SearchArchive(towns, target, nameWeight, numberWeight, alternatesFrom, tmp);
      Extract extract = new Extract(names, numbers, parts, towns, NAME_ZOOM, NUMBER_ZOOM);
      extract.run(file, tmp, threads);
      log(t0, "extracted: %d name records, %d addresses, %d POIs (%d relations), %d suburbs and villages (%d from" +
        " nodes, %d from ways; %d places a town stands for; %d ways and relations missing nodes)", names.count(),
        numbers.count(), extract.pois.get(), extract.relationCount.get(), extract.labels.size(), extract.nodes.get(),
        extract.ways.get(), extract.placesTowns.get(), extract.missing.get());
      build.indexLabels(extract.labels);
      build.townParts(parts);
      numbers.finish();
      build.numbers(numbers, names, postcodes);
      log(t0, "numbers: %d shards; sort on disk %d MB", build.entries.get(Shards.NUMBERS).size(),
        numbers.diskBytes() >> 20);
      numbers.close();
      postcodes.finish();
      long postcodeCount = build.postcodes(postcodes, parts);
      postcodes.close();
      log(t0, "postcodes: %d", postcodeCount);
      names.finish();
      build.names(names, parts);
      log(t0, "names: %d shards", build.entries.get(Shards.NAMES).size());
      names.close();
      long[][] ranks = qrank(qrank, extract.qids);
      log(t0, "qrank: %d of %d POI ids listed", Arrays.stream(ranks[1]).filter(r -> r > 0).count(), ranks[0].length);
      parts.finish();
      WordIndex words = new WordIndex(towns, build::numberCell, most, top, wordBytes, wordPlan, tmp);
      words.merge(parts, keys, qid -> {
        int i = Arrays.binarySearch(ranks[0], qid);
        return i < 0 ? 0 : ranks[1][i];
      });
      parts.close();
      keys.finish();
      log(t0, "word index entries %s (kinds 0-6), %d street parts joined across towns; keys sort on disk %d MB",
        words.entriesByKind, words.joined, keys.diskBytes() >> 20);
      words.plan(keys);
      log(t0, "keys %d, listed %d, cut %d, longest %s (%d); %d bucket keys planned", words.keyCount, words.listed,
        words.cutKeys, words.longestKey, words.longest, words.buckets.size());
      words.build(keys);
      keys.close();
      log(t0, "word buckets %d, entry copies %d, most entries in a bucket %d; gzipped %.3f of the bytes planned",
        words.buckets.size(), words.copies, words.bucketEntriesMost, (double) words.gzippedBytes / words.plannedBytes);
      if (words.buckets.size() + 1 > Cells.numberedTiles(WORD_ZOOM)) {
        throw new IllegalStateException(words.buckets.size() + " word buckets do not fit z" + WORD_ZOOM);
      }
      try (DataFile data = build.new DataFile(tmp.resolve("words.data"), Shards.WORDS)) {
        words.tiles((index, gz) -> data.add(Cells.numbered(WORD_ZOOM, index), 1, gz));
      }
      build.write(partial, source, words.buckets.size(), most, top);
      Files.move(partial, output, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      log(t0, "wrote %s, %d bytes", output, Files.size(output));
    } finally {
      Files.deleteIfExists(partial);
      removeOwn(tmp);
      if (madeTmp) {
        try (var left = Files.list(tmp)) {
          if (left.findAny().isEmpty()) {
            Files.delete(tmp);
          }
        }
      }
    }
  }

  /** What a build keeps in its temp directory: the ways, the sorts' chunks and the layers' data. */
  private static final java.util.regex.Pattern OWN = java.util.regex.Pattern.compile(
    "ways\\.bin|words\\.bodies|(words|names|numbers)\\.data|(names|numbers|postcodes|parts|keys)-\\d+\\.bin");

  /** Removes what a build keeps in a temp directory, also what one killed before its end left there. */
  private static void removeOwn(Path tmp) throws IOException {
    try (var files = Files.list(tmp)) {
      for (Path f : files.toList()) {
        if (OWN.matcher(f.getFileName().toString()).matches()) {
          Files.delete(f);
        }
      }
    }
  }

  private static void log(long t0, String format, Object... args) {
    Runtime rt = Runtime.getRuntime();
    System.err.printf(Locale.ROOT, "%6.1fs %5d MB %s%n", (System.nanoTime() - t0) / 1e9,
      (rt.totalMemory() - rt.freeMemory()) >> 20, String.format(Locale.ROOT, format, args));
  }

  /** QRank's ranks of the POIs' Wikidata ids: the ids sorted, and each one's rank (0 if not listed). */
  static long[][] qrank(Path file, List<long[]> qids) throws IOException {
    LongArrayList all = new LongArrayList();
    qids.forEach(all::add);
    long[] ids = all.toArray();
    Arrays.sort(ids);
    int n = 0;
    for (int i = 0; i < ids.length; i++) {
      if (i == 0 || ids[i] != ids[i - 1]) {
        ids[n++] = ids[i];
      }
    }
    ids = Arrays.copyOf(ids, n);
    long[] ranks = new long[n];
    if (file != null && n > 0) {
      try (
        var in = new BufferedReader(new InputStreamReader(new GZIPInputStream(Files.newInputStream(file), 1 << 16),
          StandardCharsets.UTF_8))
      ) {
        for (String line; (line = in.readLine()) != null;) {
          int comma = line.indexOf(',');
          if (comma > 1 && line.charAt(0) == 'Q' && Shards.leadingDigits(line.substring(1, comma)) == comma - 1) {
            int i = Arrays.binarySearch(ids, Long.parseLong(line.substring(1, comma)));
            if (i >= 0) {
              ranks[i] = Extract.wholeNumber(line.substring(comma + 1).strip());
            }
          }
        }
      }
    }
    return new long[][]{ids, ranks};
  }

  // ---- reading the records back ----

  /** A name record: a street, square or place from the file, or a group of addresses from the number layer. */
  record NameRecord(int kind, String type, String name, List<String> aliases, int town, long count,
    Map<String, Long> cities, long population, long qid, int lon5, int lat5) {

    static NameRecord parse(byte[] v) {
      Bytes.In in = new Bytes.In(v);
      int kind = in.ui();
      String type = in.str(), name = in.str();
      List<String> aliases = new ArrayList<>();
      for (int i = in.ui(); i > 0; i--) {
        aliases.add(in.str());
      }
      int town = in.ui() - 1;
      long count = in.u();
      Map<String, Long> cities = new LinkedHashMap<>();
      for (int i = in.ui(); i > 0; i--) {
        cities.put(in.str(), in.u());
      }
      return new NameRecord(kind, type, name, aliases, town, count, cities, in.u(), in.u(), in.i32(), in.i32());
    }
  }

  /** An address record: its number, the street or place it is filed under ("" none), city, postcode, position. */
  record Address(String number, String name, String city, String postcode, int lon5, int lat5) {
    static Address parse(byte[] v) {
      Bytes.In in = new Bytes.In(v);
      return new Address(in.str(), in.str(), in.str(), in.str(), in.i32(), in.i32());
    }
  }

  /** The distinct tile ids of a sort and each one's planned weight, summed: what {@link Cells#plan} takes. */
  private static long[][] histogram(KeySort sort, double weight) {
    LongArrayList ids = new LongArrayList(), sums = new LongArrayList();
    sums.add(0);
    double total = 0;
    for (KeySort.Item item : sort) {
      total += weight;
      if (ids.isEmpty() || ids.get(ids.size() - 1) != item.key()) {
        ids.add(item.key());
        sums.add(Math.round(total));
      } else {
        sums.set(sums.size() - 1, Math.round(total));
      }
    }
    return new long[][]{ids.toArray(), sums.toArray()};
  }

  /** Calls {@code build} with each planned cell and the items in it, in tile id order. */
  private void eachCell(KeySort sort, int zoom, double weight, CellBuilder build) throws IOException {
    long[][] h = histogram(sort, weight);
    List<Cells.Cell> cells = Cells.plan(h[0], h[1], zoom, target);
    Iterator<KeySort.Item> items = sort.iterator();
    KeySort.Item next = items.hasNext() ? items.next() : null;
    for (Cells.Cell cell : cells) {
      long end = cell.first(zoom) + cell.runLength(zoom);
      List<KeySort.Item> in = new ArrayList<>();
      while (next != null && next.key() < end) {
        in.add(next);
        next = items.hasNext() ? items.next() : null;
      }
      build.build(cell, in);
    }
  }

  private interface CellBuilder {
    void build(Cells.Cell cell, List<KeySort.Item> items) throws IOException;
  }

  /** The items of each of a cell's children, in tile id order, for a cell whose shard came out too big. */
  private static List<Map.Entry<Cells.Cell, List<KeySort.Item>>> split(Cells.Cell cell, List<KeySort.Item> items,
    int zoom) {
    List<Map.Entry<Cells.Cell, List<KeySort.Item>>> out = new ArrayList<>();
    List<Cells.Cell> kids = new ArrayList<>(List.of(
      new Cells.Cell(cell.z() + 1, cell.x() * 2, cell.y() * 2),
      new Cells.Cell(cell.z() + 1, cell.x() * 2 + 1, cell.y() * 2),
      new Cells.Cell(cell.z() + 1, cell.x() * 2, cell.y() * 2 + 1),
      new Cells.Cell(cell.z() + 1, cell.x() * 2 + 1, cell.y() * 2 + 1)));
    kids.sort(Comparator.comparingLong(c -> c.first(zoom)));
    for (Cells.Cell kid : kids) {
      long first = kid.first(zoom), end = first + kid.runLength(zoom);
      List<KeySort.Item> in = items.stream().filter(i -> i.key() >= first && i.key() < end).toList();
      if (!in.isEmpty()) {
        out.add(Map.entry(kid, in));
      }
    }
    return out;
  }

  private boolean tooBig(byte[] gz, Cells.Cell cell, int zoom) {
    return gz.length > target * 5 / 4 && cell.z() < zoom;
  }

  // ---- towns ----

  /** Every town as a word-index part: its own first label, found by its ASCII name and, if large, its alternates. */
  private void townParts(KeySort parts) {
    for (int i = 0; i < towns.size(); i++) {
      WordIndex.Part p = new WordIndex.Part();
      p.kind = Shards.TOWN;
      p.type = towns.feature[i];
      p.name = towns.name[i];
      Set<String> aliases = new LinkedHashSet<>();
      aliases.add(towns.ascii[i]);
      if (towns.population[i] >= alternatesFrom) {
        for (String alt : towns.alternates[i].split(",")) {
          aliases.add(alt.strip());
        }
      }
      aliases.remove("");
      aliases.remove(p.name);
      p.aliases.addAll(aliases);
      p.town = i;
      p.population = towns.population[i];
      p.points.add(new Shards.Point(towns.lon5[i], towns.lat5[i]));
      WordIndex.add(parts, p);
    }
  }

  // ---- the number layer ----

  /** The addresses of one name (nameKey) around one town in one number cell. */
  private static final class Group {
    final int town;
    final List<Address> addresses = new ArrayList<>();
    final Map<String, Long> cities = new LinkedHashMap<>();
    final Map<String, Long> spellings = new HashMap<>();
    String name;

    Group(int town) {
      this.town = town;
    }

    /** Its name: the spelling most of its addresses use (the first in order when as many use each). */
    String name() {
      return name != null ? name : (name = mostCommon(spellings));
    }

    /** The address nearest the group's mean: a point in the number cell, which the name entry refers to it by. */
    Address middle() {
      double lon = addresses.stream().mapToDouble(Address::lon5).average().orElse(0);
      double lat = addresses.stream().mapToDouble(Address::lat5).average().orElse(0);
      return addresses.stream()
        .min(Comparator.comparingDouble((Address a) -> Math.hypot(a.lon5() - lon, a.lat5() - lat))
          .thenComparing(Address::number))
        .orElseThrow();
    }
  }

  /** The text counted most (the first in order when as many are each). */
  private static String mostCommon(Map<String, Long> counts) {
    return counts.entrySet().stream()
      .min(Comparator.comparing((Map.Entry<String, Long> e) -> -e.getValue()).thenComparing(Map.Entry::getKey))
      .map(Map.Entry::getKey).orElse(null);
  }

  private long geonameId(int town) {
    return town < 0 ? 0 : towns.id[town];
  }

  private void numbers(KeySort numbers, KeySort names, KeySort postcodes) throws IOException {
    try (DataFile data = new DataFile(tmp.resolve("numbers.data"), Shards.NUMBERS)) {
      eachCell(numbers, NUMBER_ZOOM, numberWeight, (cell, items) -> numberCell(cell, items, data, names, postcodes));
    }
    List<long[]> cells = entries.get(Shards.NUMBERS);
    numberFirst = cells.stream().mapToLong(e -> e[0]).toArray();
    numberEnd = cells.stream().mapToLong(e -> e[0] + e[3]).toArray();
  }

  /** The index of the number cell a position is in, or -1. */
  int numberCell(int lon5, int lat5) {
    long id = Cells.tileIdAt(lon5, lat5, NUMBER_ZOOM);
    int i = Arrays.binarySearch(numberFirst, id);
    i = i >= 0 ? i : -i - 2;
    return i >= 0 && id < numberEnd[i] ? i : -1;
  }

  private void numberCell(Cells.Cell cell, List<KeySort.Item> items, DataFile data, KeySort names, KeySort postcodes)
    throws IOException {
    Map<String, Group> groups = new HashMap<>();
    List<Address> addresses = new ArrayList<>(items.size());
    int[] townOf = new int[items.size()];
    for (KeySort.Item item : items) {
      Address a = Address.parse(item.value());
      int town = towns.nearest(a.lon5(), a.lat5());
      townOf[addresses.size()] = town;
      addresses.add(a);
      if (a.name().isEmpty()) {
        continue;
      }
      Group g = groups.computeIfAbsent(Fold.nameKey(a.name()) + '\0' + town, k -> new Group(town));
      g.addresses.add(a);
      g.spellings.merge(a.name(), 1L, Long::sum);
      if (!a.city().isEmpty()) {
        g.cities.merge(a.city(), 1L, Long::sum);
      }
    }
    List<Group> sorted = new ArrayList<>(groups.values());
    sorted.sort(Comparator.comparing((Group g) -> Fold.nameKey(g.name())).thenComparing(Group::name)
      .thenComparingLong(g -> geonameId(g.town)));
    List<Shards.NumberEntry> entries = new ArrayList<>();
    for (Group g : sorted) {
      g.addresses.sort(Comparator.comparing(Address::number, Shards::compareNumbers)
        .thenComparingInt(Address::lon5).thenComparingInt(Address::lat5));
      entries.add(new Shards.NumberEntry(g.name(), geonameId(g.town), g.addresses.stream()
        .map(a -> new Shards.HouseNumber(a.number(), new Shards.Point(a.lon5(), a.lat5()))).toList()));
    }
    byte[] gz = Shards.gzip(Shards.encode(new Shards.NumberShard(cell, entries)));
    if (tooBig(gz, cell, NUMBER_ZOOM)) {
      for (var kid : split(cell, items, NUMBER_ZOOM)) {
        numberCell(kid.getKey(), kid.getValue(), data, names, postcodes);
      }
      return;
    }
    if (!entries.isEmpty()) {
      data.add(cell, NUMBER_ZOOM, gz);
    }
    for (Group g : sorted) {
      Address middle = g.middle();
      names.add(Cells.tileIdAt(middle.lon5(), middle.lat5(), NAME_ZOOM), Extract.withPoint(
        Extract.nameRecord(Shards.ADDRESS, "", g.name(), List.of(), g.town + 1, g.addresses.size(), g.cities, 0, 0),
        middle.lon5(), middle.lat5()));
    }
    for (int i = 0; i < addresses.size(); i++) {
      Address a = addresses.get(i);
      if (!a.postcode().isEmpty()) {
        String key = Fold.nameKey(a.postcode());
        postcodes.add(WordIndex.hash(key), new Bytes.Out().str(key)
          .str(townOf[i] < 0 ? "" : towns.country[townOf[i]]).str(a.postcode()).str(a.city()).i32(a.lon5())
          .i32(a.lat5()).bytes());
      }
    }
  }

  // ---- postcodes ----

  /**
   * One word-index part per postcode (nameKey) and country: the spelling most of its addresses use, at the address
   * nearest their mean, labelled with the nearest town; its numbers how many addresses carry it.
   */
  private long postcodes(KeySort postcodes, KeySort parts) {
    long count = 0;
    String group = null;
    Map<String, Long> spellings = new HashMap<>();
    LongArrayList points = new LongArrayList();
    Iterator<KeySort.Item> it = postcodes.iterator();
    while (true) {
      KeySort.Item item = it.hasNext() ? it.next() : null;
      Bytes.In in = item == null ? null : new Bytes.In(item.value());
      String id = in == null ? null : in.str() + '\0' + in.str();
      if (group != null && !group.equals(id) && !points.isEmpty()) {
        double lon = 0, lat = 0;
        for (int i = 0; i < points.size(); i++) {
          lon += (int) (points.get(i) >> 32);
          lat += (int) points.get(i);
        }
        lon /= points.size();
        lat /= points.size();
        long best = points.get(0);
        double bestD = Double.MAX_VALUE;
        for (int i = 0; i < points.size(); i++) {
          long p = points.get(i);
          double d = Math.hypot((int) (p >> 32) - lon, (int) p - lat);
          if (d < bestD) {
            bestD = d;
            best = p;
          }
        }
        WordIndex.Part p = new WordIndex.Part();
        p.kind = Shards.POSTCODE;
        p.type = "postcode";
        p.name = mostCommon(spellings);
        p.points.add(new Shards.Point((int) (best >> 32), (int) best));
        p.town = towns.nearest((int) (best >> 32), (int) best);
        p.numbers = points.size();
        WordIndex.add(parts, p);
        count++;
        spellings.clear();
        points.clear();
      }
      if (item == null) {
        return count;
      }
      group = id;
      spellings.merge(in.str(), 1L, Long::sum);
      in.str();
      points.add(((long) in.i32() << 32) | (in.i32() & 0xFFFFFFFFL));
    }
  }

  // ---- the name layer ----

  private void indexLabels(List<Extract.LabelPlace> places) {
    for (Extract.LabelPlace p : places) {
      labelGrid.computeIfAbsent(labelKey(p.lon5() / 1e5, p.lat5() / 1e5), k -> new ArrayList<>()).add(p);
    }
  }

  private static long labelKey(double lon, double lat) {
    return labelKey(Math.floorMod((int) Math.floor(lon / LABEL_CELL), LABEL_COLUMNS),
      (int) Math.floor(lat / LABEL_CELL));
  }

  private static long labelKey(int x, int y) {
    return ((long) x << 32) | (y & 0xFFFFFFFFL);
  }

  /** Kilometres between two positions in 1e-5 degrees, on the local plane. */
  static double km(int lon1, int lat1, int lon2, int lat2) {
    double cos = Math.cos(Math.toRadians((lat1 + lat2) / 2e5));
    return Math.hypot(Towns.dLon5(lon1, lon2) / 1e5 * cos, (lat1 - lat2) / 1e5) * 111.32;
  }

  /** The nearest suburb or village within {@link #LABEL_KM}, or null. */
  private String nearestLabel(int lon5, int lat5) {
    double lon = lon5 / 1e5, lat = lat5 / 1e5, cos = Math.max(0.05, Math.cos(Math.toRadians(lat)));
    int gx = Math.floorMod((int) Math.floor(lon / LABEL_CELL), LABEL_COLUMNS), gy = (int) Math.floor(lat / LABEL_CELL);
    int rx = (int) Math.ceil(LABEL_KM / 111.32 / cos / LABEL_CELL),
      ry = (int) Math.ceil(LABEL_KM / 111.32 / LABEL_CELL);
    Extract.LabelPlace best = null;
    double bestKm = LABEL_KM;
    for (int dx = -rx; dx <= rx; dx++) {
      for (int dy = -ry; dy <= ry; dy++) {
        int column = Math.floorMod(gx + dx, LABEL_COLUMNS);
        for (Extract.LabelPlace p : labelGrid.getOrDefault(labelKey(column, gy + dy), List.of())) {
          double d = km(lon5, lat5, p.lon5(), p.lat5());
          if (d < bestKm || (d == bestKm && best != null && p.name().compareTo(best.name()) < 0)) {
            bestKm = d;
            best = p;
          }
        }
      }
    }
    return best == null ? null : best.name();
  }

  /** A name entry while a cell is built. */
  private static final class Entry {
    final String name;
    final int kind;
    String type;
    final int town;
    final Set<String> aliases = new LinkedHashSet<>();
    final List<Shards.Point> points = new ArrayList<>();
    final Set<Long> pointCells = new HashSet<>();
    final List<WordIndex.Ref> refs = new ArrayList<>();
    final Map<String, Long> cities = new LinkedHashMap<>();
    long numbers = 0, population = 0, qid = 0;

    Entry(String name, int kind, String type, int town) {
      this.name = name;
      this.kind = kind;
      this.type = type;
      this.town = town;
    }

    /** Keeps a point unless one is already kept within about 500 m (a grid of 0.005° by 0.003°). */
    void point(int lon5, int lat5) {
      if (pointCells.add(labelKey(Math.floorDiv(lon5, 500), Math.floorDiv(lat5, 300)))) {
        points.add(new Shards.Point(lon5, lat5));
      }
    }
  }

  private void names(KeySort names, KeySort parts) throws IOException {
    try (DataFile data = new DataFile(tmp.resolve("names.data"), Shards.NAMES)) {
      eachCell(names, NAME_ZOOM, nameWeight, (cell, items) -> nameCell(cell, items, data, parts));
    }
  }

  private void nameCell(Cells.Cell cell, List<KeySort.Item> items, DataFile data, KeySort parts) throws IOException {
    Map<String, Entry> byKey = new LinkedHashMap<>();
    List<NameRecord> groups = new ArrayList<>();
    for (KeySort.Item item : items) {
      NameRecord r = NameRecord.parse(item.value());
      if (r.kind() == Shards.ADDRESS) {
        groups.add(r);
        continue;
      }
      int town = towns.nearest(r.lon5(), r.lat5());
      Entry e = byKey.computeIfAbsent(r.kind() + "\0" + Fold.nameKey(r.name()) + "\0" + town,
        k -> new Entry(r.name(), r.kind(), r.type(), town));
      e.point(r.lon5(), r.lat5());
      e.aliases.addAll(r.aliases());
      e.population = Math.max(e.population, r.population());
      e.qid = Math.max(e.qid, r.qid());
      if (Extract.significance(r.type()) < Extract.significance(e.type)) {
        e.type = r.type();
      }
    }
    // a group of addresses joins the street, else square, else place of its name and town in this cell, else makes
    // an address entry of that name and town; a client merges across shards (docs/search-format.md)
    for (NameRecord g : groups) {
      String key = Fold.nameKey(g.name());
      Entry e = null;
      for (int kind : new int[]{Shards.STREET, Shards.SQUARE, Shards.PLACE}) {
        e = e != null ? e : byKey.get(kind + "\0" + key + "\0" + g.town());
      }
      if (e == null) {
        e = byKey.computeIfAbsent(Shards.ADDRESS + "\0" + key + "\0" + g.town(),
          k -> new Entry(g.name(), Shards.ADDRESS, "", g.town()));
        e.point(g.lon5(), g.lat5());
      }
      e.numbers += g.count();
      e.refs.add(new WordIndex.Ref(new Shards.Point(g.lon5(), g.lat5()), g.town(), g.count()));
      Entry into = e;
      g.cities().forEach((city, n) -> into.cities.merge(city, n, Long::sum));
    }
    List<Entry> list = new ArrayList<>(byKey.values());
    list.sort(Comparator.comparing((Entry e) -> Fold.nameKey(e.name)).thenComparing(e -> e.name)
      .thenComparingInt(e -> e.kind).thenComparingLong(e -> geonameId(e.town)));
    Map<Shards.Label, Integer> labels = new LinkedHashMap<>();
    List<Shards.Entry> entries = new ArrayList<>(list.size());
    for (Entry e : list) {
      entries.add(shardEntry(e, labels));
    }
    byte[] gz = Shards.gzip(Shards.encode(new Shards.NameShard(cell, List.copyOf(labels.keySet()), entries)));
    if (tooBig(gz, cell, NAME_ZOOM)) {
      for (var kid : split(cell, items, NAME_ZOOM)) {
        nameCell(kid.getKey(), kid.getValue(), data, parts);
      }
      return;
    }
    data.add(cell, NAME_ZOOM, gz);
    for (Entry e : list) {
      WordIndex.Part p = new WordIndex.Part();
      p.name = e.name;
      p.kind = e.kind;
      p.type = e.type;
      p.aliases.addAll(e.aliases);
      p.town = e.town;
      p.qid = e.qid;
      p.population = e.population;
      p.numbers = e.numbers;
      p.points.addAll(e.points);
      p.refs.addAll(e.refs);
      WordIndex.add(parts, p);
    }
  }

  /**
   * An entry as a name shard holds it: labels (its town, the most common {@code addr:city} of its addresses, the
   * nearest suburb or village, each if it says something new), refs at its first point where that is in their number
   * cell, importance and population.
   */
  private Shards.Entry shardEntry(Entry e, Map<Shards.Label, Integer> labels) {
    List<Integer> mine = new ArrayList<>(3);
    List<String> said = new ArrayList<>(3);
    String country = e.town < 0 ? "" : towns.country[e.town];
    if (e.town >= 0) {
      mine.add(labels.computeIfAbsent(towns.label(e.town), k -> labels.size()));
      said.add(towns.key[e.town]);
    }
    String city = mostCommon(e.cities);
    if (city != null && !said.contains(Fold.nameKey(city))) {
      mine.add(labels.computeIfAbsent(new Shards.Label(city, 0, country, null), k -> labels.size()));
      said.add(Fold.nameKey(city));
    }
    Shards.Point at = e.points.getFirst();
    String place = nearestLabel(at.lon5(), at.lat5());
    if (place != null && !said.contains(Fold.nameKey(place)) && !Fold.nameKey(place).equals(Fold.nameKey(e.name))) {
      mine.add(labels.computeIfAbsent(new Shards.Label(place, 0, country, null), k -> labels.size()));
    }
    e.refs.sort(Comparator.comparingInt((WordIndex.Ref r) -> r.point().lon5()).thenComparingInt(r -> r.point().lat5()));
    int firstCell = numberCell(at.lon5(), at.lat5());
    List<Shards.NumberRef> refs = new ArrayList<>(e.refs.size());
    for (WordIndex.Ref r : e.refs) {
      Shards.Point point = firstCell >= 0 && numberCell(r.point().lon5(), r.point().lat5()) == firstCell ? at :
        r.point();
      Shards.Label label = r.town() < 0 ? new Shards.Label("", 0, "", null) : towns.label(r.town());
      refs.add(new Shards.NumberRef(point, labels.computeIfAbsent(label, k -> labels.size()), r.count()));
    }
    int importance = WordIndex.importance(e.kind, e.type, e.population, 0, e.qid,
      e.town < 0 ? 0 : towns.population[e.town], e.numbers);
    return new Shards.Entry(e.name, e.kind, e.type, List.copyOf(e.aliases), mine, e.numbers, e.points, refs,
      importance, e.population);
  }

  // ---- the archive ----

  /** One layer's tiles, written one after another to a file of their own, with their directory entries. */
  private final class DataFile implements AutoCloseable {
    final OutputStream out;
    final int layer;
    long offset = 0;

    DataFile(Path path, int layer) throws IOException {
      this.out = new BufferedOutputStream(Files.newOutputStream(path), 1 << 20);
      this.layer = layer;
      entries.put(layer, new ArrayList<>());
    }

    void add(Cells.Cell cell, int zoom, byte[] gz) throws IOException {
      add(cell.first(zoom), cell.runLength(zoom), gz);
    }

    void add(long tileId, long runLength, byte[] gz) throws IOException {
      out.write(gz);
      entries.get(layer).add(new long[]{tileId, offset, gz.length, runLength});
      offset += gz.length;
    }

    @Override
    public void close() throws IOException {
      out.close();
    }
  }

  private static final Map<Integer, String> LAYER_NAMES = Map.of(Shards.WORDS, "words", Shards.NAMES, "names",
    Shards.NUMBERS, "numbers");

  private void write(Path output, String source, int buckets, int most, int top) throws IOException {
    // tile data: words, names, numbers, which is tile id order (their zooms rise)
    List<Integer> layers = List.of(Shards.WORDS, Shards.NAMES, Shards.NUMBERS);
    List<Pmtiles.Entry> all = new ArrayList<>();
    long base = 0, addressed = 0;
    for (int layer : layers) {
      for (long[] e : entries.get(layer)) {
        all.add(new Pmtiles.Entry(e[0], base + e[1], (int) e[2], Math.toIntExact(e[3])));
        addressed += e[3];
      }
      base += Files.size(tmp.resolve(LAYER_NAMES.get(layer) + ".data"));
    }
    all.sort(Comparator.comparingLong(Pmtiles.Entry::tileId));
    long tileBytes = base;
    Directories dirs = directories(all);
    Map<String, Object> layerMeta = new LinkedHashMap<>();
    layerMeta.put("names", ordered("zoom", NAME_ZOOM, "shards", entries.get(Shards.NAMES).size()));
    layerMeta.put("numbers", ordered("zoom", NUMBER_ZOOM, "shards", entries.get(Shards.NUMBERS).size()));
    layerMeta.put("words", ordered("zoom", WORD_ZOOM, "buckets", buckets, "most", most, "top", top));
    Map<String, Object> meta = new LinkedHashMap<>();
    meta.put("name", "search");
    meta.put("imaginarium:search-format", Shards.FORMAT);
    meta.put("source", source);
    meta.put("built", LocalDate.now().toString());
    meta.put("attribution", "© OpenStreetMap contributors (ODbL); towns and regions: GeoNames (CC BY 4.0)");
    meta.put("layers", layerMeta);
    byte[] metadata = Shards.gzip(JSON.writeValueAsBytes(meta));
    long rootOffset = 127, metaOffset = rootOffset + dirs.root.length, leafOffset = metaOffset + metadata.length,
      dataOffset = leafOffset + dirs.leaves.length;
    var header = new Pmtiles.Header((byte) 3, rootOffset, dirs.root.length, metaOffset, metadata.length, leafOffset,
      dirs.leaves.length, dataOffset, tileBytes, addressed, all.size(), all.size(), true, Pmtiles.Compression.GZIP,
      Pmtiles.Compression.GZIP, Pmtiles.TileType.UNKNOWN, (byte) WORD_ZOOM, (byte) NUMBER_ZOOM, -1_800_000_000,
      -850_511_287, 1_800_000_000, 850_511_287, (byte) 0, 0, 0);
    try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(output), 1 << 20)) {
      out.write(header.toBytes());
      out.write(dirs.root);
      out.write(metadata);
      out.write(dirs.leaves);
      for (int layer : layers) {
        Files.copy(tmp.resolve(LAYER_NAMES.get(layer) + ".data"), out);
      }
    }
    for (int layer : layers) {
      Files.delete(tmp.resolve(LAYER_NAMES.get(layer) + ".data"));
      long[] s = entries.get(layer).stream().mapToLong(e -> e[2]).sorted().toArray();
      long sum = Arrays.stream(s).sum();
      if (s.length > 0) {
        System.err.printf(Locale.ROOT, "layer %-7s tiles %6d bytes %,12d min %,7d p50 %,7d p90 %,7d max %,7d%n",
          LAYER_NAMES.get(layer), s.length, sum, s[0], s[s.length / 2], s[s.length * 9 / 10], s[s.length - 1]);
      }
    }
    System.err.printf(Locale.ROOT, "header 127, root directory %,d, metadata %,d, leaf directories %,d (%d leaves)%n",
      dirs.root.length, metadata.length, dirs.leaves.length, dirs.leafCount);
  }

  /** A map of keys and values in the order given, so the metadata is the same byte for byte each build. */
  private static Map<String, Object> ordered(Object... keysAndValues) {
    Map<String, Object> map = new LinkedHashMap<>();
    for (int i = 0; i < keysAndValues.length; i += 2) {
      map.put((String) keysAndValues[i], keysAndValues[i + 1]);
    }
    return map;
  }

  record Directories(byte[] root, byte[] leaves, int leafCount) {}

  /** The root directory, and leaf directories when all entries do not fit in the first 16 KiB with the header. */
  static Directories directories(List<Pmtiles.Entry> all) {
    byte[] root = Shards.gzip(Pmtiles.directoryToBytes(all));
    if (root.length <= 16_384 - 127) {
      return new Directories(root, new byte[0], 0);
    }
    for (int leafSize = 4096;; leafSize = leafSize * 6 / 5) {
      List<Pmtiles.Entry> rootEntries = new ArrayList<>();
      var leaves = new java.io.ByteArrayOutputStream();
      for (int i = 0; i < all.size(); i += leafSize) {
        byte[] leaf = Shards.gzip(Pmtiles.directoryToBytes(all, i, Math.min(all.size(), i + leafSize)));
        rootEntries.add(new Pmtiles.Entry(all.get(i).tileId(), leaves.size(), leaf.length, 0));
        leaves.writeBytes(leaf);
      }
      root = Shards.gzip(Pmtiles.directoryToBytes(rootEntries));
      if (root.length <= 16_384 - 127) {
        return new Directories(root, leaves.toByteArray(), rootEntries.size());
      }
    }
  }
}
