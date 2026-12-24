CREATE TABLE instance(
    id INTEGER PRIMARY KEY CHECK(id=1), pubkey TEXT NOT NULL, fingerprint TEXT,
    visible INTEGER NOT NULL DEFAULT 0, generation INTEGER NOT NULL DEFAULT 0,
    announced INTEGER NOT NULL DEFAULT -1, profile_time INTEGER NOT NULL DEFAULT 0,
    template TEXT, config_hash TEXT, active INTEGER NOT NULL DEFAULT 0 CHECK(active>=0), waiting INTEGER NOT NULL DEFAULT 0 CHECK(waiting>=0)
);
CREATE TABLE bids(
    bid_id TEXT PRIMARY KEY, author TEXT NOT NULL, d TEXT NOT NULL, campaign TEXT,
    created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL, state TEXT NOT NULL, event TEXT NOT NULL
);
CREATE INDEX bids_author ON bids(author,state);
CREATE INDEX bids_expiry ON bids(state,expires_at);
CREATE TABLE bid_heads(
    author TEXT NOT NULL, d TEXT NOT NULL, bid_id TEXT NOT NULL, created_at INTEGER NOT NULL,
    slot INTEGER NOT NULL CHECK(slot IN (0,1)), PRIMARY KEY(author,d)
);
CREATE INDEX heads_slot ON bid_heads(slot,author);
CREATE TABLE advertiser_counts(author TEXT PRIMARY KEY, active INTEGER NOT NULL CHECK(active>=0));
CREATE TABLE cancellations(
    author TEXT NOT NULL, target_type TEXT NOT NULL, target TEXT NOT NULL, created_at INTEGER NOT NULL,
    event_id TEXT NOT NULL, PRIMARY KEY(author,target_type,target)
);
CREATE TABLE offers(
    offer_id TEXT PRIMARY KEY, bid_id TEXT NOT NULL REFERENCES bids, viewer TEXT NOT NULL, app TEXT NOT NULL,
    expires_at INTEGER NOT NULL, state TEXT NOT NULL, event TEXT NOT NULL, destination TEXT NOT NULL,
    confirmation_required INTEGER NOT NULL, payment_requested_at INTEGER, confirmed_at INTEGER,
    request TEXT, penalty INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX offer_deadlines ON offers(state,expires_at);
CREATE INDEX offer_bid ON offers(bid_id,state);
CREATE INDEX offer_ready ON offers(state,payment_requested_at) WHERE payment_requested_at IS NOT NULL;
CREATE TABLE budget_windows(
    bid_id TEXT NOT NULL, counter TEXT NOT NULL, window_start INTEGER NOT NULL,
    duration INTEGER NOT NULL CHECK(duration>0), ceiling INTEGER NOT NULL CHECK(ceiling>=0),
    held INTEGER NOT NULL DEFAULT 0 CHECK(typeof(held)='integer' AND held>=0),
    spent INTEGER NOT NULL DEFAULT 0 CHECK(typeof(spent)='integer' AND spent>=0),
    PRIMARY KEY(bid_id,counter,window_start)
);
CREATE TABLE terms(
    offer_id TEXT PRIMARY KEY REFERENCES offers ON DELETE CASCADE, amount INTEGER NOT NULL,
    fee INTEGER NOT NULL, routing INTEGER NOT NULL, budget INTEGER NOT NULL,
    payouts INTEGER NOT NULL, interval INTEGER NOT NULL, collector TEXT
);
CREATE INDEX heads_revision ON bid_heads(bid_id);
CREATE INDEX offer_retention ON offers(expires_at);
CREATE TABLE reservations(
    offer_id TEXT PRIMARY KEY REFERENCES offers, budget_start INTEGER NOT NULL, payouts_start INTEGER NOT NULL,
    amount INTEGER NOT NULL CHECK(amount>0), routing INTEGER NOT NULL CHECK(routing>=0),
    collector TEXT, state TEXT NOT NULL
);
CREATE TABLE payments(
    offer_id TEXT NOT NULL REFERENCES offers, leg TEXT NOT NULL CHECK(leg IN ('publisher','delegate_fee')),
    hash TEXT UNIQUE, request_id TEXT UNIQUE, amount INTEGER NOT NULL CHECK(amount>0), fee INTEGER CHECK(fee>=0),
    state TEXT NOT NULL, updated_at INTEGER NOT NULL, next_attempt_at INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY(offer_id,leg)
);
CREATE INDEX payment_updates ON payments(state,updated_at);
CREATE INDEX payment_work ON payments(state,next_attempt_at);
CREATE TABLE outbox(
    event_id TEXT PRIMARY KEY, kind TEXT NOT NULL, reference TEXT NOT NULL, event TEXT NOT NULL,
    expires_at INTEGER, generation INTEGER, state TEXT NOT NULL, next_attempt_at INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX outbox_work ON outbox(state,next_attempt_at);
CREATE INDEX outbox_reference ON outbox(reference,kind);
CREATE INDEX outbox_expiry ON outbox(expires_at);
CREATE TABLE deliveries(
    event_id TEXT NOT NULL REFERENCES outbox ON DELETE CASCADE, relay TEXT NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0, next_attempt_at INTEGER NOT NULL DEFAULT 0,
    ack INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(event_id,relay)
);
CREATE TABLE announcements(
    event_id TEXT NOT NULL, relay TEXT NOT NULL, generation INTEGER NOT NULL,
    withdrawn_by TEXT, PRIMARY KEY(event_id,relay)
);
CREATE TABLE penalties(identity TEXT PRIMARY KEY, value INTEGER NOT NULL CHECK(value>=0), expires_at INTEGER);
CREATE TABLE relay_checkpoints(
    relay TEXT NOT NULL, stream TEXT NOT NULL, completed INTEGER, cursor INTEGER, state TEXT NOT NULL,
    PRIMARY KEY(relay,stream)
);
CREATE TABLE legacy_reviews(
    offer_id TEXT PRIMARY KEY, bid_id TEXT NOT NULL, state TEXT NOT NULL, event TEXT
);
