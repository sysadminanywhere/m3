package com.sysadminanywhere.m3.runtime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static org.junit.jupiter.api.Assertions.*;

class KafkaPublisherTest {
    @Test void verifiesBeforePublishing(@TempDir Path root) throws Exception {
        var sender=new KafkaPublisher("");
        var file=Files.writeString(root.resolve("sample"),"incoming");
        assertThrows(java.io.IOException.class,()->sender.publish("demo",file,"0".repeat(64),UUID.randomUUID(),()->fail()));
    }

    @Test @EnabledIfEnvironmentVariable(named="M3_TEST_KAFKA",matches=".+")
    void acknowledgesAndPreservesRetryKey(@TempDir Path root) throws Exception {
        var config=new Properties();
        config.setProperty("bootstrap.servers",System.getenv("M3_TEST_KAFKA"));
        var props=root.resolve("kafka.properties");
        try (var output=Files.newOutputStream(props)) { config.store(output,null); }
        var sender=new KafkaPublisher(props.toString());
        var file=Files.writeString(root.resolve("sample"),"incoming");
        String hash=DeliveryRetryPostgresTest.checksum(file);
        String topic="m3-test-"+UUID.randomUUID();
        var id=UUID.randomUUID();
        config.setProperty("group.id",topic);
        config.setProperty("auto.offset.reset","earliest");
        config.setProperty("enable.auto.commit","false");
        try (var consumer=new KafkaConsumer<>(config,new StringDeserializer(),new ByteArrayDeserializer())) {
            for (int i=0;i<2;i++) sender.publish(topic,file,hash,id,()->{});
            consumer.subscribe(List.of(topic));
            long end=System.nanoTime()+Duration.ofSeconds(30).toNanos();
            int received=0;
            while (received<2 && System.nanoTime()<end) {
                for (var record:consumer.poll(Duration.ofSeconds(1))) {
                    assertEquals(id.toString(),record.key());
                    assertArrayEquals(Files.readAllBytes(file),record.value());
                    received++;
                }
            }
            assertEquals(2,received);
        } finally { sender.close(); }
    }
}
