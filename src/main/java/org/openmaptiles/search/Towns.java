package org.openmaptiles.search;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * GeoNames' cities500 (every populated place of 500 people or more, CC BY 4.0: credit GeoNames): the towns a street is
 * labelled with (its nearest) and the towns index "street, town" starts from.
 */
public final class Towns {
  /** How far apart the grid's lines are, in degrees. */
  private static final double CELL = 0.25;
  final String[] name;
  final String[] ascii;
  final String[] alternates;
  final String[] country;
  final String[] admin1;
  final long[] id;
  final long[] population;
  final int[] lon5;
  final int[] lat5;
  private final Map<Long, List<Integer>> grid = new HashMap<>();

  private Towns(List<String[]> rows) {
    int n = rows.size();
    name = new String[n];
    ascii = new String[n];
    alternates = new String[n];
    country = new String[n];
    admin1 = new String[n];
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
      admin1[i] = c[10];
      population[i] = c[14].isEmpty() ? 0 : Long.parseLong(c[14]);
      grid.computeIfAbsent(gridKey(gx(lon5[i] / 1e5), gy(lat5[i] / 1e5)), k -> new ArrayList<>()).add(i);
    }
  }

  /** Reads cities500.txt (GeoNames' tab-separated columns). */
  public static Towns load(Path file) throws IOException {
    List<String[]> rows = new ArrayList<>();
    for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
      if (!line.isEmpty()) {
        rows.add(line.split("\t", -1));
      }
    }
    return new Towns(rows);
  }

  /** Towns from rows in cities500's columns, for tests. */
  static Towns of(List<String[]> rows) {
    return new Towns(rows);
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

  /** The nearest town to a position in 1e-5 degrees (distance on the local plane), or -1 if none within 20°. */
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
