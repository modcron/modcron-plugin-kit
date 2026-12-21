// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.Charset;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the tree that JSON text parses to takes on the heap, counted before it is parsed: a
 * streaming read of the text that keeps nothing but a few counters, so what it allocates does not
 * grow with the text (the field names kept apart to count each once are the one exception, and
 * are capped). Empty when Jackson's default mapper does not read the text whole as JSON: that
 * mapper then builds no tree.
 *
 * <p>The kit's own copy of the Node API's JSON tree estimate ({@code MemoryEstimate.jsonTree},
 * Node API 0.22), so that a plugin needs no newer Node API for it. It gives the same figures,
 * pinned by the same fixture table. Every size it counts with is in {@link Sizes}, as a class
 * histogram gives them (JDK 27, compressed pointers).
 */
final class JsonTreeEstimate {
  private JsonTreeEstimate() {}

  /**
   * The deepest nesting read, as Jackson's default mapper reads it (500 in Jackson 3.3): deeper,
   * no figure, as that mapper refuses the text. Not the engine's own limit on a message (200): a
   * node may build a deeper tree before the engine refuses to send it, and it must be counted.
   */
  static final int MAX_NESTING_DEPTH = StreamReadConstraints.DEFAULT_MAX_DEPTH;

  /** The lists and objects of a value in the node's own copy and each copy the engine makes. */
  static final int COPIES = 3;

  /** Field names kept apart to count each once; beyond this many, every name is counted. */
  static final int DISTINCT_NAMES = 10_000;

  /** The characters of the names kept apart, at most. */
  static final int NAME_CHARS = 64 * 1024;

  /** {@link #typical}'s bytes a character: a list of small records counts 37 to 38.3. */
  static final long TYPICAL_PER_CHAR = 39;

  /** The sizes, in bytes, of what a tree is made of; every figure the count uses is here. */
  static final class Sizes {
    private Sizes() {}

    /** A tree's start: counted for any text, even one with no value. */
    static final long TREE = 64;

    /** A text value's node, besides its string ({@link #STRING}). */
    static final long TEXT_VALUE = 16;

    /** A string, besides its bytes (rounded up to eight): its node and the string object. */
    static final long STRING = 24 + 16;

    /** A whole number that fits an int. */
    static final long INT = 16;

    /** A whole number that fits a long. */
    static final long LONG = 24;

    /** A larger whole number: its node, the BigInteger and its array, before its digits' ints. */
    static final long BIG_INTEGER = 16 + 40 + 16;

    /** A number with a fraction or exponent: a double (the mapper reads no BigDecimal). */
    static final long DOUBLE = 24;

    /** An object node with its map (16 + 56), and 16 for the view a node's deepCopy makes. */
    static final long OBJECT = 16 + 56 + 16;

    /** A list node with its list. */
    static final long LIST = 16 + 24;

    /** The places of an object's table when it gets its first entry; doubled past 3/4 full. */
    static final long TABLE_FIRST_PLACES = 16;

    /** An object's table, besides its places. */
    static final long TABLE = 16;

    /** One place of a table or of a list's array. */
    static final long PLACE = 4;

    /** One field of an object: its entry. */
    static final long ENTRY = 32;

    /** The places of a list's array when it gets its first item; half as large again when full. */
    static final long ARRAY_FIRST_PLACES = 10;

    /** A list's array, besides its places. */
    static final long ARRAY = 16;
  }

  private static final JsonMapper MAPPER =
      JsonMapper.builder(
              JsonFactory.builder()
                  .streamReadConstraints(
                      StreamReadConstraints.builder().maxNestingDepth(MAX_NESTING_DEPTH).build())
                  .build())
          .build();

  static long typical(long chars) {
    return TYPICAL_PER_CHAR * chars + Sizes.TREE;
  }

  /**
   * A count in its two parts: the lists and objects of one copy, which the node's own tree and each
   * copy the engine makes hold, and the values (texts, numbers, names), held once.
   */
  record Parts(long containers, long values) {
    /** The tree as the node holds it: one copy. */
    long ownCopy() {
      return containers + values;
    }

