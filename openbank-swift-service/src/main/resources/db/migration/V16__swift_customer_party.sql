-- #15724: the customer who submitted a payment through customer-edge, so that a later rejection can
-- be announced to them. Written once, when the message is stored.
--
-- NULL for a message submitted by staff or another service, and for every row that exists when this
-- migration runs. Nobody is notified about those.
--
-- ROLLBACK: ALTER TABLE swift_messages DROP COLUMN customer_party_id;
-- Run it only after the service version that reads this column is gone.

ALTER TABLE swift_messages ADD COLUMN customer_party_id UUID;
