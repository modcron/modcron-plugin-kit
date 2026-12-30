// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.modcron.kit.StandIn.Reply;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.MemoryLease;
import com.modcron.node.NodeMemory;
import com.modcron.node.Overloaded;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A call that has been sent and whose answer cannot then be read may have been carried out: the
 * words say so and say to check before sending it again, for every request that is not safe to
 * repeat; a request that is safe to repeat keeps its plain words.
 */
class SentButUnreadTest {
  static final String CHECK = "; check before sending it again";
  StandIn service;

  @BeforeEach
  void up() throws Exception {
    service = new StandIn();
  }

  @AfterEach
  void down() {
    service.close();
  }

  KitHttp.Builder client() {
    return KitHttp.builder(HttpClient.newBuilder(), service.base())
        .service("Example")
        .waits(new CopyOnWriteArrayList<Duration>()::add);
  }

  @Test
  void theWordsAreOneSentenceForAnyProtocol() {
    assertThat(CallFailed.sentWords("The write to Example", "it is too large"))
        .isEqualTo(
            "The write to Example was sent and may have been carried out; its answer could not"
                + " be read (it is too large); check before sending it again");
    CallFailed f =
        CallFailed.sentButUnread(CallFailed.Kind.NO_ANSWER, "A call", "it broke", 200, null);
    assertThat(f.mayHaveBeenCarriedOut()).isTrue();
    assertThat(f.getMessage()).endsWith("(it broke)" + CHECK);
  }

  @Test
  void aPostWhoseAnswerIsTooLargeSaysItWasSentAndMayHaveBeenCarriedOut() {
    service.then(Reply.of(200, "x".repeat(2000)), Reply.chunked(5000));
    try (KitHttp http = client().answerCap(1000).build()) {
      for (int i = 0; i < 2; i++) { // with a length, and without
        assertThatThrownBy(() -> http.send(KitRequest.post("/write")))
            .isInstanceOfSatisfying(
                CallFailed.class,
                e -> {
                  assertThat(e.kind()).isEqualTo(CallFailed.Kind.TOO_LARGE);
                  assertThat(e.mayHaveBeenCarriedOut()).isTrue();
                  assertThat(e.getMessage())
                      .isEqualTo(
                          "The request to Example was sent and may have been carried out; its"
                              + " answer could not be read (it is larger than 1000 bytes, the most"
                              + " this node reads); check before sending it again");
                });
      }
    }
    assertThat(service.asked()).as("never sent again").hasSize(2);
  }

