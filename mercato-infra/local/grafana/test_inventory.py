"""Evaluate the provisioned Inventory queries and pending periods with promtool."""
import json
import subprocess
import uuid

from inventory_rules import ADJUSTMENTS, FAILED, LAST_SUCCESS, MISMATCHED, OLDEST
from inventory_rules import OUTPUT, REJECTED, TOPIC, render, rules

alert_rules = {}
expressions = {}
for uid, summary, expr, duration, severity in rules():
    expressions[uid] = expr
    alert_rules[uid] = {
        "alert": "inventory-" + uid, "expr": f"({expr}) > 0", "for": duration,
        "labels": {"severity": severity}, "annotations": {"summary": summary},
    }

cases = []


def series(metric, values, instance="a", **labels):
    tags = {"job": "mercato-core", "instance": instance, **labels}
    selector = ",".join(f'{key}="{value}"' for key, value in tags.items())
    return {"series": f"{metric}{{{selector}}}", "values": values}


def case(name, uid, inputs, firing=(), inactive=()):
    rule = alert_rules[uid]
    tests = [
        {"eval_time": time, "alertname": rule["alert"], "exp_alerts": [{"exp_labels": rule["labels"],
         "exp_annotations": rule["annotations"]}] if expected else []}
        for times, expected in [(firing, True), (inactive, False)]
        for time in times
    ]
    result = {"name": name, "interval": "15s", "input_series": inputs, "alert_rule_test": tests}
    cases.append(result)
    return result


def adjustment(values, instance="a", direction="in", size="normal"):
    return series(ADJUSTMENTS, values, instance, direction=direction, size=size)


case("large adjustment first increment and expiry", "large-adjustment",
     [adjustment("0+0x19 1+0x20", size="large"), adjustment("0+0x19 25+0x20")],
     firing=["5m", "9m"], inactive=["4m", "10m"])
case("exactly 20 across replicas and sizes", "adjustment-frequency",
     [adjustment("0+0x19 11"), adjustment("0+0x19 9", "b", "out", "large")], inactive=["5m"])
case("21 across replicas and sizes", "adjustment-frequency",
     [adjustment("0+0x19 11"), adjustment("0+0x19 10", "b", "out", "large")], firing=["5m"])
case("idle high cumulative values are not events", "adjustment-frequency",
     [adjustment("20+0x40"), adjustment("30+0x40", "b")], inactive=["10m"])
case("old replica event ages out while the new replica exports zero", "large-adjustment",
     [adjustment("0+0x19 1 stale", size="large"),
      adjustment("_x20 0+0x20", "b", size="large")], firing=["5m", "9m"], inactive=["10m"])
case("reset to zero", "large-adjustment",
     [adjustment("7+0x39 0", size="large")], inactive=["10m"])
case("reset plus one", "large-adjustment",
     [adjustment("7+0x39 1", size="large")], firing=["10m"])

for outcome in ["rejected", "not_found", "unknown"]:
    case(f"command outcome {outcome}", "command-rejected",
         [series(REJECTED, "0+0x19 1", outcome=outcome)],
         **{"inactive" if outcome == "unknown" else "firing": ["5m"]})

case("outbox topic isolation", "command-failed",
     [series(FAILED, "0+0x19 1", topic="mercato.catalog.events.v1"),
      series(FAILED, "0+0x20", topic=TOPIC)], inactive=["5m"])
case("first inventory failure in the first export of a new JVM", "command-failed",
     [series("process_start_time_seconds", "_x19 285"),
      series(FAILED, "_x19 1", topic=TOPIC)], firing=["5m"])
case("first inventory failure after baseline", "command-failed",
     [series(FAILED, "0+0x19 1+0x20", topic=TOPIC)], firing=["5m"], inactive=["10m"])
case("other services and unidentified replicas do not count", "command-failed",
     [series(FAILED, "0+0x19 1", topic=TOPIC, job="other"),
      series(FAILED, "0+0x19 1", instance="", topic=TOPIC)], inactive=["5m"])

case("replicated overdue age at the boundary", "overdue-held",
     [series(OLDEST, "300+0x30"), series(OLDEST, "300+0x30", "b")], inactive=["6m"])
case("overdue for five minutes and then recovered", "overdue-held",
     [series(OLDEST, "301+0x23 300"), series(OLDEST, "NaN", "b")],
     firing=["5m"], inactive=["4m", "6m"])
case("invalid samples interrupt the overdue pending period", "overdue-held",
     [series(OLDEST, "301+0x11 NaN+0x3 301+0x28")],
     firing=["9m"], inactive=["3m", "5m", "8m"])
case("missing samples interrupt the overdue pending period", "overdue-held",
     [series(OLDEST, "301+0x11 _x7 301+0x28")],
     firing=["10m"], inactive=["4m", "5m", "9m"])

case("mismatch and subsequent clear", "reconcile-mismatch",
     [series(MISMATCHED, "1+0x3 0"), series(MISMATCHED, "0+0x4", "b")],
     firing=["0m"], inactive=["1m"])
startup = case("transient zero at startup", "reconcile-stale",
               [series(LAST_SUCCESS, "0+0x3 60+0x24")], inactive=["0m", "4m", "5m", "6m"])
startup["promql_expr_test"] = [{
    "expr": expressions["reconcile-stale"],
    "eval_time": "6m",
    "exp_samples": [{"labels": "{}", "value": 0}],
}]
case("zero persists for five minutes then first success", "reconcile-stale",
     [series(LAST_SUCCESS, "0+0x23 360")], firing=["5m"], inactive=["4m", "6m"])
case("restarting replica cannot hide another replica's success", "reconcile-stale",
     [series(LAST_SUCCESS, "_x3 45+0x24"), series(LAST_SUCCESS, "_x4 0+0x24", "b")],
     inactive=["1m", "5m", "6m"])
case("26h inclusive boundary is healthy and breach must persist", "reconcile-stale",
     [series(LAST_SUCCESS, "_x6243 60+0x27 94080")],
     firing=["26h7m"], inactive=["26h1m", "26h2m", "26h6m", "26h8m"])
case("invalid and missing last success do not count as zero", "reconcile-stale",
     [series(LAST_SUCCESS, "NaN+0x28"), series(LAST_SUCCESS, "+Inf+0x28", "b")],
     inactive=["5m", "6m", "10m"])

if __name__ == "__main__":
    assert OUTPUT.read_text(encoding="utf-8") == render(), "Run inventory_rules.py"
    assert len(alert_rules) == 7
    print(f"Testing {len(alert_rules)} rules in {len(cases)} cases", flush=True)
    payload = {
        "rules": {"groups": [{"name": "Inventory", "interval": "1m", "rules": list(alert_rules.values())}]},
        "tests": {"rule_files": ["/tmp/inventory-rules.yml"], "evaluation_interval": "1m", "tests": cases},
    }
    subprocess.run([
        "docker", "run", "--rm", "--name", "inventory-test-" + uuid.uuid4().hex, "-i", "--network", "none",
        "--entrypoint", "sh", "prom/prometheus:v3.15.0", "-c",
        "read -r rules && printf '%s' \"$rules\" >/tmp/inventory-rules.yml"
        " && cat >/tmp/inventory-tests.yml && promtool test rules /tmp/inventory-tests.yml",
    ], input=(json.dumps(payload["rules"]) + "\n" + json.dumps(payload["tests"])).encode(), check=True)
