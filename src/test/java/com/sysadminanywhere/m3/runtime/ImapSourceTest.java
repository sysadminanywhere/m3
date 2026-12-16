package com.sysadminanywhere.m3.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sysadminanywhere.m3.test.DisposablePostgres;
import jakarta.mail.*;
import jakarta.mail.internet.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(DisposablePostgres.class)
@EnabledIfEnvironmentVariable(named="M3_TEST_POSTGRES_URL",matches=".+")
@EnabledIfEnvironmentVariable(named="M3_TEST_IMAP_PORT",matches="[0-9]+")
@EnabledIfEnvironmentVariable(named="M3_TEST_MAIL_SMTP_PORT",matches="[0-9]+")
class ImapSourceTest {
    @Test void resumesReadOnlyFolderAfterRestart(@TempDir Path temp,DriverManagerDataSource ds) throws Exception {
        var jdbc=new JdbcTemplate(ds);
        var mapper=new ObjectMapper();
        var props=new Properties();
        props.setProperty("mail.smtp.host","127.0.0.1");
        props.setProperty("mail.smtp.port",System.getenv("M3_TEST_MAIL_SMTP_PORT"));
        var session=Session.getInstance(props);
        var key=java.util.UUID.randomUUID().toString();
        var mail=new MimeMessage(session);
        mail.setFrom(new InternetAddress("sender@localhost"));
        mail.setRecipients(Message.RecipientType.TO,"m3test@localhost");
        mail.setSubject(key);
        mail.setText("test");
        Transport.send(mail);
        var file=Files.writeString(temp.resolve("imap.properties"),"""
                imap.host=127.0.0.1
                imap.user=m3test
                imap.password=m3test
                imap.tls=false
                imap.port=%s
                """.formatted(System.getenv("M3_TEST_IMAP_PORT")));
        jdbc.update("""
                insert into community.config_bundle(version,document_json) values (1,
                '{"formatVersion":"2","connections":[{"id":"c","type":"imap","settings":{"folder":"INBOX"}}],
                  "sources":[{"id":"s","connectionId":"c"}]}')
                """);
        var scheduler=new DirectoryIngestScheduler(jdbc,mapper,temp.resolve("store").toString(),0,"test");
        scheduler.imapProperties=file.toString();
        scheduler.poll();
        long cursor=jdbc.queryForObject("select last_uid from community.imap_cursor",Long.class);
        assertTrue(cursor>0);
        int found=0;
        for (String path:jdbc.queryForList("select storage_key from community.message_record",String.class))
            if (Files.readString(Path.of(path)).contains(key)) found++;
        assertEquals(1,found);
        jdbc.update("update community.source_lease set lease_until=now()-interval '1 minute'");
        var replacement=new DirectoryIngestScheduler(jdbc,mapper,temp.resolve("store").toString(),0,"next");
        replacement.imapProperties=file.toString();
        replacement.poll();
        assertEquals(cursor,jdbc.queryForObject("select last_uid from community.imap_cursor",Long.class));
        try (var store=session.getStore("imap")) {
            store.connect("127.0.0.1",Integer.parseInt(System.getenv("M3_TEST_IMAP_PORT")),"m3test","m3test");
            try (var folder=store.getFolder("INBOX")) {
                folder.open(Folder.READ_ONLY);
                assertFalse(((UIDFolder)folder).getMessageByUID(cursor).isSet(Flags.Flag.SEEN));
            }
        }
    }
}
