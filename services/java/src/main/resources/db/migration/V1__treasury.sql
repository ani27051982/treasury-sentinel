-- Author: Animesh Kumar Dubey
CREATE TABLE tenant_policy (
    tenant            varchar(40) PRIMARY KEY,
    -- A score at or above this is held for two people.
    hold_from         numeric(4, 3)  NOT NULL DEFAULT 0.700 CHECK (hold_from > 0 AND hold_from <= 1),
    -- Any payment at or above this is held, whatever its score.
    always_hold_eur   numeric(18, 2) NOT NULL DEFAULT 5000000,
    -- From here on the second person must be a senior approver.
    senior_from_eur   numeric(18, 2) NOT NULL DEFAULT 1000000,
    -- The balance that should always stay available.
    minimum_eur       numeric(18, 2) NOT NULL DEFAULT 2000000,
    decide_within_s   integer        NOT NULL DEFAULT 86400
);

CREATE TABLE fx_rate (
    currency char(3) PRIMARY KEY,
    per_eur  numeric(18, 6) NOT NULL CHECK (per_eur > 0),
    as_of    timestamptz    NOT NULL
);
-- Starting values only. The market feed replaces them.
INSERT INTO fx_rate (currency, per_eur, as_of) VALUES
    ('EUR', 1, '2026-01-01T00:00:00Z'), ('USD', 1.09, '2026-01-01T00:00:00Z'),
    ('GBP', 0.86, '2026-01-01T00:00:00Z'), ('CHF', 0.95, '2026-01-01T00:00:00Z'),
    ('INR', 97.5, '2026-01-01T00:00:00Z'), ('SGD', 1.46, '2026-01-01T00:00:00Z');

CREATE TABLE holiday (
    calendar varchar(12) NOT NULL,
    day      date        NOT NULL,
    name     varchar(80) NOT NULL,
    PRIMARY KEY (calendar, day)
);

CREATE TABLE balance_event (
    id           uuid PRIMARY KEY,
    tenant       varchar(40) NOT NULL,
    event_key    varchar(80) NOT NULL,
    body_hash    char(64)    NOT NULL,
    account_id   varchar(64) NOT NULL,
    currency     char(3)     NOT NULL,
    balance      numeric(18, 2) NOT NULL,
    credit_limit numeric(18, 2) NOT NULL DEFAULT 0,
    as_of        timestamptz NOT NULL,
    received_at  timestamptz NOT NULL,
    UNIQUE (tenant, event_key)
);
CREATE INDEX balance_event_history ON balance_event (tenant, account_id, as_of DESC);

CREATE TABLE payment (
    id                  uuid PRIMARY KEY,
    tenant              varchar(40) NOT NULL,
    event_key           varchar(80) NOT NULL,
    body_hash           char(64)    NOT NULL,
    source              varchar(80) NOT NULL,
    account_id          varchar(64) NOT NULL,
    rail                varchar(20) NOT NULL,
    amount              numeric(18, 2) NOT NULL CHECK (amount > 0),
    currency            char(3)     NOT NULL,
    amount_eur          numeric(18, 2) NOT NULL,
    beneficiary_account varchar(64) NOT NULL,
    beneficiary_country char(2)     NOT NULL,
    purpose             varchar(140),
    requested_at        timestamptz NOT NULL,
    received_at         timestamptz NOT NULL,
    status              varchar(12) NOT NULL,
    score               numeric(5, 4),
    model_version       varchar(60),
    reasons             jsonb       NOT NULL DEFAULT '[]',
    inputs              jsonb       NOT NULL DEFAULT '{}',
    screened_at         timestamptz,
    claimed_until       timestamptz,
    updated_at          timestamptz NOT NULL,
    UNIQUE (tenant, event_key)
);
CREATE INDEX payment_waiting ON payment (received_at) WHERE status = 'RECEIVED';
CREATE INDEX payment_by_time ON payment (tenant, received_at DESC);

CREATE TABLE risk_case (
    id                   uuid PRIMARY KEY REFERENCES payment (id),
    number               bigint GENERATED ALWAYS AS IDENTITY (START WITH 20001),
    tenant               varchar(40) NOT NULL,
    status               varchar(12) NOT NULL,
    outcome              varchar(12),
    action               varchar(12),
    opened_at            timestamptz NOT NULL,
    due_at               timestamptz NOT NULL,
    recommendation       jsonb,
    recommended_at       timestamptz,
    closed_at            timestamptz,
    updated_at           timestamptz NOT NULL
);
CREATE INDEX risk_case_queue ON risk_case (tenant, status, opened_at);
CREATE INDEX risk_case_due ON risk_case (due_at) WHERE status IN ('OPEN', 'PROPOSED');
CREATE INDEX risk_case_moving ON risk_case (updated_at) WHERE status IN ('CONFIRMED', 'CHECKING');

