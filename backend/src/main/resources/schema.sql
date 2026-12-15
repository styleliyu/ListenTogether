CREATE TABLE IF NOT EXISTS rooms (
    id varchar(36) PRIMARY KEY,
    owner_id varchar(256) NOT NULL,
    owner_user_id varchar(64),
    name varchar(30) NOT NULL,
    content text NOT NULL,
    state varchar(16) NOT NULL DEFAULT 'OK',
    play_status varchar(16) NOT NULL DEFAULT 'PAUSED',
    speed_rate varchar(8) NOT NULL DEFAULT '1',
    content_stamp bigint NOT NULL DEFAULT 0,
    operate_stamp bigint NOT NULL,
    operator varchar(36) NOT NULL DEFAULT '',
    created_at bigint NOT NULL,
    persistent boolean NOT NULL,
    member_can_control_playback boolean NOT NULL DEFAULT TRUE,
    member_can_manage_queue boolean NOT NULL DEFAULT TRUE,
    member_can_import_playlist boolean NOT NULL DEFAULT TRUE,
    has_queue boolean NOT NULL DEFAULT FALSE,
    play_mode varchar(16) NOT NULL DEFAULT 'sequence',
    current_index int NOT NULL DEFAULT 0,
    current_item_id varchar(128),
    queue_version bigint NOT NULL DEFAULT 0,
    play_epoch bigint NOT NULL DEFAULT 1,
    play_epoch_started_at bigint NOT NULL DEFAULT 0,
    event_seq bigint NOT NULL DEFAULT 0,
    empty_at bigint,
    dj_enabled boolean NOT NULL DEFAULT FALSE,
    dj_generation bigint NOT NULL DEFAULT 0,
    member_version bigint NOT NULL DEFAULT 0,
    dj_status varchar(32) NOT NULL DEFAULT 'OFF',
    dj_status_message text NOT NULL DEFAULT '',
    dj_target_buffer int NOT NULL DEFAULT 2
);

CREATE TABLE IF NOT EXISTS room_members (
    joined_seq bigint GENERATED ALWAYS AS IDENTITY NOT NULL,
    room_id varchar(36) NOT NULL REFERENCES rooms(id),
    client_id varchar(256) NOT NULL,
    user_id varchar(64),
    guest_id varchar(36) NOT NULL,
    nickname varchar(256) NOT NULL,
    entered_at bigint NOT NULL,
    heartbeat_at bigint NOT NULL,
    PRIMARY KEY (room_id, client_id),
    UNIQUE (room_id, guest_id)
);

CREATE INDEX IF NOT EXISTS room_members_order ON room_members (room_id, joined_seq);

CREATE TABLE IF NOT EXISTS room_queue_items (
    room_id varchar(36) NOT NULL REFERENCES rooms(id),
    position int NOT NULL,
    item_id varchar(128) NOT NULL,
    recording_id varchar(64) NOT NULL DEFAULT '',
    source_type varchar(32) NOT NULL,
    title varchar(512) NOT NULL,
    artist varchar(256) NOT NULL,
    image_url text NOT NULL,
    link_url text NOT NULL,
    resource_id varchar(256) NOT NULL,
    audio_url text NOT NULL,
    PRIMARY KEY (room_id, position),
    UNIQUE (room_id, item_id)
);

CREATE TABLE IF NOT EXISTS room_chat_messages (
    seq bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    room_id varchar(36) NOT NULL REFERENCES rooms(id),
    id varchar(36) NOT NULL,
    sender_id varchar(36) NOT NULL,
    sender_name varchar(256) NOT NULL,
    content text NOT NULL,
    created_at bigint NOT NULL
);

CREATE INDEX IF NOT EXISTS room_chat_history ON room_chat_messages (room_id, seq);
CREATE INDEX IF NOT EXISTS room_chat_rate ON room_chat_messages (room_id, sender_id, created_at);

