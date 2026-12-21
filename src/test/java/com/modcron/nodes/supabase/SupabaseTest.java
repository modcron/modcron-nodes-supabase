// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The Supabase node on the stand-in Supabase. */
class SupabaseTest {
  FakeSupabase sb;
  FakeSupabase.Table items;

  @BeforeEach
  void up() throws Exception {
    sb = FakeSupabase.start();
    items = sb.table("items", "id");
    items.columns.addAll(List.of("id", "name", "qty", "tags", "meta"));
  }

  @AfterEach
  void down() {
    sb.close();
  }

  void fill(int n) {
    for (int i = 1; i <= n; i++) {
      sb.add(items, "{\"name\":\"item " + i + "\",\"qty\":" + i + ",\"tags\":[\"t" + (i % 3) + "\"]}");
    }
  }

  static Message ask(NodeHarness h, String payload) {
    h.send(payload);
    return h.next("out");
  }

  static JsonNode result(Message m) {
    return m.payload().path("supabase");
  }

  static Map<String, String> f(String column, String operator, String value) {
    return Rig.filter(column, operator, value);
  }

  List<FakeSupabase.Seen> gets() {
    return sb.requests("GET", "/rest/v1/items");
  }

  // ---------------------------------------------------------------- select

  @Test
  void selectGivesRowsFilteredAndOrdered() {
    fill(10);
    try (NodeHarness h =
        Rig.node(
                sb,
                Map.of(
                    "table", "items",
                    "columns", "id,name",
                    "filters", List.of(f("qty", "is at least", "4"), f("qty", "is less than", "{{payload.below}}")),
                    "order", List.of(Map.of("column", "qty", "direction", "descending", "empty", "last"))))
            .start()) {
      JsonNode r = result(ask(h, "{\"below\":9}"));
      assertThat(r.path("count").asInt()).isEqualTo(5);
      assertThat(r.path("truncated").asBoolean()).isFalse();
      assertThat(r.path("rows").get(0).path("name").asString()).isEqualTo("item 8");
      assertThat(r.path("rows").get(0).has("qty")).isFalse(); // only the columns asked for
      FakeSupabase.Seen s = gets().getFirst();
      assertThat(s.q("select")).isEqualTo("id,name");
      assertThat(s.all("qty")).containsExactly("gte.4", "lt.9");
      assertThat(s.q("order")).isEqualTo("qty.desc.nullslast");
    }
  }

  @Test
  void theKeyIsSentAsApikeyAndAsBearerOnlyWhenItIsAJwt() {
    fill(1);
    try (NodeHarness h = Rig.node(sb, Map.of("table", "items")).start()) {
      ask(h, "{}");
      assertThat(gets().getFirst().header("apikey")).isEqualTo(FakeSupabase.JWT_KEY);
      assertThat(gets().getFirst().header("authorization")).isEqualTo("Bearer " + FakeSupabase.JWT_KEY);
    }
    sb.acceptKey(FakeSupabase.SECRET_KEY);
    try (NodeHarness h =
        NodeHarness.of(Supabase.class)
            .config(Map.of("project", "proj", "table", "items"))
            .service("proj", sb.project())
            .start()) {
      assertThat(result(ask(h, "{}")).path("count").asInt()).isEqualTo(1);
      FakeSupabase.Seen s = gets().getLast();
      assertThat(s.header("apikey")).isEqualTo(FakeSupabase.SECRET_KEY);
      assertThat(s.header("authorization")).isNull(); // an sb_ key is not a JWT
    }
  }

  @Test
  void aLongListFollowsThePagesUpToTheLimitAndSaysThereAreMore() {
    fill(250);
    try (NodeHarness h = Rig.node(sb, Map.of("table", "items", "mostRows", 230, "pageSize", 100, "order", List.of(Map.of("column", "id")))).start()) {
      JsonNode r = result(ask(h, "{}"));
      assertThat(r.path("count").asInt()).isEqualTo(230);
      assertThat(r.path("truncated").asBoolean()).isTrue();
      assertThat(r.path("rows").get(229).path("id").asInt()).isEqualTo(230);
      assertThat(gets()).hasSize(3);
      assertThat(gets().get(0).q("offset")).isEqualTo("0");
      assertThat(gets().get(1).q("offset")).isEqualTo("100");
      assertThat(gets().get(2).q("limit")).isEqualTo("31"); // one more than wanted says there are more
    }
  }

