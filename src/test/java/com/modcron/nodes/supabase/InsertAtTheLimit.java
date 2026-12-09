// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.SmallServer;
import com.modcron.node.Field;
import com.modcron.node.NodeType;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import java.time.Duration;
import java.util.Map;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Run by {@link LimitTest} in a JVM of its own at 128 MB: two inserts at once whose rows the
 * stand-in echoes back (10,000 small rows, and 1,000 rows of 3 KB). Each must end in its rows or in
 * words, and the words must be true: a refusal before the send is one for which the
 * stand-in saw no request; one after the send says it may or may not have been carried out,
 * never "try again". Exits 0 when so, 1 otherwise.
 */
public final class InsertAtTheLimit {
  private InsertAtTheLimit() {}

  /** Sends one Modcron message at start, with this many rows of this width. */
  @NodeType(id = "supabase-limit-rows", name = "Rows", category = "triggers")
  public static class Rows implements TriggerNode<Rows.Config> {
    public record Config(@Field Integer count, @Field Integer width) {}

    @Override
    public void start(TriggerHost<Config> host) {
      Thread.ofVirtual()
          .start(
              () -> {
                ObjectNode p = host.json().objectNode();
                ArrayNode rows = p.putArray("rows");
                String filler = "x".repeat(host.config().width());
                for (int i = 0; i < host.config().count(); i++) {
                  rows.addObject().put("n", i).put("pad", filler);
                }
                host.emit("out", host.newMessage(p));
              });
    }
  }

  public static void main(String[] args) throws Exception {
    boolean ok = true;
    try (FakeService fake = FakeService.start()) {
      fake.on("POST", "/rest/v1/small", s -> Answer.json(new String(s.body(), java.nio.charset.StandardCharsets.UTF_8)));
      fake.on("POST", "/rest/v1/wide", s -> Answer.json(new String(s.body(), java.nio.charset.StandardCharsets.UTF_8)));
      try (SmallServer server = SmallServer.start(Supabase.class, SupabaseProject.class, Rows.class, TwoAtTheLimit.Words.class)) {
        server.service("proj", new SupabaseProject(fake.base(), FakeSupabase.JWT_KEY));
        Object[][] cases = {{"small", 10_000, 150}, {"wide", 1_000, 3_000}};
        for (Object[] c : cases) {
          String t = (String) c[0];
          server.node("rows-" + t, "supabase-limit-rows", Map.of("count", c[1], "width", c[2]));
          server.node("insert-" + t, "supabase", Map.of("project", "proj", "operation", "insert rows", "table", t));
          server.node("words-" + t, "supabase-limit-words", Map.of("note", t));
          server.wire("rows-" + t, "out", "insert-" + t).toSink("insert-" + t, "out");
          server.wire("insert-" + t, "error", "words-" + t).toSink("words-" + t, "out");
        }
        server.deploy();
        server.awaitArrived(2, Duration.ofSeconds(240));
        for (SmallServer.Arrived a : server.arrived()) {
          String table = a.payload().path("which").asString();
          if (a.payload().has("refused")) {
            String w = a.payload().path("refused").asString();
            long posts = fake.seen().stream().filter(s -> s.path().equals("/rest/v1/" + table)).count();
            boolean good =
                posts == 0 // refused before the send, by the node or by the engine: asking again is safe
                    || (w.contains("may or may not have been carried out") && !w.toLowerCase().contains("try again") && posts == 1);
            System.out.println(table + ": refused in words (" + posts + " request seen): " + w);
            ok &= good;
          } else {
            System.out.println(table + ": made, " + a.payload().path("supabase").path("count").asInt() + " rows");
            ok &= a.payload().path("supabase").path("count").asInt() > 0;
          }
        }
        ok &= server.arrived().size() == 2;
      }
    }
    System.exit(ok ? 0 : 1);
  }
}
