CREATE TABLE credit_officer_feedback (
    id uuid PRIMARY KEY,
    brief_id uuid NOT NULL REFERENCES credit_officer_brief(id),
    action varchar(10) NOT NULL,
    edited_memo text,
    edit_distance integer,
    actor varchar(320) NOT NULL,
    created_at timestamptz NOT NULL,
    CONSTRAINT credit_officer_feedback_history_action CHECK (action IN ('ACCEPT', 'EDIT', 'REJECT')),
    CONSTRAINT credit_officer_feedback_history_memo CHECK (
        (action = 'EDIT' AND edited_memo IS NOT NULL AND edit_distance IS NOT NULL)
        OR (action IN ('ACCEPT', 'REJECT') AND edited_memo IS NULL AND edit_distance IS NULL)
    )
);
CREATE INDEX credit_officer_feedback_brief_idx ON credit_officer_feedback (brief_id, created_at, id);

INSERT INTO credit_officer_feedback (id, brief_id, action, edited_memo, edit_distance, actor, created_at)
SELECT md5(id::text || feedback_at::text)::uuid, id, feedback_action, edited_memo, edit_distance,
       feedback_actor, feedback_at
FROM credit_officer_brief
WHERE feedback_action IS NOT NULL;

CREATE FUNCTION credit_officer_feedback_append_only() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'credit_officer_feedback is append-only';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER credit_officer_feedback_immutable
BEFORE UPDATE OR DELETE ON credit_officer_feedback
FOR EACH ROW EXECUTE FUNCTION credit_officer_feedback_append_only();

-- Rollback: DROP TRIGGER credit_officer_feedback_immutable ON credit_officer_feedback;
-- DROP FUNCTION credit_officer_feedback_append_only(); DROP TABLE credit_officer_feedback;
-- The immutable brief rows remain intact. Legacy latest-feedback columns in V9 are retained
-- for backward-compatible reads during rollout; new writes go only to the append-only history.
