CREATE EXTENSION IF NOT EXISTS pgcrypto;

CREATE TYPE device_role AS ENUM ('controller', 'recorder');
CREATE TYPE pairing_status AS ENUM ('pending', 'active', 'revoked');
CREATE TYPE command_type AS ENUM ('START_RECORDING', 'STOP_RECORDING');
CREATE TYPE command_state AS ENUM ('PENDING','DELIVERED','ACKNOWLEDGED','EXECUTED','FAILED','EXPIRED');
CREATE TYPE recording_status AS ENUM ('recording','uploading','completed','failed');

CREATE TABLE devices (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  role device_role NOT NULL,
  token_hash TEXT NOT NULL UNIQUE,
  fcm_token TEXT,
  last_seen_at TIMESTAMPTZ,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE pairings (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  controller_device_id UUID REFERENCES devices(id),
  recorder_device_id UUID REFERENCES devices(id),
  pairing_code TEXT,
  pairing_code_expires_at TIMESTAMPTZ,
  status pairing_status NOT NULL DEFAULT 'pending',
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX one_active_pairing_per_recorder ON pairings (recorder_device_id) WHERE status = 'active';
CREATE UNIQUE INDEX one_active_pairing_per_controller ON pairings (controller_device_id) WHERE status = 'active';

CREATE TABLE commands (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  pairing_id UUID NOT NULL REFERENCES pairings(id),
  type command_type NOT NULL,
  state command_state NOT NULL DEFAULT 'PENDING',
  failure_reason TEXT,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  expires_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE recordings (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  pairing_id UUID NOT NULL REFERENCES pairings(id),
  start_command_id UUID REFERENCES commands(id),
  stop_command_id UUID REFERENCES commands(id),
  file_path TEXT,
  file_data BYTEA,
  duration_seconds INTEGER,
  size_bytes BIGINT,
  status recording_status NOT NULL DEFAULT 'recording',
  stop_reason TEXT,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  completed_at TIMESTAMPTZ
);

CREATE TABLE audit_log (
  id BIGSERIAL PRIMARY KEY,
  event TEXT NOT NULL,
  device_id UUID REFERENCES devices(id),
  metadata JSONB,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
