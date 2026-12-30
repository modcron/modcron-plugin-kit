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

  /** Run by the service before it answers a refused call. */
  volatile Runnable whileRefusing = () -> {};

  @NodeType(id = "kit-feed-login", name = "Feed In", category = "triggers")
  public static class LoginIn extends Feed.In {
    @Override
    protected Record signsInWith(TriggerHost<Config> host) {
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

  @BeforeEach
  void up() throws Exception {
    standIn = new StandIn();
    feed = new Feed.Service();
    login = new Login("me", right);
    standIn.handler(
        a -> {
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
    return new PollingTriggerTest()
        .start(
            NodeHarness.of(type)
                .config(Map.of("base", standIn.base(), "pollSeconds", 60, "account", "acc"))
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
      ticks(h, 8);
      int before = calls();
      login = new Login("me", "wrong again");
      ticks(h, 8);
      assertThat(calls() - before).isEqualTo(5);
      before = calls();
      login = new Login("you", "wrong again"); // another field of the service
      ticks(h, 8);
      assertThat(calls() - before).isEqualTo(5);
    }
  }

  @Test
  void aPasswordChangedBeforeTheFifthRefusalStartsTheCountAnew() {
    try (NodeHarness h = start(LoginIn.class)) {
      int before = calls();
      login = new Login("me", "wrong");
      ticks(h, 3);
      login = new Login("me", "wrong again");
      ticks(h, 20);
      assertThat(calls() - before).isEqualTo(3 + 5);
    }
  }

  /** The refused call was made with the old password: the new one must not be taken for it. */
  @Test
  void aPasswordCorrectedWhileThePollIsUnderWayIsTried() {
    try (NodeHarness h = start(LoginIn.class)) {
      feed.items.add("a");
      login = new Login("me", "wrong");
      ticks(h, 4);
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
      ticks(h, 8);
      int before = calls();
      long rounds = PollingTrigger.roundsEnded();
      h.restart();
      PollingTriggerTest.await(
          () -> PollingTrigger.roundsEnded() > rounds && PollingTrigger.noRoundUnderWay());
      ticks(h, 8);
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
      ticks(h, 5);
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
      ticks(h, 5);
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
      ticks(h, 7);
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
}