CREATE TABLE proposal (
    id         uuid PRIMARY KEY,
    case_id    uuid NOT NULL REFERENCES risk_case (id),
    action     varchar(12)  NOT NULL CHECK (action IN ('RELEASE', 'REJECT')),
    rationale  varchar(1000) NOT NULL,
    maker      varchar(80)  NOT NULL,
    maker_id   varchar(80)  NOT NULL,
    created_at timestamptz  NOT NULL,
    status     varchar(12)  NOT NULL,
    checker    varchar(80),
    checker_id varchar(80),
    note       varchar(1000),
    decided_at timestamptz,
    -- The rule of two people holds in the database too, not only in the service.
    CHECK (checker_id IS NULL OR checker_id <> maker_id)
);
CREATE UNIQUE INDEX one_open_proposal ON proposal (case_id) WHERE status = 'OPEN';
CREATE INDEX proposal_by_case ON proposal (case_id, created_at);

CREATE TABLE rail_command (
    id            varchar(64) PRIMARY KEY,
    case_id       uuid        NOT NULL REFERENCES risk_case (id),
    attempt       integer     NOT NULL,
    action        varchar(12) NOT NULL CHECK (action IN ('RELEASE', 'REJECT')),
    permitted_by  varchar(200) NOT NULL,
    status        varchar(12) NOT NULL,
    reference     varchar(80),
    detail        varchar(500),
    status_checks integer     NOT NULL DEFAULT 0,
    created_at    timestamptz NOT NULL,
    updated_at    timestamptz NOT NULL,
    UNIQUE (case_id, attempt)
);

CREATE TABLE audit_entry (
    tenant        varchar(40)  NOT NULL,
    seq           bigint       NOT NULL,
    at            timestamptz  NOT NULL,
    actor         varchar(80)  NOT NULL,
    action        varchar(40)  NOT NULL,
    subject       varchar(80)  NOT NULL,
    details       text         NOT NULL,
    previous_hash char(64)     NOT NULL,
    hash          char(64)     NOT NULL,
    PRIMARY KEY (tenant, seq)
);
CREATE INDEX audit_by_subject ON audit_entry (tenant, subject, seq);

CREATE FUNCTION refuse_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'audit entries cannot be changed or removed';
END $$;
CREATE TRIGGER audit_is_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON audit_entry
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

CREATE TABLE audit_archive (
    tenant      varchar(40)  NOT NULL,
    from_seq    bigint       NOT NULL,
    to_seq      bigint       NOT NULL,
    object_key  varchar(200) NOT NULL,
    sha256      char(64)     NOT NULL,
    archived_at timestamptz  NOT NULL,
    PRIMARY KEY (tenant, to_seq)
);

CREATE TABLE liquidity_forecast (
    tenant   varchar(40) NOT NULL,
    currency char(3)     NOT NULL,
    made_at  timestamptz NOT NULL,
    body     jsonb       NOT NULL,
    PRIMARY KEY (tenant, currency)
);

CREATE TABLE scenario_run (
    id           uuid PRIMARY KEY,
    tenant       varchar(40) NOT NULL,
    requested_by varchar(80) NOT NULL,
    at           timestamptz NOT NULL,
    request      jsonb       NOT NULL,
    result       jsonb       NOT NULL
);
CREATE INDEX scenario_run_recent ON scenario_run (tenant, at DESC);

CREATE TABLE outbox_event (
    id              uuid PRIMARY KEY,
    topic           varchar(80) NOT NULL,
    event_key       varchar(80) NOT NULL,
    event_type      varchar(40) NOT NULL,
    payload         text        NOT NULL,
    status          varchar(8)  NOT NULL DEFAULT 'PENDING',
    attempts        integer     NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL,
    claimed_until   timestamptz,
    last_error      varchar(500),
    created_at      timestamptz NOT NULL,
    sent_at         timestamptz
);
CREATE INDEX outbox_due ON outbox_event (next_attempt_at, created_at) WHERE status = 'PENDING';
CREATE INDEX outbox_sent ON outbox_event (sent_at) WHERE status = 'SENT';
