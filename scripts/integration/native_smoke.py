#!/usr/bin/env python3
"""Boot a native server executable against a MariaDB and prove the paths a native image breaks most easily.

Usage: native_smoke.py <executable> <jdbc-url> <db-password>

Checks, in order: the process stays up and `/actuator/health` reports UP (Tomcat, Flyway migrations, Hibernate), the bootstrap
administrator can sign in (Argon2, Spring Security, JPA queries) and an authenticated API call succeeds (MVC, Kotlin
reflection, serialization). Exits non-zero with the process output on the first failure.
"""
import json
import os
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import uuid

BASE = "http://127.0.0.1:8080"
HEADERS = {"X-ModSync-Protocol": "1", "X-ModSync-Version": "0.2.0", "Content-Type": "application/json"}
BOOTSTRAP_PASSWORD = "native-smoke-bootstrap-password"


def call(path, method="GET", body=None, token=None):
    headers = {**HEADERS, **({"Authorization": "Bearer " + token} if token else {})}
    data = None if body is None else json.dumps(body).encode()
    with urllib.request.urlopen(urllib.request.Request(BASE + path, data=data, method=method, headers=headers), timeout=20) as response:
        return response.status, response.read()


def wait_for_health(process, seconds):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise SystemExit(f"server exited early with {process.returncode}")
        try:
            status, body = call("/actuator/health")
            if status == 200 and json.loads(body).get("status") == "UP":
                return
        except (urllib.error.URLError, ConnectionError, TimeoutError, json.JSONDecodeError):
            pass
        time.sleep(1)
    raise SystemExit("health did not report UP in time")


def main(executable, url, password):
    with tempfile.TemporaryDirectory() as tmp:
        secret = os.path.join(tmp, "bootstrap")
        with open(secret, "w", encoding="utf-8") as handle:
            handle.write(BOOTSTRAP_PASSWORD)
        env = {**os.environ, "MODSYNC_DB_URL": url, "MODSYNC_DB_PASSWORD": password, "MODSYNC_SESSION_COOKIE_SECURE": "false",
               "MODSYNC_BOOTSTRAP_PASSWORD_FILE": secret}
        log = os.path.join(tmp, "server.log")
        with open(log, "wb") as out:
            process = subprocess.Popen([os.path.abspath(executable)], env=env, stdout=out, stderr=subprocess.STDOUT)
            try:
                wait_for_health(process, 90)
                _, body = call("/api/v1/auth/login", "POST", {"username": "admin", "password": BOOTSTRAP_PASSWORD, "deviceId": str(uuid.uuid4())})
                token = json.loads(body)["token"]
                status, _ = call("/api/v1/devices", token=token)
                if status != 200:
                    raise SystemExit(f"authenticated call returned {status}")
                print("native smoke: health UP, login and an authenticated call succeeded")
            except BaseException:
                process.kill()
                out.flush()
                print(open(log, encoding="utf-8", errors="replace").read()[-6000:], file=sys.stderr)
                raise
            finally:
                process.terminate()
                process.wait(timeout=30)


if __name__ == "__main__":
    main(*sys.argv[1:4])
