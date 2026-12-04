"""Runtimes for the tests: each test that needs one is skipped without it."""

import json
import os
import shutil
from pathlib import Path
from runpy import run_path

import pytest
from blockether import vis
from blockether.vis._extension_bindings import PackageBindings, current
from vis_lang_interface import process
from vis_lang_interface import runtime as language_runtime

from vis_lang_javascript import repl


def is_installed(program):
    """Whether `program` is on PATH, and a `node` is not Bun under that name."""
    found = shutil.which(program)
    if not found:
        return False
    return program == "bun" or os.path.basename(os.path.realpath(found)) != "bun"


def _needs(program):
    if not is_installed(program):
        pytest.skip(f"{program} is not on PATH")
    return program


@pytest.fixture(params=["node", "bun"])
def runtime(request):
    """Each runtime in turn."""
    return _needs(request.param)


@pytest.fixture
def node():
    return _needs("node")


@pytest.fixture
def bun():
    return _needs("bun")


@pytest.fixture(autouse=True)
def local_sdk(monkeypatch):
    """Bind the SDK explicitly and run trusted test commands without a jail."""

    def start(command, *, allow_read_write=(), **options):
        with backend.bind(session_id="tests"):
            return process.bash_entity()(command, **options)

    def attach(shell_id):
        with backend.bind(session_id="tests"):
            return process.bash_entity().attach(shell_id)

    monkeypatch.setattr(process, "shell_call", start)
    monkeypatch.setattr(process, "attach_shell", attach)
    for module in (language_runtime, repl):
        monkeypatch.setattr(module, "attach_shell", attach)
    with vis.testing.LocalBackend() as backend, backend.bind(session_id="tests"):
        yield backend


@pytest.fixture
def load_entry():
    """Load the entry with the same package declaration as the gateway."""
    root = Path(__file__).resolve().parents[1]
    contract = json.loads((root / "vis-extension.json").read_text())

    def load():
        token = current.set(PackageBindings(contract))
        try:
            return run_path(str(root / "extension.py"))
        finally:
            current.reset(token)

    return load
