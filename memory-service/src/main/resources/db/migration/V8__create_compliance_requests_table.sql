-- V8__create_compliance_requests_table.sql
-- Tracks GDPR/compliance requests for status reporting

CREATE TABLE IF NOT EXISTS compliance_requests (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id    UUID NOT NULL,
    user_id      UUID NOT NULL,
    request_type VARCHAR(50) NOT NULL DEFAULT 'ERASURE',
    status       VARCHAR(50) NOT NULL DEFAULT 'PROCESSING',
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_compliance_requests_tenant_user
    ON compliance_requests (tenant_id, user_id);

CREATE INDEX IF NOT EXISTS idx_compliance_requests_status
    ON compliance_requests (status);
