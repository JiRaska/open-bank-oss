CREATE TABLE credit_officer_brief (
    id uuid PRIMARY KEY,
    application_id uuid NOT NULL,
    brief_json jsonb NOT NULL,
    dossier_hash varchar(64) NOT NULL,
    model_id varchar(200) NOT NULL,
    prompt_version varchar(100) NOT NULL,
    actor varchar(320) NOT NULL,
    created_at timestamptz NOT NULL,
    feedback_action varchar(10),
    edited_memo text,
    edit_distance integer,
    feedback_actor varchar(320),
    feedback_at timestamptz,
    CONSTRAINT credit_officer_feedback_action CHECK (feedback_action IN ('ACCEPT', 'EDIT', 'REJECT')),
    CONSTRAINT credit_officer_feedback_complete CHECK (
        (feedback_action IS NULL AND edited_memo IS NULL AND edit_distance IS NULL AND feedback_actor IS NULL AND feedback_at IS NULL)
        OR (feedback_action IS NOT NULL AND feedback_actor IS NOT NULL AND feedback_at IS NOT NULL)
    )
);
CREATE INDEX credit_officer_brief_application_idx ON credit_officer_brief (application_id, created_at DESC);

-- Rollback: DROP TABLE credit_officer_brief; generated rows are sandbox evidence only.
