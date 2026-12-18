"""Semgrep's SARIF cut down to the findings this scan reports, under their own rule ids, for GitHub code scanning.

Semgrep runs with --disable-nosem, so its SARIF holds the suppressed findings and the excluded rules' findings too:
uploaded as they are, code scanning would open an alert for every one the repository decided against."""
from __future__ import annotations

from .findings import NO_REASON, rule_id


def _location(result: dict) -> tuple[str, int]:
    physical = (result.get("locations") or [{}])[0].get("physicalLocation", {})
    return physical.get("artifactLocation", {}).get("uri", ""), physical.get("region", {}).get("startLine", 0)


def reported(sarif: dict, findings: list[dict]) -> dict:
    """The SARIF with only the results findings.json reports, and the rule of the nosemgrep check added."""
    keep = {(f["rule"], f["path"], f["line"]) for f in findings}
    for run in sarif.get("runs", []):
        driver = run.setdefault("tool", {}).setdefault("driver", {})
        results = []
        for result in run.get("results", []):
            result["ruleId"] = rule_id(result.get("ruleId", ""))
            path, line = _location(result)
            if (result["ruleId"], path, line) in keep:
                results.append(result)
        for f in findings:
            if f["rule"] == NO_REASON:
                results.append({"ruleId": NO_REASON, "level": "error", "message": {"text": f["message"]},
                                "locations": [{"physicalLocation": {"artifactLocation": {"uri": f["path"]},
                                                                    "region": {"startLine": f["line"]}}}]})
        used = {r["ruleId"] for r in results}
        rules = []
        for rule in driver.get("rules", []):
            rule["id"] = rule_id(rule.get("id", ""))
            if rule["id"] in used:
                rules.append(rule)
        if NO_REASON in used and all(r["id"] != NO_REASON for r in rules):
            rules.append({"id": NO_REASON, "name": NO_REASON,
                          "shortDescription": {"text": "A nosemgrep comment without a rule id or a reason"},
                          "defaultConfiguration": {"level": "error"}})
        driver["rules"] = rules
        for result in results:
            result.pop("ruleIndex", None)
            for i, rule in enumerate(rules):
                if rule["id"] == result["ruleId"]:
                    result["ruleIndex"] = i
        run["results"] = results
    return sarif
