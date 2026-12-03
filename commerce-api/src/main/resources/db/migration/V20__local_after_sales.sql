create table local_return (
    id uuid primary key,
    order_id text not null,
    line_id text not null,
    quantity integer not null check (quantity > 0),
    reason varchar(800) not null,
    status text not null check (status in ('REQUESTED','APPROVED','RECEIVED','REFUNDED','DECLINED')),
    updated_at timestamptz not null default now(),
    foreign key(order_id,line_id) references local_order_line(order_id,id)
);

create index local_return_by_line on local_return(order_id,line_id);

create table local_return_event (
    return_id uuid not null references local_return,
    status text not null,
    created_at timestamptz not null default now(),
    primary key(return_id,status)
);