    /** The node's tree and the engine's copies of it, as the Node API's estimate gives it. */
    long withCopies() {
      return COPIES * containers + values;
    }
  }

  /** What JSON text parses to, in its parts; empty when the default mapper builds no tree. */
  static java.util.Optional<Parts> parts(CharSequence json) {
    Objects.requireNonNull(json, "json");
    // one leading byte order mark is not counted as JSON: without this, the parse stopped on it
    // and the figure was 64 for any text (a reader that reserved this figure and then parsed
    // bytes, whose mark Jackson skips, held 64 bytes for a 15 MB tree)
    CharSequence text = json.length() > 0 && json.charAt(0) == BOM ? new After(json, 1) : json;
    return count(new CharSequenceReader(text), new InMemory(text));
  }

  /** {@link #parts(CharSequence)} for JSON text held as bytes in this charset. */
  static java.util.Optional<Parts> parts(byte[] json, Charset charset) {
    Objects.requireNonNull(json, "json");
    Objects.requireNonNull(charset, "charset");
    // two decodings of the same bytes, a piece at a time: one for the parser, one for the scan
    // of the texts' characters, which only ever moves forward
    // each skips one leading byte order mark, as Jackson's own reading of bytes does, so the two
    // keep the same places
    return count(
        new AfterMark(new InputStreamReader(new ByteArrayInputStream(json), charset)),
        new Forward(new AfterMark(new InputStreamReader(new ByteArrayInputStream(json), charset))));
  }

  private static java.util.OptionalLong withCopies(java.util.Optional<Parts> parts) {
    return parts.isPresent()
        ? java.util.OptionalLong.of(parts.get().withCopies())
        : java.util.OptionalLong.empty();
  }

  /** The Node API's figure: the node's tree and the engine's copies; empty when none is built. */
  static java.util.OptionalLong estimate(CharSequence json) {
    Objects.requireNonNull(json, "json");
    return withCopies(parts(json));
  }

  /** The byte order mark, as a decoder gives it. */
  private static final char BOM = '\uFEFF';

  /** {@link #estimate(CharSequence)} for JSON text held as bytes in this charset. */
  static java.util.OptionalLong estimate(byte[] json, Charset charset) {
    return withCopies(parts(json, charset));
  }

  /** A text from a place on, with nothing copied. */
  private record After(CharSequence whole, int from) implements CharSequence {
    @Override
    public int length() {
      return whole.length() - from;
    }

    @Override
    public char charAt(int i) {
      return whole.charAt(from + i);
    }

    @Override
    public CharSequence subSequence(int start, int end) {
      return whole.subSequence(from + start, from + end);
    }
  }

  /** A reader that leaves out one byte order mark at the start. */
  private static final class AfterMark extends Reader {
    private final Reader in;
    private boolean started;

    AfterMark(Reader in) {
      this.in = in;
    }

    @Override
    public int read(char[] into, int off, int len) throws IOException {
      if (len == 0) return 0;
      if (!started) {
        started = true;
        int first = in.read();
        if (first < 0) return -1;
        if (first != BOM) {
          into[off] = (char) first;
          if (len == 1) return 1;
          int n = in.read(into, off + 1, len - 1);
          return n < 0 ? 1 : n + 1;
        }
      }
      return in.read(into, off, len);
    }

    @Override
    public void close() throws IOException {
      in.close();
    }
  }

  /** Where the characters of the texts are read from, from a place on, never back. */
  private interface Source {
    /**
     * What the text between a value's opening quote ({@code from}) and the next token ({@code to},
     * or {@link Long#MAX_VALUE} for the end) takes: at most the characters there, two bytes each
     * if any is past Latin-1.
     */
    long textBytes(long from, long to);
  }

