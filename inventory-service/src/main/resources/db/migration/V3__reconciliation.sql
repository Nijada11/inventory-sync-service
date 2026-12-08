-- Step 3: reconciliation. Every run is stored, so you can see when drift started and how big it was.
create table reconciliation_runs
(
    id                bigserial primary key,
    warehouse_code    varchar(64) not null,
    started_at        timestamptz not null,
    finished_at       timestamptz,
    status            varchar(16) not null check (status in ('RUNNING', 'SUCCEEDED', 'FAILED')),
    snapshot_taken_at timestamptz,           -- generatedAt of the 3PL's stock list
    items_checked     integer     not null default 0,
    items_skipped     integer     not null default 0, -- changed after the 3PL's list was generated
    differences_found integer     not null default 0,
    error             text
);

create table reconciliation_differences
(
    id                 bigserial primary key,
    run_id             bigint      not null references reconciliation_runs (id),
    sku                varchar(64) not null,
    kind               varchar(24) not null check (kind in ('QUANTITY_MISMATCH', 'MISSING_HERE', 'MISSING_AT_3PL')),
    our_quantity       integer,             -- null when we have no stock row
    pending_adjustment integer     not null, -- units in our outbox the 3PL hasn't heard about yet
    their_quantity     integer,             -- null when the 3PL doesn't list the SKU
    difference         integer     not null  -- their_quantity - (our_quantity + pending_adjustment)
);
create index idx_reconciliation_differences_run on reconciliation_differences (run_id);
