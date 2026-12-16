create table community.flow_control (
    kind text not null check (kind in ('source','recipient')),
    target text not null,
    paused boolean not null default false,
    spacing_ms integer not null default 0 check (spacing_ms >= 0),
    max_attempts integer not null default 0 check (max_attempts >= 0),
    trip_after integer not null default 0 check (trip_after >= 0),
    cooldown_seconds integer not null default 60 check (cooldown_seconds > 0),
    failures integer not null default 0,
    next_slot timestamptz,
    blocked_until timestamptz,
    revision bigint not null default 1,
    primary key(kind,target)
);

create function community.apply_flow_control() returns trigger language plpgsql as $$
declare
    recipient text;
    policy community.flow_control%rowtype;
begin
    if old.status=new.status or not exists(select 1 from community.flow_control where kind='recipient') then
        return new;
    end if;
    select r->>'recipientId' into recipient from community.config_bundle c
        cross join lateral jsonb_array_elements(c.document_json->'rules') r
        where c.version=new.rule_version and r->>'id'=new.rule_id limit 1;
    select * into policy from community.flow_control where kind='recipient' and target=recipient for update;
    if not found then return new; end if;
    if new.status='RUNNING' and policy.spacing_ms>0 then
        update community.flow_control set next_slot=clock_timestamp()+spacing_ms*interval '1 millisecond'
            where kind='recipient' and target=recipient;
    elsif old.status='RUNNING' and new.status='DELIVERED' then
        update community.flow_control set failures=0 where kind='recipient' and target=recipient;
    elsif old.status='RUNNING' and new.status in ('RETRY','UNCERTAIN') and policy.trip_after>0 then
        update community.flow_control set
            failures=case when failures+1>=trip_after then 0 else failures+1 end,
            blocked_until=case when failures+1>=trip_after then clock_timestamp()+cooldown_seconds*interval '1 second' else blocked_until end
            where kind='recipient' and target=recipient;
    end if;
    if new.status='RETRY' and policy.max_attempts>0 and new.attempts>=policy.max_attempts then
        new.status='DEAD_LETTER';
    end if;
    return new;
end;
$$;
create trigger apply_flow_control before update of status on community.execution_job
    for each row execute function community.apply_flow_control();
