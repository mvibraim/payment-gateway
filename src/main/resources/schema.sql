-- Tables are defined with CREATE TABLE IF NOT EXISTS (ADR-0002).
-- The full card number and CVV are kept only while a payment is in progress or pending, because a retry
-- needs them, and are set to NULL on a definite answer (BR-006, BR-013, ADR-0005). Only the last four digits stay (BR-005).
CREATE TABLE IF NOT EXISTS payments (
    id TEXT PRIMARY KEY,
    merchant_id TEXT NOT NULL,
    last4 TEXT NOT NULL,
    expiry_month INTEGER NOT NULL,
    expiry_year INTEGER NOT NULL,
    amount INTEGER NOT NULL,
    currency TEXT NOT NULL,
    status TEXT NOT NULL,
    created_at TEXT NOT NULL,
    request_key TEXT NOT NULL,
    fingerprint TEXT NOT NULL,
    card_number TEXT,
    cvv TEXT,
    -- Automatic retries sent so far and when the next one is due (FR-010, NFR-003); NULL unless pending.
    retries INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TEXT,
    -- Request keys are per merchant (BR-010); a simultaneous duplicate fails to insert (ADR-0005).
    UNIQUE (merchant_id, request_key)
);

-- The simulated bank's own record of requests and charges (ADR-0004). Gateway code never reads it.
CREATE TABLE IF NOT EXISTS bank_requests (
    payment_id TEXT PRIMARY KEY,
    amount INTEGER NOT NULL,
    currency TEXT NOT NULL,
    result TEXT NOT NULL,
    charged INTEGER NOT NULL
);

-- Payments whose first attempt the simulated bank dropped without receiving it (card ending in 4, ADR-0004). Kept in
-- the database so a restart doesn't make it drop the first attempt again. Gateway code never reads it.
CREATE TABLE IF NOT EXISTS bank_dropped_requests (
    payment_id TEXT PRIMARY KEY
);
