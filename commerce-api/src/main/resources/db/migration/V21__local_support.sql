create table local_ticket (
    id uuid primary key,
    order_id text not null references local_order,
    reason varchar(800) not null,
    status text not null check(status in ('OPEN','ANSWERED','CLOSED')),
    reply varchar(800),
    updated_at timestamptz not null default now()
);

create index local_ticket_by_order on local_ticket(order_id,updated_at desc);

create table local_ticket_event (
    id bigint generated always as identity primary key,
    ticket_id uuid not null references local_ticket,
    action text not null,
    at timestamptz not null default now()
);
