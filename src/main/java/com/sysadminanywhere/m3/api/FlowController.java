package com.sysadminanywhere.m3.api;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v2")
public class FlowController {
    private final JdbcTemplate jdbc;
    public FlowController(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Control(boolean paused,int spacingMs,int maxAttempts,int tripAfter,int cooldownSeconds,long revision) {}

    @GetMapping("/flow-control")
    public java.util.Map<String,Object> control(@RequestParam String kind,@RequestParam String target) {
        var rows=jdbc.queryForList("""
                select paused,spacing_ms as "spacingMs",max_attempts as "maxAttempts",trip_after as "tripAfter",
                       cooldown_seconds as "cooldownSeconds",blocked_until as "blockedUntil",revision
                from community.flow_control where kind=? and target=?
                """,kind,target);
        return rows.isEmpty()?java.util.Map.of("revision",0,"paused",false,"cooldownSeconds",60):rows.getFirst();
    }

    @PutMapping("/flow-control")
    @org.springframework.transaction.annotation.Transactional
    public void change(@RequestParam String kind,@RequestParam String target,@RequestBody Control value) {
        if (!List.of("source","recipient").contains(kind) || target.isBlank() || value.spacingMs()<0
                || value.maxAttempts()<0 || value.tripAfter()<0 || value.cooldownSeconds()<1
                || value.revision()<0 || ("source".equals(kind) && (value.spacingMs()!=0 || value.tripAfter()!=0 || value.maxAttempts()!=0)))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST);
        jdbc.execute("select pg_advisory_xact_lock(8273642)");
        int changed=value.revision()==0 ? jdbc.update("""
                insert into community.flow_control(kind,target,paused,spacing_ms,max_attempts,trip_after,cooldown_seconds)
                values (?,?,?,?,?,?,?) on conflict do nothing
                """,kind,target,value.paused(),value.spacingMs(),value.maxAttempts(),value.tripAfter(),value.cooldownSeconds())
                : jdbc.update("""
                update community.flow_control set paused=?,spacing_ms=?,max_attempts=?,trip_after=?,cooldown_seconds=?,
                    revision=revision+1,failures=0,next_slot=null,blocked_until=null where kind=? and target=? and revision=?
                """,value.paused(),value.spacingMs(),value.maxAttempts(),value.tripAfter(),value.cooldownSeconds(),kind,target,value.revision());
        if (changed!=1) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT);
    }

    public record Event(long sequence, OffsetDateTime time, UUID jobId, String rule, Integer version,
                        String recipient, String status, int attempt, String error) {}

    @GetMapping("/messages/{id}/trace")
    public List<Event> trace(@PathVariable UUID id, @RequestParam(defaultValue="-1") long after) {
        return jdbc.query("""
            with events as (
              select 0::bigint seq,m.received_at ts,null::uuid job_id,null::text rule_id,
                     null::int rule_version,null::text recipient,'RECEIVED' state,0 attempt,null::text error
              from community.message_record m where m.id=? and ? < 0
              union all
              select e.id,e.occurred_at,j.id,j.rule_id,j.rule_version,
                     (select r->>'recipientId' from jsonb_array_elements(c.document_json->'rules') r
                      where r->>'id'=j.rule_id limit 1),e.status,e.attempt,e.error
              from community.execution_job j join community.job_event e on e.job_id=j.id
              left join community.config_bundle c on c.version=j.rule_version
              where j.message_id=? and e.id>?
            ) select * from events order by seq limit 200
            """,(rs,n) -> new Event(rs.getLong(1),rs.getObject(2,OffsetDateTime.class),rs.getObject(3,UUID.class),
                rs.getString(4),rs.getObject(5,Integer.class),rs.getString(6),rs.getString(7),rs.getInt(8),rs.getString(9)),id,after,id,after);
    }

    public record Flow(String source,String rule,String recipient,long waiting,long running,long retry,
                       long uncertain,long deadLetter,long delivered,long lastMinute,UUID problem) {}

    @GetMapping("/flows")
    public List<Flow> flows() {
        return jdbc.query("""
            with totals as (
              select m.source_id,j.rule_id,j.rule_version,
                count(*) filter(where j.status='READY') waiting,
                count(*) filter(where j.status='RUNNING') running,
                count(*) filter(where j.status='RETRY') retry,
                count(*) filter(where j.status='UNCERTAIN') uncertain,
                count(*) filter(where j.status='DEAD_LETTER') dead,
                count(*) filter(where j.status='DELIVERED') delivered,
                count(*) filter(where j.status='DELIVERED' and j.completed_at>=now()-interval '1 minute') recent,
                min(j.message_id::text) filter(where j.status in ('RETRY','UNCERTAIN','DEAD_LETTER')) problem
              from community.execution_job j join community.message_record m on m.id=j.message_id
              group by m.source_id,j.rule_id,j.rule_version
            )
            select source_id,rule_id,route.recipient,sum(waiting),sum(running),sum(retry),sum(uncertain),
                   sum(dead),sum(delivered),sum(recent),min(problem)::uuid
            from totals t left join community.config_bundle c on c.version=t.rule_version
            left join lateral (select r->>'recipientId' recipient from jsonb_array_elements(c.document_json->'rules') r
                               where r->>'id'=t.rule_id limit 1) route on true
            group by source_id,rule_id,route.recipient
            order by sum(uncertain) desc,sum(retry) desc,sum(waiting) desc,source_id,rule_id,route.recipient
            """,(rs,n) -> new Flow(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4),rs.getLong(5),
                rs.getLong(6),rs.getLong(7),rs.getLong(8),rs.getLong(9),rs.getLong(10),rs.getObject(11,UUID.class)));
    }
}
