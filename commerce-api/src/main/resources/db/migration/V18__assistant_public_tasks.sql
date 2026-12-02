create table assistant_public_task (
    id uuid primary key,
    result jsonb not null,
    updated_at timestamptz not null default now()
);

create index assistant_public_task_expiry on assistant_public_task(updated_at);
