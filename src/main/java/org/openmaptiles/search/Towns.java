package org.openmaptiles.search;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * GeoNames' cities500 (every populated place of 500 people or more, CC BY 4.0: credit GeoNames) with their first-level
 * regions from admin1CodesASCII: the towns an entry is labelled with (its nearest), and the town entries of the word
 * index.
 */
public final class Towns {
  /** How far apart the grid's lines are, in degrees. */
  private static final double CELL = 0.25;
  final String[] name;
  final String[] ascii;
  final String[] alternates;
  final String[] country;
  /** The GeoNames feature code: PPL, PPLA, PPLC ... */
  final String[] feature;
  /** {@link Fold#nameKey} of the name. */
  final String[] key;
  /** The region, or null. */
  final Shards.Region[] region;
  /** Whether it is a city section, which labels nothing. */
  final boolean[] section;
  final long[] id;
  final long[] population;
  final int[] lon5;
  final int[] lat5;
  private final Map<Long, List<Integer>> grid = new HashMap<>();

  private Towns(List<String[]> rows, Map<String, Shards.Region> regions) {
    int n = rows.size();
    feature = new String[n];
    key = new String[n];
    region = new Shards.Region[n];
    section = new boolean[n];
    name = new String[n];
    ascii = new String[n];
    alternates = new String[n];
    country = new String[n];
    id = new long[n];
    population = new long[n];
    lon5 = new int[n];
    lat5 = new int[n];
    for (int i = 0; i < n; i++) {
      String[] c = rows.get(i);
      id[i] = Long.parseLong(c[0]);
      name[i] = c[1];
      ascii[i] = c[2];
      alternates[i] = c[3];
      lat5[i] = (int) Math.round(Double.parseDouble(c[4]) * 1e5);
      lon5[i] = (int) Math.round(Double.parseDouble(c[5]) * 1e5);
      country[i] = c[8];
      feature[i] = c[7];
      section[i] = SECTIONS.contains(feature[i]);
      key[i] = Fold.nameKey(name[i]);
      region[i] = regions.get(country[i] + "." + c[10]);
      population[i] = c[14].isEmpty() || Long.parseLong(c[14]) == 0 ? floor(feature[i]) : Long.parseLong(c[14]);
      grid.computeIfAbsent(gridKey(gx(lon5[i] / 1e5), gy(lat5[i] / 1e5)), k -> new ArrayList<>()).add(i);
    }
  }

  /**
   * What is not a town to label with (GeoNames city sections, PPLX; historical, abandoned and destroyed towns, PPLH,
   * PPLQ, PPLW): entries of their own, but no entry is labelled with them.
   */
  static final Set<String> SECTIONS = Set.of("PPLX", "PPLH", "PPLQ", "PPLW");

  /**
   * The population of a town cities500 gives none (30,566 of them, 69 capitals of a first-level region): by its feature
   * code, a capital 100,000, a region's capital 50,000, a second-level one's 10,000, others 1,000.
   */
  static long floor(String feature) {
    return switch (feature) {
      case "PPLC" -> 100_000;
      case "PPLA" -> 50_000;
      case "PPLA2" -> 10_000;
      default -> 1_000;
    };
  }

  /** The common abbreviations of Canada's and Australia's regions, by country.admin1; the US's are their codes. */
  private static final Map<String, String> ABBREVIATIONS = abbreviations(
    "CA", "01 AB, 02 BC, 03 MB, 04 NB, 05 NL, 07 NS, 08 ON, 09 PE, 10 QC, 11 SK, 12 YT, 13 NT, 14 NU",
    "AU", "01 ACT, 02 NSW, 03 NT, 04 QLD, 05 SA, 06 TAS, 07 VIC, 08 WA");

  private static Map<String, String> abbreviations(String... countryAndList) {
    Map<String, String> out = new HashMap<>();
    for (int i = 0; i < countryAndList.length; i += 2) {
      for (String pair : countryAndList[i + 1].split(", ")) {
        String[] codeAbbr = pair.split(" ");
        out.put(countryAndList[i] + "." + codeAbbr[0], codeAbbr[1]);
      }
    }
    return out;
  }

