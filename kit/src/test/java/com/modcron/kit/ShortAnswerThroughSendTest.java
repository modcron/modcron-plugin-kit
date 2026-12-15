// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * An answer that ends before the length it announced, as the call's error says it: the JDK's own
 * client reports such an answer as a broken connection, so the client under test is a stand-in
 * that hands over a body ending early.
 */
class ShortAnswerThroughSendTest {
  static final long ANNOUNCED = 5L * 1024 * 1024;

  /** A client whose every answer says 5.0 MB and ends after 3.5 MB. */
  static HttpClient.Builder shortAnswers() {
    HttpClient client =
        new HttpClient() {
          @Override
          public <T> CompletableFuture<HttpResponse<T>> sendAsync(
              HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            return CompletableFuture.completedFuture(answer(request));
          }

          @SuppressWarnings("unchecked")
          private <T> HttpResponse<T> answer(HttpRequest request) {
            InputStream body = new ByteArrayInputStream(new byte[3 * 1024 * 1024 + 512 * 1024]);
            HttpHeaders h =
                HttpHeaders.of(
                    Map.of("content-length", List.of(Long.toString(ANNOUNCED))), (a, b) -> true);
            return (HttpResponse<T>)
                Proxy.newProxyInstance(
                    getClass().getClassLoader(),
                    new Class<?>[] {HttpResponse.class},
                    (p, m, a) ->
                        switch (m.getName()) {
                          case "statusCode" -> 200;
                          case "headers" -> h;
                          case "body" -> body;
                          case "uri" -> request.uri();
                          case "request" -> request;
                          case "version" -> HttpClient.Version.HTTP_1_1;
                          default -> null;
                        });
          }

          @Override
          public <T> CompletableFuture<HttpResponse<T>> sendAsync(
              HttpRequest r,
              HttpResponse.BodyHandler<T> h,
              HttpResponse.PushPromiseHandler<T> pp) {
            return sendAsync(r, h);
          }

          @Override
          public <T> HttpResponse<T> send(HttpRequest r, HttpResponse.BodyHandler<T> h) {
            throw new UnsupportedOperationException();
          }

          @Override
          public java.util.Optional<java.net.CookieHandler> cookieHandler() {
            return java.util.Optional.empty();
          }

          @Override
          public java.util.Optional<Duration> connectTimeout() {
            return java.util.Optional.empty();
          }

          @Override
          public Redirect followRedirects() {
            return Redirect.NEVER;
          }

          @Override
          public java.util.Optional<java.net.ProxySelector> proxy() {
            return java.util.Optional.empty();
          }

          @Override
          public javax.net.ssl.SSLContext sslContext() {
            return null;
          }

          @Override
          public javax.net.ssl.SSLParameters sslParameters() {
            return null;
          }

          @Override
          public java.util.Optional<java.net.Authenticator> authenticator() {
            return java.util.Optional.empty();
          }

          @Override
          public Version version() {
            return Version.HTTP_1_1;
          }

          @Override
          public java.util.Optional<java.util.concurrent.Executor> executor() {
            return java.util.Optional.empty();
          }
        };
    return (HttpClient.Builder)
        Proxy.newProxyInstance(
            ShortAnswerThroughSendTest.class.getClassLoader(),
            new Class<?>[] {HttpClient.Builder.class},
            (p, m, a) -> m.getName().equals("build") ? client : p);
  }

  KitHttp.Builder client() {
    return KitHttp.builder(shortAnswers(), "http://127.0.0.1:1")
        .service("Example")
        .waits(new CopyOnWriteArrayList<Duration>()::add);
  }

  @Test
  void aShortAnswerToACallThatCanBeRepeatedIsSaidInWords() {
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/file")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> {
                assertThat(e.kind()).isEqualTo(CallFailed.Kind.NO_ANSWER);
                assertThat(e.getMessage())
                    .startsWith(
                        "The answer from Example ended after 3.5 MB of the 5.0 MB it announced.");
              });
    }
  }

  @Test
  void aShortAnswerToACallThatMayHaveBeenCarriedOutSaysSo() {
    try (KitHttp http = client().build()) {
      assertThatThrownBy(() -> http.send(KitRequest.post("/write")))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> {
                assertThat(e.mayHaveBeenCarriedOut()).isTrue();
                assertThat(e.getMessage())
                    .contains(
                        "its answer could not be read (the answer ended after 3.5 MB of the 5.0 MB"
                            + " it announced); check before sending it again");
              });
    }
  }
}
