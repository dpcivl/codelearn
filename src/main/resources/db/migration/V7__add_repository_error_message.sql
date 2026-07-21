-- Week 6 indexing-status-transparency slice (design doc week6-indexing-status.md §②A):
-- a short, pre-sanitized failure reason for the most recent FAILED indexing attempt.
-- Nullable, no default -- existing FAILED rows stay NULL until their next reindex
-- attempt writes a value (no backfill needed, see design doc).
ALTER TABLE repository ADD COLUMN error_message VARCHAR(500);
