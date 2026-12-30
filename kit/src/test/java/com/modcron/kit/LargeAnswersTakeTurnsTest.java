// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.StandIn.Reply;
import com.modcron.node.Attachment;
import com.modcron.node.MemoryLease;
import com.modcron.node.NodeMemory;
import com.modcron.node.Overloaded;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Several large answers with no length at once, larger than the working memory's share: two of them
 * used to swap the one large reservation at every step, each growing while the other waited with all
 * it had read counted by nobody, until the server ran out of memory.
 */
// a wait that does not end is a failure, not a hanging build; on a thread of its own, as a loop that
// waits for another thread cannot be interrupted
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class LargeAnswersTakeTurnsTest {
  private static final long MB = 1024 * 1024;

  private StandIn service;

  @BeforeEach
  void start() throws Exception {
    service = new StandIn();
    // the path says the megabytes: /5/any
    service.handler(a -> Reply.chunked(Long.parseLong(a.path().split("/")[1]) * MB));
  }

  @AfterEach
  void stop() {
    service.close();
  }

  /** Reads an answer of this many megabytes on a thread of its own; its size, or what it threw. */
  private CompletableFuture<Long> read(Room room, int megabytes, String name) {
    CompletableFuture<Long> size = new CompletableFuture<>();
    Thread.ofVirtual()
        .start(
            () -> {
              long read;
              try (KitHttp http =
                      KitHttp.builder(HttpClient.newBuilder(), service.base())
                          .service("Example")
                          .memory(room)
                          .build();
                  KitAnswer a = http.send(KitRequest.get("/" + megabytes + "/" + name))) {
                read = a.size();
              } catch (Throwable e) {
                size.completeExceptionally(e);
                return;
              }
              size.complete(read); // only once its memory is back
            });
    return size;
  }

  @Test
  void aReaderGivenItsMemoryAloneKeepsItUntilTheAnswerIsRead() throws Exception {
    Room room = new Room(MB);
    MemoryLease other = room.reserve(MB / 2); // so it has to wait, and is then given its memory alone
    CompletableFuture<Long> size = read(room, 6, "a");
    room.awaitWaiting(1);
    other.close();
    assertThat(size.get(30, TimeUnit.SECONDS)).isEqualTo(6 * MB);
    assertThat(room.givenAlone()).as("reservations past the share, one for the whole read").isEqualTo(1);
    assertThat(room.held()).isZero();
  }

  @Test
  void whileOneWaitsForItsTurnAnotherStopsReadingInsteadOfFillingTheShareAgain() throws Exception {
    Room room = new Room(8 * MB);
    MemoryLease other = room.reserve(MB); // so nothing is given alone yet
    CompletableFuture<Long> first = read(room, 10, "first");
    room.awaitWaiting(1);
    CompletableFuture<Long> second = read(room, 6, "second");
    room.gaveBack(2).get(30, TimeUnit.SECONDS);
    assertThat(room.gaveBack().getFirst()).as("the first read until the share was full").isGreaterThan(6 * MB);
    assertThat(room.gaveBack().get(1))
        .as("what the second had read, counted by nobody while it waits")
        .isLessThanOrEqualTo(MB + 2 * KitHttp.CHUNK);
    other.close();
    assertThat(first.get(30, TimeUnit.SECONDS)).isEqualTo(10 * MB);
    assertThat(second.get(30, TimeUnit.SECONDS)).isEqualTo(6 * MB);
    assertThat(room.most())
        .as("the first, with the turn, holds its pieces and their join, and counts what the second had read")
        .isGreaterThanOrEqualTo(2 * 10 * MB + MB);
    assertThat(room.held()).isZero();
  }

  @Test
  void anAnswerThatBeginsWhileAnotherHoldsAllTheRoomWaitsForIt() throws Exception {
    Room room = new Room(MB);
    MemoryLease other = room.reserve(MB);
    CompletableFuture<Long> size = read(room, 3, "late");
    CompletableFuture.anyOf(size, room.waiting(1)).get(30, TimeUnit.SECONDS);
    other.close();
    assertThat(size.get(30, TimeUnit.SECONDS)).isEqualTo(3 * MB);
    assertThat(room.held()).isZero();
  }

  @Test
  void anAnswerLargerThanHalfTheHeapIsRefusedForGoodAsSoonAsThatShows() throws Exception {
    Room room = new Room(MB);
    try (KitHttp http =
        KitHttp.builder(HttpClient.newBuilder(), service.base())
            .service("Example")
            .memory(room)
            .heap(8 * MB)
            .build()) {
      assertThatThrownBy(() -> http.send(KitRequest.get("/6/a")))
          .isInstanceOf(Overloaded.class)
          .hasMessage( // the sizes are this test's own
              "The answer from Example can never fit in this server's memory: 4.1 MB of it has been"
                  + " read, and reading it whole takes twice its size, more than this server can"
                  + " ever give one node (the server's memory is 8.0 MB, and the server needs part"
                  + " of that itself). Ask for a smaller answer, or give the server more memory (with the image: MODCRON_HEAP; without it:"
                  + " -Xmx).")
          .satisfies(e -> assertThat(NoRoom.never((Overloaded) e)).isEqualTo(tellsNever()))
          .satisfies(
              e ->
                  assertThat(NoRoom.advice((Overloaded) e))
                      .startsWith(tellsNever() ? "Ask for a smaller answer" : ""));
    }
    assertThat(room.most()).as("refused before it held more").isLessThan(5 * MB);
    assertThat(room.held()).isZero();
  }

  private static boolean tellsNever() {
    return Arrays.stream(Overloaded.class.getMethods()).anyMatch(m -> m.getName().equals("never"));
  }

  /**
   * One wait is bounded by the call's time limit, and starts again only while the reader ahead
   * reads on: a slow answer ahead costs a waiting one nothing, a stalled one ends the wait.
   */
  @Test
  void aWaitStartsAgainWhileTheAnswerAheadIsReadOnAndEndsWhenItStalls() throws Exception {
    Duration limit = Duration.ofMillis(20);
    Endless answer = new Endless();
    AnswerMemory ahead = memoryOf(new Room(MB), answer, limit, Duration.ofDays(1));
    ahead.begin(KitHttp.CHUNK);
    readTo(ahead, answer, MB + KitHttp.CHUNK); // past the share: it has the turn
    AtomicInteger asks = new AtomicInteger();
    NodeMemory full = full(asks, () -> {
      if (asks.get() <= 2) {
        readTo(ahead, answer, answer.total() + KitHttp.CHUNK);
      }
    });
    assertThatThrownBy(() -> AnswerMemory.reserve(full, MB, limit, "Example", null, false))
        .isInstanceOf(Overloaded.class)
        .hasMessageStartingWith("The answer from Example waited for another large answer to be read")
        .hasMessageEndingWith("No room now");
    assertThat(asks).as("two waits while it read on, a third while it stalled").hasValue(3);

    AtomicInteger alone = new AtomicInteger();
    assertThatThrownBy(() -> AnswerMemory.reserve(full(alone, () -> {}), MB, limit, "Example", null, false))
        .hasMessage("No room now");
    assertThat(alone).as("nobody read on").hasValue(1);
    ahead.lease[0].close();
  }

  /** A service may drop a connection nobody reads from, so a waiting answer is read on, but not far. */
  @Test
  void aWaitingAnswerIsReadOnSlowlyUpToABound() throws Exception {
    Endless answer = new Endless();
    List<Long> told = new ArrayList<>();
    try (ReadOn on = new ReadOn(answer, Duration.ofMillis(1), 3 * KitHttp.CHUNK, told::add)) {
      on.thread.join(30_000);
      assertThat(on.thread.isAlive()).as("it ends by itself").isFalse();
      on.finish();
    }
    assertThat(told).containsExactly(1L * KitHttp.CHUNK, 2L * KitHttp.CHUNK, 3L * KitHttp.CHUNK);
    assertThat(answer.total()).isEqualTo(3L * KitHttp.CHUNK);
  }

  /** One piece at a time did not always make the service send on before it dropped the connection. */
  @Test
  void aWaitingAnswerIsReadOnByMoreThanOnePieceAtATime() throws Exception {
    Endless answer = new Endless();
    List<Long> told = new ArrayList<>();
    try (ReadOn on = new ReadOn(answer, Duration.ofDays(1), ReadOn.MOST, told::add)) {
      on.readSome();
    }
    assertThat(told).containsExactly(1L * KitHttp.CHUNK, 2L * KitHttp.CHUNK);
  }

  @Test
  void whatAWaitingAnswerIsReadOnByIsCountedByTheOneThatHasTheTurn() throws Exception {
    Room room = new Room(MB);
    Duration limit = Duration.ofSeconds(30);
    Endless ahead = new Endless();
    Endless behind = new Endless();
    AnswerMemory first = memoryOf(room, ahead, limit, Duration.ofDays(1));
    AnswerMemory second = memoryOf(room, behind, limit, Duration.ofMillis(1));
    first.begin(KitHttp.CHUNK);
    readTo(first, ahead, 2 * MB);
    CompletableFuture<Void> waits = new CompletableFuture<>();
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                second.begin(KitHttp.CHUNK);
                waits.complete(null);
              } catch (Throwable e) {
                waits.completeExceptionally(e);
              }
            });
    behind.reached.get(30, TimeUnit.SECONDS); // MOST: it reads on no further
    long before = room.held();
    readTo(first, ahead, ahead.total() + KitHttp.CHUNK);
    assertThat(room.held() - before).isGreaterThanOrEqualTo(ReadOn.MOST - KitHttp.CHUNK);
    first.lease[0].close();
    waits.get(30, TimeUnit.SECONDS);
    assertThat(behind.total()).isEqualTo(ReadOn.MOST);
    second.lease[0].close();
    assertThat(room.held()).isZero();
  }

  @Test
  void aConnectionLostWhileItsAnswerWaitsIsSaidAsThat() {
    Room room = new Room(MB);
    MemoryLease other = room.reserve(MB);
    ReadOn.Pieces lost =
        new ReadOn.Pieces() {
          @Override
          public void next() throws IOException {
            throw new IOException("closed");
          }

          @Override
          public long total() {
            return 0;
          }

          @Override
          public boolean ended() {
            return false;
          }
        };
    AnswerMemory memory = memoryOf(room, lost, Duration.ofMillis(500), Duration.ofMillis(1));
    assertThatThrownBy(() -> memory.begin(KitHttp.CHUNK))
        .isInstanceOf(IOException.class)
        .hasMessage("closed");
    other.close();
    assertThat(room.held()).isZero();
  }

  /** Other nodes would get no working memory until the whole line had been read. */
  @Test
  void aSmallRequestThatWaitsIsGivenMemoryBeforeTheNextLargeAnswer() throws Exception {
    Room room = new Room(4 * MB);
    Endless ahead = new Endless();
    Endless behind = new Endless();
    AnswerMemory first = memoryOf(room, ahead, Duration.ofSeconds(30), Duration.ofDays(1));
    AnswerMemory second = memoryOf(room, behind, Duration.ofSeconds(30), Duration.ofDays(1));
    first.begin(KitHttp.CHUNK);
    second.begin(KitHttp.CHUNK);
    CompletableFuture<Long> firstRead = new CompletableFuture<>();
    CompletableFuture<Long> next = new CompletableFuture<>();
    // the second holds a little of the share, so the first has to wait for its turn
    Thread.ofVirtual().start(() -> timed(firstRead, () -> readTo(first, ahead, 5 * MB)));
    room.awaitWaiting(1);
    // and the second then stands in line behind it
    Thread.ofVirtual().start(() -> timed(next, () -> readTo(second, behind, 2 * MB)));
    firstRead.get(30, TimeUnit.SECONDS);
    CompletableFuture<Long> small = new CompletableFuture<>();
    Thread.ofVirtual()
        .start(
            () -> {
              MemoryLease lease = room.reserve(MB / 2, Duration.ofSeconds(30));
              small.complete(System.nanoTime());
              lease.close();
            });
    room.awaitWaiting(2);
    first.lease[0].close();
    assertThat(small.get(30, TimeUnit.SECONDS)).isLessThan(next.get(30, TimeUnit.SECONDS));
    second.lease[0].close();
    assertThat(room.held()).isZero();
  }

  private static void timed(CompletableFuture<Long> done, Runnable work) {
    try {
      work.run();
      done.complete(System.nanoTime());
    } catch (Throwable e) {
      done.completeExceptionally(e);
    }
  }

  @Test
  void theNextTurnBeginsOnlyAfterTheOneBeforeItsMemoryIsBackAndAPause() {
    AtomicLong now = new AtomicLong();
    Turns turns = new Turns(now::get);
    Object first = new Object();
    turns.took(first);
    now.set(1_000);
    assertThat(turns.left(null)).as("while the first has the turn").isPositive();
    turns.ended(new Object()); // of another: changes nothing
    assertThat(turns.left(null)).isPositive();
    turns.ended(first);
    assertThat(turns.left(null)).as("a part of the turn's length").isEqualTo(1_000 / Turns.PAUSE);
    now.addAndGet(1_000 / Turns.PAUSE);
    assertThat(turns.left(null)).isZero();
  }

  @Test
  void aTurnThatIsNeverEndedHoldsTheLineUpForOneTimeLimitOnly() throws Exception {
    Turns turns = new Turns(System::nanoTime);
    turns.took(new Object());
    Object next = new Object();
    assertThat(turns.await(next, Duration.ofMillis(50), () -> false)).as("another had it").isTrue();
    turns.ended(next);
    assertThat(turns.await(new Object(), Duration.ofSeconds(30), () -> false)).isFalse();
  }

  /** A stop interrupts the thread: the wait in line ends at once, and leaves the line free. */
  @Test
  void aStopEndsTheWaitForTheTurnAtOnce() throws Exception {
    Room room = new Room(4 * MB);
    Endless answer = new Endless();
    AnswerMemory first = memoryOf(room, answer, Duration.ofSeconds(30), Duration.ofDays(1));
    CompletableFuture<Throwable> ended = new CompletableFuture<>();
    try (KitHttp http =
        KitHttp.builder(HttpClient.newBuilder(), service.base())
            .service("Example")
            .memory(room)
            .timeout(Duration.ofSeconds(60))
            .build()) {
      MemoryLease other = room.reserve(MB);
      Thread reader =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try (KitAnswer a = http.send(KitRequest.post("/9/a"))) {
                      ended.complete(null);
                    } catch (Throwable e) {
                      ended.complete(e);
                    }
                  });
      room.awaitWaiting(1); // at the head of the line, asking for its memory
      CompletableFuture<Throwable> second = new CompletableFuture<>();
      Thread behind =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try (KitAnswer a = http.send(KitRequest.post("/9/b"))) {
                      second.complete(null);
                    } catch (Throwable e) {
                      second.complete(e);
                    }
                  });
      room.gaveBack(2).get(30, TimeUnit.SECONDS); // it stands in line behind the first
      behind.interrupt();
      assertThat(second.get(10, TimeUnit.SECONDS))
          .isInstanceOfSatisfying(
              CallFailed.class,
              e -> {
                assertThat(e.kind()).isEqualTo(CallFailed.Kind.STOPPED);
                assertThat(e.mayHaveBeenCarriedOut()).isTrue();
              });
      other.close();
      assertThat(ended.get(30, TimeUnit.SECONDS)).as("the one ahead is read all the same").isNull();
      reader.join();
    }
    first.begin(KitHttp.CHUNK);
    readTo(first, answer, 5 * MB); // the line is free
    first.lease[0].close();
    assertThat(room.held()).isZero();
  }

  /**
   * An answer whose next piece is under way until the thread that wants to go on waits for it, by
   * then or never: both reading at once would mix up the stream.
   */
  private static final class SlowPiece implements ReadOn.Pieces {
    private final Thread caller = Thread.currentThread();
    private final Runnable underWay;
    final AtomicInteger inFlight = new AtomicInteger();
    private volatile boolean begun;
    private volatile long total;

    SlowPiece(Runnable underWay) {
      this.underWay = underWay;
    }

    void awaitBegun() {
      long end = System.nanoTime() + 10_000_000_000L;
      while (!begun) {
        assertThat(System.nanoTime()).as("a piece is begun within 10 s").isLessThan(end);
        Thread.onSpinWait(); // not a wait: the piece looks for one
      }
    }

    @Override
    public void next() {
      inFlight.incrementAndGet();
      begun = true;
      underWay.run();
      long end = System.nanoTime() + 10_000_000_000L;
      while (caller.getState() != Thread.State.WAITING && System.nanoTime() < end) {
        Thread.onSpinWait();
      }
      total = total + KitHttp.CHUNK;
      inFlight.decrementAndGet();
    }

    @Override
    public long total() {
      return total;
    }

    @Override
    public boolean ended() {
      return false;
    }
  }

  @Test
  void whoeverEndsTheReadingOnGoesOnOnlyOnceThePieceUnderWayIsRead() throws Exception {
    SlowPiece answer = new SlowPiece(() -> {});
    try (ReadOn on = new ReadOn(answer, Duration.ZERO, KitHttp.CHUNK, read -> {})) {
      answer.awaitBegun();
      on.finish();
      assertThat(answer.inFlight).as("pieces being read").hasValue(0);
      assertThat(on.thread.isAlive()).isFalse();
    }
  }

  @Test
  void aReaderThatIsGivenItsMemoryGoesOnOnlyOnceThePieceUnderWayIsRead() throws Exception {
    Room room = new Room(MB);
    MemoryLease other = room.reserve(MB);
    SlowPiece answer = new SlowPiece(other::close); // its memory comes while a piece is read
    AnswerMemory memory = memoryOf(room, answer, Duration.ofSeconds(30), Duration.ZERO);
    memory.begin(KitHttp.CHUNK);
    assertThat(answer.inFlight).as("pieces being read").hasValue(0);
    memory.lease[0].close();
    assertThat(room.held()).isZero();
  }

  /** Else the next one would wait a whole time limit for a reader that has gone. */
  @Test
  void aReaderRefusedOnceItsTurnHasComeLeavesTheTurnToTheNext() throws Exception {
    Room room = new Room(4 * MB);
    MemoryLease other = room.reserve(MB); // so nothing is given alone
    Endless answer = new Endless();
    AnswerMemory refused = memoryOf(room, answer, Duration.ofMillis(50), Duration.ofDays(1));
    refused.begin(KitHttp.CHUNK);
    assertThatThrownBy(
            () -> {
              while (true) {
                answer.next();
                refused.read();
              }
            })
        .isInstanceOf(Overloaded.class);
    other.close();
    assertThat(room.held()).isZero();
    Object next = new Object();
    assertThat(Turns.OF_PLUGIN.await(next, Duration.ofSeconds(30), () -> false))
        .as("another had the turn")
        .isFalse();
    Turns.OF_PLUGIN.ended(next);
  }

  @Test
  void anAnswerThatWaitsTwiceIsReadOnUpToTheOneBoundInAll() {
    Room room = new Room(MB);
    MemoryLease little = room.reserve(KitHttp.CHUNK); // so it waits again, for its turn
    MemoryLease other = room.reserve(MB - KitHttp.CHUNK);
    Endless answer = new Endless();
    answer.reached.thenRun(other::close); // the first wait ends once it has read on as far as it may
    AnswerMemory memory = memoryOf(room, answer, Duration.ofMillis(300), Duration.ZERO);
    assertThatThrownBy(() -> memory.begin(KitHttp.CHUNK)).isInstanceOf(Overloaded.class);
    assertThat(room.waits()).as("for its first piece, and for its turn").isEqualTo(2);
    assertThat(answer.total()).isEqualTo(ReadOn.MOST);
    little.close();
    assertThat(room.held()).isZero();
  }

  @Test
  void theJoinCountsWhatTheWaitingOnesHaveReadSinceTheLastPiece() throws Exception {
    Room room = new Room(MB);
    Endless ahead = new Endless();
    Semaphore pieces = new Semaphore(0);
    Endless behind = new Endless(pieces);
    AnswerMemory first = memoryOf(room, ahead, Duration.ofSeconds(30), Duration.ofDays(1));
    AnswerMemory second = memoryOf(room, behind, Duration.ofSeconds(30), Duration.ZERO);
    first.begin(KitHttp.CHUNK);
    readTo(first, ahead, 2 * MB);
    CompletableFuture<Void> given = new CompletableFuture<>();
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                second.begin(KitHttp.CHUNK);
                given.complete(null);
              } catch (Throwable e) {
                given.completeExceptionally(e);
              }
            });
    room.awaitWaiting(1);
    pieces.release(1_000);
    behind.reached.get(30, TimeUnit.SECONDS);
    first.join();
    assertThat(room.held())
        .as("the first's pieces, their join, and what the second has read")
        .isGreaterThanOrEqualTo(2 * 2 * MB + ReadOn.MOST - KitHttp.CHUNK);
    first.lease[0].close();
    given.get(30, TimeUnit.SECONDS);
    second.lease[0].close();
    assertThat(room.held()).isZero();
  }

  /** It may fit later, so it is not said to be too large for good. */
  @Test
  void anAnswerThatDoesNotFitBesideTheWaitingOnesSaysThatItDoesNotNow() throws Exception {
    Room room = new Room(MB);
    room.heap(3 * MB);
    Endless ahead = new Endless();
    Semaphore pieces = new Semaphore((int) (MB / KitHttp.CHUNK));
    Endless behind = new Endless(pieces, MB);
    AnswerMemory first = memoryOf(room, ahead, Duration.ofMillis(50), Duration.ofDays(1));
    AnswerMemory second = memoryOf(room, behind, Duration.ofSeconds(30), Duration.ZERO);
    first.begin(KitHttp.CHUNK);
    readTo(first, ahead, 2 * MB);
    CompletableFuture<Void> given = new CompletableFuture<>();
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                second.begin(KitHttp.CHUNK);
                given.complete(null);
              } catch (Throwable e) {
                given.completeExceptionally(e);
              }
            });
    try {
      room.awaitWaiting(1);
      behind.reached.get(30, TimeUnit.SECONDS); // all but its last piece are told by then
      assertThatThrownBy(first::join)
          .isInstanceOf(Overloaded.class)
          .hasMessageMatching( // the sizes are this test's own
              "The answer from Ahead does not fit in the working memory now: 2\\.0 MB of it has been"
                  + " read, and other large answers that wait for their turn hold [0-9.]+ [KM]B\\. Try"
                  + " again when they have been read, or give the server more memory \\(with the image:"
                  + " MODCRON_HEAP; without it: -Xmx\\)\\.")
          .satisfies(e -> assertThat(NoRoom.never((Overloaded) e)).isFalse());
    } finally { // else the next test would count the one that waits
      room.heap(Long.MAX_VALUE);
      first.lease[0].close();
      pieces.release(1_000);
      given.handle((ok, failed) -> null).get(40, TimeUnit.SECONDS);
    }
    given.get();
    second.lease[0].close();
    assertThat(room.held()).isZero();
  }

  private static AnswerMemory memoryOf(
      Room room, ReadOn.Pieces pieces, Duration limit, Duration pace) {
    return new AnswerMemory(
        room, new MemoryLease[1], new long[1], limit, true, false, 1L << 40, "Ahead", pieces, pace,
        () -> {
          throw new IllegalStateException("stopped");
        });
  }

  private static void readTo(AnswerMemory memory, Endless answer, long bytes) {
    try {
      while (answer.total() < bytes) {
        answer.next();
        memory.read();
      }
    } catch (IOException | CallFailed e) {
      throw new IllegalStateException(e);
    }
  }

  /** An answer with no end, whose pieces are only counted. */
  private static final class Endless implements ReadOn.Pieces {
    final CompletableFuture<Void> reached = new CompletableFuture<>();
    private final Semaphore pieces;
    private final long until;
    private volatile long total;

    Endless() {
      this(null);
    }

    /** Each piece takes a permit. */
    Endless(Semaphore pieces) {
      this(pieces, ReadOn.MOST);
    }

    /** As above; {@code reached} is done once this many bytes are read. */
    Endless(Semaphore pieces, long until) {
      this.pieces = pieces;
      this.until = until;
    }

    @Override
    public void next() {
      if (pieces != null) {
        pieces.acquireUninterruptibly();
      }
      total = total + KitHttp.CHUNK;
    }

    @Override
    public long total() {
      if (total >= until) {
        reached.complete(null);
      }
      return total;
    }

    @Override
    public boolean ended() {
      return false;
    }
  }

  /** Working memory that never has room: each wait lasts its whole limit, {@code meanwhile} runs in it. */
  private static NodeMemory full(AtomicInteger asks, Runnable meanwhile) {
    return new NodeMemory() {
      @Override
      public MemoryLease reserve(long bytes) {
        throw new Overloaded("No room now");
      }

      @Override
      public MemoryLease reserve(long bytes, Duration wait) {
        asks.incrementAndGet();
        meanwhile.run();
        long end = System.nanoTime() + wait.toNanos();
        while (System.nanoTime() < end) {
          Thread.onSpinWait();
        }
        throw new Overloaded("No room now");
      }
    };
  }

  /**
   * Working memory by a server's rules: what fits in the share is given; more only alone, while
   * nothing else is held (a lease that grows counts as alone while it is the only one). Those who
   * wait are given it in turn.
   */
  static final class Room implements NodeMemory {
    private final long share;
    private long heap = Long.MAX_VALUE;
    private long held;
    private long most;
    private int givenAlone;
    private final java.util.ArrayDeque<Object> line = new java.util.ArrayDeque<>();
    private final Map<CompletableFuture<Void>, BooleanSupplier> awaited = new HashMap<>();
    private final List<Long> gaveBack = new ArrayList<>();
    private int waits;

    Room(long share) {
      this.share = share;
    }

    @Override
    public long share() {
      return share;
    }

    synchronized long held() {
      return held;
    }

    /** Not even one alone is given more than this. */
    synchronized void heap(long bytes) {
      heap = bytes;
      notifyAll();
    }

    /** The most held at once. */
    synchronized long most() {
      return most;
    }

    /** How many reservations (not growths) were given past the share. */
    synchronized int givenAlone() {
      return givenAlone;
    }

    /** How many waits have begun. */
    synchronized int waits() {
      return waits;
    }

    /** What each lease held as it was closed, in order. */
    synchronized List<Long> gaveBack() {
      return List.copyOf(gaveBack);
    }

    /** Done once this many waits have begun. */
    synchronized CompletableFuture<Void> waiting(int count) {
      return when(() -> waits >= count);
    }

    /** Done once this many leases have been closed. */
    synchronized CompletableFuture<Void> gaveBack(int count) {
      return when(() -> gaveBack.size() >= count);
    }

    private CompletableFuture<Void> when(BooleanSupplier so) {
      CompletableFuture<Void> f = new CompletableFuture<>();
      awaited.put(f, so);
      look();
      return f;
    }

    private void look() {
      awaited.forEach(
          (f, so) -> {
            if (so.getAsBoolean()) {
              f.complete(null);
            }
          });
    }

    void awaitWaiting(int count) throws Exception {
      waiting(count).get(30, TimeUnit.SECONDS);
    }

    private synchronized boolean take(long mine, long bytes) {
      if (held + bytes > share && held > mine || held + bytes > heap) {
        return false;
      }
      held += bytes;
      most = Math.max(most, held);
      return true;
    }

    private Overloaded refused(long bytes) {
      return new Overloaded("No working memory for " + bytes + " bytes now");
    }

    private synchronized void awaitRoom(long mine, long bytes, Duration wait) {
      long end = System.nanoTime() + wait.toNanos();
      waits++;
      look();
      Object me = new Object();
      line.add(me);
      try {
        while (line.peek() != me || !take(mine, bytes)) {
          long left = (end - System.nanoTime()) / 1_000_000;
          if (left <= 0) {
            throw refused(bytes);
          }
          wait(left);
        }
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      } finally {
        line.remove(me);
        notifyAll();
      }
    }

    @Override
    public MemoryLease reserve(long bytes) {
      if (!take(0, bytes)) {
        throw refused(bytes);
      }
      return lease(bytes);
    }

    @Override
    public MemoryLease reserve(long bytes, Duration wait) {
      awaitRoom(0, bytes, wait);
      return lease(bytes);
    }

    private synchronized MemoryLease lease(long bytes) {
      if (bytes > share) {
        givenAlone++;
      }
      long[] mine = {bytes};
      return new MemoryLease() {
        @Override
        public long bytes() {
          return mine[0];
        }

        @Override
        public void grow(long more) {
          if (!take(mine[0], more)) {
            throw refused(more);
          }
          mine[0] += more;
        }

        @Override
        public void grow(long more, Duration wait) {
          if (!take(mine[0], more)) {
            awaitRoom(mine[0], more, wait);
          }
          mine[0] += more;
        }

        @Override
        public Attachment attachment(String name, String type, byte[] b) {
          throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
          synchronized (Room.this) {
            gaveBack.add(mine[0]);
            look();
            held -= mine[0];
            mine[0] = 0;
            Room.this.notifyAll();
          }
        }
      };
    }
  }
}
