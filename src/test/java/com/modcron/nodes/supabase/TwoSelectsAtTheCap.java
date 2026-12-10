// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.SmallServer;
import com.modcron.node.MemoryEstimate;
import java.time.Duration;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * The cap test's work, run by {@link LimitTest} in a JVM of its own at 128 MB, the smallest server:
 * two selects at once, each over a table of just under the node's answer cap ({@link
 * Supabase#BODY_CHARS} of text, so within what a node may hold), in a real engine with working
 * memory sized as a server sizes it ({@link SmallServer}).
 *
 * <p>The node holds the rows it gathers as parsed data, which the working memory counts at 12 times
 * their text: each select must be given whole or refused in words (the working memory's), and
 * neither may end in an exit.
 *
 * <p>With the argument {@code share}, the selects are each what the share holds alone (but not both): one at least must be given. Exits 0 when each select gave all its rows or was refused in words (and, for {@code share}, one was given); 1 otherwise.
 */
public final class TwoSelectsAtTheCap {
  /** Rows whose text is just under the node's answer cap (about 1.7 KB of text each): more than the share holds at 12 times. */
  static final int CAP_ROWS = (int) (Supabase.BODY_CHARS * 95 / 100 / 1_700);
  /** Rows that one select can hold alone but two cannot at once: {@link MemoryEstimate#jsonText} reserves about 10 MB for them, of the 16 MiB share. */
  static final int SHARE_ROWS = (int) (10_000_000 / MemoryEstimate.jsonText(1_700));
  static int ROWS = CAP_ROWS;

  private TwoSelectsAtTheCap() {}

  public static void main(String[] args) throws Exception {
    boolean share = args.length > 0 && args[0].equals("share");
    ROWS = share ? SHARE_ROWS : CAP_ROWS;
    System.out.println("Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB, rows per select: " + ROWS);
    boolean ok;
    try (FakeService fake = FakeService.start()) {
      fake.on("GET", "/rest/v1/t0", s -> TwoAtTheLimit.page(s, ROWS));
      fake.on("GET", "/rest/v1/t1", s -> TwoAtTheLimit.page(s, ROWS));
      try (SmallServer server = SmallServer.start(Supabase.class, SupabaseProject.class, TwoAtTheLimit.Once.class, TwoAtTheLimit.Words.class)) {
        System.out.println("Working memory: " + (server.workBytes() >> 20) + " MiB");
        server.service("proj", new SupabaseProject(fake.base(), FakeSupabase.JWT_KEY));
        for (String t : new String[] {"t0", "t1"}) {
          server.node("once-" + t, "supabase-limit-once", Map.of());
          server.node("select-" + t, "supabase", Map.of("project", "proj", "table", t, "mostRows", 10_000));
          server.node("words-" + t, "supabase-limit-words", Map.of("note", t));
          server.wire("once-" + t, "out", "select-" + t).toSink("select-" + t, "out");
          server.wire("select-" + t, "error", "words-" + t).toSink("words-" + t, "out");
        }
        server.deploy(); // both start at once
        server.awaitArrived(2, Duration.ofSeconds(200));
        int given = 0;
        int refused = 0;
        boolean fine = true;
        for (SmallServer.Arrived a : server.arrived()) {
          JsonNode p = a.payload();
          if (p.has("refused")) {
            String words = p.path("refused").asString();
            System.out.println("refused in words: " + words);
            refused++;
            fine &= words.contains("working memory") || words.contains("over 4 MiB");
          } else if (p.path("supabase").has("rows")) {
            int n = p.path("supabase").path("count").asInt();
            System.out.println("gave " + n + " rows");
            given++;
            fine &= n == ROWS && !p.path("supabase").path("truncated").asBoolean();
          }
        }
        System.out.println("given " + given + ", refused " + refused);
        // the share holds one such select, not two: at least one is given whole, the other whole or refused in words
        ok = fine && given + refused == 2 && (!share || given >= 1);
      }
    }
    System.exit(ok ? 0 : 1);
  }
}
