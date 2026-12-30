// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The time limit bounds the answer's start; the body is bound only by an idle limit, so a long
 * download that keeps moving is not cut by it, and a body that stops coming is ended in words.
 */
class BodyTimeTest {
  HttpServer server;
  volatile int chunks = 10;
  volatile int pauseMs = 330;
  volatile boolean stallAfterFirst;

  @BeforeEach
  void up() throws Exception {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext(
        "/",
        x -> {
          x.sendResponseHeaders(200, 0); // chunked, as a download of unknown length
          try (var out = x.getResponseBody()) {
            for (int i = 0; i < chunks; i++) {
              out.write(new byte[1024]);
              out.flush();
              Thread.sleep(stallAfterFirst ? 60_000 : pauseMs);
            }
          } catch (Exception e) {
            // the client went
          }
        });
    server.start();
  }

  @AfterEach
  void down() {
    server.stop(0);
  }

  KitHttp client(Duration limit) {
    return KitHttp.builder(
            HttpClient.newBuilder(), "http://127.0.0.1:" + server.getAddress().getPort())
        .service("Example")
        .timeout(limit)
        .waits(d -> {})
        .build();
  }

  @Test
  void aSteadyDownloadLongerThanTheTimeLimitIsReadWhole() throws Exception {
    // 10 KiB over about 3.3 s, with a limit of 1 s: each pause is shorter than the limit
    try (KitHttp http = client(Duration.ofSeconds(1));
        KitAnswer a = http.send(KitRequest.get("/steady").asAttachment())) {
      assertThat(a.size()).isEqualTo(10 * 1024);
    }
  }

  @Test
  void aBodyThatStopsComingIsEndedInWordsAfterTheIdleLimitAndNotSentAgainWhenUnsafe() {
    stallAfterFirst = true;
    try (KitHttp http = client(Duration.ofSeconds(1))) {
      long t0 = System.nanoTime();
      assertThatThrownBy(() -> http.send(KitRequest.post("/stall")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> {
                assertThat(e.kind()).isEqualTo(CallFailed.Kind.NO_ANSWER);
                assertThat(e.getMessage()).contains("no more of it came for 1 second");
              });
      assertThat((System.nanoTime() - t0) / 1_000_000).isBetween(900L, 5_000L);
    }
  }

  /** Our own wait for working memory is not the remote going silent. */
  @Test
  void ourOwnWaitForWorkingMemoryIsNotTheRemoteGoingSilent() throws Exception {
    server.removeContext("/");
    server.createContext(
        "/",
        x -> {
          byte[] body = new byte[2048];
          x.sendResponseHeaders(200, body.length); // every byte arrives at once
          try (var out = x.getResponseBody()) {
            out.write(body);
          }
        });
    com.modcron.node.NodeMemory slow =
        new com.modcron.node.NodeMemory() {
          @Override
          public com.modcron.node.MemoryLease reserve(long bytes) {
            return reserve(bytes, Duration.ZERO);
          }

          @Override
          public com.modcron.node.MemoryLease reserve(long bytes, Duration wait) {
            try {
              Thread.sleep(1_500); // the server is busy: the reservation waits longer than the limit
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            return new com.modcron.node.MemoryLease() {
              @Override
              public long bytes() {
                return bytes;
              }

              @Override
              public void grow(long more) {}

              // Node API 0.7's grow(more, wait); not marked @Override so this also compiles on 0.6
              public void grow(long more, Duration w) {}

              @Override
              public com.modcron.node.Attachment attachment(String name, String type, byte[] b) {
                throw new UnsupportedOperationException();
              }

              @Override
              public void close() {}
            };
          }
        };
    try (KitHttp http =
            KitHttp.builder(
                    HttpClient.newBuilder(), "http://127.0.0.1:" + server.getAddress().getPort())
                .service("Example")
                .timeout(Duration.ofSeconds(1))
                .memory(slow)
                .waits(d -> {})
                .build();
        KitAnswer a = http.send(KitRequest.get("/answered-at-once"))) {
      assertThat(a.size()).isEqualTo(2048);
    }
  }
}
