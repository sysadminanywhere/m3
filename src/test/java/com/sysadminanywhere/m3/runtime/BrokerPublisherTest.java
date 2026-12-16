package com.sysadminanywhere.m3.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.ConnectionFactory;
import io.minio.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class BrokerPublisherTest {
    @TempDir Path temp;
    final ObjectMapper mapper=new ObjectMapper();
    final UUID job=UUID.randomUUID();

    @Test @EnabledIfEnvironmentVariable(named="M3_TEST_POSTGRES_URL",matches=".+")
    @org.junit.jupiter.api.extension.ExtendWith(com.sysadminanywhere.m3.test.DisposablePostgres.class)
    void jdbcCommitsOnceAndRollsBackOnLeaseLoss(org.springframework.jdbc.datasource.DriverManagerDataSource ds) throws Exception {
        var jdbc=new org.springframework.jdbc.core.JdbcTemplate(ds);
        jdbc.execute(Files.readString(Path.of("docs/v2/jdbc-inbox.sql")));
        var settings=Files.writeString(temp.resolve("broker.properties"),"""
                jdbc.url=%s
                jdbc.user=m3test
                jdbc.password=m3test
                """.formatted(ds.getUrl()));
        var publisher=new BrokerPublisher(settings.toString());
        var file=Files.writeString(temp.resolve("data"),"payload");
        var target=mapper.createObjectNode().put("destination","orders");
        String hash=DeliveryRetryPostgresTest.checksum(file);
        assertThrows(java.io.IOException.class,()->publisher.publish("jdbc",target,file,hash,job,()->{throw new java.io.IOException();}));
        assertEquals(0,jdbc.queryForObject("select count(*) from public.m3_inbox",Integer.class));
        for (int i=0;i<2;i++) publisher.publish("jdbc",target,file,hash,job,()->{});
        assertArrayEquals(Files.readAllBytes(file),jdbc.queryForObject("select payload from public.m3_inbox",byte[].class));
        target.put("destination","other");
        assertThrows(java.io.IOException.class,()->publisher.publish("jdbc",target,file,hash,job,()->fail()));
    }

    @Test @EnabledIfEnvironmentVariable(named="M3_TEST_RABBIT_PORT",matches="[0-9]+")
    void confirmedRetriesKeepMessageIdAndContent() throws Exception {
        String port=System.getenv("M3_TEST_RABBIT_PORT");
        var factory=new ConnectionFactory();
        factory.setHost("127.0.0.1");
        factory.setPort(Integer.parseInt(port));
        factory.setUsername("m3test");
        factory.setPassword("m3-disposable-test");
        var settings=Files.writeString(temp.resolve("broker.properties"),"""
                rabbit.host=127.0.0.1
                rabbit.user=m3test
                rabbit.password=m3-disposable-test
                rabbit.tls=false
                rabbit.port=%s
                """.formatted(port));
        var publisher=new BrokerPublisher(settings.toString());
        var file=Files.writeString(temp.resolve("data"),"payload");
        String queue="m3-test-"+job;
        var target=mapper.createObjectNode().put("queue",queue);
        try (var connection=factory.newConnection();var channel=connection.createChannel()) {
            channel.queueDeclare(queue,true,false,false,null);
            try {
                for (int i=0;i<2;i++) {
                    publisher.publish("rabbitmq",target,file,DeliveryRetryPostgresTest.checksum(file),job,()->{});
                    var message=channel.basicGet(queue,true);
                    assertNotNull(message);
                    assertArrayEquals(Files.readAllBytes(file),message.getBody());
                    assertEquals(job.toString(),message.getProps().getMessageId());
                }
            } finally { channel.queueDelete(queue); }
            assertThrows(java.io.IOException.class,()->publisher.publish("rabbitmq",target,file,
                    DeliveryRetryPostgresTest.checksum(file),job,()->fail("missing queue must fail before publication")));
        }
    }

    @Test @EnabledIfEnvironmentVariable(named="M3_TEST_S3_PORT",matches="[0-9]+")
    void s3RetryKeepsObjectKeyAndBytes() throws Exception {
        String url="http://127.0.0.1:"+System.getenv("M3_TEST_S3_PORT");
        var settings=Files.writeString(temp.resolve("broker.properties"),"""
                s3.endpoint=%s
                s3.accessKey=m3test
                s3.secretKey=m3-disposable-test
                """.formatted(url));
        var publisher=new BrokerPublisher(settings.toString());
        var file=Files.writeString(temp.resolve("data"),"object");
        var bucket="m3-test-"+job;
        var target=mapper.createObjectNode().put("bucket",bucket);
        try (var client=MinioClient.builder().endpoint(url).credentials("m3test","m3-disposable-test").build()) {
            client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
            try {
                for (int i=0;i<2;i++) {
                    publisher.publish("s3",target,file,DeliveryRetryPostgresTest.checksum(file),job,()->{});
                    try (var response=client.getObject(GetObjectArgs.builder().bucket(bucket).object(job.toString()).build())) {
                        assertArrayEquals(Files.readAllBytes(file),response.readAllBytes());
                    }
                }
            } finally {
                client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(job.toString()).build());
                client.removeBucket(RemoveBucketArgs.builder().bucket(bucket).build());
            }
        }
    }
}
