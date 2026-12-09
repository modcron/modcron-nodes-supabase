# 0002 An insert, update, upsert, delete, function call or upload is never repeated once it may have reached Supabase
**Status:** Accepted (design of the first version, 9 Dec 2026)

**Context:** The REST API has no idempotency key. An insert whose answer is lost (a timeout, a dropped connection, a 5xx
from a gateway) may have been made, and a repeat would make the row twice. The same holds for a function call, which may
do anything, and for an upload without replace.

**Decision:** These are POSTs and PATCHes through the kit's `KitHttp`, which never sends them again once they may have
reached the service; only a 429 (Supabase did nothing) is waited out and tried again. The rows of one insert or upsert go
in one request, which Supabase makes or refuses as a whole, so a lost answer is one error that says it may or may not have
been carried out, never half of the rows. Only reads are tried again after a lost connection. A delete is not: with a filter it could remove rows made since
(the kit does not repeat a DELETE either). Rejected: tries for inserts (duplicates cannot be taken back quietly); splitting
rows into groups (a failure part-way would leave some made); a GET mode for functions (only some functions may be called
that way, and the node cannot tell which).

**Consequences:** A lost answer is an error, not a duplicate. A flow that must make sure checks the table from the error
output. More than 10,000 rows, or about 4 MiB, in one go is refused in words: send them in groups.
