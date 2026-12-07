// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import com.modcron.testing.TestProxy;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

/**
 * A stand-in for a service, on 127.0.0.1 at a free port, for a plugin's tests: answers scripted per
 * method and path, every request recorded, answers held back on a clock the test moves, and a
 * pairing with the Node API's {@link TestProxy} so a test can prove its calls go through the
 * server's proxy.
 *
 * <pre>{@code
 * try (FakeService fake = FakeService.start()) {
 *   fake.on("GET", "/updates", seen -> Answer.json("{\"items\":[]}"));
 *   fake.override("GET", "/updates", seen -> Answer.status(503, "down"));   // until clearOverrides()
 *   ... fake.base() ...
 *   assertThat(fake.seen()).hasSize(1);
 * }
 * }</pre>
 *
 * <p>A request no script answers gets 404 with a body naming the method and path, so a test sees at
 * once what it did not script.
 */
public final class FakeService implements AutoCloseable {

  /**
   * One request the fake got: its body as kept (all of it, unless {@link #keepBodies} says less)
   * and the body's whole size.
   */
  public record Seen(
      String method,
      String path,
      Map<String, String> query,
      Map<String, List<String>> headers,
      byte[] body,
      long size) {
    /** A request whose body was kept whole. */
    public Seen(
        String method,
        String path,
        Map<String, String> query,
        Map<String, List<String>> headers,
        byte[] body) {
      this(method, path, query, headers, body, body.length);
    }

    /** A query parameter, decoded, or null. */
    public String q(String name) {
      return query.get(name);
    }

    /** The first value of a header, any case, or null. */
    public String header(String name) {
      for (var e : headers.entrySet()) {
        if (e.getKey().equalsIgnoreCase(name) && !e.getValue().isEmpty()) {
          return e.getValue().getFirst();
        }
      }
      return null;
    }

    /** The body as UTF-8 text. */
    public String text() {
      return new String(body, StandardCharsets.UTF_8);
    }
  }

  /**
   * One answer: a status, headers and a body; or a connection dropped without an answer, or none at
   * all until the fake closes. {@link #after} holds it back on the fake's clock.
   */
  public record Answer(
      int status,
      Map<String, String> headers,
      byte[] body,
      long generatedBytes,
      String generatedPrefix,
      String generatedSuffix,
      Kind kind,
      Duration delay,
      boolean sized) {

    enum Kind {
      NORMAL,
      DROPPED,
      SILENT
    }

    /** 200 with this JSON. */
    public static Answer json(String json) {
      return status(200, json).header("Content-Type", "application/json");
    }

    /** This status and body text. */
    public static Answer status(int status, String body) {
      return new Answer(
          status,
          Map.of(),
          body.getBytes(StandardCharsets.UTF_8),
          -1,
          "",
          "",
          Kind.NORMAL,
          Duration.ZERO,
          false);
    }

    /**
     * 200 with a JSON body of exactly {@code bytes} bytes, made as it is sent (never held whole by
     * the fake): {@code prefix}, then 'x' up to the size, then {@code suffix}. For answers at the
     * answer cap, such as {@code ("{\"text\":\"", 10 << 20, "\"}")}. Sent without a length
     * (chunked) unless {@link #withLength}.
     */
    public static Answer generated(String prefix, long bytes, String suffix) {
      return new Answer(
          200,
          Map.of("Content-Type", "application/json"),
          new byte[0],
          bytes,
          prefix,
          suffix,
          Kind.NORMAL,
          Duration.ZERO,
          false);
    }

    /** The connection is closed without an answer, as a crashing server or a cut line does. */
    public static Answer dropped() {
      return new Answer(0, Map.of(), new byte[0], -1, "", "", Kind.DROPPED, Duration.ZERO, false);
    }

    /** No answer at all, until the fake is closed: the caller's time limit passes. */
    public static Answer silent() {
      return new Answer(0, Map.of(), new byte[0], -1, "", "", Kind.SILENT, Duration.ZERO, false);
    }

    /** The same with one more header. */
    public Answer header(String name, String value) {
      Map<String, String> h = new LinkedHashMap<>(headers);
      h.put(name, value);
      return new Answer(
          status, h, body, generatedBytes, generatedPrefix, generatedSuffix, kind, delay, sized);
    }

    /** The same, held back until the fake's clock has moved this far past its arrival. */
    public Answer after(Duration d) {
      return new Answer(
          status, headers, body, generatedBytes, generatedPrefix, generatedSuffix, kind, d, sized);
    }

    /** A {@link #generated} answer sent with its length (Content-Length), as a file download is. */
    public Answer withLength() {
      return new Answer(
          status,
          headers,
          body,
          generatedBytes,
          generatedPrefix,
          generatedSuffix,
          kind,
          delay,
          true);
    }
  }

