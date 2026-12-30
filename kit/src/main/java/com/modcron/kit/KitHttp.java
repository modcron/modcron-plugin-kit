// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import com.modcron.node.Logger;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.MemoryLease;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeMemory;
import com.modcron.node.TlsTrust;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import tools.jackson.databind.json.JsonMapper;

/**
 * An HTTP client for one service with the house rules every Modcron plugin keeps. It is built from
 * {@code host.httpClient()}, so it goes through the server's outbound proxy, signs in to it, and
 * trusts what the server trusts; the kit never replaces the proxy, its sign-in or the trust.
 *
 * <ul>
 *   <li><b>No resend once sent.</b> Only GET, HEAD and OPTIONS, and a request marked {@link
 *       KitRequest#readOnly()} or {@link KitRequest#idempotent()}, are sent again once they may
 *       have reached the service; any other (POST, PATCH, PUT, DELETE) is not: after a timeout, a
 *       lost connection or a 5xx its error says it may or may not have been carried out. Any
 *       request is sent again when it provably never arrived (the connection was never made) or
 *       the service said it did nothing (429). A request that may be sent again is also sent
 *       again after 502, 503 or 504 and after a timeout or a lost connection.
 *   <li><b>Java's own repeat of a read.</b> When a service drops the connection with no answer,
 *       Java's HTTP client itself sends a GET or a HEAD again, up to 5 attempts within moments,
 *       so a GET or HEAD lost on the connection is the kit's last try for that call (a service
 *       that always drops is asked at most 5 times, not {@link #MAX_TRIES} times 5; a time-out
 *       is not that case and is tried again as usual). That is a setting of the JVM, shared with
 *       redirects, and cannot be switched off for one client. Java never sends any other method
 *       again, so the rule above holds for every write.
 *   <li><b>Throttling.</b> A 429 is tried again after the time Retry-After says, else 1, 2, 4 …
 *       seconds; each wait is at most {@link #MAX_WAIT}, with at most {@link #MAX_TRIES} tries in
 *       all. A service that asks for a longer wait is not tried again at once: the error says how
 *       long it asked for ({@link CallFailed#retryAfter()}), so a poller waits that long.
 *   <li><b>Answer caps.</b> An answer is read as far as the server's working memory has room for
 *       it, or up to an answer cap the plugin sets ({@link Builder#answerCap}; none by default);
 *       one asked for as an attachment ({@link KitRequest#asAttachment()}) up to the attachment
 *       cap (50 MB by default). A larger answer, or one the server has no room for, is an error in
 *       words, never an out-of-memory. Its bytes are held under the node's working memory ({@code
 *       host.memory()}), and so is the tree {@link KitAnswer#json()} parses it to.
 *   <li><b>Paths</b> stay under the service's base address (see {@link BaseAddress}); an address
 *       with user info is refused.
 *   <li><b>Secrets</b> (given to the builder or the request) are blanked in every error, log line
 *       and error answer the kit writes.
 *   <li><b>Waits</b> go through the caller's {@link Sleeper}, so a stop ends them at once.
 *   <li><b>Before every try</b> (the first and each one sent again) a client built with {@link
 *       Builder#beforeTry} runs its hook: a service's own rate limit takes its turn each time.
 *   <li><b>Simulated</b> ({@code host.simulating()}, the UI's preview), a call makes one try only
 *       and never waits, and its error says in words what a real run would have done ("… asked us
 *       to wait 30 seconds; a real run would wait and try again").
 * </ul>
 *
 * <p><b>Shared clients.</b> Clients made with {@link #of} share one JDK client per trust (checking
 * the server's certificate, or not) with every other such client of the plugin: one selector thread
 * and one connection pool, so nodes calling the same service reuse its connections. A client holds
 * its share from {@link Builder#build} until {@link #close}; the last to let go shuts the JDK
 * client down, so no thread of it keeps the plugin's classes alive after the plugin is replaced.
 * Close it when the node stops. A client made with {@link #builder} from a builder of your own has
 * a JDK client of its own, shut down at {@link #close}.
 */
public final class KitHttp implements AutoCloseable {
  /**
   * No answer cap: an answer is read as far as the server's working memory has room for it.
   * The default.
   */
  public static final long NO_ANSWER_CAP = Long.MAX_VALUE;

  /** The most bytes one answer can be held in: the largest array the JVM makes. */
  static final long MOST_BYTES = Integer.MAX_VALUE - 8;

  /**
   * What the answer cap was by default before there was none: 10 MB.
   *
   * @deprecated an answer has no cap by default ({@link #NO_ANSWER_CAP}); the server's working
   *     memory bounds it. Set a cap of the plugin's own with {@link Builder#answerCap} where the
   *     service documents one.
   */
  @Deprecated
  public static final long DEFAULT_ANSWER_CAP = 10L * 1024 * 1024;

  /** The attachment cap by default: 50 MB. */
  public static final long DEFAULT_ATTACHMENT_CAP = 50L * 1024 * 1024;

  /** Tries in all, the first included. */
  public static final int MAX_TRIES = 5;

  /** The longest single wait between two tries. */
  public static final Duration MAX_WAIT = Duration.ofSeconds(60);

  /** The time limit for an answer by default. */
  public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

  /** How much of a service's error answer is kept, in characters. */
  public static final int ERROR_ANSWER_CHARS = 2000;

  /** How much of a service's error answer the error's words quote, in characters. */
  static final int QUOTED_CHARS = 300;

  /** How much of an error answer is read at all. */
  static final int ERROR_ANSWER_BYTES = 64 * 1024;

  /** What the working memory grows by while an answer of unknown length is read. */
  static final int CHUNK = 64 * 1024;

  /** What the error says of a request that was not sent again. */
  public static final String NOT_REPEATED =
      "; the request may or may not have been carried out (not repeated, as it is not safe to"
          + " repeat)";

  static final JsonMapper JSON = JsonMapper.builder().build();

  /** Where every JDK client of the kit runs its work: virtual threads, never shut down. */
  static final ExecutorService EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

  /**
   * The shared JDK clients, one per trust. Keyed by trust alone: a server has one engine, so one
   * outbound proxy. A JVM running two engines with different proxies at once (two test harnesses
   * open together) would share the first one's client while both hold it.
   */
  static final Map<TlsTrust, Shared> SHARED = new java.util.EnumMap<>(TlsTrust.class);

