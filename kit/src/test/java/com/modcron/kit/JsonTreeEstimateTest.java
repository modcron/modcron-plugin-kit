// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static java.nio.charset.StandardCharsets.UTF_16LE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * The kit's copy of the JSON tree estimate gives the figures of the fixture table (the same file
 * the Node API and the standard plugin are held to), for text and for bytes in any charset, and
 * reads the text as a stream.
 */
class JsonTreeEstimateTest {
  static final List<JsonTreeFixtures.Fixture> FIXTURES = fixtures();

  static List<JsonTreeFixtures.Fixture> fixtures() {
    try {
      return JsonTreeFixtures.read();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * The API's answer for a fixture: the standard plugin's figure for JSON; empty for a text this
   * cannot read whole as JSON (the not-json rows); deep-201, read whole here, its own count.
   */
  static OptionalLong expected(JsonTreeFixtures.Fixture f) {
    if (f.none() || f.name().startsWith("not-json")) return OptionalLong.empty();
    // read whole here (Jackson's default depth, 500): the standard plugin stops at 200 levels, so
    // its figure is what it counted to there; this counts the whole text (checked below)
    if (f.name().equals("deep-201")) return JsonTreeEstimate.estimate(f.text());
    return OptionalLong.of(f.figure());
  }

  /**
   * Text this cannot read whole as JSON gives no figure, never a small one (a leading character
   * the scan stopped at gave 64 bytes for megabytes): empty, for text and for bytes.
   */
  @Test
  void textThatIsNotJsonToTheScanGivesNoFigure() {
    String records = "[" + "{\"i\":1,\"v\":\"ab\"},".repeat(20_000) + "{\"i\":1}]";
    for (String lead : List.of("\u000B", "\u3000")) {
      String text = lead + records;
      assertThat(JsonTreeEstimate.estimate(text)).as("led by U+%04X", (int) lead.charAt(0)).isEmpty();
      byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
      assertThat(JsonTreeEstimate.estimate(utf8, StandardCharsets.UTF_8))
          .as("bytes led by U+%04X", (int) lead.charAt(0))
          .isEmpty();
    }
    String cut = records.substring(0, records.length() / 2);
    assertThat(JsonTreeEstimate.estimate(cut)).as("a document cut short").isEmpty();
    String plain = "x".repeat(1 << 20);
    assertThat(JsonTreeEstimate.estimate(plain)).as("a megabyte of text that is not JSON").isEmpty();
    assertThat(JsonTreeEstimate.estimate(plain.getBytes(StandardCharsets.UTF_16LE), UTF_16LE))
        .as("the same as UTF-16 bytes")
        .isEmpty();
    assertThat(JsonTreeEstimate.estimate(records)).as("the records alone").isPresent();
  }

  /**
   * Whether the text reads whole as JSON is decided as Jackson's default JsonMapper decides it: a
   * figure exactly where that mapper builds a tree, empty exactly where it refuses the text (a
   * second value, trailing words; blanks after the value are fine).
   */
  @Test
  void aFigureExactlyWhereTheDefaultMapperBuildsATree() {
    var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
    for (String text :
        List.of(
            "{} junk",
            "[1] [2]",
            "{\"a\":1} {\"b\":2}",
            "1 2",
            "\"a\"\"b\"",
            "[1] ,",
            "[1]   ",
            "{\"a\":[1,2]}\n",
            "1",
            "\"ab\"")) {
      boolean built;
      try {
        mapper.readTree(text);
        built = true;
      } catch (RuntimeException refused) {
        built = false;
      }
      assertThat(JsonTreeEstimate.estimate(text).isPresent()).as("'%s'", text).isEqualTo(built);
      assertThat(JsonTreeEstimate.estimate(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8))
          .as("'%s' as bytes", text)
          .isEqualTo(JsonTreeEstimate.estimate(text));
    }
    assertThat(JsonTreeEstimate.estimate("[1] [2]")).isEmpty();
    assertThat(JsonTreeEstimate.estimate("[1]   ")).isPresent();
  }

  /**
   * As deep as Jackson's default mapper reads, a figure; deeper, none (that mapper refuses it): a
   * node parsing with a plain JsonMapper builds a 300-level branch beside wide records, so it must
   * be counted, not given as empty (the engine's own limit of 200 is for sending, later).
   */
  @Test
  void asDeepAsTheDefaultMapperReadsAFigureDeeperNone() {
    String records = "{\"i\":1,\"v\":\"ab\"},".repeat(20_000);
    String deep300 = "[" + records + "[".repeat(299) + "1" + "]".repeat(299) + "]";
    var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
    mapper.readTree(deep300); // the default mapper builds it
    var deep = JsonTreeEstimate.estimate(deep300);
    assertThat(deep).as("300 deep beside 20 000 records").isPresent();
    assertThat(deep.getAsLong())
        .isGreaterThan(JsonTreeEstimate.estimate("[" + records + "1]").getAsLong());
    int over = tools.jackson.core.StreamReadConstraints.DEFAULT_MAX_DEPTH + 1;
    String tooDeep = "[".repeat(over) + "1" + "]".repeat(over);
    assertThat(JsonTreeEstimate.estimate(tooDeep)).as("%d deep", over).isEmpty();
    var fixture =
        FIXTURES.stream().filter(f -> f.name().equals("deep-201")).findFirst().orElseThrow();
    assertThat(JsonTreeEstimate.estimate(fixture.text()).getAsLong())
        .isGreaterThanOrEqualTo(fixture.figure());
  }

  /**
   * A caller whose parser accepts more than JSON (a leading character, comments) reserves the
   * typical figure for the text's length when there is no figure: never a small one for a tree
   * its parser will build.
   */
  @Test
  void aLenientCallerReservesTheTypicalFigureWhenThereIsNone() {
    String text = "\u000B[" + "{\"i\":1,\"v\":\"ab\"},".repeat(20_000) + "{\"i\":1}]";
    long reserve =
        JsonTreeEstimate.estimate(text)
            .orElseGet(() -> JsonTreeEstimate.typical(text.length()));
    assertThat(reserve).isEqualTo(JsonTreeEstimate.typical(text.length()));
    long strict = JsonTreeEstimate.estimate(text.substring(1)).getAsLong();
    assertThat(reserve).as("about what the tree takes").isGreaterThan(strict / 2);
  }

  /**
   * The figure is in two parts, the lists and objects of one copy and the values held once: the
   * table's figure is three copies of the first and the second once; the node's own tree is one of
   * each. For every fixture, as text and as bytes.
   */
  @Test
  void theFigureIsThreeCopiesOfTheListsAndObjectsAndTheValuesOnce() {
    for (JsonTreeFixtures.Fixture f : FIXTURES) {
      for (var parts :
          List.of(
              JsonTreeEstimate.parts(f.text()),
              JsonTreeEstimate.parts(f.text().getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8))) {
        OptionalLong expected = expected(f);
        assertThat(parts.isPresent()).as(f.name()).isEqualTo(expected.isPresent());
        if (parts.isEmpty()) continue;
        JsonTreeEstimate.Parts p = parts.get();
        assertThat(JsonTreeEstimate.COPIES * p.containers() + p.values())
            .as(f.name())
            .isEqualTo(expected.getAsLong());
        assertThat(p.withCopies()).as(f.name()).isEqualTo(expected.getAsLong());
        assertThat(p.ownCopy()).as(f.name()).isEqualTo(p.containers() + p.values());
      }
    }
  }

  /**
   * Past the field names kept apart (by count, and by their characters), every further new name is
   * counted each time it comes, as the Node API counts it. The figures are the Node API 0.22.0's
   * ({@code MemoryEstimate.jsonTree} at 9023ed93) for the same texts.
   */
  @Test
  void namesPastTheKeptOnesAreCountedEachTime() {
    StringBuilder b = new StringBuilder("[");
    for (int i = 0; i < JsonTreeEstimate.DISTINCT_NAMES; i++) b.append("{\"a").append(i).append("\":1},");
    String pastTheCount = b.append("{\"zz\":1},{\"zz\":1}]").toString();
    assertThat(JsonTreeEstimate.estimate(pastTheCount)).hasValue(6_810_208);
    String a = "a".repeat(40_000);
    String z = "b".repeat(40_000); // with a, past the characters kept apart
    String pastTheChars = "[{\"" + a + "\":1},{\"" + z + "\":1},{\"" + z + "\":1},{\"" + a + "\":1}]";
    assertThat(JsonTreeEstimate.estimate(pastTheChars)).hasValue(122_936);
  }

  /**
   * A tree already built is counted as its text is: the lists and objects of one copy, for every
   * fixture the mapper reads.
   */
  @Test
  void aBuiltTreeHasTheListsAndObjectsItsTextCounts() {
    int trees = 0;
    for (JsonTreeFixtures.Fixture f : FIXTURES) {
      var parts = JsonTreeEstimate.parts(f.text());
      if (parts.isEmpty()) continue;
      var tree = KitHttp.JSON.readTree(f.text());
      assertThat(JsonTreeEstimate.containers(tree)).as(f.name()).isEqualTo(parts.get().containers());
      trees++;
    }
    assertThat(trees).isGreaterThan(40);
  }

  /**
   * [1] by hand, from the sizes: a list and its first array, a copy; the tree's start and an int,
   * once.
   */
  @Test
  void theOwnCopyOfAOneItemListByHand() {
    JsonTreeEstimate.Parts p = JsonTreeEstimate.parts("[1]").orElseThrow();
    long array =
        (JsonTreeEstimate.Sizes.ARRAY
                + JsonTreeEstimate.Sizes.PLACE * JsonTreeEstimate.Sizes.ARRAY_FIRST_PLACES
                + 7)
            / 8
            * 8;
    assertThat(p.containers()).isEqualTo(JsonTreeEstimate.Sizes.LIST + array);
    assertThat(p.values()).isEqualTo(JsonTreeEstimate.Sizes.TREE + JsonTreeEstimate.Sizes.INT);
    assertThat(p.ownCopy()).isEqualTo(p.containers() + p.values());
  }

  @Test
  void textGivesTheFigureOfEveryFixture() {
    assertThat(FIXTURES).hasSizeGreaterThan(40);
    for (JsonTreeFixtures.Fixture f : FIXTURES) {
      assertThat(JsonTreeEstimate.estimate(f.text())).as(f.name()).isEqualTo(expected(f));
      assertThat(JsonTreeEstimate.estimate(new StringBuilder(f.text()))).as(f.name()).isEqualTo(expected(f));
    }
  }

  @Test
  void bytesGiveTheFigureOfTheTextInUtf8Utf16AndLatin1() {
    List<Charset> unicode =
        List.of(
            StandardCharsets.UTF_8,
            StandardCharsets.UTF_16,
            StandardCharsets.UTF_16BE,
            StandardCharsets.UTF_16LE);
    int latin1 = 0;
    for (JsonTreeFixtures.Fixture f : FIXTURES) {
      for (Charset cs : unicode) {
        assertThat(JsonTreeEstimate.estimate(f.text().getBytes(cs), cs))
            .as(f.name() + " " + cs)
            .isEqualTo(expected(f));
      }
      if (StandardCharsets.ISO_8859_1.newEncoder().canEncode(f.text())) {
        latin1++;
        assertThat(JsonTreeEstimate.estimate(f.text().getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.ISO_8859_1))
            .as(f.name() + " latin-1")
            .isEqualTo(expected(f));
      }
    }
    assertThat(latin1).isGreaterThan(30);
  }

  /**
   * A byte order mark before the text (as some clients send UTF-8 bodies) gives the figure of the
   * text without it: Jackson's reading of bytes skips it, so the tree is built whole (the
   * estimate stopped at the mark and gave 64 for a 15 MB tree).
   */
  @Test
  void aByteOrderMarkBeforeTheTextGivesTheFigureOfTheText() {
    byte[] mark = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
    for (JsonTreeFixtures.Fixture f : FIXTURES) {
      byte[] text = f.text().getBytes(StandardCharsets.UTF_8);
      byte[] marked = new byte[mark.length + text.length];
      System.arraycopy(mark, 0, marked, 0, mark.length);
      System.arraycopy(text, 0, marked, mark.length, text.length);
      assertThat(JsonTreeEstimate.estimate(marked, StandardCharsets.UTF_8))
          .as(f.name() + " UTF-8 with its mark")
          .isEqualTo(expected(f));
      for (Charset cs : List.of(StandardCharsets.UTF_16BE, StandardCharsets.UTF_16LE))
        assertThat(JsonTreeEstimate.estimate(("\uFEFF" + f.text()).getBytes(cs), cs))
            .as(f.name() + " " + cs + " with its mark")
            .isEqualTo(expected(f));
      assertThat(JsonTreeEstimate.estimate("\uFEFF" + f.text()))
          .as(f.name() + " text with its mark")
          .isEqualTo(expected(f));
    }
  }

  /** A text longer than the decoder's piece: the pieces must not change a figure. */
  @Test
  void aTextOverManyPiecesGivesTheSameFigureAsText() {
    StringBuilder b = new StringBuilder("[");
    for (int i = 0; i < 3000; i++) {
      b.append(i == 0 ? "" : ",").append("\"").append("é€x".repeat(i % 7)).append(i).append("\"");
    }
    String text = b.append("]").toString();
    long figure = JsonTreeEstimate.estimate(text).getAsLong();
    assertThat(figure).isGreaterThan(100_000);
    assertThat(JsonTreeEstimate.estimate(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8)).hasValue(figure);
    assertThat(JsonTreeEstimate.estimate(text.getBytes(StandardCharsets.UTF_16LE), StandardCharsets.UTF_16LE)).hasValue(figure);
  }

  @Test
  void nothingIsGivenForNothing() {
    assertThatNullPointerException().isThrownBy(() -> JsonTreeEstimate.estimate((CharSequence) null));
    assertThatNullPointerException().isThrownBy(() -> JsonTreeEstimate.estimate(null, StandardCharsets.UTF_8));
    assertThatNullPointerException().isThrownBy(() -> JsonTreeEstimate.estimate(new byte[0], null));
  }

  @Test
  void typicalIsThirtyNineACharacterAndSixtyFour() {
    assertThat(JsonTreeEstimate.typical(0)).isEqualTo(64);
    assertThat(JsonTreeEstimate.typical(100)).isEqualTo(3964);
  }

  /** The javadoc's words: lists of empty objects take more than it gives. */
  @Test
  void typicalIsNotAnUpperBound() {
    JsonTreeFixtures.Fixture empties = fixture("empty-objects-many");
    assertThat(empties.figure()).isGreaterThan(JsonTreeEstimate.typical(empties.text().length()));
  }

  private static JsonTreeFixtures.Fixture fixture(String name) {
    return FIXTURES.stream().filter(f -> f.name().equals(name)).findFirst().orElseThrow();
  }

  /** A long list of records that is never held: the text is made as it is read. */
  record Repeated(String head, String unit, int times, String tail) implements CharSequence {
    @Override
    public int length() {
      return head.length() + unit.length() * times + tail.length();
    }

    @Override
    public char charAt(int i) {
      if (i < head.length()) return head.charAt(i);
      i -= head.length();
      if (i < unit.length() * times) return unit.charAt(i % unit.length());
      return tail.charAt(i - unit.length() * times);
    }

    @Override
    public CharSequence subSequence(int from, int to) {
      throw new UnsupportedOperationException("a count reads characters one by one");
    }

    @Override
    public String toString() {
      throw new UnsupportedOperationException("a count never makes the text a string");
    }
  }

  private static long allocatedBy(Runnable work) {
    var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long id = Thread.currentThread().threadId();
    long before = threads.getThreadAllocatedBytes(id);
    work.run();
    return threads.getThreadAllocatedBytes(id) - before;
  }

  /**
   * One text of twenty million characters among small values: the count allocates nothing the size
   * of it (a copy would be 20 MB at the least), for text and for bytes.
   */
  @Test
  void aTextOfTwentyMillionCharactersIsNeverCopied() {
    Repeated text = new Repeated("[{\"v\":\"", "abcdefgh", 2_500_000, "\"},1,\"x\"]");
    long[] figure = new long[1];
    long allocated = allocatedBy(() -> figure[0] = JsonTreeEstimate.estimate(text).getAsLong());
    assertThat(figure[0]).isBetween(20_000_000L, 20_100_000L); // the text once, its Latin-1 bytes
    assertThat(allocated).as("allocated bytes").isLessThan(1_000_000);

    byte[] bytes = new byte[text.length()];
    for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) text.charAt(i);
    long[] same = new long[1];
    long allocatedForBytes =
        allocatedBy(() -> same[0] = JsonTreeEstimate.estimate(bytes, StandardCharsets.UTF_8).getAsLong());
    assertThat(same[0]).isEqualTo(figure[0]);
    assertThat(allocatedForBytes).as("allocated bytes").isLessThan(1_000_000);
  }

  /** What the help says: a list of small records, numbered as they come, is within the estimate. */
  @Test
  void typicalCoversAListOfSmallRecordsNumberedAsTheyCome() {
    StringBuilder b = new StringBuilder("[");
    for (int k = 1; b.length() < 1_000_000; k++) b.append("{\"i\":").append(k).append(",\"v\":\"ab\"},");
    String records = b.append("{\"i\":0,\"v\":\"z\"}]").toString();
    assertThat(JsonTreeEstimate.estimate(records).getAsLong())
        .isLessThanOrEqualTo(JsonTreeEstimate.typical(records.length()));
    assertThat(JsonTreeEstimate.estimate(records.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8))
        .isEqualTo(JsonTreeEstimate.estimate(records));
  }
}