  /**
   * Reads cities500.txt (GeoNames' tab-separated columns) and, if given, admin1CodesASCII.txt (lines
   * {@code CC.code<TAB>name<TAB>asciiname<TAB>geonameId}).
   */
  public static Towns load(Path cities, Path admin1) throws IOException {
    Map<String, Shards.Region> regions = new HashMap<>();
    if (admin1 != null) {
      for (String line : Files.readAllLines(admin1, StandardCharsets.UTF_8)) {
        String[] c = line.split("\t", -1);
        if (c.length >= 4 && !c[3].isBlank()) {
          String code = c[0];
          String abbr = code.startsWith("US.") ? code.substring(3) : ABBREVIATIONS.getOrDefault(code, "");
          regions.put(code, new Shards.Region(c[1], abbr, Long.parseLong(c[3].strip())));
        }
      }
    }
    List<String[]> rows = new ArrayList<>();
    for (String line : Files.readAllLines(cities, StandardCharsets.UTF_8)) {
      if (!line.isEmpty()) {
        rows.add(line.split("\t", -1));
      }
    }
    return new Towns(rows, regions);
  }

  /** Town {@code i} as a label: its name, GeoNames id, country and region. */
  Shards.Label label(int i) {
    return new Shards.Label(name[i], id[i], country[i], region[i]);
  }

  public int size() {
    return name.length;
  }

  /** The grid's columns, round the world. */
  private static final int COLUMNS = (int) Math.round(360 / CELL);

  private static int gx(double lon) {
    return Math.floorMod((int) Math.floor((lon + 180) / CELL), COLUMNS);
  }

  /** The difference of two longitudes in 1e-5 degrees, the short way round (across the antimeridian if shorter). */
  static int dLon5(int a, int b) {
    int d = a - b;
    return d > 18_000_000 ? d - 36_000_000 : d < -18_000_000 ? d + 36_000_000 : d;
  }

  private static int gy(double lat) {
    return (int) Math.floor((lat + 90) / CELL);
  }

  private static long gridKey(int x, int y) {
    return ((long) x << 32) | (y & 0xFFFFFFFFL);
  }

  /** Whether a town whose {@link Fold#nameKey} is {@code nameKey} is within {@code km} of a position. */
  public boolean named(String nameKey, int atLon5, int atLat5, double km) {
    double lat = atLat5 / 1e5, cos = Math.max(0.05, Math.cos(Math.toRadians(lat)));
    int x0 = gx(atLon5 / 1e5), y0 = gy(lat), rx = (int) Math.ceil(km / 111.32 / cos / CELL),
      ry = (int) Math.ceil(km / 111.32 / CELL);
    for (int dx = -Math.min(rx, COLUMNS / 2); dx <= Math.min(rx, COLUMNS / 2); dx++) {
      for (int dy = -ry; dy <= ry; dy++) {
        for (int i : grid.getOrDefault(gridKey(Math.floorMod(x0 + dx, COLUMNS), y0 + dy), List.of())) {
          if (key[i].equals(nameKey) && SearchArchive.km(lon5[i], lat5[i], atLon5, atLat5) <= km) {
            return true;
          }
        }
      }
    }
    return false;
  }

  /**
   * The nearest town but a city section to a position in 1e-5 degrees (distance on the local plane), or -1 if none
   * within 20°.
   */
  public int nearest(int lon5, int lat5) {
    double lon = lon5 / 1e5, lat = lat5 / 1e5, cos = Math.max(0.05, Math.cos(Math.toRadians(lat)));
    int x0 = gx(lon), y0 = gy(lat), best = -1;
    double bestD = Double.MAX_VALUE;
    for (int r = 0; r <= 80; r++) {
      for (int dx = -r; dx <= r; dx++) {
        if (2 * Math.abs(dx) > COLUMNS) {
          continue;
        }
        for (int dy = -r; dy <= r; dy++) {
          if (Math.abs(dx) != r && Math.abs(dy) != r) {
            continue;
          }
          List<Integer> here = grid.get(gridKey(Math.floorMod(x0 + dx, COLUMNS), y0 + dy));
          if (here == null) {
            continue;
          }
          for (int i : here) {
            if (section[i]) {
              continue;
            }
            double ddx = dLon5(this.lon5[i], lon5) / 1e5 * cos, ddy = (this.lat5[i] - lat5) / 1e5,
              d = ddx * ddx + ddy * ddy;
            if (d < bestD || (d == bestD && i < best)) {
              bestD = d;
              best = i;
            }
          }
        }
      }
      // every cell not yet seen is at least r cells away, each at least CELL * cos wide
      double unseen = r * CELL * cos;
      if (best >= 0 && bestD <= unseen * unseen) {
        break;
      }
    }
    return best;
  }
}