  /** One shared JDK client and how many {@link KitHttp}s hold it. */
  static final class Shared {
    final TlsTrust trust;
    final HttpClient client;
    int holders; // guarded by SHARED

    Shared(TlsTrust trust, HttpClient client) {
      this.trust = trust;
      this.client = client;
    }
  }

  /**
   * Takes a hold on the shared client for this trust, made from {@code host}'s builder if there is
   * none. The host is asked every time, so a node whose type does not say it skips TLS checks is
   * refused the unverified one in core's words, even while another node holds it.
   */
  static Shared acquire(TlsTrust trust, HttpClient.Builder fromHost) {
    synchronized (SHARED) {
      Shared s = SHARED.get(trust);
      if (s == null) {
        s = new Shared(trust, build(fromHost));
        SHARED.put(trust, s);
      }
      s.holders++;
      return s;
    }
  }

  /** Gives a hold back; the last one shuts the client down. */
  static void release(Shared s) {
    synchronized (SHARED) {
      if (--s.holders > 0) {
        return;
      }
      SHARED.remove(s.trust, s);
    }
    s.client.shutdownNow();
  }

  /**
   * Builds a JDK client that follows no redirect (one could leave the base address) and runs on
   * virtual threads, with no plugin class loader in the context of the selector thread it starts
   * (that thread inherits its creator's and would keep a replaced plugin's loader alive).
   */
  static HttpClient build(HttpClient.Builder builder) {
    Thread me = Thread.currentThread();
    ClassLoader before = me.getContextClassLoader();
    me.setContextClassLoader(ClassLoader.getPlatformClassLoader());
    try {
      return builder.followRedirects(HttpClient.Redirect.NEVER).executor(EXECUTOR).build();
    } finally {
      me.setContextClassLoader(before);
    }
  }

  private final HttpClient client;
  private final Shared shared; // null: the client is this one's own
  private final java.util.concurrent.atomic.AtomicBoolean closed =
      new java.util.concurrent.atomic.AtomicBoolean();
  private final BaseAddress base;
  private final String service;
  private final Duration timeout;
  private final long answerCap;
  private final long attachmentCap;
  private final int maxTries;
  private final Duration maxWait;
  private final Sleeper sleeper;
  private final BeforeTry beforeTry;
  private final Secrets secrets;
  private final NodeMemory memory;
  private final boolean simulating;
  private final boolean holding;
  private final Logger log;
  private final Supplier<Instant> clock;
  private final Tokens tokens;
  private final Map<String, String> headers;
  private final Function<String, Optional<Duration>> retryAfterFrom;
  private final BiFunction<Integer, String, String> errorWords;

  private KitHttp(Builder b) {
    if (b.trust != null) {
      this.shared = acquire(b.trust, b.client);
      this.client = shared.client;
    } else {
      this.shared = null;
      this.client = build(b.client);
    }
    this.base = b.base;
    this.service = b.service;
    this.timeout = b.timeout;
    this.answerCap = b.answerCap;
    this.attachmentCap = b.attachmentCap;
    this.maxTries = b.simulating ? 1 : b.maxTries;
    this.maxWait = b.maxWait;
    this.sleeper = b.sleeper;
    this.beforeTry = b.beforeTry;
    this.secrets = Secrets.of(b.secrets);
    this.memory = b.memory;
    this.simulating = b.simulating;
    this.holding = b.holding;
    this.log = b.log;
    this.clock = b.clock;
    this.tokens = b.tokens;
    this.headers = Map.copyOf(b.headers);
    this.retryAfterFrom = b.retryAfterFrom;
    this.errorWords = b.errorWords;
  }

  /**
   * A builder for a node's client of the service at this base address, from {@code
   * host.httpClient()}, sharing the plugin's JDK client that checks servers' certificates, with the
   * node's working memory, log and clock. Its waits go through {@code host::sleep}, which only a
   * processing node's handler has: a trigger gives its own ({@link Builder#waits}, such as {@code
   * PollingTrigger.waits()}, or {@code PollingTrigger.client(host, base)}, which does).
   *
   * @throws IllegalArgumentException in words if the base address is not one
   */
  public static Builder of(NodeHost<?> host, String baseAddress) {
    return of(host, host.httpClient(), TlsTrust.VERIFIED, baseAddress);
  }

  /**
   * As {@link #of(NodeHost, String)}, checking the service's certificate or not ({@code
   * host.httpClient(trust)}, Node API 0.5): {@link TlsTrust#UNVERIFIED} only for a node whose type
   * says {@code skipsTlsChecks} for its config.
   *
   * @throws NodeError in core's words when this node's type does not say it skips TLS checks
   * @throws IllegalArgumentException in words if the base address is not one
   */
  public static Builder of(NodeHost<?> host, String baseAddress, TlsTrust trust) throws NodeError {
    return of(host, host.httpClient(trust), trust, baseAddress);
  }

  /**
   * As {@link #of(NodeHost, String)}, from a client builder of your own (a pinned {@code
   * sslContext}, say): the client gets a JDK client of its own, shut down at {@link #close}, not the
   * plugin's shared one; it keeps the host's working memory, log, clock, waits and "simulated". The
   * server's proxy and trust apply only as far as your builder keeps them: the kit never replaces
   * them, and a builder that sets its own {@code sslContext} decides whom to trust, so use it only
   * for a service whose certificate you pin.
   *
   * @throws IllegalArgumentException in words if the base address is not one
   */
  public static Builder of(NodeHost<?> host, HttpClient.Builder client, String baseAddress) {
    return of(host, client, null, baseAddress);
  }

  private static Builder of(
      NodeHost<?> host, HttpClient.Builder client, TlsTrust trust, String baseAddress) {
    // The host's own wait, unless the caller gives one: the engine has one host class for every
    // node, so whether a host is a trigger's cannot be told from its class.
    Builder b =
        builder(client, baseAddress)
            .memory(host.memory())
            .log(host.log())
            .clock(host::now)
            .waits(hostWait(host));
    b.trust = trust;
    b.simulating = host.simulating();
    return b;
  }

  /**
   * {@code host::sleep}, which only a processing node's handler may call; elsewhere (a trigger, a
   * node's start) the engine refuses it, and the refusal then says what to do instead.
   */
  private static Sleeper hostWait(NodeHost<?> host) {
    return d -> {
      try {
        host.sleep(d);
      } catch (IllegalStateException notHere) {
        throw new IllegalStateException(
            "This client cannot wait here ("
                + Why.of(notHere)
                + "): a trigger gives it a wait of its own with waits(...), such as"
                + " PollingTrigger.waits()",
            notHere);
      }
    };
  }

