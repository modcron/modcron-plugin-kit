// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * One call to a service through {@link KitHttp}: a method, a path under the base address (or a
 * whole address under it that the service gave, such as a next page's link), a query, headers and a
 * body. Built with {@link #get}, {@link #post} and the like; not for use by two threads at once.
 */
public final class KitRequest {
  final String method;
  final String path;
  final Map<String, String> query = new LinkedHashMap<>();
  final Map<String, String> headers = new LinkedHashMap<>();
  final Set<String> secrets = new LinkedHashSet<>();
  byte[] body;
  java.util.function.Supplier<java.io.InputStream> stream;
  long streamLength = -1;
  String contentType;
  boolean attachment;
  boolean holding;
  boolean repeatable;
  Duration timeout;

  private KitRequest(String method, String path) {
    this.method = method.toUpperCase(Locale.ROOT);
    this.path = path;
  }

  public static KitRequest get(String path) {
    return new KitRequest("GET", path);
  }

  public static KitRequest head(String path) {
    return new KitRequest("HEAD", path);
  }

  /** A PUT: never sent again once it may have reached the service, unless marked {@link #idempotent()}. */
  public static KitRequest put(String path) {
    return new KitRequest("PUT", path);
  }

  /** A DELETE: never sent again once it may have reached the service, unless marked {@link #idempotent()}. */
  public static KitRequest delete(String path) {
    return new KitRequest("DELETE", path);
  }

  /** A POST: never sent again once it may have reached the service (see {@link KitHttp}). */
  public static KitRequest post(String path) {
    return new KitRequest("POST", path);
  }

  /** A PATCH: never sent again once it may have reached the service (see {@link KitHttp}). */
  public static KitRequest patch(String path) {
    return new KitRequest("PATCH", path);
  }

  /** Any method; once it may have reached the service only GET and HEAD are sent again, unless marked. */
  public static KitRequest method(String method, String path) {
    return new KitRequest(method, path);
  }

  /** A query parameter, percent-encoded; a null value is left out. */
  public KitRequest query(String name, String value) {
    query.put(name, value);
    return this;
  }

  /** A header. */
  public KitRequest header(String name, String value) {
    headers.put(name, value);
    return this;
  }

  /** A header whose value is secret: blanked in every text the kit writes. */
  public KitRequest secretHeader(String name, String value) {
    headers.put(name, value);
    secrets.add(value);
    return this;
  }

  /** {@code Authorization: Bearer <token>}, the token blanked in every text the kit writes. */
  public KitRequest bearer(String token) {
    return secretHeader("Authorization", "Bearer " + token).secret(token);
  }

  /** {@code Authorization: Basic …}, the password blanked in every text the kit writes. */
  public KitRequest basic(String user, String password) {
    String pair =
        Base64.getEncoder()
            .encodeToString(
                ((user == null ? "" : user) + ":" + (password == null ? "" : password))
                    .getBytes(StandardCharsets.UTF_8));
    secret(password);
    secret(pair);
    return secretHeader("Authorization", "Basic " + pair);
  }

  /** Another value to blank in every text about this call (the client's own are blanked too). */
  public KitRequest secret(String value) {
    if (value != null) {
      secrets.add(value);
    }
    return this;
  }

  /** A JSON body, {@code Content-Type: application/json}. */
  public KitRequest json(JsonNode body) {
    return body(KitHttp.JSON.writeValueAsBytes(body), "application/json");
  }

  /** A body of bytes with its content type. */
  public KitRequest body(byte[] bytes, String contentType) {
    this.body = bytes;
    this.stream = null;
    this.contentType = contentType;
    return this;
  }

  /**
   * A body read from a stream as it is sent, never held whole: for an upload of a file the node
   * already has, such as an attachment ({@code attachment::openStream}), with no copy and nothing
   * more held in working memory. The supplier is asked for a fresh stream for each try: once for a
   * POST or PATCH, which is never sent again once it may have reached the service, and again only
   * after a 429 or a connection that was never made. The stream is closed when it has been sent.
   *
   * @param length the body's length in bytes (sent as Content-Length), or -1 if it is not known
   *     (sent in chunks)
   */
  public KitRequest body(
      java.util.function.Supplier<java.io.InputStream> body, long length, String contentType) {
    this.stream = java.util.Objects.requireNonNull(body, "body");
    this.streamLength = length;
    this.body = null;
    this.contentType = contentType;
    return this;
  }

  /** A multipart/form-data body, streamed part by part (see {@link Multipart}). */
  public KitRequest body(Multipart form) {
    return body(form::open, form.length(), form.contentType());
  }

  /**
   * The answer is a file to keep as an attachment, not JSON: it may be as large as the client's
   * attachment cap, not only the answer cap.
   */
  public KitRequest asAttachment() {
    this.attachment = true;
    return this;
  }

  /** The time limit for this call's answer, in place of the client's. */
  public KitRequest timeout(Duration limit) {
    this.timeout = limit;
    return this;
  }

  public String method() {
    return method;
  }

  public String path() {
    return path;
  }

  /**
   * Marks a request that changes nothing, though its method is not GET or HEAD (a POST that searches,
   * a query, a "list tools"): it may be sent again after a lost connection or a 502, 503 or 504, and
   * an answer that cannot be read has plain words, not "may have been carried out".
   */
  public KitRequest readOnly() {
    this.repeatable = true;
    return this;
  }

  /**
   * Marks a request that may be sent twice with the effect of once (a PUT that sets a value, a
   * DELETE of a name, a part of an upload that the service takes again): it is sent again after a
   * lost connection or a 502, 503 or 504. The kit never decides this by the method alone.
   */
  public KitRequest idempotent() {
    this.repeatable = true;
    return this;
  }

  /**
   * Marks a call made while the caller holds working memory of its own (rows gathered page by page,
   * for one): the kit never waits for memory for its answer, as waiting while holding can stall two
   * callers that each wait for what the other holds. When the server has no room for the answer now,
   * the call is refused at once in the server's words ({@link com.modcron.node.Overloaded}, or for a
   * request that may have been carried out, words that say so); the caller asks for less (a smaller
   * page) or gives up in words of its own.
   */
  public KitRequest holding() {
    this.holding = true;
    return this;
  }

  /** Whether the call is marked {@link #holding()}. */
  public boolean isHolding() {
    return holding;
  }

  /**
   * Whether the kit may send it again once it may have reached the service: GET and HEAD, and a
   * request marked {@link #readOnly()} or {@link #idempotent()}. POST, PATCH, PUT, DELETE and any
   * other method are not, unless marked.
   */
  public boolean safeToRepeat() {
    return repeatable || KitHttp.safeToRepeat(method);
  }
}
