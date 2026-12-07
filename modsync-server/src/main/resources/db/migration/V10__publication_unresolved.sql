-- Which files an evaluation could not judge and why, as a JSON object of file name to NEEDS_REVIEW or PENDING_PROVIDER,
-- so the dashboard can tell a file that needs a person from one automatic classification is still waiting for.
-- Rows written before this migration have none, which reads as "not known".
ALTER TABLE publication_history ADD COLUMN unresolved TEXT NULL;
