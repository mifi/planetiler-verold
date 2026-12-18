package org.openmaptiles.search;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** The few encodings the search archive's shards and the build's records are made of: varints, zigzag, strings. */
final class Bytes {
  private Bytes() {}

  /** A growing byte array written front to back. */
  static final class Out {
    private byte[] b = new byte[256];
    private int n = 0;

    private void need(int k) {
      if (n + k > b.length) {
        b = Arrays.copyOf(b, Math.max(b.length * 2, n + k));
      }
    }

    /** An unsigned LEB128 varint. */
    Out u(long v) {
      need(10);
      while ((v & ~0x7FL) != 0) {
        b[n++] = (byte) ((v & 0x7F) | 0x80);
        v >>>= 7;
      }
      b[n++] = (byte) v;
      return this;
    }

    /** A signed varint, zigzag-encoded: 0, -1, 1, -2, 2 ... as 0, 1, 2, 3, 4 ... */
    Out s(long v) {
      return u((v << 1) ^ (v >> 63));
    }

    /** A string: its UTF-8 length as a varint, then its UTF-8 bytes. */
    Out str(String text) {
      return raw(text.getBytes(StandardCharsets.UTF_8), true);
    }

    Out raw(byte[] bytes, boolean withLength) {
      if (withLength) {
        u(bytes.length);
      }
      need(bytes.length);
      System.arraycopy(bytes, 0, b, n, bytes.length);
      n += bytes.length;
      return this;
    }

    Out i32(int v) {
      need(4);
      b[n++] = (byte) (v >>> 24);
      b[n++] = (byte) (v >>> 16);
      b[n++] = (byte) (v >>> 8);
      b[n++] = (byte) v;
      return this;
    }

    int size() {
      return n;
    }

    byte[] bytes() {
      return Arrays.copyOf(b, n);
    }
  }

  /** Reads what {@link Out} wrote. */
  static final class In {
    private final byte[] b;
    int pos;

    In(byte[] b) {
      this(b, 0);
    }

    In(byte[] b, int pos) {
      this.b = b;
      this.pos = pos;
    }

    long u() {
      long v = 0;
      for (int shift = 0;; shift += 7) {
        byte x = b[pos++];
        v |= (long) (x & 0x7F) << shift;
        if (x >= 0) {
          return v;
        }
      }
    }

    int ui() {
      return Math.toIntExact(u());
    }

    long s() {
      long v = u();
      return (v >>> 1) ^ -(v & 1);
    }

    String str() {
      int len = ui();
      String text = new String(b, pos, len, StandardCharsets.UTF_8);
      pos += len;
      return text;
    }

    /** A u length, then that many bytes. */
    byte[] bytes() {
      int len = ui();
      byte[] out = java.util.Arrays.copyOfRange(b, pos, pos + len);
      pos += len;
      return out;
    }

    int i32() {
      int v = ((b[pos] & 0xFF) << 24) | ((b[pos + 1] & 0xFF) << 16) | ((b[pos + 2] & 0xFF) << 8) | (b[pos + 3] & 0xFF);
      pos += 4;
      return v;
    }

    boolean more() {
      return pos < b.length;
    }
  }
}
