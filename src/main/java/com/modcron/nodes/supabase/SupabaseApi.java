// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import com.modcron.kit.CallFailed;
import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitHttp;
import com.modcron.kit.KitRequest;
import com.modcron.kit.Why;
import com.modcron.node.Attachment;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.Overloaded;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * The Supabase web APIs of one project, through the kit's {@link KitHttp}, so the house rules hold:
 * an insert, an update, an upsert, a function call or an upload (a POST or a PATCH) is never sent
 * again once it may have reached Supabase, a 429 is waited out and tried again, answers are read
 * under the node's working memory, errors are in words ({@link Words}), and the key is blanked in
 * every text. Every failure is the kit's {@code CallFailed}.
 */
final class SupabaseApi implements AutoCloseable {
  /** The service's name in errors and log lines. */
  static final String SERVICE = "Supabase";

  /**
   * Measured on a 512 MB server: a single answer up to 75 MB was delivered 3 of 3; 60 MB leaves room
   * for other work. The parser's working copy of a long text is not counted, so a larger answer could
   * end the server.
   */
  static final long ANSWER_STOP_BYTES = 60L * 1024 * 1024;

  private final KitHttp http;
  private final SupabaseProject settings; // what it was made from: the address and the key
  private final long cap; // the largest download in bytes, 0 for the kit's

  private SupabaseApi(KitHttp http, SupabaseProject settings, long cap) {
    this.http = http;
    this.settings = settings;
    this.cap = cap;
  }

  /**
   * The project's settings as they are now: the server fills in its secret fields at each call, so
   * a key changed in the server's encrypted secrets file (which restarts no node) is seen here at once.
   */
  static SupabaseProject settings(NodeHost<?> host, String service) throws NodeError {
    if (service == null || service.isBlank()) {
      throw new NodeError("Choose a Supabase project service");
    }
    SupabaseProject p = host.service(service, SupabaseProject.class);
    if (p == null) {
      throw new NodeError("There is no Supabase project service named '" + service + "'");
    }
    return p;
  }

  /** This client if the service's settings are still the ones it was made from, else a new one. */
  static SupabaseApi current(SupabaseApi now, NodeHost<?> host, String service) throws NodeError {
    return current(now, host, service, 0);
  }

  static SupabaseApi current(SupabaseApi now, NodeHost<?> host, String service, long cap)
      throws NodeError {
    SupabaseProject p = settings(host, service);
    if (now != null && now.settings.equals(p) && now.cap == cap) {
      return now;
    }
    SupabaseApi fresh = of(host, service, p, cap);
    if (now != null) {
      now.close();
      host.log()
          .info(
              "The Supabase project service '" + service + "' changed: its new settings are used from now on");
    }
    return fresh;
  }

  static SupabaseApi of(NodeHost<?> host, String service) throws NodeError {
    return of(host, service, settings(host, service), 0);
  }

  static SupabaseApi of(NodeHost<?> host, String service, long cap) throws NodeError {
    return of(host, service, settings(host, service), cap);
  }

  private static SupabaseApi of(NodeHost<?> host, String service, SupabaseProject p, long cap)
      throws NodeError {
    String url = p.url();
    if (url.isEmpty()) {
      throw new NodeError("The Supabase project service '" + service + "' has no project URL");
    }
    String key = p.apiKey() == null ? "" : p.apiKey().strip();
    if (key.isEmpty()) {
      throw new NodeError("The Supabase project service '" + service + "' has no API key");
    }
    if (key.chars().anyMatch(c -> c <= ' ' || c == 127)) {
      // never the key itself, nor a part of it
      throw new NodeError(
          "The API key of the Supabase project service '"
              + service
              + "' has a space or a control character in it: paste the key alone");
    }
    KitHttp.Builder kit;
    try {
      kit = KitHttp.of(host, url);
    } catch (IllegalArgumentException e) {
      throw new NodeError("The project URL of the Supabase project service '" + service + "': " + e.getMessage());
    }
    kit.service(SERVICE).secret(key).secretHeader("apikey", key).errorWords(Words::of);
    // downloads keep their own stop (attachmentCap)
    kit.answerCap(ANSWER_STOP_BYTES);
    if (cap > 0) {
      kit.attachmentCap(cap);
    }
    if (key.startsWith("eyJ")) {
      // A JWT key (the legacy anon and service_role keys) is also the bearer token. The newer
      // sb_publishable_ and sb_secret_ keys are not JWTs: the gateway takes them as apikey alone.
      kit.secretHeader("Authorization", "Bearer " + key);
    }
    return new SupabaseApi(kit.build(), p, cap);
  }

