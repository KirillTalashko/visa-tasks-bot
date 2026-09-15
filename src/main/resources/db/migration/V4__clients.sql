-- One card per PERSON. A client can have many cases (their whole visa history),
-- so the person is now a first-class entity and a case belongs to one client.

CREATE TABLE clients (
    id                 INTEGER PRIMARY KEY,
    -- Human-readable code CL-0001, derived from id and written on insert. Unique
    -- by construction (1:1 with id), so no UNIQUE constraint is needed.
    code               TEXT    NOT NULL DEFAULT '',
    full_name          TEXT    NOT NULL,
    -- Folded lowercase for Cyrillic-safe substring search: SQLite's lower() and
    -- LIKE are ASCII-only, so the fold is done in Kotlin (same as cases).
    full_name_lc       TEXT    NOT NULL,
    telegram           TEXT    NOT NULL DEFAULT '',
    telegram_id        TEXT    NOT NULL DEFAULT '',
    phone              TEXT    NOT NULL DEFAULT '',
    email              TEXT    NOT NULL DEFAULT '',
    citizenship        TEXT    NOT NULL DEFAULT '',
    residence          TEXT    NOT NULL DEFAULT '',
    birth_date         TEXT    NOT NULL DEFAULT '',
    first_contact_date TEXT    NOT NULL DEFAULT '',
    -- Set manually at intake, and auto-refreshed to a case's close date when that
    -- case completes (visa granted or refused). Drives the "how long since we
    -- talked" recency analytics.
    last_contact_date  TEXT    NOT NULL DEFAULT '',
    source             TEXT    NOT NULL DEFAULT '',
    referred_by        TEXT    NOT NULL DEFAULT '',
    family_id          TEXT    NOT NULL DEFAULT '',
    comment            TEXT    NOT NULL DEFAULT '',
    created_at         INTEGER NOT NULL,
    updated_at         INTEGER NOT NULL,

    CHECK (length(trim(full_name)) > 0)
) STRICT;

-- Lookup by the CL-NNNN code (/client can be given a code or a surname).
CREATE INDEX idx_clients_code ON clients(code);

-- A case now belongs to a client and carries the money / visa-type fields shown
-- in the client's case history, plus a human-readable code (UK-0264).
-- client_id is nullable (a nullable FK is the only kind ALTER ADD COLUMN allows,
-- and legacy cases predate clients); every case created from now on sets it.
ALTER TABLE cases ADD COLUMN client_id   INTEGER REFERENCES clients(id);
ALTER TABLE cases ADD COLUMN code        TEXT    NOT NULL DEFAULT '';
ALTER TABLE cases ADD COLUMN visa_type   TEXT    NOT NULL DEFAULT '';
ALTER TABLE cases ADD COLUMN cost        INTEGER NOT NULL DEFAULT 0 CHECK (cost >= 0);
ALTER TABLE cases ADD COLUMN paid_amount INTEGER NOT NULL DEFAULT 0 CHECK (paid_amount >= 0);

-- "All cases of client 42" for the client card and its aggregates.
CREATE INDEX idx_cases_by_client ON cases(client_id);
