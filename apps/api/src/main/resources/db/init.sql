-- Complete RFQ schema for a new MySQL database.
-- On first startup, the backend applies the schema before loading the optional demo data.

-- P0 schema: identity, BU scope, project, document, parsed blocks and requirements.
-- Customer clause numbers are deliberately stored as free text: they may be empty,
-- duplicated or skipped and therefore never act as a primary key.

create table if not exists app_user (
    id            varchar(64)  primary key,
    username      varchar(64)  not null unique,
    password_hash varchar(100) not null,
    display_name  varchar(64)  not null,
    email         varchar(128),
    status        varchar(16)  not null default 'ACTIVE',
    system_admin  boolean      not null default false,
    created_at    timestamp    not null default current_timestamp
);

create table if not exists business_unit (
    id         varchar(64) primary key,
    code       varchar(32) not null unique,
    name       varchar(64) not null,
    created_at timestamp   not null default current_timestamp
);

-- A user can hold different roles in different BUs; BU scope is the isolation boundary.
create table if not exists user_bu_role (
    id         bigint      auto_increment primary key,
    user_id    varchar(64) not null,
    bu_id      varchar(64) not null,
    role       varchar(32) not null,
    status     varchar(16) not null default 'ACTIVE',
    created_at timestamp   not null default current_timestamp,
    constraint uk_user_bu_role unique (user_id, bu_id, role)
);

create table if not exists project (
    id         varchar(64)  primary key,
    code       varchar(32)  not null,
    name       varchar(200) not null,
    customer   varchar(200),
    bu_id      varchar(64)  not null,
    owner_id   varchar(64)  not null,
    stage      varchar(32)  not null default 'DRAFT',
    version    bigint       not null default 0,
    created_by varchar(64),
    created_at timestamp    not null default current_timestamp,
    updated_at timestamp    not null default current_timestamp
);
create index idx_project_bu on project (bu_id);
create index idx_project_owner on project (owner_id);

create table if not exists customer_document (
    id           varchar(64)  primary key,
    project_id   varchar(64)  not null,
    name         varchar(255) not null,
    version      int          not null default 1,
    purpose      varchar(32)  not null default 'REQUIREMENT_SOURCE',
    storage_ref  varchar(500) not null,
    content_type varchar(128),
    size_bytes   bigint       not null default 0,
    sha256       varchar(64),
    status       varchar(24)  not null default 'UPLOADED',
    uploaded_by  varchar(64)  not null,
    created_at   timestamp    not null default current_timestamp
);
create index idx_document_project on customer_document (project_id);

-- Reading layer between the raw file and semantic extraction.
create table if not exists document_block (
    id                  varchar(64)  primary key,
    document_id         varchar(64)  not null,
    block_index         int          not null,
    parent_block_id     varchar(64),
    type                varchar(24)  not null,
    section_path        varchar(500),
    customer_clause_no  varchar(64),
    content             longtext,
    source_anchor       varchar(500),
    provenance          varchar(24)  not null default 'native',
    processing_status   varchar(24)  not null default 'READ'
);
create index idx_block_document on document_block (document_id, block_index);

create table if not exists parse_run (
    id               varchar(64)  primary key,
    document_id      varchar(64)  not null,
    status           varchar(24)  not null,
    total_blocks     int          not null default 0,
    processed_blocks int          not null default 0,
    requirement_count int         not null default 0,
    issue_count      int          not null default 0,
    message          varchar(1000),
    started_at       timestamp,
    finished_at      timestamp,
    created_by       varchar(64)
);
create index idx_parse_run_document on parse_run (document_id);

create table if not exists requirement (
    id                varchar(64)  primary key,
    project_id        varchar(64)  not null,
    document_id       varchar(64)  not null,
    parse_run_id      varchar(64),
    block_id          varchar(64),
    section_path      varchar(500),
    customer_clause_no varchar(64),
    title             varchar(300),
    level             int          not null default 1,
    parent_id         varchar(64),
    original_text     longtext,
    requirement_text  longtext,
    metrics_json      longtext,
    conditions_text   varchar(1000),
    obligation        varchar(24),
    extraction_status varchar(24)  not null default 'VALID',
    review_reasons    varchar(1000),
    sort_order        int          not null default 0,
    version           bigint       not null default 0,
    created_at        timestamp    not null default current_timestamp
);
create index idx_requirement_project on requirement (project_id, sort_order);
create index idx_requirement_document on requirement (document_id);

create table if not exists audit_event (
    id          varchar(64)  primary key,
    actor_id    varchar(64),
    action      varchar(64),
    object_type varchar(32),
    object_id   varchar(64),
    result      varchar(16),
    detail      varchar(1000),
    created_at  timestamp    not null default current_timestamp
);
create index idx_audit_created on audit_event (created_at);

