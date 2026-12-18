package org.openmaptiles.search;

import com.onthegomap.planetiler.geo.TileCoord;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Where a shard sits in the archive. Each layer has a fixed zoom {@code L}; a quadtree cell z/x/y (z &le; L) is one
 * PMTiles directory entry at the tile id of its first z(L) descendant, with {@code runLength = 4^(L-z)}: the Hilbert
 * curve numbers a cell's descendants at any deeper zoom as one contiguous run, so a point's shard is the one
 * {@code getZxy(L, x, y)} of the z(L) tile it is in.
 */
public final class Cells {
  private Cells() {}

  /** A quadtree cell. */
  public record Cell(int z, int x, int y) {

    /** The tile id of its first descendant at zoom {@code layerZoom}. */
    public long first(int layerZoom) {
      return base(layerZoom) + ((tileId(z, x, y) - base(z)) << (2 * (layerZoom - z)));
    }

    /** How many tiles at zoom {@code layerZoom} it covers, 4^(L-z). */
    public long runLength(int layerZoom) {
      return 1L << (2 * (layerZoom - z));
    }

    List<Cell> children() {
      List<Cell> kids = new ArrayList<>(4);
      for (int dy = 0; dy < 2; dy++) {
        for (int dx = 0; dx < 2; dx++) {
          kids.add(new Cell(z + 1, x * 2 + dx, y * 2 + dy));
        }
      }
      return kids;
    }
  }

  /** The id of the first tile at zoom z: (4^z - 1) / 3. */
  public static long base(int z) {
    return ((1L << (2 * z)) - 1) / 3;
  }

  /** The PMTiles tile id of z/x/y. */
  public static long tileId(int z, int x, int y) {
    return TileCoord.ofXYZ(x, y, z).hilbertEncoded();
  }

  /**
   * Bucket {@code i} of a numbered layer at zoom z (the towns index, phase 2's name index): the tile with id
   * {@code base(z) + i}, read by that id or by its z/x/y. A zoom holds 4^z of them.
   */
  public static long numbered(int z, int i) {
    if (i < 0 || i >= numberedTiles(z)) {
      throw new IllegalArgumentException("bucket " + i + " is not at z" + z);
    }
    return base(z) + i;
  }

  public static long numberedTiles(int z) {
    return 1L << (2 * z);
  }

  /** The cell a directory entry stands for: the inverse of {@link Cell#first} and {@link Cell#runLength}. */
  public static Cell cellOf(long first, long runLength, int layerZoom) {
    int z = layerZoom - Long.numberOfTrailingZeros(runLength) / 2;
    TileCoord c = TileCoord.hilbertDecode(base(z) + ((first - base(layerZoom)) >> (2 * (layerZoom - z))));
    return new Cell(c.z(), c.x(), c.y());
  }

  /** The tile x of a longitude at zoom z (web mercator), clamped to the world. */
  public static int tileX(double lon, int z) {
    long n = 1L << z;
    return (int) Math.clamp((long) Math.floor((lon + 180) / 360 * n), 0, n - 1);
  }

  /** The tile y of a latitude at zoom z (web mercator), clamped to the world. */
  public static int tileY(double lat, int z) {
    long n = 1L << z;
    double s = Math.sin(lat * Math.PI / 180);
    return (int) Math.clamp((long) Math.floor((0.5 - Math.log((1 + s) / (1 - s)) / (4 * Math.PI)) * n), 0, n - 1);
  }

  /** The tile id at zoom z of a position in 1e-5 degrees, as everything is kept here. */
  public static long tileIdAt(int lon5, int lat5, int z) {
    return tileId(z, tileX(lon5 / 1e5, z), tileY(lat5 / 1e5, z));
  }

  /**
   * The density quadtree: from z0 down, a cell is a shard once its weight is at most {@code target} or it is at the
   * layer's zoom; cells with no weight are left out. {@code ids} are the sorted distinct tile ids at the layer's zoom
   * that have any weight, {@code sums[i]} the weight of {@code ids[0..i)}. Returns the cells in tile id order.
   */
  public static List<Cell> plan(long[] ids, long[] sums, int layerZoom, long target) {
    List<Cell> out = new ArrayList<>();
    split(new Cell(0, 0, 0), ids, sums, layerZoom, target, out);
    return out;
  }

  private static void split(Cell cell, long[] ids, long[] sums, int layerZoom, long target, List<Cell> out) {
    long first = cell.first(layerZoom);
    int lo = lowerBound(ids, first), hi = lowerBound(ids, first + cell.runLength(layerZoom));
    long weight = sums[hi] - sums[lo];
    if (weight == 0) {
      return;
    }
    if (weight <= target || cell.z() == layerZoom) {
      out.add(cell);
      return;
    }
    List<Cell> kids = cell.children();
    kids.sort(Comparator.comparingLong(c -> c.first(layerZoom)));
    for (Cell kid : kids) {
      split(kid, ids, sums, layerZoom, target, out);
    }
  }

  /** The first index whose id is at least {@code id}. */
  static int lowerBound(long[] ids, long id) {
    int i = Arrays.binarySearch(ids, id);
    if (i < 0) {
      return -i - 1;
    }
    while (i > 0 && ids[i - 1] == id) {
      i--;
    }
    return i;
  }
}
