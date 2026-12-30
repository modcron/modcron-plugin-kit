// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.StandIn.Reply;
import com.modcron.node.Context;
import com.modcron.node.NodeStatus;
import com.modcron.node.NodeType;
import com.modcron.node.TriggerHost;
import com.modcron.testing.NodeHarness;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A refused sign-in is not tried again with the same credentials, and is tried again when they
 * change. A trigger that had given up once needed a reset after the password was corrected.
 */
class SameCredentialsTest {
  record Login(String user, String password) {}

  /** The service's settings, as a person last saved them; null: they cannot be read. */
  static volatile Login login;

  StandIn standIn;
  Feed.Service feed;

  /** What the service takes. */
  volatile String right = "right-password";

  /** The server holds no sign-in for the service. */
  static volatile boolean signedOut;

  /** The service answers "not now" to all. */
  volatile boolean down;

  /** Run by the service before it answers a refused call. */
  volatile Runnable whileRefusing = () -> {};

  @NodeType(id = "kit-feed-login", name = "Feed In", category = "triggers")
  public static class LoginIn extends Feed.In {
    @Override
    protected Record signsInWith(TriggerHost<Config> host) throws Exception {
      if (signedOut) {
        throw new com.modcron.node.NeedsSigningIn("acc", "signed out");
      }
      if (login == null) {
        throw new IllegalStateException("no such service");
      }
      return login;
    }

    @Override
    protected void started(TriggerHost<Config> host) {
      http = KitHttp.of(host, host.config().base()).service("Feed").waits(waits()).build();
    }

    @Override
    protected Page poll(Poll<Config> poll) throws Exception {
      Login now = login;
      if (now == null) {
        throw new com.modcron.node.NodeError("There is no service 'acc'");
      }
      long after = poll.firstRun() ? 0 : poll.place().asLong();
      KitRequest get =
          KitRequest.get("/updates").query("after", "" + after).basic(now.user(), now.password());
      try (KitAnswer a = http.send(get)) {
        var body = a.json();
        List<Page.Item> items = new java.util.ArrayList<>();
        for (var item : body.path("items")) {
          items.add(item(item));
        }
        return new Page(items, body.path("next"), body.path("more").asBoolean());
      }
    }
  }

  /** The same for a service that is signed in again rather than corrected. */
  @NodeType(id = "kit-feed-login-oauth", name = "Feed In", category = "triggers")
  public static class SignedInAgain extends LoginIn {
    @Override
    protected String credentialName(Config c) {
      return null;
    }
  }

  /** A service without a password, which most servers refuse and some take. */
  @NodeType(id = "kit-feed-login-none", name = "Feed In", category = "triggers")
  public static class NoPassword extends LoginIn {
    @Override
    protected String refusedAdvice(TriggerHost<Config> host, Throwable refusal) {
      if (login.password().equals("broken")) {
        throw new IllegalStateException("cannot say it");
      }
      return login.password().isEmpty()
          ? "The service has no password: set one in Settings › Services."
          : null;
    }
  }

  @BeforeEach
  void up() throws Exception {
    standIn = new StandIn();
    feed = new Feed.Service();
    login = new Login("me", right);
    signedOut = false;
    standIn.handler(
        a -> {
          if (down) {
            return Reply.of(503, "down");
          }
          String wanted =
              "Basic "
                  + java.util.Base64.getEncoder()
                      .encodeToString(
                          ("me:" + right).getBytes(java.nio.charset.StandardCharsets.UTF_8));
          if (!wanted.equals(a.header("Authorization"))) {
            whileRefusing.run();
            return Reply.of(401, "who?");
          }
          return feed.answer(a);
        });
  }

  @AfterEach
  void down() {
    standIn.close();
    PollingTriggerTest.await(PollingTrigger::noRoundUnderWay);
  }

  NodeHarness start(Class<? extends Feed.In> type) {
    return start(type, 60);
  }

  NodeHarness start(Class<? extends Feed.In> type, int pollSeconds) {
    return new PollingTriggerTest()
        .start(
            NodeHarness.of(type)
                .config(Map.of("base", standIn.base(), "pollSeconds", pollSeconds, "account", "acc"))
                .service("acc", new Feed.Account("me"))
                .startingAt(Instant.parse("2026-12-30T08:00:00Z")));
  }