  /**
   * A builder from a client builder of your own, such as {@code host.httpClient()} with settings of
   * yours: the client gets a JDK client of its own. Redirects are not followed (a redirect could
   * leave the base address); set nothing else that replaces the server's proxy, its sign-in or its
   * trust.
   */
  public static Builder builder(HttpClient.Builder client, String baseAddress) {
    return new Builder(client, BaseAddress.of(baseAddress));
  }

  /** The base address every call stays under. */
  public BaseAddress base() {
    return base;
  }

  /**
   * Whether this client is a simulated node's ({@code host.simulating()}): one try, no wait, and
   * words on what a real run would do.
   */
  public boolean simulating() {
    return simulating;
  }

  /** The text with every secret this client knows blanked. */
  public String scrub(String text) {
    return secrets.scrub(text);
  }

  /**
   * Whether a method is sent again once the request may have reached the service: GET, HEAD and
   * OPTIONS, which change nothing. PUT and DELETE are not, by their method alone (a lost answer does not say whether it was
   * carried out, and the service may have changed since); a request opts in with {@link
   * KitRequest#idempotent()} or {@link KitRequest#readOnly()}.
   */
  public static boolean safeToRepeat(String method) {
    return switch (method.toUpperCase(Locale.ROOT)) {
      case "GET", "HEAD", "OPTIONS" -> true;
      default -> false;
    };
  }

  /**
   * Makes the call by the house rules and returns the answer (any status below 400). Close the
   * answer when done (try-with-resources) to give its working memory back.
   *
   * @throws CallFailed in words for every failure; see {@link CallFailed.Kind}
   * @throws com.modcron.node.NeedsSigningIn if the client's {@link Tokens} say so
   * @throws com.modcron.node.Overloaded if the server has no working memory for the answer now
   */
  public KitAnswer send(KitRequest r) throws NodeError {
    if (closed.get()) {
      throw new IllegalStateException("This client is closed");
    }
    Secrets s = secrets.and(r.secrets);
    URI uri;
    try {
      uri = base.resolve(r.path, r.query);
    } catch (IllegalArgumentException e) {
      throw failed(s, CallFailed.Kind.NOT_ON_SERVICE, Why.of(e), 0, null, false, "");
    }
    boolean safe = r.safeToRepeat();
    long cap = Math.min(r.attachment ? attachmentCap : answerCap, MOST_BYTES);
    Duration limit = r.timeout != null ? r.timeout : timeout;
    boolean tokenRefreshed = false;
    for (int attempt = 1; ; attempt++) {
      if (beforeTry != null) {
        try {
          beforeTry.before(r, attempt);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw failed(
              s,
              CallFailed.Kind.STOPPED,
              "The call to " + service + " was ended: the node is stopping",
              0,
              null,
              false,
              "");
        }
      }
      String token = null;
      HttpRequest.Builder b = HttpRequest.newBuilder(uri); // no whole-call timeout: it would cut a steady body
      headers.forEach(b::header);
      r.headers.forEach(b::header);
      if (tokens != null) {
        token = tokens.token();
        s = s.and(Set.of(token));
        b.setHeader("Authorization", "Bearer " + token);
      }
      if (r.contentType != null) {
        b.setHeader("Content-Type", r.contentType);
      }
      b.method(r.method, publisher(r));
      HttpResponse<InputStream> response;
      try {
        response = start(b.build(), limit);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw failed(
            s,
            CallFailed.Kind.STOPPED,
            "The call to " + service + " was ended: the node is stopping",
            0,
            null,
            false,
            "");
      } catch (IOException e) {
        boolean certificate = certificateProblem(e);
        boolean neverSent = certificate || neverConnected(e) || handshakeFailed(e);
        CallFailed.Kind kind =
            certificate
                ? CallFailed.Kind.CERTIFICATE
                : neverSent ? CallFailed.Kind.UNREACHABLE : CallFailed.Kind.NO_ANSWER;
        String what =
            certificate
                ? certificateWords(e)
                : neverSent ? unreachable(e) : noAnswer(e, limit, safe);
        // a certificate that is not trusted fails the same way every time: never tried again
        // a GET or HEAD lost on the connection was already sent again by Java's own client (up to
        // 5 attempts within moments): that is this call's last try, so a service that drops the
        // connection is not asked 5 times 5
        boolean javaSentItAgain =
            !neverSent
                && !(e instanceof java.net.http.HttpTimeoutException)
                && ("GET".equals(r.method) || "HEAD".equals(r.method));
        if (!certificate && (neverSent || safe) && !javaSentItAgain && attempt < maxTries) {
          waitThenRetry(s, backoff(attempt), what, attempt);
          continue;
        }
        throw failed(
            s,
            kind,
            what + realRun(kind, neverSent || safe),
            0,
            null,
            !neverSent && !safe,
            "");
      }
      int status = response.statusCode();
      Map<String, String> h = headersOf(response);
      if (status >= 400) {
        ErrorAnswer read = errorAnswer(new IdleBody(response.body(), limit), h, s);
        // A web page is not the service's answer (a proxy's or a host's page at that address):
        // it is said as such, and none of it goes into words, alarms, logs or the failure.
        String page = read.page() ? webPage(status, read.bytes(), read.atLeast()) : null;
        String answer = page != null ? "" : read.text();
        Duration retryAfter = retryAfter(h.get("retry-after"), answer);
        if (status == 401 && tokens != null && !tokenRefreshed && safe && attempt < maxTries) {
          tokenRefreshed = true;
          tokens.refused(token);
          continue;
        }
        if (status == 429) {
          Duration wait = retryAfter != null ? retryAfter : backoff(attempt);
          String said = page != null ? page : said(status, answer);
          String what = said != null ? said : upper(service) + " is throttling calls (429 Too Many Requests)";
          if (attempt < maxTries && wait.compareTo(maxWait) <= 0) {
            waitThenRetry(s, wait, what, attempt);
            continue;
          }
          throw failed(
              s,
              CallFailed.Kind.THROTTLED,
              throttled(said, retryAfter, attempt),
              status,
              retryAfter,
              false,
              answer);
        }
        boolean gateway = status == 502 || status == 503 || status == 504;
        if (gateway && safe) {
          Duration wait = retryAfter != null ? retryAfter : backoff(attempt);
          if (attempt < maxTries && wait.compareTo(maxWait) <= 0) {
            String said = page != null ? page : said(status, answer);
            waitThenRetry(
                s, wait, said != null ? said : upper(service) + " answered " + statusText(status), attempt);
            continue;
          }
        }
        throw httpError(s, r, status, retryAfter, answer, page, attempt);
      }
      MemoryLease[] lease = new MemoryLease[1];
      long[] asked = new long[1]; // what the last ask for working memory came to
      String sent = "The request to " + service;
      try (InputStream in = new IdleBody(response.body(), limit)) {
        // a HEAD answer says the length its GET would have, and has no body; neither has a 204 or a 304
        long length = r.method.equals("HEAD") || status == 204 || status == 304 ? 0 : contentLength(h);
        if (length > cap) {
          throw tooLarge(s, cap, r.attachment, status);
        }
        boolean wait = !(holding || r.holding);
        asked[0] = MemoryEstimate.bytes(length >= 0 ? length : CHUNK);
        lease[0] = first(length, limit, wait);
        byte[] body = read(in, length, cap, lease, asked, s, r.attachment, status, limit, wait);
        KitAnswer a = new KitAnswer(status, h, body, lease[0], service, safe ? null : sent);
        lease[0] = null;
        return a;
      } catch (CallFailed e) {
        if (safe || e.kind() != CallFailed.Kind.TOO_LARGE) {
          throw e;
        }
        // sent, and the answer is too large to read: it may have been carried out
        throw failed(
            s,
            CallFailed.Kind.TOO_LARGE,
            CallFailed.sentWords(
                sent,
                "it is larger than "
                    + megabytes(cap)
                    + ", the most this node reads"
                    + (r.attachment ? " as an attachment" : "")),
            status,
            null,
            true,
            "");
      } catch (com.modcron.node.Overloaded e) {
        if (safe) {
          throw e;
        }
        // sent, and no working memory to read the answer: not "busy, try later" (that would send
        // it again), but that it may have been carried out
        // The refusal is kept as the cause, unlike an I/O failure's: a plugin tells this case by its
        // type, not by these words, and the server's words hold no address.
        throw new CallFailed(
            CallFailed.Kind.TOO_LARGE,
            s.scrub(CallFailed.sentWords(sent, NoRoom.toRead(e, asked[0]))),
            status,
            null,
            true,
            "",
            e);
      } catch (IOException e) {
        String what =
            e instanceof HttpTimeoutException
                ? "The answer from " + service + " stopped coming: no more of it came for " + words(limit)
                : e instanceof AnswerEnded
                    ? "The answer from "
                        + service
                        + e.getMessage().substring("the answer".length())
                        + "."
                    : "The answer from " + service + " broke off: " + cause(e);
        if (safe && attempt < maxTries) {
          waitThenRetry(s, backoff(attempt), what, attempt);
          continue;
        }
        throw failed(
            s,
            CallFailed.Kind.NO_ANSWER,
            safe
                ? what + realRun(CallFailed.Kind.NO_ANSWER, true)
                : CallFailed.sentWords(
                    sent,
                    e instanceof HttpTimeoutException
                        ? "no more of it came for " + words(limit)
                        : e instanceof AnswerEnded
                            ? e.getMessage()
                            : "the connection broke: " + cause(e)),
            status,
            null,
            !safe,
            "");
      } finally {
        if (lease[0] != null) {
          lease[0].close();
        }
      }
    }
  }