CREATE TABLE IF NOT EXISTS room_notices (
    seq bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    room_id varchar(36) NOT NULL REFERENCES rooms(id),
    id varchar(36) NOT NULL,
    kind varchar(16) NOT NULL,
    content text NOT NULL,
    created_at bigint NOT NULL
);

CREATE INDEX IF NOT EXISTS room_notice_history ON room_notices (room_id, seq);

CREATE TABLE IF NOT EXISTS room_events (
    room_id varchar(36) NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
    seq bigint NOT NULL,
    event_kind varchar(32) NOT NULL,
    payload text NOT NULL,
    close_client_id varchar(256),
    close_member_generation bigint,
    close_all boolean NOT NULL DEFAULT FALSE,
    created_at bigint NOT NULL,
    PRIMARY KEY (room_id, seq)
);

CREATE TABLE IF NOT EXISTS room_command_receipts (
    room_id varchar(36) NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
    actor_id varchar(256) NOT NULL,
    request_id varchar(128) NOT NULL,
    request_fingerprint varchar(64) NOT NULL,
    response_code varchar(16) NOT NULL,
    response_body text NOT NULL,
    created_at bigint NOT NULL,
    PRIMARY KEY (room_id, actor_id, request_id)
);

CREATE TABLE IF NOT EXISTS user_sessions (
    token_hash varchar(64) PRIMARY KEY,
    user_id varchar(64) NOT NULL,
    legacy_local_id varchar(256),
    nickname varchar(256) NOT NULL,
    created_at bigint NOT NULL,
    expires_at bigint NOT NULL,
    revoked_at bigint
);

CREATE INDEX IF NOT EXISTS user_sessions_user ON user_sessions (user_id);

CREATE TABLE IF NOT EXISTS recordings (
    id varchar(64) PRIMARY KEY,
    title varchar(256) NOT NULL,
    artist varchar(256) NOT NULL,
    version_label varchar(64) NOT NULL,
    duration_ms int NOT NULL,
    isrc varchar(32) NOT NULL DEFAULT '',
    tags varchar(512) NOT NULL DEFAULT '',
    instrumental boolean NOT NULL DEFAULT FALSE,
    mood varchar(64) NOT NULL DEFAULT '',
    created_at bigint NOT NULL
);

CREATE TABLE IF NOT EXISTS recording_sources (
    id varchar(64) PRIMARY KEY,
    recording_id varchar(64) NOT NULL REFERENCES recordings(id) ON DELETE CASCADE,
    source_kind varchar(32) NOT NULL,
    provider varchar(64) NOT NULL,
    external_id varchar(128) NOT NULL DEFAULT '',
    owner_user_id varchar(64),
    shared boolean NOT NULL DEFAULT FALSE,
    storage_key varchar(512) NOT NULL DEFAULT '',
    mime_type varchar(64) NOT NULL DEFAULT 'audio/wav',
    file_sha256 varchar(64) NOT NULL DEFAULT '',
    license_source varchar(256) NOT NULL DEFAULT '',
    license_verified_at bigint,
    attribution varchar(256) NOT NULL DEFAULT '',
    region_restricted boolean NOT NULL DEFAULT FALSE,
    preview_only boolean NOT NULL DEFAULT FALSE,
    service_unavailable boolean NOT NULL DEFAULT FALSE,
    created_at bigint NOT NULL
);

CREATE INDEX IF NOT EXISTS recording_sources_recording ON recording_sources (recording_id);

CREATE TABLE IF NOT EXISTS user_provider_grants (
    user_id varchar(64) NOT NULL,
    provider varchar(64) NOT NULL,
    status varchar(32) NOT NULL,
    entitlement varchar(32) NOT NULL DEFAULT 'FULL',
    region_code varchar(16) NOT NULL DEFAULT 'CN',
    expires_at bigint NOT NULL,
    updated_at bigint NOT NULL,
    PRIMARY KEY (user_id, provider)
);