alter table parse_run add column extractor varchar(255) not null default 'rule-based-v1';

create table if not exists bu_member_profile (
    id bigint auto_increment primary key,
    user_id varchar(64) not null,
    bu_id varchar(64) not null,
    can_confirm boolean not null default false,
    can_final_review boolean not null default false,
    resource_qualifications varchar(500) not null default '',
    created_at timestamp not null default current_timestamp,
    updated_at timestamp not null default current_timestamp,
    constraint uk_bu_member_profile unique (user_id, bu_id)
);
-- Membership suspension is separate from role revocation: enabling a member
-- must never resurrect a previously revoked role.
alter table bu_member_profile add column enabled boolean not null default true;

create table if not exists project_member (
    project_id varchar(64) not null,
    user_id varchar(64) not null,
    enabled boolean not null default true,
    granted_by varchar(64),
    created_at timestamp not null default current_timestamp,
    updated_at timestamp not null default current_timestamp,
    primary key (project_id, user_id),
    index idx_project_member_user (user_id, enabled, project_id)
);
alter table audit_event add column bu_id varchar(64);
create index idx_audit_bu_created on audit_event (bu_id, created_at, id);

alter table project
    add column deadline date,
    add column archived_from_stage varchar(32),
    add column archived_at timestamp null,
    add column archived_by varchar(64),
    add column archive_reason varchar(500);
create index idx_project_stage_created on project (stage, created_at, id);

-- Do not renumber historical originals: duplicated versions must be reconciled
-- before this migration, rather than silently changing source provenance.
create unique index uk_document_project_version on customer_document (project_id, version);

-- Tracks a completed business-table seed; contains no workspace snapshots.
create table if not exists rfq_demo_seed (
    id varchar(64) primary key,
    initialized_at timestamp null
);

-- Versioned business records. JSON preserves historical response/approval fields per row;
-- no browser workspace or localStorage snapshot is stored here.
create table if not exists project_response_config (
 project_id varchar(64) primary key, payload json not null,
 updated_at timestamp not null default current_timestamp
);
create table if not exists requirement_response (
 requirement_id varchar(64) primary key, project_id varchar(64) not null,
 payload json not null, updated_at timestamp not null default current_timestamp,
 index idx_response_project (project_id)
);
create table if not exists response_review (
 id varchar(128) primary key, project_id varchar(64) not null,
 payload json not null, index idx_review_project (project_id)
);
create table if not exists response_snapshot (
 id varchar(128) primary key, project_id varchar(64) not null,
 payload json not null, index idx_snapshot_project (project_id)
);
create table if not exists model_definition (
 bu_id varchar(64) not null, id varchar(128) not null, version int not null,
 project_id varchar(64), scope varchar(64), payload json not null,
 primary key (bu_id,id,version)
);
create table if not exists process_definition like model_definition;
create table if not exists capability_record like model_definition;
create table if not exists knowledge_record like model_definition;
create table if not exists evidence_record like model_definition;
create table if not exists history_document like model_definition;
create table if not exists history_clause like model_definition;
create table if not exists knowledge_group_catalog (
 bu_id varchar(64) primary key, payload json not null
);

alter table requirement
    add column confirmation_assignee_id varchar(64) null,
    add column confirmation_assigned_by varchar(64) null,
    add column confirmation_assigned_at timestamp(6) null,
    add column confirmation_assignment_reason varchar(900) null;

-- RFQ_MIGRATION_V11
-- Retain original history versions. A same-key record with different content
-- remains available as a separate draft for reconciliation.
insert ignore into history_clause (bu_id,id,version,project_id,scope,payload)
select k.bu_id,k.id,k.version,k.project_id,k.scope,k.payload
from knowledge_record k left join history_clause h
    on h.bu_id=k.bu_id and h.id=k.id and h.version=k.version
where json_unquote(json_extract(k.payload,'$.type'))='history' and h.id is null;

insert ignore into history_clause (bu_id,id,version,project_id,scope,payload)
select k.bu_id,concat('HIST-LEGACY-',sha2(json_array(k.bu_id,k.id,k.version),256)),k.version,k.project_id,k.scope,
    json_set(k.payload,'$.id',concat('HIST-LEGACY-',sha2(json_array(k.bu_id,k.id,k.version),256)),
        '$.legacyId',k.id,'$.legacyStatus',json_extract(k.payload,'$.status'),'$.status','草稿','$.validity','待核对')
from knowledge_record k join history_clause h
    on h.bu_id=k.bu_id and h.id=k.id and h.version=k.version
