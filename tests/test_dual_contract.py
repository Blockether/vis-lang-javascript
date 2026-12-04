"""Check the registered contract and compare both implementations on one fixture."""

import json
import os
import shlex
import shutil
import subprocess
from dataclasses import asdict
from pathlib import Path

import pytest
from jsonschema import Draft202012Validator
from referencing import Registry, Resource

from vis_lang_javascript.tools import JavaScriptTools

ROOT = Path(__file__).resolve().parents[1]
CONTRACT = ROOT / "vis-extension.json"
PARITY = ROOT / "tests/fixtures/runtime-parity.json"


@pytest.fixture
def schemas():
    """Read the canonical schemas from a Vis checkout, with no network access."""
    path = os.environ.get("VIS_CONTRACT_DIR")
    if not path:
        pytest.skip("Set VIS_CONTRACT_DIR to the Vis schema directory")
    documents = {
        f.stem: json.loads(f.read_text(encoding="utf-8"))
        for f in Path(path).glob("*.json")
    }
    registry = Registry().with_resources(
        (schema["$id"], Resource.from_contents(schema))
        for schema in documents.values()
        if "$id" in schema
    )
    return documents, registry


def test_contract(schemas):
    documents, registry = schemas
    contract = json.loads(CONTRACT.read_text(encoding="utf-8"))
    Draft202012Validator(documents["extension"], registry=registry).validate(contract)
    assert {row["id"] for row in contract["groups"][0]["methods"]} == {
        "run_tests",
        "repl_start",
        "repl_status",
        "repl_eval",
        "repl_stop",
    }
    for implementation in contract["implementations"].values():
        assert (ROOT / implementation.partition("#")[0]).is_file()


def fixture_project(root, report):
    (root / "package.json").write_text('{"devDependencies":{"vitest":"1"}}')
    (root / "tests").mkdir()
    (root / "tests" / "sample.test.ts").touch()
    binary = root / "node_modules" / ".bin" / "vitest"
    binary.parent.mkdir(parents=True)
    report["testResults"][0]["name"] = str(root / report["testResults"][0]["name"])
    binary.write_text(
        '#!/bin/sh\nfor flag; do\n case "$flag" in\n'
        "  --outputFile.json=*) printf '%s' "
        + shlex.quote(json.dumps(report))
        + ' > "${flag#*=}";;\n esac\ndone\nprintf "sample output\\n"\n'
    )
    binary.chmod(0o700)


def test_runtime_parity(tmp_path, node, schemas):
    if not shutil.which("bb"):
        pytest.skip("Babashka is not on PATH")
    documents, registry = schemas
    fixture = json.loads(PARITY.read_text(encoding="utf-8"))
    fixture_project(tmp_path, fixture["runner_report"])
    steps = fixture["tools"]
    tools = JavaScriptTools()
    cwd = str(tmp_path.resolve())
    try:
        python = [
            asdict(
                getattr(tools, step["id"])(
                    *step.get("args", []), cwd=cwd, **step.get("options", {})
                )
            )
            for step in steps
        ]
    finally:
        tools.repl_stop(cwd=cwd)
    # Use this override to check with a local dependency before its pin is public.
    config = os.environ.get("VIS_BB_CONFIG", "bb.edn")
    bb = subprocess.run(
        ["bb", "--config", config, "parity", cwd, str(PARITY)],
        cwd=ROOT / "babashka",
        check=True,
        capture_output=True,
        text=True,
        timeout=120,
    )
    python = json.loads(json.dumps(python))
    babashka = json.loads(bb.stdout)
    contract = json.loads(CONTRACT.read_text(encoding="utf-8"))
    results = {row["id"]: row["result"] for row in contract["groups"][0]["methods"]}
    for step, a, b in zip(steps, python, babashka, strict=True):
        validator = Draft202012Validator(results[step["id"]], registry=registry)
        validator.validate(a)
        validator.validate(b)
        # Only elapsed time is not deterministic across real calls.
        for row in (a, b):
            row.pop("duration_ms", None)
        assert a == b, step
