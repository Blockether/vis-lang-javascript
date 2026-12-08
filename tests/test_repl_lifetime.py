"""A managed REPL lives beyond its turn scratch."""

import os
import shutil
import stat
from pathlib import Path

import pytest
from vis_lang_interface import process

from vis_lang_javascript import repl


def test_reattach_after_turn_scratch_is_deleted(tmp_path, monkeypatch, node):
    scratch = tmp_path / "turn"
    scratch.mkdir()
    monkeypatch.setenv("TMPDIR", str(scratch))
    monkeypatch.setenv("VIS_HOME", str(tmp_path / "state"))
    monkeypatch.setattr(
        process, "call_env", lambda: {"VIS_SESSION_TMPDIR": str(scratch)}
    )
    options = {"cwd": str(tmp_path)}
    try:
        started = repl.start(options)
        assert started["result"] == "started"
        path = Path(repl._live(str(tmp_path)).place)
        assert not path.is_relative_to(scratch)
        assert stat.S_IMODE(path.stat().st_mode) == 0o700
        repl.evaluate(dict(options, code="const kept = 17"))
        repl.detach_all()
        shutil.rmtree(scratch)
        assert repl.status(options)["pid"] == started["pid"]
        assert repl.evaluate(dict(options, code="kept"))["value"] == "17"
        assert repl.stop(options)["result"] == "stopped"
        assert not path.exists()
    finally:
        repl.stop(options)


def test_status_and_stop_do_not_launch_a_child(tmp_path, monkeypatch, node):
    options = {"cwd": str(tmp_path)}
    try:
        started = repl.start(options)
        assert started["result"] == "started"
        live = repl._live(str(tmp_path))
        repl.detach_all()

        def no_launch(*args, **kwargs):
            raise AssertionError("status or stop launched a child")

        monkeypatch.setattr(process, "shell_call", no_launch)
        assert repl.status(options)["pid"] == started["pid"]
        repl.detach_all()
        shutil.rmtree(live.place)
        status = repl.status(options)
        assert status["pid"] == started["pid"]
        assert "unavailable" in " ".join(status["notes"])
        assert repl.stop(options)["result"] == "stopped"
        assert not live.is_alive()
    finally:
        if "live" in locals():
            live.kill()


def test_a_start_replaces_a_repl_whose_files_are_gone(tmp_path, node):
    options = {"cwd": str(tmp_path)}
    try:
        first = repl.start(options)
        old = repl._live(str(tmp_path))
        repl.detach_all()
        shutil.rmtree(old.place)
        again = repl.start(options)
        assert again["result"] == "started", again
        assert again["pid"] != first["pid"]
        # The new REPL takes the same shell id, so the old process is checked by pid.
        with pytest.raises(ProcessLookupError):
            os.kill(first["pid"], 0)
        assert repl.evaluate(dict(options, code="6 * 7"))["value"] == "42"
    finally:
        repl.stop(options)
