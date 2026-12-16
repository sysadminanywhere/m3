package com.sysadminanywhere.m3.runtime;

import jakarta.mail.Folder;
import jakarta.mail.Session;
import jakarta.mail.UIDFolder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.springframework.jdbc.core.JdbcTemplate;

final class ImapSource {
    @FunctionalInterface interface Sink {
        boolean accept(String name,jakarta.mail.Message message);
    }

    static void poll(JdbcTemplate jdbc,String file,String source,String folderName,Sink sink) throws Exception {
        if (file.isBlank()) throw new IOException("Missing IMAP configuration");
        var config=new Properties();
        try (var input=Files.newInputStream(Path.of(file))) { config.load(input); }
        String host=config.getProperty("imap.host"), user=config.getProperty("imap.user");
        boolean tls=Boolean.parseBoolean(config.getProperty("imap.tls","true"));
        if (!tls && !java.util.Set.of("127.0.0.1","localhost","::1").contains(host))
            throw new IOException("IMAPS required");
        String protocol=tls?"imaps":"imap";
        int port=Integer.parseInt(config.getProperty("imap.port",tls?"993":"143"));
        var props=new Properties();
        String prefix="mail."+protocol+".";
        props.setProperty(prefix+"ssl.checkserveridentity","true");
        props.setProperty(prefix+"peek","true");
        props.setProperty(prefix+"connectiontimeout","5000");
        props.setProperty(prefix+"timeout","30000");
        props.setProperty(prefix+"writetimeout","30000");
        try (var store=Session.getInstance(props).getStore(protocol)) {
            store.connect(host,port,user,config.getProperty("imap.password"));
            try (var folder=store.getFolder(folderName)) {
                folder.open(Folder.READ_ONLY);
                var uids=(UIDFolder)folder;
                long validity=uids.getUIDValidity();
                if (validity<=0) throw new IOException("Missing UIDVALIDITY");
                String mailbox=java.util.List.of(host,Integer.toString(port),user,folderName).stream()
                        .map(s -> s.length()+":"+s).collect(java.util.stream.Collectors.joining());
                long last=jdbc.queryForObject("select coalesce(max(last_uid),0) from community.imap_cursor where source_id=? and mailbox=? and uid_validity=?",
                        Long.class,source,mailbox,validity);
                int processed=0;
                for (var message:uids.getMessagesByUID(last+1,UIDFolder.LASTUID)) {
                    if (message==null || message.isExpunged()) continue;
                    long uid=uids.getUID(message);
                    if (uid<=last) continue;
                    if (!sink.accept(validity+"-"+uid+".eml",message)) break;
                    jdbc.update("""
                            insert into community.imap_cursor(source_id,mailbox,uid_validity,last_uid) values (?,?,?,?)
                            on conflict(source_id,mailbox,uid_validity) do update
                            set last_uid=greatest(imap_cursor.last_uid,excluded.last_uid)
                            """,source,mailbox,validity,uid);
                    last=uid;
                    if (++processed>=100) break;
                }
            }
        }
    }
}
