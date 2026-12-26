-- #15016: the purge of expired transaction-list cursors finds its rows by time.
-- Rollback: DROP INDEX idx_ais_transaction_page_expires_at;
CREATE INDEX idx_ais_transaction_page_expires_at ON ais_transaction_page (expires_at);
