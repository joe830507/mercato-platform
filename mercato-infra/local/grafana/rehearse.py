"""Run only Mailpit and LGTM on disposable ports, using the actual local Compose settings."""
import json
import subprocess
import time
import uuid
from pathlib import Path
from urllib.error import URLError
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[1]


def fetch(url, body=None):
    request = Request(url, json.dumps(body).encode() if body else None,
                      {"Content-Type": "application/json"})
    with urlopen(request, timeout=10) as response:
        return json.load(response)


def publish(url, instance, started, age, blocked):
    timestamp = str(time.time_ns())

    def metric(name, value, **labels):
        point = {"timeUnixNano": timestamp, "asDouble": value,
                 "attributes": [{"key": k, "value": {"stringValue": v}} for k, v in labels.items()]}
        if name.endswith("_total"):
            point["startTimeUnixNano"] = str(started * 10**9)
            data = {"sum": {"isMonotonic": True, "aggregationTemporality": 2, "dataPoints": [point]}}
        else:
            data = {"gauge": {"dataPoints": [point]}}
        return {"name": "mercato_iam_" + name, **data}

    attrs = {"service.name": "mercato-core", "service.instance.id": instance}
    resource = {"attributes": [{"key": k, "value": {"stringValue": v}} for k, v in attrs.items()]}
    metrics = [metric("started_seconds", started, sync="true", pull="false"),
               metric("keycloak_sync_oldest_pending_seconds", age),
               metric("sensitive_field_blocked_total", blocked)]
    result = fetch(url + "/v1/metrics", {"resourceMetrics": [
        {"resource": resource, "scopeMetrics": [{"metrics": metrics}]}]})
    assert not result.get("partialSuccess", {}).get("rejectedDataPoints"), result


def exercise(grafana, mail, otlp):
    for _ in range(60):
        try:
            if fetch(grafana + "/api/health")["database"] == "ok":
                break
        except (URLError, ConnectionError, TimeoutError):
            pass
        time.sleep(2)
    else:
        raise RuntimeError("Grafana failed to start")

    started = int(time.time())
    seen = set()
    for tick in range(34):
        # A new idle replica must neither suppress the max nor replay the old counter.
        publish(otlp, "one", started, 301 if tick < 9 else 0, 1)
        if tick >= 3:
            publish(otlp, "two", started + 45, 0, 0)
        groups = fetch(grafana + "/api/prometheus/grafana/api/v1/rules")["data"]["groups"]
        rules = {r["uid"]: r for g in groups for r in g["rules"] if r["uid"].startswith("iam-")}
        assert len(rules) == 12, rules.keys()
        for uid, rule in rules.items():
            assert not rule.get("lastError"), rule
            if rule["state"] == "firing":
                seen.add(uid)
        messages = fetch(mail + "/api/v1/messages")["messages"]
        subjects = [m["Subject"] for m in messages]
        assert all(m["To"][0]["Address"] == "iam@example.invalid" for m in messages)
        print(tick, sorted(seen), subjects, flush=True)
        expected = ["IAM sync critical", "IAM sensitive"]
        assert not (seen - {"iam-sync-critical", "iam-sensitive", "iam-metrics-missing"})
        if all(sum(name in s and state in s for s in subjects) == 1
               for name in expected for state in ("FIRING", "RESOLVED")):
            assert {"iam-sync-critical", "iam-sensitive"} <= seen
            assert all(r["state"] == "inactive" for r in rules.values())
            return
        time.sleep(15)
    raise RuntimeError("Expected one firing and one resolution per signal")


def main():
    project = "iam-check-" + uuid.uuid4().hex[:12]
    config = json.loads(subprocess.check_output(["docker", "compose", "-f", "compose.yaml",
                                                 "config", "--format", "json"], cwd=ROOT))
    services = {}
    for name, ports in [("otel-lgtm", [3000, 4318]), ("mailpit", [8025])]:
        service = config["services"][name]
        service.pop("container_name", None)
        service.pop("networks", None)
        # This synthetic IAM-only exporter does not supply other modules' telemetry.
        if name == "otel-lgtm":
            service["volumes"] = [v for v in service["volumes"] if v["target"].endswith("/iam.yaml")]
        service["ports"] = [f"127.0.0.1::{port}" for port in ports]
        services[name] = service

    def compose(*args):
        return subprocess.check_output(["docker", "compose", "-p", project, "-f", "-", *args],
                                       input=json.dumps({"services": services}).encode(), cwd=ROOT).decode()

    def address(service, port):
        return "http://" + compose("port", service, str(port)).strip()

    print(project, flush=True)
    try:
        compose("up", "-d")
        exercise(address("otel-lgtm", 3000), address("mailpit", 8025), address("otel-lgtm", 4318))
    finally:
        compose("down", "-v")


if __name__ == "__main__":
    main()