  @Test
  void aWholeTableIsNotSaidToBeCut() {
    fill(150);
    try (NodeHarness h = Rig.node(sb, Map.of("table", "items", "mostRows", 1000, "pageSize", 100)).start()) {
      JsonNode r = result(ask(h, "{}"));
      assertThat(r.path("count").asInt()).isEqualTo(150);
      assertThat(r.path("truncated").asBoolean()).isFalse();
      assertThat(gets()).hasSize(2);
    }
  }

  @Test
  void exactlyTheRowsAskedForIsNotCutEither() {
    fill(100);
    try (NodeHarness h = Rig.node(sb, Map.of("table", "items", "mostRows", 100, "pageSize", 100)).start()) {
      JsonNode r = result(ask(h, "{}"));
      assertThat(r.path("count").asInt()).isEqualTo(100);
      assertThat(r.path("truncated").asBoolean()).isFalse();
    }
    fill(1);
    try (NodeHarness h = Rig.node(sb, Map.of("table", "items", "mostRows", 100)).start()) {
      JsonNode r = result(ask(h, "{}"));
      assertThat(r.path("count").asInt()).isEqualTo(100);
      assertThat(r.path("truncated").asBoolean()).isTrue();
    }
  }

  @Test
  void aProjectsMaxRowsBelowTheRowsPerRequestIsReadThroughWhenSetAsThePageSize() {
    sb.maxRows = 100;
    fill(250);
    try (NodeHarness h = Rig.node(sb, Map.of("table", "items", "pageSize", 100)).start()) {
      assertThat(result(ask(h, "{}")).path("count").asInt()).isEqualTo(250);
    }
  }

  @Test
  void theFilterOperatorsAreWrittenAsPostgrestWritesThem() {
    fill(9);
    sb.add(items, "{\"name\":\"a,b (c)\",\"qty\":null}");
    Map<String, List<Map<String, String>>> cases =
        Map.of(
            "name like", List.of(f("name", "is like", "item %")),
            "name ilike", List.of(f("name", "is like, ignoring case", "ITEM 1")),
            "null", List.of(f("qty", "is null", "")),
            "not null", List.of(f("qty", "is not null", "")),
            "in", List.of(f("id", "is one of", "1, 2,3")),
            "not in", List.of(f("id", "is not one of", "1,2")),
            "quoted", List.of(f("name", "is one of", "x,a,b (c)")),
            "raw", List.of(f("or", "as PostgREST writes it", "(id.eq.1,qty.gt.8)")));
    Map<String, Integer> counts = Map.of("name like", 9, "name ilike", 1, "null", 1, "not null", 9, "in", 3, "not in", 8, "quoted", 0, "raw", 2);
    for (var e : cases.entrySet()) {
      try (NodeHarness h = Rig.node(sb, Map.of("table", "items", "filters", e.getValue())).start()) {
        assertThat(result(ask(h, "{}")).path("count").asInt()).as(e.getKey()).isEqualTo(counts.get(e.getKey()));
      }
    }
    List<String> sent = gets().stream().map(s -> s.q("id") + "|" + s.q("name") + "|" + s.q("qty") + "|" + s.q("or")).toList();
    assertThat(sent).anyMatch(x -> x.startsWith("in.(1,2,3)|"));
    assertThat(sent).anyMatch(x -> x.startsWith("not.in.(1,2)|"));
    assertThat(sent).anyMatch(x -> x.contains("in.(x,a,\"b (c)\")"));
    assertThat(sent).anyMatch(x -> x.endsWith("|(id.eq.1,qty.gt.8)"));
  }

  @Test
  void aValueIsEncodedSoItCannotAddAParameter() {
    fill(3);
    try (NodeHarness h = Rig.node(sb, Map.of("table", "items", "filters", List.of(f("name", "equals", "{{payload.n}}")))).start()) {
      JsonNode r = result(ask(h, "{\"n\":\"x&limit=1&select=id#\"}"));
      assertThat(r.path("count").asInt()).isZero();
      assertThat(gets().getFirst().q("name")).isEqualTo("eq.x&limit=1&select=id#");
      assertThat(gets().getFirst().all("limit")).hasSize(1);
    }
  }

