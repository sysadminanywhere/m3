package com.sysadminanywhere.m3.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Only unreferenced content-addressed objects are eligible. */
@Component
public class OrphanCleanupScheduler {
    private static final Logger log = LoggerFactory.getLogger(OrphanCleanupScheduler.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final Path root;
    private final long retentionHours;
    public OrphanCleanupScheduler(JdbcTemplate jdbc, @Value("${M3_STORAGE_ROOT:${m3.storage.root:./data/messages}}") String root,
                                  @Value("${m3.storage.orphan-retention-hours:168}") long retentionHours) {
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        this.jdbc = jdbc; this.root = Path.of(root); this.retentionHours = Math.max(168, retentionHours);
    }
    @Scheduled(fixedDelayString = "${m3.storage.orphan-cleanup-delay-ms:3600000}")
    public void cleanup() {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return;
        cleanStaging();
        var references = new ScanReferences();
        try (var directories = Files.list(root)) {
            directories.filter(p -> p.getFileName().toString().matches("[0-9a-f]{2}") && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                    .forEach(directory -> cleanDirectory(directory,references));
        } catch (java.io.IOException error) { log.warn("Cannot scan orphan storage", error); }
    }
    private void cleanStaging() {
        Path stagingRoot = root.resolve(".m3-ingest-tmp");
        if (!Files.isDirectory(stagingRoot, LinkOption.NOFOLLOW_LINKS)) return;
        var old = jdbc.query("select id,source_id,owner_id from community.ingest_staging where created_at < now() - (? * interval '1 hour')", (rs,row) -> new Staging(java.util.UUID.fromString(rs.getString(1)),rs.getString(2),rs.getString(3)), retentionHours);
        for (Staging item : old) transactions.executeWithoutResult(status -> {
            jdbc.execute("select pg_advisory_xact_lock(8273643)");
            var leases = jdbc.query("select owner_id,lease_until > clock_timestamp() from community.source_lease where source_id=? for update", (rs,row)->new Lease(rs.getString(1),rs.getBoolean(2)), item.sourceId());
            if (!leases.isEmpty() && leases.get(0).active() && item.ownerId().equals(leases.get(0).owner())) return;
            Path file = stagingRoot.resolve(item.id() + ".part");
            try {
                if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return;
                    Files.delete(file);
                }
                jdbc.update("delete from community.ingest_staging where id=?", item.id());
            } catch (java.io.IOException error) { log.warn("Cannot remove stale ingest staging file {}", file, error); }
        });
    }
    private record Staging(java.util.UUID id, String sourceId, String ownerId) {}
    private record Lease(String owner, boolean active) {}
    private void cleanDirectory(Path directory, ScanReferences references) {
        try (var files = Files.list(directory)) {
            var iterator = files.filter(p -> p.getFileName().toString().matches("[0-9a-f]{64}")
                    && p.getFileName().toString().startsWith(directory.getFileName().toString())).iterator();
            while (iterator.hasNext()) {
                var batch = new java.util.ArrayList<Path>();
                while (batch.size() < 64 && iterator.hasNext()) batch.add(iterator.next());
                transactions.executeWithoutResult(status -> cleanBatch(batch,references));
            }
        } catch (java.io.IOException error) { log.warn("Cannot scan orphan directory {}", directory, error); }
    }

    private void cleanBatch(java.util.List<Path> batch, ScanReferences references) {
        jdbc.execute("select pg_advisory_xact_lock(8273643)");
        var names = batch.stream().map(p -> p.getFileName().toString()).toArray();
        String placeholders = String.join(",",java.util.Collections.nCopies(names.length,"?"));
        var live = new java.util.HashSet<>(jdbc.queryForList(
                "select distinct checksum from community.message_record where checksum in ("+placeholders+")",String.class,names));
        if (!live.isEmpty()) jdbc.update("delete from community.orphan_candidate where checksum in ("
                + String.join(",",java.util.Collections.nCopies(live.size(),"?")) + ")",live.toArray());
        var keys = new java.util.HashSet<Path>();
        boolean loaded = false;
        for (Path file : batch) {
            String name = file.getFileName().toString();
            try {
                if (!Files.isDirectory(file.getParent(), LinkOption.NOFOLLOW_LINKS)
                        || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                if (live.contains(name)) continue;
                if (references.contains(file)) {
                    jdbc.update("delete from community.orphan_candidate where checksum=?", name);
                    continue;
                }
                jdbc.update("""
                        insert into community.orphan_candidate(checksum,storage_path,size_bytes) values (?,?,?)
                        on conflict(checksum) do update set storage_path=excluded.storage_path,size_bytes=excluded.size_bytes
                        where orphan_candidate.storage_path is distinct from excluded.storage_path
                           or orphan_candidate.size_bytes is distinct from excluded.size_bytes
                        """, name,file.toAbsolutePath().normalize().toString(),Files.size(file));
                if (!Boolean.TRUE.equals(jdbc.queryForObject("select first_seen < now() - (? * interval '1 hour') from community.orphan_candidate where checksum=?", Boolean.class, retentionHours, name))) continue;
                // A scan snapshot can only defer removal. Re-read all aliases under
                // the same lock as registration before any irreversible action.
                if (!loaded) {
                    jdbc.query("select distinct storage_key from community.message_record",
                            (org.springframework.jdbc.core.RowCallbackHandler) rs -> keys.add(Path.of(rs.getString(1))));
                    loaded = true;
                }
                if (!referencedByStorageKey(file,keys)) Files.deleteIfExists(file);
                jdbc.update("delete from community.orphan_candidate where checksum=?", name);
            } catch (java.io.IOException | java.nio.file.InvalidPathException error) {
                log.warn("Cannot verify orphan object {}",file,error);
            }
        }
    }

    private final class ScanReferences {
        private final java.util.Set<Object> identities = new java.util.HashSet<>();
        private final java.util.Set<Path> fallback = new java.util.HashSet<>();
        private boolean loaded;

        boolean contains(Path file) throws java.io.IOException {
            if (!loaded) {
                jdbc.query("select distinct storage_key from community.message_record",
                        (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                    Path key = Path.of(rs.getString(1));
                    try {
                        Object identity = identity(key);
                        if (identity != null) identities.add(identity);
                        else fallback.add(key);
                    } catch (java.io.IOException unavailable) { fallback.add(key); }
                });
                loaded = true;
            }
            return identities.contains(identity(file)) || referencedByStorageKey(file,fallback);
        }

        private Object identity(Path file) throws java.io.IOException {
            return Files.readAttributes(file,java.nio.file.attribute.BasicFileAttributes.class).fileKey();
        }
    }

    private boolean referencedByStorageKey(Path file, java.util.Set<Path> keys) throws java.io.IOException {
        for (Path key : keys) {
            if (key.toAbsolutePath().normalize().equals(file.toAbsolutePath().normalize())
                    || (!Files.notExists(key) && Files.isSameFile(key,file))) return true;
        }
        return false;
    }
}
