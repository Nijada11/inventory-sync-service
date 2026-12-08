-- Products the shop sells. SKU = "stock keeping unit", the business identifier.
create table products
(
    id   bigserial primary key,
    sku  varchar(64)  not null unique,
    name varchar(255) not null
);

-- Places where stock physically lives: our own shop and the external 3PL warehouse.
create table warehouses
(
    id   bigserial primary key,
    code varchar(64)  not null unique,
    name varchar(255) not null
);

-- How many units of a product are available in a warehouse.
--  * quantity >= 0 is enforced by the database as a last line of defence:
--    even if the application had a bug, Postgres would refuse to store negative stock.
--  * version is used for optimistic locking: every UPDATE does
--      "... set version = version + 1 where ... and version = <the version I read>"
--    If someone else changed the row in between, 0 rows are updated and the write is rejected.
create table stock
(
    product_id   bigint  not null references products (id),
    warehouse_id bigint  not null references warehouses (id),
    quantity     integer not null check (quantity >= 0),
    version      bigint  not null default 0,
    primary key (product_id, warehouse_id)
);

-- A reservation holds stock for a customer order. Cancelling gives the stock back.
-- It has its own version column so that two concurrent cancels cannot both return the stock.
create table reservations
(
    id           uuid        not null primary key,
    product_id   bigint      not null references products (id),
    warehouse_id bigint      not null references warehouses (id),
    quantity     integer     not null check (quantity > 0),
    status       varchar(16) not null check (status in ('ACTIVE', 'CANCELLED')),
    created_at   timestamptz not null,
    cancelled_at timestamptz,
    version      bigint      not null default 0
);

create index idx_reservations_product_warehouse on reservations (product_id, warehouse_id);
