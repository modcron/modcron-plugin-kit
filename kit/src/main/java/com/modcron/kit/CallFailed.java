// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import com.modcron.node.NodeError;
import java.time.Duration;

/**
 * A call to a service that did not give an answer the node can use, in words for the person reading
 * the error output or the node log: what happened, and for a request that is not safe to repeat,
 * whether it may have been carried out. The words never hold a secret the kit was told about
 * ({@link KitHttp.Builder#secret}).
 *
 * <p>Tell the kinds apart with {@link #kind()}, never by the words.
 */
public final class CallFailed extends NodeError {
  private static final long serialVersionUID = 1L;

  /** What went wrong with a call. */
  public enum Kind {
    /**
     * The service could not be reached: nothing was sent (refused, no such host, connect timeout).
     */
    UNREACHABLE,
    /**
     * The service's certificate is not trusted, or does not match its address; the handshake failed
     * and nothing was sent. Never tried again (it would fail the same way): the certificate or the
     * server's trust is to be changed. Not an outage.
     */
    CERTIFICATE,
    /** Sent, but no whole answer came: the time limit passed, or the connection was lost. */
    NO_ANSWER,
    /** 429: the service asked us to slow down; it did nothing. */
    THROTTLED,
    /** A 5xx answer: the service, or a gateway in front of it, is in trouble. */
    UNAVAILABLE,
    /** 401 or 403: the service refused the sign-in, or the account has no rights. */
    SIGN_IN_REFUSED,
    /** Any other 4xx answer: the service refused this request. */
    REFUSED,
    /** The answer is larger than the answer cap. */
    TOO_LARGE,
    /** The answer was expected to be JSON and is not. */
    NOT_JSON,
    /** The address is not under the service's base address; nothing was sent. */
    NOT_ON_SERVICE,
    /** A wait between two tries was ended because the node is stopping. */
    STOPPED;

    /** Whether this is an outage: the service is unreachable, throttling, or in trouble. */
    public boolean outage() {
      return this == UNREACHABLE || this == NO_ANSWER || this == THROTTLED || this == UNAVAILABLE;
    }
  }

  /**
   * The words for a call that was sent and whose answer then could not be read (too large for the
   * working memory, the connection broke, it did not parse): the request may have been carried
   * out, so the words say to check before sending it again. For a plugin's own protocols too.
   *
   * @param sent what was sent, as a subject, e.g. "The POST request to Example"
   * @param reason why the answer could not be read, e.g. "it is larger than 10 MB"
   */
  public static String sentWords(String sent, String reason) {
    return sent
        + " was sent and may have been carried out; its answer could not be read ("
        + reason
        + "); check before sending it again";
  }

  /**
   * A failure in {@link #sentWords} words, {@link #mayHaveBeenCarriedOut()} true. The words are
   * used as given: blank any secret in {@code sent} and {@code reason} first.
   */
  public static CallFailed sentButUnread(
      Kind kind, String sent, String reason, int status, Throwable cause) {
    return new CallFailed(kind, sentWords(sent, reason), status, null, true, "", cause);
  }

  private final Kind kind;
  private final int status;
  private final Duration retryAfter;
  private final boolean mayHaveBeenCarriedOut;
  private final String answer;

  CallFailed(
      Kind kind,
      String what,
      int status,
      Duration retryAfter,
      boolean mayHaveBeenCarriedOut,
      String answer,
      Throwable cause) {
    super(what, cause);
    this.kind = kind;
    this.status = status;
    this.retryAfter = retryAfter;
    this.mayHaveBeenCarriedOut = mayHaveBeenCarriedOut;
    this.answer = answer == null ? "" : answer;
  }

  /** What went wrong. */
  public Kind kind() {
    return kind;
  }

  /** The answer's HTTP status, or 0 when there was none. */
  public int status() {
    return status;
  }

  /** How long the service asked us to wait (Retry-After), or null if it did not say. */
  public Duration retryAfter() {
    return retryAfter;
  }

  /**
   * True for a request that is not safe to repeat (POST, PATCH) that reached the service and got no
   * clear answer: it may or may not have been carried out, and it was not sent again.
   */
  public boolean mayHaveBeenCarriedOut() {
    return mayHaveBeenCarriedOut;
  }

  /**
   * The start of the service's error answer (at most {@value KitHttp#ERROR_ANSWER_CHARS}
   * characters, secrets blanked), for a plugin that reads the service's own error code; empty when
   * there was none.
   */
  public String answer() {
    return answer;
  }
}
