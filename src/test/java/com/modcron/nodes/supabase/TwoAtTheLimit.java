// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.SmallServer;
import com.modcron.node.Field;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import java.time.Duration;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * The limit test's work, run by {@link LimitTest} in a JVM of its own at 128 MB, the smallest
 * server: in a real engine with working memory sized as a server sizes it ({@link SmallServer}),
 * three at once, against a stand-in that makes its answers as they are asked for:
 *
 * <ul>
 *   <li>Supabase selecting at its limit (10,000 rows) a table of rows of about 1.6 KB each (16 MB of
 *       them, 1,000 a request): more than a node holds, so it must be refused in words, not cut and
 *       not an exit;
 *   <li>Supabase selecting a table of {@link #MEDIUM} such rows (about 0.7 MB of text, which {@link MemoryEstimate#jsonText} reserves 12 times over): within what it holds, so it must
 *       give them all;
 *   <li>Supabase Storage downloading a file of 5 MiB onto the Modcron message.
 * </ul>
 *
 * Prints what arrived; exits 0 when each of the three ended in a result (whole) or a refusal in words,
 * and the big select was refused; 1 otherwise.
 */
public final class TwoAtTheLimit {
  static final int BIG = 10_000;
  /** What a node reserves for the rows it gathers, besides another at its limit: about 0.7 MB of text at 12 times. */
  static final long SELECT_RESERVE = 8_000_000;
  /** The rows that fit: what {@link MemoryEstimate#jsonText} reserves for them stays within {@link #SELECT_RESERVE}. */
  static final int MEDIUM = (int) (SELECT_RESERVE / MemoryEstimate.jsonText(1_700));
  static final long FILE = Long.getLong("file.bytes", 5L * 1024 * 1024);
  static final String FILLER = "x".repeat(1_600);

  private TwoAtTheLimit() {}

  /** Sends one Modcron message at start. */
  @NodeType(id = "supabase-limit-once", name = "Once", category = "triggers")
  public static class Once implements TriggerNode<Once.Config> {
    public record Config(@Field String note) {}

    @Override
    public void start(TriggerHost<Config> host) {
      Thread.ofVirtual().start(() -> host.emit("out", host.newMessage(host.json().objectNode())));
    }
  }

  /** Puts an error's words in the payload, for the sink, which keeps payloads only. */
  @NodeType(id = "supabase-limit-words", name = "Words", category = "general")
  public static class Words implements ProcessNode<Words.Config> {
    public record Config(@Field String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      String what = in.error() == null ? "(no error)" : in.error().what();
      return Outputs.to("out", in.withPayload(host.json().objectNode().put("refused", what).put("which", host.config().note())));
    }
  }

  /** A page of a table of this many rows as the REST API gives it: from the offset, up to the limit. */
  static Answer page(FakeService.Seen s, int total) {
    int size = s.q("limit") == null ? 1000 : Integer.parseInt(s.q("limit"));
    int first = s.q("offset") == null ? 0 : Integer.parseInt(s.q("offset"));
    StringBuilder b = new StringBuilder("[");
    int last = Math.min(total, first + Math.min(size, 1000));
    for (int i = first; i < last; i++) {
      if (i > first) {
        b.append(',');
      }
      b.append("{\"id\":").append(i + 1).append(",\"name\":\"r").append(i + 1).append("\",\"notes\":\"").append(FILLER).append("\"}");
    }
    return Answer.json(b.append(']').toString());
  }

  public static void main(String[] args) throws Exception {
    System.out.println("Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB");
    boolean ok;
    try (FakeService fake = FakeService.start()) {
      fake.on("GET", "/rest/v1/big", s -> page(s, BIG));
      fake.on("GET", "/rest/v1/medium", s -> page(s, MEDIUM));
      fake.on("GET", "/storage/v1/object/files/big.bin", s -> Answer.generated("", FILE, "").withLength());
      try (SmallServer server = SmallServer.start(Supabase.class, SupabaseStorage.class, SupabaseProject.class, Once.class, Words.class)) {
        System.out.println("Working memory: " + (server.workBytes() >> 20) + " MiB");
        server.service("proj", new SupabaseProject(fake.base(), FakeSupabase.JWT_KEY));
        for (String t : new String[] {"big", "medium"}) {
          server.node("once-" + t, "supabase-limit-once", Map.of());
          server.node("select-" + t, "supabase", Map.of("project", "proj", "table", t, "mostRows", 10_000));
          server.node("words-" + t, "supabase-limit-words", Map.of("note", t));
          server.wire("once-" + t, "out", "select-" + t).toSink("select-" + t, "out");
          server.wire("select-" + t, "error", "words-" + t).toSink("words-" + t, "out");
        }
        server.node("once-file", "supabase-limit-once", Map.of());
        server.node("download", "supabase-storage", Map.of("project", "proj", "bucket", "files", "path", "big.bin", "operation", "download"));
        server.node("words-file", "supabase-limit-words", Map.of("note", "file"));
        server.wire("once-file", "out", "download").toSink("download", "out");
        server.wire("download", "error", "words-file").toSink("words-file", "out");
        server.deploy(); // all three start at once
        server.awaitArrived(3, Duration.ofSeconds(240));
        String big = "nothing";
        String medium = "nothing";
        String file = "nothing";
        boolean bigOk = false;
        boolean mediumOk = false;
        boolean fileOk = false;
        for (SmallServer.Arrived a : server.arrived()) {
          JsonNode p = a.payload();
          if (p.has("refused")) {
            String words = p.path("refused").asString();
            boolean inWords = words.length() > 20 && !words.equals("(no error)");
            switch (p.path("which").asString()) {
              case "big" -> {
                big = "refused in words: " + words;
                bigOk = inWords;
              }
              case "medium" -> {
                medium = "refused in words: " + words;
                mediumOk = inWords;
              }
              default -> {
                file = "refused in words: " + words;
                fileOk = inWords;
              }
            }
          } else if (p.path("supabase").has("rows")) {
            int n = p.path("supabase").path("count").asInt();
            boolean whole = n == MEDIUM && !p.path("supabase").path("truncated").asBoolean();
            if (n == MEDIUM || n == 0) {
              medium = n + " rows";
              mediumOk = whole;
            } else {
              big = "ROWS: " + n; // the big one must never be given
              bigOk = false;
            }
          } else if (p.path("supabase").has("attachment")) {
            long size = a.attachments().values().stream().mapToLong(Long::longValue).sum();
            file = size + " bytes";
            fileOk = size == FILE;
          }
        }
        System.out.println("The select of " + BIG + " gave " + big);
        System.out.println("The select of " + MEDIUM + " gave " + medium);
        System.out.println("The download of " + FILE + " bytes gave " + file);
        ok = bigOk && mediumOk && fileOk;
      }
    }
    System.exit(ok ? 0 : 1);
  }
}
