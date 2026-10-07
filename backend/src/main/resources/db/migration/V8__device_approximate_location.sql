-- Stores only an approximate city/country label for an active device.
-- Raw IP addresses are intentionally not persisted.
ALTER TABLE devices
    ADD COLUMN location_city VARCHAR(120),
    ADD COLUMN location_country VARCHAR(120);
