"""`worker-checks` must fail on high or critical advisories in the Worker's production deps (#525).

Today's only production finding is moderate, so dropping the audit step or
raising its threshold would leave CI green and the signal silently gone until
the next real vulnerability shipped. `--omit=dev` keeps dev-only tooling, which
never ships, from failing the build.
"""

from pathlib import Path

import yaml

CI_WORKFLOW = Path(__file__).resolve().parents[1] / ".github" / "workflows" / "ci.yml"
DOCS_ONLY_GATE = "needs.changes.outputs.docs_only != 'true'"


def worker_steps() -> list[dict]:
    return yaml.safe_load(CI_WORKFLOW.read_text())["jobs"]["worker-checks"]["steps"]


def test_worker_checks_audits_production_dependencies_at_high() -> None:
    (step,) = [s for s in worker_steps() if "npm audit" in s.get("run", "")]
    args = step["run"].split()
    assert "--omit=dev" in args
    assert "--audit-level=high" in args
    assert step.get("if") == DOCS_ONLY_GATE