  /**
   * Sends the request and waits for the answer's start (status and headers) for the time limit;
   * the body is not bound by it (see {@link IdleBody}): the JDK's request timeout would cut a long
   * download that keeps moving.
   */
  private HttpResponse<InputStream> start(HttpRequest request, Duration limit)
      throws IOException, InterruptedException {
    var call = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
    try {
      return call.get(limit.toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS);
    } catch (java.util.concurrent.TimeoutException e) {
      call.cancel(true);
      throw new HttpTimeoutException("request timed out");
    } catch (InterruptedException e) {
      call.cancel(true);
      throw e;
    } catch (java.util.concurrent.ExecutionException e) {
      Throwable c = e.getCause();
      if (c instanceof IOException io) {
        throw io;
      }
      throw new IOException(c == null ? e.getMessage() : c.getMessage(), c);
    }
  }

  /** The request's body as the JDK sends it: none, its bytes, or read from its stream as sent. */
  private static HttpRequest.BodyPublisher publisher(KitRequest r) {
    if (r.stream != null) {
      if (r.streamLength == 0) {
        return HttpRequest.BodyPublishers.noBody();
      }
      HttpRequest.BodyPublisher streamed = HttpRequest.BodyPublishers.ofInputStream(r.stream);
      return r.streamLength > 0
          ? HttpRequest.BodyPublishers.fromPublisher(streamed, r.streamLength)
          : streamed;
    }
    return r.body == null
        ? HttpRequest.BodyPublishers.noBody()
        : HttpRequest.BodyPublishers.ofByteArray(r.body);
  }

  private CallFailed httpError(
      Secrets s,
      KitRequest r,
      int status,
      Duration retryAfter,
      String answer,
      String page,
      int attempt) {
    boolean safe = r.safeToRepeat();
    String quoted = answer.isEmpty() ? "" : ": " + cut(answer, QUOTED_CHARS);
    String said = page != null ? page : said(status, answer);
    if (status >= 500) {
      String tries = attempt > 1 ? " (" + attempt + " tries)" : "";
      String what =
          said != null ? said + tries : upper(service) + " answered " + statusText(status) + tries + quoted;
      boolean unknown = !safe;
      return failed(
          s,
          CallFailed.Kind.UNAVAILABLE,
          what
              + (unknown
                  ? NOT_REPEATED
                  : realRun(CallFailed.Kind.UNAVAILABLE, isGateway(status))),
          status,
          retryAfter,
          unknown,
          answer);
    }
    CallFailed.Kind kind =
        status == 401 || status == 403 ? CallFailed.Kind.SIGN_IN_REFUSED : CallFailed.Kind.REFUSED;
    return failed(
        s,
        kind,
        said != null ? said : upper(service) + " answered " + statusText(status) + quoted,
        status,
        retryAfter,
        false,
        answer);
  }

