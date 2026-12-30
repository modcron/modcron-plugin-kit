// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A stand-in for a service that sends large files slowly, with no length: at most so many megabytes
 * a second on each connection (time lost while the reader does not read is not made up). {@code /f3}
 * begins three times the stagger after it was asked for. It may drop a connection whose reader has
 * taken nothing for a while, as many services do.
 */
final class SlowDownloads implements AutoCloseable {
  private static final int PIECE = 64 * 1024;

  private final ServerSocket server;
  private final Set<Socket> open = ConcurrentHashMap.newKeySet();
  private final AtomicInteger dropped = new AtomicInteger();
  private final long bytes;
  private final long nanosPerPiece;
  private final long staggerMillis;
  private final long dropAfterNanos;

  /** {@code dropAfterSeconds}: 0 never drops. */
  SlowDownloads(int megabytes, int megabytesPerSecond, long staggerMillis, int dropAfterSeconds)
      throws IOException {
    this.bytes = (long) megabytes << 20;
    this.nanosPerPiece = 1_000_000_000L * PIECE / ((long) megabytesPerSecond << 20);
    this.staggerMillis = staggerMillis;
    this.dropAfterNanos = dropAfterSeconds * 1_000_000_000L;
    this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    Thread.ofVirtual().start(this::accept);
  }

  String base() {
    return "http://127.0.0.1:" + server.getLocalPort();
  }

  /** The connections dropped because nobody read from them. */
  int dropped() {
    return dropped.get();
  }

  private void accept() {
    while (!server.isClosed()) {
      try {
        Socket s = server.accept();
        open.add(s);
        Thread.ofVirtual().start(() -> serve(s));
      } catch (IOException e) {
        // closed
      }
    }
  }

  private void serve(Socket s) {
    long[] blockedSince = {0}; // guarded by itself; 0: not writing
    Thread watch = dropAfterNanos == 0 ? null : Thread.ofVirtual().start(() -> watch(s, blockedSince));
    try (s) {
      s.setSendBufferSize(PIECE); // so a reader that stops is noticed soon
      BufferedReader in =
          new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
      String request = in.readLine();
      for (String line = request; line != null && !line.isEmpty(); ) {
        line = in.readLine();
      }
      if (request == null) {
        return;
      }
      Thread.sleep(staggerMillis * Long.parseLong(request.replaceAll("^[A-Z]+ /f(\\d+) .*$", "$1")));
      OutputStream out = s.getOutputStream();
      out.write(
          "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
              .getBytes(StandardCharsets.ISO_8859_1));
      byte[] chunk = new byte[PIECE + 9];
      java.util.Arrays.fill(chunk, (byte) 'x');
      System.arraycopy("10000\r\n".getBytes(StandardCharsets.ISO_8859_1), 0, chunk, 0, 7);
      chunk[PIECE + 7] = '\r';
      chunk[PIECE + 8] = '\n';
      for (long at = 0; at < bytes; at += PIECE) {
        long began = System.nanoTime();
        mark(blockedSince, began);
        out.write(chunk);
        mark(blockedSince, 0);
        long left = nanosPerPiece - (System.nanoTime() - began);
        if (left > 0) {
          Thread.sleep(left / 1_000_000, (int) (left % 1_000_000));
        }
      }
      out.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
    } catch (IOException | InterruptedException e) {
      // the reader went away, or the connection was dropped
    } finally {
      open.remove(s);
      if (watch != null) {
        watch.interrupt();
      }
    }
  }

  private static void mark(long[] blockedSince, long at) {
    synchronized (blockedSince) {
      blockedSince[0] = at;
    }
  }

  private void watch(Socket s, long[] blockedSince) {
    try {
      while (true) {
        Thread.sleep(100);
        long since;
        synchronized (blockedSince) {
          since = blockedSince[0];
        }
        if (since != 0 && System.nanoTime() - since > dropAfterNanos) {
          dropped.incrementAndGet();
          s.setSoLinger(true, 0); // a reset, not an orderly end
          s.close();
          return;
        }
      }
    } catch (IOException | InterruptedException e) {
      // the answer has been sent
    }
  }

  @Override
  public void close() throws IOException {
    server.close();
    for (Socket s : open) {
      s.close();
    }
  }
}
