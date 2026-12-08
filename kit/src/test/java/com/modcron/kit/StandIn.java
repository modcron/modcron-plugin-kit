// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

/**
 * A small stand-in HTTP server for the kit's own tests: it answers in the order it is told, and
 * records what it was asked. The test kit's {@code FakeService} is the full one for plugins.
 */
final class StandIn implements AutoCloseable {
  /** One answer: a status, headers and a body; or a hang-up or a hang. */
  record Reply(
      int status,
      Map<String, String> headers,
      byte[] body,
      boolean hangUp,
      boolean hang,
      long chunkedBytes) {
    /** chunkedBytes for a given body sent without a length. */
    static final long UNSIZED = -2;

    static Reply of(int status, String body, String... headers) {
      Map<String, String> h = new java.util.LinkedHashMap<>();
      for (int i = 0; i + 1 < headers.length; i += 2) {
        h.put(headers[i], headers[i + 1]);
      }
      return new Reply(status, h, body.getBytes(StandardCharsets.UTF_8), false, false, -1);
    }

    static Reply dropped() {
      return new Reply(0, Map.of(), new byte[0], true, false, -1);
    }

    static Reply silent() {
      return new Reply(0, Map.of(), new byte[0], false, true, -1);
    }

    /** This answer sent without a length (chunked). */
    static Reply chunkedOf(int status, String body, String... headers) {
      Reply r = of(status, body, headers);
      return new Reply(status, r.headers(), r.body(), false, false, UNSIZED);
    }

    /** 200 with this many bytes, sent without a length (chunked). */
    static Reply chunked(long bytes) {
      return new Reply(200, Map.of(), new byte[0], false, false, bytes);
    }
  }

  /** What the stand-in was asked. */
  record Asked(
      String method, String path, String query, Map<String, List<String>> headers, String body) {
    String header(String name) {
      for (var e : headers.entrySet()) {
        if (e.getKey().equalsIgnoreCase(name)) {
          return e.getValue().getFirst();
        }
      }
      return null;
    }
  }

  private final HttpServer server;
  private final Deque<Reply> replies = new ArrayDeque<>();
  private final List<Asked> asked = new ArrayList<>();
  private final CountDownLatch released = new CountDownLatch(1);
  private Reply otherwise = Reply.of(200, "{}");
  private java.util.function.Function<Asked, Reply> handler;

  StandIn() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 50);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/", this::serve);
    server.start();
  }

  /** The base address, such as {@code http://127.0.0.1:41234}. */
  String base() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  int port() {
    return server.getAddress().getPort();
  }

  /** These answers next, in order. */
  synchronized StandIn then(Reply... next) {
    replies.addAll(List.of(next));
    return this;
  }

  /** The answer once the scripted ones are used up. */
  synchronized StandIn otherwise(Reply r) {
    otherwise = r;
    return this;
  }

  /** Answers every request with this, once the scripted ones are used up. */
  synchronized StandIn handler(java.util.function.Function<Asked, Reply> h) {
    handler = h;
    return this;
  }

  synchronized List<Asked> asked() {
    return List.copyOf(asked);
  }

  private void serve(HttpExchange x) throws IOException {
    Reply r;
    synchronized (this) {
      Asked a =
          new Asked(
              x.getRequestMethod(),
              x.getRequestURI().getRawPath(),
              x.getRequestURI().getRawQuery(),
              Map.copyOf(x.getRequestHeaders()),
              new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
      asked.add(a);
      r = !replies.isEmpty() ? replies.poll() : handler != null ? handler.apply(a) : otherwise;
    }
    if (r.hang()) {
      try {
        released.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      x.close();
      return;
    }
    if (r.hangUp()) {
      x.close(); // no answer at all: the connection ends
      return;
    }
    r.headers().forEach((k, v) -> x.getResponseHeaders().add(k, v));
    if (r.chunkedBytes() >= 0) {
      x.sendResponseHeaders(r.status(), 0);
      try (OutputStream out = x.getResponseBody()) {
        byte[] block = new byte[64 * 1024];
        java.util.Arrays.fill(block, (byte) 'x');
        long left = r.chunkedBytes();
        while (left > 0) {
          int n = (int) Math.min(block.length, left);
          out.write(block, 0, n);
          left -= n;
        }
      } catch (IOException e) {
        // the client stopped reading
      }
      return;
    }
    long length = r.body().length == 0 ? -1 : r.body().length;
    x.sendResponseHeaders(r.status(), r.chunkedBytes() == Reply.UNSIZED ? 0 : length);
    try (OutputStream out = x.getResponseBody()) {
      out.write(r.body());
    } catch (IOException e) {
      // the client stopped reading
    }
  }

  @Override
  public void close() {
    released.countDown();
    server.stop(0);
  }
}