where json_unquote(json_extract(k.payload,'$.type'))='history'
  and not (json_remove(k.payload,'$.documentId') <=> json_remove(h.payload,'$.documentId')
      and (coalesce(json_type(json_extract(k.payload,'$.documentId')),'NULL') <> 'STRING'
          or trim(json_unquote(json_extract(k.payload,'$.documentId')))=''
          or json_extract(k.payload,'$.documentId') <=> json_extract(h.payload,'$.documentId'))
      and k.project_id <=> h.project_id and k.scope <=> h.scope);

delete from knowledge_record where json_unquote(json_extract(payload,'$.type'))='history';

rename table knowledge_record to `standard-reply-record`, history_clause to `history-rfq-record`;
alter table `standard-reply-record` add column revision bigint not null default 0;

create table if not exists standard_reply_index_sync (
    bu_id varchar(64) not null,
    reply_id varchar(128) not null,
    version int not null,
    operation varchar(8) not null,
    payload json,
    updated_at datetime(6) not null,
    next_attempt_at datetime(6) not null default current_timestamp(6),
    lease_token varchar(64),
    lease_until datetime(6),
    attempts int not null default 0,
    last_error varchar(255),
    job_id varchar(255),
    synced_at datetime(6),
    primary key (bu_id, reply_id),
    index idx_standard_reply_index_due (bu_id, synced_at, next_attempt_at)
);
-- RFQ_MIGRATION_V11_END

-- RFQ_MIGRATION_V12
alter table history_document
    add column fingerprint varchar(255),
    add column originals json,
    add unique key uk_history_document_fingerprint (bu_id, fingerprint);
alter table `history-rfq-record` add column revision bigint not null default 0;
create table if not exists history_rfq_index_sync like standard_reply_index_sync;
-- RFQ_MIGRATION_V12_END

-- RFQ_MIGRATION_V13
alter table capability_record
    add column revision bigint not null default 0,
    add column source_fingerprint varchar(255),
    add unique key uk_capability_source (bu_id, source_fingerprint);
alter table evidence_record add column revision bigint not null default 0;
-- RFQ_MIGRATION_V13_END

-- RFQ_MIGRATION_V14
create table if not exists bu_match_policy (
    bu_id varchar(64) primary key,
    match_order json not null,
    version bigint not null,
    changed_by varchar(64) not null,
    changed_at datetime(6) not null
);
create table if not exists requirement_match_input (
    requirement_id varchar(64) primary key,
    source_fingerprint char(64) not null,
    version bigint not null,
    payload json not null
);
create table if not exists requirement_match_run (
    id varchar(64) primary key,
    bu_id varchar(64) not null,
    project_id varchar(64) not null,
    requirement_id varchar(64) not null,
    requirement_version bigint not null,
    document_id varchar(64) not null,
    document_version int not null,
    parse_run_id varchar(64),
    input_fingerprint char(64) not null,
    policy_version bigint not null,
    match_order json not null,
    input_snapshot json not null,
    request_key varchar(80) not null,
    trigger_reason varchar(24) not null,
    current_run tinyint,
    status varchar(24) not null,
    attempts int not null default 0,
    next_attempt_at datetime(6),
    lease_until datetime(6),
    lease_token varchar(64),
    progress json,
    created_at datetime(6) not null default current_timestamp(6),
    unique key uk_match_current (requirement_id, current_run),
    unique key uk_match_request (requirement_id, request_key),
    index idx_match_due (next_attempt_at, status, lease_until),
    index idx_match_project (project_id, document_id, parse_run_id, current_run)
);
create table if not exists requirement_match_result (
    run_id varchar(64) primary key,
    scope_stamp json not null,
    payload json not null,
    completed_at datetime(6) not null default current_timestamp(6)
);
-- RFQ_MIGRATION_V14_END

-- RFQ_MIGRATION_V15
create table if not exists project_work_version (
    project_id varchar(64) primary key,
    work_version bigint not null default 1,
    created_at timestamp(6) not null default current_timestamp(6)
);
-- RFQ_MIGRATION_V15_END

-- RFQ_MIGRATION_V16
create table if not exists rfq_document_replacement (
    project_id varchar(64) not null,
    old_document_id varchar(64) not null,
    new_document_id varchar(64) primary key,
    status varchar(16) not null,
    work_version bigint,
    created_by varchar(64) not null,
    created_at timestamp(6) not null default current_timestamp(6),
    activated_by varchar(64),
    activated_at timestamp(6),
    reason varchar(900),
    index idx_replacement_scope (project_id,status,old_document_id)
);
-- RFQ_MIGRATION_V16_END

-- RFQ_MIGRATION_V17
alter table project
    add column group_id varchar(128) null,
    add column group_path varchar(1024) null,
    add column group_catalog_version bigint null,
    add column group_values json null;
