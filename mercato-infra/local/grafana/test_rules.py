"""Test the PromQL shipped to Grafana, without running a monitoring stack."""
import json
import re
import subprocess
from pathlib import Path

source = Path(__file__).with_name("iam.yaml").read_text(encoding="utf-8")
expressions = dict(re.findall(r"uid: iam-([\w-]+)\n        title:.*?expr: \|\n(.*?)\n          - refId: B",
                              source, re.S))
assert len(expressions) == 12
cases = []
START = "mercato_iam_started_seconds"
SYNC = "mercato_iam_keycloak_sync_oldest_pending_seconds"
LAG = "mercato_iam_event_pull_lag_seconds"
GAP = "mercato_iam_event_pull_gap_total"
SETTINGS = "mercato_iam_event_settings_mismatch_total"
STATUS = "mercato_iam_account_status_changed_total"
STREAMS = [dict(realm="mercato-" + r, stream=s) for r in ("buyer", "staff") for s in ("USER", "ADMIN")]


def series(metric, values, instance="a", **labels):
    tags = dict(job="mercato-core", instance=instance, **labels)
    selector = ",".join(f'{k}="{v}"' for k, v in tags.items())
    return {"series": metric + "{" + selector + "}", "values": str(values)}


def heartbeat(values=0, instance="a", sync="false", pull="false"):
    return series(START, values, instance, sync=sync, pull=pull)


def case(name, inputs, expected, dimensions=None):
    tests = []
    for uid, value in expected.items():
        expr = expressions[uid]
        # Compare firing series, including their complete label set (no replica in the alert identity).
        labels = dimensions if value and dimensions else {}
        selector = ",".join(f'{k}="{v}"' for k, v in labels.items())
        samples = [{"labels": "{" + selector + "}", "value": 1}] if value else []
        tests.append({"expr": f"(({expr}) > bool 0) == 1", "eval_time": "10m", "exp_samples": samples})
    cases.append({"name": name, "interval": "15s", "input_series": inputs, "promql_expr_test": tests})


# 41 points at t=0 through t=600 inclusive. '_' denotes a missing sample.
for key, metric, low, high in [("sync", SYNC, 120, 300), ("pull", LAG, 600, 86400)]:
    tags = STREAMS[0] if metric == LAG else {}
    for age in [low, low + 1, high, high + 1]:
        case(f"{key} {age}", [series(metric, f"_x40 {age}", **tags), series(metric, "_x40 0", "b", **tags),
                             series(metric, "99999", "stale", **tags)],
             {key + "-warning": low < age <= high, key + "-critical": age > high}, tags)

for key, metric in [("sensitive", "mercato_iam_sensitive_field_blocked_total"),
                    ("audit-write", "mercato_audit_write_failed_total"), ("event-gap", GAP), ("settings", SETTINGS)]:
    tags = STREAMS[1] if metric in (GAP, SETTINGS) else {}
    for name, started, data, firing in [
        ("zero", 590, "_x40 0", False), ("first positive", 590, "_x40 1", True),
        ("increment", 0, "0+0x39 1", True), ("reset to zero", 0, "7+0x39 0", False),
        ("reset with event", 0, "7+0x39 1", True), ("unchanged", 0, "7+0x40", False),
        ("expired", 0, "0 1+0x39", False), ("old series returns", 0, "7 _x39 7", False)]:
        case(key + " " + name, [heartbeat(f"_x40 {started}"), series(metric, data, **tags),
                                 heartbeat("_x40 590", "new"), series(metric, "_x40 0", "new", **tags)],
             {key: firing}, tags)
    case(key + " rolling restart", [heartbeat("0+0x30"), series(metric, "7+0x30", **tags),
                                     heartbeat("_x40 590", "new"), series(metric, "_x40 1", "new", **tags)],
         {key: True}, tags)

for total in (9, 10):
    case(f"disables and suspensions {total}", [
        series(STATUS, "8+0x39 13", action="ACCOUNT_DISABLE"), heartbeat("_x40 590", "b"),
        series(STATUS, f"_x40 {total - 5}", "b", action="ACCOUNT_SUSPEND"),
        series(STATUS, "0+0x39 100", action="ACCOUNT_ENABLE")], {"suspensions": total >= 10})

case("restart retains only recent changes", [
    series(STATUS, "40+0x25 41", action="ACCOUNT_SUSPEND"), heartbeat("_x40 590", "new"),
    series(STATUS, "_x40 9", "new", action="ACCOUNT_SUSPEND")], {"suspensions": True})
case("old plateau and new replica", [
    series(STATUS, "40+0x25", action="ACCOUNT_SUSPEND"), heartbeat("_x40 590", "new"),
    series(STATUS, "_x40 9", "new", action="ACCOUNT_SUSPEND")], {"suspensions": False})

missing = {"metrics-missing": False, "sync-missing": False, "pull-missing": False}
case("no app", [], {**missing, "metrics-missing": True})
case("stale app", [heartbeat()], {**missing, "metrics-missing": True})
case("both off", [heartbeat("_x40 590")], missing)
case("sync only", [heartbeat("_x40 590", sync="true")], {**missing, "sync-missing": True})
case("pull only", [heartbeat("_x40 590", pull="true")], {**missing, "pull-missing": True})
enabled = heartbeat("_x40 590", sync="true", pull="true")
complete = [series(m, "_x40 0", **tags) for m in (LAG, GAP, SETTINGS) for tags in STREAMS]
case("complete", [enabled, series(SYNC, "_x40 0"), *complete], missing)
case("one stream missing", [enabled, series(SYNC, "_x40 0"), *complete[:-1]], {**missing, "pull-missing": True})
case("wrong replica", [enabled, series(SYNC, "_x40 0", "b"), *complete], {**missing, "sync-missing": True})

if __name__ == "__main__":
    print(f"Testing {len(expressions)} rules in {len(cases)} cases", flush=True)
    subprocess.run(["docker", "run", "--rm", "-i", "--entrypoint", "sh", "prom/prometheus:v3.15.0",
                    "-c", "cat >/tmp/iam.yml && promtool test rules /tmp/iam.yml"],
                   input=json.dumps({"tests": cases}).encode(), check=True)
