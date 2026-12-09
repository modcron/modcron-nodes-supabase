# 0003 The key is the bearer token only when it is a JWT
**Status:** Accepted (design of the first version, 9 Dec 2026)

**Context:** Supabase's legacy `anon` and `service_role` keys are JWTs, and the database API reads the caller's role from
the `Authorization: Bearer` token. The newer `sb_publishable_…` and `sb_secret_…` keys are not JWTs, and a gateway refuses
them as a bearer token.

**Decision:** Every call sends the key as `apikey`. A key that starts with `eyJ` (a JWT) is also sent as the bearer token;
any other key is not. Rejected: a setting for it (a person cannot be expected to know which their key is).

**Consequences:** Both kinds of key work with no setting. A self-hosted project that issues its own JWT-shaped keys works
the same way.
