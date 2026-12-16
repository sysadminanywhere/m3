create table community.imap_cursor (
    source_id text not null,
    mailbox text not null,
    uid_validity bigint not null,
    last_uid bigint not null,
    primary key(source_id,mailbox,uid_validity)
);
