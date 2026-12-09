// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.SmallServer;
import java.time.Duration;
import java.util.Map;

/**
 * Run by {@link LimitTest} in a JVM of its own at 128 MB: two downloads of a 50 MB file at once, each
 * of which must end in the whole file or a refusal in words, never an exit.
 */
public final class TwoDownloads {
  static final long FILE = 50L * 1000 * 1000;

  private TwoDownloads() {}

  public static void main(String[] args) throws Exception {
    boolean ok = true;
    try (FakeService fake = FakeService.start()) {
      fake.on("GET", "/storage/v1/object/files/big.bin", s -> Answer.generated("", FILE, "").withLength());
      try (SmallServer server = SmallServer.start(Supabase.class, SupabaseStorage.class, SupabaseProject.class, TwoAtTheLimit.Once.class, TwoAtTheLimit.Words.class)) {
        server.service("proj", new SupabaseProject(fake.base(), FakeSupabase.JWT_KEY));
        for (String n : new String[] {"a", "b"}) {
          server.node("once-" + n, "supabase-limit-once", Map.of());
          server.node("dl-" + n, "supabase-storage", Map.of("project", "proj", "bucket", "files", "path", "big.bin", "operation", "download"));
          server.node("words-" + n, "supabase-limit-words", Map.of("note", n));
          server.wire("once-" + n, "out", "dl-" + n).toSink("dl-" + n, "out");
          server.wire("dl-" + n, "error", "words-" + n).toSink("words-" + n, "out");
        }
        server.deploy();
        server.awaitArrived(2, Duration.ofSeconds(240));
        for (SmallServer.Arrived a : server.arrived()) {
          if (a.payload().has("refused")) {
            String w = a.payload().path("refused").asString();
            System.out.println("refused in words: " + w);
            ok &= w.length() > 20 && !w.equals("(no error)");
          } else {
            long size = a.attachments().values().stream().mapToLong(Long::longValue).sum();
            System.out.println("file of " + size + " bytes");
            ok &= size == FILE;
          }
        }
        ok &= server.arrived().size() == 2;
      }
    }
    System.exit(ok ? 0 : 1);
  }
}