  @Test
  void aGetWhoseAnswerIsTooLargeKeepsItsPlainWords() {
    service.then(Reply.of(200, "x".repeat(2000)));
    try (KitHttp http = client().answerCap(1000).build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/big")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> {
                assertThat(e.mayHaveBeenCarriedOut()).isFalse();
                assertThat(e.getMessage()).doesNotContain("may have been carried out");
              });
    }
  }

  @Test
  void aPostWhoseConnectionBreaksWhileTheAnswerIsReadSaysSoAndIsNotSentAgain() throws Exception {
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    try (java.net.ServerSocket raw =
        new java.net.ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress())) {
      Thread t =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      while (true) {
                        try (var c = raw.accept()) {
                          var in = c.getInputStream();
                          byte[] buf = new byte[8192];
                          in.read(buf); // the request (small)
                          calls.incrementAndGet();
                          // says 10 bytes, sends 3, and hangs up
                          c.getOutputStream()
                              .write(
                                  "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nabc"
                                      .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                          c.getOutputStream().flush();
                        }
                      }
                    } catch (java.io.IOException e) {
                      // closed
                    }
                  });
      try (KitHttp http =
          KitHttp.builder(HttpClient.newBuilder(), "http://127.0.0.1:" + raw.getLocalPort())
              .service("Example")
              .waits(new CopyOnWriteArrayList<Duration>()::add)
              .build()) {
        assertThatThrownBy(() -> http.send(KitRequest.post("/write")))
            .isInstanceOfSatisfying(
                CallFailed.class,
                e -> {
                  assertThat(e.kind()).isEqualTo(CallFailed.Kind.NO_ANSWER);
                  assertThat(e.mayHaveBeenCarriedOut()).isTrue();
                  assertThat(e.getMessage())
                      .startsWith(
                          "The request to Example was sent and may have been carried out; its"
                              + " answer could not be read (the connection broke: ")
                      .endsWith(CHECK);
                });
        assertThat(calls.get()).as("sent once").isEqualTo(1);
      } finally {
        t.interrupt();
      }
    }
  }

  @Test
  void aPostWhoseAnswerIsNotJsonSaysItWasSent() throws Exception {
    service.then(Reply.of(200, "<html>", "Content-Type", "text/html"));
    try (KitHttp http = client().build();
        KitAnswer a = http.send(KitRequest.post("/write"))) {
      assertThatThrownBy(a::json)
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> {
                assertThat(e.kind()).isEqualTo(CallFailed.Kind.NOT_JSON);
                assertThat(e.mayHaveBeenCarriedOut()).isTrue();
              })
          .hasMessage(
              "The request to Example was sent and may have been carried out; its answer"
                  + " could not be read (it is not JSON (text/html))"
                  + CHECK);
    }
  }

  /** The server's refusal, with the advice that must not reach the words of a sent call. */
  static final class Refused extends Overloaded {
    private static final long serialVersionUID = 1L;
    private final boolean never;

    Refused(boolean never) {
      super("'Post' asked for 12 MB of working memory. Try again when they finish");
      this.never = never;
    }

    // no @Override: the Node API the kit is compiled against does not have it
    public boolean never() {
      return never;
    }
  }

  static NodeMemory refusing(boolean never) {
    return new NodeMemory() {
      @Override
      public MemoryLease reserve(long bytes) {
        throw new Refused(never);
      }

      @Override
      public MemoryLease reserve(long bytes, Duration wait) {
        return reserve(bytes);
      }
    };
  }

  /**
   * The words once passed on the server's "Try again when they finish", which would have carried
   * the call out twice.
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aPostWithNoWorkingMemoryToReadTheAnswerSaysCheckAndNeverTryAgain(boolean never) {
    if (never) {
      assumeTrue(
          Arrays.stream(Overloaded.class.getMethods()).anyMatch(m -> m.getName().equals("never")),
          "this Node API does not tell never from not now");
    }
    service.otherwise(Reply.of(200, "{}"));
    try (KitHttp http = client().memory(refusing(never)).build()) {
      assertThatThrownBy(() -> http.send(KitRequest.post("/write")))
          .isInstanceOfSatisfying(
              CallFailed.class, e -> assertThat(e.mayHaveBeenCarriedOut()).isTrue())
          .hasCauseInstanceOf(Overloaded.class) // how a plugin tells it from an answer too large
          .hasMessage(
              "The request to Example was sent and may have been carried out; its answer could not"
                  + " be read ("
                  + (never
                      ? "reading it asked for "
                          + KitHttp.size(MemoryEstimate.bytes("{}".length()))
                          + " of working memory, more than this server can ever give one node"
                      : "the server had no working memory free to read it")
                  + ")"
                  + CHECK);
      // a GET is still plainly "busy", in the server's words: trying it again does no harm
      assertThatThrownBy(() -> http.send(KitRequest.get("/x")))
          .isInstanceOf(Overloaded.class)
          .hasMessageContaining("Try again");
    }
    assertThat(service.asked()).as("each sent once").hasSize(2);
  }

  /** An answer that gives no length: the size said is what the refused ask came to. */
  @Test
  void anAnswerWithNoLengthThatCanNeverBeReadNamesTheSizeAskedFor() {
    assumeTrue(
        Arrays.stream(Overloaded.class.getMethods()).anyMatch(m -> m.getName().equals("never")),
        "this Node API does not tell never from not now");
    long room = 1L << 20;
    var refused = new java.util.concurrent.atomic.AtomicLong();
    NodeMemory small =
        new NodeMemory() {
          @Override
          public MemoryLease reserve(long bytes) {
            if (bytes > room) {
              refused.set(bytes);
              throw new Refused(true);
            }
            return lease(bytes);
          }

          @Override
          public MemoryLease reserve(long bytes, Duration wait) {
            return reserve(bytes);
          }

          private MemoryLease lease(long first) {
            return new MemoryLease() {
              long held = first;

              @Override
              public long bytes() {
                return held;
              }

              @Override
              public void grow(long more) {
                if (held + more > room) {
                  throw new Refused(true);
                }
                held += more;
              }

              @Override
              public com.modcron.node.Attachment attachment(String n, String t, byte[] b) {
                throw new UnsupportedOperationException();
              }

              @Override
              public void close() {}
            };
          }
        };
    service.then(Reply.chunked(3 << 20));
    try (KitHttp http = client().memory(small).build()) {
      assertThatThrownBy(() -> http.send(KitRequest.post("/write")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e ->
                  assertThat(e.getMessage())
                      .contains("(reading it asked for " + KitHttp.size(refused.get()) + " of "));
    }
  }
}
