-- Capital snapshots can now also come from the exchange itself: source = 'EXCHANGE' rows hold the
-- balance read from the venue's API. Like MANUAL rows they are anchors for carrying values forward,
-- but they are not a hard cut on ROI. Fetching is opt-in per profile.
ALTER TABLE capital_risk_settings
    ADD COLUMN fetch_exchange_balances BOOLEAN NOT NULL DEFAULT FALSE;
