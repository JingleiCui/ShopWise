create table local_fixture_version (
    version text primary key,
    sha256 text not null
);

create table local_shop (
    id text primary key,
    name text not null,
    transactional boolean not null
);

create table local_sku (
    id text primary key,
    shop_id text not null references local_shop,
    model text not null,
    category text not null,
    title text not null,
    variant text not null,
    currency char(3) not null,
    amount_minor integer not null check (amount_minor > 0),
    stock integer not null check (stock >= 0),
    shipping_minor integer not null check (shipping_minor >= 0),
    remote_shipping_minor integer not null check (remote_shipping_minor >= 0),
    delivery_days integer not null check (delivery_days > 0),
    checked_at timestamptz not null,
    unique(shop_id, model),
    unique(shop_id, id)
);

create table local_policy (
    id text primary key,
    shop_id text not null references local_shop,
    return_days integer not null check (return_days > 0),
    starts_at timestamptz not null,
    ends_at timestamptz,
    check (ends_at is null or ends_at > starts_at),
    unique(shop_id, id)
);

create table local_order (
    id text primary key,
    shop_id text not null references local_shop,
    buyer text not null,
    number text not null,
    status text not null,
    placed_at timestamptz not null,
    currency char(3) not null,
    city text not null,
    shipping_minor integer not null check (shipping_minor >= 0),
    total_minor integer not null check (total_minor >= 0),
    unique(shop_id, number),
    unique(shop_id, id)
);

create index local_order_by_buyer on local_order(buyer, shop_id, placed_at desc);

create table local_order_line (
    order_id text not null,
    id text not null,
    shop_id text not null,
    sku_id text not null,
    title text not null,
    variant text not null,
    amount_minor integer not null check (amount_minor > 0),
    quantity integer not null check (quantity > 0),
    policy_id text not null,
    primary key(order_id, id),
    foreign key(shop_id, order_id) references local_order(shop_id,id),
    foreign key(shop_id, sku_id) references local_sku(shop_id,id),
    foreign key(shop_id, policy_id) references local_policy(shop_id,id)
);

create table local_parcel (
    order_id text not null,
    id text not null,
    line_id text not null,
    quantity integer not null check (quantity > 0),
    status text not null,
    tracking text,
    checked_at timestamptz not null,
    primary key(order_id, id),
    foreign key(order_id, line_id) references local_order_line(order_id,id)
);

create table local_refund (
    order_id text not null,
    id text not null,
    line_id text not null,
    quantity integer not null check (quantity > 0),
    amount_minor integer not null check (amount_minor > 0),
    status text not null,
    primary key(order_id, id),
    foreign key(order_id, line_id) references local_order_line(order_id,id)
);
