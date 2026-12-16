package com.sysadminanywhere.m3.runtime;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.ConnectionFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.sysadminanywhere.m3.security.HttpDeliveryEndpoint;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public final class BrokerPublisher {
    private final String file;
    public BrokerPublisher(@Value("${m3.brokers.properties-file:}") String file) { this.file=file; }

    static byte[] verified(Path original,String checksum) throws Exception {
        byte[] bytes;
        try (var input=Files.newInputStream(original)) { bytes=input.readNBytes(16*1024*1024+1); }
        if (bytes.length>16*1024*1024) throw new IOException("Payload exceeds 16 MiB");
        if (!HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).equals(checksum))
            throw new IOException("Original content checksum mismatch");
        return bytes;
    }

    void publish(String type,JsonNode settings,Path original,String checksum,UUID id,
                 DirectoryDeliveryScheduler.BeforePublish fence) throws Exception {
        if (file.isBlank()) throw new IOException("Missing transport configuration");
        var props=new Properties();
        try (var input=Files.newInputStream(Path.of(file))) { props.load(input); }
        var body=verified(original,checksum);
        if ("jdbc".equals(type)) {
            String url=props.getProperty("jdbc.url","");
            if (!url.startsWith("jdbc:postgresql://")) throw new IOException("Missing PostgreSQL URL");
            var connectionProps=new Properties();
            connectionProps.setProperty("user",props.getProperty("jdbc.user"));
            connectionProps.setProperty("password",props.getProperty("jdbc.password"));
            connectionProps.setProperty("connectTimeout","5");
            connectionProps.setProperty("socketTimeout","30");
            try (var connection=java.sql.DriverManager.getConnection(url,connectionProps)) {
                connection.setAutoCommit(false);
                try (var insert=connection.prepareStatement("""
                        insert into public.m3_inbox(job_id,destination,checksum,payload) values (?,?,?,?)
                        on conflict(job_id) do nothing
                        """)) {
                    String destination=settings.path("destination").asText();
                    insert.setObject(1,id);
                    insert.setString(2,destination);
                    insert.setString(3,checksum);
                    insert.setBytes(4,body);
                    if (insert.executeUpdate()==0) {
                        try (var check=connection.prepareStatement("select 1 from public.m3_inbox where job_id=? and destination=? and checksum=? and payload=? for share")) {
                            check.setObject(1,id);
                            check.setString(2,destination);
                            check.setString(3,checksum);
                            check.setBytes(4,body);
                            try (var rows=check.executeQuery()) {
                                if (!rows.next()) throw new IOException("Conflicting JDBC receipt");
                            }
                        }
                    }
                    fence.check();
                    connection.commit();
                }
            }
            return;
        }
        if ("s3".equals(type)) {
            var endpoint=HttpDeliveryEndpoint.parse(props.getProperty("s3.endpoint"));
            try (var client=MinioClient.builder().endpoint(endpoint.toString())
                    .credentials(props.getProperty("s3.accessKey"),props.getProperty("s3.secretKey")).build()) {
                client.setTimeout(5000,30000,30000);
                var put=PutObjectArgs.builder().bucket(settings.path("bucket").asText()).object(id.toString())
                        .stream(new ByteArrayInputStream(body),body.length,-1).contentType("application/octet-stream").build();
                fence.check();
                client.putObject(put);
            }
            return;
        }
        var factory=new ConnectionFactory();
        String host=props.getProperty("rabbit.host");
        factory.setHost(host);
        boolean tls=Boolean.parseBoolean(props.getProperty("rabbit.tls","true"));
        if (tls) { factory.useSslProtocol(javax.net.ssl.SSLContext.getDefault()); factory.enableHostnameVerification(); }
        else if (!java.util.Set.of("localhost","127.0.0.1","::1").contains(host)) throw new IOException("RabbitMQ requires TLS");
        factory.setPort(Integer.parseInt(props.getProperty("rabbit.port",tls?"5671":"5672")));
        factory.setUsername(props.getProperty("rabbit.user"));
        factory.setPassword(props.getProperty("rabbit.password"));
        factory.setVirtualHost(props.getProperty("rabbit.vhost","/"));
        factory.setAutomaticRecoveryEnabled(false);
        factory.setConnectionTimeout(5000);
        String queue=settings.path("queue").asText();
        try (var connection=factory.newConnection(); var channel=connection.createChannel()) {
            channel.queueDeclarePassive(queue);
            channel.confirmSelect();
            var returned=new AtomicBoolean();
            channel.addReturnListener(reply -> returned.set(true));
            var metadata=new AMQP.BasicProperties.Builder().deliveryMode(2).messageId(id.toString())
                    .contentType("application/octet-stream").build();
            fence.check();
            channel.basicPublish("",queue,true,metadata,body);
            channel.waitForConfirmsOrDie(15000);
            if (returned.get()) throw new IOException("Unroutable message");
        }
    }
}
