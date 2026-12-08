-- Demo data, loaded only when 'classpath:db/seed' is in spring.flyway.locations (default profile).
-- "R__" = repeatable migration: re-applied whenever this file changes, so every insert is idempotent.
insert into warehouses (code, name)
values ('SHOP-01', 'Own shop warehouse'),
       ('3PL-01', 'External logistics partner')
on conflict (code) do nothing;

insert into products (sku, name)
values ('TSHIRT-BLK-M', 'Black T-shirt, size M'),
       ('MUG-WHITE', 'White coffee mug'),
       ('SNEAKER-42', 'Limited sneaker, size 42')
on conflict (sku) do nothing;

insert into stock (product_id, warehouse_id, quantity)
select p.id, w.id, s.quantity
from (values ('TSHIRT-BLK-M', 'SHOP-01', 25),
             ('TSHIRT-BLK-M', '3PL-01', 100),
             ('MUG-WHITE', '3PL-01', 40),
             ('SNEAKER-42', '3PL-01', 1)) as s(sku, warehouse_code, quantity)
         join products p on p.sku = s.sku
         join warehouses w on w.code = s.warehouse_code
on conflict (product_id, warehouse_id) do nothing;

update warehouses set external = true where code = '3PL-01';
