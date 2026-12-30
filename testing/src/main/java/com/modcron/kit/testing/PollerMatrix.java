// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import com.modcron.engine.NodeReport;
import com.modcron.kit.KitHttp;
import com.modcron.kit.PollingTrigger;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.FakeService.Seen;
import com.modcron.node.Message;
import com.modcron.node.NodeStatus;
import com.modcron.node.TriggerHost;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The outage, sign-in, operator and upgrade matrix, to run against any {@link PollingTrigger} in a
 * real engine ({@code NodeHarness}) and a {@link FakeService}. For each case it breaks the
 * trigger's poll call (or its token, or disables it) while a new item waits, moves the clock seven
 * intervals on, mends it, moves the clock past any wait, and checks what the trigger showed and
 * that the item was sent exactly once:
 *
 * <ul>
 *   <li><b>Outage</b> (429, 500, 503, a dropped connection, an answer that is not JSON, the token's
 *       provider unreachable): enabled throughout, no crash, the alarm raised; afterwards
 *       the alarm is over and the item sent.
 *   <li><b>An operator must change something</b> (400, 403, an answer over the cap): the same, with
 *       an alarm that says so from the first poll on.
 *   <li><b>Not signed in</b> (the server's {@code NeedsSigningIn}): enabled throughout, the service
 *       not called, an alarm that says so from the first poll on; after the sign-in, with no start
 *       by hand, the alarm over and the item sent.
 *   <li><b>Refused sign-in</b> (401): the alarm from the first poll on; after five polls, spread over
 *       {@code PollingTrigger.givesUpAfter}, the service is not asked again, with no crash and the alarm standing, which says that the
 *       trigger goes on by itself once the sign-in is corrected ({@code PollingTrigger.signsInWith}
 *       is written). With an {@link #account}, whose token the row then changes, it must do so, and
 *       not send the refused call again as it was (the old token). Without one the node is started
 *       again, so a trigger that keeps an old password is <b>not</b> found here: test that yourself.
 *       The alarm is over and the item sent. For a trigger that does not
 *       sign in, say {@link #noSignIn()}: it stops until it is started again (hard failed where the
 *       server's {@code TriggerHost} has {@code hardFail}). At an {@link #interval} of 150 s or more
 *       it must not stop at all.
 *   <li><b>Disabled</b> while the item arrives: nothing sent; after the enable, the item.
 *   <li><b>First run in an outage</b>: alarm, no crash; afterwards it starts.
 *   <li><b>Upgrade</b>: a restart between two items (a server upgrade, a deploy) sends each once.
 * </ul>
 *
 * <p>For a trigger in long-poll mode ({@code PollingTrigger.longPolls}), say {@link #longPolls()}:
 * the rows above then tick on the trigger's interval, the step of its retries in trouble, as for
 * any poller, and three rows more check the loop in real time:
 *
 * <ul>
 *   <li><b>At once</b>: a new item is sent without a tick.
 *   <li><b>No busy loop</b>: a service answering "nothing" at once is asked at most about once a
 *       second.
 *   <li><b>Quick stop</b>: a poll the service holds open is ended at once by a disable.
 * </ul>
 *
 * <pre>{@code
 * PollerMatrix.of(MyIn.class)
 *     .harness(fake -> NodeHarness.of(TestMyIn.class)
 *         .config(Map.of("base", fake.base(), "account", "acc"))
 *         .service("acc", new MyAccount("id")).accessToken("acc", "tok"))
 *     .script(fake -> fake.on("GET", "/updates", seen -> myFeed.answer(seen)))
 *     .pollCall("GET", "/updates")
 *     .newItem(fake -> myFeed.add("new1"))
 *     .itemId(m -> m.payload().path("id").asString())
 *     .account("acc")
 *     .run();
 * }</pre>
 *
 * <p>Give it a test subclass of the trigger whose {@code waits()} does not wait (the harness's
 * clock stands still while a call waits in real time), and a {@link #newItem} that makes the same
 * item appear in a fresh fake each case. The cases run one after the other; {@link #run} throws an
 * {@link AssertionError} naming every row that failed, with the whole table.
 */
public final class PollerMatrix {

  /** What a case must show. */
  public enum Expect {
    OUTAGE,
    SIGN_IN,
    NOT_SIGNED_IN,
    OPERATOR_MUST_CHANGE,
    /**
     * The same as {@link #OPERATOR_MUST_CHANGE}.
     *
     * @deprecated use {@link #OPERATOR_MUST_CHANGE}
     */
    @Deprecated
    STUCK,
    DISABLED,
    FIRST_RUN_OUTAGE,
    UPGRADE,
    /** Long-poll mode: a new item is sent without a tick. */
    LONG_POLL_AT_ONCE,
    /** Long-poll mode: a service answering "nothing" at once is not asked again and again. */
    LONG_POLL_NO_BUSY_LOOP,
    /** Long-poll mode: a disable ends a poll the service holds open at once. */
    LONG_POLL_QUICK_STOP
  }

  /** One case: its name, what it must show, and how it breaks the trigger. */
  public record Case(String name, Expect expect, Breakage breakage) {}

  /** How a case breaks the trigger while it runs, and mends it. */
  public interface Breakage {
    void breakIt(FakeService fake, NodeHarness h, PollerMatrix m);

    default void mend(FakeService fake, NodeHarness h, PollerMatrix m) {
      fake.clearOverrides();
    }

    /** Broken from the start (the first run), not after it. */
    default boolean fromTheStart() {
      return false;
    }
  }

  /** One row of the result. */
  public record Row(
      Case c,
      NodeStatus statusDuring,
      long crashesDuring,
      boolean alarmDuring,
      int sentDuring,
      NodeStatus statusAfter,
      boolean alarmAfter,
      List<String> sent,
      String problem) {
    public String line() {
      return String.format(
          "%-36s %-16s | during: %s crashes=%d alarm=%s sent=%d | after: %s alarm=%s sent=%s%s",
          c.name(),
          c.expect(),
          statusDuring,
          crashesDuring,
          alarmDuring,
          sentDuring,
          statusAfter,
          alarmAfter,
          sent,
          problem == null ? "" : "  <-- " + problem);
    }
  }

  /** By presence, as the trigger itself decides: the kit is built for an older Node API. */
  private static final boolean SERVER_HARD_FAILS =
      Arrays.stream(TriggerHost.class.getMethods())
          .anyMatch(
              m ->
                  m.getName().equals("hardFail")
                      && Arrays.equals(m.getParameterTypes(), new Class<?>[] {String.class}));

  private final Class<?> type;
  private Function<FakeService, NodeHarness.Builder> harness;
  private Consumer<FakeService> script = f -> {};
  private String pollMethod;
  private String pollPath;
  private Function<FakeService, String> newItem;
  private Function<Message, String> itemId = m -> m.payload().path("id").asString();
  private String account;
  private Duration interval = Duration.ofSeconds(60);
  private long answerCap = KitHttp.NO_ANSWER_CAP;
  private String output = "out";
  private boolean longPolls;
  private boolean signsIn = true;
  private final List<Case> extra = new ArrayList<>();

  private PollerMatrix(Class<?> type) {
    this.type = type;
  }

  /** The matrix for this trigger type (for the rows' names). */
  public static PollerMatrix of(Class<?> type) {
    return new PollerMatrix(type);
  }

  /** The harness for a fresh fake: the trigger (a test subclass), its config and services. */
  public PollerMatrix harness(Function<FakeService, NodeHarness.Builder> harness) {
    this.harness = harness;
    return this;
  }

  /** The fake's scripts: how the service answers when nothing is broken. */
  public PollerMatrix script(Consumer<FakeService> script) {
    this.script = script;
    return this;
  }

  /** The call each poll makes, which the cases break. */
  public PollerMatrix pollCall(String method, String path) {
    this.pollMethod = method;
    this.pollPath = path;
    return this;
  }

  /** Makes one new item wait at the service; returns its id, as {@link #itemId} reads it. */
  public PollerMatrix newItem(Function<FakeService, String> newItem) {
    this.newItem = newItem;
    return this;
  }

  /** How an item's id is read from the message the trigger sends (default {@code payload.id}). */
  public PollerMatrix itemId(Function<Message, String> itemId) {
    this.itemId = itemId;
    return this;
  }

  /** The OAuth service the trigger signs in with: adds the token cases. */
  public PollerMatrix account(String serviceName) {
    this.account = serviceName;
    return this;
  }

  /** The trigger does not sign in at its service, so {@code signsInWith} is not written. */
  public PollerMatrix noSignIn() {
    this.signsIn = false;
    return this;
  }

  /** The trigger's interval in the harness's config (default 60 s). */
  public PollerMatrix interval(Duration every) {
    this.interval = every;
    return this;
  }

  /** The trigger's answer cap, if it sets one (an answer has none by default). */
  public PollerMatrix answerCap(long bytes) {
    this.answerCap = bytes;
    return this;
  }

  /** The output items leave by (default {@code out}). */
  public PollerMatrix output(String output) {
    this.output = output;
    return this;
  }

  /**
   * The trigger is in long-poll mode: adds the rows that check the loop (at once, no busy loop,
   * quick stop). The standard rows tick on {@link #interval}, the trigger's step in trouble.
   */
  public PollerMatrix longPolls() {
    this.longPolls = true;
    return this;
  }

  /** A case of the plugin's own, beside the standard ones. */
  public PollerMatrix add(Case c) {
    extra.add(c);
    return this;
  }

  /** The standard cases for this matrix's settings. */
  public List<Case> cases() {
    List<Case> cases = new ArrayList<>();
    cases.add(broken("poll call -> 400", Expect.OPERATOR_MUST_CHANGE, s -> Answer.status(400, "bad request")));
    cases.add(broken("poll call -> 401", Expect.SIGN_IN, s -> Answer.status(401, "who?")));
    cases.add(
        broken(
            "poll call -> 403",
            Expect.OPERATOR_MUST_CHANGE,
            s -> Answer.status(403, "no rights")));
    cases.add(broken("poll call -> 429", Expect.OUTAGE, s -> Answer.status(429, "slow down")));
    cases.add(broken("poll call -> 500", Expect.OUTAGE, s -> Answer.status(500, "oops")));
    cases.add(broken("poll call -> 503", Expect.OUTAGE, s -> Answer.status(503, "down")));
    cases.add(broken("poll call -> connection dropped", Expect.OUTAGE, s -> Answer.dropped()));
    if (answerCap != KitHttp.NO_ANSWER_CAP) {
      cases.add(
          broken(
              "poll call -> 200 over the answer cap",
              Expect.OPERATOR_MUST_CHANGE,
              s -> Answer.generated("{\"x\":\"", answerCap + 1, "\"}")));
    } else {
      // no cap: an answer is read as far as the server has room; a large JSON answer cut short
      // takes the row's place (the same count of rows either way)
      cases.add(
          broken(
              "poll call -> 200 JSON cut short",
              Expect.OUTAGE,
              s -> Answer.generated("{\"x\":\"", 1 << 20, "")));
    }
    cases.add(
        broken(
            "poll call -> 200 not JSON",
            Expect.OUTAGE,
            s -> Answer.status(200, "<html>").header("Content-Type", "text/html")));
    if (account != null) {
      cases.add(
          new Case(
              "token: needs signing in",
              Expect.NOT_SIGNED_IN,
              new Breakage() {
                @Override
                public void breakIt(FakeService f, NodeHarness h, PollerMatrix m) {
                  h.accessTokenNeedsSigningIn(account);
                }

                @Override
                public void mend(FakeService f, NodeHarness h, PollerMatrix m) {
                  h.accessToken(account, "tok-mended");
                }
              }));
      cases.add(
          new Case(
              "token: provider unreachable",
              Expect.OUTAGE,
              new Breakage() {
                @Override
                public void breakIt(FakeService f, NodeHarness h, PollerMatrix m) {
                  h.accessTokenFails(account, "Refreshing the token failed: connect timed out");
                }

                @Override
                public void mend(FakeService f, NodeHarness h, PollerMatrix m) {
                  h.accessToken(account, "tok-mended");
                }
              }));
    }
    cases.add(
        new Case(
            "disabled while the item arrives",
            Expect.DISABLED,
            new Breakage() {
              @Override
              public void breakIt(FakeService f, NodeHarness h, PollerMatrix m) {
                h.disable();
              }

              @Override
              public void mend(FakeService f, NodeHarness h, PollerMatrix m) {
                h.enable();
              }
            }));
    cases.add(
        new Case(
            "first run -> 503, then mended",
            Expect.FIRST_RUN_OUTAGE,
            new Breakage() {
              @Override
              public void breakIt(FakeService f, NodeHarness h, PollerMatrix m) {
                f.override(pollMethod, pollPath, s -> Answer.status(503, "down"));
              }

              @Override
              public boolean fromTheStart() {
                return true;
              }
            }));
    cases.add(
        new Case(
            "restart (an upgrade) between two items",
            Expect.UPGRADE,
            new Breakage() {
              @Override
              public void breakIt(FakeService f, NodeHarness h, PollerMatrix m) {}
            }));
    if (longPolls) {
      Breakage none = (f, h, m) -> {};
      cases.add(new Case("long poll: a new item at once", Expect.LONG_POLL_AT_ONCE, none));
      cases.add(
          new Case(
              "long poll: 'nothing' at once, no busy loop", Expect.LONG_POLL_NO_BUSY_LOOP, none));
      cases.add(
          new Case(
              "long poll: a held poll, then a disable",
              Expect.LONG_POLL_QUICK_STOP,
              (f, h, m) -> f.override(pollMethod, pollPath, x -> Answer.silent())));
    }
    cases.addAll(extra);
    return cases;
  }

  private Case broken(String name, Expect expect, Function<Seen, Answer> answer) {
    return new Case(name, expect, (fake, h, m) -> fake.override(pollMethod, pollPath, answer));
  }

  /** Runs every case and returns the rows. */
  public List<Row> rows() throws Exception {
    Objects.requireNonNull(harness, "harness(...) is needed");
    Objects.requireNonNull(newItem, "newItem(...) is needed");
    Objects.requireNonNull(pollPath, "pollCall(...) is needed");
    List<Row> rows = new ArrayList<>();
    for (Case c : cases()) {
      rows.add(run(c));
    }
    return rows;
  }

  /**
   * Runs every case and checks it.
   *
   * @throws AssertionError naming every row that failed, with the whole table
   */
  public List<Row> run() throws Exception {
    List<Row> rows = rows();
    String table = table(rows);
    if (rows.stream().anyMatch(r -> r.problem() != null)) {
      throw new AssertionError(
          "The poller matrix of " + type.getSimpleName() + " failed:\n" + table);
    }
    return rows;
  }

  /** The rows as a table, one line each. */
  public static String table(List<Row> rows) {
    StringBuilder b = new StringBuilder();
    for (Row r : rows) {
      b.append(r.line()).append('\n');
    }
    return b.toString();
  }

  private Row run(Case c) throws Exception {
    try {
      return runOnce(c);
    } finally {
      // no round of this row ends during the next
      Ticks.await(PollingTrigger::noRoundUnderWay, "the row's last round to end");
    }
  }

  private Row runOnce(Case c) throws Exception {
    try (FakeService fake = FakeService.start()) {
      script.accept(fake);
      if (c.breakage().fromTheStart()) {
        c.breakage().breakIt(fake, null, this);
      }
      try (NodeHarness h = startAndWait(harness.apply(fake))) {
        switch (c.expect()) {
          case LONG_POLL_AT_ONCE, LONG_POLL_NO_BUSY_LOOP, LONG_POLL_QUICK_STOP -> {
            return longPollRow(c, fake, h);
          }
          default -> {}
        }
        String id = newItem.apply(fake);
        if (c.expect() == Expect.UPGRADE) {
          tick(h);
          h.restart();
          Ticks.awaitQuiet();
          String second = newItem.apply(fake);
          tick(h);
          List<String> sent = sent(h);
          String problem =
              sent.equals(List.of(id, second))
                  ? null
                  : "expected " + List.of(id, second) + " each once";
          NodeReport r = h.report();
          return new Row(
              c,
              r.status(),
              r.crashes(),
              h.alarm() != null,
              sent.size(),
              r.status(),
              h.alarm() != null,
              sent,
              problem);
        }
        if (!c.breakage().fromTheStart()) {
          c.breakage().breakIt(fake, h, this);
        }
        boolean alarmDuring = false;
        boolean alarmFromTheFirst = false;
        int askedAtTheFirst = 0;
        boolean noEnd = PollingTrigger.givesUpAfter(interval).isEmpty();
        int ticks = c.expect() == Expect.SIGN_IN ? untilItGivesUp() : 7;
        for (int i = 0; i < ticks; i++) {
          tick(h);
          alarmDuring |= h.alarm() != null;
          if (i == 0) {
            alarmFromTheFirst = alarmDuring;
            askedAtTheFirst = asked(fake);
          }
        }
        String standing = h.alarm() == null ? "" : h.alarm().text();
        boolean called = c.expect() == Expect.NOT_SIGNED_IN && asked(fake) > askedAtTheFirst;
        boolean askedAgain = false;
        if (c.expect() == Expect.SIGN_IN) {
          int asked = asked(fake);
          for (int i = 0; i < 2; i++) {
            h.advance(PollingTrigger.MAX_OUTAGE_WAIT); // past any wait between two tries
            Ticks.awaitQuiet();
          }
          askedAgain = asked(fake) > asked;
        }
        NodeReport during = h.report();
        int sentDuring = sent(h).size();
        c.breakage().mend(fake, h, this);
        boolean goesOn = standing.contains("goes on by itself");
        List<FakeService.Seen> refused = fake.seen(pollMethod, pollPath);
        boolean corrected = c.expect() == Expect.SIGN_IN && (goesOn || noEnd) && account != null;
        if (c.expect() == Expect.SIGN_IN) {
          if (corrected) {
            h.accessToken(account, "tok-corrected");
          } else if (!noEnd) {
            h.restart(); // it gave up: a person starts it again
            Ticks.awaitQuiet();
          }
        }
        for (int i = 0; i < 3; i++) {
          h.advance(PollingTrigger.MAX_OUTAGE_WAIT); // past any wait, and a crash's restart
          Ticks.awaitQuiet();
        }
        NodeReport after = h.report();
        List<String> sent = sent(h);
        boolean alarmAfter = h.alarm() != null;
        String problem =
            check(c.expect(), signsIn || noEnd, during, alarmDuring, sentDuring, after, alarmAfter, sent, id);
        if (askedAgain && !noEnd) {
          problem = and(problem, "asked again after giving up");
        }
        if (c.expect() == Expect.SIGN_IN && noEnd && !askedAgain) {
          problem = and(problem, "gave up, at an interval at which it must not");
        }
        if (c.expect() == Expect.SIGN_IN && signsIn && !noEnd && !goesOn) {
          problem =
              and(
                  problem,
                  "stops until it is started again: write signsInWith, or say noSignIn() if it does"
                      + " not sign in");
        }
        if (corrected && sentAsBefore(refused, fake.seen(pollMethod, pollPath))) {
          problem = and(problem, "signs in with the old token after the correction");
        }
        if (called) {
          problem = and(problem, "called while not signed in");
        }
        if (c.expect() == Expect.NOT_SIGNED_IN && !standing.contains("is not signed in")) {
          problem = and(problem, "the alarm does not say that the service is not signed in");
        }
        if (fromTheFirst(c.expect()) && !alarmFromTheFirst) {
          problem = and(problem, "no alarm at the first poll");
        }
        if (fromTheFirst(c.expect()) && standing.isEmpty()) {
          problem = and(problem, "the alarm did not stand");
        }
        if (fromTheFirst(c.expect())
            && c.expect() != Expect.SIGN_IN
            && c.expect() != Expect.NOT_SIGNED_IN
            && !standing.contains("needs a change by an operator")) {
          problem = and(problem, "the alarm does not say an operator must change something");
        }
        return new Row(
            c,
            during.status(),
            during.crashes(),
            alarmDuring,
            sentDuring,
            after.status(),
            alarmAfter,
            sent,
            problem);
      }
    }
  }

  /** Whether a call after the first {@code before} ones is the last of those again, unchanged. */
  private static boolean sentAsBefore(
      List<FakeService.Seen> before, List<FakeService.Seen> all) {
    if (before.isEmpty()) {
      return false;
    }
    FakeService.Seen last = before.getLast();
    return all.stream()
        .skip(before.size())
        .anyMatch(s -> s.query().equals(last.query()) && s.headers().equals(last.headers()));
  }

  /** Ticks until a trigger whose sign-in is refused has given up: each of its waits ends at one. */
  private int untilItGivesUp() {
    return PollingTrigger.givesUpAfter(interval)
        .map(span -> (int) span.dividedBy(interval) + PollingTrigger.GIVE_UP_AFTER)
        .orElse(7);
  }

  private int asked(FakeService fake) {
    return fake.seen(pollMethod, pollPath).size();
  }

  private static boolean fromTheFirst(Expect e) {
    return e == Expect.SIGN_IN
        || e == Expect.NOT_SIGNED_IN
        || e == Expect.OPERATOR_MUST_CHANGE
        || e == Expect.STUCK;
  }

  private static String and(String problem, String more) {
    return problem == null ? more : problem + "; " + more;
  }

  /** A long-poll row, in real time: the harness's clock stands still. */
  private Row longPollRow(Case c, FakeService fake, NodeHarness h) {
    String problem = null;
    switch (c.expect()) {
      case LONG_POLL_AT_ONCE -> {
        String id = newItem.apply(fake);
        Ticks.await(() -> !sent(h).isEmpty(), "the new item, with no tick");
        Ticks.sleep(300);
        if (!sent(h).equals(List.of(id))) problem = "expected " + id + " sent once";
      }
      case LONG_POLL_NO_BUSY_LOOP -> {
        int before = fake.seen(pollMethod, pollPath).size();
        Ticks.sleep(3_000);
        int asked = fake.seen(pollMethod, pollPath).size() - before;
        if (asked > 4) problem = "asked " + asked + " times in 3 s";
        if (asked < 1) problem = "not asked again in 3 s";
      }
      case LONG_POLL_QUICK_STOP -> {
        int before = fake.seen(pollMethod, pollPath).size();
        c.breakage().breakIt(fake, h, this);
        Ticks.await(
            () -> fake.seen(pollMethod, pollPath).size() > before, "a poll the service holds");
        Ticks.sleep(200);
        long t0 = System.nanoTime();
        h.disable();
        Ticks.await(PollingTrigger::noRoundUnderWay, "the held poll to end");
        long ms = (System.nanoTime() - t0) / 1_000_000;
        if (ms > 2_000) problem = "the disable took " + ms + " ms";
        fake.clearOverrides();
        h.enable();
        Ticks.awaitQuiet();
      }
      default -> throw new IllegalStateException(c.expect().toString());
    }
    NodeReport r = h.report();
    List<String> sent = sent(h);
    return new Row(
        c, r.status(), r.crashes(), h.alarm() != null, sent.size(), r.status(), h.alarm() != null,
        sent, problem == null && r.crashes() != 0 ? "crashed" : problem);
  }

  private static String check(
      Expect expect,
      boolean signsIn,
      NodeReport during,
      boolean alarmDuring,
      int sentDuring,
      NodeReport after,
      boolean alarmAfter,
      List<String> sent,
      String id) {
    List<String> problems = new ArrayList<>();
    switch (expect) {
      case OUTAGE, FIRST_RUN_OUTAGE, SIGN_IN, NOT_SIGNED_IN, OPERATOR_MUST_CHANGE, STUCK -> {
        NodeStatus wanted =
            expect == Expect.SIGN_IN && !signsIn && SERVER_HARD_FAILS
                ? NodeStatus.HARD_FAILED
                : NodeStatus.ENABLED;
        if (during.status() != wanted) problems.add("not " + wanted + " during");
        if (during.crashes() != 0) problems.add("crashed during");
        if (!alarmDuring) problems.add("no alarm during");
      }
      case DISABLED -> {
        if (during.status() != NodeStatus.DISABLED) problems.add("not disabled during");
      }
      case UPGRADE -> {}
    }
    if (sentDuring != 0) problems.add("sent while broken");
    if (after.status() != NodeStatus.ENABLED) problems.add("not enabled after");
    if (alarmAfter) problems.add("alarm still raised after");
    if (expect == Expect.FIRST_RUN_OUTAGE) {
      // A trigger whose first run starts from now does not send what came before it.
      if (sent.size() > 1 || (!sent.isEmpty() && !sent.equals(List.of(id)))) {
        problems.add("expected " + id + " at most once");
      }
    } else if (!sent.equals(List.of(id))) {
      problems.add("expected " + id + " sent once");
    }
    return problems.isEmpty() ? null : String.join("; ", problems);
  }

  private List<String> sent(NodeHarness h) {
    h.awaitHandled(0); // a trigger handles none; this waits for its outputs to be collected
    return h.received(output).stream().map(itemId).toList();
  }

  private NodeHarness startAndWait(NodeHarness.Builder b) {
    long before = PollingTrigger.roundsEnded();
    NodeHarness h = b.start();
    Ticks.await(
        () -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay(),
        "the poll at start");
    return h;
  }

  /**
   * One interval on: the harness runs the tick's round on this thread. In long-poll mode the tick
   * does nothing while the loop polls, so it also waits for the next poll, the loop's (within a
   * second) or the tick's own once in trouble.
   */
  private void tick(NodeHarness h) {
    long before = PollingTrigger.roundsEnded();
    h.advance(interval);
    if (longPolls && h.report().status() == NodeStatus.ENABLED) {
      // at most a little over the loop's gap: a trigger waiting out trouble does not poll
      Ticks.awaitUpTo(
          () -> PollingTrigger.roundsEnded() > before,
          PollingTrigger.MIN_LONG_POLL_GAP.plusSeconds(2));
    }
    Ticks.awaitQuiet();
  }

  /** Waiting for the trigger's rounds in real time. */
  static final class Ticks {
    private Ticks() {}

    static void await(java.util.function.BooleanSupplier done, String what) {
      long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
      while (!done.getAsBoolean()) {
        if (System.nanoTime() > end) {
          throw new AssertionError("Waited 20 s for " + what);
        }
        sleep(5);
      }
    }

    /** Waits until done, at most this long; no failure when it is not. */
    static void awaitUpTo(java.util.function.BooleanSupplier done, Duration limit) {
      long end = System.nanoTime() + limit.toNanos();
      while (!done.getAsBoolean() && System.nanoTime() < end) {
        sleep(5);
      }
    }

    /**
     * Waits until no round has ended for a short while: in long-poll mode the loop's polls run on a
     * thread of the trigger's own.
     */
    static void awaitQuiet() {
      long last = PollingTrigger.roundsEnded();
      long quietSince = System.nanoTime();
      long end = quietSince + Duration.ofSeconds(20).toNanos();
      while (System.nanoTime() - quietSince < Duration.ofMillis(150).toNanos()
          || !PollingTrigger.noRoundUnderWay()) {
        if (System.nanoTime() > end) {
          return;
        }
        sleep(10);
        long now = PollingTrigger.roundsEnded();
        if (now != last) {
          last = now;
          quietSince = System.nanoTime();
        }
      }
    }

    static void sleep(long ms) {
      try {
        Thread.sleep(ms);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError(e);
      }
    }
  }
}
