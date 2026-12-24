-- New servers supply random seeds explicitly. Old binaries and CLI imports
-- can continue to insert a user without knowing about the new columns.
ALTER TABLE users
    ADD COLUMN avatar_type TEXT NOT NULL DEFAULT 'boat_v1',
    ADD COLUMN avatar_seed BIGINT UNIQUE CHECK (avatar_seed >= 0 AND avatar_seed < 4529848320);

CREATE FUNCTION available_avatar_seed() RETURNS BIGINT LANGUAGE plpgsql VOLATILE AS $$
DECLARE
    candidate BIGINT;
BEGIN
    LOOP
        candidate := floor(random() * 4529848320)::bigint;
        IF NOT EXISTS (SELECT FROM users WHERE avatar_seed = candidate) THEN
            RETURN candidate;
        END IF;
    END LOOP;
END;
$$;

ALTER TABLE users ALTER COLUMN avatar_seed SET DEFAULT available_avatar_seed();
UPDATE users SET avatar_seed = DEFAULT;
ALTER TABLE users ALTER COLUMN avatar_seed SET NOT NULL;
