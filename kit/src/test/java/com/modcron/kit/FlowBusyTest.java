// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.HttpReply;
import com.modcron.node.Overloaded;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class FlowBusyTest {

  @Test
  void theAnswerIs503WithRetryAfterAndNamesNoNode() {
    HttpReply r = FlowBusy.reply();
    assertThat(r.status()).isEqualTo(503);
    assertThat(r.headers()).containsEntry("Retry-After", "5");
    assertThat(new String(r.body(), StandardCharsets.UTF_8))
        .isEqualTo(
            "{\"error\":{\"code\":\"flow-busy\",\"message\":\"The flow is not taking messages now;"
                + " try again later.\"}}");
    assertThat(FlowBusy.text()).contains("flow-busy");
  }

  @Test
  void theLogHasOneLineInTenSecondsWithACount() {
    long[] now = {0};
    FlowBusy busy = new FlowBusy(() -> now[0]);
    List<String> lines = new ArrayList<>();
    KitHttpTest.Lines log = new KitHttpTest.Lines(lines);
    Overloaded e = new Overloaded("the inbox of 'Save' is closed");
    busy.answer(log, e);
    busy.answer(log, e);
    now[0] = TimeUnit.SECONDS.toNanos(5);
    busy.answer(log, e);
    assertThat(lines).hasSize(1);
    now[0] = TimeUnit.SECONDS.toNanos(11);
    busy.answer(log, e);
    assertThat(lines)
        .containsExactly(
            "A message was refused: the inbox of 'Save' is closed",
            "A message was refused: the inbox of 'Save' is closed (2 more"
                + " refused since the last line)");
  }

  /** The line once blamed a backed-up flow for every refusal, also one for want of memory. */
  @Test
  void theLineGivesTheEnginesReasonAndNoOther() {
    List<String> lines = new ArrayList<>();
    new FlowBusy()
        .note(
            new KitHttpTest.Lines(lines),
            new Overloaded("'In' asked for 12 MB of working memory; 'Zip' holds 10 MB"));
    assertThat(lines)
        .containsExactly(
            "A message was refused: 'In' asked for 12 MB of working memory; 'Zip' holds 10 MB");
  }
}