CREATE TABLE IF NOT EXISTS playback_tickets (
    ticket varchar(64) PRIMARY KEY,
    user_id varchar(64) NOT NULL,
    session_hash varchar(64) NOT NULL,
    recording_id varchar(64) NOT NULL REFERENCES recordings(id) ON DELETE CASCADE,
    source_id varchar(64) NOT NULL REFERENCES recording_sources(id) ON DELETE CASCADE,
    created_at bigint NOT NULL,
    expires_at bigint NOT NULL,
    revoked_at bigint
);

CREATE INDEX IF NOT EXISTS playback_tickets_user ON playback_tickets (user_id);
CREATE INDEX IF NOT EXISTS playback_tickets_session ON playback_tickets (session_hash);

CREATE TABLE IF NOT EXISTS playlist_import_jobs (
    job_id varchar(64) PRIMARY KEY,
    room_id varchar(36) NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
    actor_client_id varchar(256) NOT NULL,
    actor_member_generation bigint NOT NULL DEFAULT 0,
    link text NOT NULL,
    cancel_generation bigint NOT NULL DEFAULT 0,
    status varchar(32) NOT NULL,
    total_count int NOT NULL,
    parsed_count int NOT NULL DEFAULT 0,
    success_count int NOT NULL DEFAULT 0,
    failed_count int NOT NULL DEFAULT 0,
    added_count int NOT NULL DEFAULT 0,
    message text NOT NULL DEFAULT '',
    created_at bigint NOT NULL,
    updated_at bigint NOT NULL
);

ALTER TABLE playlist_import_jobs ADD COLUMN IF NOT EXISTS actor_member_generation bigint NOT NULL DEFAULT 0;

CREATE INDEX IF NOT EXISTS playlist_import_jobs_room ON playlist_import_jobs (room_id, created_at);

CREATE TABLE IF NOT EXISTS playlist_import_entries (
    job_id varchar(64) NOT NULL REFERENCES playlist_import_jobs(job_id) ON DELETE CASCADE,
    original_position int NOT NULL,
    queue_item_id varchar(128) NOT NULL,
    PRIMARY KEY (job_id, original_position)
);

CREATE TABLE IF NOT EXISTS agent_action_plans (
    plan_id varchar(64) PRIMARY KEY,
    room_id varchar(36) NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
    actor_client_id varchar(256) NOT NULL,
    actor_user_id varchar(64),
    actor_member_generation bigint NOT NULL DEFAULT 0,
    parent_plan_id varchar(64),
    prompt text NOT NULL,
    action_type varchar(32) NOT NULL,
    expected_queue_version bigint NOT NULL,
    request_id varchar(128) NOT NULL,
    status varchar(32) NOT NULL,
    summary text NOT NULL,
    operations_json text NOT NULL,
    unknown_conditions_json text NOT NULL DEFAULT '[]',
    warnings_json text NOT NULL DEFAULT '[]',
    model_version varchar(64) NOT NULL,
    prompt_version varchar(32) NOT NULL,
    created_at bigint NOT NULL,
    expires_at bigint NOT NULL,
    confirmed_at bigint,
    result_json text
);

CREATE INDEX IF NOT EXISTS agent_plans_room_actor ON agent_action_plans (room_id, actor_client_id, created_at);

CREATE TABLE IF NOT EXISTS agent_telemetry (
    run_id varchar(64) PRIMARY KEY,
    room_id varchar(36) NOT NULL,
    plan_id varchar(64),
    mode varchar(32) NOT NULL,
    model_version varchar(64) NOT NULL,
    prompt_version varchar(32) NOT NULL,
    tool_calls_json text NOT NULL,
    candidate_ids_json text NOT NULL,
    sanitized_error text NOT NULL DEFAULT '',
    model_latency_ms bigint NOT NULL DEFAULT 0,
    tool_latency_ms bigint NOT NULL DEFAULT 0,
    total_latency_ms bigint NOT NULL DEFAULT 0,
    prompt_tokens int NOT NULL DEFAULT 0,
    completion_tokens int NOT NULL DEFAULT 0,
    created_at bigint NOT NULL
);

