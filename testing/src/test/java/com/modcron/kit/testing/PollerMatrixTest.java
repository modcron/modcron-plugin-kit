// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.CallFailed;
import com.modcron.kit.Page;
import com.modcron.kit.Sleeper;
import com.modcron.kit.Tokens;
import com.modcron.node.NeedsSigningIn;
import com.modcron.node.NodeType;
import com.modcron.node.TriggerHost;
import com.modcron.testing.NodeHarness;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PollerMatrixTest {

  static PollerMatrix matrix(Class<? extends Example.In> type) {
    return matrix(type, 60);
  }

  static PollerMatrix matrix(Class<? extends Example.In> type, int pollSeconds) {
    Example.Feed[] feed = new Example.Feed[1];
    return PollerMatrix.of(type)
        .interval(java.time.Duration.ofSeconds(pollSeconds))
        .harness(
            fake ->
                NodeHarness.of(type)
                    .config(
                        Map.of("base", fake.base(), "pollSeconds", pollSeconds, "account", "acc"))
                    .service("acc", new Example.Account("client"))
                    .accessToken("acc", "tok"))
        .script(
            fake -> {
              feed[0] = new Example.Feed();
              fake.on("GET", "/updates", feed[0]::answer);
            })
        .pollCall("GET", "/updates")
        .newItem(fake -> feed[0].add())
        .account("acc");
  }

  @Test
  void theExampleTriggerPassesEveryRow() throws Exception {
    List<PollerMatrix.Row> rows = matrix(Example.TestIn.class).run();
    Files.writeString(Path.of("target", "poller-matrix-example.txt"), PollerMatrix.table(rows));
    assertThat(rows).hasSize(14);
  }

  /** Where the released triggers did not give up on a refused sign-in, this one must not either. */
  @Test
  void aTriggerWithALongIntervalPassesEveryRow() throws Exception {
    assertThat(matrix(Example.TestIn.class, 900).run()).hasSize(14);
  }

  @Test
  void aLongPollingTriggerPassesEveryRowAndTheLoopsRows() throws Exception {
    List<PollerMatrix.Row> rows = matrix(Example.TestLongIn.class, 10).longPolls().run();
    Files.writeString(
        Path.of("target", "poller-matrix-example-long-poll.txt"), PollerMatrix.table(rows));
    assertThat(rows).hasSize(17);
  }

  /** A trigger that takes every failure for an outage: it signs in for ever. */
  @NodeType(id = "example-in-patient", name = "Example In", category = "triggers")
  public static class AllOutage extends Example.In {
    // The matrix looks at which ticks poll, so the waits must be exact, not spread.
    @Override
    protected double jitter() {
      return 1.0;
    }

    @Override
    public Sleeper waits() {
      return d -> {};
    }

    @Override
    protected Trouble trouble(Throwable e) {
      return Trouble.OUTAGE;
    }
  }

  /** A trigger that makes no more calls after five refusals, whatever its interval. */
  @NodeType(id = "example-in-quitting", name = "Example In", category = "triggers")
  public static class Quitting extends Example.TestIn {
    private int refused;

    @Override
    protected Page poll(Poll<Config> poll) throws Exception {
      if (refused == 5) {
        throw new NeedsSigningIn("acc", "refused five times");
      }
      try {
        return super.poll(poll);
      } catch (CallFailed e) {
        refused += e.kind() == CallFailed.Kind.SIGN_IN_REFUSED ? 1 : 0;
        throw e;
      }
    }
  }

  @Test
  void aTriggerWithALongIntervalThatGivesUpFails() {
    assertThatThrownBy(() -> matrix(Quitting.class, 900).run())
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("gave up, at an interval at which it must not");
  }

  /** A trigger that keeps the first token it got, and says that it signs in with the current one. */
  @NodeType(id = "example-in-holding", name = "Example In", category = "triggers")
  public static class Holding extends Example.TestIn {
    @Override
    Tokens tokens(TriggerHost<Config> host) {
      Tokens current = super.tokens(host);
      String[] first = new String[1];
      return () -> first[0] == null ? first[0] = current.token() : first[0];
    }
  }

  @Test
  void aTriggerThatKeepsTheOldTokenAfterTheCorrectionFails() {
    assertThatThrownBy(() -> matrix(Holding.class).run())
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("signs in with the old token after the correction");
  }

  /** A trigger that does not say what it signs in with: a corrected sign-in does not start it. */
  @NodeType(id = "example-in-silent", name = "Example In", category = "triggers")
  public static class Silent extends Example.TestIn {
    @Override
    protected Record signsInWith(TriggerHost<Config> host) {
      return null;
    }
  }

  @Test
  void aTriggerThatDoesNotSayWhatItSignsInWithFailsUnlessItDoesNotSignIn() throws Exception {
    assertThatThrownBy(() -> matrix(Silent.class).run())
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("write signsInWith, or say noSignIn()");
    assertThat(matrix(Silent.class).noSignIn().run()).hasSize(14);
  }

  @Test
  void aTriggerThatTellsTheTroublesApartWronglyFailsItsRows() {
    assertThatThrownBy(() -> matrix(AllOutage.class).run())
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("asked again after giving up")
        .hasMessageContaining("the alarm does not say an operator must change something");
  }
}
