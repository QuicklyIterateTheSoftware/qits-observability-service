-- Metric rules (ticket qits-3215): the rules repositories declare in .config/qits/observability.yml
-- at a released tag, their states, their state changes, and the history of the series they read.
--
-- A rule is keyed by (repository_id, rule_id): the id is stable in its file, so a rule's state, its
-- transitions and (from pass 5 on) its open work issue survive every release that keeps it. A
-- release replaces a repository's rule set as a whole; a rule it no longer declares is deleted with
-- its transitions, and the points no remaining rule reads are purged.
--
-- Repository, project and work-issue ids are other contexts' string ids, never foreign keys.

-- Which release each repository's rules were last read at, whether or not it declared any: the
-- dedupe of the SoftwareRelease listener (one event per artifact, so several per version) and the
-- "ignore an older version" check. Bookkeeping, served by no door.
CREATE TABLE metric_rule_source (
  repository_id        text        PRIMARY KEY,
  project_id           text        NOT NULL,
  repo_name            text        NOT NULL,
  version              text        NOT NULL,      -- the calver the files were read at
  commit_sha           text,                      -- Git-Commit-Sha of the observability.yml read
  application          text,                      -- null when the repository deploys nothing
  application_declared boolean     NOT NULL,      -- deployments.yml named `application:` itself
  deploys              boolean     NOT NULL,      -- a deployments.yml exists at the tag
  loaded_at            timestamptz NOT NULL
);

CREATE TABLE metric_rule (
  repository_id  text             NOT NULL REFERENCES metric_rule_source ON DELETE CASCADE,
  rule_id        text             NOT NULL,      -- [a-z0-9-]+, unique in its file
  project_id     text             NOT NULL,
  repo_name      text             NOT NULL,
  application    text,                           -- whose _service/<application> bucket it reads
  version        text             NOT NULL,      -- the release it was declared at
  commit_sha     text,
  definition     jsonb            NOT NULL,      -- what the file said, as far as it could be read
  error          text,                           -- why the definition is INVALID; null when valid
  note           text,                           -- the last evaluation's remark, e.g. "repository deploys nothing"
  state          varchar(16)      NOT NULL,      -- OK | WARN | CRIT | NO_DATA | INVALID
  state_since    timestamptz      NOT NULL,
  last_value     double precision,               -- the last evaluation's aggregated value
  warming_up     boolean          NOT NULL DEFAULT false,
  covered_from   timestamptz,                    -- how far back the data the value came from reaches
  open_issue     text,                           -- the work ISSUE's qualified id (ticket qits-3215 pass 5)
  updated_at     timestamptz      NOT NULL,
  PRIMARY KEY (repository_id, rule_id)
);

CREATE INDEX metric_rule_state ON metric_rule (state, state_since DESC);

-- A rule's state changes, newest read first; the rule's page draws them. Deleted with the rule.
CREATE TABLE metric_rule_transition (
  repository_id text             NOT NULL,
  rule_id       text             NOT NULL,
  at            timestamptz      NOT NULL,
  from_state    varchar(16),                     -- null when the rule appeared
  to_state      varchar(16)      NOT NULL,
  value         double precision,
  PRIMARY KEY (repository_id, rule_id, at),
  FOREIGN KEY (repository_id, rule_id) REFERENCES metric_rule ON DELETE CASCADE
);

-- The points of the series some live rule reads, copied from ingest in batches (and seeded from the
-- buffer when a rule appears), kept for the longest live window plus a margin. Keyed like the
-- buffer: the bucket, the series (metric name + sorted attributes) and the point's own time.
CREATE TABLE metric_rule_point (
  source_key   text             NOT NULL,        -- _service/<application>
  series_key   text             NOT NULL,
  observed_at  timestamptz      NOT NULL,
  metric       text             NOT NULL,
  attributes   jsonb            NOT NULL,
  metric_type  varchar(32)      NOT NULL,        -- GAUGE | COUNTER | UP_DOWN_COUNTER | HISTOGRAM | EXPONENTIAL_HISTOGRAM
  temporality  varchar(16),                      -- DELTA | CUMULATIVE; null for a gauge
  value        double precision,                 -- a number point's value; a histogram's mean
  histogram    jsonb,                            -- the distribution of a histogram point
  PRIMARY KEY (source_key, series_key, observed_at)
);

CREATE INDEX metric_rule_point_read ON metric_rule_point (source_key, metric, observed_at);
CREATE INDEX metric_rule_point_age ON metric_rule_point (observed_at);
