// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.MemoryLease;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeMemory;
import com.modcron.node.Overloaded;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A select that holds the rows it has gathered reads its next page without waiting for working
 * memory; one that holds nothing waits for room as any read. Shown on the wait the read asks the
 * server for (a recording share, no timers): with the marking removed the first test fails.
 */
class HoldingTest {
  /** A server's working memory: a reservation that fits is given, a larger one only alone. */
  static final class Share implements NodeMemory {
    final long share;
    long held;
    Duration waitedFor;

    Share(long share) {
      this.share = share;
    }

    @Override
    public MemoryLease reserve(long bytes) {
      if (held + bytes > share && held != 0) {
        throw new Overloaded("No working memory for " + bytes + " bytes now");
      }
      held += bytes;
      long[] mine = {bytes};
      return new MemoryLease() {
        @Override
        public long bytes() {
          return mine[0];
        }

        @Override
        public void grow(long more) {
          if (held + more > share) {
            throw new Overloaded("No working memory for " + more + " bytes now");
          }
          held += more;
          mine[0] += more;
        }

        @Override
        public com.modcron.node.Attachment attachment(String name, String type, byte[] b) {
          throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
          held -= mine[0];
          mine[0] = 0;
        }
      };
    }

    @Override
    public MemoryLease reserve(long bytes, Duration wait) {
      waitedFor = wait;
      return reserve(bytes);
    }
  }

  FakeSupabase sb;

  @BeforeEach
  void start() throws Exception {
    sb = FakeSupabase.start();
    FakeSupabase.Table items = sb.table("items", "id");
    String text = "x".repeat(3_000);
    for (int i = 0; i < 1_000; i++) { // about 3 MB of answer
      sb.add(items, "{\"text\":\"" + text + "\"}");
    }
  }

  @AfterEach
  void stop() {
    sb.close();
  }

  @SuppressWarnings("unchecked")
  private NodeHost<Record> host(Share memory) {
    SupabaseProject project = sb.project();
    InvocationHandler h =
        (proxy, m, args) ->
            switch (m.getName()) {
              case "memory" -> memory;
              case "service" -> project;
              case "httpClient" -> HttpClient.newBuilder();
              case "simulating" -> false;
              case "now" -> Instant.now();
              case "log" -> null;
              case "hashCode" -> System.identityHashCode(proxy);
              case "equals" -> proxy == args[0];
              case "toString" -> "test host";
              default -> m.isDefault() ? InvocationHandler.invokeDefault(proxy, m, args) : (Object) null;
            };
    return (NodeHost<Record>)
        Proxy.newProxyInstance(
            HoldingTest.class.getClassLoader(), new Class<?>[] {NodeHost.class}, h);
  }

  private static List<String[]> everything() {
    return List.of(new String[] {"select", "*"}, new String[] {"limit", "1000"});
  }

  @Test
  void aPageReadWhileRowsAreHeldNeverAsksTheServerToWaitForRoom() throws Exception {
    Share share = new Share(4L * 1024 * 1024);
    MemoryLease gathered = share.reserve(2L * 1024 * 1024); // the rows gathered so far
    try (SupabaseApi a = SupabaseApi.of(host(share), "proj")) {
      assertThatThrownBy(() -> a.rows("/rest/v1/items", everything(), null, new long[1], true))
          .isInstanceOf(Overloaded.class);
    }
    assertThat(share.waitedFor).isNull();
    gathered.close();
  }

  @Test
  void theSameReadWhenNothingIsHeldAsksTheServerToWaitForRoom() throws Exception {
    Share share = new Share(4L * 1024 * 1024);
    MemoryLease other = share.reserve(2L * 1024 * 1024); // another node's
    try (SupabaseApi a = SupabaseApi.of(host(share), "proj")) {
      assertThatThrownBy(() -> a.rows("/rest/v1/items", everything(), null, new long[1], false))
          .isInstanceOf(Overloaded.class);
    }
    assertThat(share.waitedFor).isNotNull();
    other.close();
  }
}