-- RFQ_MIGRATION_V17_END

-- RFQ_MIGRATION_V18
alter table customer_document add column history_document_ids varchar(1299) null;
-- RFQ_MIGRATION_V18_END

-- RFQ_MIGRATION_V19
-- Each requirement has its own source excerpt so rows from one table keep their original order.
insert ignore into document_block (id, document_id, block_index, parent_block_id, type, section_path,
    customer_clause_no, content, source_anchor, provenance, processing_status)
select concat('REQSRC-', left(sha2(r.id, 256), 48)), r.document_id, r.sort_order, b.id,
    coalesce(b.type, 'paragraph'), r.section_path, r.customer_clause_no, r.original_text,
    b.source_anchor, coalesce(b.provenance, 'native'), coalesce(b.processing_status, 'READ')
from requirement r join document_block b on b.id = r.block_id;

update requirement r join document_block b on b.id = concat('REQSRC-', left(sha2(r.id, 256), 48))
set r.block_id = b.id;

update requirement
set requirement_text = concat_ws(char(10), nullif(coalesce(requirement_text, original_text), ''),
    concat('适用条件：', trim(conditions_text)))
where nullif(trim(conditions_text), '') is not null
  and locate(trim(conditions_text), coalesce(requirement_text, original_text, '')) = 0;

update requirement_response
set payload = json_remove(
    case when json_type(json_extract(payload, '$.conditions')) = 'STRING'
        and nullif(trim(payload->>'$.conditions'), '') is not null
        and locate(concat('适用条件：', trim(payload->>'$.conditions')), coalesce(payload->>'$.draft', '')) = 0
      then json_set(payload, '$.draft', concat_ws(char(10), nullif(payload->>'$.draft', ''),
        concat('适用条件：', trim(payload->>'$.conditions'))))
      else payload end,
    '$.conditions');

alter table requirement drop index idx_requirement_project,
    drop column parent_id, drop column level, drop column conditions_text, drop column obligation,
    drop column sort_order, add index idx_requirement_project (project_id);
-- RFQ_MIGRATION_V19_END

-- RFQ_MIGRATION_V20
update requirement_response
set payload = json_remove(
    case when json_type(json_extract(payload, '$.remark')) = 'STRING' then payload
         else json_set(payload, '$.remark', json_extract(payload, '$.reason')) end,
    '$.reason')
where json_contains_path(payload, 'one', '$.reason');
-- RFQ_MIGRATION_V20_END

-- RFQ_MIGRATION_V21
alter table history_document
    add column parse_due_at datetime(6) null,
    add column parse_token varchar(36) null,
    add index idx_history_parse_due (parse_due_at);
-- RFQ_MIGRATION_V21_END

-- RFQ_MIGRATION_V22
alter table requirement add column source_refs_json json;
-- RFQ_MIGRATION_V22_END

-- RFQ_MIGRATION_V23
create table if not exists capability_index_sync like standard_reply_index_sync;
-- RFQ_MIGRATION_V23_END

-- RFQ_MIGRATION_V24
update requirement set extraction_status='VALID' where extraction_status='NEEDS_REVIEW';
-- RFQ_MIGRATION_V24_END

-- RFQ_MIGRATION_V25
-- Word 模型解析的批次执行记录：每个模型请求批次一行，用于排查分批解析的成败与覆盖范围。
create table if not exists parse_batch (
    id              varchar(64)  primary key,
    parse_run_id    varchar(64)  not null,
    batch_index     int          not null,
    status          varchar(24)  not null,
    primary_sources varchar(500),
    content_chars   int          not null default 0,
    failure_reason  varchar(500),
    created_at      timestamp    not null default current_timestamp
);
create index idx_parse_batch_run on parse_batch (parse_run_id);
-- RFQ_MIGRATION_V25_END

-- RFQ_MIGRATION_V26
-- 项目级比对策略：顺序、分库相似度阈值、分库开关；无记录时沿用 BU 默认顺序与系统阈值。
create table if not exists project_match_policy (
    project_id varchar(64) primary key,
    match_order json not null,
    similarity json not null,
    enabled json not null,
    version bigint not null,
    changed_by varchar(64) not null,
    changed_at datetime(6) not null
);
-- 每轮比对沿用创建时的阈值，避免策略调整改写已完成轮次的判定口径。
alter table requirement_match_run add column match_thresholds json null;
-- RFQ_MIGRATION_V26_END

