-- File names are encoded as ASCII. Keys preserve the original UTF-16 identity.
create table lhd_files (
    file_id varchar(36) not null,
    ns_key varchar(64) not null,
    name_key varchar(64) not null,
    file_name varchar(4000) not null,
    file_state varchar(1) not null,
    file_size bigint not null,
    block_size integer not null,
    pins integer not null,
    inline_data varbinary(max) null,
    constraint pk_lhd_files primary key (file_id),
    constraint uk_lhd_filename unique (ns_key, name_key)
);

-- Range reads use the leading file ID and the monotonically increasing block number.
create table lhd_blocks (
    file_id varchar(36) not null,
    block_no bigint not null,
    payload varbinary(max) not null,
    constraint pk_lhd_blocks primary key (file_id, block_no),
    constraint fk_lhd_blocks_file foreign key (file_id)
        references lhd_files (file_id) on delete cascade
);

create table lhd_locks (
    lock_key varchar(128) not null,
    owner_id varchar(36) not null,
    constraint pk_lhd_locks primary key (lock_key)
);
