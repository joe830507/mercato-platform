"""Run the local staff import and then the IAM-enabled application."""

import http.client
import ipaddress
import json
import os
from pathlib import Path
import re
import socket
import subprocess
import sys
from urllib.parse import urlencode
from uuid import UUID


JAR = Path(__file__).resolve().parents[2] / "mercato-core/app/target/mercato-app-0.1.0-SNAPSHOT-exec.jar"


class SetupError(Exception):
    """Only use locally constructed hints, never response or exception text."""


def port(name, default):
    value = os.getenv(name, str(default))
    if not re.fullmatch("[1-9][0-9]{0,4}", value) or int(value) > 65535:
        raise SetupError(f"Invalid {name}. Use a decimal port from 1 to 65535.")
    return value


def local_settings():
    kc = port("KEYCLOAK_PORT", 8180)
    if any(not ipaddress.ip_address(addr[0]).is_loopback
           for *_, addr in socket.getaddrinfo("localhost", int(kc))):
        raise SetupError("localhost must resolve only to loopback addresses.")
    # Build from scratch. In particular, do not inherit relaxed Spring bindings,
    # JVM options, proxies, logging configuration or the master credentials.
    env = {k: os.environ[k] for k in ("SystemRoot", "TEMP", "TMP") if k in os.environ}
    env.update(
        SERVER_ADDRESS="127.0.0.1",
        SERVER_PORT=port("SERVER_PORT", 8080),
        MERCATO_DB_URL=f"jdbc:postgresql://127.0.0.1:{port('POSTGRES_PORT', 5432)}/mercato",
        MERCATO_REDIS_HOST="127.0.0.1",
        MERCATO_REDIS_PORT=port("REDIS_PORT", 6379),
        SPRING_CONFIG_LOCATION="classpath:/application.yml",
    )
    for name in ("MERCATO_DB_USERNAME", "MERCATO_DB_PASSWORD"):
        if name in os.environ:
            env[name] = os.environ[name]
    for realm in ("staff", "buyer"):
        env[f"MERCATO_{realm.upper()}_ISSUER_URI"] = f"http://localhost:{kc}/realms/mercato-{realm}"
    for key in os.environ:
        if key.startswith(("MERCATO_", "KEYCLOAK_", "SPRING_")) and key.endswith(
                ("_URL", "_URI", "_HOST", "_ENDPOINT", "_ADDRESS", "_BASE")) and os.environ[key] != env.get(key):
            if not re.fullmatch("[A-Za-z0-9_]+", key):
                raise SetupError("Remove the malformed endpoint override.")
            raise SetupError(f"Remove the forbidden endpoint override {key}.")
    return int(kc), env


def request(kc, path, *, form=None, token=None):
    # One connection to a literal address. No proxy, discovery or redirect handling.
    conn = http.client.HTTPConnection("127.0.0.1", kc, timeout=10)
    headers = {"Host": f"localhost:{kc}"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if form:
        headers["Content-Type"] = "application/x-www-form-urlencoded"
    try:
        conn.request("POST" if form else "GET", path, urlencode(form) if form else None, headers)
        response = conn.getresponse()
        if 300 <= response.status < 400:
            raise SetupError("Keycloak redirect refused. Check KEYCLOAK_PORT and the local hostname.")
        if form and response.status in (400, 401, 403):
            raise SetupError("Keycloak administrator login failed. Check KEYCLOAK_ADMIN and KEYCLOAK_ADMIN_PASSWORD.")
        if response.status != 200:
            raise SetupError("Keycloak request failed. Check the local realm and administrator permissions.")
        return json.load(response)
    except (OSError, http.client.HTTPException):
        raise SetupError("Cannot reach local Keycloak. Check container health and KEYCLOAK_PORT.") from None
    finally:
        conn.close()


def credentials(kc):
    token = request(kc, "/realms/master/protocol/openid-connect/token", form=dict(
        grant_type="password", client_id="admin-cli",
        username=os.getenv("KEYCLOAK_ADMIN", "admin"),
        password=os.getenv("KEYCLOAK_ADMIN_PASSWORD", "admin-local-dev-only"),
    ))["access_token"]
    result = {}
    for realm in ("staff", "buyer"):
        path = f"/admin/realms/mercato-{realm}/clients"
        for client in ("mercato-iam-sync", "mercato-audit-reader"):
            entries = request(kc, f"{path}?clientId={client}", token=token)
            if not entries:
                raise SetupError(f"Missing client {client} in mercato-{realm}. Check the realm setup in IAM.md.")
            entry, = entries
            if entry["clientId"] != client or not entry.get("serviceAccountsEnabled"):
                raise SetupError(f"Check service account settings for {client} in mercato-{realm}.")
            secret = request(kc, f"{path}/{UUID(entry['id'])}/client-secret", token=token)["value"]
            if not isinstance(secret, str) or not secret.strip():
                raise SetupError(f"Missing client secret for {client} in mercato-{realm}.")
            suffix = client.removeprefix("mercato-").replace("-", "_")
            result[f"MERCATO_{realm}_{suffix}_SECRET".upper()] = secret
    return result


def run():
    stage = "local configuration (check ports, JAVA_HOME and packaged jar)"
    try:
        kc, env = local_settings()
        if not os.getenv("JAVA_HOME"):
            raise SetupError("Set JAVA_HOME to the absolute path of JDK 25.")
        java = Path(os.environ["JAVA_HOME"]) / "bin" / ("java.exe" if os.name == "nt" else "java")
        if not java.is_absolute() or not java.is_file():
            raise SetupError("Java executable missing. Check JAVA_HOME points to JDK 25.")
        if not JAR.is_file():
            raise SetupError("Missing application jar. From mercato-core run ./mvnw -DskipTests package "
                             "(Windows: .\\mvnw.cmd -DskipTests package).")
        # Stop HttpURLConnection on its first redirect (staff directory GET).
        command = [str(java), "-Dhttp.maxRedirects=1", "-Djava.net.preferIPv4Stack=true", "-jar", str(JAR)]
        child = dict(stdin=subprocess.DEVNULL, cwd=JAR.parent, check=True)
        stage = "local Keycloak credential lookup"
        secrets = credentials(kc)
        stage = "staff import"
        print("Importing local staff...", flush=True)
        subprocess.run(command + ["--spring.main.web-application-type=none"], **child, env=dict(
            env, MERCATO_STAFF_IMPORT_ENABLED="true", MERCATO_OUTBOX_RELAY_ENABLED="false",
            MERCATO_STAFF_IAM_SYNC_SECRET=secrets["MERCATO_STAFF_IAM_SYNC_SECRET"]))
        stage = "backend"
        print(f"Staff import succeeded. Starting backend on 127.0.0.1:{env['SERVER_PORT']}...", flush=True)
        subprocess.run(command, **child, env=dict(
            env, **secrets, MERCATO_AUTHORIZATION_SOURCE="database", MERCATO_IAM_ADMIN_API_ENABLED="true",
            MERCATO_IAM_SYNC_ENABLED="true", MERCATO_IAM_EVENT_PULL_ENABLED="true"))
        return 0
    except KeyboardInterrupt:
        return 130
    except SetupError as error:
        print(error, file=sys.stderr)
        return 1
    except Exception:
        # Never forward HTTP bodies or exception messages.
        print(f"Failed during {stage}.", file=sys.stderr)
        return 1


if __name__ == "__main__":
    if len(sys.argv) != 1:
        sys.exit("This launcher takes no arguments.")
    sys.exit(run())
