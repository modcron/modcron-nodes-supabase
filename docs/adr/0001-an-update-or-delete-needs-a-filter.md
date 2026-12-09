# 0001 An update or a delete needs at least one filter
**Status:** Accepted (design of the first version, 9 Dec 2026)

**Context:** The REST API changes every row of a table when an update or a delete carries no filter. A filter built from
a Modcron message (`{{payload.id}}`) that renders empty is still a filter, but a forgotten one is a table wiped by a
flow that looked right.

**Decision:** The draft check refuses an update or a delete with no filter, so the node does not start, and the node
refuses it again at run time. A column filter whose value is empty still sends `eq.`, which matches nothing. To change or
remove every row, filter a column that is never null with `is not null`. Rejected: a "change every row" switch (one
click from the mistake it prevents); relying on the database's own safeguard (a project may not have one).

**Consequences:** Changing every row takes one deliberate filter. A select is not affected.
