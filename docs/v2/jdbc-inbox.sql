create table public.m3_inbox (
    job_id uuid primary key,
    destination text not null,
    checksum text not null,
    payload bytea not null,
    received_at timestamptz not null default now()
);
