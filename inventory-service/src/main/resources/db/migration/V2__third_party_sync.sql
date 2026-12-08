-- Step 2: synchronisation with the external warehouse partner (3PL).

-- Warehouses run by the 3PL. Reservations there must be forwarded to the partner.
alter table warehouses add column external boolean not null default false;

-- When we last applied a stock snapshot from the 3PL. Used to ignore out-of-order (older) updates.
alter table stock add column last_synced_at timestamptz;

-- IDEMPOTENCY for incoming webhooks: one row per event we have processed.
-- The primary key makes "have I seen this event?" an atomic check: a duplicate insert simply fails.
create table processed_events
(
    event_id    uuid primary key,
    source      varchar(32) not null,
    received_at timestamptz not null
);

-- TRANSACTIONAL OUTBOX for messages we must send to the 3PL.
-- The row is written in the SAME transaction as the business change (e.g. the reservation),
-- so we can never "reserve but forget to tell the 3PL" or "tell the 3PL about a reservation
-- that was rolled back". A background dispatcher sends the rows and deletes them on success.
create table outbox_messages
(
    id              bigserial primary key,           -- also defines the sending order
    message_type    varchar(32) not null,
    aggregate_id    uuid        not null,            -- the reservation the message is about
    payload         jsonb       not null,
    attempts        integer     not null default 0,
    next_attempt_at timestamptz not null,            -- exponential backoff: pushed further out after each failure
    last_error      text,
    created_at      timestamptz not null
);
create index idx_outbox_due on outbox_messages (next_attempt_at);
create index idx_outbox_aggregate on outbox_messages (aggregate_id, id);

-- DEAD LETTERS: messages we gave up on (too many failures, or impossible to process).
-- Nothing is silently lost: an operator can inspect, fix and replay them.
create table dead_letters
(
    id           bigserial primary key,
    source       varchar(32) not null,              -- OUTBOX (to 3PL) or WEBHOOK_3PL (from 3PL)
    message_type varchar(32) not null,
    aggregate_id uuid,
    payload      jsonb       not null,
    reason       text        not null,
    attempts     integer     not null,
    created_at   timestamptz not null
);
