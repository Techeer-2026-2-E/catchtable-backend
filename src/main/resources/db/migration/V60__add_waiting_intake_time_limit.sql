-- Time-based intake limit (W3). Apps write the most recent pending-count bound derived from the
-- lane's drain rate. NULL means no time limit, and capacity always remains the final cap
-- (LEAST ignores NULL). Every admission check uses LEAST(capacity,time_limit).
ALTER TABLE waiting_intake_day ADD COLUMN time_limit integer CHECK (time_limit >= 0);

CREATE OR REPLACE FUNCTION append_fresh_waiting_receipts(s bigint,d date,at_time timestamptz,
    members bigint[],ids uuid[],parties integer[],keys text[])
    RETURNS TABLE(previous_sequence bigint,previous_pending integer)
    LANGUAGE plpgsql SET enable_seqscan=off AS $$
DECLARE n integer:=cardinality(members); collision text;
BEGIN
    IF n IS NULL OR n<1 OR n>1024 OR cardinality(ids) IS DISTINCT FROM n
       OR cardinality(parties) IS DISTINCT FROM n OR cardinality(keys) IS DISTINCT FROM n THEN
        RAISE EXCEPTION 'Invalid admission batch';
    END IF;
    RETURN QUERY
      WITH incoming AS MATERIALIZED (
          SELECT * FROM unnest(members,ids,parties,keys) WITH ORDINALITY
          AS i(member_id,receipt_id,party_count,request_key,ordinal)
      ), advanced AS (
          UPDATE waiting_intake_day q SET last_sequence=q.last_sequence+n,pending_count=q.pending_count+n
          WHERE q.store_id=s AND q.received_date=d AND q.ledger_route AND LEAST(q.capacity,q.time_limit)-q.pending_count>=n
          RETURNING q.last_sequence-n AS seq,q.pending_count-n AS backlog
      ), issued AS (
          INSERT INTO waiting_receipt(member_id,receipt_id,store_id,received_date,intake_sequence,party_count,accepted_at)
          SELECT i.member_id,i.receipt_id,s,d,a.seq+i.ordinal,i.party_count,at_time FROM incoming i CROSS JOIN advanced a
          RETURNING 1
      ), bound AS (
          INSERT INTO waiting_receipt_key(member_id,request_key,receipt_id)
          SELECT i.member_id,i.request_key,i.receipt_id FROM incoming i WHERE (SELECT count(*) FROM issued)=n
          RETURNING 1
      )
      SELECT a.seq,a.backlog FROM advanced a WHERE (SELECT count(*) FROM bound)=n;
EXCEPTION WHEN unique_violation THEN
    GET STACKED DIAGNOSTICS collision=CONSTRAINT_NAME;
    IF collision NOT IN ('waiting_receipt_key_pkey','uk_waiting_receipt_active_member_day','uk_waiting_receipt_unfinished_member') THEN
        RAISE;
    END IF;
    -- No counter, key or receipt survives this subtransaction. The caller resolves
    -- replays, aliases, conflicts and partial capacity with the normal classifier.
    RETURN;
END;
$$;
