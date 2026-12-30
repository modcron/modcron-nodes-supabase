// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.testing.NodeHarness;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * An answer that is one very long text can end a small server while it is parsed, whatever the
 * working memory says, so ordinary answers have a stop.
 */
class AnswerStopTest {

  @Test
  void anAnswerOverTheStopIsRefusedInWords() throws Exception {
    try (FakeService fake = FakeService.start()) {
      fake.on("POST", "/rest/v1/rpc/f", s -> Answer.json("\"" + "x".repeat((int) SupabaseApi.ANSWER_STOP_BYTES - 1) + "\""));
      var project = new SupabaseProject(fake.base(), "test-key");
      try (NodeHarness h =
          NodeHarness.of(Supabase.class)
              .config(Map.of("project", "proj", "operation", "call function", "function", "f"))
              .service("proj", project)
              .start()) {
        h.send("{}");
        assertThat(h.nextError().error().what())
            .contains("it is larger than " + (SupabaseApi.ANSWER_STOP_BYTES >> 20) + " MB, the most this node reads")
            .contains("may or may not have been carried out");
      }
    }
  }
}
