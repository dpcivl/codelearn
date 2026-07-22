-- Indexing UX slice (design doc indexing-ux-elapsed.md §②B): the timestamp this
-- repository's *current* indexing run was reserved at. Nullable -- existing rows and any
-- repository that has never been (re)indexed since this migration stay NULL. Written by
-- IndexingReservationWriter.reserve() on every reservation (including reindex, so it
-- always reflects "this run", not "the first ever run").
ALTER TABLE repository ADD COLUMN indexing_started_at TIMESTAMPTZ;