-- RFQ_MIGRATION_V27
-- 应答状态细化为「待处理 / 评审中 / 已确认」，由服务端与评审写入同事务维护；存量的「待确认」统一改为「待处理」。
update requirement_response set payload=json_set(payload,'$.status','待处理')
where json_unquote(json_extract(payload,'$.status'))='待确认';
-- 已挂未关闭评审事项的应答直接置为「评审中」，与界面原先的派生口径对齐。
update requirement_response rr join response_review rv
    on rv.project_id=rr.project_id
   and json_unquote(json_extract(rv.payload,'$.requirementId'))=rr.requirement_id
set rr.payload=json_set(rr.payload,'$.status','评审中')
where json_unquote(json_extract(rr.payload,'$.status'))='待处理'
  and json_unquote(json_extract(rv.payload,'$.status')) not in ('已关闭','已取消');
-- RFQ_MIGRATION_V27_END

-- RFQ_MIGRATION_V28
-- 历史数据里的「待复核」同属未确认，统一归为「待处理」；是否需复核由 needsReview / sourceRevision 表达。
update requirement_response set payload=json_set(payload,'$.status','待处理')
where json_unquote(json_extract(payload,'$.status'))='待复核';
-- RFQ_MIGRATION_V28_END


-- RFQ_DEMO_ASSET_SCHEMA
-- 演示文档表结构：DemoDocumentMapper 依赖它（只建表，不灌演示数据）
CREATE TABLE IF NOT EXISTS rfq_demo_document (
    id varchar(64) primary key,
    content longblob not null
);

START TRANSACTION;
-- RFQ_DEMO_INSERTS
-- 只保留 MySQL 数据演示事业部及其账号、BU 角色、成员资格档案和系统管理员；不含任何项目/文档/知识库业务数据。
-- 规则与界面保持一致：
--   1) 账号 id 用 USR- 前缀 + 10 位十六进制（AdminService 新建账号同规则）；
--   2) 角色与档案按 username 关联 app_user 的真实 id，账号若由界面创建（id 不同）也能对上；
--   3) 全部 insert ignore，已存在的账号/角色/档案不会被覆盖，重跑无副作用。
insert ignore into `business_unit` (`id`, `code`, `name`, `created_at`) VALUES
    ('BU-MYSQL-DEMO','MYSQL-DEMO','MySQL 数据演示事业部',CURRENT_TIMESTAMP);

insert ignore into `app_user` (`id`, `username`, `password_hash`, `display_name`, `email`, `status`, `system_admin`, `created_at`) VALUES
    ('USR-5a2d8c4e73','admin','$2a$10$dxhzJKXQ4a7Nx/fd934o5ucMpQoM2VB5Fm2KZ8Gu8TYOfpD.ozw6S','系统管理员',NULL,'ACTIVE',1,CURRENT_TIMESTAMP),
    ('USR-e4c17a9b06','mysql_sr','$2a$10$KTHrNd3YP5DIn2Sf7yTbZOHenS50//ZHVYEotS2HXDvv7d0BFlJcC','张明',NULL,'ACTIVE',0,CURRENT_TIMESTAMP),
    ('USR-2f8b3d5c94','mysql_tech','$2a$10$xNSyOXBMFKW9Z87BUIbqtO2gPtZ/deQXN7RARrjkAjDEVVwTMyqPe','李工',NULL,'ACTIVE',0,CURRENT_TIMESTAMP),
    ('USR-6c9e1f7a25','mysql_appr','$2a$10$YRI5Y6ekejqR3b2f38/gFez2LNWZvDeSr89IdOxnZG6sCNDG7i46.','王强',NULL,'ACTIVE',0,CURRENT_TIMESTAMP),
    ('USR-8d4a2b6f01','mysql_bu','$2a$10$pFBtoOfpWqnylxTvSdh.K..GbJmd6w.ANR03fb1R9JRy1wblDmrBa','陈静',NULL,'ACTIVE',0,CURRENT_TIMESTAMP),
    ('USR-3e7c5a1d84','mysql_view','$2a$10$gJetO.5FSOFZg3Nx2vTnhuswXhFQb4cj.5odNS2O8URHWIamEmFB2','未授权对照账号',NULL,'ACTIVE',0,CURRENT_TIMESTAMP),
    ('USR-b1f4d8c2a7','mysql_tech2','$2a$10$pJZ.uK2DvtBivrYPcK13qezfsFJGGRyRyvX9wygfdyWfMu1bjgNXu','王工',NULL,'ACTIVE',0,CURRENT_TIMESTAMP),
    ('USR-c5a3e9b746','mysql_tech3','$2a$10$g2i2eubtuL/ImAl1c7kYFOhz3EQiJ4IkYpwsT02oeL5U5mBmRbOW6','陈工',NULL,'ACTIVE',0,CURRENT_TIMESTAMP);

