CREATE TABLE checks_in_progress(
    bid_id TEXT PRIMARY KEY REFERENCES bids, token TEXT NOT NULL, deadline INTEGER NOT NULL
);
CREATE INDEX checks_expiry ON checks_in_progress(deadline);
DROP INDEX offer_ready;
CREATE INDEX offer_ready ON offers(expires_at)
    WHERE state='WAITING' AND payment_requested_at IS NOT NULL AND (confirmation_required=0 OR confirmed_at IS NOT NULL);
CREATE INDEX active_authors ON advertiser_counts(author) WHERE active>0;
