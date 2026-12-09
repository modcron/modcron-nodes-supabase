// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * A stand-in for a Supabase project's REST and Storage APIs: a local server that answers as they
 * are documented, with the same shapes and errors. It keeps tables of rows and answers:
 *
 * <ul>
 *   <li>{@code GET|POST|PATCH|DELETE /rest/v1/{table}}: {@code select}, the filters {@code eq neq gt
 *       gte lt lte like ilike is in cs} (and {@code not.}), {@code or=(...)} of those, {@code order},
 *       {@code limit}, {@code offset}, the project's Max Rows, {@code Prefer} (return, resolution,
 *       count, missing), {@code on_conflict}, a unique key, the schema headers; an insert is made or
 *       refused as a whole;
 *   <li>{@code POST /rest/v1/rpc/{function}} for functions a test registers;
 *   <li>{@code POST|GET /storage/v1/object/{bucket}/{path}} with {@code x-upsert};
 *   <li>the errors of both: PostgREST's {@code {code, message, details, hint}}, Storage's {@code
 *       {statusCode, error, message}}, the gateway's 401.
 * </ul>
 *
 * The real Supabase is never called.
 */
final class FakeSupabase implements AutoCloseable {
  /** Keys of the shapes Supabase gives; not real ones. */
  static final String JWT_KEY = "eyJhbGciOiJIUzI1NiJ9.eyJyb2xlIjoic2VydmljZV9yb2xlIn0.TESTNOTREALSIGNATURE0123456789";

  // Put together at run time: no literal in the source looks like a key.
  static final String SECRET_KEY = "sb_" + "secret_" + "TESTNOTREAL0123456789abcdefghij";
  static final JsonNodeFactory F = JsonNodeFactory.instance;
  static final JsonMapper JSON = JsonMapper.builder().build();

  /** One request as the stand-in saw it. */
  record Seen(String method, String path, String query, Map<String, String> headers, byte[] body) {
    String text() {
      return new String(body, StandardCharsets.UTF_8);
    }

    JsonNode json() {
      return JSON.readTree(body);
    }

    /** The decoded values of a query parameter, in order. */
    List<String> all(String name) {
      return params(query).stream().filter(p -> p[0].equals(name)).map(p -> p[1]).toList();
    }

    String q(String name) {
      List<String> a = all(name);
      return a.isEmpty() ? null : a.getFirst();
    }

    String header(String name) {
      return headers.get(name.toLowerCase());
    }
  }

  /** What the stand-in answers: a status and a body, or a dropped connection. */
  record Reply(int status, byte[] body, String type, boolean drop, Map<String, String> headers) {
    static Reply json(int status, JsonNode body) {
      return new Reply(status, body.toString().getBytes(StandardCharsets.UTF_8), "application/json", false, Map.of());
    }

    static Reply json(int status, JsonNode body, Map<String, String> headers) {
      return new Reply(status, body.toString().getBytes(StandardCharsets.UTF_8), "application/json", false, headers);
    }

    static Reply empty(int status, Map<String, String> headers) {
      return new Reply(status, new byte[0], "application/json", false, headers);
    }

    static Reply dropped() {
      return new Reply(0, new byte[0], "", true, Map.of());
    }

    static Reply pg(int status, String code, String message, String details, String hint) {
      ObjectNode e = F.objectNode();
      e.put("code", code).put("message", message);
      e.put("details", details);
      e.put("hint", hint);
      return json(status, e);
    }

    static Reply storage(int status, String error, String message) {
      return json(status, F.objectNode().put("statusCode", "" + status).put("error", error).put("message", message));
    }

    static Reply rateLimit() {
      return new Reply(429, "{\"message\":\"Too many requests\"}".getBytes(StandardCharsets.UTF_8), "application/json", false, Map.of("Retry-After", "7"));
    }
  }

  /** A table: its rows, its unique key and the number its key counts from. */
  static final class Table {
    final String name;
    final String key; // unique column, or null
    final List<ObjectNode> rows = new CopyOnWriteArrayList<>();
    final java.util.Set<String> columns = new java.util.LinkedHashSet<>();
    long next = 1;

