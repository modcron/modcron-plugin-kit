// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.MemoryLease;
import com.modcron.node.Overloaded;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * An answer's {@link KitAnswer#json()} grows its working memory by the node's own tree, counted
 * from the body before it is parsed, for every text of the fixture table in every encoding the
 * mapper reads; a body that gives no figure is refused without a parse, and the kit's mapper
 * refuses it too.
 */
class JsonAnswerCountTest {
  static final List<JsonTreeFixtures.Fixture> FIXTURES = JsonTreeEstimateTest.FIXTURES;

  /** The encodings a service may send JSON in, each with and without its byte order mark. */
  static final List<Map.Entry<String, byte[]>> encodings(String text) {
    byte[] mark8 = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
    byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
    byte[] marked8 = new byte[mark8.length + utf8.length];
    System.arraycopy(mark8, 0, marked8, 0, mark8.length);
    System.arraycopy(utf8, 0, marked8, mark8.length, utf8.length);
    return List.of(
        Map.entry("UTF-8", utf8),
        Map.entry("UTF-8 marked", marked8),
        Map.entry("UTF-16BE", text.getBytes(StandardCharsets.UTF_16BE)),
        Map.entry("UTF-16LE", text.getBytes(StandardCharsets.UTF_16LE)),
        Map.entry("UTF-16 marked", text.getBytes(StandardCharsets.UTF_16)),
        Map.entry("UTF-16LE marked", ("\uFEFF" + text).getBytes(StandardCharsets.UTF_16LE)),
        Map.entry("UTF-32BE", text.getBytes(Charset.forName("UTF-32BE"))),
        Map.entry("UTF-32LE", text.getBytes(Charset.forName("UTF-32LE"))));
  }

  private static KitAnswer answer(byte[] body, MemoryLease lease, String sent) {
    return new KitAnswer(200, Map.of("content-type", "application/json"), body, lease, "Example", sent);
  }

  private static boolean mapperBuilds(byte[] body) {
    try {
      KitHttp.JSON.readTree(body);
      return true;
    } catch (RuntimeException refused) {
      return false;
    }
  }

  @Test
  void theOwnTreeOfEveryFixtureIsCountedBeforeTheParseInEveryEncoding() throws Exception {
    int counted = 0;
    int refused = 0;
    for (JsonTreeFixtures.Fixture f : FIXTURES) {
      if (f.text().isEmpty()) continue; // an empty body is a missing node, counted as nothing
      OptionalLong figure = JsonTreeEstimateTest.expected(f);
      for (Map.Entry<String, byte[]> e : encodings(f.text())) {
        String as = f.name() + " " + e.getKey();
        byte[] body = e.getValue();
        KitHttpTest.Ledger memory = new KitHttpTest.Ledger();
        try (KitAnswer a = answer(body, memory.reserve(body.length), null)) {
          if (figure.isEmpty()) {
            assertThatThrownBy(a::json)
                .as(as)
                .isInstanceOfSatisfying(
                    CallFailed.class, x -> assertThat(x.kind()).isEqualTo(CallFailed.Kind.NOT_JSON));
            assertThat(memory.held).as(as + ": nothing grown").isEqualTo(body.length);
            assertThat(mapperBuilds(body)).as(as + ": the mapper refuses it too").isFalse();
            refused++;
          } else {
            JsonNode tree = a.json();
            assertThat(tree).as(as).isEqualTo(KitHttp.JSON.readTree(body));
            long own = JsonTreeEstimate.parts(f.text()).orElseThrow().ownCopy();
            assertThat(memory.held - body.length).as(as + ": grown by the own tree").isEqualTo(own);
            a.json(); // read again: counted once
            assertThat(memory.held - body.length).as(as + ": counted once").isEqualTo(own);
            counted++;
          }
        }
        assertThat(memory.held).as(as + ": given back").isZero();
      }
    }
    assertThat(counted).isGreaterThan(300);
    assertThat(refused).isGreaterThan(80);
  }

  /**
   * Characters before or after the value: the count gives a figure exactly where the kit's mapper
   * builds a tree (blanks, one byte order mark first), none where it refuses (other controls,
   * spaces past ASCII, a mark last), and json() follows the mapper.
   */
  @Test
  void aCharacterBeforeOrAfterTheValueIsCountedAsTheMapperReadsIt() throws Exception {
    String records = "[" + "{\"i\":1},".repeat(1000) + "{\"i\":2}]";
    for (char c : "\u000B\u000C\u0000\u001F\u0085\u00A0\u2028\u3000\uFEFF \t\r\n".toCharArray()) {
      for (String text : List.of(c + records, records + c)) {
        String as = String.format("U+%04X %s", (int) c, text.startsWith(records) ? "after" : "before");
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        boolean builds = mapperBuilds(body);
        assertThat(JsonTreeEstimate.parts(body, KitAnswer.encodingOf(body)).isPresent())
            .as(as)
            .isEqualTo(builds);
        KitHttpTest.Ledger memory = new KitHttpTest.Ledger();
        try (KitAnswer a = answer(body, memory.reserve(body.length), null)) {
          if (builds) {
            assertThat(a.json()).as(as).isEqualTo(KitHttp.JSON.readTree(body));
          } else {
            assertThatThrownBy(a::json).as(as).isInstanceOf(CallFailed.class);
            assertThat(memory.held).as(as).isEqualTo(body.length);
          }
        }
      }
    }
  }

