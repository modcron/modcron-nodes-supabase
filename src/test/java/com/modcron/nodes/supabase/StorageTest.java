// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The Storage node on the stand-in Supabase. */
class StorageTest {
  FakeSupabase sb;

  @BeforeEach
  void up() throws Exception {
    sb = FakeSupabase.start();
  }

  @AfterEach
  void down() {
    sb.close();
  }

  static Message withFile(NodeHarness h, String name, String type, String text) {
    return h.message("{}").withAttachment(name, type, text.getBytes(StandardCharsets.UTF_8));
  }

  static JsonNode result(Message m) {
    return m.payload().path("supabase");
  }

  @Test
  void anAttachmentIsUploadedUnderThePathAndItsTypeIsKept() {
    try (NodeHarness h = Rig.storage(sb, Map.of("path", "reports/may 2026/{{payload.n}}.txt")).start()) {
      h.send(withFile(h, "a.txt", "text/plain", "hello").withPayload(FakeSupabase.JSON.readTree("{\"n\":\"é&x\"}")));
      JsonNode r = result(h.next("out"));
      assertThat(r.path("bucket").asString()).isEqualTo("files");
      assertThat(r.path("size").asInt()).isEqualTo(5);
      assertThat(r.path("key").asString()).isEqualTo("files/reports/may 2026/é&x.txt");
      assertThat(new String(sb.objects.get("files/reports/may 2026/é&x.txt"), StandardCharsets.UTF_8)).isEqualTo("hello");
      assertThat(sb.objectTypes.get("files/reports/may 2026/é&x.txt")).isEqualTo("text/plain");
      FakeSupabase.Seen s = sb.requests("POST").getFirst();
      assertThat(s.path()).isEqualTo("/storage/v1/object/files/reports/may%202026/%C3%A9%26x.txt");
      assertThat(s.header("x-upsert")).isEqualTo("false");
      assertThat(s.header("apikey")).isEqualTo(FakeSupabase.JWT_KEY);
    }
  }

  @Test
  void aFileThatIsThereIsRefusedUnlessToldToReplaceIt() {
    sb.objects.put("files/a.txt", "old".getBytes(StandardCharsets.UTF_8));
    try (NodeHarness h = Rig.storage(sb, Map.of("path", "a.txt")).start()) {
      h.send(withFile(h, "x", "text/plain", "new"));
      assertThat(h.nextError().error().what()).startsWith("Supabase answered 409 (Duplicate): The resource already exists.");
      assertThat(new String(sb.objects.get("files/a.txt"), StandardCharsets.UTF_8)).isEqualTo("old");
    }
    try (NodeHarness h = Rig.storage(sb, Map.of("path", "a.txt", "ifThere", "replace it", "contentType", "text/x-note")).start()) {
      h.send(withFile(h, "x", "text/plain", "new"));
      h.next("out");
      assertThat(new String(sb.objects.get("files/a.txt"), StandardCharsets.UTF_8)).isEqualTo("new");
      assertThat(sb.requests("POST").getLast().header("x-upsert")).isEqualTo("true");
      assertThat(sb.objectTypes.get("files/a.txt")).isEqualTo("text/x-note");
    }
  }

  @Test
  void whichAttachmentToSendIsSaidInWordsWhenItIsNotClear() {
    try (NodeHarness h = Rig.storage(sb, Map.of("path", "a.txt")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).isEqualTo("The Modcron message has no attachment to upload");
      h.send(withFile(h, "one", "text/plain", "1").withAttachment("two", "text/plain", new byte[] {2}));
      assertThat(h.nextError().error().what()).startsWith("The Modcron message has 2 attachments (").contains("name the one to upload in Attachment");
    }
    try (NodeHarness h = Rig.storage(sb, Map.of("path", "a.txt", "attachment", "two")).start()) {
      h.send(withFile(h, "one", "text/plain", "1"));
      assertThat(h.nextError().error().what()).isEqualTo("The Modcron message has no attachment named 'two' (it has: one)");
    }
    assertThat(sb.requests("POST")).isEmpty();
  }

  @Test
  void aPathThatCannotBeAnObjectNameIsRefusedInWordsBeforeAnythingIsSent() {
    for (String bad : List.of("../x.txt", "a//b.txt", "a/./b", "a/", "/", "a\\b")) {
      try (NodeHarness h = Rig.storage(sb, Map.of("path", bad)).start()) {
        h.send(withFile(h, "x", "text/plain", "1"));
        assertThat(h.nextError().error().what()).as(bad).isNotBlank();
      }
    }
    assertThat(sb.requests("POST")).isEmpty();
  }

  @Test
  void anUploadIsNeverSentAgainOnceItMayHaveReachedSupabase() {
    sb.failNext(FakeSupabase.Reply.dropped());
    try (NodeHarness h = Rig.storage(sb, Map.of("path", "a.txt")).start()) {
      h.send(withFile(h, "x", "text/plain", "1"));
      assertThat(h.nextError().error().what()).contains("may or may not have been carried out");
      assertThat(sb.requests("POST")).hasSize(1);
    }
  }

  @Test
  void aBucketThatIsNotThereIsSaidInWords() {
    try (NodeHarness h = Rig.storage(sb, Map.of("bucket", "nothing", "path", "a.txt")).start()) {
      h.send(withFile(h, "x", "text/plain", "1"));
      assertThat(h.nextError().error().what()).startsWith("Supabase answered 404 (Bucket not found): Bucket not found.");
    }
  }

