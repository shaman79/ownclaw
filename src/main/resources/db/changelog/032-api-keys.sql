--liquibase formatted sql

--changeset ownclaw:032-api-keys
-- Other systems call OwnClaw with a key of an account's (ApiCallService). A key says what OwnClaw does
-- when it is called; the key itself is kept as its SHA-256 only.
CREATE TABLE api_keys (
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id    TEXT    NOT NULL REFERENCES users(id),
    name       TEXT    NOT NULL,
    task       TEXT    NOT NULL,
    key_hash   TEXT    NOT NULL UNIQUE,
    answers    INTEGER NOT NULL DEFAULT 0, -- 1: whoever has the key may read what a run answered
    created_at TEXT    NOT NULL DEFAULT (datetime('now'))
);

-- What came in with a key, in the order it came (rowid), until its key is deleted. A call is stored
-- before it is answered: 'waiting' until a run takes it, 'running', then 'done' or 'failed'.
CREATE TABLE api_calls (
    id          TEXT    PRIMARY KEY,
    api_key_id  INTEGER NOT NULL REFERENCES api_keys(id) ON DELETE CASCADE,
    file_id     TEXT,   -- what the caller sent, a file of the key's account, until its run has ended
    received_at TEXT    NOT NULL DEFAULT (datetime('now')),
    status      TEXT    NOT NULL DEFAULT 'waiting',
    cut_off     INTEGER NOT NULL DEFAULT 0, -- how many runs of it a restart of OwnClaw cut off
    answer      TEXT    -- what the run answered, where the key lets the caller read it
);
CREATE INDEX idx_api_calls_key ON api_calls(api_key_id, status);
