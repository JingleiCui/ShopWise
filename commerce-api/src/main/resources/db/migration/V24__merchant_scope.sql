alter table merchant_binding_flow add column shop text;
create index merchant_orders_customer_number
  on merchant_orders (shop, customer_gid, lower(ltrim(snapshot->>'name', '#')));
create index merchant_staff_username on merchant_staff(username, shop);
alter table merchant_support add column context text;
create table merchant_controls (
  shop text primary key,
  returns_paused boolean not null default false,
  updated_at timestamptz not null default now(),
  actor text not null
);
