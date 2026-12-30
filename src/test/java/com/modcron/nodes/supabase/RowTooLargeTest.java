// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.testing.NodeHarness;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** A single row too large to read is refused with the reason and what to change. */
class RowTooLargeTest {

  @Test
  void aSingleRowTooLargeToReadSaysTheAnswerStop() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    // an answer that says it is 3 GB long: more than a client reads, so the read is refused before any body
    server.createContext("/", x -> {
      x.getResponseHeaders().add("Content-Type", "application/json");
      x.sendResponseHeaders(200, 3_000_000_000L);
      try {
        x.getResponseBody().write('[');
        x.getResponseBody().flush();
        Thread.sleep(50);
      } catch (Exception e) {
        // the client gave up
      }
      x.close();
    });
    server.start();
    try {
      var project = new SupabaseProject("http://127.0.0.1:" + server.getAddress().getPort(), "test-key");
      try (NodeHarness h =
          NodeHarness.of(Supabase.class)
              .config(Map.of("project", "proj", "operation", "select rows", "table", "t"))
              .service("proj", project)
              .start()) {
        h.send("{}");
        String what = h.nextError().error().what();
        assertThat(what)
            .contains("A single row cannot be read: The answer from Supabase is larger than " + (SupabaseApi.ANSWER_STOP_BYTES >> 20) + " MB")
            .contains("Ask for fewer columns");
      }
    } finally {
      server.stop(0);
    }
  }
}