  /**
   * The service's error answer in its own words, from {@link Builder#errorWords}; null for the
   * kit's own (none given, it gave null or blank, or it threw).
   */
  private String said(int status, String answer) {
    if (errorWords == null) {
      return null;
    }
    try {
      String w = errorWords.apply(status, answer == null ? "" : answer);
      return w == null || w.isBlank() ? null : w.strip();
    } catch (RuntimeException notUnderstood) {
      return null;
    }
  }

  private static boolean isGateway(int status) {
    return status == 502 || status == 503 || status == 504;
  }

  /** What a simulated call adds: what a real run would have done; empty in a real run. */
  private String realRun(CallFailed.Kind kind, boolean wouldRetry) {
    if (!simulating || !wouldRetry) {
      return "";
    }
    return switch (kind) {
      case THROTTLED -> "; a real run would wait and try again";
      default -> "; a real run would try again";
    };
  }

  private String throttled(String said, Duration retryAfter, int attempt) {
    if (said != null) {
      String asked = retryAfter == null ? "" : "; it asked us to wait " + words(retryAfter);
      if (simulating) {
        return said + asked + "; a real run would wait and try again";
      }
      if (retryAfter != null && retryAfter.compareTo(maxWait) > 0) {
        return said + asked + ", longer than a call waits (" + words(maxWait) + ")";
      }
      return said + " (still after " + attempt + " tries)" + asked;
    }
    String asked = retryAfter == null ? "" : " and asked us to wait " + words(retryAfter);
    if (simulating) {
      return upper(service)
          + " is throttling calls (429 Too Many Requests)"
          + asked
          + "; a real run would wait and try again";
    }
    if (retryAfter != null && retryAfter.compareTo(maxWait) > 0) {
      return upper(service)
          + " is throttling calls (429 Too Many Requests)"
          + asked
          + ", longer than a call waits ("
          + words(maxWait)
          + ")";
    }
    return upper(service)
        + " is still throttling calls (429 Too Many Requests) after "
        + attempt
        + " tries"
        + asked;
  }

  /** The service's name where a sentence starts with it: "the MCP server 'x'" reads "The MCP server 'x'". */
  private static String upper(String name) {
    return name.isEmpty() ? name : name.substring(0, 1).toUpperCase(java.util.Locale.ROOT) + name.substring(1);
  }

  private String unreachable(IOException e) {
    String origin = base.origin();
    String at = origin.substring(origin.indexOf("://") + 3); // host:port, the address that was tried
    return "Could not reach " + service + " at " + at + ": " + cause(e) + " (nothing was sent)";
  }

  private String noAnswer(IOException e, Duration limit, boolean safe) {
    String what =
        e instanceof HttpTimeoutException
            ? upper(service) + " did not answer within " + words(limit)
            : "The connection to " + service + " was lost: " + cause(e);
    return safe ? what : what + NOT_REPEATED;
  }

  private void waitThenRetry(Secrets s, Duration wait, String why, int attempt) throws CallFailed {
    if (log != null) {
      log.info(
          s.scrub(
              why
                  + "; waiting "
                  + words(wait)
                  + ", then trying again (try "
                  + (attempt + 1)
                  + " of "
                  + maxTries
                  + ")"));
    }
    if (wait.isZero() || wait.isNegative()) {
      return;
    }
    if (sleeper == null) {
      throw new IllegalStateException("This client has no way to wait: give it waits(...)");
    }
    try {
      sleeper.sleep(wait);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw failed(
          s,
          CallFailed.Kind.STOPPED,
          "The call to " + service + " was ended: the node is stopping",
          0,
          null,
          false,
          "");
    }
  }

  private CallFailed failed(
      Secrets s,
      CallFailed.Kind kind,
      String what,
      int status,
      Duration retryAfter,
      boolean unknown,
      String answer) {
    // No cause is kept: its words and stack may hold the address, and so a secret in it.
    return new CallFailed(kind, s.scrub(what), status, retryAfter, unknown, answer, null);
  }

  private CallFailed tooLarge(Secrets s, long cap, boolean attachment, int status) {
    return failed(
        s,
        CallFailed.Kind.TOO_LARGE,
        "The answer from "
            + service
            + " is larger than "
            + megabytes(cap)
            + ", the most this node reads"
            + (attachment ? " as an attachment" : ""),
        status,
        null,
        false,
        "");
  }

  /**
   * Reads the answer under the working memory in {@code lease[0]}. An answer of unknown length is
   * read in chunks, each counted as it comes, then joined into one array: for the moment of the
   * join, the chunks and the array are both held, so twice its length is counted.
   *
   * <p>When the share has no room for the next chunk or the join, the client gives its lease back
   * and takes twice (what it has read so far and {@link #ALONE_STEP} more; at most twice the cap;
   * for the join, exactly twice the answer) as one reservation, which the server gives alone
   * (nothing else held, the heap has room); when the answer outgrows it, again so. Never more than
   * the answer needs by a step, so an answer that fits alone is read. It waits for each up to the
   * call's time limit (a simulated call does not wait): without the wait, two nodes reading large
   * answers at once each refuse the other, poll after poll; with it, one reads while the other
   * waits, the chunks it has read meanwhile in the heap but not counted. Refused, it is {@code
   * Overloaded}, as any reservation.
   */
  byte[] read(
      InputStream in,
      long length,
      long cap,
      MemoryLease[] lease,
      long[] asked,
      Secrets s,
      boolean attachment,
      int status,
      Duration limit,
      boolean wait)
      throws IOException, CallFailed {
    if (length >= 0) {
      // One array of the length it says, filled in place: reading it in chunks and joining them
      // would hold it twice for a moment, and only once is reserved.
      byte[] data = new byte[(int) length];
      int got = in.readNBytes(data, 0, data.length);
      if (got < length) {
        throw new AnswerEnded(got, length);
      }
      return data;
    }
    List<byte[]> chunks = new ArrayList<>();
    long total = 0;
    long alone = -1; // what the reservation taken alone covers (chunks and array); -1: none yet
    while (true) {
      byte[] chunk = in.readNBytes(CHUNK);
      if (chunk.length == 0) {
        break;
      }
      total += chunk.length;
      if (total > cap) {
        throw tooLarge(s, cap, attachment, status);
      }
      if (!chunks.isEmpty()) {
        alone = fit(lease, asked, alone, chunk.length, total, false, cap, limit, wait);
      }
      chunks.add(chunk);
      if (chunk.length < CHUNK) {
        break;
      }
    }
    if (chunks.size() == 1) {
      return chunks.getFirst(); // already the whole answer
    }
    // The whole answer in one array, beside the chunks until they are dropped.
    fit(lease, asked, alone, total, total, true, cap, limit, wait);
    byte[] data = new byte[(int) total];
    int at = 0;
    for (byte[] c : chunks) {
      System.arraycopy(c, 0, data, at, c.length);
      at += c.length;
    }
    return data;
  }

