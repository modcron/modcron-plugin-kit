// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.StandIn.Reply;
import com.modcron.node.Field;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.testing.NodeHarness;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A test to copy: a node that reads a web service's answer, on the harness at the smallest server
 * Modcron is made for. A plain {@code NodeHarness} counts no working memory, so a node that reads
 * too much is never refused there; {@code smallestServer()} gives it the shares of a 128 MB server
 * (16 MiB of working memory, about 34 MiB of inboxes, 4 MiB of context), so the test meets the
 * refusals a node meets there, in the words it will use. Copy it and change the node and the
 * sizes to those your node's limits promise.
 *
 * <p>This gives the <em>shares</em> of a 128 MB server, not its heap: the test's JVM is full size.
 * It complements {@code SmallHeap} (a real {@code -Xmx128m} JVM, which a limit that must hold at 128
 * MB also needs), it does not replace it.
 */
class SmallestServerTemplateTest {
  StandIn service;

  @BeforeEach
  void up() throws Exception {
    service = new StandIn();
  }

  @AfterEach
  void down() {
    service.close();
  }

  /** Reads the answer as an attachment (counted in working memory as it is read) and passes it on. */
  @NodeType(id = "kit-template-reader", name = "Reader", category = "general")
  public static class Reader implements ProcessNode<Reader.Config> {
    public record Config(@Field String base) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) throws Exception {
      try (KitHttp http = KitHttp.of(host, host.config().base()).service("Example").build();
          KitAnswer a = http.send(KitRequest.get("/file").asAttachment())) {
        return Outputs.to("out", a.attachTo(in, "answer"));
      }
    }
  }

  static String megabytes(int n) {
    return "x".repeat(n << 20);
  }

  @Test
  void anAnswerThatFitsTheSmallestServersWorkingMemoryIsRead() {
    service.then(Reply.of(200, megabytes(4)));
    try (NodeHarness h =
        NodeHarness.of(Reader.class)
            .smallestServer()
            .config(Map.of("base", service.base()))
            .start()) {
      h.send("{}");
      assertThat(h.next("out").attachments().get("answer").size()).isEqualTo(4L << 20);
    }
  }

  @Test
  void anAnswerPastWhatTheSmallestServerCanEverGiveANodeIsRefusedInWordsNotAnOutOfMemory() {
    // 40 MiB is under the kit's attachment cap (50 MB) but more than a 128 MB server has for one
    // node: a refusal, said in words, on the error output
    service.then(Reply.of(200, megabytes(40)));
    try (NodeHarness h =
        NodeHarness.of(Reader.class)
            .smallestServer()
            .config(Map.of("base", service.base()))
            .start()) {
      h.send("{}");
      String words = h.nextError().error().what();
      assertThat(words).containsIgnoringCase("memory");
    }
  }
}
