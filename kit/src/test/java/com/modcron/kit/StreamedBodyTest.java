// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.StandIn.Reply;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A body read from a stream as it is sent, and the multipart form built on it. */
class StreamedBodyTest {
  StandIn service;
  final List<Duration> waits = new CopyOnWriteArrayList<>();
  final AtomicInteger opened = new AtomicInteger();

  @BeforeEach
  void up() throws Exception {
    service = new StandIn();
  }

  @AfterEach
  void down() {
    service.close();
  }

  KitHttp client() {
    return KitHttp.builder(HttpClient.newBuilder(), service.base())
        .service("Example")
        .waits(waits::add)
        .build();
  }

  Supplier<InputStream> source(String text) {
    byte[] b = text.getBytes(StandardCharsets.UTF_8);
    return () -> {
      opened.incrementAndGet();
      return new ByteArrayInputStream(b);
    };
  }

  @Test
  void aStreamedBodyIsSentWithItsLength() throws Exception {
    try (KitHttp http = client();
        KitAnswer a =
            http.send(KitRequest.put("/files/a").body(source("hello there"), 11, "text/plain"))) {
      assertThat(a.status()).isEqualTo(200);
    }
    StandIn.Asked asked = service.asked().getFirst();
    assertThat(asked.body()).isEqualTo("hello there");
    assertThat(asked.header("Content-Length")).isEqualTo("11");
    assertThat(asked.header("Content-Type")).isEqualTo("text/plain");
    assertThat(opened.get()).isEqualTo(1);
  }

  @Test
  void aStreamedPostIsNeverSentAgainOnceItMayHaveArrived() {
    service.then(Reply.dropped());
    try (KitHttp http = client()) {
      assertThatThrownBy(
              () -> http.send(KitRequest.post("/send").body(source("once"), 4, "text/plain")))
          .isInstanceOfSatisfying(
              CallFailed.class, e -> assertThat(e.mayHaveBeenCarriedOut()).isTrue());
    }
    assertThat(service.asked()).hasSize(1);
    assertThat(opened.get()).isEqualTo(1);
  }

  @Test
  void after429TheSourceIsOpenedAfreshAndSentWhole() throws Exception {
    service.then(Reply.of(429, "", "Retry-After", "1"), Reply.of(200, "{}"));
    try (KitHttp http = client();
        KitAnswer a = http.send(KitRequest.post("/send").body(source("again"), 5, "text/plain"))) {
      assertThat(a.status()).isEqualTo(200);
    }
    assertThat(service.asked()).extracting(StandIn.Asked::body).containsExactly("again", "again");
    assertThat(opened.get()).isEqualTo(2);
  }

  @Test
  void aMultipartFormIsStreamedPartByPartWithItsExactLength() throws Exception {
    Multipart form =
        Multipart.form()
            .field("chat_id", "123")
            .field("left out", null)
            .field("caption", "a \"quoted\" one")
            .file("document", "re\"port.pdf", "application/pdf", 6, source("%PDF-1"));
    try (KitHttp http = client();
        KitAnswer a = http.send(KitRequest.post("/sendDocument").body(form))) {
      assertThat(a.status()).isEqualTo(200);
    }
    StandIn.Asked asked = service.asked().getFirst();
    String boundary = form.contentType().substring(form.contentType().indexOf('=') + 1);
    assertThat(asked.header("Content-Type")).isEqualTo(form.contentType());
    assertThat(asked.header("Content-Length")).isEqualTo(Long.toString(form.length()));
    assertThat(asked.body())
        .isEqualTo(
            "--"
                + boundary
                + "\r\nContent-Disposition: form-data; name=\"chat_id\"\r\n\r\n123\r\n"
                + "--"
                + boundary
                + "\r\nContent-Disposition: form-data; name=\"caption\"\r\n\r\na \"quoted\" one\r\n"
                + "--"
                + boundary
                + "\r\nContent-Disposition: form-data; name=\"document\"; filename=\"re\\\"port.pdf\""
                + "\r\nContent-Type: application/pdf\r\n\r\n%PDF-1\r\n"
                + "--"
                + boundary
                + "--\r\n");
    assertThat(opened.get()).isEqualTo(1);
  }

  @Test
  void aFormsLengthIsTheBytesItGives() throws Exception {
    Multipart form =
        Multipart.form().field("name", "äöü").file("f", "x.bin", null, 3, source("abc"));
    try (InputStream in = form.open()) {
      assertThat((long) in.readAllBytes().length).isEqualTo(form.length());
    }
    try (InputStream in = form.open()) {
      assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8))
          .contains("Content-Type: application/octet-stream");
    }
  }
}