  /** The text is there to read, whole. */
  private record InMemory(CharSequence source) implements Source {
    @Override
    public long textBytes(long from, long to) {
      int a = (int) Math.max(0, from + 1);
      int b = (int) Math.min(source.length(), Math.max(a, to));
      boolean wide = false;
      for (int i = a; i < b && !wide; i++) wide = source.charAt(i) > 0xFF;
      return wide ? 2L * (b - a) : (b - a);
    }
  }

  /** A decoding read a piece at a time, kept forward only: what was read is gone. */
  private static final class Forward implements Source {
    private final Reader in;
    private final char[] piece = new char[4096];
    private int at;
    private int limit;
    private long position; // the characters before piece[at]
    private boolean ended;

    Forward(Reader in) {
      this.in = in;
    }

    private boolean fill() {
      while (at >= limit) {
        if (ended) return false;
        try {
          int n = in.read(piece, 0, piece.length);
          if (n < 0) ended = true;
          at = 0;
          limit = Math.max(n, 0);
        } catch (IOException e) {
          ended = true; // the parser fails on the same bytes in its own way
        }
      }
      return true;
    }

    @Override
    public long textBytes(long from, long to) {
      long a = Math.max(position, from + 1);
      long b = Math.max(a, to);
      while (position < a && fill()) {
        int skip = (int) Math.min(a - position, limit - at);
        at += skip;
        position += skip;
      }
      long chars = 0;
      boolean wide = false;
      while (position < b && fill()) {
        int n = (int) Math.min(b - position, limit - at);
        for (int i = at; i < at + n && !wide; i++) wide = piece[i] > 0xFF;
        at += n;
        position += n;
        chars += n;
      }
      return wide ? 2 * chars : chars;
    }
  }

  /** A read of the characters, with nothing copied. */
  private static final class CharSequenceReader extends Reader {
    private final CharSequence source;
    private int next;

    CharSequenceReader(CharSequence source) {
      this.source = source;
    }

    @Override
    public int read(char[] into, int off, int len) {
      int n = Math.min(len, source.length() - next);
      if (n <= 0) return len == 0 ? 0 : -1;
      for (int i = 0; i < n; i++) into[off + i] = source.charAt(next + i);
      next += n;
      return n;
    }

    @Override
    public void close() {}
  }

  private static java.util.Optional<Parts> count(Reader reader, Source source) {
    Containers c = new Containers();
    long values = Sizes.TREE;
    Set<String> names = new HashSet<>();
    long nameChars = 0;
    long stringAt = -1; // a text value's opening quote, its end not yet known
    int depth = 0;
    boolean whole = false; // one value read to its end: anything after it is refused
    try (JsonParser p = MAPPER.createParser(reader)) {
      for (JsonToken t; (t = p.nextToken()) != null; ) {
        // a second value, or anything after the first: a JSON mapper refuses the text
        // (FAIL_ON_TRAILING_TOKENS, on by default), so no tree is built and there is no figure
        if (whole) return java.util.Optional.empty();
        if (t.isStructStart()) depth++;
        else if (t.isStructEnd()) depth--;
        if (depth == 0 && t != JsonToken.PROPERTY_NAME) whole = true;
        if (stringAt >= 0) {
          values += text(source.textBytes(stringAt, p.currentTokenLocation().getCharOffset()));
          stringAt = -1;
        }
        switch (t) {
          case START_OBJECT -> c.open(true);
          case START_ARRAY -> c.open(false);
          case END_OBJECT, END_ARRAY -> c.close();
          case PROPERTY_NAME -> {
            String n = p.currentName();
            // names are held once each by the parser's table of names: counted once while few
            // and short (so the set kept to tell them apart stays small); past that, every time
            boolean room = names.size() < DISTINCT_NAMES && nameChars + n.length() <= NAME_CHARS;
            boolean first = room ? names.add(n) : !names.contains(n);
            if (first) {
              values += text(wide(n) ? 2L * n.length() : n.length());
              if (room) nameChars += n.length();
            }
          }
          case VALUE_STRING -> {
            // counted from the source between its quote and the next token, never read into a
            // string here: the parser skips a text not asked for, so a long one is not copied
            // (its escapes count as written, at least what they become)
            c.item();
            values += Sizes.TEXT_VALUE;
            stringAt = p.currentTokenLocation().getCharOffset();
          }
          case VALUE_NUMBER_INT -> {
            c.item();
            values +=
                switch (p.getNumberType()) {
                  case INT -> Sizes.INT;
                  case LONG -> Sizes.LONG;
                  default -> Sizes.BIG_INTEGER + p.getString().length() / 2; // and its ints
                };
          }
          case VALUE_NUMBER_FLOAT -> {
            c.item();
            values += Sizes.DOUBLE;
          }
          default -> c.item(); // true, false, null: one shared node each
        }
      }
      if (stringAt >= 0) {
        values += text(source.textBytes(stringAt, Long.MAX_VALUE));
      }
    } catch (RuntimeException notJson) {
      // not read whole as JSON: no figure (a small one would tell a more lenient parser that a
      // tree of megabytes costs bytes)
      return java.util.Optional.empty();
    }
    return java.util.Optional.of(new Parts(c.bytes, values));
  }

