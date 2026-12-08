-- Local/dev bootstrap: one database + owner role + app role per service (database-per-service, ADR-0004).
-- Runs once as the postgres superuser (docker-entrypoint-initdb.d). Passwords are for local use only;
-- real environments get credentials from the secrets manager (ADR-0013).

CREATE ROLE debezium LOGIN REPLICATION PASSWORD 'debezium';

CREATE ROLE payment_owner      LOGIN PASSWORD 'payment_owner';
CREATE ROLE payment_app        LOGIN PASSWORD 'payment_app';
CREATE ROLE ledger_owner       LOGIN PASSWORD 'ledger_owner';
CREATE ROLE ledger_app         LOGIN PASSWORD 'ledger_app';
CREATE ROLE merchant_owner     LOGIN PASSWORD 'merchant_owner';
CREATE ROLE merchant_app       LOGIN PASSWORD 'merchant_app';
CREATE ROLE notification_owner LOGIN PASSWORD 'notification_owner';
CREATE ROLE notification_app   LOGIN PASSWORD 'notification_app';

CREATE DATABASE payments      OWNER payment_owner;
CREATE DATABASE ledger        OWNER ledger_owner;
CREATE DATABASE merchants     OWNER merchant_owner;
CREATE DATABASE notifications OWNER notification_owner;

-- Lock each database to its own roles.
REVOKE ALL ON DATABASE payments, ledger, merchants, notifications FROM PUBLIC;
GRANT CONNECT ON DATABASE payments      TO payment_app, debezium;
GRANT CONNECT ON DATABASE ledger        TO ledger_app, debezium;
GRANT CONNECT ON DATABASE merchants     TO merchant_app, debezium;
GRANT CONNECT ON DATABASE notifications TO notification_app;

-- Runtime statement limits (ADR-0016, and the ledger snapshot lag argument in ADR-0022).
ALTER ROLE payment_app      SET statement_timeout = '2s';
ALTER ROLE ledger_app       SET statement_timeout = '5s';
ALTER ROLE merchant_app     SET statement_timeout = '2s';
ALTER ROLE notification_app SET statement_timeout = '2s';
ALTER ROLE payment_app      SET idle_in_transaction_session_timeout = '10s';
ALTER ROLE ledger_app       SET idle_in_transaction_session_timeout = '10s';

\connect payments
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO payment_app, debezium;
\connect ledger
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO ledger_app, debezium;
\connect merchants
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO merchant_app, debezium;
\connect notifications
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO notification_app;