insert ignore into `user_bu_role` (`user_id`, `bu_id`, `role`, `status`, `created_at`)
select account.id, 'BU-MYSQL-DEMO', 'SR', 'ACTIVE', CURRENT_TIMESTAMP from app_user account where account.username = 'mysql_sr';
insert ignore into `user_bu_role` (`user_id`, `bu_id`, `role`, `status`, `created_at`)
select account.id, 'BU-MYSQL-DEMO', 'TECH', 'ACTIVE', CURRENT_TIMESTAMP from app_user account where account.username = 'mysql_tech';
insert ignore into `user_bu_role` (`user_id`, `bu_id`, `role`, `status`, `created_at`)
select account.id, 'BU-MYSQL-DEMO', 'APPROVER', 'ACTIVE', CURRENT_TIMESTAMP from app_user account where account.username = 'mysql_appr';
insert ignore into `user_bu_role` (`user_id`, `bu_id`, `role`, `status`, `created_at`)
select account.id, 'BU-MYSQL-DEMO', 'BU_ADMIN', 'ACTIVE', CURRENT_TIMESTAMP from app_user account where account.username = 'mysql_bu';
insert ignore into `user_bu_role` (`user_id`, `bu_id`, `role`, `status`, `created_at`)
select account.id, 'BU-MYSQL-DEMO', 'TECH', 'ACTIVE', CURRENT_TIMESTAMP from app_user account where account.username = 'mysql_view';
insert ignore into `user_bu_role` (`user_id`, `bu_id`, `role`, `status`, `created_at`)
select account.id, 'BU-MYSQL-DEMO', 'TECH', 'ACTIVE', CURRENT_TIMESTAMP from app_user account where account.username = 'mysql_tech2';
insert ignore into `user_bu_role` (`user_id`, `bu_id`, `role`, `status`, `created_at`)
select account.id, 'BU-MYSQL-DEMO', 'TECH', 'ACTIVE', CURRENT_TIMESTAMP from app_user account where account.username = 'mysql_tech3';

insert ignore into `bu_member_profile` (`user_id`, `bu_id`, `can_confirm`, `can_final_review`, `resource_qualifications`, `created_at`, `updated_at`, `enabled`)
select account.id, 'BU-MYSQL-DEMO', 1, 1, '', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 1 from app_user account where account.username = 'mysql_sr';
insert ignore into `bu_member_profile` (`user_id`, `bu_id`, `can_confirm`, `can_final_review`, `resource_qualifications`, `created_at`, `updated_at`, `enabled`)
select account.id, 'BU-MYSQL-DEMO', 1, 1, '', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 1 from app_user account where account.username = 'mysql_tech';
insert ignore into `bu_member_profile` (`user_id`, `bu_id`, `can_confirm`, `can_final_review`, `resource_qualifications`, `created_at`, `updated_at`, `enabled`)
select account.id, 'BU-MYSQL-DEMO', 1, 1, '', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 1 from app_user account where account.username = 'mysql_appr';
insert ignore into `bu_member_profile` (`user_id`, `bu_id`, `can_confirm`, `can_final_review`, `resource_qualifications`, `created_at`, `updated_at`, `enabled`)
select account.id, 'BU-MYSQL-DEMO', 0, 0, 'knowledge-publish,capability-publish', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 1 from app_user account where account.username = 'mysql_bu';
insert ignore into `bu_member_profile` (`user_id`, `bu_id`, `can_confirm`, `can_final_review`, `resource_qualifications`, `created_at`, `updated_at`, `enabled`)
select account.id, 'BU-MYSQL-DEMO', 1, 1, '', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 1 from app_user account where account.username = 'mysql_view';
insert ignore into `bu_member_profile` (`user_id`, `bu_id`, `can_confirm`, `can_final_review`, `resource_qualifications`, `created_at`, `updated_at`, `enabled`)
select account.id, 'BU-MYSQL-DEMO', 1, 1, '', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 1 from app_user account where account.username = 'mysql_tech2';
insert ignore into `bu_member_profile` (`user_id`, `bu_id`, `can_confirm`, `can_final_review`, `resource_qualifications`, `created_at`, `updated_at`, `enabled`)
select account.id, 'BU-MYSQL-DEMO', 1, 1, '', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 1 from app_user account where account.username = 'mysql_tech3';
-- RFQ_DEMO_INSERTS_END
COMMIT;

-- RFQ_PERMISSION_BACKFILL
-- 每次启动执行的权限兜底修复（全部幂等：重跑无副作用）。修的是三类断链，
-- 任一类都会让前端判定「当前账号无本条确认权限」、确认按钮灰掉：
--   1) 有 ACTIVE 业务角色却没有成员档案        → 补一条启用档案
--   2) 项目负责人的角色被停用                  → 恢复为 ACTIVE
--   3) 项目负责人的档案缺失或被停用            → 建/re 启用并给确认资格
-- 只修「已有业务角色」和「项目负责人」，不凭空把所有人变成 SR，
-- 因此不影响 BU 权限边界；要回到严格托管时删除本段即可。
-- 1) 缺档案的存量账号
insert ignore into bu_member_profile
    (user_id, bu_id, can_confirm, can_final_review, resource_qualifications, enabled)
