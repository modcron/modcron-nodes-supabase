// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Supabase's error answers in words. The database API (PostgREST) answers {"code", "message",
 * "details", "hint"}; Storage answers {"statusCode", "error", "message"}; the gateway answers
 * {"message"}. Each is said in a sentence that says what to do.
 */
final class Words {
  private Words() {}

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** What an error answer says; any part may be empty. */
  record Said(String code, String message, String details, String hint) {}

  static Said said(String answer) {
    if (answer == null || !answer.strip().startsWith("{")) {
      return new Said("", "", "", "");
    }
    try {
      JsonNode e = JSON.readTree(answer);
      String code = e.path("code").asString("");
      if (code.isEmpty()) {
        code = e.path("error").asString("");
      }
      return new Said(
          code,
          e.path("message").asString("").strip(),
          e.path("details").asString("").strip(),
          e.path("hint").asString("").strip());
    } catch (RuntimeException notJson) {
      return new Said("", "", "", "");
    }
  }

  /**
   * The words for the kit's {@code errorWords}: "Supabase answered 409 (23505): duplicate key value
   * ... Details: ... Hint: ...", with what to do added for the errors that need it.
   */
  static String of(int status, String answer) {
    Said s = said(answer);
    StringBuilder w =
        new StringBuilder("Supabase answered ").append(status).append(s.code().isEmpty() ? "" : " (" + s.code() + ")");
    String what = what(status, s);
    boolean any = !s.message().isEmpty() || what != null;
    if (!any) {
      return null;
    }
    w.append(':');
    if (!s.message().isEmpty()) {
      w.append(' ').append(sentence(s.message()));
    }
    if (!s.details().isEmpty()) {
      w.append(" Details: ").append(sentence(s.details()));
    }
    if (!s.hint().isEmpty()) {
      w.append(" Hint: ").append(sentence(s.hint()));
    }
    if (what != null) {
      w.append(' ').append(what);
    }
    return w.toString();
  }

  private static String sentence(String t) {
    return t.endsWith(".") || t.endsWith("?") || t.endsWith("!") ? t : t + ".";
  }

  private static String what(int status, Said s) {
    return switch (s.code()) {
      case "PGRST301", "PGRST302", "PGRST303" ->
          "The API key was not accepted: it may be wrong, expired or revoked. Copy the key again from the"
              + " project's API settings into the Supabase project service.";
      case "PGRST202", "42883" ->
          "There is no such function, or not with these argument names (Supabase matches them by name):"
              + " check the name and the arguments, and that the function's schema is exposed.";
      case "PGRST205", "42P01" ->
          "There is no such table or view in the schema (a table not in an exposed schema is not seen"
              + " either): check the name and the schema.";
      case "PGRST204", "42703" -> "A column named is not in the table: check the names, with their capitals.";
      case "PGRST100", "PGRST102" -> "The request was not understood: check the filters and the values in them.";
      case "PGRST106" -> "The schema is not exposed: add it under Project Settings, API, Exposed schemas.";
      case "42501" ->
          "The key may not do this: with the anon key, a row level security policy or a missing grant"
              + " refuses it; use a policy that allows it, or the service_role key.";
      case "23505" -> "A unique value is already there.";
      case "23503" -> "A row it refers to (or that refers to it) is not there, or is still there.";
      case "23502" -> "A column that must have a value was left empty.";
      case "22P02" -> "A value is not of the column's type.";
      case "57014" -> "The statement ran past the project's time limit: ask for less, or add an index.";
      default -> byStatus(status, s);
    };
  }

  private static String byStatus(int status, Said s) {
    return switch (status) {
      case 401 ->
          "The API key was not accepted: it may be wrong, expired or revoked. Copy the key again from the"
              + " project's API settings into the Supabase project service.";
      case 403 -> "The key may not do this here (a row level security policy or a bucket policy refuses it).";
      case 404 -> "There is nothing at that address: check the project URL, the table or bucket, and the path.";
      case 406 -> "The schema asked for is not one the project exposes.";
      case 413 -> "The request is larger than Supabase takes (a file over the bucket's or the project's size limit).";
      case 429 -> "Supabase asks us to slow down.";
      case 502, 503, 504 -> "Supabase is having trouble; this is not a problem with the request.";
      default -> status >= 500 ? "Supabase is having trouble; this is not a problem with the request." : null;
    };
  }
}
