// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.NodeTypeInfo;
import com.modcron.node.Configs;
import com.modcron.node.Problem;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** What the configuration window and bots see of this plugin's types, and their draft checks. */
class CatalogueTest {

  /** A bare "message": not "Modcron message", and not part of a name. */
  static final Pattern BARE_MESSAGE =
      Pattern.compile("(?i)(?<!modcron )(?<![-._])\\bmessages?\\b(?![-._:]|Id)");

  static List<NodeTypeInfo> load() {
    Engine engine =
        Engine.builder()
            .classPathNodeTypes(false)
            .nodeTypes(Supabase.class, SupabaseStorage.class, SupabaseProject.class)
            .build();
    engine.start();
    try {
      return engine.monitor().nodeTypes();
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
  }

  @Test
  void everyTypeIsDescribedAndEveryFieldHasHelp() {
    List<NodeTypeInfo> types = load();
    assertThat(types).extracting(NodeTypeInfo::id).containsExactlyInAnyOrder("supabase", "supabase-storage");
    for (NodeTypeInfo t : types) {
      assertThat(t.category()).as(t.id()).isEqualTo("supabase");
      assertThat(t.icon()).as(t.id()).isEqualTo("brand-supabase");
      assertThat(t.description()).as(t.id()).contains("Not yet tried against a real Supabase project");
      var project = t.fields().stream().filter(f -> f.name().equals("project")).findFirst().orElseThrow();
      assertThat(project.kind()).isEqualTo("service");
      assertThat(project.serviceType()).isEqualTo("supabase-project");
      assertThat(project.required()).isTrue();
      for (var f : t.fields()) {
        assertThat(f.label()).as(t.id() + "." + f.name()).isNotBlank();
        assertThat(f.help()).as(t.id() + "." + f.name()).isNotBlank();
        if (f.templates()) {
          assertThat(f.help()).as(t.id() + "." + f.name() + " says {{path}}").contains("{{path}}");
        }
      }
    }
  }

  @Test
  void theServiceHoldsTheKeyAsASecret() {
    Engine engine = Engine.builder().classPathNodeTypes(false).nodeTypes(SupabaseProject.class).build();
    engine.start();
    try {
      var s = engine.monitor().serviceTypes().stream().filter(x -> x.id().equals("supabase-project")).findFirst().orElseThrow();
      assertThat(s.fields()).extracting("name").containsExactly("projectUrl", "apiKey");
      assertThat(s.fields().get(1).kind()).isEqualTo("secret");
      assertThat(s.fields().get(1).required()).isTrue();
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
    assertThat(new SupabaseProject("https://x.supabase.co/", FakeSupabase.JWT_KEY).toString())
        .doesNotContain(FakeSupabase.JWT_KEY)
        .contains("https://x.supabase.co")
        .doesNotContain("co/]");
  }

  @Test
  void textsSayWhichMessageTheyMean() {
    for (NodeTypeInfo t : load()) {
      check(t.id(), t.description());
      for (var f : t.fields()) {
        check(t.id() + "." + f.name(), f.label() + " / " + f.help());
        if (f.fields() != null) {
          for (var g : f.fields()) {
            check(t.id() + "." + f.name() + "." + g.name(), g.label() + " / " + g.help());
          }
        }
      }
    }
  }

  private static void check(String where, String text) {
    var m = BARE_MESSAGE.matcher(text);
    if (m.find()) {
      int at = m.start();
      throw new AssertionError(
          where + ": a bare 'message' (say Modcron message) in ..."
              + text.substring(Math.max(0, at - 40), Math.min(text.length(), at + 30)) + "...");
    }
  }

  // ---------------------------------------------------------------- draft checks

  static List<Problem> problems(Map<String, ?> config) {
    return new Supabase().validate(Configs.build(Supabase.Config.class, config), null);
  }

  @Test
  void theDraftCheckRefusesWhatCannotWork() {
    assertThat(problems(Map.of("project", "p", "table", "t"))).isEmpty();
    assertThat(problems(Map.of("project", "p", "table", "t", "mostRows", 0))).extracting(Problem::field).contains("mostRows");
    assertThat(problems(Map.of("project", "p", "table", "t", "mostRows", 10001))).extracting(Problem::field).contains("mostRows");
    assertThat(problems(Map.of("project", "p", "table", "t", "pageSize", 1001))).extracting(Problem::field).contains("pageSize");
    assertThat(problems(Map.of("project", "p", "table", "{{bad", "resultPath", "flow.x"))).extracting(Problem::field).contains("table", "resultPath");
    assertThat(problems(Map.of("project", "p", "table", "t", "operation", "insert rows", "data", "not a path!"))).extracting(Problem::field).contains("data");
    assertThat(problems(Map.of("project", "p", "table", "t", "filters", List.of(Map.of("column", ""))))).extracting(Problem::field).contains("filters");
    assertThat(problems(Map.of("project", "p", "table", "t", "order", List.of(Map.of("column", ""))))).extracting(Problem::field).contains("order");
    assertThat(problems(Map.of("project", "p", "table", "t", "operation", "truncate"))).extracting(Problem::field).contains("operation");
  }

  @Test
  void sizesAreSaidInMbAndKbNeverMibOrKib() {
    for (NodeTypeInfo t : load()) {
      org.assertj.core.api.Assertions.assertThat(String.valueOf(t.description()))
          .as(t.id())
          .doesNotContainPattern("[KMG]iB");
      unitsOf(t.id(), t.fields());
    }
  }

  private static void unitsOf(String where, java.util.List<com.modcron.engine.FieldInfo> fields) {
    if (fields == null) {
      return;
    }
    for (var f : fields) {
      org.assertj.core.api.Assertions.assertThat(f.label() + " / " + f.help())
          .as(where + "." + f.name())
          .doesNotContainPattern("[KMG]iB");
      unitsOf(where + "." + f.name(), f.fields());
    }
  }
}