  void ticks(NodeHarness h, int n) {
    for (int i = 0; i < n; i++) {
      PollingTriggerTest.tick(h);
    }
  }

  int calls() {
    return standIn.asked().size();
  }

  @Test
  void aCorrectedPasswordStartsATriggerThatGaveUpAndNothingIsMissedOrSentTwice() {
    feed.items.add("a");
    try (NodeHarness h = start(LoginIn.class)) {
      login = new Login("me", "wrong");
      feed.items.add("b");
      int before = calls();
      ticks(h, 30);
      assertThat(calls() - before).as("five tries, then no call at all").isEqualTo(5);
      assertThat(h.report().status()).isEqualTo(NodeStatus.ENABLED);
      assertThat(h.report().crashes()).isZero();
      assertThat(h.alarm().text())
          .startsWith(
              "Feed refused the sign-in 5 times. Correct the password or key in Settings ›"
                  + " Services; the trigger then goes on by itself. If it is right, reset the node. (");
      login = new Login("me", right);
      ticks(h, 1);
      assertThat(PollingTriggerTest.sent(h)).containsExactly("a", "b");
      assertThat(h.alarm()).isNull();
    }
  }

  @Test
  void aNewPasswordThatIsWrongTooGetsFiveTriesOfItsOwn() {
    try (NodeHarness h = start(LoginIn.class)) {
      login = new Login("me", "wrong");
      ticks(h, 24);
      int before = calls();
      login = new Login("me", "wrong again");
      ticks(h, 24);
      assertThat(calls() - before).isEqualTo(5);
      before = calls();
      login = new Login("you", "wrong again"); // another field of the service
      ticks(h, 24);
      assertThat(calls() - before).isEqualTo(5);
    }
  }

  @Test
  void aPasswordChangedBeforeTheFifthRefusalStartsTheCountAnew() {
    try (NodeHarness h = start(LoginIn.class)) {
      int before = calls();
      login = new Login("me", "wrong");
      ticks(h, 4);
      assertThat(calls() - before).as("the third try is minutes away").isEqualTo(2);
      login = new Login("me", "wrong again");
      ticks(h, 1);
      assertThat(calls() - before).as("the new one at once").isEqualTo(3);
      ticks(h, 30);
      assertThat(calls() - before).isEqualTo(2 + 5);
    }
  }

  /** The refused call was made with the old password: the new one must not be taken for it. */
  @Test
  void aPasswordCorrectedWhileThePollIsUnderWayIsTried() {
    try (NodeHarness h = start(LoginIn.class)) {
      feed.items.add("a");
      login = new Login("me", "wrong");
      ticks(h, 22);
      whileRefusing = () -> login = new Login("me", right);
      ticks(h, 1); // the fifth refusal
      assertThat(h.alarm().text()).startsWith("Feed refused the sign-in 5 times.");
      ticks(h, 1);
      assertThat(PollingTriggerTest.sent(h)).containsExactly("a");
      assertThat(h.alarm()).isNull();
    }
  }

  @Test
  void aStartOfTheNodeTriesFiveTimesAgain() {
    try (NodeHarness h = start(LoginIn.class)) {
      login = new Login("me", "wrong");
      ticks(h, 24);
      int before = calls();
      long rounds = PollingTrigger.roundsEnded();
      h.restart();
      PollingTriggerTest.await(
          () -> PollingTrigger.roundsEnded() > rounds && PollingTrigger.noRoundUnderWay());
      ticks(h, 24);
      assertThat(calls() - before).isEqualTo(5);
      assertThat(h.alarm().text()).startsWith("Feed refused the sign-in 5 times.");
    }
  }

  /** Settings that cannot be read are nothing new to sign in with. */
  @Test
  void aTriggerThatGaveUpMakesNoCallWhileTheServiceCannotBeRead() {
    try (NodeHarness h = start(LoginIn.class)) {
      feed.items.add("a");
      login = new Login("me", "wrong");
      ticks(h, 23);
      int before = calls();
      login = null;
      ticks(h, 3);
      assertThat(calls()).isEqualTo(before);
      assertThat(h.alarm().text()).startsWith("Feed refused the sign-in 5 times.");
      login = new Login("me", right);
      ticks(h, 1);
      assertThat(PollingTriggerTest.sent(h)).containsExactly("a");
    }
  }

