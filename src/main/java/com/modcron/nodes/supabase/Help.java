// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

/** Help texts the Supabase node types share. */
final class Help {
  private Help() {}

  static final String PROJECT =
      "The Supabase project to act on. Create a Supabase project service under Services: it holds the"
          + " project's address and an API key. Nodes hold no key.";

  static final String NOT_TRIED =
      " Not yet tried against a real Supabase project: its tests run against a stand-in.";
}
