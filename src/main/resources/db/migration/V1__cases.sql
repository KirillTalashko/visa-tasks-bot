-- Visa cases, their action chain and their documents.
--
-- Conventions used throughout this schema:
--   * All timestamps are epoch SECONDS in UTC (INTEGER). Never local time.
--     Display formatting to TZ_DISPLAY happens in Kotlin, never in SQL.
--   * Booleans are INTEGER 0/1 with a CHECK - SQLite has no boolean type.
--   * Enums are TEXT with a CHECK listing every legal value, so a typo in
--     Kotlin fails at write time instead of producing a row nobody can query.
--   * STRICT tables: SQLite otherwise stores 'abc' in an INTEGER column
--     without complaint. STRICT turns that into an error at insert time.
--   * INTEGER PRIMARY KEY (no AUTOINCREMENT): this is a rowid alias and is
--     already unique. AUTOINCREMENT only adds a bookkeeping table and forbids
--     id reuse - a guarantee nothing here needs.

CREATE TABLE cases (
    id              INTEGER PRIMARY KEY,
    client_name     TEXT    NOT NULL,
    -- Lowercased copy of client_name, written by Kotlin's String.lowercase().
    -- Reason: SQLite's lower() and COLLATE NOCASE are ASCII-only - verified on
    -- 3.53.4: lower('ТАЛАШКО') returns 'ТАЛАШКО' unchanged and
    -- 'ТАЛАШКО' LIKE 'талашко' is false. Case-insensitive search over Cyrillic
    -- names is therefore impossible in pure SQL; the folding must happen in
    -- Kotlin, and this column stores the result.
    client_name_lc  TEXT    NOT NULL,
    country         TEXT    NOT NULL,
    -- Free text on purpose ("декабрь 2026", "не известно"): no logic reads it.
    trip_dates      TEXT    NOT NULL DEFAULT '',
    paid            INTEGER NOT NULL DEFAULT 0 CHECK (paid IN (0, 1)),
    stage           TEXT    NOT NULL DEFAULT '',
    submission_date TEXT    NOT NULL DEFAULT '',
    status          TEXT    NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'CLOSED')),
    outcome         TEXT             CHECK (outcome IS NULL OR outcome IN ('APPROVED', 'REFUSED')),
    created_at      INTEGER NOT NULL,
    -- Bumped on every change to the case OR to its actions/documents, so the
    -- Sheets export can skip work with a single MAX(updated_at) probe.
    updated_at      INTEGER NOT NULL,

    -- An outcome only exists once the case is closed. A closed case without an
    -- outcome is legal: that is a cancelled case (client changed their mind).
    CHECK (outcome IS NULL OR status = 'CLOSED'),
    CHECK (length(trim(client_name)) > 0),
    CHECK (client_name_lc = trim(client_name_lc)),
    CHECK (length(trim(country)) > 0)
    -- Deliberately NO "updated_at >= created_at" check. Every other constraint
    -- here catches a bug in Kotlin; that one would catch the system clock
    -- stepping backwards - and it would do so by aborting the write. If NTP
    -- corrects the clock backwards after a reboot, the write it kills is
    -- "this reminder was already sent", and the restart then sends it again.
    -- Trading the top invariant of this project for a sanity check on a value
    -- nothing reads is a bad deal.
) STRICT;

-- No index on cases yet, deliberately.
--   * /case <surname> matches a substring anywhere in the name, so no B-tree
--     index can serve it - SQLite would scan regardless. At a few thousand
--     lifetime cases a scan is well under a millisecond.
--   * status = 'ACTIVE' filtering selects most of the table; an index there
--     would be ignored by the planner and only slow writes down.
-- Add an index when a real query gets slow, and confirm with
-- EXPLAIN QUERY PLAN that the planner actually picks it up.

CREATE TABLE actions (
    id           INTEGER PRIMARY KEY,
    case_id      INTEGER NOT NULL REFERENCES cases(id) ON DELETE CASCADE,
    text         TEXT    NOT NULL,
    remind_at    INTEGER NOT NULL,
    status       TEXT    NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'DONE', 'SKIPPED')),
    -- The bot sent a reminder. Written immediately after the send succeeds:
    -- this column is what stops a restart from re-sending every reminder.
    notified_at  INTEGER,
    -- The human confirmed. The gap between notified_at and completed_at is
    -- exactly what makes a case "stalled".
    completed_at INTEGER,
    created_at   INTEGER NOT NULL,

    -- status and completed_at are two views of one fact; keep them in sync.
    CHECK ((status = 'PENDING') = (completed_at IS NULL)),
    CHECK (length(trim(text)) > 0)
    -- No "notified_at >= created_at" / "completed_at >= created_at" either,
    -- for the reason spelled out on the cases table above: a backwards clock
    -- step must not be able to abort the write that records a sent reminder.
) STRICT;

