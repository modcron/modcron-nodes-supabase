// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.ServiceType;

/**
 * A Supabase project: its address and an API key. Every Supabase node names one; nodes hold no key.
 */
@ServiceType(
    id = "supabase-project",
    name = "Supabase project",
    description =
        "A Supabase project, reached with one of its API keys: the service_role (secret) key to act"
            + " with full access, or the anon (publishable) key to act as an anonymous user, bound by the"
            + " project's row level security policies. The Supabase nodes use it for the database (the"
            + " project's REST API) and for Storage.",
    icon = "brand-supabase")
public record SupabaseProject(
    @Field(
            label = "Project URL",
            required = true,
            help =
                "The project's address, such as https://abcdefgh.supabase.co (Project Settings, API). For a"
                    + " self-hosted Supabase, the address of its API gateway. Put no key in it: it has its"
                    + " own field.")
        String projectUrl,
    @Field(
            label = "API key",
            kind = FieldKind.SECRET,
            required = true,
            help =
                "WARNING: a service_role key (or an sb_secret_ key) BYPASSES row level security: every flow"
                    + " that uses this service can read, change and delete any row and file of the project."
                    + " Where you can, use the anon (publishable, sb_publishable_) key with row level security"
                    + " policies that allow only what the flows need. Kept in the"
                    + " server's encrypted secrets file; never shown again, never written to a log line, an error or a Modcron"
                    + " message. A new key is used from the next message on, with no reset.")
        String apiKey) {

  /** The project's address, without a trailing slash. */
  public String url() {
    return projectUrl == null ? "" : projectUrl.strip().replaceAll("/+$", "");
  }

  /** Without the key: for anything printed. */
  @Override
  public String toString() {
    return "SupabaseProject[projectUrl=" + url() + "]";
  }
}