  @Test
  void aFileIsDownloadedOntoTheMessageAsAnAttachment() {
    sb.objects.put("files/reports/may.txt", "the report".getBytes(StandardCharsets.UTF_8));
    sb.objectTypes.put("files/reports/may.txt", "text/plain");
    try (NodeHarness h = Rig.storage(sb, Map.of("operation", "download", "path", "reports/may.txt")).start()) {
      h.send("{}");
      Message m = h.next("out");
      assertThat(result(m).path("size").asInt()).isEqualTo(10);
      assertThat(result(m).path("contentType").asString()).startsWith("text/plain");
      assertThat(result(m).path("attachment").asString()).isEqualTo("may.txt");
      assertThat(new String(m.attachments().get("may.txt").copyBytes(), StandardCharsets.UTF_8)).isEqualTo("the report");
    }
    try (NodeHarness h = Rig.storage(sb, Map.of("operation", "download", "path", "/reports/{{payload.f}}", "attachAs", "copy.txt")).start()) {
      h.send("{\"f\":\"may.txt\"}");
      assertThat(h.next("out").attachments()).containsKey("copy.txt");
    }
  }

  @Test
  void aFileThatIsNotThereIsSaidInWords() {
    try (NodeHarness h = Rig.storage(sb, Map.of("operation", "download", "path", "nope.txt")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).startsWith("Supabase answered 404 (not_found): Object not found.");
    }
  }

  @Test
  void aKeyStorageRefusesIsNeverInTheWords() {
    String wrong = "eyJhbGciOiJIUzI1NiJ9.WRONGWRONGWRONG.ffffffffffffffffffffffffffffffff";
    try (NodeHarness h =
        NodeHarness.of(SupabaseStorage.class)
            .config(Map.of("project", "proj", "bucket", "files", "path", "a.txt", "operation", "download"))
            .service("proj", new SupabaseProject(sb.base(), wrong))
            .start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("401").doesNotContain(wrong).doesNotContain("ffffffffffff");
      assertThat(h.awaitAlarm()).isNotNull();
      assertThat(String.join("\n", h.log())).doesNotContain("ffffffffffff");
    }
  }

  @Test
  void simulatedNothingIsUploadedOrFetched() {
    sb.objects.put("files/a.txt", "x".getBytes(StandardCharsets.UTF_8));
    try (NodeHarness h = Rig.storage(sb, Map.of("path", "b.txt")).simulating(true).start()) {
      h.send(withFile(h, "x", "text/plain", "12345"));
      JsonNode r = result(h.next("out"));
      assertThat(r.path("simulated").asBoolean()).isTrue();
      assertThat(r.path("size").asInt()).isEqualTo(5);
    }
    try (NodeHarness h = Rig.storage(sb, Map.of("operation", "download", "path", "a.txt")).simulating(true).start()) {
      h.send("{}");
      Message m = h.next("out");
      assertThat(result(m).path("simulated").asBoolean()).isTrue();
      assertThat(m.attachments()).isEmpty();
    }
    assertThat(sb.seen).isEmpty();
  }

  @Test
  void aFileOverTheLargestDownloadIsRefusedInWords() {
    sb.objects.put("files/big.bin", new byte[2 * 1024 * 1024]);
    try (NodeHarness h = Rig.storage(sb, Map.of("operation", "download", "path", "big.bin", "largestMib", 1)).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("Supabase").containsIgnoringCase("larger");
    }
    try (NodeHarness h = Rig.storage(sb, Map.of("operation", "download", "path", "big.bin", "largestMib", 3)).start()) {
      h.send("{}");
      assertThat(h.next("out").attachments().get("big.bin").size()).isEqualTo(2 * 1024 * 1024);
    }
  }

  @Test
  void theLargestDownloadIsChecked() {
    var c = com.modcron.node.Configs.build(SupabaseStorage.Config.class, Map.of("project", "p", "bucket", "b", "path", "x", "largestMib", 51));
    assertThat(new SupabaseStorage().validate(c, null)).extracting(com.modcron.node.Problem::field).contains("largestMib");
  }

  static com.modcron.node.DraftView draft(long workingMemory) {
    return (com.modcron.node.DraftView)
        java.lang.reflect.Proxy.newProxyInstance(
            StorageTest.class.getClassLoader(),
            new Class<?>[] {com.modcron.node.DraftView.class},
            (proxy, m, args) -> m.getName().equals("workingMemory") ? (Object) workingMemory : m.getReturnType() == boolean.class ? (Object) false : null);
  }

  @Test
  void theDraftWarnsWhenTheLargestDownloadIsMoreThanTheServerHoldsAndNeverRefuses() {
    var c = com.modcron.node.Configs.build(SupabaseStorage.Config.class, Map.of("project", "p", "bucket", "b", "path", "x", "operation", "download", "largestMib", 50));
    var small = new SupabaseStorage().validate(c, draft(16L << 20));
    assertThat(small).hasSize(1);
    assertThat(small.getFirst().field()).isEqualTo("largestMib");
    assertThat(small.getFirst().severity()).isEqualTo(com.modcron.node.Severity.WARNING);
    assertThat(small.getFirst().message()).contains("50 MiB").contains("16 MiB of working memory").contains("128 MB server holds about 16 MiB");
    assertThat(new SupabaseStorage().validate(c, draft(64L << 20))).isEmpty();
    assertThat(new SupabaseStorage().validate(c, draft(0))).isEmpty(); // not known: no warning
  }
}