  /** The own tree is the table's figure less the engine's two copies of the lists and objects. */
  @Test
  void aListOfSmallRecordsIsCountedAsOneCopy() throws Exception {
    String records = "[" + "{\"i\":1,\"v\":\"ab\"},".repeat(20_000) + "{\"i\":2}]";
    byte[] body = records.getBytes(StandardCharsets.UTF_8);
    JsonTreeEstimate.Parts p = JsonTreeEstimate.parts(records).orElseThrow();
    KitHttpTest.Ledger memory = new KitHttpTest.Ledger();
    try (KitAnswer a = answer(body, memory.reserve(body.length), null)) {
      a.json();
      assertThat(memory.held - body.length)
          .isEqualTo(p.ownCopy())
          .isEqualTo(JsonTreeEstimate.estimate(records).getAsLong() - 2 * p.containers());
    }
  }

  /** A body with words after its value is refused without a tree: the parse is never begun. */
  @Test
  void trailingWordsAfterAHugeValueAreRefusedWithoutAParse() throws Exception {
    String records = "[" + "{\"i\":1},".repeat(200_000) + "{\"i\":2}] junk";
    byte[] body = records.getBytes(StandardCharsets.UTF_8);
    KitHttpTest.Ledger memory = new KitHttpTest.Ledger();
    try (KitAnswer a = answer(body, memory.reserve(body.length), null)) {
      assertThatThrownBy(a::json).isInstanceOf(CallFailed.class);
      assertThat(memory.held).isEqualTo(body.length);
    }
  }

  /**
   * No room for the tree: the server's refusal as it is, or, for an answer to a call that may have
   * been carried out, the kit's words alone: the server's advise trying again.
   */
  @Test
  void noRoomForTheTreeIsTheServersRefusalInWords() throws Exception {
    byte[] body = "[{\"a\":1},{\"a\":2}]".getBytes(StandardCharsets.UTF_8);
    MemoryLease full =
        new MemoryLease() {
          @Override
          public long bytes() {
            return body.length;
          }

          @Override
          public void grow(long more) {
            throw new Overloaded("more than this server can ever give one node");
          }

          @Override
          public com.modcron.node.Attachment attachment(String n, String t, byte[] b) {
            throw new UnsupportedOperationException();
          }

          @Override
          public void close() {}
        };
    try (KitAnswer a = answer(body, full, null)) {
      assertThatThrownBy(a::json)
          .isInstanceOf(Overloaded.class)
          .hasMessageContaining("can ever give one node");
    }
    try (KitAnswer a = answer(body, full, "the POST to /x")) {
      assertThatThrownBy(a::json)
          .isInstanceOfSatisfying(
              CallFailed.class, x -> assertThat(x.kind()).isEqualTo(CallFailed.Kind.TOO_LARGE))
          .hasCauseInstanceOf(Overloaded.class)
          .hasMessage(
              CallFailed.sentWords(
                  "the POST to /x", "the server had no working memory free to read it"));
    }
  }

  /** No room ever: the size said is the answer's and its tree's together, as one node holds both. */
  @Test
  void noRoomEverForTheTreeNamesTheSizeAskedFor() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(
        java.util.Arrays.stream(Overloaded.class.getMethods())
            .anyMatch(m -> m.getName().equals("never")),
        "this Node API does not tell never from not now");
    byte[] body = "[{\"a\":1},{\"a\":2}]".getBytes(StandardCharsets.UTF_8);
    long[] more = new long[1];
    MemoryLease full =
        new MemoryLease() {
          @Override
          public long bytes() {
            return 5L << 20;
          }

          @Override
          public void grow(long bytes) {
            more[0] = bytes;
            throw new SentButUnreadTest.Refused(true);
          }

          @Override
          public com.modcron.node.Attachment attachment(String n, String t, byte[] b) {
            throw new UnsupportedOperationException();
          }

          @Override
          public void close() {}
        };
    try (KitAnswer a = answer(body, full, "the POST to /x")) {
      assertThatThrownBy(a::json)
          .isInstanceOfSatisfying(
              CallFailed.class,
              e ->
                  assertThat(e.getMessage())
                      .contains("asked for " + KitHttp.size((5L << 20) + more[0]) + " of "));
    }
  }
}
