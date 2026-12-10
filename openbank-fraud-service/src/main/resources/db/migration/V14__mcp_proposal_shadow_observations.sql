-- SPDX-License-Identifier: Apache-2.0
-- ADR-0384 D5: additive, observation-only MCP proposal evidence.
-- Rollback: drop index fraud_scores_mcp_summary_idx, then drop the nine columns added below.
-- Existing fraud verdicts and legacy scoring rows are unaffected; no customer identifiers are added.

alter table fraud_scores
    add column origin varchar(32),
    add column origin_client_id varchar(128),
    add column proposal_age_seconds bigint,
    add column synthetic boolean not null default false,
    add column mcp_new_payee boolean,
    add column mcp_shadow_verdict varchar(16),
    add column mcp_shadow_score integer,
    add column mcp_shadow_reasons_json text,
    add column mcp_shadow_model_version varchar(64);

alter table fraud_scores
    add constraint fraud_scores_mcp_origin_ck check (
        (origin is null and origin_client_id is null and proposal_age_seconds is null)
        or (
            origin = 'MCP_CLIENT_PROPOSAL'
            and origin_client_id is not null
            and length(trim(origin_client_id)) between 1 and 128
            and proposal_age_seconds >= 0
        )
    ),
    add constraint fraud_scores_mcp_shadow_ck check (
        (mcp_shadow_verdict is null and mcp_shadow_score is null
            and mcp_shadow_reasons_json is null and mcp_shadow_model_version is null)
        or (
            mcp_shadow_verdict in ('ALLOW', 'CHALLENGE', 'REVIEW', 'DECLINE')
            and mcp_shadow_score between 0 and 100
            and mcp_shadow_reasons_json is not null
            and mcp_shadow_model_version is not null
        )
    );

create index fraud_scores_mcp_summary_idx
    on fraud_scores (created_at, account_id)
    where origin = 'MCP_CLIENT_PROPOSAL' and synthetic = false;
