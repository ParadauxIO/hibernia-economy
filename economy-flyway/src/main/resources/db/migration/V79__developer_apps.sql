-- PAR-659: developer apps, customer grants and the API activity record.
-- Schema, permissions and flag registration only. See wiki/developer-apps.md.
--
-- Both flags are registered disabled, so applying this changes no behaviour:
--   treasury.api_activity_log  the REST API records payments and changes in api_activity;
--   treasury.developer_apps    the feature is open to every player. While it is off only
--                              players holding apps.preview can use it.
-- apps.preview is seeded here, with the tables, so a player who holds it proves the
-- tables exist.
--
-- History tables (api_activity, api_address_usage, developer_app_grant) hold no foreign
-- key to accounts, firms or api_keys: a record must outlive what it describes.
-- IF NOT EXISTS and INSERT IGNORE keep a retry after a partial failure safe.

ALTER TABLE api_keys ADD COLUMN IF NOT EXISTS label VARCHAR(64) NULL COMMENT 'name the owner gave the key';

CREATE TABLE IF NOT EXISTS developer_app (
    app_id               BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    public_id            CHAR(36)        NOT NULL COMMENT 'UUID used in links and by the developer',
    owner_firm_id        INT             NULL COMMENT 'NULL when the responsible player owns the app',
    responsible_uuid_bin BINARY(16)      NOT NULL,
    status               ENUM('ACTIVE','SUSPENDED','DELETED') NOT NULL DEFAULT 'ACTIVE',
    status_reason        VARCHAR(500)    NULL,
    live_version_id      BIGINT UNSIGNED NULL COMMENT 'approved version; NULL until first approval',
    address_exempt_reason VARCHAR(500)   NULL COMMENT 'set when staff allow spending from undeclared addresses',
    address_exempt_by    BINARY(16)      NULL,
    address_exempt_at    DATETIME(3)     NULL,
    created_at           DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (app_id),
    UNIQUE KEY uq_app_public (public_id),
    KEY idx_app_responsible (responsible_uuid_bin),
    KEY idx_app_firm (owner_firm_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- What staff review. The approved version stays in force while a newer one is pending.
CREATE TABLE IF NOT EXISTS developer_app_version (
    version_id      BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    app_id          BIGINT UNSIGNED NOT NULL,
    state           ENUM('DRAFT','SUBMITTED','CHANGES_REQUESTED','APPROVED','REJECTED','SUPERSEDED') NOT NULL DEFAULT 'DRAFT',
    name            VARCHAR(64)     NOT NULL,
    description     VARCHAR(1000)   NOT NULL,
    permissions     VARCHAR(255)    NOT NULL COMMENT 'comma-separated: balance.read,transactions.read,payments.create',
    permission_reason VARCHAR(1000) NOT NULL,
    return_url      VARCHAR(2048)   NULL,
    website_url     VARCHAR(2048)   NULL,
    discord_url     VARCHAR(2048)   NULL,
    source_url      VARCHAR(2048)   NULL,
    support_contact VARCHAR(255)    NOT NULL,
    discord_handle  VARCHAR(64)     NOT NULL,
    backup_contact  VARCHAR(255)    NOT NULL,
    hosting_provider VARCHAR(128)   NOT NULL,
    terms_version   INT UNSIGNED    NULL,
    submitted_at    DATETIME(3)     NULL,
    reviewed_by     BINARY(16)      NULL,
    reviewed_at     DATETIME(3)     NULL,
    review_note     VARCHAR(1000)   NULL COMMENT 'shown to the developer',
    created_at      DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (version_id),
    KEY idx_version_app (app_id, version_id),
    KEY idx_version_state (state, submitted_at),
    CONSTRAINT fk_version_app FOREIGN KEY (app_id) REFERENCES developer_app(app_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS developer_terms_acceptance (
    acceptance_id   BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    player_uuid_bin BINARY(16)      NOT NULL,
    app_id          BIGINT UNSIGNED NOT NULL,
    terms_version   INT UNSIGNED    NOT NULL,
    source_ip       VARCHAR(45)     NULL,
    accepted_at     DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (acceptance_id),
    KEY idx_terms_player (player_uuid_bin, terms_version),
    KEY idx_terms_app (app_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS developer_app_credential (
    credential_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    app_id        BIGINT UNSIGNED NOT NULL,
    secret_hash   BINARY(32)      NOT NULL COMMENT 'SHA-256 of a 256-bit random secret',
    created_by    BINARY(16)      NOT NULL,
    created_at    DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    revoked_at    DATETIME(3)     NULL,
    PRIMARY KEY (credential_id),
    KEY idx_credential_app (app_id),
    CONSTRAINT fk_credential_app FOREIGN KEY (app_id) REFERENCES developer_app(app_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS developer_app_address (
    address_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    app_id     BIGINT UNSIGNED NOT NULL,
    cidr       VARCHAR(49)     NOT NULL COMMENT 'canonical network address and prefix',
    label      VARCHAR(64)     NULL,
    added_by   BINARY(16)      NOT NULL,
    added_at   DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    removed_by BINARY(16)      NULL,
    removed_at DATETIME(3)     NULL,
    PRIMARY KEY (address_id),
    KEY idx_address_app (app_id, removed_at),
    CONSTRAINT fk_address_app FOREIGN KEY (app_id) REFERENCES developer_app(app_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS developer_app_domain (
    app_id      BIGINT UNSIGNED NOT NULL,
    host        VARCHAR(253)    NOT NULL,
    code        CHAR(43)        NOT NULL,
    verified_at DATETIME(3)     NULL,
    PRIMARY KEY (app_id, host),
    CONSTRAINT fk_domain_app FOREIGN KEY (app_id) REFERENCES developer_app(app_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Single-use customer links. The reusable link is the app's public_id and has no row.
CREATE TABLE IF NOT EXISTS developer_app_link (
    link_id      BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    app_id       BIGINT UNSIGNED NOT NULL,
    token_hash   BINARY(32)      NOT NULL,
    customer_ref VARCHAR(128)    NOT NULL,
    created_at   DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    expires_at   DATETIME(3)     NOT NULL,
    used_at      DATETIME(3)     NULL,
    PRIMARY KEY (link_id),
    UNIQUE KEY uq_link_token (token_hash),
    KEY idx_link_app (app_id, link_id),
    CONSTRAINT fk_link_app FOREIGN KEY (app_id) REFERENCES developer_app(app_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS developer_app_grant (
    grant_id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    public_id         CHAR(36)        NOT NULL COMMENT 'UUID the app names on each request',
    app_id            BIGINT UNSIGNED NOT NULL,
    account_id        INT UNSIGNED    NOT NULL,
    firm_id           INT             NULL COMMENT 'set when the account belongs to a firm',
    approver_uuid_bin BINARY(16)      NOT NULL,
    permissions       VARCHAR(255)    NOT NULL,
    payment_limit     DECIMAL(19,2)   NULL,
    daily_limit       DECIMAL(19,2)   NULL,
    spent_day         DATE            NULL COMMENT 'UTC',
    spent             DECIMAL(32,2)   NOT NULL DEFAULT 0,
    status            ENUM('PENDING','ACTIVE','DECLINED','REVOKED','EXPIRED') NOT NULL,
    customer_ref      VARCHAR(128)    NULL,
    created_at        DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    confirmed_at      DATETIME(3)     NULL,
    expires_at        DATETIME(3)     NULL,
    last_used_at      DATETIME(3)     NULL,
    ended_at          DATETIME(3)     NULL,
    ended_by          BINARY(16)      NULL,
    end_reason        VARCHAR(255)    NULL,
    PRIMARY KEY (grant_id),
    UNIQUE KEY uq_grant_public (public_id),
    KEY idx_grant_app (app_id, status, grant_id),
    KEY idx_grant_approver (approver_uuid_bin, status),
    KEY idx_grant_account (account_id, status),
    KEY idx_grant_firm (firm_id, status),
    KEY idx_grant_expiry (status, expires_at),
    CONSTRAINT fk_grant_app FOREIGN KEY (app_id) REFERENCES developer_app(app_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- App history, and the outbox the webhook dispatcher drains.
CREATE TABLE IF NOT EXISTS developer_app_event (
    event_id        BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    public_id       CHAR(36)        NOT NULL COMMENT 'stable id sent to the developer',
    app_id          BIGINT UNSIGNED NOT NULL,
    grant_id        BIGINT UNSIGNED NULL,
    event_type      VARCHAR(48)     NOT NULL,
    actor_uuid_bin  BINARY(16)      NULL,
    payload         LONGTEXT        NOT NULL CHECK (JSON_VALID(payload)),
    created_at      DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    delivery_status ENUM('NONE','PENDING','DELIVERED','FAILED') NOT NULL DEFAULT 'NONE',
    attempts        INT UNSIGNED    NOT NULL DEFAULT 0,
    http_status     INT             NULL,
    last_error      VARCHAR(255)    NULL,
    next_attempt_at DATETIME(3)     NULL,
    PRIMARY KEY (event_id),
    UNIQUE KEY uq_event_public (public_id),
    KEY idx_event_app (app_id, event_id),
    KEY idx_event_due (delivery_status, next_attempt_at),
    CONSTRAINT fk_event_app FOREIGN KEY (app_id) REFERENCES developer_app(app_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS developer_app_webhook (
    app_id               BIGINT UNSIGNED NOT NULL,
    target_url           VARCHAR(2048)   NOT NULL,
    secret               CHAR(64)        NOT NULL COMMENT 'HMAC-SHA256 signing key (hex)',
    active               TINYINT(1)      NOT NULL DEFAULT 1,
    consecutive_failures INT UNSIGNED    NOT NULL DEFAULT 0,
    disabled_at          DATETIME(3)     NULL,
    updated_at           DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (app_id),
    CONSTRAINT fk_app_webhook_app FOREIGN KEY (app_id) REFERENCES developer_app(app_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- One row per payment or other change made through the REST API.
CREATE TABLE IF NOT EXISTS api_activity (
    activity_id        BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    at                 DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    key_id             INT UNSIGNED    NULL,
    app_id             BIGINT UNSIGNED NULL,
    credential_id      BIGINT UNSIGNED NULL,
    grant_id           BIGINT UNSIGNED NULL,
    authority_uuid_bin BINARY(16)      NULL COMMENT 'key owner, grant approver or acting player',
    method             VARCHAR(8)      NOT NULL,
    route              VARCHAR(255)    NOT NULL COMMENT 'route pattern, never the raw URL',
    outcome            SMALLINT        NOT NULL COMMENT 'HTTP status',
    txn_id             BIGINT UNSIGNED NULL,
    source_ip          VARCHAR(45)     NULL COMMENT 'NULL when the gateway did not supply one',
    user_agent         VARCHAR(255)    NULL,
    PRIMARY KEY (activity_id),
    KEY idx_activity_txn (txn_id),
    KEY idx_activity_key (key_id, activity_id),
    KEY idx_activity_app (app_id, activity_id),
    KEY idx_activity_grant (grant_id, activity_id),
    KEY idx_activity_authority (authority_uuid_bin, activity_id),
    KEY idx_activity_ip (source_ip, activity_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Every authenticated request, reads included, summarised per credential and address.
CREATE TABLE IF NOT EXISTS api_address_usage (
    subject_type ENUM('KEY','APP') NOT NULL,
    subject_id   BIGINT UNSIGNED   NOT NULL,
    source_ip    VARCHAR(45)       NOT NULL,
    first_seen   DATETIME(3)       NOT NULL,
    last_seen    DATETIME(3)       NOT NULL,
    requests     BIGINT UNSIGNED   NOT NULL DEFAULT 0,
    PRIMARY KEY (subject_type, subject_id, source_ip),
    KEY idx_usage_ip (source_ip)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

INSERT IGNORE INTO explorer_role_permission (role_key, permission)
SELECT d.role_key, p.permission
  FROM explorer_role_definition d
  JOIN (SELECT 'apps.preview' AS permission UNION ALL SELECT 'apps.review'
        UNION ALL SELECT 'apps.suspend' UNION ALL SELECT 'apps.trace') p
 WHERE d.role_key = 'admin';

INSERT INTO feature_flags (name, description)
VALUES ('treasury.api_activity_log', 'Record the key or app, source address and transaction for payments and changes made through the REST API'),
       ('treasury.developer_apps', 'Open developer apps, customer grants and API key management in Explorer to every player. While off, only roles with apps.preview can use them')
ON DUPLICATE KEY UPDATE name = VALUES(name);
