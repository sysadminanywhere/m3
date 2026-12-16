package com.sysadminanywhere.m3.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public final class KafkaPublisher {
    private final String settingsFile;
    private KafkaProducer<String,byte[]> producer;
    public KafkaPublisher(@Value("${m3.kafka.properties-file:}") String settingsFile) {
        this.settingsFile=settingsFile;
    }

    private synchronized KafkaProducer<String,byte[]> producer() throws IOException {
        if (producer!=null) return producer;
        if (settingsFile.isBlank()) throw new IOException("Kafka client configuration missing");
        var props=new Properties();
        try (var input=Files.newInputStream(Path.of(settingsFile))) { props.load(input); }
        props.setProperty("acks","all");
        props.setProperty("enable.idempotence","true");
        props.setProperty("max.block.ms","10000");
        props.setProperty("request.timeout.ms","10000");
        props.setProperty("delivery.timeout.ms","30000");
        producer=new KafkaProducer<>(props,new StringSerializer(),new ByteArraySerializer());
        return producer;
    }

    void publish(String topic,Path file,String checksum,UUID id,DirectoryDeliveryScheduler.BeforePublish fence) throws Exception {
        var bytes=BrokerPublisher.verified(file,checksum);
        var sender=producer();
        var record=new ProducerRecord<>(topic,id.toString(),bytes);
        fence.check();
        sender.send(record).get(35,TimeUnit.SECONDS);
    }

    @jakarta.annotation.PreDestroy
    public synchronized void close() {
        if (producer!=null) producer.close(Duration.ofSeconds(5));
    }
}
