-- Seven hulls and 31 themed emblems in the draft boat_v1 generator.
ALTER TABLE users
    DROP CONSTRAINT users_avatar_seed_check,
    ADD CONSTRAINT users_avatar_seed_check CHECK (avatar_seed >= 0 AND avatar_seed < 7466188800);

CREATE OR REPLACE FUNCTION available_avatar_seed() RETURNS BIGINT LANGUAGE plpgsql VOLATILE AS $$
DECLARE
    candidate BIGINT;
BEGIN
    LOOP
        candidate := floor(random() * 7466188800)::bigint;
        IF NOT EXISTS (SELECT FROM users WHERE avatar_seed = candidate) THEN
            RETURN candidate;
        END IF;
    END LOOP;
END;
$$;
