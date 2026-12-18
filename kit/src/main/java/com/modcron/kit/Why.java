// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

/**
 * What went wrong, in words, for a message a user reads. Many exceptions (a closed connection, a
 * reset, a cancelled call) carry no message; "null" is never shown: what happened is said by the
 * kind of exception instead. Shared by the plugins that use the kit.
 */
public final class Why {
  private Why() {}

  /**
   * The exception's own message, else its cause's, else what its kind means in plain terms (never the name of a Java class).
   * Guaranteed: never null, never blank, never the text "null", and never just a class name for a
   * wrapper that has no message of its own (its text is its cause's {@code toString()}); the kind
   * is that of the innermost cause. At most 8 causes are followed, so a cycle ends.
   */
  public static String of(Throwable e) {
    int depth = 0;
    for (Throwable t = e; t != null && depth < 8; t = t.getCause(), depth++) {
      String m = t.getMessage();
      // new X(cause) takes cause.toString() as its message: that says nothing of its own
      boolean borrowed = t.getCause() != null && m != null && m.equals(t.getCause().toString());
      // the JDK's own words for these say little or are raw ("Connection refused (connect failed)",
      // or just a host name): say what happened
      if (t instanceof java.net.ConnectException) return "the connection was refused";
      // the JDK client's words for a connection closed before any answer came
      // Said inside the message it came in, so a plugin's own words in front of it stay ("The call to
      // X failed: the connection was closed before it answered"); plugins that tell an outage from
      // another trouble by how a message starts keep working.
      if (m != null && m.contains("HTTP/1.1 header parser received no bytes"))
        return m.strip().replace("HTTP/1.1 header parser received no bytes", "the connection was closed before it answered");
      if (m != null && m.contains("received no bytes")) return "the connection was closed before it answered";
      if (t instanceof java.net.NoRouteToHostException) return "there is no route to the host";
      if (t instanceof java.net.UnknownHostException && m != null && !m.isBlank() && !m.equals("null"))
        return "the name " + m.strip() + " did not resolve";
      if (m != null && !m.isBlank() && !m.equals("null") && !borrowed) return m.strip();
    }
    return kind(deepest(e));
  }

  /**
   * As {@link #of}, for words that go inside brackets: no full stop at the end, so a sentence
   * ("Could not connect to x: refused.") does not read "…refused.)".
   */
  public static String inBrackets(Throwable e) {
    String w = of(e);
    while (w.endsWith(".") && !w.endsWith("..")) w = w.substring(0, w.length() - 1).strip();
    return w;
  }

  /** The innermost cause (at most 8 hops), where a wrapper such as ExecutionException says nothing. */
  private static Throwable deepest(Throwable e) {
    Throwable t = e;
    for (int i = 0; i < 8 && t.getCause() != null && t.getCause() != t; i++) t = t.getCause();
    return t;
  }

  private static String kind(Throwable e) {
    if (e instanceof java.net.UnknownHostException) return "the name did not resolve";
    if (e instanceof java.net.http.HttpTimeoutException
        || e instanceof java.net.SocketTimeoutException
        || e instanceof java.util.concurrent.TimeoutException) return "the time ran out";
    if (e instanceof javax.net.ssl.SSLException) return "the secure connection failed";
    if (e instanceof java.io.EOFException
        || e instanceof java.nio.channels.ClosedChannelException
        || e instanceof java.net.SocketException) return "the connection was closed";
    if (e instanceof java.io.UncheckedIOException || e instanceof java.io.IOException)
      return "an input or output error";
    if (e instanceof InterruptedException || e instanceof java.util.concurrent.CancellationException)
      return "it was interrupted";
    if (e instanceof OutOfMemoryError) return "the server ran short of memory";
    return "an unexpected error"; // never the class's name: a person cannot use it
  }
}