  boolean simulating() {
    return http.simulating();
  }

  // ---------------------------------------------------------------- addresses

  /** Percent-encodes a text for a path segment or a query part. */
  static String enc(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
  }

  /** The path of a table or view: /rest/v1/{table}. */
  static String tablePath(String table) throws NodeError {
    return "/rest/v1/" + name(table, "table");
  }

  /** The path of a function: /rest/v1/rpc/{function}. */
  static String functionPath(String function) throws NodeError {
    return "/rest/v1/rpc/" + name(function, "function");
  }

  private static String name(String name, String what) throws NodeError {
    if (name == null || name.isBlank()) {
      throw new NodeError("There is no " + what + ": give its name");
    }
    String t = name.strip();
    if (t.indexOf('/') >= 0 || t.indexOf('\\') >= 0 || t.indexOf('?') >= 0 || t.indexOf('#') >= 0
        || t.chars().anyMatch(c -> c < ' ' || c == 127)) {
      throw new NodeError(
          "The " + what + " name '" + Support.cut(t, 60) + "' has a character in it that cannot be put in an address (/ \\ ? # or a control character)");
    }
    return enc(t);
  }

  /** The path of an object in Storage, each part encoded: /storage/v1/object/{bucket}/{path}. */
  static String objectPath(String bucket, String path) throws NodeError {
    if (bucket == null || bucket.isBlank()) {
      throw new NodeError("There is no bucket: give its name");
    }
    String b = bucket.strip();
    if (b.indexOf('/') >= 0 || b.indexOf('\\') >= 0 || b.chars().anyMatch(c -> c < ' ' || c == 127)) {
      throw new NodeError("The bucket name '" + Support.cut(b, 60) + "' has a / or a control character in it");
    }
    String p = path == null ? "" : path.strip();
    while (p.startsWith("/")) {
      p = p.substring(1);
    }
    if (p.isEmpty()) {
      throw new NodeError("There is no path in the bucket: give the file's path, such as reports/2026/may.pdf");
    }
    List<String> parts = new ArrayList<>();
    for (String seg : p.split("/", -1)) {
      if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) {
        throw new NodeError(
            "The path '" + Support.cut(p, 80) + "' has an empty part, . or .. in it: write it as folder/file.ext");
      }
      if (seg.indexOf('\\') >= 0 || seg.chars().anyMatch(c -> c < ' ' || c == 127)) {
        throw new NodeError("The path '" + Support.cut(p, 80) + "' has a \\ or a control character in it");
      }
      parts.add(enc(seg));
    }
    return "/storage/v1/object/" + enc(b) + "/" + String.join("/", parts);
  }

  /** "?a=b&c=d" from names and values, encoded; empty for none. */
  static String query(List<String[]> params) {
    StringBuilder q = new StringBuilder();
    for (String[] p : params) {
      q.append(q.length() == 0 ? '?' : '&').append(enc(p[0])).append('=').append(enc(p[1]));
    }
    return q.toString();
  }

  /** The longest address Supabase's gateway takes, kept well under. */
  static final int LONGEST_QUERY = 7_000;

  static void checkQuery(String q) throws NodeError {
    if (q.length() > LONGEST_QUERY) {
      throw new NodeError(
          "The request's address would be over "
              + String.format("%,d", LONGEST_QUERY)
              + " characters, more than a gateway takes: use fewer or shorter filters (an in list with fewer values)");
    }
  }

  // ---------------------------------------------------------------- the database

  /** Headers for the schema asked for: Accept-Profile for reads, Content-Profile for the rest. */
  static KitRequest schema(KitRequest r, String schema) {
    if (schema == null || schema.isBlank()) {
      return r;
    }
    return r.header(r.method().equals("GET") ? "Accept-Profile" : "Content-Profile", schema.strip());
  }

  /**
   * The rows of a read: the JSON list. A select that already holds rows (the ones gathered so far)
   * while it reads the next page ({@code holding}) never waits for more working memory: the read is
   * refused at once and the caller asks for fewer rows. With nothing held, it waits for room as any
   * read.
   */
  JsonNode rows(String path, List<String[]> params, String schema, long[] size, boolean holding)
      throws NodeError {
    String q = query(params);
    checkQuery(q);
    KitRequest request = KitRequest.get(path + q);
    if (holding) {
      request.holding();
    }
    try (KitAnswer a = http.send(schema(request, schema))) {
      size[0] = a.size();
      return a.json();
    }
  }

  /** What a change gave back: the JSON (rows, or nothing) and the count the server said. */
  record Changed(JsonNode body, Long count) {}

  /** A change: a POST, PATCH or DELETE, none of them repeated once it may have been received. */
  Changed change(KitRequest r, String schema, String prefer) throws NodeError {
    KitRequest req = schema(r, schema);
    if (prefer != null) {
      req.header("Prefer", prefer);
    }
    try (KitAnswer a = http.send(req)) {
      return new Changed(a.json(), count(a.header("Content-Range")));
    } catch (Overloaded | CallFailed e) {
      throw unread(e);
    }
  }

  /**
   * A failure to read the answer of a request that was sent (the server is short of working memory
   * for it, or it is larger than a node reads) is never "try again": the request has reached
   * Supabase and may have been carried out. Other failures are left as they are.
   */
  private static NodeError unread(Exception e) {
    if (e instanceof CallFailed f && f.kind() != CallFailed.Kind.TOO_LARGE && f.kind() != CallFailed.Kind.NOT_JSON) {
      return f;
    }
    return new NodeError(
        "Supabase received the request, but its answer could not be read ("
            + Why.of(e)
            + "). The request may or may not have been carried out, and it was not sent again."
            + " Check the table before sending it again. With 'Return the rows' off the answer is small.",
        e);
  }

  /** The total of a Content-Range such as 0-24/25 (the part after the last slash); null when it says none. */
  static Long count(String contentRange) {
    if (contentRange == null) {
      return null;
    }
    int slash = contentRange.lastIndexOf('/');
    if (slash < 0) {
      return null;
    }
    try {
      return Long.parseLong(contentRange.substring(slash + 1).strip());
    } catch (NumberFormatException none) {
      return null;
    }
  }

  /** A call of a database function: its JSON answer (a missing node when it gave none). */
  JsonNode call(KitRequest r, String schema) throws NodeError {
    try (KitAnswer a = http.send(schema(r, schema))) {
      return a.json();
    } catch (Overloaded | CallFailed e) {
      throw unread(e);
    }
  }

  // ---------------------------------------------------------------- storage

  /** Uploads an attachment; a POST, never repeated once it may have been received. */
  JsonNode upload(String path, Attachment file, String contentType, boolean replace) throws NodeError {
    KitRequest r =
        KitRequest.post(path)
            .header("x-upsert", replace ? "true" : "false")
            .body(file::openStream, file.size(), contentType);
    try (KitAnswer a = http.send(r)) {
      return a.json();
    } catch (Overloaded | CallFailed e) {
      throw unread(e);
    }
  }

  /** Downloads a file: the answer, to be closed by the caller, as an attachment's worth of bytes. */
  KitAnswer download(String path) throws NodeError {
    return http.send(KitRequest.get(path).asAttachment());
  }

  static boolean keyRefused(NodeError e) {
    return e instanceof CallFailed f && f.kind() == CallFailed.Kind.SIGN_IN_REFUSED && f.status() == 401;
  }

  @Override
  public void close() {
    http.close();
  }
}