  /**
   * The first reservation for an answer: its length when it says one, else a chunk. When the share
   * has no room now, a known length waits for it up to the call's time limit (a simulated call does
   * not wait), as an answer of unknown length waits for its reservation taken alone: an answer
   * larger than the share is given alone once nothing else is held, so a large download is not
   * refused only because another node held a few KiB at that moment. Refused after the wait, it is
   * {@code Overloaded}, in the server's words.
   */
  private MemoryLease first(long length, Duration limit, boolean wait) {
    long bytes = MemoryEstimate.bytes(length >= 0 ? length : CHUNK);
    try {
      return memory.reserve(bytes);
    } catch (com.modcron.node.Overloaded noRoomNow) {
      if (length < 0 || simulating || !wait) {
        throw noRoomNow;
      }
      return memory.reserve(bytes, limit);
    }
  }

  /** What a reservation taken alone covers beyond what was read, for chunks and array each. */
  static final long ALONE_STEP = 512 * 1024;

  /**
   * Makes room for {@code more} bytes, {@code total} read so far ({@code join}: for joining them).
   * Before any reservation is taken alone ({@code alone} &lt; 0) the lease grows; when the share
   * refuses, or later when the answer outgrows the reservation, the lease is given back and twice
   * {@code total} and a step (the join: exactly twice it) is taken alone, waiting for it. Returns
   * what the reservation alone covers, or -1 while there is none; {@code asked[0]} is what the last
   * ask came to, for the words of a refusal.
   */
  private long fit(
      MemoryLease[] lease,
      long[] asked,
      long alone,
      long more,
      long total,
      boolean join,
      long cap,
      Duration limit,
      boolean wait) {
    if (alone < 0) {
      asked[0] = lease[0].bytes() + MemoryEstimate.bytes(more);
      try {
        lease[0].grow(MemoryEstimate.bytes(more));
        return -1;
      } catch (com.modcron.node.Overloaded noRoom) {
        if (!wait) {
          throw noRoom; // the caller holds memory: a reservation alone cannot be given, none is waited for
        }
        // taken alone below
      }
    } else if (2 * total <= alone) {
      return alone; // the chunks and the array still fit in what it holds
    }
    if (!wait) {
      asked[0] = lease[0].bytes() + MemoryEstimate.bytes(more);
      lease[0].grow(MemoryEstimate.bytes(more)); // refused at once, as it is
      return -1;
    }
    long cover =
        join
            ? 2 * total // the join: exactly the chunks and the array
            : 2 * Math.min(cap, total + ALONE_STEP);
    lease[0].close();
    lease[0] = null;
    long bytes = MemoryEstimate.bytes(cover);
    asked[0] = bytes;
    lease[0] = simulating ? memory.reserve(bytes) : memory.reserve(bytes, limit);
    return cover;
  }

  /**
   * An error answer: its text (secrets blanked, cut), how many bytes it had (its Content-Length, or
   * as many as were read, up to {@link #PAGE_COUNT_BYTES}: then {@code atLeast}), and whether it is
   * a web page.
   */
  record ErrorAnswer(String text, long bytes, boolean atLeast, boolean page) {}

  /** The most bytes of an error answer counted (and thrown away) when it gives no length. */
  static final long PAGE_COUNT_BYTES = 1024 * 1024;

  private static ErrorAnswer errorAnswer(InputStream body, Map<String, String> h, Secrets s) {
    try (InputStream in = body) {
      byte[] b = in.readNBytes(ERROR_ANSWER_BYTES);
      long bytes = b.length;
      long length = contentLength(h);
      if (length < 0 && b.length == ERROR_ANSWER_BYTES) {
        bytes += in.skip(PAGE_COUNT_BYTES - b.length); // counted, never kept
      }
      String text = new String(b, StandardCharsets.UTF_8).strip().replaceAll("\\s+", " ");
      // Blanked before it is cut, so a cut never splits a secret the client knows.
      return new ErrorAnswer(
          cut(s.scrub(text), ERROR_ANSWER_CHARS),
          length >= 0 ? length : bytes,
          length < 0 && bytes >= PAGE_COUNT_BYTES,
          isWebPage(h.get("content-type"), text));
    } catch (IOException e) {
      return new ErrorAnswer("", 0, false, false);
    }
  }

  /**
   * Whether an error answer is a web page: said so ({@code text/html}, XHTML), or, when not said
   * to be XML or JSON, HTML by its look: it starts with a tag and either starts with {@code
   * <!DOCTYPE html} or has an {@code <html}, {@code <head}, {@code <body} or {@code <title} tag. An
   * XML error ({@code <Error>…}, with or without {@code <?xml}) is not one.
   */
  static boolean isWebPage(String contentType, String text) {
    String type = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
    if (type.contains("text/html") || type.contains("application/xhtml")) {
      return true;
    }
    if (type.contains("xml") || type.contains("json")) {
      return false;
    }
    String t = text.stripLeading().toLowerCase(Locale.ROOT);
    if (!t.startsWith("<")) {
      return false;
    }
    return t.startsWith("<!doctype html") || HTML_TAG.matcher(t).find();
  }

  private static final java.util.regex.Pattern HTML_TAG =
      java.util.regex.Pattern.compile("<(html|head|body|title)[\\s>]");

  /** The words for a web page answered at the service's address. */
  private String webPage(int status, long bytes, boolean atLeast) {
    return upper(service)
        + "'s address answered with a web page, not "
        + service
        + " (HTTP "
        + status
        + ", "
        + String.format(Locale.ROOT, "%,d", bytes)
        + (atLeast ? " bytes or more" : " bytes")
        + "): check the address";
  }

  private static String cut(String text, int chars) {
    if (text.length() <= chars) {
      return text;
    }
    int end = chars;
    if (Character.isHighSurrogate(text.charAt(end - 1))) {
      end--;
    }
    return text.substring(0, end) + "…";
  }