  @Test
  void aServiceSignedInAgainIsNotSaidToHaveAPassword() {
    try (NodeHarness h = start(SignedInAgain.class)) {
      login = new Login("me", "wrong");
      ticks(h, 23);
      assertThat(h.alarm().text())
          .startsWith(
              "Feed refused the sign-in 5 times. Sign the service in again in Settings › Services;"
                  + " the trigger then goes on by itself. (");
    }
  }

  @Test
  void neitherThePasswordNorItsFingerprintIsWrittenAnywhere() {
    try (NodeHarness h = start(LoginIn.class)) {
      login = new Login("me", "wrong-s3cret");
      ticks(h, 24);
      List<String> written = new java.util.ArrayList<>(h.log());
      written.add(h.alarm().text());
      h.context(Context.Level.NODE).forEach((key, value) -> written.add(key + "=" + value));
      assertThat(written).anyMatch(l -> l.contains("refused the sign-in 5 times"));
      assertThat(written)
          .noneMatch(l -> l.contains("wrong-s3cret"))
          .as("no hash in hex or Base64")
          .noneMatch(l -> l.matches("(?s).*[0-9A-Za-z+/]{40,}.*"));
    }
  }

  /** No sooner over than in the released versions: 16 intervals and 331 s, here 1,291 s. */
  @Test
  void theFiveTriesAreSpreadOverTheReleasedSpan() {
    try (NodeHarness h = start(LoginIn.class)) {
      login = new Login("me", "wrong");
      List<Integer> triedAt = new java.util.ArrayList<>();
      for (int tick = 1; tick <= 60; tick++) {
        int before = calls();
        ticks(h, 1);
        if (calls() > before) {
          triedAt.add(tick);
        }
      }
      assertThat(triedAt).containsExactly(1, 2, 9, 16, 23);
    }
  }

  @Test
  void aPasswordCorrectedBetweenTwoTriesIsTriedAtTheNextTick() {
    try (NodeHarness h = start(LoginIn.class)) {
      login = new Login("me", "wrong");
      feed.items.add("a");
      ticks(h, 4);
      login = new Login("me", right);
      ticks(h, 1);
      assertThat(PollingTriggerTest.sent(h)).containsExactly("a");
      assertThat(h.alarm()).isNull();
    }
  }

  /** As in the released versions; the log says it once, not at every try. */
  @Test
  void atALongIntervalTheTriggerDoesNotGiveUp() {
    try (NodeHarness h = start(LoginIn.class, 900)) {
      login = new Login("me", "wrong");
      int before = calls();
      int said = loud(h);
      for (int i = 0; i < 20; i++) {
        tick(h, 900);
      }
      assertThat(calls() - before).isEqualTo(20);
      assertThat(h.report().status()).isEqualTo(NodeStatus.ENABLED);
      assertThat(h.alarm().text())
          .startsWith(
              "The sign-in at Feed is still being refused; the trigger tries again every 15"
                  + " minutes. Correct the password or key in Settings › Services. (");
      assertThat(loud(h) - said).as("one line for twenty tries").isEqualTo(1);
      feed.items.add("a");
      login = new Login("me", right);
      tick(h, 900);
      tick(h, 900);
      assertThat(PollingTriggerTest.sent(h)).containsExactly("a");
      assertThat(h.alarm()).isNull();
      assertThat(h.log())
          .filteredOn(l -> l.equals("The sign-in at Feed is no longer refused"))
          .hasSize(1);
    }
  }