  private static boolean wide(String s) {
    for (int i = 0, n = s.length(); i < n; i++) if (s.charAt(i) > 0xFF) return true;
    return false;
  }

  /** A text node's string: the node, the string and its bytes, rounded up to eight. */
  private static long text(long bytes) {
    return Sizes.STRING + (bytes + 7) / 8 * 8;
  }

  /**
   * The lists and objects of one copy of a value: an object node with its map, the map's table
   * once it has an entry, and an entry a field; a list node with its list, and the list's array
   * once it has an item ({@link Sizes}).
   */
  private static final class Containers {
    long bytes;
    private long[] counts = new long[16];
    private boolean[] objects = new boolean[16];
    private int depth;

    void open(boolean object) {
      item();
      bytes += opened(object);
      if (depth == counts.length) {
        counts = Arrays.copyOf(counts, depth * 2);
        objects = Arrays.copyOf(objects, depth * 2);
      }
      counts[depth] = 0;
      objects[depth++] = object;
    }

    void item() {
      if (depth > 0) counts[depth - 1]++;
    }

    void close() {
      long n = counts[--depth];
      bytes += closed(objects[depth], n);
    }
  }

  /** An object or a list, before its items. */
  private static long opened(boolean object) {
    return object ? Sizes.OBJECT : Sizes.LIST;
  }

  /** The table of an object with {@code n} fields, or the array of a list with {@code n} items. */
  private static long closed(boolean object, long n) {
    if (n == 0) return 0;
    if (object) {
      long table = Sizes.TABLE_FIRST_PLACES;
      while (n > table * 3 / 4) table *= 2;
      return Sizes.TABLE + Sizes.PLACE * table + Sizes.ENTRY * n;
    }
    long places = Sizes.ARRAY_FIRST_PLACES;
    while (places < n) places += places >> 1;
    return (Sizes.ARRAY + Sizes.PLACE * places + 7) / 8 * 8;
  }

  /**
   * The lists and objects of one copy of a tree already built, as {@link Parts#containers()}
   * counts them from its text: what each copy the engine makes of it holds besides the values it
   * shares. Walks the tree once, keeping only the lists and objects still to visit.
   */
  static long containers(tools.jackson.databind.JsonNode tree) {
    long bytes = 0;
    java.util.ArrayDeque<tools.jackson.databind.JsonNode> next = new java.util.ArrayDeque<>();
    next.push(tree);
    while (!next.isEmpty()) {
      tools.jackson.databind.JsonNode n = next.pop();
      if (!n.isContainer()) continue;
      bytes += opened(n.isObject()) + closed(n.isObject(), n.size());
      for (tools.jackson.databind.JsonNode child : n.values()) {
        if (child.isContainer()) next.push(child);
      }
    }
    return bytes;
  }
}
