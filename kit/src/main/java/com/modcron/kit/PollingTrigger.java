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
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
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
 *   <li><b>One poll reads all there is</b>, page after page, while the service says there is more
 *       and the pages bring it further (see {@link #MAX_PAGES}); each page's items are sent before
 *       the next is read, so a flow with no room slows the reading down.
 *   <li><b>Trouble, told apart by who can end it</b> ({@link Trouble}): in an <i>outage</i> (the
 *       service cannot be reached, or answers "not now") the trigger raises the alarm and keeps
 *       trying, for ever; where <i>an operator must change something</i> (403, 404, a request the
 *       service refuses) it does the same, more slowly, with an alarm that says so; only a
 *       <i>refused sign-in</i> (401) is not tried for ever at an interval under 150 s: after {@value
 *       #GIVE_UP_AFTER} times with the same credentials, spread over {@link #givesUpAfter}, the
 *       trigger makes no more calls until they change ({@link #signsInWith}), and the alarm stays. A trigger that does not say what it signs in with
 *       stops polling until it is started again; on a server of Node API 0.25 or newer it is hard
 *       failed instead, at once. A service that is <i>not signed in</i>
 *       (the server's "needs signing in": never signed in, signed out, its token's renewal refused)
 *       counts nothing: no call is made, the alarm says to sign in, and the first poll after that
 *       goes on. A <i>busy</i>
 *       server (no working memory, the flow has no room, the context full) raises the alarm and tries
 *       again next time, counting nothing. A service <i>not set up yet</i> (the poll throws {@link
 *       NotSetUp}) puts the node's own words in its status (no alarm), waits (at most {@link
 *       #MAX_NOT_SET_UP_WAIT}) and never gives up.
 *   <li><b>Alarms</b> clear on the next poll that works, at its first page that brings it further.
 *   <li><b>Waits</b> grow 2, 4, 8 … s with jitter, at most {@link #MAX_UNREACHABLE_WAIT} while the
 *       service cannot be reached, {@link #MAX_OUTAGE_WAIT} while it answers "not now" (never
 *       shorter than what it asked for, up to that maximum) and {@link #MAX_STUCK_WAIT} while an
 *       operator must change something. A poll comes with the tick nearest to the end of its wait,
 *       so a longer {@link #interval} wins.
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
  /**
   * Refused sign-ins with the same credentials before the trigger makes no more calls with them
   * (one more where {@link #givesUpAfter} is not over by then), counted from the last poll that worked or
   * that got past the sign-in; an outage in between says nothing of it. It is the only trouble
   * that ends in giving up, because there trying again can do harm: an account can be locked after
   * wrong sign-ins.
   */
  public static final int GIVE_UP_AFTER = 5;

  /**
   * How long at least a trigger with this interval goes on trying after its first refused sign-in
   * before it gives up; empty: it does not give up, and tries at every interval (150 s or more).
   */
  public static Optional<Duration> givesUpAfter(Duration interval) {
    return ReleasedSpan.ends(interval)
        ? Optional.of(ReleasedSpan.of(interval))
        : Optional.empty();
  }

  /**
   * The longest wait between two polls while the service cannot be reached: short, because a try
   * costs a service that is away nothing, and people expect the trigger back soon after it.
   */
  public static final Duration MAX_UNREACHABLE_WAIT = Duration.ofMinutes(1);

  /**
   * The longest wait between two polls while the service answers "not now", also when it asks for
   * more in {@code Retry-After}.
   */
  public static final Duration MAX_OUTAGE_WAIT = Duration.ofMinutes(15);

  /** The longest wait between two polls while an operator must change something. */
  public static final Duration MAX_STUCK_WAIT = Duration.ofMinutes(5);

  /**
   * The most pages in a row that bring a poll no further (no item sent, or the place not moved)
   * before it leaves the rest to the next: a service that says "more" for ever is not asked for
   * ever. A poll that gets further has no limit, as a plugin may put one large item on a page. A poll
   * by hand reads at most this many pages in all, because its caller waits for it.
   */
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
    /**
     * No whole answer came (no connection, a dropped one, a time limit passed, TLS failed): alarm,
     * keep trying at most every {@link #MAX_UNREACHABLE_WAIT}, never give up.
     */
    UNREACHABLE,
    /**
     * The service answered "not now" (throttling, 5xx, a web page), or the error is not a known one:
     * alarm, keep trying at most every {@link #MAX_OUTAGE_WAIT}, never give up.
     */
    OUTAGE,
    /**
     * The sign-in was refused: alarm at once; after {@value #GIVE_UP_AFTER} with the same
     * credentials, spread over {@link #givesUpAfter}, no more calls until they change ({@link
     * #signsInWith}).
     */
    SIGN_IN,
    /**
     * The service is not signed in at the server, so no call can be made: alarm at once, look again
     * at every tick, count nothing, never give up. No account can be locked by it.
     */
    NOT_SIGNED_IN,
    /**
     * The service refuses what the node asks for, or the node's settings cannot be used: alarm at
     * once, keep trying at most every {@link #MAX_STUCK_WAIT}, never give up. The error's words say
     * what to change.
     */
    OPERATOR_MUST_CHANGE,
    /**
     * The same as {@link #OPERATOR_MUST_CHANGE}.
     *
     * @deprecated use {@link #OPERATOR_MUST_CHANGE}
     */
    @Deprecated
    STUCK,
    /** The server is short of room (memory, a flow with no room, full context): alarm, try again. */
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

  /** The refusal of a message this trigger sent on, not yet told; else null. Guarded by pollLock. */
  private Overloaded refusedMessage;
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
  private int operatorTries;
  private int signInsRefused;

  /** The first refused sign-in of those counted; null: none. */
  private Instant refusedSince;

  /** After a refused sign-in: no try before this with the same credentials; null: the next tick. */
  private Instant nextTry;

  /** The alarm of the refused sign-in, to be raised again after another one took its place. */
  private String refusedAlarm;

  /** Refused, at an interval at which the trigger does not give up: the log has said so. */
  private boolean refusedNoEnd;

  /** Why there was nothing to sign in with when {@link #signsInWith} was asked last, or null. */
  private NeedsSigningIn needsSigningIn;

  /** The log has said that the service is not signed in: further polls say it quietly. */
  private boolean saidNotSignedIn;

  /**
   * {@code TriggerHost.hardFail(String)} where the server's Node API has it, else null. Looked up
   * by presence, because the kit is built for an older Node API, which lacks it.
   */
  private static final MethodHandle HARD_FAIL = hardFailIn(TriggerHost.class);

  /**
   * Given up after refused sign-ins: no tick polls, until the credentials differ from {@link
   * #refusedWith} or a poll by hand works.
   */
  private boolean gaveUp;

  private final Fingerprint fingerprint = new Fingerprint();

  /** What the poll under way signs in with, taken before it began (see {@link #signsInWith}). */
  private byte[] signingInWith;

  /** What the last refused sign-in was made with; null: not said. Never written anywhere. */
  private byte[] refusedWith;

  /** For settings that could not be read: equal to itself only, so nothing seems to have changed. */
  private static final byte[] UNREADABLE = {};

  private int notSetUpTries;
  private Instant outageSince;

  // Counted apart: a service coming back often answers 503 for a moment, and the first of those
  // must not get the long wait that hours without an answer would have grown to.
  private int unreachableTries;
  private int outageTries;

  private String outageCause;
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
   * wait of {@link #MIN_LONG_POLL_GAP}. In trouble of any kind it
   * goes back to the ticks of {@link #interval} and the waits, alarms and giving up described above,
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
   * What a person changes to mend a refused sign-in: as a rule the whole service record, secrets
   * included ({@code host.service(name, type)}); for a service signed in with OAuth, a record of
   * its access token. While this stays the same after a refused sign-in, the trigger waits longer
   * between its tries and then gives up ({@link #givesUpAfter}); once it differs, the next tick
   * polls. Null, the default: the
   * trigger does not sign in, or cannot tell; it then stops until it is started again.
   *
   * <p><b>Return what the next poll signs in with.</b> A trigger that reads its service once, in
   * {@link #started}, and keeps the settings or a client made with them must take over the changed
   * ones before its next call. Else the change is seen here, and the old password goes out {@value
   * #GIVE_UP_AFTER} times more.
   *
   * <p>Asked at every tick before the poll. The kit keeps a salted fingerprint of it in memory and
   * nothing else. A trigger with a poller of its own that does the same must take the fingerprint
   * <b>before</b> the poll too, not after a refusal: a password corrected while the poll was
   * under way would be taken for the refused one, and not tried.
   */
  protected Record signsInWith(TriggerHost<C> host) throws Exception {
    return null;
  }

  /**
   * What the alarm of a refused sign-in calls the thing to correct, such as "bot token"; null for a
   * service that is signed in again rather than corrected (OAuth). With null, a change of {@link
   * #signsInWith} is taken for a renewed access token: it gets one try, and does not start the count
   * anew.
   */
  protected String credentialName(C config) {
    return "password or key";
  }

  /**
   * The plugin's own sentence on what to do about a refused sign-in, where "Correct the password or
   * key" would be wrong, such as "The service has no password: set one in Settings › Services.";
   * null, the default: the kit's words. It takes their place in the alarm and the log of a trigger
   * that writes {@link #signsInWith}; how often it is tried does not change. Keep it to about 60
   * characters: Modcron cuts an alarm at 200, and the kit's ways out stand after it.
   */
  protected String refusedAdvice(TriggerHost<C> host, Throwable refusal) throws Exception {
    return null;
  }

  /** The plugin's sentence, or null; a plugin that cannot say it now must not hide the refusal. */
  private String advice(TriggerHost<C> host, Throwable refusal) {
    try {
      return signingInWith == null ? null : refusedAdvice(host, refusal);
    } catch (Exception e) {
      return null;
    }
  }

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
   * What kind of trouble a failure is. By default a {@link CallFailed} is sorted by its kind and
   * status, {@link NeedsSigningIn} is {@link Trouble#NOT_SIGNED_IN}, {@link Overloaded} and {@link
   * ContextFull} are {@link Trouble#BUSY}, and everything not known is {@link Trouble#OUTAGE}: a
   * trigger that tries once too often does less harm than one that stops for a passing fault.
   */
  protected Trouble trouble(Throwable e) {
    if (e instanceof CallFailed f) {
      return switch (f.kind()) {
        case UNREACHABLE, NO_ANSWER, CERTIFICATE -> Trouble.UNREACHABLE;
        // a 403 is no wrong password: no account is locked for it, and a proxy's ends by itself
        case SIGN_IN_REFUSED -> f.status() == 403 ? Trouble.OPERATOR_MUST_CHANGE : Trouble.SIGN_IN;
        case REFUSED -> notNow(f.status()) ? Trouble.OUTAGE : Trouble.OPERATOR_MUST_CHANGE;
        case TOO_LARGE, NOT_ON_SERVICE -> Trouble.OPERATOR_MUST_CHANGE;
        case THROTTLED, UNAVAILABLE, NOT_JSON, STOPPED -> Trouble.OUTAGE;
      };
    }
    if (e instanceof NotSetUp) {
      return Trouble.NOT_SET_UP;
    }
    if (e instanceof NeedsSigningIn) {
      return Trouble.NOT_SIGNED_IN;
    }
    if (e instanceof Overloaded || e instanceof ContextFull) {
      return Trouble.BUSY;
    }
    return Trouble.OUTAGE;
  }

  /** 408 Request Timeout, 409 Conflict, 423 Locked, 425 Too Early: the same request may pass later. */
  private static boolean notNow(int status) {
    return status == 408 || status == 409 || status == 423 || status == 425;
  }

  /** A place in words for the log and the failure, such as "update 1234"; cut short if long. */
  protected String describe(JsonNode place) {
    if (place == null) {
      return "the first run";
    }
    String t = place.isString() ? place.asString() : place.toString();
    return "the saved place " + (t.length() > 80 ? t.substring(0, 80) + "…" : t);
  }

  private static final double MOST_JITTER = 1.2;

  /** A number from 0.8 to 1.2 that spreads waits, so triggers refused together do not return so. */
  protected double jitter() {
    return 0.8 + (MOST_JITTER - 0.8) * ThreadLocalRandom.current().nextDouble();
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
   * outage, and starts the polling again if the trigger had given up.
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
          e instanceof ContextFull f
              ? RefusalAlarm.of(serviceName(host.config()), f)
              : "The server has no room for this now: " + Why.of(e),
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
      signingInWith = credentials(host); // before the poll: see signsInWith
      boolean held = gaveUp || (nextTry != null && began.isBefore(nextTry));
      if (held && !credentialsChanged(host)) {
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

  /** The fingerprint of what the trigger would sign in with now; null if it does not say. */
  private byte[] credentials(TriggerHost<C> host) {
    needsSigningIn = null;
    try {
      Record now = signsInWith(host);
      return now == null ? null : fingerprint.of(now);
    } catch (NeedsSigningIn e) {
      needsSigningIn = e;
      return UNREADABLE;
    } catch (Exception e) {
      return UNREADABLE; // the poll says it in the plugin's words; one that waits goes on waiting
    }
  }

  /**
   * After a refusal, before the next try is due or once given up: whether there is something new to
   * sign in with. Changed settings count anew. An access token renews by itself, about every hour,
   * so a new one gets one try and the count stays.
   */
  private boolean credentialsChanged(TriggerHost<C> host) {
    if (needsSigningIn != null) {
      notSignedIn(host, needsSigningIn);
      return false;
    }
    if (signingInWith == null
        || signingInWith == UNREADABLE
        || Arrays.equals(signingInWith, refusedWith)) {
      if (saidNotSignedIn && signingInWith != UNREADABLE) {
        saidNotSignedIn = false;
        host.alarm(refusedAlarm); // signed in as before, which was refused
      }
      return false;
    }
    String service = serviceName(host.config());
    String name = credentialName(host.config());
    if (name == null) {
      host.log().debug("There is a new access token for " + service + ": trying it");
      return true;
    }
    host.log().info("The " + name + " of " + service + " was changed: trying again");
    forgetRefusals();
    return true;
  }

  private void forgetRefusals() {
    signInsRefused = 0;
    refusedSince = null;
    nextTry = null;
    refusedAlarm = null;
    refusedNoEnd = false;
    gaveUp = false;
  }

  /** The sign-in was taken, or it is not what is wrong any more. */
  private void refusalsOver(TriggerHost<C> host) {
    if (refusedNoEnd) {
      host.log().info("The sign-in at " + serviceName(host.config()) + " is no longer refused");
    }
    forgetRefusals();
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
   * and objects, held until its page is sent and the place saved: no room for them now is {@link Overloaded} (busy, the
   * place kept, tried again next time, from the first item not yet sent); more than the server can
   * ever give says so in its words. On a page with an item without a key (which a busy round
   * would send again), each item's copies are held only while it is sent, so the items sent before
   * never take the room of the next. The working memory a page brings ({@link Page#holding}) is held
   * as long.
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
    int noFurther = 0; // pages in a row
    boolean works = false;
    for (int pages = 1; ; pages++) {
      int sentBefore = sentNow;
      boolean moved = false;
      checkNotStopped();
      boolean cancellable = longPollMode && !byHand;
      if (cancellable) {
        synchronized (handGuard) {
          mayCancel = true;
        }
      }
      Page page = poll(new Poll<>(this, host, place, byHand));
      // The page's own lease is grown by the copies, not a second one taken beside it: the server
      // gives more than the share only to a lease that is alone.
      copies[0] = page.lease();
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
        } catch (Overloaded e) {
          refusedMessage = e;
          throw e;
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
        moved = true;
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
      if (copies[0] != null) {
        // not kept for the next page: a long poll would run out of room for its own past pages
        copies[0].close();
        copies[0] = null;
      }
      if (!page.more()) {
        return sentNow;
      }
      if (moved && sentNow > sentBefore) {
        noFurther = 0;
        if (!works) {
          works = true;
          succeeded(host); // now, not at the end: a long poll must not stand under an old alarm
        }
      } else {
        noFurther++;
      }
      if (noFurther >= MAX_PAGES || (byHand && pages >= MAX_PAGES)) {
        return sentNow;
      }
    }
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
    unreachableTries = 0;
    outageTries = 0;
    operatorTries = 0;
    refusalsOver(host);
    saidNotSignedIn = false;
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
    boolean outage = kind == Trouble.OUTAGE || kind == Trouble.UNREACHABLE;
    if (!outage && kind != Trouble.BUSY && outageSince != null) {
      outageSince = null; // it answered, if with an error, or it is not the service that is away
      unreachableTries = 0;
      outageTries = 0;
    }
    if (kind == Trouble.OPERATOR_MUST_CHANGE
        || kind == Trouble.STUCK
        || kind == Trouble.NOT_SET_UP) {
      refusalsOver(host); // the sign-in was taken, or the service's settings have changed
    }
    if (kind != Trouble.NOT_SIGNED_IN) {
      saidNotSignedIn = false;
    }
    switch (kind) {
      case UNREACHABLE ->
          outage(host, every, began, e, kind, backoff(++unreachableTries, MAX_UNREACHABLE_WAIT));
      case OUTAGE -> outage(host, every, began, e, kind, backoff(++outageTries, MAX_OUTAGE_WAIT));
      case SIGN_IN -> signIn(host, every, began, e);
      case NOT_SIGNED_IN -> notSignedIn(host, e);
      case OPERATOR_MUST_CHANGE, STUCK -> operatorMustChange(host, every, began, e);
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

  private void outage(
      TriggerHost<C> host, Duration every, Instant began, Throwable e, Trouble kind, Duration wait) {
    String service = serviceName(host.config());
    boolean first = outageSince == null;
    if (first) {
      outageSince = began;
    }
    String cause = kind + " " + errorKey(e);
    if (first || !cause.equals(outageCause)) {
      outageCause = cause;
      outageText =
          (kind == Trouble.UNREACHABLE
                  ? "Has not reached " + service
                  : "No usable answer from " + service)
              + " since "
              + HOUR_MINUTE.format(outageSince)
              + " ("
              + Why.inBrackets(e)
              + "); still trying";
      host.log().error(outageText, null);
    }
    host.alarm(outageText); // the same text again writes no event
    if (e instanceof CallFailed f && f.retryAfter() != null && f.retryAfter().compareTo(wait) > 0) {
      wait = f.retryAfter().compareTo(MAX_OUTAGE_WAIT) > 0 ? MAX_OUTAGE_WAIT : f.retryAfter();
    }
    host.log()
        .warn(
            (kind == Trouble.UNREACHABLE
                    ? "Could not reach " + service
                    : "No usable answer from " + service)
                + " (try "
                + (unreachableTries + outageTries)
                + ", next in about "
                + KitHttp.words(wait.compareTo(every) > 0 ? wait : every)
                + "): "
                + Why.of(e));
    waitAfter(began, wait, every);
  }

  /** The count of refused sign-ins stays as it is: the service was not asked, so it refused nothing. */
  private void notSignedIn(TriggerHost<C> host, Throwable e) {
    notBefore = null; // someone can sign it in any time: look at the normal interval
    String text =
        serviceName(host.config())
            + " is not signed in: open "
            + (e instanceof NeedsSigningIn n ? "the service '" + n.service() + "'" : "its service")
            + " in Settings › Services and press Sign in. The trigger goes on by itself after that.";
    host.alarm(text); // the same text again writes no event
    if (saidNotSignedIn) {
      host.log().debug(text);
    } else {
      host.log().warn(text);
    }
    saidNotSignedIn = true;
  }

  private void signIn(TriggerHost<C> host, Duration every, Instant began, Throwable e) {
    String service = serviceName(host.config());
    String name = credentialName(host.config());
    if (gaveUp) {
      // the one try with a new access token: a token renews by itself, so nothing new is said
      refusedWith = signingInWith;
      host.alarm(refusedAlarm); // an outage's alarm may stand since the last try
      host.log().debug(service + " refused the new access token too: no more calls with it");
      return;
    }
    if (name != null && !Arrays.equals(signingInWith, refusedWith)) {
      forgetRefusals(); // the count is of these credentials; an access token changes by itself
    }
    refusedWith = signingInWith;
    signInsRefused++;
    if (refusedSince == null) {
      refusedSince = began;
    }
    String advice = advice(host, e);
    String refused = service + " refused the sign-in";
    String why = " (" + Why.inBrackets(e) + ")";
    notBefore = null; // the service answered: what is waited for now is the next try
    if (!ReleasedSpan.ends(every)) {
      if (!refusedNoEnd) {
        refusedNoEnd = true;
        refusedAlarm =
            "The sign-in at "
                + service
                + " is still being refused; the trigger tries again every "
                + ReleasedSpan.words(every)
                + ". "
                + (signingInWith == null
                    ? "The service may need signing in again."
                    : advice != null
                    ? advice
                    : name == null
                        ? "Sign the service in again in Settings › Services."
                        : "Correct the " + name + " in Settings › Services.")
                + why;
        host.log().warn(refusedAlarm); // once, not at every try
      }
      host.alarm(refusedAlarm);
      return;
    }
    Duration elapsed = Duration.between(refusedSince, began);
    if (signInsRefused < GIVE_UP_AFTER || elapsed.compareTo(ReleasedSpan.of(every)) < 0) {
      Duration wait = ReleasedSpan.waitAfter(signInsRefused, elapsed, every);
      nextTry = wait.compareTo(every) > 0 ? began.plus(wait) : null;
      refusedAlarm =
          refused
              + (advice != null
                  ? ". " + advice
                  : signingInWith == null || name == null
                  ? ": the service may need signing in again"
                  : ": check the " + name + " in Settings › Services") // it may pass by itself
              + why;
      host.alarm(refusedAlarm);
      host.log()
          .warn(
              refusedAlarm
                  + " (try "
                  + signInsRefused
                  + " of "
                  + Math.max(GIVE_UP_AFTER, signInsRefused + 1)
                  + " before the trigger stops polling, next in about "
                  + KitHttp.words(wait)
                  + ")");
      return;
    }
    nextTry = null;
    if (signingInWith != null) {
      // Not hard failed: such a trigger gets no ticks, so it would not see the correction.
      gaveUp = true;
      // Short: Modcron cuts an alarm at 200 characters, and both ways out must stay readable. The
      // cause stands last; the log has it whole.
      refusedAlarm =
          refused
              + " "
              + signInsRefused
              + " times. "
              + (advice != null
                  ? advice
                      + " The trigger then goes on by itself. If that is not the cause, reset the"
                      + " node."
                  : name == null
                  ? "Sign the service in again in Settings › Services; the trigger then goes on by"
                      + " itself."
                  : "Correct the "
                      + name
                      + " in Settings › Services; the trigger then goes on by itself. If it is right,"
                      + " reset the node.")
              + why;
      host.alarm(refusedAlarm);
      host.log().error(refusedAlarm, null);
      return;
    }
    // Never host.fail, on any server: Modcron starts a failed trigger again by itself, several
    // times, which would sign in again each time and end the alarm.
    gaveUp = true;
    // Modcron cuts a long alarm at its end, so what to do stands before the cause.
    String stopped = "Polling has stopped: " + refused + " " + signInsRefused + " times.";
    String locks = " More tries could lock the account." + why;
    String text = stopped + " Sign the service in again, then reset the node." + locks;
    // A server that hard fails the node puts its own words first, which leaves less room for ours.
    if (!hardFailed(host, "Sign the service in again first. " + stopped + locks)) {
      host.log().error(text, null); // a server that hard fails the node logs the words itself
      host.alarm(text);
    }
  }

  /** Whether the server took the stop for good; it then raises its own alarm with these words. */
  private boolean hardFailed(TriggerHost<C> host, String why) {
    MethodHandle hardFail = hardFail();
    if (hardFail == null) {
      return false;
    }
    try {
      hardFail.invoke(host, why);
      return true;
    } catch (UnsupportedOperationException e) {
      return false; // the Node API's default: this host has the method but does not do it
    } catch (RuntimeException | Error t) {
      throw t;
    } catch (Throwable t) {
      throw new IllegalStateException(t);
    }
  }

  /** The server's stop for good, or null. Overridden only by the kit's tests. */
  MethodHandle hardFail() {
    return HARD_FAIL;
  }

  /** The public method {@code void hardFail(String)} of a type, or null if it has none. */
  static MethodHandle hardFailIn(Class<?> type) {
    try {
      return MethodHandles.publicLookup()
          .findVirtual(type, "hardFail", MethodType.methodType(void.class, String.class));
    } catch (NoSuchMethodException | IllegalAccessException e) {
      return null;
    }
  }

  private void operatorMustChange(TriggerHost<C> host, Duration every, Instant began, Throwable e) {
    operatorTries++;
    String service = serviceName(host.config());
    host.alarm(
        "Polling "
            + service
            + " needs a change by an operator. Still trying; it goes on by itself after that. ("
            + Why.inBrackets(e)
            + ")"); // the cause last: Modcron cuts an alarm at 200 characters
    Duration wait = backoff(operatorTries, MAX_STUCK_WAIT);
    JsonNode u = unsaved;
    host.log()
        .warn(
            "Polling "
                + service
                + " failed at "
                + describe(u != null ? u : host.context(Context.Level.NODE).get(PLACE_KEY))
                + " (try "
                + operatorTries
                + ", next in about "
                + KitHttp.words(wait.compareTo(every) > 0 ? wait : every)
                + "): "
                + Why.of(e));
    waitAfter(began, wait, every);
  }

  private void busy(TriggerHost<C> host, Throwable e) {
    String service = serviceName(host.config());
    String text =
        switch (e) {
          case ContextFull f -> RefusalAlarm.of(service, f);
          case Overloaded o -> RefusalAlarm.of(service, o, o == refusedMessage);
          // a plugin's own trouble() may sort another failure as BUSY
          default ->
              "Polling "
                  + service
                  + " was refused room and tries again at the next poll. ("
                  + Why.inBrackets(e)
                  + ")";
        };
    refusedMessage = null;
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

  /**
   * What makes two failures the same cause for the alarm: a call's kind and status, not its words,
   * which may hold a request id; for others their class and their words, less each word with a digit
   * in it (a port, an id, a time), so a number that changes with each try makes no new alarm.
   */
  static String errorKey(Throwable e) {
    if (e instanceof CallFailed f) {
      return "call " + f.kind() + " " + f.status();
    }
    return e.getClass().getName() + ": " + Why.of(e).replaceAll("\\S*\\d\\S*", "#");
  }

  /**
   * 2, 4, 8 … s after the n-th failure of a kind, spread by {@link #jitter}, at most {@code max}:
   * the growth ends at {@code max} / {@value #MOST_JITTER}, so the longest waits are spread too.
   */
  Duration backoff(int n, Duration max) {
    long grown = 1000L << Math.min(Math.max(n, 1), 20);
    return Duration.ofMillis((long) (Math.min(grown, max.toMillis() / MOST_JITTER) * jitter()));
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