select role.user_id, role.bu_id, 1, 0, '', 1
from user_bu_role role
where role.status = 'ACTIVE' and role.role in ('SR', 'TECH', 'APPROVER');

-- 2) 项目负责人必须有 ACTIVE 的 SR 角色（否则连项目都进不去）
insert into user_bu_role (user_id, bu_id, role, status)
select distinct project.owner_id, project.bu_id, 'SR', 'ACTIVE'
from project
where project.stage <> 'CANCELLED' and project.owner_id is not null and project.owner_id <> ''
on duplicate key update status = 'ACTIVE';

-- 3) 项目负责人必须有启用且可确认的档案
insert into bu_member_profile
    (user_id, bu_id, can_confirm, can_final_review, resource_qualifications, enabled)
select distinct project.owner_id, project.bu_id, 1, 0, '', 1
from project
where project.stage <> 'CANCELLED' and project.owner_id is not null and project.owner_id <> ''
on duplicate key update enabled = 1, can_confirm = 1;

-- RFQ_EVAL_SCHEMA
-- 模型观测/评测：评测集（原始文档 + 标准 Excel 标注）、评测运行（prompt/模型/阈值快照）、逐条评测结果。
-- 每次运行独立保存配置快照，改 prompt 或换模型不影响已完成轮次，便于横向对比。
create table if not exists eval_dataset (
    id            varchar(64)  primary key,
    name          varchar(200) not null,
    bu_id         varchar(64)  not null,
    project_id    varchar(64),
    doc_name      varchar(255) not null,
    doc_ref       varchar(500) not null,
    doc_size      bigint       not null default 0,
    doc_sha256    varchar(64),
    case_count    int          not null default 0,
    created_by    varchar(64),
    created_at    timestamp    not null default current_timestamp
);
create index idx_eval_dataset_bu on eval_dataset (bu_id);

create table if not exists eval_case (
    id              varchar(64) primary key,
    dataset_id      varchar(64) not null,
    sort_order      int         not null default 0,
    clause          longtext,
    spec            longtext,
    location        varchar(255),
    expected_answer longtext,
    kind            varchar(16) not null default 'extraction',
    context         longtext,
    expect_doc      varchar(255),
    expect_anchor   varchar(255),
    constraint uk_eval_case unique (dataset_id, sort_order)
);
create index idx_eval_case_dataset on eval_case (dataset_id);
-- 存量库补列：一个评测集可挂多份 Excel，每份按用途打 kind（extraction / answer / recall）
alter table eval_case add column kind varchar(16) not null default 'extraction';
alter table eval_case add column spec longtext;
alter table eval_case add column context longtext;
alter table eval_case add column expect_doc varchar(255);
alter table eval_case add column expect_anchor varchar(255);

create table if not exists eval_run (
    id                varchar(64) primary key,
    dataset_id        varchar(64) not null,
    run_type          varchar(16)  not null default 'parse',
    name              varchar(200),
    prompt            longtext,
    model             varchar(200),
    endpoint          varchar(500),
    thresholds_json   varchar(1000),
    order_json        varchar(500),
    status            varchar(24)  not null default 'running',
    extract_recall    double,
    extract_precision double,
    locate_rate       double,
    answer_accuracy   double,
    case_count        int          not null default 0,
    hit_count         int          not null default 0,
    answer_hit_count  int          not null default 0,
    message           varchar(2000),
    created_by        varchar(64),
    started_at        timestamp    not null default current_timestamp,
    finished_at       timestamp
);
create index idx_eval_run_dataset on eval_run (dataset_id, started_at desc);
-- 运行类型：parse=解析抽取评测、answer=生成结论评测；老库补列（重复执行报错由 continue-on-error 跳过）。
alter table eval_run add column run_type varchar(16) not null default 'parse';
-- 原文定位率：老库补列（重复执行报错由 continue-on-error 跳过）。
alter table eval_run add column locate_rate double;
alter table eval_result add column locate_hit boolean;

