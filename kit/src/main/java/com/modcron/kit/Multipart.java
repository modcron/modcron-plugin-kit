// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import com.modcron.node.Attachment;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * A multipart/form-data body (an upload form), streamed part by part as it is sent: a file part is
 * read from its source, such as an attachment, and never copied into an array, so an upload costs
 * no more memory than the file the node already has. Its length is known before it is sent
 * (Content-Length).
 *
 * <pre>{@code
 * Multipart form = Multipart.form()
 *     .field("chat_id", "123")
 *     .file("document", "report.pdf", attachment);       // streamed from attachment.openStream()
 * http.send(KitRequest.post("/sendDocument").body(form));
 * }</pre>
 */
public final class Multipart {
  private final String boundary = "modcron-" + UUID.randomUUID();
  private final List<Part> parts = new ArrayList<>();

  /** One part: its header bytes and its content, from bytes or a stream. */
  private record Part(byte[] head, byte[] value, Supplier<InputStream> stream, long length) {
    long size() {
      return head.length + (value != null ? value.length : length) + 2; // its CRLF
    }

    InputStream open() {
      InputStream content = value != null ? new ByteArrayInputStream(value) : stream.get();
      return new SequenceInputStream(
          Collections.enumeration(
              List.of(
                  new ByteArrayInputStream(head),
                  content,
                  new ByteArrayInputStream(CRLF))));
    }
  }

  private static final byte[] CRLF = "\r\n".getBytes(StandardCharsets.UTF_8);

  private Multipart() {}

  /** An empty form. */
  public static Multipart form() {
    return new Multipart();
  }

  /** A text field. A null value leaves the field out. */
  public Multipart field(String name, String value) {
    if (value == null) {
      return this;
    }
    byte[] head =
        ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + quoted(name) + "\"\r\n\r\n")
            .getBytes(StandardCharsets.UTF_8);
    parts.add(new Part(head, value.getBytes(StandardCharsets.UTF_8), null, 0));
    return this;
  }

  /** A file part streamed from an attachment, with the attachment's content type. */
  public Multipart file(String name, String fileName, Attachment attachment) {
    Objects.requireNonNull(attachment, "attachment");
    return file(name, fileName, attachment.contentType(), attachment.size(), attachment::openStream);
  }

  /**
   * A file part streamed from a source of exactly {@code length} bytes; the source is asked for a
   * fresh stream each time the body is sent.
   */
  public Multipart file(
      String name, String fileName, String contentType, long length, Supplier<InputStream> data) {
    if (length < 0) {
      throw new IllegalArgumentException("A file part needs its length");
    }
    String type =
        contentType == null || contentType.isBlank()
            ? "application/octet-stream"
            : contentType.replaceAll("[\\r\\n]", "");
    byte[] head =
        ("--"
                + boundary
                + "\r\nContent-Disposition: form-data; name=\""
                + quoted(name)
                + "\"; filename=\""
                + quoted(fileName)
                + "\"\r\nContent-Type: "
                + type
                + "\r\n\r\n")
            .getBytes(StandardCharsets.UTF_8);
    parts.add(new Part(head, null, Objects.requireNonNull(data, "data"), length));
    return this;
  }

  /** {@code multipart/form-data; boundary=...} */
  public String contentType() {
    return "multipart/form-data; boundary=" + boundary;
  }

  /** The whole body's length in bytes. */
  public long length() {
    long n = tail().length;
    for (Part p : parts) {
      n += p.size();
    }
    return n;
  }

  /**
   * The whole body as one stream, read part by part: each file part's source is opened anew when
   * the stream reaches it, and closed when it has been read.
   */
  public InputStream open() {
    Iterator<Part> next = List.copyOf(parts).iterator();
    byte[] end = tail();
    return new SequenceInputStream(
        new Enumeration<InputStream>() {
          private boolean ended;

          @Override
          public boolean hasMoreElements() {
            return next.hasNext() || !ended;
          }

          @Override
          public InputStream nextElement() {
            if (next.hasNext()) {
              return next.next().open();
            }
            if (ended) {
              throw new NoSuchElementException();
            }
            ended = true;
            return new ByteArrayInputStream(end);
          }
        });
  }

  private byte[] tail() {
    return ("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
  }

  private static String quoted(String s) {
    return (s == null ? "" : s)
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replaceAll("[\\r\\n]", " ");
  }
}
