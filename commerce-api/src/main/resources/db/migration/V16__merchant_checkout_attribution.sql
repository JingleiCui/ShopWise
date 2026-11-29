create table merchant_checkout_attribution (
  checkout_id uuid primary key,
  shop text not null,
  customer_gid text not null,
  reference uuid not null unique,
  created_at timestamptz not null default now(),
  handed_off_at timestamptz,
  eligible boolean not null default false,
  paid_order_gid text,
  paid_at timestamptz,
  unique(shop, paid_order_gid)
);
create index merchant_checkout_attribution_created_idx on merchant_checkout_attribution(created_at);
