# modcron-nodes-supabase

Supabase nodes for [Modcron](https://github.com/modcron): **Supabase** (select, insert, update, upsert and delete rows, and call a database function, through the project's REST API) and **Supabase Storage** (upload and download a file). Plugin id `modcron-nodes-supabase`. The words the plugin uses are in [GLOSSARY.md](GLOSSARY.md), and the decisions behind its less obvious rules are in [docs/adr/](docs/adr/).

| Node type | Name | What it is |
|---|---|---|
| `supabase` | Supabase | one operation on a table, or one function call, per Modcron message |
| `supabase-storage` | Supabase Storage | upload or download one file per Modcron message |
| `supabase-project` | Supabase project | the service: the project's address and an API key |

**Status: beta.** The plugin has **not yet been tried against a real Supabase project**. Its tests run against a stand-in for the REST and Storage APIs (a local server answering with the shapes Supabase documents), and no Supabase address is called by them. Try it with a project of your own and tell us what you find. Realtime is not included yet.

## How it is built

- **On the plugin kit.** Every call goes through [modcron-plugin-kit](https://github.com/modcron/modcron-plugin-kit)'s `KitHttp` (proxy, trust, timeouts, answer caps, secrets blanked, **no resend once sent**). The kit is shaded into the jar and relocated under `com.modcron.nodes.supabase.kit`. No other library is bundled: the Node API and Jackson come from the server, and there is no Supabase client library.
- **Needs Node API 0.7.**
- **Build:** Java 26 or newer, Maven, the Node API and the plugin kit in your local Maven repository (`mvn install` in a checkout of the kit). `mvn verify` runs the tests, which need Modcron's engine and test harness (not public yet).

## The project (`supabase-project`)

Under Services create a **Supabase project** service and pick it in each node's *Project* field. Nodes hold no key.

| Field | Meaning |
|---|---|
| Project URL | `https://<ref>.supabase.co` (Project Settings, API), or your self-hosted gateway |
| API key | a secret field: kept in the server's encrypted secrets file, never shown again, never in a log line, an error, an alarm or a Modcron message. A new key is used from the next message on, with no reset. |

The **`service_role`** key acts with full access and passes row level security: keep it to flows only you can edit. The **`anon`** key is bound by row level security, so with it the project's policies decide what a flow may do. Both the legacy JWT keys and the newer `sb_publishable_…` / `sb_secret_…` keys work ([ADR 0003](docs/adr/0003-the-key-is-also-a-bearer-token-only-when-it-is-a-jwt.md)). A key Supabase answers with 401 raises the node's alarm, cleared when a call works.

## Supabase (the database)

The tables you name must be in a schema the project exposes (Project Settings, API, Exposed schemas); *Schema* names one other than `public`. *Table*, *Function*, *Columns* and filter values may use `{{path}}`. The result goes to *Result path* (default `payload.supabase`).

| Operation | What it does |
|---|---|
| select rows | the rows of a table or view, with *Columns* (`*`, or `id,name`, or related tables as PostgREST writes them: `*,author(name)`), *Filters*, *Order*, up to *Most rows* (default 1,000, at most 10,000). Result `{rows, count, truncated}`; `truncated` is `true` only when *Most rows* was reached and there were more. A result over about 4 MB is refused in words, never cut. The rows are held as parsed data while they are gathered, about 12 times their text, and the node asks the server for that much working memory as it goes: on a 128 MB server (16 MB of working memory) about 1.2 MB of rows fits alone, and a bigger result is refused in words by the working memory before the 4 MB cap is reached. A select that already holds rows never waits for room to read the next page: it asks for fewer rows per request, and if even one row has no room it is refused in words saying how much it holds. |
| insert rows | an object or a list of objects at *Rows from* (default `payload.rows`), in one request. Result `{rows, count}` (the rows as the database made them, with its defaults and ids) or just `{count}` when *Return the rows* is off. |
| update rows | the object at *Rows from* (default `payload.row`) changes the columns it names in every row that matches the filters. |
| upsert rows | as insert, but a row whose key is already there is updated (*If the row is there*: update it, or leave it as it is). *Conflict columns* names the unique key; empty is the primary key. |
| delete rows | removes every row that matches the filters; the result has the removed rows. A delete whose answer was lost is not sent again (it could remove rows made meanwhile): the error says it may have been carried out; check the table first. |
| call function | calls a database function with the arguments (by name) in the object at *Rows from* (default `payload.args`). The result is the function's own answer, whatever JSON it is. |

**Filters** are rows of column, operator and value, all of which must hold: *equals*, *does not equal*, *is greater than*, *is at least*, *is less than*, *is at most*, *is like* (with `%`), *is like, ignoring case*, *is null*, *is not null*, *is one of* / *is not one of* (values separated by commas), *contains*, *is contained in*, and *as PostgREST writes it* for anything else (column `or`, value `(a.eq.1,b.gt.5)`). A value is always percent-encoded, so it cannot add a parameter.

- **An update or a delete needs a filter,** so it can never change every row by mistake: the draft check refuses it. ([ADR 0001](docs/adr/0001-an-update-or-delete-needs-a-filter.md))
- **Sizes.** MB means 1,048,576 bytes here, as in the rest of Modcron; a size below 1 KB is told in exact bytes, below 1 MB in KB.
- **No resend.** An insert, update, upsert, delete or function call is never sent again once it may have reached Supabase: if the answer is lost the error says it **may or may not have been carried out**, and the flow decides. The rows of one insert or upsert go in a single request, made or refused as a whole (at most 10,000 rows, about 4 MB: more is refused in words, send groups). Reads and deletes are tried again after a lost connection. ([ADR 0002](docs/adr/0002-writes-are-never-repeated.md))
- **Paging.** A select reads *Rows per request* (default 1,000, a project's usual Max Rows) at a time with `limit` and `offset`. **Give an Order** that puts every row in one place (a unique column last), or rows that change while the pages are read may repeat or be missed. If your project's Max Rows is below 1,000, set *Rows per request* to it, or a long list ends early. When the server is short of working memory for a page, the node asks for half as many rows.
- **Large answers.** An answer above 60 MB is refused in words. A select first asks for fewer rows per request, and is refused only when a single row is that large. After a change or a function call the error says it may or may not have been carried out. Downloads have their own limit (*Largest download*).
- **Throttling.** A 429 is waited out as Supabase asks (`Retry-After`) and tried again.
- **Errors in words,** such as `Supabase answered 409 (23505): duplicate key value violates unique constraint "items_pkey". Details: Key (id)=(1) already exists. A unique value is already there.`
- **Simulated:** nothing is changed and no function is called: the result shows the operation, the request's parameters, the number of rows and the first rows. A select reads at most 10 rows, in one request.

## Supabase Storage

| Operation | What it does |
|---|---|
| upload | an attachment of the Modcron message (*Attachment*: its name, or empty for the only one) goes to *Bucket* at *Path in the bucket*, streamed without being held whole in working memory. *Content type* is the attachment's own unless given. *If the file is there*: **refuse** (default) or **replace it**. Result `{bucket, path, size, contentType, key}`. |
| download | the file at the path is attached to the Modcron message (*Attach as*, default the last part of the path), up to *Largest download (MB)* (default and most 50); a larger file is refused in words. A file is held whole in working memory (about 16 MB on a 128 MB server): one the server cannot hold is refused in words too, and the draft check warns when the setting is more than this server holds at once. Result `{bucket, path, size, contentType, attachment}`. |

The path is written `folder/file.ext`; each part is percent-encoded, and an empty part, `.` or `..` is refused. An upload is never sent again once it may have reached Supabase. With the `anon` key the bucket's policies decide what is allowed. When simulated nothing is uploaded or fetched.

## Checked against a stand-in; to be confirmed on a real project

- that the new `sb_…` keys need no `Authorization` header on both the REST and the Storage API;
- the error codes and wording of PostgREST and Storage (said from the documentation; an unknown one still gets Supabase's own message);
- `Prefer: return=minimal,count=exact` giving the count of an update or delete in `Content-Range`;
- `x-upsert` on a POST to Storage replacing a file, and Storage's `409` for a refused duplicate;
- that `Accept-Profile` / `Content-Profile` pick the schema as documented.

## Tests

`mvn verify` runs, against a stand-in Supabase (never a real project): filters of every operator and their encoding, order, paging and `truncated`, a project's Max Rows, insert, upsert and update with and without the rows back, a refused insert made as a whole, delete, functions, schemas, the two kinds of key, a refused key (alarm, nothing secret in a word), 429 and 5xx, a dropped connection (no resend of a write, a retried read), simulate, every refusal in words, Storage upload and download, and the **limit test** on a 128 MB heap (`-Xmx128m -XX:+ExitOnOutOfMemoryError`, working memory sized as a server sizes it): a select of 10,000 wide rows (refused), a select of about 390 rows (0.7 MB of text) and a 5 MB download at once, and two selects at once of just under the cap or of what the share holds alone (given, or refused in words, never stalled). None ends in an exit.

## Licence

Apache-2.0. © Luumo Factory Limited.