  @Test
  void aRenewedAccessTokenGetsOneTryAndNothingNewIsSaid() {
    try (NodeHarness h = start(SignedInAgain.class)) {
      login = new Login("me", "wrong");
      ticks(h, 24);
      String alarm = h.alarm().text();
      int before = calls();
      int said = loud(h);
      login = new Login("me", "renewed, refused too");
      ticks(h, 30);
      assertThat(calls() - before).isEqualTo(1);
      assertThat(h.alarm().text()).isEqualTo(alarm);
      assertThat(loud(h)).isEqualTo(said);
      feed.items.add("a");
      login = new Login("me", right);
      ticks(h, 1);
      assertThat(PollingTriggerTest.sent(h)).containsExactly("a");
      assertThat(h.alarm()).isNull();
    }
  }

  /** Else a trigger whose token renews between its tries would never come to an end. */
  @Test
  void aRenewedAccessTokenDoesNotStartTheCountAnew() {
    try (NodeHarness h = start(SignedInAgain.class)) {
      int before = calls();
      login = new Login("me", "wrong");
      ticks(h, 5);
      login = new Login("me", "renewed, refused too");
      ticks(h, 17);
      assertThat(calls() - before).as("the fifth came before the span was over").isEqualTo(5);
      assertThat(h.alarm().text())
          .startsWith("Feed refused the sign-in: the service may need signing in again (");
      ticks(h, 10);
      assertThat(calls() - before).isEqualTo(6);
      assertThat(h.alarm().text()).startsWith("Feed refused the sign-in 6 times.");
    }
  }

  @Test
  void anOutageAtTheOneTryDoesNotEndTheStop() {
    try (NodeHarness h = start(SignedInAgain.class)) {
      login = new Login("me", "wrong");
      ticks(h, 24);
      String alarm = h.alarm().text();
      login = new Login("me", "renewed, refused too");
      down = true;
      ticks(h, 1);
      assertThat(h.alarm().text()).startsWith("No usable answer from Feed since");
      down = false;
      ticks(h, 2);
      assertThat(h.alarm().text()).isEqualTo(alarm);
      int before = calls();
      ticks(h, 10);
      assertThat(calls()).isEqualTo(before);
    }
  }

  @Test
  void aStoppedTriggerSaysThatTheServiceIsNotSignedInAndGoesOnAfterTheSignIn() {
    try (NodeHarness h = start(SignedInAgain.class)) {
      login = new Login("me", "wrong");
      ticks(h, 24);
      String alarm = h.alarm().text();
      int before = calls();
      signedOut = true;
      ticks(h, 2);
      assertThat(h.alarm().text()).startsWith("Feed is not signed in: open the service 'acc'");
      signedOut = false;
      ticks(h, 1);
      assertThat(h.alarm().text()).as("the refused token is back").isEqualTo(alarm);
      assertThat(calls()).isEqualTo(before);
      signedOut = true;
      ticks(h, 1);
      signedOut = false;
      login = new Login("me", right);
      feed.items.add("a");
      ticks(h, 1);
      assertThat(PollingTriggerTest.sent(h)).containsExactly("a");
      assertThat(h.alarm()).isNull();
    }
  }

  /** The plugin's words take the place of the kit's; the tries stay the same. */
  @Test
  void aPluginSaysItselfWhatToDoAboutARefusedSignIn() {
    String advice = "The service has no password: set one in Settings › Services.";
    try (NodeHarness h = start(NoPassword.class)) {
      int before = calls();
      login = new Login("me", "");
      ticks(h, 1);
      assertThat(h.alarm().text()).startsWith("Feed refused the sign-in. " + advice + " (");
      ticks(h, 29);
      assertThat(calls() - before).isEqualTo(5);
      assertThat(h.alarm().text())
          .startsWith(
              "Feed refused the sign-in 5 times. "
                  + advice
                  + " The trigger then goes on by itself. If that is not the cause, reset the"
                  + " node. (");
      login = new Login("me", "wrong");
      ticks(h, 30);
      assertThat(h.alarm().text())
          .startsWith("Feed refused the sign-in 5 times. Correct the password or key in");
      login = new Login("me", "broken");
      ticks(h, 30);
      assertThat(h.alarm().text())
          .as("a plugin that cannot say it does not hide the refusal")
          .startsWith("Feed refused the sign-in 5 times. Correct the password or key in");
    }
    try (NodeHarness h = start(NoPassword.class, 900)) {
      login = new Login("me", "");
      tick(h, 900);
      assertThat(h.alarm().text())
          .startsWith(
              "The sign-in at Feed is still being refused; the trigger tries again every 15"
                  + " minutes. "
                  + advice
                  + " (");
    }
  }

