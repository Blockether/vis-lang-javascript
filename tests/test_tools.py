from pathlib import Path
from runpy import run_path

from vis_lang_interface.testing import assert_methods


def test_every_method_has_an_activity():
    entrypoint = Path(__file__).resolve().parents[1] / "extension.py"
    extension = run_path(str(entrypoint))["extension"]
    assert_methods(extension.to_declaration()["symbols"][0]["methods"])
