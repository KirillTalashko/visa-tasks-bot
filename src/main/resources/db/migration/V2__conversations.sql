-- Multi-step dialog state (intake questionnaire, checkpoint loop).
--
-- Platform-level, not case-specific: any future feature can drive a flow.
-- Lives in its own migration because it belongs to a different owner than V1
-- even though both land in the same database file.

CREATE TABLE conversation_state (
    chat_id    INTEGER NOT NULL,
    -- The entity this dialog is about. Empty string for flows that have no
    -- subject yet (the intake questionnaire, before the case exists).
    -- Keying state by (chat_id, subject_id) rather than chat_id alone is what
    -- lets several dialogs stay open at once without answers landing on the
    -- wrong one.
    --
    -- The subject of a checkpoint is the ACTION ('act:123'), not the case
    -- ('case:42' as feature-case.md section 4 suggests). The checkpoint is
    -- triggered per action - callback_data is act:done:<id> - and section 6
    -- requires a parallel "уточнить оплату" action whenever paid = false, so
    -- one case routinely has two open actions, each with its own [Готово] in
    -- the same digest. Keyed by case, the second press would collide with the
    -- first dialog. Keyed by action, they stay independent.
    subject_id TEXT    NOT NULL DEFAULT '',
    flow_id    TEXT    NOT NULL,
    step_index INTEGER NOT NULL CHECK (step_index >= 0),
    -- Answers collected so far, as a JSON object. json_valid() rejects a
    -- malformed blob at write time - otherwise the corruption only surfaces
    -- later, when the flow is resumed and cannot be parsed.
    answers    TEXT    NOT NULL DEFAULT '{}' CHECK (json_valid(answers)),
    started_at INTEGER NOT NULL,
    -- Drives the 24h expiry sweep.
    updated_at INTEGER NOT NULL,

    PRIMARY KEY (chat_id, subject_id),
    CHECK (length(trim(flow_id)) > 0),
    CHECK (updated_at >= started_at)
) STRICT, WITHOUT ROWID;

-- No index on updated_at: this table holds the handful of dialogs open right
-- now (in practice one to three rows). The hourly cleanup sweep scanning it is
-- cheaper than maintaining an index on every single step of every dialog.

-- Which entity the next plain-text message in a chat refers to. Set by the
-- last button press; one row per chat, so an UPSERT replaces it.
CREATE TABLE active_subject (
    chat_id    INTEGER NOT NULL PRIMARY KEY,
    subject_id TEXT    NOT NULL,
    set_at     INTEGER NOT NULL,

    CHECK (length(trim(subject_id)) > 0)
) STRICT;