  private static Map<String, String> headersOf(HttpResponse<?> response) {
    Map<String, String> h = new LinkedHashMap<>();
    response
        .headers()
        .map()
        .forEach((k, v) -> h.put(k.toLowerCase(Locale.ROOT), String.join(", ", v)));
    return h;
  }

  private static long contentLength(Map<String, String> h) {
    String v = h.get("content-length");
    if (v == null) {
      return -1;
    }
    try {
      return Long.parseLong(v.strip());
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  /**
   * Whether the failure is the service's certificate: not trusted (no path to a trusted authority,
   * expired, not yet valid) or not for this address. Decided from the causes' types, before they are
   * dropped from the failure, never from core's words.
   */
  static boolean certificateProblem(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof java.security.cert.CertificateException
          || t instanceof java.security.cert.CertPathValidatorException
          || t instanceof javax.net.ssl.SSLPeerUnverifiedException) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether the TLS handshake failed: it comes before any byte of the request, so nothing was sent.
   * An {@code SSLHandshakeException}, or the plain {@code SSLException} the JDK throws when the
   * server does not speak TLS ("Unrecognized SSL message, plaintext connection?") or refuses the
   * hello with a fatal alert. Any other {@code SSLException} may come after the request went, so it
   * is not counted.
   */
  static boolean handshakeFailed(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof javax.net.ssl.SSLHandshakeException) {
        return true;
      }
      if (t instanceof javax.net.ssl.SSLException) {
        String m = t.getMessage() == null ? "" : t.getMessage();
        if (m.contains("Unrecognized SSL message")
            || m.contains("Unsupported or unrecognized SSL message")
            || m.contains("handshake_failure")
            || m.contains("protocol_version")
            || m.contains("unrecognized_name")) {
          return true;
        }
      }
    }
    return false;
  }

  private String certificateWords(IOException e) {
    return "The certificate of "
        + service
        + " is not trusted or does not match its address: "
        + cause(e)
        + " (nothing was sent)";
  }

