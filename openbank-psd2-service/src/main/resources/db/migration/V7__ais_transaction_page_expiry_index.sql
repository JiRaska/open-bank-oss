-- #15016: the purge of expired transaction-list cursors finds its rows by time, for every consent.
-- The index by consent served only the earlier purge.
-- Rollback: DROP INDEX idx_ais_transaction_page_expires_at;
--           CREATE INDEX idx_ais_transaction_page_consent ON ais_transaction_page (consent_id, expires_at);
CREATE INDEX idx_ais_transaction_page_expires_at ON ais_transaction_page (expires_at);
DROP INDEX idx_ais_transaction_page_consent;
