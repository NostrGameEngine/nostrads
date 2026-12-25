CREATE TABLE interaction_counts(
    bid_id TEXT NOT NULL, viewer TEXT NOT NULL, bucket INTEGER NOT NULL,
    attempts INTEGER NOT NULL, confirmed INTEGER NOT NULL,
    paid INTEGER NOT NULL DEFAULT 0, failed INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY(bid_id,viewer,bucket)
) WITHOUT ROWID;
CREATE INDEX interaction_expiry ON interaction_counts(bucket);
CREATE INDEX interaction_peers ON interaction_counts(bid_id,bucket,viewer);
CREATE INDEX interaction_reports ON interaction_counts(bucket,bid_id) WHERE viewer<>'';
CREATE INDEX bids_coordinate ON bids(author,d,bid_id);

-- Previous protocol revisions have no committed bid work. Keep their signed events
-- for history and let the owner replace the same address with a new revision.
UPDATE outbox SET state='OBSOLETE' WHERE kind='accept' AND reference IN (SELECT offer_id FROM offers WHERE state='WAITING');
UPDATE offers SET state='REPLACED' WHERE state='WAITING';
DELETE FROM checks_in_progress;
UPDATE bids SET state='REPLACED' WHERE state IN ('ACTIVE','VERIFYING');
UPDATE bid_heads SET slot=0;
UPDATE advertiser_counts SET active=0;
UPDATE instance SET active=0,waiting=0,announced=-1,template=NULL;
