ALTER TABLE user_ai_provider
    ADD COLUMN context_window_tokens INTEGER;

ALTER TABLE user_ai_provider
    ADD CONSTRAINT ck_user_ai_provider_context_window
        CHECK (context_window_tokens IS NULL OR context_window_tokens BETWEEN 1 AND 10485760);

COMMENT ON COLUMN user_ai_provider.context_window_tokens IS
    'Owner-declared context window for this personal provider; NULL follows shared model profiles or conservative defaults.';
