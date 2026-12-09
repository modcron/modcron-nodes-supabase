# Glossary

The words the Supabase plugin uses in its code, help texts, errors and docs. Modcron's own words (node, flow, service,
alarm, simulated, working memory, Modcron message) mean what the Modcron Node API says they mean. The plugin kit's words
(no resend once sent, answer cap, try, outage) mean what the [plugin kit's
glossary](https://github.com/modcron/modcron-plugin-kit/blob/main/GLOSSARY.md) says.

**API key** — The key a Supabase project service holds: the `service_role` key (full access, passes row level security)
or the `anon` key (bound by it). A JWT key is sent as `apikey` and as the bearer token; the newer `sb_…` keys, which are
not JWTs, as `apikey` alone. _Avoid_: token, secret (except "secret field").

**Bucket** — A Storage container of files, named in the project. A file in it is named by its path. _Avoid_: container, folder.

**Filter** — One condition on a column (column, operator, value). All of a node's filters must hold. An update or a
delete needs at least one. _Avoid_: where, condition, query.

**Function** — A database function the project exposes, called by name with arguments by name (Supabase's rpc). _Avoid_:
procedure, rpc (in help texts and errors).

**Path in the bucket** — The file's name in a bucket, with `/` between folders: `reports/2026/may.pdf`. No empty part,
`.` or `..`. _Avoid_: key, object name, filename.

**Project** — A Supabase project service (`supabase-project`): the project's address and an API key. Nodes name the
service and hold no key. _Avoid_: account, connection, instance.

**Rows per request** — How many rows a select asks for at a time (up to 1,000, a project's usual Max Rows).

**Row** — One record of a table or view, a JSON object of columns. _Avoid_: record, document, item.

**Schema** — The set of tables a request is made in; the project's default (`public`) unless the node names one the
project exposes.

**Table** — A table or view of the project's database, named without its schema.
