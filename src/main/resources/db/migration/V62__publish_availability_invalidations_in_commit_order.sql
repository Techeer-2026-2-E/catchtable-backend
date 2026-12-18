-- Local-first caches on every app must each read every invalidation, so a published row
-- can no longer be deleted by the first reader. Publishing gives committed mailbox rows a
-- commit-ordered seq and retires them from their V55 slot: the next write to that store
-- opens a fresh pending row instead of merging into one that readers may have passed.
-- Pending rows still coalesce exactly as in V55. Rows are deleted by the existing
-- retention (30s after visible_since). With availability.cache.local-first off nothing
-- publishes and the drainer keeps deleting rows as before.
CREATE SEQUENCE availability_cache_invalidation_seq;
ALTER TABLE availability_cache_invalidation ADD COLUMN seq bigint;
CREATE INDEX ix_availability_published ON availability_cache_invalidation(seq) WHERE seq IS NOT NULL;

-- The shared Redis marker update keeps one position for all apps so each change is marked once.
CREATE TABLE availability_cache_cursor(consumer text PRIMARY KEY, seq bigint NOT NULL);
INSERT INTO availability_cache_cursor VALUES('redis',0);

-- One publisher at a time and seq taken inside its transaction: readers always see a prefix
-- of seq, so "seq > my last" never skips a row that commits later. Rows still locked by an
-- open business transaction are skipped and published once it commits.
CREATE FUNCTION publish_availability_invalidations() RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF NOT pg_try_advisory_xact_lock(1747325902) THEN RETURN; END IF;
    UPDATE availability_cache_invalidation
        SET seq=nextval('availability_cache_invalidation_seq'),mailbox_slot=NULL,
            visible_since=coalesce(visible_since,clock_timestamp())
        WHERE revision IN (SELECT revision FROM availability_cache_invalidation WHERE seq IS NULL
            ORDER BY changed_at LIMIT 4096 FOR UPDATE SKIP LOCKED);
END;
$$;
