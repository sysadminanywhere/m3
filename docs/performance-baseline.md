# Performance baseline

These are repeatable orientation measurements for the Community v2 directory
transport. They are not capacity limits or an SLA.

## Disposable Compose run: 2026-10-30

- Environment: `docker compose -p m3-recovery`, PostgreSQL 16 Alpine and the
  production `Dockerfile` image built from the packaged JAR.
- Payload: 100 different binary files, approximately 4 KiB each.
- Flow: directory ingest, PostgreSQL-backed jobs, directory delivery.
- Result: 100 files delivered in 14.7 seconds.
- Integrity: SHA-256 sets matched 100/100 between input and output.
- Flyway: migrations V1, V2 and V3 applied successfully.
- Health: `/api/v2/health/live` and `/api/v2/health/ready` returned HTTP 200.

The first exploratory run used identical file contents and correctly produced
one accepted message because `(source_id, checksum)` is the deduplication key.
It is excluded from the baseline; benchmark inputs must have distinct content.

Throughput depends on filesystem, PostgreSQL latency, polling intervals,
payload size, and recipient behavior. Repeat the measurement on the target
deployment before capacity planning.

## Local directory smoke test, 2026-12-14

Windows, Java 21, one packaged Community instance, isolated PostgreSQL 16 Alpine
in Docker, migration V16, one scheduler thread before the pool change, default polling and delivery limits (32 jobs, 1000 ms,
one worker). One directory source with archiving enabled and one directory
recipient. Input was 100 distinct files of 4096 bytes each.

All 100 were archived and delivered. SHA-256 sets matched. The interval from
the earliest job creation to the latest completion was 8.704 seconds. The
first and last completions were 5.115 seconds apart. This excludes the initial
wait for source discovery and stability. The October run used a different
environment and timing boundaries, so these numbers cannot establish a speedup.

## Two local replicas, 2026-12-14

Two Community JVMs on the same host used the same PostgreSQL database,
input, archive, storage and output directories. Both ran with the final
three-thread scheduler pool and one delivery worker per replica. The database
also served unrelated integration tests during part of this run.

For 1,000 additional distinct 4096-byte inputs, 1,000 jobs reached DELIVERED
in 61.611 seconds from the first job creation to the last completion. The
replicas completed 495 and 505 jobs. Every job took one attempt. All 1,000
archived inputs matched the output SHA-256 set. This checks shared work on
one host. It does not measure multi-host scaling or failover.

## Concurrent cleanup and recovery, 2026-12-14

A disposable Linux container held 100,000 empty synthetic managed files with
matching database paths and 256 unreferenced marker files, one per shard.
A separate directory source produced 200 small distinct messages. With the
scan-local file identity cache, all 256 markers were recorded (19.46 s
between first and last registration), and all 200 jobs completed (36.70 s
from earliest creation to last completion). Input and output SHA-256 sets
matched. The earlier run was stopped after 157 registrations, so there is
no complete baseline for a speed ratio. No expired deletion throughput was
measured. Expired candidates still require a fresh alias check under lock.

After stopping the writer, pg_dump/pg_restore and a storage copy into a new
container preserved 100,456 files. The restored API confirmed all 200 real
payload checksums and all 600 job transitions. Synthetic fixtures tested
directory scale only. This exercise excluded Enterprise, key recovery and
multi-host failover.