  private final HttpServer server;
  private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
  private final Map<String, Function<Seen, Answer>> scripts = new ConcurrentHashMap<>();
  private final Map<String, Function<Seen, Answer>> overrides = new ConcurrentHashMap<>();
  private final List<Seen> seen = new CopyOnWriteArrayList<>();
  private final FakeClock clock = new FakeClock();
  private volatile TestProxy proxy;
  private volatile boolean closed;
  private volatile long keep = Long.MAX_VALUE;

  private FakeService() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 100);
    server.setExecutor(threads);
    server.createContext("/", this::serve);
    server.start();
  }

  /** A fake on a free port. */
  public static FakeService start() throws IOException {
    return new FakeService();
  }

  /** Its address, such as {@code http://127.0.0.1:41234}. */
  public String base() {
    return "http://127.0.0.1:" + port();
  }

  public int port() {
    return server.getAddress().getPort();
  }

  /**
   * A {@link TestProxy} in front of the fake, started on first use and closed with it, and the name
   * {@code host} that reaches the fake only through it: {@code http://<host>:<port>}. Give {@code
   * proxy().url()} to {@code NodeHarness.Builder.proxy(...)} and this address to the node.
   */
  public synchronized TestProxy proxy() throws IOException {
    if (proxy == null) {
      proxy = TestProxy.start();
    }
    return proxy;
  }

  /** The fake's address under a name only the proxy resolves, such as {@code api.example.test}. */
  public String baseThroughProxy(String host) {
    return "http://" + host + ":" + port();
  }

  /** Answers this method and path (exact; the query is not part of it) with this script. */
  public FakeService on(String method, String path, Function<Seen, Answer> script) {
    scripts.put(key(method, path), script);
    return this;
  }

  /** Answers this method and path with this script instead, until {@link #clearOverrides}. */
  public FakeService override(String method, String path, Function<Seen, Answer> script) {
    overrides.put(key(method, path), script);
    return this;
  }

  /** Every request is answered by its script again. */
  public FakeService clearOverrides() {
    overrides.clear();
    return this;
  }

  /**
   * Keeps at most this many bytes of each request's body; the rest is read and counted ({@link
   * Seen#size}) but not kept: for a limit test of an upload, where the fake runs in the same small
   * heap.
   */
  public FakeService keepBodies(long bytes) {
    this.keep = Math.max(0, bytes);
    return this;
  }

  /** What the fake got, in order. */
  public List<Seen> seen() {
    return List.copyOf(seen);
  }

  /** What the fake got for this method and path. */
  public List<Seen> seen(String method, String path) {
    return seen.stream().filter(s -> s.method().equals(method) && s.path().equals(path)).toList();
  }

  /** The clock held-back answers ({@link Answer#after}) wait on. */
  public FakeClock clock() {
    return clock;
  }

  private static String key(String method, String path) {
    return method.toUpperCase(java.util.Locale.ROOT) + " " + path;
  }

  private void serve(HttpExchange x) throws IOException {
    long arrived = clock.nanos();
    java.io.ByteArrayOutputStream kept = new java.io.ByteArrayOutputStream();
    long size = 0;
    try (java.io.InputStream in = x.getRequestBody()) {
      byte[] buffer = new byte[64 * 1024];
      for (int n; (n = in.read(buffer)) > 0; ) {
        long room = keep - kept.size();
        if (room > 0) {
          kept.write(buffer, 0, (int) Math.min(room, n));
        }
        size += n;
      }
    }
    Seen s =
        new Seen(
            x.getRequestMethod(),
            x.getRequestURI().getRawPath(),
            query(x.getRequestURI().getRawQuery()),
            Collections.unmodifiableMap(new LinkedHashMap<>(x.getRequestHeaders())),
            kept.toByteArray(),
            size);
    seen.add(s);
    String k = key(s.method(), s.path());
    Function<Seen, Answer> script = overrides.getOrDefault(k, scripts.get(k));
    Answer a;
    try {
      a = script != null ? script.apply(s) : Answer.status(404, "The fake has no script for " + k);
    } catch (RuntimeException e) {
      a = Answer.status(500, "The fake's script failed: " + e);
    }
    if (!a.delay().isZero() && !clock.awaitPast(arrived + a.delay().toNanos(), () -> closed)) {
      x.close();
      return;
    }
    switch (a.kind()) {
      case SILENT -> {
        clock.awaitPast(Long.MAX_VALUE, () -> closed);
        x.close();
        return;
      }
      case DROPPED -> {
        x.close();
        return;
      }
      case NORMAL -> {}
    }
    a.headers().forEach((name, value) -> x.getResponseHeaders().add(name, value));
    try {
      if (a.generatedBytes() >= 0) {
        x.sendResponseHeaders(a.status(), a.sized() ? a.generatedBytes() : 0);
        try (OutputStream out = x.getResponseBody()) {
          writeGenerated(out, a);
        }
      } else {
        x.sendResponseHeaders(a.status(), a.body().length == 0 ? -1 : a.body().length);
        try (OutputStream out = x.getResponseBody()) {
          out.write(a.body());
        }
      }
    } catch (IOException e) {
      // the caller stopped reading (an answer over its cap, a stop)
    }
  }

  private static void writeGenerated(OutputStream out, Answer a) throws IOException {
    byte[] prefix = a.generatedPrefix().getBytes(StandardCharsets.UTF_8);
    byte[] suffix = a.generatedSuffix().getBytes(StandardCharsets.UTF_8);
    out.write(prefix);
    byte[] block = new byte[64 * 1024];
    Arrays.fill(block, (byte) 'x');
    long left = a.generatedBytes() - prefix.length - suffix.length;
    while (left > 0) {
      int n = (int) Math.min(block.length, left);
      out.write(block, 0, n);
      left -= n;
    }
    out.write(suffix);
  }

  private static Map<String, String> query(String raw) {
    Map<String, String> q = new LinkedHashMap<>();
    if (raw == null || raw.isEmpty()) {
      return q;
    }
    for (String part : raw.split("&")) {
      int eq = part.indexOf('=');
      String name = eq < 0 ? part : part.substring(0, eq);
      String value = eq < 0 ? "" : part.substring(eq + 1);
      q.put(
          URLDecoder.decode(name, StandardCharsets.UTF_8),
          URLDecoder.decode(value, StandardCharsets.UTF_8));
    }
    return q;
  }

  /** Stops the fake (and its proxy); answers held back are let go without an answer. */
  @Override
  public void close() {
    closed = true;
    clock.wake();
    server.stop(0);
    threads.shutdownNow();
    TestProxy p = proxy;
    if (p != null) {
      try {
        p.close();
      } catch (Exception e) {
        // closing a test's proxy
      }
    }
  }

  /** The clock a held-back answer waits on: it moves only when the test moves it. */
  public static final class FakeClock {
    private long nanos;

    synchronized long nanos() {
      return nanos;
    }

    /** Moves it on: answers whose time has come go out. */
    public synchronized void advance(Duration d) {
      nanos += d.toNanos();
      notifyAll();
    }

    synchronized void wake() {
      notifyAll();
    }

    /** Waits until the clock is past {@code at}; false if {@code gone} turned true first. */
    synchronized boolean awaitPast(long at, java.util.function.BooleanSupplier gone) {
      while (nanos < at) {
        if (gone.getAsBoolean()) {
          return false;
        }
        try {
          wait(100);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return false;
        }
      }
      return true;
    }
  }

  /** The requests seen so far, as "METHOD /path" lines: for a failing test's message. */
  public List<String> trail() {
    List<String> lines = new ArrayList<>();
    for (Seen s : seen) {
      lines.add(s.method() + " " + s.path() + (s.query().isEmpty() ? "" : " " + s.query()));
    }
    return lines;
  }
}