CREATE TABLE IF NOT EXISTS user_feedback_events (
    event_id varchar(128) PRIMARY KEY,
    user_id varchar(64) NOT NULL,
    actor_user_id varchar(64) NOT NULL,
    room_id varchar(36),
    recording_id varchar(64) NOT NULL,
    event_type varchar(32) NOT NULL,
    source_attribution varchar(32) NOT NULL,
    listen_ratio double precision NOT NULL DEFAULT 1.0,
    effective_for_profile boolean NOT NULL DEFAULT TRUE,
    created_at bigint NOT NULL
);

CREATE INDEX IF NOT EXISTS user_feedback_user_time ON user_feedback_events (user_id, created_at);
CREATE INDEX IF NOT EXISTS user_feedback_recording ON user_feedback_events (recording_id);

CREATE TABLE IF NOT EXISTS user_preference_profiles (
    user_id varchar(64) PRIMARY KEY,
    version bigint NOT NULL DEFAULT 1,
    personalization_enabled boolean NOT NULL DEFAULT TRUE,
    onboarding_completed boolean NOT NULL DEFAULT FALSE,
    explicit_tags_json text NOT NULL DEFAULT '[]',
    explicit_moods_json text NOT NULL DEFAULT '[]',
    excluded_tags_json text NOT NULL DEFAULT '[]',
    prefer_instrumental varchar(16) NOT NULL DEFAULT 'ANY',
    derived_tag_weights_json text NOT NULL DEFAULT '{}',
    derived_artist_weights_json text NOT NULL DEFAULT '{}',
    derived_item_scores_json text NOT NULL DEFAULT '{}',
    cleared_at bigint,
    cleared_before_ts bigint NOT NULL DEFAULT 0,
    updated_at bigint NOT NULL
);

CREATE TABLE IF NOT EXISTS room_votes (
    room_id varchar(36) NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
    round_id varchar(64) NOT NULL,
    user_id varchar(64) NOT NULL,
    client_id varchar(256) NOT NULL,
    recording_id varchar(64) NOT NULL,
    created_at bigint NOT NULL,
    PRIMARY KEY (room_id, round_id, user_id, recording_id)
);

CREATE INDEX IF NOT EXISTS room_votes_room_round ON room_votes (room_id, round_id);

CREATE TABLE IF NOT EXISTS room_recommendation_exposure (
    id varchar(64) PRIMARY KEY,
    room_id varchar(36) NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
    round_seq bigint NOT NULL,
    recording_id varchar(64) NOT NULL,
    member_scores_json text NOT NULL,
    created_at bigint NOT NULL
);

CREATE INDEX IF NOT EXISTS room_rec_exposure_room ON room_recommendation_exposure (room_id, round_seq);

CREATE TABLE IF NOT EXISTS dj_refill_tasks (
    room_id varchar(36) NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
    dj_generation bigint NOT NULL,
    slot bigint NOT NULL,
    task_id varchar(64) NOT NULL,
    instance_id varchar(64) NOT NULL,
    status varchar(32) NOT NULL,
    lease_expires_at bigint NOT NULL,
    base_queue_version bigint NOT NULL,
    base_member_version bigint NOT NULL,
    base_profile_sig varchar(64) NOT NULL,
    base_grant_sig varchar(64) NOT NULL,
    candidate_recording_id varchar(64) NOT NULL DEFAULT '',
    reason text NOT NULL DEFAULT '',
    created_at bigint NOT NULL,
    updated_at bigint NOT NULL,
    PRIMARY KEY (room_id, dj_generation, slot)
);

CREATE INDEX IF NOT EXISTS dj_refill_tasks_room_status ON dj_refill_tasks (room_id, status, updated_at);

CREATE TABLE IF NOT EXISTS user_context_versions (
    user_id varchar(64) PRIMARY KEY,
    profile_version bigint NOT NULL DEFAULT 0,
    grant_version bigint NOT NULL DEFAULT 0,
    updated_at bigint NOT NULL
);