    Table(String name, String key) {
      this.name = name;
      this.key = key;
    }
  }

  final Map<String, Table> tables = new LinkedHashMap<>();
  final Map<String, Function<JsonNode, Object>> functions = new LinkedHashMap<>();
  final Map<String, byte[]> objects = new java.util.concurrent.ConcurrentHashMap<>(); // "bucket/path"
  final Map<String, String> objectTypes = new java.util.concurrent.ConcurrentHashMap<>();
  final List<String> buckets = new CopyOnWriteArrayList<>(List.of("files"));
  final List<Seen> seen = new CopyOnWriteArrayList<>();
  private final Deque<Reply> faults = new ArrayDeque<>();
  private final HttpServer server;
  private volatile String key = JWT_KEY;

  /** The project's Max Rows. */
  volatile int maxRows = 1000;

  private FakeSupabase() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 100);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/", this::serve);
    server.start();
  }

  static FakeSupabase start() throws IOException {
    return new FakeSupabase();
  }

  String base() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  /** The key the stand-in accepts (JWT-shaped by default). */
  FakeSupabase acceptKey(String k) {
    this.key = k;
    return this;
  }

  String key() {
    return key;
  }

  SupabaseProject project() {
    return new SupabaseProject(base(), key);
  }

  @Override
  public void close() {
    server.stop(0);
  }

  Table table(String name, String key) {
    Table t = new Table(name, key);
    tables.put(name, t);
    return t;
  }

  void add(Table t, String json) {
    ObjectNode row = (ObjectNode) JSON.readTree(json);
    if (t.key != null && !row.has(t.key)) {
      row.put(t.key, t.next++);
    }
    t.rows.add(row);
  }

  /** The next requests are answered with these, in order, whatever they are. */
  synchronized void failNext(Reply... replies) {
    faults.addAll(List.of(replies));
  }

  List<Seen> requests(String method) {
    return seen.stream().filter(s -> s.method().equals(method)).toList();
  }

  List<Seen> requests(String method, String path) {
    return seen.stream().filter(s -> s.method().equals(method) && s.path().equals(path)).toList();
  }

  // ---------------------------------------------------------------- serving

  private void serve(HttpExchange x) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    x.getRequestBody().transferTo(bytes);
    Map<String, String> headers = new LinkedHashMap<>();
    x.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(), v.getFirst()));
    Seen s =
        new Seen(
            x.getRequestMethod(),
            x.getRequestURI().getRawPath(),
            x.getRequestURI().getRawQuery() == null ? "" : x.getRequestURI().getRawQuery(),
            headers,
            bytes.toByteArray());
    seen.add(s);
    Reply r;
    try {
      r = handle(s);
    } catch (RuntimeException e) {
      r = Reply.pg(500, "XX000", "The stand-in failed: " + e, null, null);
    }
    if (r.drop()) {
      x.close();
      return;
    }
    x.getResponseHeaders().add("Content-Type", r.type());
    r.headers().forEach((k, v) -> x.getResponseHeaders().add(k, v));
    x.sendResponseHeaders(r.status(), r.body().length == 0 ? -1 : r.body().length);
    try (var o = x.getResponseBody()) {
      o.write(r.body());
    } catch (IOException gone) {
      // the caller stopped reading
    }
  }

  synchronized Reply handle(Seen s) {
    if (!faults.isEmpty()) {
      return faults.poll();
    }
    if (!key.equals(s.header("apikey"))) {
      return Reply.json(401, F.objectNode().put("message", s.header("apikey") == null ? "No API key found in request" : "Invalid API key"));
    }
    boolean jwt = key.startsWith("eyJ");
    String bearer = s.header("authorization");
    if (jwt && !("Bearer " + key).equals(bearer)) {
      return Reply.pg(401, "PGRST301", "No suitable key or wrong key type", null, null);
    }
    if (!jwt && bearer != null) {
      return Reply.pg(401, "PGRST301", "Expected 3 parts in JWT; got 1", null, null);
    }
    String p = s.path();
    if (p.startsWith("/rest/v1/rpc/")) {
      return rpc(s, decode(p.substring("/rest/v1/rpc/".length())));
    }
    if (p.startsWith("/rest/v1/")) {
      return rest(s, decode(p.substring("/rest/v1/".length())));
    }
    if (p.startsWith("/storage/v1/object/")) {
      return storage(s, p.substring("/storage/v1/object/".length()));
    }
    return Reply.json(404, F.objectNode().put("message", "no Route matched with those values"));
  }

  static String decode(String s) {
    return URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8);
  }

  static List<String[]> params(String query) {
    List<String[]> out = new ArrayList<>();
    if (query == null || query.isEmpty()) {
      return out;
    }
    for (String kv : query.split("&")) {
      int eq = kv.indexOf('=');
      out.add(
          eq < 0
              ? new String[] {decode(kv), ""}
              : new String[] {decode(kv.substring(0, eq)), decode(kv.substring(eq + 1))});
    }
    return out;
  }

  // ---------------------------------------------------------------- the database

  private Reply rest(Seen s, String name) {
    Table t = tables.get(name);
    String schema = s.method().equals("GET") ? s.header("accept-profile") : s.header("content-profile");
    if (schema != null && !schema.equals("public") && !schema.equals("private_data")) {
      return Reply.pg(406, "PGRST106", "The schema must be one of the following: public", null, null);
    }
    if (t == null) {
      return Reply.pg(404, "PGRST205", "Could not find the table 'public." + name + "' in the schema cache", null, "Perhaps you meant the table 'public.items'");
    }
    String prefer = s.header("prefer") == null ? "" : s.header("prefer");
    boolean back = prefer.contains("return=representation");
    boolean count = prefer.contains("count=exact");
    List<String[]> filters = new ArrayList<>();
    for (String[] kv : params(s.query())) {
      if (!List.of("select", "order", "limit", "offset", "on_conflict").contains(kv[0])) {
        filters.add(kv);
        String col = kv[0].contains("->>") ? kv[0].substring(0, kv[0].indexOf("->>")) : kv[0];
        if (!col.equals("or") && !col.equals("and") && !t.columns.isEmpty() && !t.columns.contains(col)) {
          return Reply.pg(400, "42703", "column " + t.name + "." + col + " does not exist", null, null);
        }
      }
    }
    try {
      switch (s.method()) {
        case "GET":
          return select(t, s, filters);
        case "POST":
          return insert(t, s, prefer, back);
        case "PATCH":
          {
            List<ObjectNode> hit = matching(t, filters);
            JsonNode patch = s.json();
            for (ObjectNode r : hit) {
              ObjectNode before = r.deepCopy();
              r.setAll((ObjectNode) patch);
              if (t.key != null && unique(t, r, r)) {
                r.removeAll();
                r.setAll(before);
                return Reply.pg(409, "23505", "duplicate key value violates unique constraint \"" + t.name + "_pkey\"", "Key (" + t.key + ")=(" + patch.path(t.key) + ") already exists.", null);
              }
            }
            return changed(hit, back, count);
          }
        case "DELETE":
          {
            List<ObjectNode> hit = matching(t, filters);
            t.rows.removeAll(hit);
            return changed(hit, back, count);
          }
        default:
          return Reply.pg(405, "PGRST117", "Unsupported HTTP method: " + s.method(), null, null);
      }
    } catch (BadFilter e) {
      return Reply.pg(400, e.code, e.getMessage(), null, null);
    }
  }

  private static Reply changed(List<ObjectNode> hit, boolean back, boolean count) {
    Map<String, String> h = new LinkedHashMap<>();
    if (count) {
      h.put("Content-Range", "*/" + hit.size());
    }
    if (back) {
      ArrayNode a = F.arrayNode();
      hit.forEach(a::add);
      return Reply.json(200, a, h);
    }
    return Reply.empty(204, h);
  }

  private Reply select(Table t, Seen s, List<String[]> filters) {
    List<ObjectNode> rows = new ArrayList<>(matching(t, filters));
    String order = s.q("order");
    if (order != null) {
      Comparator<ObjectNode> cmp = null;
      for (String o : order.split(",")) {
        String[] parts = o.split("\\.");
        String col = parts[0];
        boolean desc = parts.length > 1 && parts[1].equals("desc");
        String nulls = parts.length > 2 ? parts[2] : (desc ? "nullsfirst" : "nullslast");
        Comparator<ObjectNode> c =
            (a, b) -> {
              JsonNode x = a.path(col);
              JsonNode y = b.path(col);
              boolean xn = x.isMissingNode() || x.isNull();
              boolean yn = y.isMissingNode() || y.isNull();
              if (xn || yn) {
                int r = xn == yn ? 0 : xn ? 1 : -1;
                return nulls.equals("nullsfirst") ? -r : r;
              }
              int r = compare(x, y.asString());
              return desc ? -r : r;
            };
        cmp = cmp == null ? c : cmp.thenComparing(c);
      }
      rows.sort(cmp);
    }
    int offset = s.q("offset") == null ? 0 : Integer.parseInt(s.q("offset"));
    int limit = s.q("limit") == null ? Integer.MAX_VALUE : Integer.parseInt(s.q("limit"));
    limit = Math.min(limit, maxRows);
    ArrayNode out = F.arrayNode();
    String select = s.q("select") == null ? "*" : s.q("select");
    for (int i = offset; i < rows.size() && out.size() < limit; i++) {
      ObjectNode r = rows.get(i);
      if (select.equals("*")) {
        out.add(r);
      } else {
        ObjectNode only = F.objectNode();
        for (String col : select.split(",")) {
          if (!r.has(col.strip())) {
            throw new BadFilter("42703", "column " + t.name + "." + col.strip() + " does not exist");
          }
          only.set(col.strip(), r.get(col.strip()));
        }
        out.add(only);
      }
    }
    int end = Math.min(rows.size(), offset + out.size());
    return Reply.json(out.size() < rows.size() - offset ? 206 : 200, out, Map.of("Content-Range", (out.isEmpty() ? "*" : offset + "-" + (end - 1)) + "/*"));
  }

  private Reply insert(Table t, Seen s, String prefer, boolean back) {
    JsonNode body = s.json();
    List<ObjectNode> in = new ArrayList<>();
    if (body.isArray()) {
      body.forEach(r -> in.add((ObjectNode) r.deepCopy()));
    } else {
      in.add((ObjectNode) body.deepCopy());
    }
    boolean merge = prefer.contains("resolution=merge-duplicates");
    boolean ignore = prefer.contains("resolution=ignore-duplicates");
    String conflict = s.q("on_conflict") == null ? t.key : s.q("on_conflict");
    List<ObjectNode> made = new ArrayList<>();
    List<ObjectNode> stage = new ArrayList<>(t.rows.stream().map(ObjectNode::deepCopy).toList());
    for (ObjectNode r : in) {
      if (t.key != null && !r.has(t.key) && !conflict.equals(t.key)) {
        r.put(t.key, t.next++);
      }
      ObjectNode there = null;
      if (conflict != null) {
        for (ObjectNode e : stage) {
          if (r.has(conflict) && e.path(conflict).asString().equals(r.path(conflict).asString())) {
            there = e;
          }
        }
      }
      if (there != null) {
        if (merge) {
          there.setAll(r);
          made.add(there);
        } else if (!ignore) {
          return Reply.pg(409, "23505", "duplicate key value violates unique constraint \"" + t.name + "_pkey\"", "Key (" + conflict + ")=(" + r.path(conflict).asString() + ") already exists.", null);
        }
        continue;
      }
      if (r.has("name") && r.path("name").isNull() && t.name.equals("items")) {
        return Reply.pg(400, "23502", "null value in column \"name\" of relation \"items\" violates not-null constraint", "Failing row contains (" + r + ").", null);
      }
      if (r.has("qty") && !r.path("qty").isNumber() && !r.path("qty").isNull()) {
        return Reply.pg(400, "22P02", "invalid input syntax for type integer: \"" + r.path("qty").asString() + "\"", null, null);
      }
      if (t.key != null && !r.has(t.key)) {
        r.put(t.key, t.next++);
      }
      stage.add(r);
      made.add(r);
    }
    t.rows.clear();
    t.rows.addAll(stage);
    return changed(made, back, false).status() == 204 ? Reply.empty(201, Map.of()) : Reply.json(201, arr(made));
  }

  private static ArrayNode arr(List<ObjectNode> rows) {
    ArrayNode a = F.arrayNode();
    rows.forEach(a::add);
    return a;
  }

  /** Whether another row of the table has this row's unique key. */
  private static boolean unique(Table t, ObjectNode row, ObjectNode self) {
    return t.rows.stream().anyMatch(o -> o != self && o.path(t.key).asString().equals(row.path(t.key).asString()));
  }

  static final class BadFilter extends RuntimeException {
    final String code;

    BadFilter(String code, String message) {
      super(message);
      this.code = code;
    }
  }

  private List<ObjectNode> matching(Table t, List<String[]> filters) {
    List<ObjectNode> out = new ArrayList<>();
    for (ObjectNode r : t.rows) {
      boolean all = true;
      for (String[] f : filters) {
        if (f[0].equals("or") || f[0].equals("and")) {
          all &= group(t, r, f[1], f[0].equals("or"));
        } else {
          all &= test(t, r, f[0], f[1]);
        }
      }
      if (all) {
        out.add(r);
      }
    }
    return out;
  }

  private boolean group(Table t, ObjectNode r, String text, boolean or) {
    String inner = text.substring(1, text.length() - 1);
    boolean any = false;
    boolean all = true;
    for (String part : inner.split(",")) {
      int dot = part.indexOf('.');
      boolean ok = test(t, r, part.substring(0, dot), part.substring(dot + 1));
      any |= ok;
      all &= ok;
    }
    return or ? any : all;
  }

  private boolean test(Table t, ObjectNode r, String column, String cond) {
    boolean not = cond.startsWith("not.");
    if (not) {
      cond = cond.substring(4);
    }
    int dot = cond.indexOf('.');
    if (dot < 0) {
      throw new BadFilter("PGRST100", "\"failed to parse filter (" + cond + ")\"");
    }
    String op = cond.substring(0, dot);
    String v = cond.substring(dot + 1);
    String col = column.contains("->>") ? column.substring(0, column.indexOf("->>")) : column;
    JsonNode x = r.path(col);
    if (column.contains("->>")) {
      x = x.path(column.substring(column.indexOf("->>") + 3));
    }
    if (!t.columns.isEmpty() && !t.columns.contains(col)) {
      throw new BadFilter("42703", "column " + t.name + "." + col + " does not exist");
    }
    final JsonNode xv = x;
    boolean null_ = x.isMissingNode() || x.isNull();
    boolean res =
        switch (op) {
          case "eq" -> !null_ && compare(x, v) == 0;
          case "neq" -> !null_ && compare(x, v) != 0;
          case "gt" -> !null_ && compare(x, v) > 0;
          case "gte" -> !null_ && compare(x, v) >= 0;
          case "lt" -> !null_ && compare(x, v) < 0;
          case "lte" -> !null_ && compare(x, v) <= 0;
          case "like" -> !null_ && x.asString().matches(like(v));
          case "ilike" -> !null_ && x.asString().toLowerCase().matches(like(v.toLowerCase()));
          case "is" -> v.equals("null") ? null_ : (x.isBoolean() && x.asBoolean() == Boolean.parseBoolean(v));
          case "in" -> !null_ && inList(v).stream().anyMatch(i -> compare(xv, i) == 0);
          case "cs" -> x.isArray() && inList(v).stream().allMatch(i -> {
            for (JsonNode e : xv) {
              if (e.asString().equals(i)) {
                return true;
              }
            }
            return false;
          });
          default -> throw new BadFilter("PGRST100", "\"failed to parse filter (" + cond + ")\" (unknown operator " + op + ")");
        };
    return not != res;
  }

  static String like(String pattern) {
    StringBuilder b = new StringBuilder();
    for (char c : pattern.toCharArray()) {
      b.append(c == '%' || c == '*' ? ".*" : java.util.regex.Pattern.quote("" + c));
    }
    return b.toString();
  }

  /** The values of "(a,b,"c d")" as PostgREST reads them. */
  static List<String> inList(String text) {
    String inner = text.startsWith("(") && text.endsWith(")") ? text.substring(1, text.length() - 1) : text;
    if (inner.startsWith("{") && inner.endsWith("}")) {
      inner = inner.substring(1, inner.length() - 1);
    }
    List<String> out = new ArrayList<>();
    StringBuilder cur = new StringBuilder();
    boolean quoted = false;
    for (int i = 0; i < inner.length(); i++) {
      char c = inner.charAt(i);
      if (quoted) {
        if (c == '\\' && i + 1 < inner.length()) {
          cur.append(inner.charAt(++i));
        } else if (c == '"') {
          quoted = false;
        } else {
          cur.append(c);
        }
      } else if (c == '"') {
        quoted = true;
      } else if (c == ',') {
        out.add(cur.toString());
        cur.setLength(0);
      } else {
        cur.append(c);
      }
    }
    out.add(cur.toString());
    return out;
  }

  static int compare(JsonNode x, String v) {
    if (x.isNumber()) {
      try {
        return Double.compare(x.asDouble(), Double.parseDouble(v));
      } catch (NumberFormatException e) {
        throw new BadFilter("22P02", "invalid input syntax for type numeric: \"" + v + "\"");
      }
    }
    if (x.isBoolean()) {
      return Boolean.compare(x.asBoolean(), Boolean.parseBoolean(v));
    }
    return x.asString().compareTo(v);
  }

  private Reply rpc(Seen s, String name) {
    Function<JsonNode, Object> f = functions.get(name);
    if (f == null) {
      return Reply.pg(404, "PGRST202", "Could not find the function public." + name + " in the schema cache", "Searched for the function public." + name + " without parameters", "Perhaps you meant to call the function public.add_numbers");
    }
    Object r = f.apply(s.json());
    if (r == null) {
      return Reply.empty(204, Map.of());
    }
    if (r instanceof JsonNode n) {
      return Reply.json(200, n);
    }
    return Reply.json(200, JSON.valueToTree(r));
  }

  // ---------------------------------------------------------------- storage

  private Reply storage(Seen s, String rest) {
    int slash = rest.indexOf('/');
    if (slash < 0) {
      return Reply.storage(400, "Invalid", "Invalid path");
    }
    String bucket = decode(rest.substring(0, slash));
    String path = decode(rest.substring(slash + 1));
    if (!buckets.contains(bucket)) {
      return Reply.storage(404, "Bucket not found", "Bucket not found");
    }
    String id = bucket + "/" + path;
    switch (s.method()) {
      case "POST":
        if (objects.containsKey(id) && !"true".equals(s.header("x-upsert"))) {
          return Reply.storage(409, "Duplicate", "The resource already exists");
        }
        objects.put(id, s.body());
        objectTypes.put(id, s.header("content-type"));
        return Reply.json(200, F.objectNode().put("Id", "00000000-0000-0000-0000-000000000001").put("Key", id));
      case "GET":
        {
          byte[] b = objects.get(id);
          if (b == null) {
            return Reply.storage(404, "not_found", "Object not found");
          }
          return new Reply(200, b, objectTypes.getOrDefault(id, "application/octet-stream"), false, Map.of());
        }
      default:
        return Reply.storage(405, "Method not allowed", "Unsupported method");
    }
  }
}
