# Create the main schema

# --- !Ups

CREATE SCHEMA main;

CREATE TABLE main."user"
(
  id              TEXT PRIMARY KEY DEFAULT ('user-' || gen_random_uuid()),
  username        TEXT,
  hashed_password TEXT,
  created_at      TIMESTAMPTZ NOT NULL,
  CONSTRAINT user__username_required CHECK (hashed_password IS NULL OR username IS NOT NULL)
);

CREATE UNIQUE INDEX user__username ON main."user" (username);

CREATE TABLE main.user_identity
(
  provider    TEXT NOT NULL,
  external_id TEXT NOT NULL,
  user_id     TEXT NOT NULL REFERENCES main."user" (id) ON DELETE CASCADE,
  created_at  TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (provider, external_id)
);

CREATE INDEX user_identity__user_id ON main.user_identity (user_id);

CREATE TABLE main.organization
(
  id         TEXT PRIMARY KEY DEFAULT ('organization-' || gen_random_uuid()),
  name       TEXT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE main.membership
(
  organization_id TEXT NOT NULL REFERENCES main.organization (id) ON DELETE CASCADE,
  user_id         TEXT NOT NULL REFERENCES main."user" (id) ON DELETE CASCADE,
  created_at      TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (organization_id, user_id)
);

CREATE INDEX membership__user_id ON main.membership (user_id);

CREATE TABLE main.stripe_account_owner
(
  stripe_account_id TEXT PRIMARY KEY,
  organization_id   TEXT NOT NULL REFERENCES main.organization (id) ON DELETE CASCADE,
  created_at        TIMESTAMPTZ NOT NULL
);

CREATE INDEX stripe_account_owner__organization_id ON main.stripe_account_owner (organization_id);

CREATE TABLE main.database_server
(
  id                 TEXT PRIMARY KEY DEFAULT ('database-server-' || gen_random_uuid()),
  host               TEXT NOT NULL,
  port               INT NOT NULL,
  username           TEXT NOT NULL,
  encrypted_password TEXT NOT NULL,
  created_at         TIMESTAMPTZ NOT NULL
);

CREATE UNIQUE INDEX database_server__host__port ON main.database_server (host, port);

CREATE TABLE main.customer_database
(
  organization_id    TEXT PRIMARY KEY REFERENCES main.organization (id) ON DELETE RESTRICT,
  database_server_id TEXT REFERENCES main.database_server (id) ON DELETE RESTRICT,
  database_name      TEXT,
  status             TEXT NOT NULL,
  created_at         TIMESTAMPTZ NOT NULL,
  CONSTRAINT customer_database__database_name_required CHECK (database_server_id IS NULL OR database_name IS NOT NULL)
);

CREATE UNIQUE INDEX customer_database__location ON main.customer_database (COALESCE(database_server_id, ''), COALESCE(database_name, ''));

CREATE TABLE main.file
(
  name    TEXT NOT NULL,
  content TEXT NOT NULL
);

CREATE UNIQUE INDEX file__name ON main.file (name);

CREATE TABLE main.http01_challenge_entry
(
  domain     TEXT NOT NULL,
  token      TEXT NOT NULL,
  content    TEXT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL
);

# --- !Downs

DROP TABLE main.http01_challenge_entry;
DROP TABLE main.file;
DROP TABLE main.customer_database;
DROP TABLE main.database_server;
DROP TABLE main.stripe_account_owner;
DROP TABLE main.membership;
DROP TABLE main.organization;
DROP TABLE main.user_identity;
DROP TABLE main."user";

DROP SCHEMA main;
