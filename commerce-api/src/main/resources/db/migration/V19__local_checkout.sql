create sequence local_order_number start 2000;

create table local_quote (
    id uuid primary key,
    buyer text not null,
    request_id uuid not null,
    shop_id text not null,
    sku_id text not null,
    quantity integer not null check (quantity between 1 and 999),
    city text not null,
    currency char(3) not null,
    unit_minor integer not null check (unit_minor > 0),
    shipping_minor integer not null check (shipping_minor >= 0),
    expires_at timestamptz not null,
    valid boolean not null default true,
    order_id text unique references local_order,
    unique (buyer, request_id),
    foreign key (shop_id, sku_id) references local_sku(shop_id,id)
);

create table local_order_event (
    order_id text not null references local_order,
    type text not null,
    created_at timestamptz not null default now(),
    primary key(order_id, type)
);
