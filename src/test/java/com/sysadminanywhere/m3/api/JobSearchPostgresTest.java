package com.sysadminanywhere.m3.api;

import com.sysadminanywhere.m3.test.DisposablePostgres;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(DisposablePostgres.class)
@EnabledIfEnvironmentVariable(named="M3_TEST_POSTGRES_URL", matches=".+")
class JobSearchPostgresTest {
    @Test void previewMergesPartialDraftWithoutPublishingOrEnqueuing(DriverManagerDataSource ds) throws Exception {
        var jdbc=new JdbcTemplate(ds);
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        var api=new ConfigurationController(jdbc,mapper);
        var original=mapper.readTree(java.nio.file.Path.of("docs/v2/configuration.example.json").toFile());
        jdbc.update("insert into community.config_bundle(version,document_json) values (1,cast(? as jsonb))",original.toString());
        var draft=mapper.readTree("""
            {"formatVersion":"2","rules":[{"id":"archive-all","sourceIds":["incoming-files"],
              "recipientId":"archive","condition":{"fileNameGlob":"*.csv","minBytes":20}}]}
            """);
        var request=new ConfigurationController.Preview(draft,"incoming-files","daily.csv",20L,false);
        var response=api.preview(request);
        assertTrue(response.getStatusCode().is2xxSuccessful());
        assertTrue(mapper.valueToTree(response.getBody()).path("decisions").get(0).path("selected").asBoolean());
        assertEquals(1,api.version().get("version"));
        assertEquals(original,api.current().get("document"));
        assertEquals(0,jdbc.queryForObject("select count(*) from community.execution_job",Integer.class));
    }

    @Test void traceKeepsOriginalRecipientAndReportsOnlyCurrentProblems(DriverManagerDataSource ds) {
        var jdbc=new JdbcTemplate(ds);
        var api=new FlowController(jdbc);
        UUID id=UUID.randomUUID();
        jdbc.update("insert into community.message_record(id,source_id,checksum,original_name,storage_key,status) values (?,'s','hash','file','key','RECEIVED')",id);
        jdbc.update("""
            insert into community.config_bundle(version,document_json) values
            (1,'{"rules":[{"id":"rule","recipientId":"old"}]}'),
            (2,'{"rules":[{"id":"rule","recipientId":"new"}]}')
            """);
        jdbc.update("insert into community.execution_job(id,message_id,rule_id,rule_version,status) values (gen_random_uuid(),?,'rule',1,'READY')",id);
        jdbc.update("update community.execution_job set status='UNCERTAIN',attempts=1,last_error='unknown'");
        var events=api.trace(id,-1);
        assertEquals(java.util.List.of("RECEIVED","READY","UNCERTAIN"),events.stream().map(FlowController.Event::status).toList());
        assertEquals("old",events.getLast().recipient());
        assertEquals("unknown",events.getLast().error());
        assertEquals(id,api.flows().getFirst().problem());
        jdbc.update("update community.execution_job set status='DELIVERED',completed_at=now(),last_error=null");
        assertEquals(1,api.trace(id,events.getLast().sequence()).size());
        var flow=api.flows().getFirst();
        assertNull(flow.problem());
        assertEquals(1,flow.lastMinute());
        assertEquals(0,flow.uncertain());
    }

    @Test void cursorHandlesTiesNewArrivalsAndLiteralFileNames(DriverManagerDataSource ds) {
        var jdbc = new JdbcTemplate(ds);
        var api = new OperationsController(jdbc);
        jdbc.update("""
                insert into community.message_record(id,source_id,checksum,original_name,storage_key,status,received_at)
                select gen_random_uuid(),'a',md5(i::text),'file%_A','key','NO_MATCH','2026-01-01T10:00:00Z'
                from generate_series(1,501) i
                """);
        var from = java.time.OffsetDateTime.parse("2026-01-01T10:00:00Z");
        var seen = new java.util.HashSet<UUID>();
        String cursor = null;
        do {
            var page = api.searchMessages("a","%_a","NO_MATCH",null,from,from.plusDays(1),cursor,100);
            if (cursor == null) jdbc.update("""
                    insert into community.message_record(id,source_id,checksum,original_name,storage_key,status,received_at)
                    values (gen_random_uuid(),'a','abc','file%_A','key','NO_MATCH','2026-01-01T11:00:00Z')
                    """);
            for (var item : page.items()) assertTrue(seen.add(item.id()));
            cursor = page.nextCursor();
        } while (cursor != null && seen.size() <= 501);
        assertEquals(501,seen.size());
        assertNull(cursor);
        assertEquals(1,api.searchMessages(null,null,null,"ABC",null,null,null,1).items().size());
        assertTrue(api.searchMessages(null,null,null,null,null,from,null,1).items().isEmpty());
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> api.jobPage(null,null,null,"bad",1));
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> api.searchMessages(null,null,null,null,from,from,null,100));
    }

    @Test void filtersAndPaginatesWithoutLosingOldUncertainJobs(DriverManagerDataSource ds) {
        var jdbc=new JdbcTemplate(ds); var first=UUID.randomUUID(); var other=UUID.randomUUID();
        jdbc.update("insert into community.message_record(id,source_id,checksum,original_name,storage_key,status) values (?,'a',?,'a','a','RECEIVED'),(?,'b',?,'b','b','RECEIVED')",first,first.toString(),other,other.toString());
        jdbc.update("insert into community.execution_job(id,message_id,rule_id,rule_version,execution_group,status,created_at) values (?,?,'r',1,'alpha','UNCERTAIN',now()-interval '2 days'),(?,?,'r',1,'beta','DELIVERED',now())",UUID.randomUUID(),first,UUID.randomUUID(),other);
        jdbc.update("insert into community.execution_job(id,message_id,rule_id,rule_version,execution_group,status,created_at) select gen_random_uuid(),?,'r',1,'beta','DELIVERED',now() from generate_series(1,501)",other);
        var api=new OperationsController(jdbc);
        var page=api.jobPage(null,"beta",null,null,500);
        assertEquals(500,page.items().size());
        assertNotNull(page.nextCursor());
        var rest=api.jobPage(null,"beta",null,page.nextCursor(),500);
        assertEquals(2,rest.items().size());
        assertNull(rest.nextCursor());
        assertTrue(java.util.Collections.disjoint(page.items(),rest.items()));
        var found=api.searchJobs("UNCERTAIN","alpha","a",100,0);
        assertEquals(1,found.size()); assertEquals(first,found.get(0).messageId());
        assertTrue(api.jobs().stream().noneMatch(job -> job.messageId().equals(first)));
        var summary=api.summary();
        assertEquals(2L,summary.get("messages"));
        assertEquals(1L,((java.util.Map<?,?>)summary.get("jobsByStatus")).get("UNCERTAIN"));
        assertEquals(502L,((java.util.Map<?,?>)((java.util.Map<?,?>)summary.get("jobsByGroup")).get("beta")).get("DELIVERED"));
        assertTrue(api.searchJobs("UNCERTAIN","alpha","b",100,0).isEmpty());
        assertEquals(1,api.searchJobs(null,null,null,1,1).size());
        assertTrue(api.searchJobs("UNCERTAIN' OR 1=1 --",null,null,100,0).isEmpty());
        assertEquals(first,api.messageJobs(first,100,0).get(0).messageId());
        assertTrue(api.messageJobs(first,1,1).isEmpty());
        assertTrue(api.messageJobs(UUID.randomUUID(),100,0).isEmpty());
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> api.messageJobs(first,501,0));
    }
}
