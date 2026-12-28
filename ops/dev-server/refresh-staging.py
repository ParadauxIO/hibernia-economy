#!/usr/bin/env python3
"""Snapshot/restore the four staging databases. See staging-refresh.md."""
import argparse
import base64
import datetime as dt
from contextlib import ExitStack
import fcntl
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import subprocess as sp
import time
import uuid
from urllib.parse import urlsplit

SCHEMAS = ("s80037_economy", "s80037_chestshops", "s80037_realty", "s80037_luckperms")
REPO = Path(__file__).resolve().parents[2]
CONFIGS = ("Treasury/config.yml", "ChestShopDatabase/database-settings.yml", "Realty/database.yml",
           "LuckPerms/config.yml")


def run(argv, **kw):
    return sp.run([str(x) for x in argv], check=True, **kw)


def now():
    return dt.datetime.now(dt.timezone.utc).isoformat()


def digest(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def cnf(resources, values):
    # Anonymous Linux memory, never a credential file in the filesystem.
    # Keep the descriptor private except for explicitly selected MariaDB children.
    fd = os.memfd_create("staging-client", os.MFD_CLOEXEC)
    resources.callback(os.close, fd)
    os.fchmod(fd, 0o600)
    # MariaDB option-file escaping, not shell quoting. Credentials never enter argv.
    def quote(v):
        return '"' + str(v).replace('\\', '\\\\').replace('"', '\\"').replace('\n', '\\n').replace('\r', '\\r') + '"'
    with os.fdopen(os.dup(fd), "w", encoding="utf-8") as stream:
        stream.write("[client]\n" + "".join(f"{k}={quote(v)}\n" for k, v in values.items()))
    return fd


def query(connection, sql, schema=None):
    args = ["mariadb", f"--defaults-file=/proc/self/fd/{connection}", "--connect-timeout=15", "--batch", "--skip-column-names"]
    if schema:
        args.append(schema)
    return run(args, input=sql, text=True, capture_output=True, pass_fds=(connection,)).stdout.strip()


def production_connections(root, resources, no_tls=False):
    import yaml  # python3-yaml; only needed for reading production plugin configs
    result = {}
    for schema, filename in zip(SCHEMAS, CONFIGS):
        data = yaml.safe_load((root / filename).read_text())
        if "database" in data and isinstance(data["database"], dict):
            d = data["database"]
            host, port, name = d["host"], d.get("port", 3306), d["database"]
        elif "data" in data and isinstance(data["data"], dict):
            # LuckPerms: address is "host" or "host:port".
            d = data["data"]
            host, _, port = d["address"].partition(":")
            port, name = int(port or 3306), d["database"]
        else:
            d = data
            url = urlsplit(d["url"].removeprefix("jdbc:"))
            if url.scheme not in ("mysql", "mariadb"):
                raise ValueError(f"Unsupported database URL in {filename}")
            host, port, name = url.hostname, url.port or 3306, url.path.lstrip("/")
        if name != schema or host in ("localhost", "127.0.0.1", "::1"):
            raise ValueError(f"Expected production {schema} in {filename}")
        options = {
            "host": host, "port": port, "user": d["username"],
            "password": d["password"], "protocol": "tcp",
        }
        if no_tls:
            options["skip-ssl"] = "1"
        else:
            options.update({"ssl": "1", "ssl-verify-server-cert": "1"})
        result[schema] = cnf(resources, options)
    return result


def snapshot(destination, connections, kind):
    destination.mkdir(mode=0o700, parents=True, exist_ok=False)
    manifest = {"format": 1, "kind": kind, "started_at": now(), "databases": {}}
    for schema in SCHEMAS:
        c = connections[schema]
        engines = query(c, "SELECT DISTINCT ENGINE FROM information_schema.TABLES "
                        f"WHERE TABLE_SCHEMA='{schema}' AND TABLE_TYPE='BASE TABLE'")
        if kind == "production" and any(e != "InnoDB" for e in engines.splitlines()):
            raise ValueError(f"{schema}: non-InnoDB tables need a coordinated backup window")
        # Events are deliberately unsupported: never silently omit or enable jobs.
        events = query(c, f"SELECT COUNT(*) FROM information_schema.EVENTS WHERE EVENT_SCHEMA='{schema}'")
        if events != "0":
            raise ValueError(f"{schema}: scheduled events require an explicit staging policy")
        started = now()
        print(f"Exporting {schema}...", flush=True)
        path = destination / f"{schema}.sql"
        with path.open("wb") as out:
            run(["mariadb-dump", f"--defaults-file=/proc/self/fd/{c}", "--single-transaction", "--quick",
                 "--routines", "--triggers", "--hex-blob", "--skip-lock-tables", schema], stdout=out, pass_fds=(c,))
        manifest["databases"][schema] = {
            "sha256": digest(path), "bytes": path.stat().st_size,
            "started_at": started, "finished_at": now(),
            "server_version": query(c, "SELECT VERSION()"),
            "defaults": query(c, "SELECT DEFAULT_CHARACTER_SET_NAME, DEFAULT_COLLATION_NAME "
                              f"FROM information_schema.SCHEMATA WHERE SCHEMA_NAME='{schema}'").split("\t"),
            "objects": objects(c, schema),
        }
        print(f"Exported {schema}: {path.stat().st_size:,} bytes", flush=True)
    manifest["finished_at"] = now()
    # Only a complete snapshot has a manifest. Never restore partial exports.
    (destination / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"Snapshot complete: {destination}", flush=True)
    return manifest


def objects(connection, schema):
    return query(connection, f"""SELECT CONCAT('table:', TABLE_NAME, ':', TABLE_TYPE) FROM information_schema.TABLES WHERE TABLE_SCHEMA='{schema}'
UNION ALL SELECT CONCAT('trigger:', TRIGGER_NAME) FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA='{schema}'
UNION ALL SELECT CONCAT('routine:', ROUTINE_NAME, ':', ROUTINE_TYPE) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA='{schema}'
ORDER BY 1;
""")


def validate_snapshot(path):
    manifest = json.loads((path / "manifest.json").read_text())
    if manifest.get("format") != 1 or set(manifest["databases"]) != set(SCHEMAS):
        raise ValueError("Unexpected snapshot format or database allowlist")
    for schema in SCHEMAS:
        defaults = manifest["databases"][schema]["defaults"]
        if len(defaults) != 2 or not all(re.fullmatch(r"[a-zA-Z0-9_]+", x) for x in defaults):
            raise ValueError(f"Invalid schema defaults: {schema}")
        if digest(path / f"{schema}.sql") != manifest["databases"][schema]["sha256"]:
            raise ValueError(f"Checksum mismatch: {schema}")
    return manifest


def maintenance_check(server, context, connection):
    env = dict(os.environ, SERVER_DIR=str(server))
    status = json.loads(run(["node", server / "dev-deploy/agent.mjs", "ctl", "status"],
                            env=env, capture_output=True, text=True).stdout)
    if not status["paused"] or status["serverRunning"] or status["busy"]:
        raise ValueError("Pause the deployment agent before restoring")
    for name in ("treasury-rest-api", "economy-explorer"):
        deployment = json.loads(run(["kubectl", "--context", context, "-n", "development", "get",
                                    "deployment", name, "-o", "json"], capture_output=True, text=True).stdout)
        if deployment["spec"].get("replicas", 1) != 0 or deployment.get("status", {}).get("replicas", 0) != 0:
            raise ValueError(f"Scale development/{name} to zero and wait for its pods to terminate")
    actual = query(connection, "SELECT @@datadir")
    if Path(actual).resolve() != (server / ".sandbox/mariadb").resolve():
        raise ValueError("Target is not the clone's sandbox MariaDB datadir")
    if query(connection, "SELECT @@event_scheduler") != "OFF":
        raise ValueError("Sandbox event_scheduler must be OFF")
    others = query(connection, "SELECT COUNT(*) FROM information_schema.PROCESSLIST "
                   "WHERE ID <> CONNECTION_ID() AND USER NOT IN ('system user', 'event_scheduler')")
    if others != "0":
        raise ValueError("Other database clients are connected; stop staging writers first")


DEFINER = re.compile(rb"DEFINER\s*=\s*`(?:``|[^`])*`@`(?:``|[^`])*`")


def localize_line(line):
    # Only generated DDL lines, never INSERT values (which can contain this text).
    if re.match(rb"^(?:/\*!\d+\s+)?(?:CREATE\b|DEFINER\b)", line):
        return DEFINER.sub(b"DEFINER=CURRENT_USER", line)
    return line


def import_dump(connection, schema, path, defaults):
    # Stream so large ledger snapshots do not have to fit in memory. Dump order
    # restores rows before triggers, preventing balance triggers firing twice.
    charset, collation = defaults
    query(connection, f"DROP DATABASE IF EXISTS `{schema}`; CREATE DATABASE `{schema}` CHARACTER SET {charset} COLLATE {collation};")
    with sp.Popen(["mariadb", f"--defaults-file=/proc/self/fd/{connection}", "--binary-mode", schema], stdin=sp.PIPE, pass_fds=(connection,)) as p:
        try:
            total = path.stat().st_size
            consumed = 0
            report_at = 256 * 1024 * 1024
            with path.open("rb") as source:
                for line in source:
                    p.stdin.write(localize_line(line))
                    consumed += len(line)
                    if consumed >= report_at:
                        print(f"{schema}: {consumed * 100 // total}% of SQL streamed", flush=True)
                        report_at = consumed + 256 * 1024 * 1024
            p.stdin.close()
            if p.wait() != 0:
                raise RuntimeError(f"Import failed: {schema}")
        finally:
            if p.poll() is None:
                p.terminate()


# Credentials, webhook signing keys, addresses, contacts and undelivered events. Children first:
# most of them reference developer_app.
DEVELOPER_APP_TABLES = (
    "developer_app_version", "developer_terms_acceptance", "developer_app_credential",
    "developer_app_address", "developer_app_domain", "developer_app_link", "developer_app_grant",
    "developer_app_event", "developer_app_webhook", "developer_app", "api_activity",
    "api_address_usage")
# Tables sanitize() empties or rewrites; the rest of the economy schema is copied as is.
CLEARED_TABLES = frozenset((
    "webhook_delivery", "webhook_subscription", "explorer_link_code", "explorer_identity",
    "explorer_identity_review", "explorer_identity_backup_v63", "explorer_password_recovery",
    "api_keys", "firm_transfer_requests", "webhook_cursor", "explorer_audit",
    "external_announcement_cursor", *DEVELOPER_APP_TABLES))
# Reviewed as holding no credentials, webhook targets or personal identifiers beyond what the
# ledger itself carries. A table that is in neither set stops the refresh until it is reviewed
# and added to one of them (ADT-289).
COPIED_TABLES = frozenset("""
account_access account_balances_mat account_group_access account_redirects accounts
chestshop_preview_preference chestshop_sale chestshop_shop direct_debit_collection
direct_debit_intervention direct_debit_mandate economy_config economy_players explorer_gov_unit
explorer_gov_unit_account explorer_group explorer_group_capability explorer_group_member
explorer_group_sync explorer_lp_group_member explorer_role explorer_role_definition
explorer_role_permission explorer_rollup_account_day explorer_rollup_coverage
explorer_rollup_economy_day explorer_rollup_gov_recipient_day explorer_rollup_hour_heatmap
explorer_rollup_item_day explorer_rollup_pair_day explorer_rollup_pair_month explorer_rollup_run
explorer_rollup_tax_bracket_day explorer_rollup_type_day explorer_snapshot_wealth_day
explorer_watchlist feature_flags firm firm_access_cutover firm_access_history
firm_access_migration firm_accounts firm_action firm_creation_lock firm_employee firm_invites
firm_node_grant firm_properties firm_role firm_role_permission firm_shop_alias_reservations
government_fines government_key_event government_key_limit_change government_key_payment
government_key_policy government_payroll government_payroll_payment ledger_postings ledger_txn_tax ledger_txn_volume
ledger_txns name_claim_events name_claims api_rate_limit_override treasury_wrapped
business_wrapped business_wrapped_opened
""".split())


def sanitize(connection, extra_known=frozenset()):
    schema = SCHEMAS[0]
    tables = set(query(connection, "SELECT table_name FROM information_schema.tables "
                                   "WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE'", schema).splitlines())
    unknown = sorted(tables - CLEARED_TABLES - COPIED_TABLES - set(extra_known) - {"flyway_schema_history"})
    if unknown:
        raise ValueError("Tables not reviewed for the staging copy (add them to COPIED_TABLES or "
                         "CLEARED_TABLES in refresh-staging.py): " + ", ".join(unknown))
    statements = []
    for table in ("webhook_delivery", "webhook_subscription", "explorer_link_code", "explorer_identity",
                  "explorer_identity_review", "explorer_identity_backup_v63", "explorer_password_recovery",
                  *DEVELOPER_APP_TABLES):
        if table in tables:
            statements.append(f"DELETE FROM `{table}`;")
    if "api_keys" in tables:
        statements.append("DELETE FROM api_keys;")
    if "firm_transfer_requests" in tables:
        statements.append("UPDATE firm_transfer_requests SET status='EXPIRED' WHERE status IN ('PENDING','CONFIRMED');")
        statements.append("UPDATE firm_transfer_requests SET token=SHA2(UUID(),256);")
    if "webhook_cursor" in tables:
        statements.append("UPDATE webhook_cursor SET last_dispatched_txn_id=(SELECT COALESCE(MAX(txn_id),0) FROM ledger_txns);")
    if "external_announcement_cursor" in tables:
        # The task recreates the row at the newest transaction, so nothing copied is announced.
        statements.append("DELETE FROM external_announcement_cursor;")
    if "explorer_audit" in tables:
        statements.append("UPDATE explorer_audit SET source_ip = NULL;")
    query(connection, "START TRANSACTION;\n" + "\n".join(statements) + "\nCOMMIT;", schema)


def service_identity_sql(token, signing_secret):
    """Validate the environment's existing token and reconstruct its DB identity."""
    try:
        header64, claims64, signature64 = token.split('.')
        decode = lambda s: base64.urlsafe_b64decode(s + '=' * (-len(s) % 4))
        header, claims = json.loads(decode(header64)), json.loads(decode(claims64))
        key = (base64.b64decode(signing_secret[7:], validate=True) if signing_secret.startswith('base64:')
               else hashlib.sha256(signing_secret.encode()).digest())
        expected = hmac.new(key, f'{header64}.{claims64}'.encode(), hashlib.sha256).digest()
        if len(key) < 32 or header.get('alg') != 'HS256' or not hmac.compare_digest(expected, decode(signature64)):
            raise ValueError()
        kid, issued, expires = int(header['kid']), int(claims['iat']), int(claims['exp'])
        owner, jti = uuid.UUID(claims['sub']).hex, str(uuid.UUID(claims['jti']))
        if claims.get('type') != 'SERVICE' or kid <= 0 or issued > time.time() + 60 or expires <= time.time():
            raise ValueError()
        if claims.get('acc') is not None or claims.get('firm') is not None:
            raise ValueError()
    except (ValueError, KeyError, TypeError):
        raise ValueError('Existing staging SERVICE token is invalid, expired, or signed by a different secret') from None
    return ("SET time_zone='+00:00'; INSERT INTO api_keys "
            "(key_id,key_type,account_id,firm_id,owner_uuid_bin,jwt_id,issued_at,expires_at,revoked) "
            f"VALUES ({kid},'SERVICE',NULL,NULL,UNHEX('{owner}'),'{jti}',FROM_UNIXTIME({issued}),FROM_UNIXTIME({expires}),0);")


def load_service_identity(server, context):
    secret = json.loads(run(['kubectl', '--context', context, '-n', 'development', 'get',
                             'secret', 'economy-dev-server', '-o', 'json'], capture_output=True, text=True).stdout)
    token = base64.b64decode(secret['data']['TREASURY_ADMIN_TOKEN']).decode()
    signing = required_secret('TREASURY_API_JWT')
    if token != required_secret('TREASURY_ADMIN_TOKEN'):
        raise ValueError('Cluster service token differs from Infisical; wait for secret synchronization')
    return service_identity_sql(token, signing)


def restore_service_identity(connection, server, context):
    sql = load_service_identity(server, context)
    if query(connection, 'SELECT COUNT(*) FROM api_keys', SCHEMAS[0]) != '0':
        raise ValueError('Refusing to restore service identity before copied API keys have been cleared')
    query(connection, sql, SCHEMAS[0])
    print('Restored existing staging service identity; authoritative secrets unchanged', flush=True)


def migration_preflight(connection):
    """Data assumptions from wiki/release-runbook.md, before upgrading V15."""
    schema = SCHEMAS[0]
    tables = set(query(connection, "SHOW TABLES", schema).splitlines())
    checks = []
    if "firm_players" in tables:
        checks.append(("player names collide", "SELECT COUNT(*) FROM (SELECT 1 FROM firm_players GROUP BY LOWER(current_name) HAVING COUNT(*)>1) t"))
    if "account_members" in tables:
        checks.append(("duplicate account members", "SELECT COUNT(*) FROM (SELECT 1 FROM account_members GROUP BY account_id, member_uuid_bin HAVING COUNT(*)>1) t"))
    if {"account_members", "account_authorizers"} <= tables:
        checks.append(("active authorizers without members", "SELECT COUNT(*) FROM account_authorizers au LEFT JOIN account_members m ON m.account_id=au.account_id AND m.member_uuid_bin=au.authorizer_uuid_bin AND m.left_at IS NULL WHERE au.revoked_at IS NULL AND m.account_id IS NULL"))
    checks.append(("duplicate system account names", "SELECT COUNT(*) FROM (SELECT 1 FROM accounts WHERE account_type='SYSTEM' GROUP BY display_name HAVING COUNT(*)>1) t"))
    for label, sql in checks:
        count = query(connection, sql, schema)
        if count != "0":
            raise ValueError(f"Migration preflight failed: {label}: {count}")


def required_secret(name):
    value = os.environ.get(name)
    if not value:
        raise ValueError(f"Missing {name}; run through infisical_secrets.py staging")
    return value


def restore(args, resources):
    manifest = validate_snapshot(args.snapshot)
    expected = "rollback" if args.rollback else "production"
    if manifest["kind"] != expected:
        raise ValueError(f"Expected a {expected} snapshot")
    server = args.server_dir.resolve()
    password = required_secret("SANDBOX_DB_PASSWORD")
    connection = cnf(resources, {"host": "127.0.0.1", "port": 33306,
        "user": "sandbox", "password": password, "protocol": "tcp", "skip-ssl": "1"})
    maintenance_check(server, args.kube_context, connection)
    if not args.rollback:
        load_service_identity(server, args.kube_context)  # Fail before replacing data if credentials need rotation.
    deployed = json.loads((server / "dev-deploy/state.json").read_text())["deployed"]["sha"]
    checkout = server / "dev-deploy/repo"
    commit = run(["git", "rev-parse", "HEAD"], cwd=checkout, capture_output=True, text=True).stdout.strip()
    dirty = run(["git", "status", "--porcelain"], cwd=checkout, capture_output=True, text=True).stdout.strip()
    if commit != deployed or dirty:
        raise ValueError("Agent migration checkout must be clean and match the deployed plugin commit")
    if args.rollback and manifest.get("deployed_commit") != deployed:
        raise ValueError("Rollback requires the plugin commit recorded with that snapshot")
    lock_path = server / ".sandbox/staging-refresh.lock"
    with lock_path.open("w") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise ValueError("Another staging refresh is running") from None
        backup = args.backup_dir.resolve()
        saved = snapshot(backup, dict.fromkeys(SCHEMAS, connection), "rollback")
        saved["deployed_commit"] = deployed
        (backup / "manifest.json").write_text(json.dumps(saved, indent=2) + "\n")
        maintenance_check(server, args.kube_context, connection)
        print(f"Rollback snapshot: {backup}. Services will remain paused.", flush=True)
        for schema in SCHEMAS:
            print(f"Restoring {schema}...", flush=True)
            metadata = manifest["databases"][schema]
            import_dump(connection, schema, args.snapshot / f"{schema}.sql", metadata["defaults"])
            if objects(connection, schema) != metadata["objects"]:
                raise ValueError(f"Restored objects do not match the snapshot: {schema}")
        if not args.rollback:
            migration_preflight(connection)
            sanitize(connection)
            env = dict(os.environ, FLYWAY_URL="jdbc:mysql://127.0.0.1:33306/s80037_economy",
                       FLYWAY_SCHEMA=SCHEMAS[0], FLYWAY_USER="sandbox", FLYWAY_PASSWORD=password)
            run(["bash", "./gradlew", "--no-daemon", ":economy-flyway:flywayMigrate",
                 ":economy-flyway:flywayValidate"], cwd=checkout, env=env)
            sanitize(connection)
            restore_service_identity(connection, server, args.kube_context)
        print("Checking ledger invariants...", flush=True)
        result = query(connection, (REPO / "ops/money-invariants.sql").read_text(), SCHEMAS[0])
        if not result.startswith("OK\t"):
            raise ValueError(f"Ledger verification failed: {result}")
        run(["node", server / "sandbox-config.mjs", "--check"])
        receipt = {"completed_at": now(), "snapshot": str(args.snapshot.resolve()),
                   "backup": str(backup), "rollback": args.rollback, "invariants": result,
                   "commit": commit}
        (backup / "restore-result.json").write_text(json.dumps(receipt, indent=2) + "\n")
        print("Restore verified. Keep writers paused until matching plugins and staging credentials are ready.")


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    take = sub.add_parser("snapshot", help="Read production configs and export allowlisted DBs")
    take.add_argument("--source-config-root", type=Path, required=True)
    take.add_argument("--output", type=Path, required=True)
    take.add_argument("--source-no-tls", action="store_true", help="Explicitly allow a production DB server without TLS")
    put = sub.add_parser("restore", help="Replace paused local staging DBs; always save a rollback snapshot")
    put.add_argument("--snapshot", type=Path, required=True)
    put.add_argument("--backup-dir", type=Path, required=True)
    put.add_argument("--server-dir", type=Path, default=Path.home() / "democracycraft-clone")
    put.add_argument("--kube-context", required=True)
    put.add_argument("--rollback", action="store_true", help="Restore a rollback snapshot without sanitizing or migrating")
    args = parser.parse_args()
    with ExitStack() as resources:
        if args.command == "snapshot":
            snapshot(args.output.resolve(), production_connections(args.source_config_root, resources, args.source_no_tls), "production")
        else:
            restore(args, resources)


if __name__ == "__main__":
    try:
        main()
    except sp.CalledProcessError as error:
        # Captured stderr may contain SQL/credentials. Do not echo it wholesale.
        raise SystemExit(f"{Path(error.cmd[0]).name} failed (exit {error.returncode}); services were not resumed")
    except (ValueError, RuntimeError, OSError) as error:
        raise SystemExit(str(error))