-- Every open reminder, ordered by when it fires. Partial index: only PENDING
-- rows are in it, so it stays tiny no matter how much history piles up - a
-- finished case contributes nothing.
--
-- The predicate is deliberately WEAK (status only, no notified_at condition):
-- one index then serves both readers, because SQLite can use a partial index
-- whenever the query's WHERE implies the index's. Measured with
-- EXPLAIN QUERY PLAN on 500 seeded rows:
--   dispatch  (status, notified_at IS NULL, remind_at <= now)
--             -> SEARCH actions USING INDEX idx_actions_pending (remind_at<?)
--   /today    (status, remind_at BETWEEN)
--             -> SEARCH actions USING COVERING INDEX idx_actions_pending (remind_at>? AND remind_at<?)
-- A narrower "AND notified_at IS NULL" index served dispatch equally well but
-- left /today scanning and sorting through a TEMP B-TREE. Two indexes were
-- strictly worse than one.
CREATE INDEX idx_actions_pending
    ON actions(remind_at)
    WHERE status = 'PENDING';

-- Reminders sent but never confirmed - the "без движения" digest block.
--
-- `notified_at IS NOT NULL` in the predicate is not redundant, it is what keeps
-- the two indexes from competing. Without it this index also covers
-- "notified_at IS NULL", and the planner prefers that equality lookup over the
-- range scan the dispatch query actually wants - measured: it picked this index
-- and then sorted through a TEMP B-TREE. Restricting it to announced rows makes
-- it logically inapplicable to the dispatch query, so the choice is unambiguous
-- with or without ANALYZE statistics. It is also a smaller index.
--
-- completed_at IS NULL is genuinely implied by status = 'PENDING' (see the
-- CHECK above) and is therefore left out.
CREATE INDEX idx_actions_stalled
    ON actions(notified_at)
    WHERE status = 'PENDING' AND notified_at IS NOT NULL;

-- Case card ("all actions of case 42, oldest first") and, just as important,
-- ON DELETE CASCADE: SQLite does NOT index foreign keys automatically, and
-- without this index every parent delete degrades into a full scan of actions.
CREATE INDEX idx_actions_by_case ON actions(case_id, remind_at);

CREATE TABLE documents (
    case_id  INTEGER NOT NULL REFERENCES cases(id) ON DELETE CASCADE,
    name     TEXT    NOT NULL,
    received INTEGER NOT NULL DEFAULT 0 CHECK (received IN (0, 1)),

    PRIMARY KEY (case_id, name),
    CHECK (length(trim(name)) > 0)
) STRICT, WITHOUT ROWID;
-- WITHOUT ROWID: the whole row is smaller than its key would be in a separate
-- index, so this stores one B-tree instead of two.
-- No extra index for the foreign key - the primary key already starts with
-- case_id and serves both the cascade and "documents of case 42".

-- One row per day a digest was sent. The primary key IS the idempotency
-- guarantee: a second send on the same local date hits a UNIQUE violation
-- instead of spamming a duplicate digest after a restart at 09:05.
CREATE TABLE digest_log (
    -- Local date in TZ_DISPLAY, 'YYYY-MM-DD'. Deliberately NOT a UTC instant:
    -- "did I already send today's digest" is a question about the local
    -- calendar day, and near midnight UTC that is a different day.
    --
    -- `IS`, not `=`. date() returns NULL for anything it cannot parse, and a
    -- CHECK whose expression is NULL PASSES - so with `=` this constraint
    -- accepted 'nonsense', '', '15.09.2026' and '2026-13-45' while rejecting
    -- only the near-misses date() could parse. Measured on 3.53.4. `IS` is
    -- NULL-safe and rejects all of them.
    sent_on      TEXT    NOT NULL PRIMARY KEY CHECK (sent_on IS date(sent_on)),
    sent_at      INTEGER NOT NULL,
    action_count INTEGER NOT NULL CHECK (action_count >= 0)
) STRICT, WITHOUT ROWID;
