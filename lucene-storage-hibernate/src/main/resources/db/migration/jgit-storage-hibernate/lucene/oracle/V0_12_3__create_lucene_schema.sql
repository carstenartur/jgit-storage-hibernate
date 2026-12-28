-- File names are encoded as ASCII. Keys preserve the original UTF-16 identity.
create table lhd_files (
    file_id varchar2(36 char) not null,
    ns_key varchar2(64 char) not null,
    name_key varchar2(64 char) not null,
    file_name varchar2(4000 char) not null,
    file_state varchar2(1 char) not null,
    file_size number(19,0) not null,
    block_size number(10,0) not null,
    pins number(10,0) not null,
    inline_data blob,
    constraint pk_lhd_files primary key (file_id),
    constraint uk_lhd_filename unique (ns_key, name_key)
);

-- Range reads use the leading file ID and the monotonically increasing block number.
create table lhd_blocks (
    file_id varchar2(36 char) not null,
    block_no number(19,0) not null,
    payload blob not null,
    constraint pk_lhd_blocks primary key (file_id, block_no),
    constraint fk_lhd_blocks_file foreign key (file_id)
        references lhd_files (file_id) on delete cascade
);

create table lhd_locks (
    lock_key varchar2(128 char) not null,
    owner_id varchar2(36 char) not null,
    constraint pk_lhd_locks primary key (lock_key)
);
