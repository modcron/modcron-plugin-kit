// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.Test;

/** Words for a failure: the exception's message, else its cause's, else its kind; never "null". */
class WhyTest {
  @Test
  void aMessageIsUsedAsItIs() {
    assertThat(Why.of(new IOException("broken pipe"))).isEqualTo("broken pipe");
  }

  @Test
  void aMissingOrBlankOrNullTextMessageFallsBackToTheCauseThenTheKind() {
    assertThat(Why.of(new IOException((String) null))).isEqualTo("an input or output error");
    assertThat(Why.of(new IOException("  "))).isEqualTo("an input or output error");
    assertThat(Why.of(new IOException("null"))).isEqualTo("an input or output error");
    assertThat(Why.of(new IOException(null, new IllegalStateException("the pool is closed"))))
        .isEqualTo("the pool is closed");
  }

  @Test
  void theKindIsSaidInPlainTerms() {
    assertThat(Why.of(new ConnectException())).isEqualTo("the connection was refused");
    assertThat(Why.of(new UnknownHostException())).isEqualTo("the name did not resolve");
    assertThat(Why.of(new HttpTimeoutException(null))).isEqualTo("the time ran out");
    assertThat(Why.of(new SSLHandshakeException(null))).isEqualTo("the secure connection failed");
    assertThat(Why.of(new EOFException())).isEqualTo("the connection was closed");
    assertThat(Why.of(new SocketException())).isEqualTo("the connection was closed");
    assertThat(Why.of(new InterruptedException())).isEqualTo("it was interrupted");
    assertThat(Why.of(new IllegalStateException())).isEqualTo("an unexpected error");
  }

  @Test
  void aRawConnectionMessageIsSaidInPlainTermsAndNoClassNameEverShows() {
    assertThat(Why.of(new ConnectException("Connection refused (connect failed)")))
        .isEqualTo("the connection was refused");
    assertThat(Why.of(new UnknownHostException("api.example.com")))
        .isEqualTo("the name api.example.com did not resolve");
    assertThat(Why.of(new java.net.NoRouteToHostException("No route to host")))
        .isEqualTo("there is no route to the host");
    for (Throwable t :
        new Throwable[] {
          new IllegalStateException(), new IOException(new ConnectException()), new Error()
        }) {
      assertThat(Why.of(t)).doesNotContain("Exception").doesNotContain("Error (");
    }
  }

  @Test
  void theJdkClientsWordsForAConnectionClosedBeforeAnAnswerAreSaidPlainly() {
    assertThat(Why.of(new IOException("HTTP/1.1 header parser received no bytes")))
        .isEqualTo("the connection was closed before it answered");
  }

  @Test
  void aPluginsOwnWordsInFrontOfTheJdkClientsWordsStay() {
    assertThat(Why.of(new IOException("The call to X failed: HTTP/1.1 header parser received no bytes")))
        .isEqualTo("The call to X failed: the connection was closed before it answered");
  }

  @Test
  void wordsInBracketsHaveNoFullStopAtTheEnd() {
    assertThat(Why.inBrackets(new IOException("Could not connect to x:21: refused."))).isEqualTo("Could not connect to x:21: refused");
    assertThat(Why.inBrackets(new IOException("nothing here"))).isEqualTo("nothing here");
    assertThat(Why.inBrackets(new IOException("and so on..."))).isEqualTo("and so on...");
  }

  @Test
  void noKindEverReadsAsNull() {
    for (Throwable t :
        new Throwable[] {new RuntimeException(), new Error(), new IOException(), new NullPointerException()}) {
      assertThat(Why.of(t)).isNotBlank().doesNotContain("null");
    }
  }

  @Test
  void aWrapperWithoutAMessageTakesTheKindOfTheInnermostCause() {
    var wrapped =
        new java.util.concurrent.ExecutionException(
            new java.util.concurrent.CompletionException(new ConnectException()));
    assertThat(Why.of(wrapped)).isEqualTo("the connection was refused");
  }

  @Test
  void aCycleOfCausesEnds() {
    var a = new RuntimeException();
    var b = new RuntimeException(a);
    a.initCause(b);
    assertThat(Why.of(a)).startsWith("an unexpected error");
  }
}