  /** The second try comes after one interval, so it is not held: the refusal itself shows it. */
  @Test
  void aPasswordChangedBeforeTheSecondTryIsCountedAnew() {
    try (NodeHarness h = start(LoginIn.class)) {
      int before = calls();
      login = new Login("me", "wrong");
      ticks(h, 1);
      login = new Login("me", "wrong again");
      ticks(h, 40);
      assertThat(calls() - before).isEqualTo(1 + 5);
      assertThat(h.alarm().text()).startsWith("Feed refused the sign-in 5 times.");
    }
  }

  /** Five refusals and the span: an outage may use up the span with fewer of them. */
  @Test
  void aSpanUsedUpByAnOutageDoesNotStopTheTriggerBeforeTheFifthRefusal() {
    try (NodeHarness h = start(LoginIn.class)) {
      login = new Login("me", "wrong");
      ticks(h, 2);
      down = true;
      ticks(h, 60);
      assertThat(h.alarm().text()).startsWith("No usable answer from Feed since");
      down = false;
      int before = calls();
      for (int i = 0; i < 20 && calls() == before; i++) {
        ticks(h, 1); // the outage's last wait is spread, so its end is not at a fixed tick
      }
      assertThat(h.alarm().text())
          .as("the third refusal")
          .startsWith("Feed refused the sign-in: check the password or key in Settings › Services (");
      ticks(h, 24);
      assertThat(calls() - before).as("the third, fourth and fifth").isEqualTo(3);
      assertThat(h.alarm().text()).startsWith("Feed refused the sign-in 5 times.");
    }
  }

  /** A renewed token brings the fifth refusal early, so only the span holds the stop back. */
  @Test
  void theSpanIsCountedFromTheFirstRefusalAfterTheSignInLastWorked() {
    try (NodeHarness h = start(SignedInAgain.class)) {
      login = new Login("me", "wrong");
      ticks(h, 1);
      login = new Login("me", right);
      ticks(h, 60);
      assertThat(h.alarm()).isNull();
      int before = calls();
      login = new Login("me", "wrong");
      ticks(h, 5);
      login = new Login("me", "renewed, refused too");
      ticks(h, 17);
      assertThat(calls() - before).isEqualTo(5);
      assertThat(h.alarm().text())
          .startsWith("Feed refused the sign-in: the service may need signing in again (");
    }
  }

  /** A trigger with words of its own that does not say what it signs in with. */
  @NodeType(id = "kit-feed-login-silent", name = "Feed In", category = "triggers")
  public static class SilentWithAdvice extends LoginIn {
    @Override
    protected Record signsInWith(TriggerHost<Config> host) {
      return null;
    }

    @Override
    protected String refusedAdvice(TriggerHost<Config> host, Throwable refusal) {
      return "Do this.";
    }
  }

  @Test
  void aPluginsWordsAreNotUsedForATriggerThatDoesNotSayWhatItSignsInWith() {
    for (int seconds : new int[] {60, 900}) {
      try (NodeHarness h = start(SilentWithAdvice.class, seconds)) {
        login = new Login("me", "wrong");
        tick(h, seconds);
        assertThat(h.alarm().text()).contains("service may need signing in again");
        assertThat(h.alarm().text()).doesNotContain("Do this.");
      }
      login = new Login("me", right);
    }
  }

  /** Lines of the log at warn or error. */
  static int loud(NodeHarness h) {
    return (int)
        h.logLines().stream()
            .filter(
                l ->
                    l.level() == com.modcron.engine.LogLevel.WARN
                        || l.level() == com.modcron.engine.LogLevel.ERROR)
            .filter(l -> !l.text().startsWith("This node's alarm now says"))
            .count();
  }

  static void tick(NodeHarness h, int seconds) {
    long before = PollingTrigger.roundsEnded();
    h.advance(java.time.Duration.ofSeconds(seconds));
    PollingTriggerTest.await(
        () -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay());
  }
}
