// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import com.modcron.testing.NodeHarness;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Harnesses for the two node types on the stand-in Supabase. */
final class Rig {
  private Rig() {}

  /** A harness for the Supabase node with the service "proj". */
  static NodeHarness.Builder node(FakeSupabase s, Map<String, ?> config) {
    Map<String, Object> c = new HashMap<>();
    c.put("project", "proj");
    c.putAll(config);
    return NodeHarness.of(Supabase.class).config(c).service("proj", s.project());
  }

  /** A harness for the Storage node with the service "proj". */
  static NodeHarness.Builder storage(FakeSupabase s, Map<String, ?> config) {
    Map<String, Object> c = new HashMap<>();
    c.put("project", "proj");
    c.put("bucket", "files");
    c.putAll(config);
    return NodeHarness.of(SupabaseStorage.class).config(c).service("proj", s.project());
  }

  static Map<String, String> filter(String column, String operator, String value) {
    return Map.of("column", column, "operator", operator, "value", value);
  }

  static List<Map<String, String>> filters(Map<String, String>... f) {
    return List.of(f);
  }
}
