// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import com.modcron.node.Attachment;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.MemoryLease;
import com.modcron.node.Message;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * A service's answer (status below 400): its status, headers and body. The body is held under the
 * node's working memory ({@code host.memory()}): reserved before it was read, and grown before
 * {@link #json()} parses it. Close the answer when done with it (try-with-resources) to give the
 * memory back; a processing node's handler gives it back when it returns in any case, a trigger's
 * only when it stops. Not for use by two threads at once.
 */
public final class KitAnswer implements AutoCloseable {
  private final int status;
  private final Map<String, String> headers;
  private final String service;
  private final MemoryLease lease;
  private byte[] body;
  private boolean parsed;

  /** What was sent, as a subject, when it is not safe to send again; else null. */
  private final String sent;

  KitAnswer(
      int status,
      Map<String, String> headers,
      byte[] body,
      MemoryLease lease,
      String service,
      String sent) {
    this.sent = sent;
    this.status = status;
    this.headers = headers;
    this.body = body;
    this.lease = lease;
    this.service = service;
  }

  public int status() {
    return status;
  }

  /** The headers, names in lower case, several values joined with ", ". */
  public Map<String, String> headers() {
    return headers;
  }

  /** A header's value, any case, or null. */
  public String header(String name) {
    return headers.get(name.toLowerCase(java.util.Locale.ROOT));
  }

  /** The content type, or {@code application/octet-stream} if the service named none. */
  public String contentType() {
    return headers.getOrDefault("content-type", "application/octet-stream");
  }

  /** The body's length in bytes. */
  public int size() {
    return bytes().length;
  }

  /** The body as it came; do not change it. */
  public byte[] bytes() {
    if (body == null) {
      throw new IllegalStateException("The body was given up to an attachment");
    }
    return body;
  }

  /** The body as UTF-8 text. */
  public String text() {
    return new String(bytes(), StandardCharsets.UTF_8);
  }

  /**
   * The body parsed as JSON; a missing node for an empty body. The working memory is grown first by
   * what the parsed tree takes ({@link MemoryEstimate#jsonText}).
   *
   * @throws CallFailed ({@link CallFailed.Kind#NOT_JSON}) if it is not JSON
   * @throws com.modcron.node.Overloaded if the server has no working memory for it now
   */
  public JsonNode json() throws CallFailed {
    byte[] b = bytes();
    if (b.length == 0) {
      return JsonNodeFactory.instance.missingNode();
    }
    if (!parsed) {
      try {
        lease.grow(MemoryEstimate.jsonText(b.length));
      } catch (com.modcron.node.Overloaded e) {
        if (sent == null) {
          throw e;
        }
        throw CallFailed.sentButUnread(
            CallFailed.Kind.TOO_LARGE, sent, "no working memory to read it now: " + e.getMessage(), status, null);
      }
      parsed = true;
    }
    try {
      return KitHttp.JSON.readTree(b);
    } catch (RuntimeException e) {
      if (sent != null) {
        throw CallFailed.sentButUnread(
            CallFailed.Kind.NOT_JSON, sent, "it is not JSON (" + contentType() + ")", status, null);
      }
      throw new CallFailed(
          CallFailed.Kind.NOT_JSON,
          "The answer from " + service + " is not JSON (" + contentType() + ")",
          status,
          null,
          false,
          "",
          null);
    }
  }

  /**
   * The body as an attachment, without a copy: the answer gives the bytes up (it cannot be read
   * again) and its working memory shrinks by their length; the message it is put on is counted from
   * then on: for a large body a node sends on, such as a polling trigger's item. On a host without
   * a server (a hand-written test host) it is a plain attachment, copied onto the message.
   */
  public Attachment attachment(String name) {
    byte[] b = bytes();
    Attachment a;
    try {
      a = lease.attachment(name, contentType(), b);
    } catch (UnsupportedOperationException noServer) {
      a = new Plain(name, contentType(), b);
    }
    body = null;
    return a;
  }

  /** The message with the body as an attachment, without a copy (see {@link #attachment}). */
  public Message attachTo(Message message, String name) {
    return message.withAttachment(attachment(name));
  }

  /** An attachment made without a server: a message copies it when it is put on one. */
  private record Plain(String name, String contentType, byte[] bytes) implements Attachment {
    @Override
    public long size() {
      return bytes.length;
    }

    @Override
    public String checksum() {
      try {
        return java.util.HexFormat.of()
            .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
      } catch (java.security.NoSuchAlgorithmException e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public java.io.InputStream openStream() {
      return new java.io.ByteArrayInputStream(bytes);
    }

    @Override
    public java.nio.ByteBuffer asReadOnlyBuffer() {
      return java.nio.ByteBuffer.wrap(bytes).asReadOnlyBuffer();
    }

    @Override
    public byte[] copyBytes() {
      return bytes.clone();
    }

    @Override
    public byte[] bytesDoNotModify() {
      return bytes;
    }
  }

  /** Gives the working memory back. */
  @Override
  public void close() {
    lease.close();
  }
}
