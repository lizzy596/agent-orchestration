CREATE TABLE IF NOT EXISTS urls (
    short_code TEXT PRIMARY KEY NOT NULL CHECK (length(short_code) = 8),
    destination_url TEXT NOT NULL,
    total_clicks INTEGER NOT NULL DEFAULT 0 CHECK (total_clicks >= 0)
);