  /** Whether the connection was never made, so nothing of the request was sent. */
  static boolean neverConnected(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof HttpConnectTimeoutException
          || t instanceof ConnectException
          || t instanceof UnknownHostException
          || t instanceof NoRouteToHostException) {
        return true;
      }
    }
    return false;
  }

  /** The words of an I/O failure, without the stack of causes. */
  private static String cause(Throwable e) {
    return Why.of(e); // never blank, never a class's name
  }

  /** 1, 2, 4, 8 … seconds before the try after {@code attempt}. */
  static Duration backoff(int attempt) {
    return Duration.ofSeconds(1L << Math.min(attempt - 1, 6));
  }

  /**
   * How long the service asked us to wait: its Retry-After header, else what {@link
   * Builder#retryAfterFrom} reads in its error answer; null when it said neither.
   */
  Duration retryAfter(String header, String answer) {
    Duration d = retryAfter(header);
    if (d != null || retryAfterFrom == null) {
      return d;
    }
    try {
      Duration fromAnswer = retryAfterFrom.apply(answer == null ? "" : answer).orElse(null);
      return fromAnswer == null || fromAnswer.isNegative() ? null : fromAnswer;
    } catch (RuntimeException notUnderstood) {
      return null; // the plugin's reader could not read it: as if the service said nothing
    }
  }

  /** Retry-After in seconds or as an HTTP date; null when absent or not understood. */
  Duration retryAfter(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String v = value.strip();
    if (v.matches("\\d{1,9}")) {
      return Duration.ofSeconds(Long.parseLong(v));
    }
    try {
      Instant at = ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
      Duration d = Duration.between(clock.get(), at);
      return d.isNegative() ? Duration.ZERO : d;
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  static String words(Duration d) {
    long s = d.toSeconds();
    if (s == 0 && !d.isZero()) {
      s = 1;
    }
    return s < 120
        ? s + (s == 1 ? " second" : " seconds")
        : Math.round(s / 60.0) + " minutes";
  }

  /** An answer that ended before the length it announced. */
  static final class AnswerEnded extends IOException {
    private static final long serialVersionUID = 1L;

    AnswerEnded(long got, long announced) {
      super("the answer ended after " + sizes(got, announced) + " it announced");
    }
  }

  /**
   * Two sizes in words, "812 of the 4,096 bytes" or "12.3 MB of the 50.0 MB": exact bytes below 1
   * KB, else KB, MB or GB with one decimal, the unit of the larger one for both.
   */
  static String sizes(long part, long whole) {
    if (whole < 1024) {
      return String.format(Locale.ROOT, "%,d of the %,d bytes", part, whole)
          .replace(" of the 1 bytes", " of the 1 byte");
    }
    int unit = 0;
    double scale = 1024;
    while (whole / scale >= 1024 && unit < 2) {
      scale *= 1024;
      unit++;
    }
    String name = new String[] {"KB", "MB", "GB"}[unit];
    return String.format(
        Locale.ROOT, "%.1f %s of the %.1f %s", part / scale, name, whole / scale, name);
  }

  /** A size in words, "812 bytes" or "12.3 MB", in the units of {@link #sizes}. */
  static String size(long bytes) {
    String both = sizes(bytes, bytes);
    return both.substring(both.indexOf(" of the ") + " of the ".length());
  }

  static String megabytes(long bytes) {
    if (bytes % (1024 * 1024) == 0) {
      return bytes / (1024 * 1024) + " MB";
    }
    return bytes + " bytes";
  }

  static String statusText(int status) {
    String reason =
        switch (status) {
          case 400 -> "Bad Request";
          case 401 -> "Unauthorized";
          case 403 -> "Forbidden";
          case 404 -> "Not Found";
          case 405 -> "Method Not Allowed";
          case 409 -> "Conflict";
          case 410 -> "Gone";
          case 413 -> "Content Too Large";
          case 422 -> "Unprocessable Content";
          case 429 -> "Too Many Requests";
          case 500 -> "Internal Server Error";
          case 501 -> "Not Implemented";
          case 502 -> "Bad Gateway";
          case 503 -> "Service Unavailable";
          case 504 -> "Gateway Timeout";
          default -> "";
        };
    return reason.isEmpty() ? String.valueOf(status) : status + " " + reason;
  }

  /**
   * Gives this client's hold on the shared JDK client back (the last one shuts it down), or shuts
   * its own down at once (calls under way end with an error). Closing twice does nothing.
   */
  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    if (shared != null) {
      release(shared);
    } else {
      client.shutdownNow();
    }
  }

  /** Settings of a {@link KitHttp}. */
  public static final class Builder {
    private final HttpClient.Builder client;
    private final BaseAddress base;
    private String service = "the service";
    private Duration timeout = DEFAULT_TIMEOUT;
    private long answerCap = NO_ANSWER_CAP;
    private long attachmentCap = DEFAULT_ATTACHMENT_CAP;
    private int maxTries = MAX_TRIES;
    private Duration maxWait = MAX_WAIT;
    private Sleeper sleeper;
    private BeforeTry beforeTry;
    private final Set<String> secrets = new LinkedHashSet<>();
    private NodeMemory memory = NodeMemory.UNCOUNTED;
    private boolean simulating;
    private boolean holding;
    private Logger log;
    private Supplier<Instant> clock = Instant::now;
    private Tokens tokens;
    private final Map<String, String> headers = new LinkedHashMap<>();
    private TlsTrust trust; // set by of(...): share the plugin's client for it
    private Function<String, Optional<Duration>> retryAfterFrom;
    private BiFunction<Integer, String, String> errorWords;

    private Builder(HttpClient.Builder client, BaseAddress base) {
      this.client = client;
      this.base = base;
    }

    /** The service's name in words, such as "Telegram", for errors and log lines. */
    public Builder service(String name) {
      this.service = name;
      return this;
    }

    /** The time limit for an answer (30 s by default); a request may set its own. */
    public Builder timeout(Duration limit) {
      this.timeout = limit;
      return this;
    }

    /**
     * The most bytes of an answer that are read: none by default ({@link #NO_ANSWER_CAP}), as far
     * as the server's working memory has room. Set one where the service documents a limit.
     */
    public Builder answerCap(long bytes) {
      this.answerCap = bytes;
      return this;
    }

    /** The most bytes of an answer asked for as an attachment (50 MB by default). */
    public Builder attachmentCap(long bytes) {
      this.attachmentCap = bytes;
      return this;
    }

    /** Fewer tries than {@link #MAX_TRIES} (never more): 1 sends each request once. */
    public Builder maxTries(int tries) {
      this.maxTries = Math.max(1, Math.min(MAX_TRIES, tries));
      return this;
    }

    /**
     * Something to do before every try of a call, the first and each one sent again (a service's
     * own rate limit: each try takes its turn). It waits through the same kind of wait as {@link
     * #waits}; a stop that ends it ends the call as stopped.
     */
    public Builder beforeTry(BeforeTry hook) {
      this.beforeTry = hook;
      return this;
    }

    /** How the client waits between tries: {@code host::sleep}, or a trigger's own wait. */
    public Builder waits(Sleeper sleeper) {
      this.sleeper = sleeper;
      return this;
    }

    /** A secret value to blank in every text the client writes (a key, a password, a token). */
    public Builder secret(String value) {
      if (value != null) {
        secrets.add(value);
      }
      return this;
    }

    /** The node's working memory ({@code host.memory()}); uncounted by default. */
    public Builder memory(NodeMemory memory) {
      this.memory = memory;
      return this;
    }

    /**
     * Whether the node is being simulated: then each call is tried once, and a throttled,
     * unreachable or busy service is said in words in its error, with what a real run would do.
     * {@link KitHttp#of} takes it from {@code host.simulating()}; set it here for a client made
     * with {@link KitHttp#builder}, so it says "a real run would…" in its own words.
     */
    public Builder simulating(boolean simulating) {
      this.simulating = simulating;
      return this;
    }

    /**
     * Every call of this client is made while its caller holds working memory of its own: none
     * waits for memory (see {@link KitRequest#holding()}).
     */
    public Builder holding(boolean holding) {
      this.holding = holding;
      return this;
    }

    /** Where the client says that it waits before trying again ({@code host.log()}). */
    public Builder log(Logger log) {
      this.log = log;
      return this;
    }

    /** The clock a Retry-After date is read against ({@code host::now}). */
    public Builder clock(Supplier<Instant> clock) {
      this.clock = clock;
      return this;
    }

    /**
     * Signs every call with a bearer token from here, asked for before each try. A 401 to a call
     * that is safe to repeat asks for a fresh token and tries once more.
     */
    public Builder bearer(Tokens tokens) {
      this.tokens = tokens;
      return this;
    }

    /**
     * How to read the wait a service asks for in its error answer, for a service that says it there
     * rather than (or as well as) in Retry-After, such as Telegram's {@code
     * parameters.retry_after}: given the answer's text (secrets blanked, at most {@value
     * KitHttp#ERROR_ANSWER_CHARS} characters), it returns the wait or empty. Retry-After wins when
     * both are there. Used wherever Retry-After is: a 429's wait, a 502, 503 or 504's on a call
     * that is safe to repeat, and {@link CallFailed#retryAfter()}. A reader that throws counts as
     * empty.
     */
    public Builder retryAfterFrom(Function<String, Optional<Duration>> fromAnswer) {
      this.retryAfterFrom = fromAnswer;
      return this;
    }

    /**
     * The service's error answers in its own words, such as {@code "Telegram answered 403:
     * Forbidden: bot was blocked by the user"} from the {@code description} in Telegram's answer:
     * given the status and the answer's text (secrets blanked, at most {@value
     * KitHttp#ERROR_ANSWER_CHARS} characters), it returns the words, or null for the kit's own
     * ("Example answered 403 Forbidden: {...}"). The failure keeps its kind, status, {@link
     * CallFailed#retryAfter()} and {@link CallFailed#mayHaveBeenCarriedOut()}, and the kit still
     * adds what it adds after the words (the tries, "may or may not have been carried out", the
     * wait asked for, what a real run would do); every secret it knows is blanked in them. Used
     * for every answer of 400 or more, and for the log line before a try again. Words that are
     * blank or a reader that throws count as null.
     */
    public Builder errorWords(BiFunction<Integer, String, String> words) {
      this.errorWords = words;
      return this;
    }

    /** A header sent with every call. */
    public Builder header(String name, String value) {
      headers.put(name, value);
      return this;
    }

    /** A header sent with every call whose value is a secret. */
    public Builder secretHeader(String name, String value) {
      headers.put(name, value);
      return secret(value);
    }

    public KitHttp build() {
      return new KitHttp(this);
    }
  }
}
