package org.openmaptiles.search;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;

/**
 * Records sorted by a long key (a tile id) and then by their bytes, held to {@code chunkBytes} in memory and the rest
 * in sorted chunk files merged on reading, so the planet's ~200 M records need no more heap than a Norway's. Adding is
 * thread-safe; it can be read any number of times once {@link #finish()}ed.
 */
final class KeySort implements Iterable<KeySort.Item>, AutoCloseable {
  /** One record: its key and its bytes. */
  record Item(long key, byte[] value) {}

  private static final Comparator<Item> ORDER = Comparator.comparingLong(Item::key)
    .thenComparing(Item::value, Arrays::compare);
  private final Path dir;
  private final String name;
  private final long chunkBytes;
  private final List<Path> chunks = new ArrayList<>();
  private List<Item> buffer = new ArrayList<>();
  private long buffered = 0;
  private long count = 0;

  KeySort(Path dir, String name, long chunkBytes) {
    this.dir = dir;
    this.name = name;
    this.chunkBytes = chunkBytes;
  }

  synchronized void add(long key, byte[] value) {
    buffer.add(new Item(key, value));
    buffered += value.length + 48;
    count++;
    if (buffered >= chunkBytes) {
      spill();
    }
  }

  long count() {
    return count;
  }

  /** Writes out what is held; after this, only reading. */
  synchronized void finish() {
    if (!buffer.isEmpty() || chunks.isEmpty()) {
      spill();
    }
  }

  private void spill() {
    buffer.sort(ORDER);
    Path file = dir.resolve(name + "-" + chunks.size() + ".bin");
    try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file), 1 << 20))) {
      for (Item item : buffer) {
        out.writeLong(item.key());
        out.writeInt(item.value().length);
        out.write(item.value());
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    chunks.add(file);
    buffer = new ArrayList<>();
    buffered = 0;
  }

  long diskBytes() throws IOException {
    long n = 0;
    for (Path p : chunks) {
      n += Files.size(p);
    }
    return n;
  }

  @Override
  public Iterator<Item> iterator() {
    record Head(Item item, DataInputStream in) {}
    PriorityQueue<Head> heads = new PriorityQueue<>(Comparator.comparing(Head::item, ORDER));
    try {
      for (Path p : chunks) {
        var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(p), 1 << 18));
        Item first = read(in);
        if (first != null) {
          heads.add(new Head(first, in));
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return new Iterator<>() {
      @Override
      public boolean hasNext() {
        return !heads.isEmpty();
      }

      @Override
      public Item next() {
        Head head = heads.poll();
        if (head == null) {
          throw new NoSuchElementException();
        }
        try {
          Item following = read(head.in());
          if (following != null) {
            heads.add(new Head(following, head.in()));
          } else {
            head.in().close();
          }
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        }
        return head.item();
      }
    };
  }

  private static Item read(DataInputStream in) throws IOException {
    long key;
    try {
      key = in.readLong();
    } catch (EOFException e) {
      return null;
    }
    byte[] value = new byte[in.readInt()];
    in.readFully(value);
    return new Item(key, value);
  }

  @Override
  public void close() throws IOException {
    for (Path p : chunks) {
      Files.deleteIfExists(p);
    }
  }
}
