// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import com.modcron.node.AlreadyBeingTriggered;
import com.modcron.node.Attachment;
import com.modcron.node.Context;
import com.modcron.node.ContextFull;
import com.modcron.node.Message;
import com.modcron.node.NeedsSigningIn;
import com.modcron.node.NodeError;
import com.modcron.node.Overloaded;
import com.modcron.node.Registration;
import com.modcron.node.TriggerDisabled;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.node.Triggerable;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The skeleton of a trigger that asks a service for what is new, again and again, from a saved
 * place it keeps in node context. A plugin writes one {@link #poll}: one look at the service from a
 * place, returning a {@link Page} of items and the place after them. The kit does the rest:
 *
 * <ul>
 *   <li><b>The saved place</b> is written only after every item of its page was sent, so nothing is
 *       lost; an item sent whose place could not be saved yet (the trigger was disabled part-way,
 *       the flow was busy, the context full) is remembered by its key and not sent again when the
 *       page is read again, also across a stop and a start. The place is kept under {@link
 *       #PLACE_KEY}, the same in every version of the plugin; an older version's place is taken
 *       over through {@link #upgradePlace}.
 *   <li><b>Three kinds of trouble, told apart</b> ({@link Trouble}): an <i>outage</i> (the service
 *       is unreachable, throttling or answers 5xx) raises the alarm and keeps trying with a growing
 *       wait, and never fails; a <i>refused sign-in</i> (401, 403, or the server's "needs signing
 *       in") raises the alarm at once and fails the trigger only after {@value #GIVE_UP_AFTER}
 *       polls in a row; a trigger <i>stuck</i> (the same error at the same place) fails after
 *       {@value #GIVE_UP_AFTER} in a row. A <i>busy</i> server (no working memory, the flow backed
 *       up, the context full) raises the alarm and tries again next time, counting nothing. A service
 *       <i>not set up yet</i> (the poll throws {@link NotSetUp}) puts the node's own words in its
 *       status (no alarm), waits (at most {@link #MAX_NOT_SET_UP_WAIT}) and never fails.
 *   <li><b>Alarms</b> clear on the next poll that works.
 *   <li><b>Waits</b> grow 2, 4, 8 … s with jitter, at most {@link #MAX_OUTAGE_WAIT} in an outage
 *       and {@link #MAX_STUCK_WAIT} when stuck, never shorter than what the service asked for.
 *   <li><b>The first poll is at once</b>, on a thread of the trigger's own, after a server start, a
 *       deploy and an enable alike; the engine's ticks then follow, one interval after the start.
 *       In long-poll mode the polls of the loop run on a thread of the trigger's own too (see
 *       {@link #longPolls}).
 *       A plugin that extends this class needs to do nothing for it. A schedule made by hand has no tick
 *       due at once after an enable: a trigger that must run as soon as it starts runs once in its
 *       own {@code start()}, as this class does.
 *   <li><b>Disabled and stopped</b>: a disabled trigger is stopped (no ticks, no poll); enabling
 *       starts it anew from the saved place and polls at once. A stop ends a poll's waits at once
 *       and the poll between two pages.
 *   <li><b>Triggered by hand</b>: one poll now, under the same lock as the scheduled ones.
 * </ul>
 *
 * @param <C> the node's config
 */
public abstract class PollingTrigger<C extends Record> implements TriggerNode<C>, Triggerable<C> {
  /** Polls in a row before a refused sign-in or a stuck trigger is failed. */
  public static final int GIVE_UP_AFTER = 5;

  /** The longest wait between two polls in an outage. */
  public static final Duration MAX_OUTAGE_WAIT = Duration.ofMinutes(15);

  /** The longest wait between two polls while stuck. */
  public static final Duration MAX_STUCK_WAIT = Duration.ofMinutes(5);

  /** The most pages one poll reads before it leaves the rest to the next. */
  public static final int MAX_PAGES = 100;

  /**
   * In long-poll mode, the shortest time from the start of a poll that sent nothing to the start of
   * the next: a service that should hold the call open but answers "nothing new" at once is asked
   * at most once a second.
   */
  public static final Duration MIN_LONG_POLL_GAP = Duration.ofSeconds(1);

  /** Node context key of the saved place. */
  public static final String PLACE_KEY = "kit.place";

  /** Node context key of the items sent whose place is not saved yet ({place, keys}). */
  public static final String SENT_KEY = "kit.sent";

  /** The most keys of sent items remembered. */
  public static final int MAX_REMEMBERED = 10_000;

  /** What kind of trouble a failed poll had. */
  public enum Trouble {
    /** Unreachable, throttling or 5xx: alarm, keep trying with a growing wait, never fail. */
    OUTAGE,
    /** The sign-in was refused: alarm at once, fail after {@value #GIVE_UP_AFTER} in a row. */
    SIGN_IN,
    /** Anything else: fail after {@value #GIVE_UP_AFTER} in a row at one place with one error. */
    STUCK,
    /** The server is short of room (memory, a backed-up flow, full context): alarm, try again. */
    BUSY,
    /** The service is not set up yet ({@link NotSetUp}): the node's status says so, wait, never fail. */
    NOT_SET_UP
  }

  /** The longest wait between the looks of a trigger whose service is not set up yet. */
  public static final Duration MAX_NOT_SET_UP_WAIT = Duration.ofMinutes(1);

  /** Rounds begun and ended in this JVM: data only, for tests that wait for a poll to be over. */
  private static final AtomicLong ROUNDS_BEGUN = new AtomicLong();

  private static final AtomicLong ROUNDS_ENDED = new AtomicLong();

  private static final DateTimeFormatter HOUR_MINUTE =
      DateTimeFormatter.ofPattern("HH:mm 'UTC'").withZone(ZoneOffset.UTC);

  private volatile boolean stopped;
  private final CountDownLatch stopping = new CountDownLatch(1);
  private volatile Registration ticks;
  private volatile Thread polling;
  private final ReentrantLock pollLock = new ReentrantLock();

  /**
   * The longest a trigger by hand waits, in long-poll mode, for a poll whose service has answered
   * to send its items; then it is {@code AlreadyBeingTriggered}.
   */
  public static final Duration MAX_HAND_WAIT = Duration.ofMinutes(2);

  /** Long-poll mode, as {@link #longPolls} said at start. */
  private volatile boolean longPollMode;

  /** Triggers by hand under way or waiting (long-poll mode): the loop lets them go first. */
  private final java.util.concurrent.atomic.AtomicInteger handWanted =
      new java.util.concurrent.atomic.AtomicInteger();

  /**
   * Guards {@link #mayCancel} and {@link #cancelledForHand}: a trigger by hand interrupts the
   * polling thread only while its service has not answered, never once it sends its items.
   */
  private final Object handGuard = new Object();

  private boolean mayCancel;
  private boolean cancelledForHand;

  /** In long-poll mode: a loop of polls runs (or a tick is about to start one). */
  private final java.util.concurrent.atomic.AtomicBoolean looping =
      new java.util.concurrent.atomic.AtomicBoolean();

  /**
   * Held around started() and stopping(), so a stop that comes while start runs closes what it
   * made.
   */
  private final Object lifecycle = new Object();

  // Guarded by pollLock (and read by stop, which runs once the poll has ended or been interrupted).
  private Instant notBefore;
  private String lastFailure;
  private int sameInARow;
  private int stuckInARow;
  private int signInInARow;
  private int notSetUpTries;
  private Instant outageSince;
  private int outageTries;
  private String outageText;

  /** A place reached whose saving was refused (context full): the next poll goes on from it. */
  private volatile JsonNode unsaved;

  private volatile Remembered remembered = new Remembered(null, newKeys());

  private static Set<String> newKeys() {
    return ConcurrentHashMap.newKeySet();
  }

  /** Items sent from a place that is not saved yet. */
  private record Remembered(JsonNode place, Set<String> keys) {}

  // ---------------------------------------------------------------- what a plugin writes

  /** How often to poll. */
  protected abstract Duration interval(C config);

  /**
   * Whether the service waits itself until something is new (long polling, such as Telegram's
   * getUpdates with a timeout): then, while all is well, the trigger polls again as soon as a poll
   * returns, not at the next tick; a poll that sent nothing and returned at once is followed by a
   * wait of {@link #MIN_LONG_POLL_GAP}. In trouble (an outage, a refused sign-in, stuck, busy) it
   * goes back to the ticks of {@link #interval} and the waits, alarms and failing described above,
   * unchanged, and to the loop at the next poll that works. A stop ends a poll the service holds
   * open at once; a trigger by hand ends it too and polls at once (see {@link #trigger} and {@link
   * Poll#answered}). The interval is then the step of those retries, not of the polls. False by
   * default: a poll at each tick.
   */
  protected boolean longPolls(C config) {
    return false;
  }

  /** The service's name in words, such as "Telegram", for alarms and log lines. */
  protected abstract String serviceName(C config);

  /**
   * One look at the service from a place: the new items and the place after them. Throw on any
   * failure ({@link CallFailed} from a {@link KitHttp} is told apart by kind). Use {@link
   * Poll#waits()} for every wait, and {@link Poll#checkNotStopped()} between long steps.
   */
  protected abstract Page poll(Poll<C> poll) throws Exception;

  /**
   * Called at start, before the first poll: make the client here (closed in {@link #stopping}). A
   * throw is a crash of the trigger.
   */
  protected void started(TriggerHost<C> host) throws Exception {}

  /**
   * Called at stop, and when start fails after {@link #started}: close what {@link #started} made.
   * It may be called when nothing was made (a stop before start), or twice; make closing safe for
   * both.
   */
  protected void stopping(TriggerHost<C> host) {}

  /**
   * The place an older version of the plugin saved under its own keys, or null. Called when there
   * is no place under {@link #PLACE_KEY}; what it returns is saved there before the first page.
   */
  protected JsonNode upgradePlace(Context node) {
    return null;
  }

  /**
   * What kind of trouble a failure is. By default: a {@link CallFailed} outage kind is {@link
   * Trouble#OUTAGE}, its {@code SIGN_IN_REFUSED} and {@link NeedsSigningIn} are {@link
   * Trouble#SIGN_IN}, {@link Overloaded} and {@link ContextFull} are {@link Trouble#BUSY}, and
   * everything else is {@link Trouble#STUCK}.
   */
  protected Trouble trouble(Throwable e) {
    if (e instanceof CallFailed f) {
      if (f.kind().outage()) {
        return Trouble.OUTAGE;
      }
      return f.kind() == CallFailed.Kind.SIGN_IN_REFUSED ? Trouble.SIGN_IN : Trouble.STUCK;
    }
    if (e instanceof NotSetUp) {
      return Trouble.NOT_SET_UP;
    }
    if (e instanceof NeedsSigningIn) {
      return Trouble.SIGN_IN;
    }
    if (e instanceof Overloaded || e instanceof ContextFull) {
      return Trouble.BUSY;
    }
    return Trouble.STUCK;
  }

  /** A place in words for the log and the failure, such as "update 1234"; cut short if long. */
  protected String describe(JsonNode place) {
    if (place == null) {
      return "the first run";
    }
    String t = place.isString() ? place.asString() : place.toString();
    return "the saved place " + (t.length() > 80 ? t.substring(0, 80) + "…" : t);
  }

  /** A number from 0.8 to 1.2 that spreads waits, so triggers refused together do not return so. */
  protected double jitter() {
    return 0.8 + 0.4 * ThreadLocalRandom.current().nextDouble();
  }

  // ---------------------------------------------------------------- one look

  /** One look at the service, as {@link #poll} gets it. */
  public static final class Poll<C extends Record> {
    private final PollingTrigger<C> trigger;
    private final TriggerHost<C> host;
    private final JsonNode place;
    private final boolean byHand;

    Poll(PollingTrigger<C> trigger, TriggerHost<C> host, JsonNode place, boolean byHand) {
      this.trigger = trigger;
      this.host = host;
      this.place = place;
      this.byHand = byHand;
    }

    public TriggerHost<C> host() {
      return host;
    }

    public C config() {
      return host.config();
    }

    /** The saved place to read from; null on the first run. */
    public JsonNode place() {
      return place;
    }

    /** Whether there is no saved place yet. */
    public boolean firstRun() {
      return place == null;
    }

    /** Whether this poll was triggered by hand. */
    public boolean byHand() {
      return byHand;
    }

    /** The trigger's wait, which a stop ends at once: give it to the client. */
    public Sleeper waits() {
      return trigger.waits();
    }

    /** Throws if the trigger has been stopped: call it between long steps. */
    public void checkNotStopped() {
      trigger.checkNotStopped();
    }

    /**
     * In long-poll mode, says that the service has answered with something new: from here a
     * trigger by hand waits for this poll to send its items, rather than ending it. Call it as soon
     * as the long poll's call returns with items, before any further calls (such as downloading
     * their files). Until then (and if it is never called, until {@code poll} returns) a trigger by
     * hand ends the poll as a stop does: the call is cancelled, the place stays, nothing is sent
     * for it, and the trigger's own poll follows at once. Does nothing in interval mode.
     */
    public void answered() {
      trigger.answeredNow();
    }
  }

  /** Thrown between two steps of a poll once the trigger is stopped. */
  static final class Stopped extends RuntimeException {
    private static final long serialVersionUID = 1L;

    Stopped() {
      super("The trigger was stopped", null, false, false);
    }
  }

  /**
   * The trigger's wait between the tries of a call: one that {@code stop()} ends at once. Give it
   * to the client ({@link KitHttp.Builder#waits}). A test subclass may override it so its calls do
   * not wait in real time while the test's clock stands still.
   */
  public Sleeper waits() {
    return d -> {
      if (stopped || stopping.await(d.toMillis(), TimeUnit.MILLISECONDS)) {
        throw new InterruptedException("The trigger is stopping");
      }
    };
  }

  /**
   * A builder for this trigger's client of the service at this base address: {@link
   * KitHttp#of(com.modcron.node.NodeHost, String)} with the trigger's own {@link #waits()}, which a
   * stop ends at once. Make it in {@link #started} and close it in {@link #stopping}.
   *
   * @throws IllegalArgumentException in words if the base address is not one
   */
  protected KitHttp.Builder client(TriggerHost<C> host, String baseAddress) {
    return KitHttp.of(host, baseAddress).waits(waits());
  }

  final void checkNotStopped() {
    if (stopped) {
      throw new Stopped();
    }
  }

  // ---------------------------------------------------------------- the engine's calls

  /**
   * Polls at once, on a thread of its own, then on each tick of the engine's schedule, which
   * counts from the start: the first tick is one interval on. The poll at once is the same after a
   * server start, a deploy and an enable (the engine gives a schedule's first tick after an enable
   * on its schedule, never at once, so the schedule cannot make it). The poll at once is not made
   * inside the engine's call into the node, so what the engine keeps of a call (such as the HTTP
   * it sent) is not attributed to the node for that poll.
   */
  @Override
  public void start(TriggerHost<C> host) throws Exception {
    // The engine makes a new instance for every start, so a stop that came first stays a stop.
    synchronized (lifecycle) {
      if (stopped) {
        return; // stopped before it started: make nothing
      }
      loadRemembered(host);
      started(host);
    }
    try {
      longPollMode = longPolls(host.config());
      Duration every = interval(host.config());
      // The engine's ticks count from now: the first is one interval on, whether this start is a
      // server start, a deploy or an enable (after an enable the engine gives a schedule its first
      // tick on its schedule, never at once). The poll at once is the trigger's own, below.
      Registration r = host.schedule().every(every, host.now(), run -> round(host, every));
      ticks = r;
      if (stopped) {
        r.close(); // stopped while starting
        return;
      }
      Thread.ofVirtual().name("poll-" + host.node().id()).start(() -> round(host, every));
    } catch (Throwable e) {
      // start failed after started(): close what it made, as no stop may come
      synchronized (lifecycle) {
        stopping(host);
      }
      throw e;
    }
  }

  /**
   * Ends the waits and the schedule at once, then calls {@link #stopping} once a {@link #started}
   * under way has returned: a stop can come while start runs (the server shutting down just as the
   * trigger starts again after a crash), and what {@code started} made must still be closed.
   */
  @Override
  public void stop(TriggerHost<C> host) {
    stopped = true;
    stopping.countDown();
    // The poll first (it may wait for room in an emit), then the schedule. The engine has
    // closed the schedule before it stops a trigger, so this order is only a precaution.
    Thread t = polling;
    if (t != null && t != Thread.currentThread()) {
      t.interrupt();
    }
    Registration r = ticks;
    if (r != null) {
      r.close();
    }
    saveRemembered(host);
    synchronized (lifecycle) {
      stopping(host);
    }
  }

  /**
   * One poll now, triggered by hand: the same poll, under the same lock, as a scheduled one, so the
   * place moves (or stays) as it would. It runs at once, also while waiting out an outage. A
   * failure is thrown for the caller; it does not count towards giving up. A success ends an
   * outage.
   *
   * <p>In long-poll mode a poll the service holds open is ended for it (as a stop ends it: the
   * call is cancelled, the place stays, nothing is sent for it), and one whose service has answered
   * ({@link Poll#answered}, or {@code poll} returned) is waited for, up to {@link #MAX_HAND_WAIT},
   * while it sends its items; then the poll by hand runs, and the loop goes on after it.
   *
   * @throws AlreadyBeingTriggered if a poll is under way (in long-poll mode: still, after the
   *     wait)
   */
  @Override
  public void trigger(TriggerHost<C> host, JsonNode payload) throws Exception {
    if (payload != null) {
      throw new NodeError("This trigger takes no payload");
    }
    if (stopped) {
      throw new NodeError("This trigger is not polling");
    }
    boolean longPoll = longPollMode;
    if (longPoll) {
      handWanted.incrementAndGet();
    }
    boolean locked = false;
    try {
      if (!pollLock.tryLock()) {
        if (!longPoll) {
          throw new AlreadyBeingTriggered();
        }
        synchronized (handGuard) {
          Thread t = polling;
          if (mayCancel && t != null && !cancelledForHand) {
            cancelledForHand = true;
            t.interrupt();
          }
        }
        if (!pollLock.tryLock(MAX_HAND_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
          throw new AlreadyBeingTriggered();
        }
      }
      if (stopped) {
        pollLock.unlock();
        throw new NodeError("This trigger is not polling");
      }
      locked = true;
    } finally {
      if (!locked) {
        handDone(longPoll); // refused or stopped: no longer wanted, whatever was thrown
      }
    }
    try {
      pollPages(host, true);
      succeeded(host);
    } catch (Overloaded | ContextFull e) {
      busy(host, e);
      throw new NodeError(
          e instanceof ContextFull f ? contextFullText(f) : "The server is busy: " + Why.of(e),
          e);
    } catch (TriggerDisabled | InterruptedException e) {
      throw e;
    } catch (Exception e) {
      String service = serviceName(host.config());
      host.log().warn("Polling " + service + " failed (triggered by hand): " + Why.of(e));
      throw e instanceof NodeError n
          ? n
          : new NodeError("Polling " + service + " failed: " + Why.of(e), e);
    } finally {
      pollLock.unlock();
      handDone(longPoll);
    }
  }

  private void handDone(boolean longPoll) {
    if (longPoll && handWanted.decrementAndGet() == 0) {
      synchronized (handWanted) {
        handWanted.notifyAll();
      }
    }
  }

  /** The loop lets triggers by hand go first; false if the trigger stopped meanwhile. */
  private boolean afterHand() {
    synchronized (handWanted) {
      while (handWanted.get() > 0 && !stopped) {
        try {
          handWanted.wait(50);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return false;
        }
      }
    }
    return !stopped;
  }

  /** Polling thread: the service answered; from here a trigger by hand waits for this poll. */
  final void answeredNow() {
    synchronized (handGuard) {
      if (!mayCancel) {
        return;
      }
      mayCancel = false;
      if (cancelledForHand) {
        // Ended for a trigger by hand just as the answer came: keep the answer; the trigger waits.
        cancelledForHand = false;
        Thread.interrupted();
      }
    }
  }

  /** Polling thread, after a failed poll: whether it was ended for a trigger by hand. */
  private boolean takeHandCancel() {
    synchronized (handGuard) {
      mayCancel = false;
      if (cancelledForHand && !stopped) {
        cancelledForHand = false;
        Thread.interrupted();
        return true;
      }
      cancelledForHand = false;
      return false;
    }
  }

  // ---------------------------------------------------------------- a round

  private void round(TriggerHost<C> host, Duration every) {
    boolean longPoll = longPolls(host.config());
    if (longPoll && looping.get()) {
      return; // the long-poll loop is polling: nothing for the tick to do, and no round
    }
    boolean healthy = pollOnce(host, every);
    if (longPoll && healthy && !stopped && looping.compareAndSet(false, true)) {
      // Long polling: poll again as soon as a poll returns, while all is well; the service does
      // the waiting. The loop's polls run on a thread of the
      // trigger's own, so the tick returns. They cannot be ticks: a tick is the engine's call into
      // the node and must return, while the loop lasts as long as all is well; the Node API has no
      // one-off tick; and a schedule registered after an enable gets its first tick on its schedule,
      // never at once, so a tick per poll would wait an interval between polls. Trouble ends the
      // loop and goes back to the ticks and their waits.
      try {
        Thread.ofVirtual()
            .name("long-poll-" + host.node().id())
            .start(
                () -> {
                  try {
                    while (!stopped && gap(lastPoll) && afterHand() && pollOnce(host, every)) {
                      // the next poll at once
                    }
                  } finally {
                    looping.set(false);
                  }
                });
      } catch (RuntimeException | Error e) {
        looping.set(false);
        throw e;
      }
    }
  }

  /**
   * The wait before the next poll of the loop: none after a poll that sent something or that the
   * service held open, else the rest of {@link #MIN_LONG_POLL_GAP}, so a service that answers
   * "nothing new" at once is not asked again and again. False if the trigger stopped meanwhile.
   */
  private boolean gap(LastPoll last) {
    if (last == null || last.sent() > 0) {
      return !stopped;
    }
    long left = MIN_LONG_POLL_GAP.toNanos() - last.nanos();
    if (left <= 0) {
      return !stopped;
    }
    try {
      return !stopped && !stopping.await(left, TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /** What the last poll did: how many items it sent, and how long it took (real time). */
  private record LastPoll(int sent, long nanos) {}

  private volatile LastPoll lastPoll;

  /** One poll, a round of its own; true if it worked. */
  private boolean pollOnce(TriggerHost<C> host, Duration every) {
    ROUNDS_BEGUN.incrementAndGet();
    lastPoll = null;
    if (stopped) {
      ROUNDS_ENDED.incrementAndGet();
      return false;
    }
    if (!pollLock.tryLock()) {
      ROUNDS_ENDED.incrementAndGet();
      if (longPollMode && handWanted.get() > 0) {
        lastPoll = new LastPoll(1, 0); // a poll by hand: the loop goes on after it, at once
        return true;
      }
      host.log().debug("Poll skipped: the poll before is still running");
      return false;
    }
    Instant began = host.now();
    long t0 = System.nanoTime();
    try {
      if (notBefore != null && began.isBefore(notBefore)) {
        return false;
      }
      polling = Thread.currentThread();
      int sent = pollPages(host, false);
      succeeded(host);
      lastPoll = new LastPoll(sent, System.nanoTime() - t0);
      return true;
    } catch (Throwable e) {
      if (longPollMode && takeHandCancel()) {
        // Ended for a trigger by hand: nothing sent for it, the place stays; no trouble.
        host.log().debug("Poll ended for a trigger by hand");
        lastPoll = new LastPoll(1, 0);
        return true;
      }
      failedPoll(host, every, began, e);
    } finally {
      polling = null;
      pollLock.unlock();
      ROUNDS_ENDED.incrementAndGet();
    }
    return false;
  }

  /** What a failed poll comes to: busy, stopped, or trouble counted towards giving up. */
  private void failedPoll(TriggerHost<C> host, Duration every, Instant began, Throwable thrown) {
    try {
      throw thrown;
    } catch (Overloaded e) {
      // Before TriggerDisabled: Overloaded is one. The flow or the memory is short, not stopped.
      if (!stopped) {
        busy(host, e);
      }
    } catch (TriggerDisabled | Stopped e) {
      // Disabled or stopped part-way: the place stays; what was sent is remembered.
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (Throwable e) {
      if (!stopped && !(e instanceof CallFailed f && f.kind() == CallFailed.Kind.STOPPED)) {
        try {
          failed(host, every, began, e);
        } catch (TriggerDisabled stale) {
          // The listener was replaced meanwhile; the new one polls on.
        }
      }
    }
  }

  /**
   * How many scheduled rounds (a poll, or a tick skipped because a poll was under way or the
   * trigger was waiting; in long-poll mode each poll of the loop, and no tick while the loop runs)
   * have ended in this JVM, of every polling trigger. For tests: move the
   * clock on, then wait for this to grow before looking at what the trigger did.
   */
  public static long roundsEnded() {
    return ROUNDS_ENDED.get();
  }

  /**
   * Whether every scheduled round begun in this JVM has ended: no polling trigger is polling on a
   * schedule. For tests: after the poll at start (in {@code NodeHarness}, the tick at once runs at
   * the next {@code advance}, so call {@code advance(Duration.ZERO)} after a start) and after
   * closing a harness, wait for this, so a round still ending is not taken for the next one.
   */
  public static boolean noRoundUnderWay() {
    return ROUNDS_BEGUN.get() == ROUNDS_ENDED.get();
  }

  /**
   * Reads pages from the saved place, sends their items and saves the place after each. Before an
   * item is sent, the working memory grows by the copies the engine makes of its payload's lists
   * and objects, held until the round ends: no room for them now is {@link Overloaded} (busy, the
   * place kept, tried again next time, from the first item not yet sent); more than the server can
   * ever give says so in its words. On a page with an item without a key (which a busy round
   * would send again), each item's copies are held only while it is sent, so the items sent before
   * never take the room of the next.
   */
  private int pollPages(TriggerHost<C> host, boolean byHand) throws Exception {
    com.modcron.node.MemoryLease[] copies = new com.modcron.node.MemoryLease[1];
    try {
      return sendPages(host, byHand, copies);
    } finally {
      if (copies[0] != null) {
        copies[0].close();
      }
    }
  }

  /** The working memory of the engine's copies of a payload: its lists and objects, copied. */
  static long engineCopies(JsonNode payload) {
    return payload == null ? 0 : (JsonTreeEstimate.COPIES - 1) * JsonTreeEstimate.containers(payload);
  }

  private int sendPages(TriggerHost<C> host, boolean byHand, com.modcron.node.MemoryLease[] copies)
      throws Exception {
    int sentNow = 0;
    Context ctx = host.context(Context.Level.NODE);
    JsonNode place = unsaved != null ? unsaved : ctx.get(PLACE_KEY);
    if (place == null) {
      JsonNode older = upgradePlace(ctx);
      if (older != null && !older.isNull()) {
        ctx.set(PLACE_KEY, older);
        host.log().info("Took over the place an earlier version saved: " + describe(older));
        place = older;
      }
    }
    for (int pages = 0; pages < MAX_PAGES; pages++) {
      checkNotStopped();
      boolean cancellable = longPollMode && !byHand;
      if (cancellable) {
        synchronized (handGuard) {
          mayCancel = true;
        }
      }
      Page page = poll(new Poll<>(this, host, place, byHand));
      if (cancellable) {
        answeredNow(); // it returned: its items are sent, and a trigger by hand waits for them
      }
      Remembered r = remembered;
      Set<String> sent = Objects.equals(r.place(), place) ? r.keys() : newKeys();
      remembered = new Remembered(place, sent);
      boolean keyless = page.items().stream().anyMatch(i -> i.key() == null);
      for (Page.Item item : page.items()) {
        if (item.key() != null && sent.contains(item.key())) {
          continue; // sent before; its place was not saved
        }
        long more = engineCopies(item.payload());
        com.modcron.node.MemoryLease alone = null;
        if (more > 0) {
          if (keyless) {
            // an item sent again after a busy round cannot be told from new: nothing held for
            // the items before it may make this one busy, so each holds its own, given back
            alone = host.memory().reserve(more);
          } else if (copies[0] == null) {
            copies[0] = host.memory().reserve(more);
          } else {
            copies[0].grow(more);
          }
        }
        try {
          Message m = host.newMessage(item.payload());
          for (Attachment a : item.attachments()) {
            m = m.withAttachment(a);
          }
          host.emit(item.output(), m);
        } finally {
          if (alone != null) {
            alone.close();
          }
        }
        sentNow++;
        if (item.key() != null && sent.size() < MAX_REMEMBERED) {
          sent.add(item.key());
        }
      }
      JsonNode next = page.place();
      if (next != null && !next.equals(place)) {
        place = next;
        remembered = new Remembered(next, newKeys());
        try {
          ctx.set(PLACE_KEY, next);
        } catch (ContextFull e) {
          unsaved = next; // the next poll goes on from here in memory, and saves it then
          throw e;
        }
        unsaved = null;
        if (ctx.get(SENT_KEY) != null) {
          ctx.delete(SENT_KEY);
        }
      }
      if (!page.more()) {
        return sentNow;
      }
    }
    return sentNow;
  }

  // ---------------------------------------------------------------- outcomes

  private void succeeded(TriggerHost<C> host) {
    if (outageSince != null) {
      long minutes = Duration.between(outageSince, host.now()).toMinutes();
      host.log()
          .info(
              "Reached "
                  + serviceName(host.config())
                  + " again after "
                  + (minutes < 1
                      ? "less than a minute"
                      : minutes + " minute" + (minutes == 1 ? "" : "s")));
    }
    outageSince = null;
    outageTries = 0;
    outageText = null;
    stuckInARow = 0;
    sameInARow = 0;
    lastFailure = null;
    signInInARow = 0;
    if (notSetUpTries > 0) {
      host.statusText(null); // it works now
    }
    notSetUpTries = 0;
    notBefore = null;
    host.clearAlarm();
  }

  private void failed(TriggerHost<C> host, Duration every, Instant began, Throwable e) {
    Trouble kind = trouble(e);
    if (kind != Trouble.NOT_SET_UP && notSetUpTries > 0) {
      notSetUpTries = 0;
      host.statusText(null); // it is something else now: the status must not say "not set up"
    }
    if (kind != Trouble.OUTAGE && kind != Trouble.BUSY && outageSince != null) {
      outageSince = null; // it answered, if with an error
      outageTries = 0;
      outageText = null;
    }
    if (kind != Trouble.SIGN_IN) {
      signInInARow = 0;
    }
    switch (kind) {
      case OUTAGE -> outage(host, every, began, e);
      case SIGN_IN -> signIn(host, e);
      case STUCK -> stuck(host, every, began, e);
      case BUSY -> busy(host, e);
      case NOT_SET_UP -> notSetUp(host, every, began, e);
    }
  }

  private void notSetUp(TriggerHost<C> host, Duration every, Instant began, Throwable e) {
    notSetUpTries++;
    String text = e.getMessage() == null || e.getMessage().isBlank() ? Why.of(e) : e.getMessage();
    host.statusText(text); // the node's status, not an alarm: nobody did anything wrong
    waitAfter(began, backoff(notSetUpTries, MAX_NOT_SET_UP_WAIT), every);
  }

  private void outage(TriggerHost<C> host, Duration every, Instant began, Throwable e) {
    outageTries++;
    String service = serviceName(host.config());
    if (outageSince == null) {
      outageSince = began;
      outageText =
          "Has not reached "
              + service
              + " since "
              + HOUR_MINUTE.format(began)
              + " ("
              + Why.inBrackets(e)
              + "); still trying";
      host.alarm(outageText);
      host.log().error(outageText, null);
    } else {
      host.alarm(outageText); // the same text again writes no event
    }
    Duration wait = backoff(outageTries, MAX_OUTAGE_WAIT);
    if (e instanceof CallFailed f && f.retryAfter() != null && f.retryAfter().compareTo(wait) > 0) {
      wait = f.retryAfter().compareTo(MAX_OUTAGE_WAIT) > 0 ? MAX_OUTAGE_WAIT : f.retryAfter();
    }
    host.log()
        .warn(
            "Could not reach "
                + service
                + " (try "
                + outageTries
                + ", next in about "
                + KitHttp.words(wait.compareTo(every) > 0 ? wait : every)
                + "): "
                + Why.of(e));
    waitAfter(began, wait, every);
  }

  private void signIn(TriggerHost<C> host, Throwable e) {
    signInInARow++;
    String service = serviceName(host.config());
    String alarm =
        service
            + " refused the sign-in ("
            + Why.inBrackets(e)
            + "): the service may need signing in again, or the account has no rights";
    host.alarm(alarm);
    notBefore = null; // a sign-in can come through any time: poll at the normal interval
    if (signInInARow < GIVE_UP_AFTER) {
      host.log()
          .warn(
              alarm + " (" + signInInARow + " of " + GIVE_UP_AFTER + " before the trigger fails)");
      return;
    }
    fail(
        host,
        service
            + " refused the sign-in "
            + signInInARow
            + " polls in a row ("
            + Why.inBrackets(e)
            + "). Polling has stopped; sign the service in again, then reset or deploy the node.",
        e);
  }

  private void stuck(TriggerHost<C> host, Duration every, Instant began, Throwable e) {
    stuckInARow++;
    JsonNode u = unsaved;
    String at = describe(u != null ? u : host.context(Context.Level.NODE).get(PLACE_KEY));
    String failure = at + "\n" + errorKey(e);
    sameInARow = failure.equals(lastFailure) ? sameInARow + 1 : 1;
    lastFailure = failure;
    String service = serviceName(host.config());
    host.log()
        .warn(
            "Polling "
                + service
                + " failed at "
                + at
                + " ("
                + sameInARow
                + " of "
                + GIVE_UP_AFTER
                + " in a row with this error): "
                + Why.of(e));
    if (sameInARow >= GIVE_UP_AFTER) {
      fail(
          host,
          "Polling "
              + service
              + " failed "
              + sameInARow
              + " times in a row at "
              + at
              + " with the same error: "
              + Why.of(e)
              + ". Polling has stopped; reset or deploy the node to start it again.",
          e);
      return;
    }
    waitAfter(began, backoff(stuckInARow, MAX_STUCK_WAIT), every);
  }

  private void busy(TriggerHost<C> host, Throwable e) {
    String text =
        e instanceof ContextFull f
            ? contextFullText(f)
            : "The server is busy ("
                + Why.of(e)
                + "): the trigger's place stays where it was, and the next poll tries again";
    host.log().warn(text);
    raise(host, text);
  }

  private void raise(TriggerHost<C> host, String text) {
    try {
      host.alarm(text);
    } catch (TriggerDisabled stale) {
      // The listener was replaced meanwhile; the new one polls on.
    }
  }

  private void fail(TriggerHost<C> host, String text, Throwable e) {
    host.log().error(text, null);
    stop(host);
    host.fail(new NodeError(text));
  }

  private static String contextFullText(ContextFull e) {
    return "Context is full: the trigger's place could not be saved; it stays where it was, and"
        + " the next poll tries again (items already sent are not sent again). Free room in the"
        + " context or raise modcron.context.memory. "
        + Why.of(e);
  }

  /**
   * What makes two failures "the same error": a call's kind and status, not its words, which may
   * hold a request id; for others their class and the words before the first colon.
   */
  static String errorKey(Throwable e) {
    if (e instanceof CallFailed f) {
      return "call " + f.kind() + " " + f.status();
    }
    String m = Why.of(e) == null ? "" : Why.of(e);
    int colon = m.indexOf(':');
    return e.getClass().getName() + ": " + (colon < 0 ? m : m.substring(0, colon));
  }

  /**
   * 2, 4, 8 … s after the n-th failure in a row, at most {@code max}, spread by {@link #jitter}.
   */
  Duration backoff(int n, Duration max) {
    long s = 1L << Math.min(Math.max(n, 1), 20);
    Duration d = s >= max.toSeconds() ? max : Duration.ofSeconds(s);
    return Duration.ofMillis((long) (d.toMillis() * jitter()));
  }

  /**
   * Ticks come every interval: a wait no longer than that needs nothing; a longer one skips ticks
   * until about its end (half an interval early, so the tick nearest to it polls).
   */
  private void waitAfter(Instant began, Duration wait, Duration every) {
    notBefore = wait.compareTo(every) > 0 ? began.plus(wait).minus(every.dividedBy(2)) : null;
  }

  // ---------------------------------------------------------------- remembered items

  private void loadRemembered(TriggerHost<C> host) {
    JsonNode saved = host.context(Context.Level.NODE).get(SENT_KEY);
    Set<String> keys = newKeys();
    JsonNode place = null;
    if (saved != null && saved.isObject()) {
      place = saved.get("place");
      if (place != null && place.isNull()) {
        place = null;
      }
      for (JsonNode k : saved.path("keys")) {
        keys.add(k.asString());
      }
    }
    remembered = new Remembered(place, keys);
  }

  /** At stop (whose context writes always count): what was sent from a place not yet saved. */
  private void saveRemembered(TriggerHost<C> host) {
    Remembered r = remembered;
    try {
      Context ctx = host.context(Context.Level.NODE);
      JsonNode u = unsaved;
      if (u != null) {
        ctx.set(PLACE_KEY, u);
        unsaved = null;
      }
      if (r.keys().isEmpty()) {
        return;
      }
      ObjectNode o = JsonNodeFactory.instance.objectNode();
      o.set("place", r.place() == null ? JsonNodeFactory.instance.nullNode() : r.place());
      ArrayNode keys = o.putArray("keys");
      r.keys().forEach(keys::add);
      ctx.set(SENT_KEY, o);
    } catch (ContextFull | TriggerDisabled e) {
      host.log()
          .warn(
              "The items sent since the place was last saved could not be noted: "
                  + Why.of(e));
    }
  }
}
