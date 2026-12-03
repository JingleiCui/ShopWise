"""Rehearse PostgreSQL point-in-time recovery on a disposable loopback ShopWise instance."""

import argparse
from datetime import datetime, timezone
import os
from pathlib import Path
import secrets
import shlex
import shutil
import socket
import subprocess
import sys
import time
from uuid import uuid4

from dev import ROOT, read_env
from local_validation import Client, write_json


def shell_line(args):
    parts = [str(item).replace("\\", "/") for item in args]
    return subprocess.list2cmdline(parts) if os.name == "nt" else shlex.join(parts)


def literal(text):
    return "'" + text.replace("'", "''") + "'"


def wait_until(probe, timeout=60):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        try:
            result = probe()
            if result:
                return result
        except (OSError, ValueError, RuntimeError, subprocess.CalledProcessError):
            pass
        time.sleep(.5)
    raise RuntimeError("readiness check timed out")


def wal_copy(source, target):
    origin, destination = Path(source), Path(target)
    if not origin.is_file():
        return 1
    temp = destination.with_name(destination.name + ".part")
    shutil.copyfile(origin, temp)
    temp.replace(destination)
    return 0


def run(args):
    ports = [args.db_port, args.api_port, args.agent_port, args.web_port]
    if len(set(ports)) != len(ports):
        raise ValueError("Each test service must have a separate port")
    for port in ports:
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", port))

    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=False)
    archive = out / "wal"
    archive.mkdir()
    source, restored = out / "source", out / "restored"
    password = secrets.token_urlsafe(24)
    env = {**read_env(ROOT / ".env.local"), **os.environ, "DB_USER": "shopwise", "DB_PASSWORD": password,
           "PGPASSWORD": password, "SHOPWISE_LOCAL_FIXTURES": "true", "SHOPWISE_DEMO_ORDERS": "false",
           "AGENT_MODE": "offline", "SHOPIFY_ENABLED": "false", "EBAY_ENABLED": "false"}
    env["DB_URL"] = f"jdbc:postgresql://127.0.0.1:{args.db_port}/shopwise"
    env["DATABASE_URL"] = f"postgresql://shopwise:{password}@127.0.0.1:{args.db_port}/shopwise"
    suffix = ".exe" if os.name == "nt" else ""

    def pg(name, *arguments, capture=False):
        cmd = [str(args.pg_bin / (name + suffix)), *map(str, arguments)]
        output = {"capture_output": True} if capture else {"stdout": subprocess.DEVNULL, "stderr": subprocess.DEVNULL}
        return subprocess.run(cmd, env=env, check=True, stdin=subprocess.DEVNULL, text=True, encoding="utf-8",
                              errors="replace", timeout=100, **output).stdout

    params = ["-h", "127.0.0.1", "-p", args.db_port, "-U", "shopwise"]
    def sql(statement):
        return pg("psql", *params, "-d", "shopwise", "-XAtq", "-v", "ON_ERROR_STOP=1", "-c", statement, capture=True).strip()

    def start_db(directory):
        pg("pg_ctl", "-D", directory, "-l", out / (directory.name + ".log"), "-o",
           f"-h 127.0.0.1 -p {args.db_port}", "-w", "-t", "45", "start")

    dev = [sys.executable, str(ROOT / "scripts/dev.py")]
    project = "shopwise-recovery-" + uuid4().hex[:8]
    options = ["--project", project, "--db-mode", "external", "--db-port", str(args.db_port),
               "--api-port", str(args.api_port), "--agent-port", str(args.agent_port), "--web-port", str(args.web_port)]
    app = None
    def start_app(label):
        nonlocal app
        with (out / f"app-{label}.log").open("wb") as log:
            app = subprocess.Popen([*dev, "start", *options], cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT)
        def ready():
            if app.poll() is not None:
                raise AssertionError(f"ShopWise exited. See app-{label}.log")
            return (Client(args.web_port).get("/api/health/ready").get("status") == "UP"
                    and Client(args.agent_port).get("/health").get("status") == "ok")
        wait_until(ready, timeout=70)

    def stop_app():
        nonlocal app
        if app is not None and app.poll() is None:
            subprocess.run([*dev, "stop", *options], cwd=ROOT, env=env, capture_output=True, check=True, timeout=25)
            app.wait(timeout=15)
        app = None

    active_db = None
    try:
        password_file = out / "init-password"
        password_file.write_text(password + "\n", encoding="utf-8")
        try:
            pg("initdb", "-D", source, "-U", "shopwise", "--encoding=UTF8", "--locale=C",
               "--auth=scram-sha-256", f"--pwfile={password_file}", capture=True)
        finally:
            password_file.unlink(missing_ok=True)
        copier = [sys.executable, __file__, "--copy-wal"]
        with (source / "postgresql.auto.conf").open("a", encoding="utf-8") as settings:
            settings.write("\nwal_level = replica\narchive_mode = on\narchive_command = "
                           + literal(shell_line([*copier, "%p", archive / "%f"])) + "\n")
        active_db = source
        start_db(source)
        pg("createdb", *params, "shopwise", capture=True)
        start_app("source")
        pg("pg_basebackup", *params, "-D", restored, "--wal-method=stream", "--checkpoint=fast", capture=True)

        buyer = Client(args.web_port).login()
        selection = buyer.turn("帮我找预算300元的耳机", "cedar")
        assert selection.get("offers"), "source public catalog unavailable"
        task_id = selection["taskId"]

        def buy():
            quote = buyer.json("/api/v1/local/quotes", {"requestId": str(uuid4()), "skuId": "cedar-electronics-01-1",
                                                       "quantity": 1, "city": "杭州"})
            return quote["id"], buyer.json(f"/api/v1/local/quotes/{quote['id']}/confirm", {})["orderId"]

        quote, retained = buy()
        marked = float(sql("select extract(epoch from clock_timestamp()) from pg_create_restore_point('shopwise_acceptance')"))
        _, lost = buy()
        segment = sql("select pg_walfile_name(pg_current_wal_lsn())")
        sql("select pg_switch_wal()")
        wait_until(lambda: (archive / segment).is_file(), timeout=60)
        outage = time.time()
        outage_start = time.monotonic()
        pg("pg_ctl", "-D", source, "-m", "immediate", "-w", "stop", capture=True)
        active_db = None
        stop_app()

        with (restored / "postgresql.auto.conf").open("a", encoding="utf-8") as settings:
            settings.write("\narchive_mode = off\nrecovery_target_name = 'shopwise_acceptance'\n"
                           "recovery_target_action = 'promote'\nrecovery_target_timeline = 'current'\nrestore_command = "
                           + literal(shell_line([*copier, archive / "%f", "%p"])) + "\n")
        (restored / "recovery.signal").touch()
        active_db = restored
        start_db(restored)
        wait_until(lambda: sql("select pg_is_in_recovery()") == "f")
        start_app("restored")
        assert buyer.get(f"/api/v1/local/orders/{retained}")["status"] == "PAID"
        assert buyer.request(f"/api/v1/local/orders/{lost}")[0] == 404
        assert buyer.get(f"/api/v1/assistant/tasks/{task_id}?shopId=cedar")["offers"] == selection["offers"]
        assert buyer.turn("预算改到200元", "cedar", taskId=task_id)["filters"].get("budget") == 200
        assert buyer.json(f"/api/v1/local/quotes/{quote}/confirm", {})["orderId"] == retained
        assert Client(args.web_port).login("buyer2").request(f"/api/v1/local/orders/{retained}")[0] == 404
        assert sql(f"select count(*) from local_order_event where order_id={literal(retained)}") == "1"
        result = {"at": datetime.now(timezone.utc).isoformat(), "method": "PostgreSQL-17 physical base backup and WAL PITR",
                  "rpoSeconds": round(outage - marked, 2), "rtoSeconds": round(time.monotonic() - outage_start, 2),
                  "restorePoint": "shopwise_acceptance", "retainedOrder": retained, "expectedLaterOrderMissing": lost,
                  "verified": ["health", "owner", "task snapshot", "LangGraph checkpoint follow-up", "quote replay", "single payment event"]}
        result["passed"] = result["rpoSeconds"] <= 900 and result["rtoSeconds"] <= 7200
        write_json(out / "result.json", result)
        print(result)
        return int(not result["passed"])
    finally:
        try:
            stop_app()
        finally:
            if active_db and (active_db / "postmaster.pid").is_file():
                pg("pg_ctl", "-D", active_db, "-m", "fast", "-w", "stop", capture=True)


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[1] == "--copy-wal":
        raise SystemExit(wal_copy(sys.argv[2], sys.argv[3]))
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--pg-bin", type=Path, required=True)
    cli.add_argument("--output", type=Path, required=True)
    cli.add_argument("--db-port", type=int, default=27439)
    cli.add_argument("--api-port", type=int, default=29081)
    cli.add_argument("--agent-port", type=int, default=29082)
    cli.add_argument("--web-port", type=int, default=27173)
    raise SystemExit(run(cli.parse_args()))
