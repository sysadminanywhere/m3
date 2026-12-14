alter table community.orphan_candidate add column storage_path text;
alter table community.orphan_candidate add column size_bytes bigint;
create index message_record_checksum_idx on community.message_record(checksum);
create index message_record_received_idx on community.message_record(received_at desc, id desc);