  @Test
  void theSchemaAskedForIsSentAndOneTheProjectDoesNotExposeIsSaidInWords() {
    fill(1);
    try (NodeHarness h = Rig.node(sb, Map.of("table", "items", "schema", "private_data")).start()) {
      ask(h, "{}");
      assertThat(gets().getFirst().header("accept-profile")).isEqualTo("private_data");
    }
    try (NodeHarness h = Rig.node(sb, Map.of("table", "items", "schema", "secret")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).startsWith("Supabase answered 406 (PGRST106): The schema must be one of the following: public.").contains("Exposed schemas");
    }
  }

  @Test
  void anUnknownTableOrColumnIsSaidInWords() {
    try (NodeHarness h = Rig.node(sb, Map.of("table", "nothing")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what())
          .startsWith("Supabase answered 404 (PGRST205): Could not find the table 'public.nothing' in the schema cache.")
          .contains("Hint: Perhaps you meant the table 'public.items'.")
          .contains("check the name and the schema");
    }
    try (NodeHarness h = Rig.node(sb, Map.of("table", "items", "filters", List.of(f("nope", "equals", "1")))).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("(42703)").contains("items.nope does not exist");
    }
  }

  @Test
  void wellFormedButWrongSettingsAreSaidInWords() {
    try (NodeHarness h = Rig.node(sb, Map.of("table", "{{payload.t}}")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).isEqualTo("There is no table ({{payload.t}} is empty)");
      h.send("{\"t\":\"a/b\"}");
      assertThat(h.nextError().error().what()).contains("has a character in it that cannot be put in an address");
    }
    try (NodeHarness h = Rig.node(sb, Map.of("table", "items", "filters", List.of(f("id", "as PostgREST writes it", "")))).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).isEqualTo("The filter on id has no condition written in its value");
    }
    try (NodeHarness h = Rig.node(sb, Map.of("table", "items", "filters", List.of(f("id", "is one of", " ")))).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("'is one of' has no values");
    }
    assertThat(gets()).isEmpty();
  }

  // ---------------------------------------------------------------- insert, upsert

  @Test
  void insertMakesOneRowOrManyInOneRequestAndGivesThemBack() {
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "insert rows", "table", "items")).start()) {
      JsonNode one = result(ask(h, "{\"rows\":{\"name\":\"a\",\"qty\":1}}"));
      assertThat(one.path("count").asInt()).isEqualTo(1);
      assertThat(one.path("rows").get(0).path("id").asInt()).isEqualTo(1); // the database's own value
      JsonNode many = result(ask(h, "{\"rows\":[{\"name\":\"b\",\"qty\":2},{\"name\":\"c\",\"qty\":3}]}"));
      assertThat(many.path("count").asInt()).isEqualTo(2);
      assertThat(sb.requests("POST", "/rest/v1/items")).hasSize(2);
      assertThat(sb.requests("POST", "/rest/v1/items").get(1).json()).hasSize(2);
      assertThat(sb.requests("POST", "/rest/v1/items").get(1).header("prefer")).isEqualTo("return=representation,missing=default");
      assertThat(items.rows).hasSize(3);
    }
  }

  @Test
  void insertCanSkipTheRowsBack() {
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "insert rows", "table", "items", "returnRows", false, "data", "payload.mine")).start()) {
      JsonNode r = result(ask(h, "{\"mine\":[{\"name\":\"a\"},{\"name\":\"b\"}]}"));
      assertThat(r.path("count").asInt()).isEqualTo(2);
      assertThat(r.has("rows")).isFalse();
      assertThat(sb.requests("POST").getFirst().header("prefer")).startsWith("return=minimal");
    }
  }

  @Test
  void aRefusedInsertIsRefusedAsAWholeAndSaysWhy() {
    fill(1);
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "insert rows", "table", "items")).start()) {
      h.send("{\"rows\":[{\"name\":\"new\"},{\"id\":1,\"name\":\"clash\"}]}");
      String what = h.nextError().error().what();
      assertThat(what)
          .startsWith("Supabase answered 409 (23505): duplicate key value violates unique constraint \"items_pkey\".")
          .contains("Details: Key (id)=(1) already exists.")
          .contains("A unique value is already there.");
      assertThat(items.rows).hasSize(1); // the first of the two was not kept either
      h.send("{\"rows\":[{\"name\":\"x\",\"qty\":\"many\"}]}");
      assertThat(h.nextError().error().what()).contains("(22P02)").contains("invalid input syntax for type integer");
    }
  }

  @Test
  void theRowsGivenAreCheckedInWords() {
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "insert rows", "table", "items")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).isEqualTo("There is nothing at payload.rows in the Modcron message");
      h.send("{\"rows\":5}");
      assertThat(h.nextError().error().what()).isEqualTo("payload.rows must be an object (one row) or a list of objects, not a number");
      h.send("{\"rows\":[]}");
      assertThat(h.nextError().error().what()).isEqualTo("payload.rows is an empty list: there is no row to insert");
      h.send("{\"rows\":[{\"a\":1},3]}");
      assertThat(h.nextError().error().what()).isEqualTo("Item 1 of payload.rows must be an object of columns, not a number");
    }
    assertThat(sb.requests("POST")).isEmpty();
  }

  @Test
  void tooManyRowsForOneRequestAreRefusedInWordsNotSplit() {
    StringBuilder b = new StringBuilder("{\"rows\":[");
    for (int i = 0; i < Supabase.MOST_WRITTEN + 1; i++) {
      b.append(i == 0 ? "" : ",").append("{\"n\":").append(i).append('}');
    }
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "insert rows", "table", "items")).start()) {
      h.send(b.append("]}").toString());
      assertThat(h.nextError().error().what()).startsWith("10,001 rows in one go is more than the 10,000 one request takes");
    }
    assertThat(sb.requests("POST")).isEmpty();
  }

  @Test
  void anInsertIsNeverSentAgainOnceItMayHaveReachedSupabase() {
    for (FakeSupabase.Reply lost : List.of(FakeSupabase.Reply.dropped(), FakeSupabase.Reply.pg(502, "XX000", "Bad gateway", null, null))) {
      sb.failNext(lost);
      int before = sb.requests("POST").size();
      try (NodeHarness h = Rig.node(sb, Map.of("operation", "insert rows", "table", "items")).start()) {
        h.send("{\"rows\":{\"name\":\"only once\"}}");
        String what = h.nextError().error().what();
        assertThat(what).contains("may or may not have been carried out");
        assertThat(sb.requests("POST").size() - before).as(what).isEqualTo(1);
      }
    }
  }

  @Test
  void upsertUpdatesTheRowThatIsThereOrLeavesItAsItIs() {
    fill(2);
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "upsert rows", "table", "items")).start()) {
      JsonNode r = result(ask(h, "{\"rows\":[{\"id\":2,\"name\":\"changed\"},{\"id\":9,\"name\":\"new\"}]}"));
      assertThat(r.path("count").asInt()).isEqualTo(2);
      assertThat(items.rows).hasSize(3);
      assertThat(items.rows.get(1).path("name").asString()).isEqualTo("changed");
      assertThat(items.rows.get(1).path("qty").asInt()).isEqualTo(2); // a column not given is kept
      assertThat(sb.requests("POST").getFirst().header("prefer")).contains("resolution=merge-duplicates");
    }
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "upsert rows", "table", "items", "ifThere", "leave it as it is", "onConflict", "id")).start()) {
      JsonNode r = result(ask(h, "{\"rows\":[{\"id\":1,\"name\":\"kept?\"},{\"id\":10,\"name\":\"added\"}]}"));
      assertThat(r.path("count").asInt()).isEqualTo(1); // the one that was there is left out
      assertThat(items.rows.getFirst().path("name").asString()).isEqualTo("item 1");
      FakeSupabase.Seen s = sb.requests("POST").getLast();
      assertThat(s.q("on_conflict")).isEqualTo("id");
      assertThat(s.header("prefer")).contains("resolution=ignore-duplicates");
    }
  }

  // ---------------------------------------------------------------- update, delete

  @Test
  void updateChangesTheRowsThatMatchAndGivesThemBack() {
    fill(5);
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "update rows", "table", "items", "filters", List.of(f("qty", "is at least", "4")))).start()) {
      JsonNode r = result(ask(h, "{\"row\":{\"name\":\"big\"}}"));
      assertThat(r.path("count").asInt()).isEqualTo(2);
      assertThat(r.path("rows").get(0).path("name").asString()).isEqualTo("big");
      assertThat(items.rows.stream().filter(x -> x.path("name").asString().equals("big"))).hasSize(2);
      assertThat(sb.requests("PATCH").getFirst().q("qty")).isEqualTo("gte.4");
    }
  }

  @Test
  void updateCountsTheRowsWhenTheyAreNotGivenBack() {
    fill(5);
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "update rows", "table", "items", "returnRows", false, "filters", List.of(f("qty", "is at most", "3")))).start()) {
      JsonNode r = result(ask(h, "{\"row\":{\"qty\":0}}"));
      assertThat(r.path("count").asInt()).isEqualTo(3);
      assertThat(r.has("rows")).isFalse();
    }
  }

  @Test
  void anUpdateOrADeleteWithoutAFilterIsRefusedByTheDraftCheckSoItNeverRuns() {
    fill(3);
    for (String op : List.of("update rows", "delete rows")) {
      Map<String, Object> config = Map.of("operation", op, "table", "items");
      assertThat(CatalogueTest.problems(config)).extracting(com.modcron.node.Problem::field).contains("filters");
      assertThatThrownBy(() -> Rig.node(sb, config).start())
          .hasMessageContaining("needs at least one filter: without one it would change every row");
    }
    assertThat(items.rows).hasSize(3);
    assertThat(sb.requests("PATCH")).isEmpty();
    assertThat(sb.requests("DELETE")).isEmpty();
  }

  @Test
  void theColumnsToChangeAreCheckedInWords() {
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "update rows", "table", "items", "filters", List.of(f("id", "equals", "1")))).start()) {
      h.send("{\"row\":[1]}");
      assertThat(h.nextError().error().what()).isEqualTo("payload.row must be an object of the columns to change, not a list");
      h.send("{\"row\":{}}");
      assertThat(h.nextError().error().what()).isEqualTo("There are no columns to change in payload.row");
    }
  }

  @Test
  void deleteRemovesTheRowsThatMatchAndSaysWhich() {
    fill(5);
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "delete rows", "table", "items", "filters", List.of(f("id", "equals", "{{payload.id}}")))).start()) {
      JsonNode r = result(ask(h, "{\"id\":3}"));
      assertThat(r.path("count").asInt()).isEqualTo(1);
      assertThat(r.path("rows").get(0).path("name").asString()).isEqualTo("item 3");
      assertThat(items.rows).hasSize(4);
    }
  }

  @Test
  void aDeleteWhoseAnswerWasLostIsSentOnceAndSaysItMayHaveBeenCarriedOut() {
    fill(2);
    sb.failNext(FakeSupabase.Reply.dropped());
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "delete rows", "table", "items", "filters", List.of(f("id", "equals", "1")))).start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("may").contains("carried out").doesNotContain("Try again");
      assertThat(sb.requests("DELETE")).hasSize(1);
    }
  }

  @Test
  void anAnswerThatCannotBeReadAfterTheSendSaysItMayHaveBeenCarriedOutNeverTryAgain() throws Exception {
    // an answer that says it is 3 GB long: more than a client reads, so it cannot be read, after the request was sent
    java.util.concurrent.atomic.AtomicInteger posts = new java.util.concurrent.atomic.AtomicInteger();
    com.sun.net.httpserver.HttpServer server =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", x -> {
      posts.incrementAndGet();
      x.getRequestBody().readAllBytes();
      x.getResponseHeaders().add("Content-Type", "application/json");
      x.sendResponseHeaders(201, 3_000_000_000L);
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
              .config(Map.of("project", "proj", "operation", "insert rows", "table", "items"))
              .service("proj", project)
              .start()) {
        h.send("{\"rows\":{\"name\":\"once\"}}");
        String what = h.nextError().error().what();
        assertThat(what)
            .startsWith("Supabase received the request, but its answer could not be read (")
            .contains("may or may not have been carried out")
            .doesNotContain("Try again");
        assertThat(posts.get()).isEqualTo(1);
      }
    } finally {
      server.stop(0);
    }
  }

  // ---------------------------------------------------------------- functions

  @Test
  void aFunctionIsCalledWithArgumentsByNameAndItsAnswerIsTheResult() {
    sb.functions.put("add_numbers", a -> a.path("a").asInt() + a.path("b").asInt());
    sb.functions.put("rows_of", a -> JSON(a.path("who").asString()));
    sb.functions.put("nothing", a -> null);
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "call function", "function", "add_numbers")).start()) {
      assertThat(result(ask(h, "{\"args\":{\"a\":2,\"b\":40}}")).asInt()).isEqualTo(42);
      assertThat(sb.requests("POST", "/rest/v1/rpc/add_numbers").getFirst().json().path("a").asInt()).isEqualTo(2);
    }
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "call function", "function", "rows_of", "data", "payload.me")).start()) {
      assertThat(result(ask(h, "{\"me\":{\"who\":\"ann\"}}")).path("who").asString()).isEqualTo("ann");
    }
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "call function", "function", "nothing")).start()) {
      assertThat(result(ask(h, "{}")).isNull()).isTrue();
      assertThat(sb.requests("POST", "/rest/v1/rpc/nothing").getFirst().text()).isEqualTo("{}");
    }
  }

  static JsonNode JSON(String who) {
    return FakeSupabase.JSON.readTree("{\"who\":\"" + who + "\"}");
  }

  @Test
  void aFunctionThatIsNotThereOrGivenWrongArgumentsIsSaidInWords() {
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "call function", "function", "nope")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).startsWith("Supabase answered 404 (PGRST202): Could not find the function public.nope").contains("matches them by name");
    }
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "call function", "function", "f")).start()) {
      h.send("{\"args\":[1,2]}");
      assertThat(h.nextError().error().what()).isEqualTo("payload.args must be an object of arguments by name, not a list");
    }
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "call function", "function", "f", "data", "payload.x")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).isEqualTo("There is nothing at payload.x in the Modcron message");
    }
  }

  @Test
  void aFunctionCallIsNeverSentAgainOnceItMayHaveReachedSupabase() {
    sb.functions.put("pay", a -> "ok");
    sb.failNext(FakeSupabase.Reply.dropped());
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "call function", "function", "pay")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("may or may not have been carried out");
      assertThat(sb.requests("POST")).hasSize(1);
    }
  }

  // ---------------------------------------------------------------- the key

  @Test
  void aKeySupabaseRefusesRaisesTheAlarmAndIsNeverInAnythingWritten() {
    String wrong = "eyJhbGciOiJIUzI1NiJ9.WRONGWRONGWRONG.ffffffffffffffffffffffffffffffff";
    try (NodeHarness h =
        NodeHarness.of(Supabase.class)
            .config(Map.of("project", "proj", "table", "items"))
            .service("proj", new SupabaseProject(sb.base(), wrong))
            .start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).startsWith("Supabase answered 401: Invalid API key.").contains("The API key was not accepted");
      assertThat(h.awaitAlarm()).isNotNull();
      assertThat(what).doesNotContain(wrong).doesNotContain("ffffffffffff");
      assertThat(String.join("\n", h.log())).doesNotContain(wrong).doesNotContain("ffffffffffff");
      assertThat(h.alarm().text()).doesNotContain(wrong).doesNotContain("ffffffffffff");
    }
  }

  @Test
  void aKeyThatMayNotDoThisIsNotCalledARefusedKey() {
    sb.failNext(FakeSupabase.Reply.pg(403, "42501", "permission denied for table items", null, null));
    try (NodeHarness h = Rig.node(sb, Map.of("table", "items")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("(42501)").contains("row level security policy or a missing grant");
      assertThat(h.alarm()).isNull();
    }
  }

  @Test
  void aKeyWithASpaceInItIsRefusedWithoutShowingIt() {
    try (NodeHarness h =
        NodeHarness.of(Supabase.class)
            .config(Map.of("project", "proj", "table", "items"))
            .service("proj", new SupabaseProject(sb.base(), "abc defSECRETPART"))
            .start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("has a space or a control character in it").doesNotContain("SECRETPART");
    }
  }

  @Test
  void aServiceThatIsNotThereIsRefusedByTheDraftCheck() {
    assertThatThrownBy(() -> NodeHarness.of(Supabase.class).config(Map.of("project", "gone", "table", "items")).start())
        .hasMessageContaining("No service named 'gone'");
  }

  // ---------------------------------------------------------------- trouble

  @Test
  void aThrottleIsWaitedOutAsSupabaseAsksAndTriedAgain() throws Exception {
    fill(3);
    sb.failNext(FakeSupabase.Reply.rateLimit());
    try (NodeHarness h = Rig.node(sb, Map.of("table", "items")).start()) {
      h.send("{}");
      Rounds.until(() -> h.log().stream().anyMatch(l -> l.contains("429")));
      assertThat(gets()).hasSize(1); // it is waiting
      h.advance(Duration.ofSeconds(7));
      assertThat(result(h.next("out")).path("count").asInt()).isEqualTo(3);
      assertThat(gets()).hasSize(2);
    }
  }

  @Test
  void aSelectWhoseConnectionWasLostIsAskedAgain() {
    fill(2);
    sb.failNext(FakeSupabase.Reply.dropped());
    try (NodeHarness h = Rig.node(sb, Map.of("table", "items")).start()) {
      assertThat(result(ask(h, "{}")).path("count").asInt()).isEqualTo(2);
      assertThat(gets()).hasSize(2);
    }
  }

  @Test
  void anOutageIsSaidInWordsAfterTheTries() {
    FakeSupabase.Reply down = FakeSupabase.Reply.json(503, FakeSupabase.F.objectNode().put("message", "upstream down"));
    sb.failNext(down, down, down, down, down);
    try (NodeHarness h = Rig.node(sb, Map.of("table", "items")).start()) {
      h.send("{}");
      for (int i = 0; i < 40 && h.received("error").isEmpty(); i++) {
        Rounds.sleep(50);
        h.advance(Duration.ofSeconds(10)); // each wait of the kit's tries is let go as it begins
      }
      assertThat(gets()).hasSize(5);
      assertThat(h.nextError().error().what()).contains("Supabase answered 503: upstream down.").contains("Supabase is having trouble");
    }
  }

  // ---------------------------------------------------------------- simulate

  @Test
  void simulatedNothingIsChangedAndNoFunctionIsCalled() {
    fill(3);
    sb.functions.put("pay", a -> "paid");
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "delete rows", "table", "items", "filters", List.of(f("id", "equals", "1")))).simulating(true).start()) {
      JsonNode p = result(ask(h, "{}"));
      assertThat(p.path("simulated").asBoolean()).isTrue();
      assertThat(p.path("address").asString()).isEqualTo("?id=eq.1");
      assertThat(sb.requests("DELETE")).isEmpty();
      assertThat(items.rows).hasSize(3);
    }
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "insert rows", "table", "items")).simulating(true).start()) {
      JsonNode p = result(ask(h, "{\"rows\":{\"name\":\"x\"}}"));
      assertThat(p.path("simulated").asBoolean()).isTrue();
      assertThat(p.path("rows").asInt()).isEqualTo(1);
      assertThat(p.path("first").get(0).path("name").asString()).isEqualTo("x");
    }
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "update rows", "table", "items", "filters", List.of(f("id", "equals", "1")))).simulating(true).start()) {
      assertThat(result(ask(h, "{\"row\":{\"name\":\"y\"}}")).path("simulated").asBoolean()).isTrue();
    }
    try (NodeHarness h = Rig.node(sb, Map.of("operation", "call function", "function", "pay")).simulating(true).start()) {
      assertThat(result(ask(h, "{\"args\":{\"x\":1}}")).path("body").path("x").asInt()).isEqualTo(1);
    }
    assertThat(sb.requests("POST")).isEmpty();
    assertThat(sb.requests("PATCH")).isEmpty();
    assertThat(items.rows).hasSize(3);
  }

  @Test
  void aSimulatedSelectReadsAtMostTenRowsInOneRequest() {
    fill(50);
    try (NodeHarness h = Rig.node(sb, Map.of("table", "items")).simulating(true).start()) {
      JsonNode r = result(ask(h, "{}"));
      assertThat(r.path("count").asInt()).isEqualTo(10);
      assertThat(r.path("truncated").asBoolean()).isTrue();
      assertThat(r.path("simulated").asBoolean()).isTrue();
      assertThat(gets()).hasSize(1);
      assertThat(gets().getFirst().q("limit")).isEqualTo("11");
    }
  }
}