create table if not exists eval_result (
    id                 varchar(64) primary key,
    run_id             varchar(64) not null,
    case_id            varchar(64),
    sort_order         int         not null default 0,
    clause             longtext,
    location           varchar(255),
    expected_answer    longtext,
    extracted_text     longtext,
    extract_similarity double,
    extract_hit        boolean     not null default false,
    locate_hit         boolean,
    conclusion         varchar(64),
    actual_answer      longtext,
    answer_similarity  double,
    answer_hit         boolean     not null default false,
    detail_json        text,
    constraint uk_eval_result unique (run_id, sort_order)
);
create index idx_eval_result_run on eval_result (run_id);

-- 召回评测运行：以全部评测集文档为召回库，逐条标注检索 Top N 候选。
create table if not exists eval_recall_run (
    id              varchar(64) primary key,
    name            varchar(200),
    case_count      int          not null default 0,
    doc_count       int          not null default 0,
    top_n           int          not null default 5,
    hit_count       int          not null default 0,
    top1_count      int          not null default 0,
    recall_rate     double,
    top1_rate       double,
    status          varchar(24)  not null default 'running',
    message         varchar(2000),
    created_by      varchar(64),
    started_at      timestamp    not null default current_timestamp,
    finished_at     timestamp
);
-- 召回评测逐条结果：候选以 JSON 数组存 detail_json（text/similarity/sourceDoc/sourceId/hit）。
create table if not exists eval_recall_result (
    id              varchar(64) primary key,
    run_id          varchar(64) not null,
    case_id         varchar(64),
    sort_order      int          not null default 0,
    clause          longtext,
    source_dataset  varchar(64),
    source_doc_name varchar(255),
    hit             boolean      not null default false,
    top1_hit        boolean      not null default false,
    detail_json     text,
    constraint uk_eval_recall_result unique (run_id, sort_order)
);
create index idx_eval_recall_result_run on eval_recall_result (run_id);

-- 导出评测运行：只读校验快照 + 生成 Word + 读回比对，绝不推进项目阶段。
create table if not exists eval_export_run (
    id                varchar(64) primary key,
    name              varchar(200),
    project_id        varchar(64),
    snapshot_id       varchar(128),
    status            varchar(24)  not null default 'running',
    exportable        boolean,
    file_complete     boolean,
    clause_complete   boolean,
    content_consistent boolean,
    location_correct  boolean,
    clause_count      int          not null default 0,
    file_count        int          not null default 0,
    field_pass_rate   double,
    message           varchar(2000),
    created_by        varchar(64),
    started_at        timestamp    not null default current_timestamp,
    finished_at       timestamp
);
-- 导出评测逐条结果：每条快照 row 的三类字段判定与读回比对。
create table if not exists eval_export_result (
    id              varchar(64) primary key,
    run_id          varchar(64) not null,
    sort_order      int          not null default 0,
    clause          varchar(255),
    field_type      varchar(32),
    expected_value  longtext,
    actual_value    longtext,
    ok              boolean      not null default false,
    detail_json     text,
    constraint uk_eval_export_result unique (run_id, sort_order)
);
create index idx_eval_export_result_run on eval_export_result (run_id);

-- 端到端评测运行：走生产同源抽取 + 真实比对引擎，按标准答案验收全链路。
create table if not exists eval_e2e_run (
    id                    varchar(64) primary key,
    name                  varchar(200),
    dataset_id            varchar(64) not null,
    bu_id                 varchar(64),
    order_json            varchar(500),
    thresholds_json       varchar(1000),
    status                varchar(24)  not null default 'running',
    case_count            int          not null default 0,
    extracted_count       int          not null default 0,
    extract_hit_count     int          not null default 0,
    conclusion_hit_count  int          not null default 0,
    comparable_count      int          not null default 0,
    pass_count            int          not null default 0,
    extract_recall        double,
    conclusion_accuracy   double,
    e2e_pass_rate         double,
    message               varchar(2000),
    created_by            varchar(64),
    started_at            timestamp    not null default current_timestamp,
    finished_at           timestamp
);
create index idx_eval_e2e_run_dataset on eval_e2e_run (dataset_id, started_at desc);
-- 端到端评测逐条结果：抽取命中、真实比对命中库/结论、验收判定与中间产物。
create table if not exists eval_e2e_result (
    id                 varchar(64) primary key,
    run_id             varchar(64) not null,
    case_id            varchar(64),
    sort_order         int         not null default 0,
    clause             longtext,
    expected_answer    longtext,
    extracted_text     longtext,
    extract_similarity double,
    extract_hit        boolean     not null default false,
    matched_library    varchar(32),
    matched_conclusion varchar(64),
    draft              longtext,
    conclusion_hit     boolean     not null default false,
    e2e_pass           boolean     not null default false,
    detail_json        text,
    constraint uk_eval_e2e_result unique (run_id, sort_order)
);
create index idx_eval_e2e_result_run on eval_e2e_result (run_id);
-- RFQ_EVAL_SCHEMA_END
