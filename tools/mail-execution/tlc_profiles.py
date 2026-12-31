"""Inspect effective settings in one pinned TLC parser invocation per batch."""
from pathlib import Path
import subprocess
import tempfile
from typing import NamedTuple

from check import ROOT, checker
from execution_trace import require


class Profile(NamedTuple):
    specification: str
    deadlock: bool
    constants: tuple
    invariants: frozenset
    properties: frozenset
    constraints: frozenset
    action_constraints: frozenset


def parse_profiles(inputs):
    names = list(inputs)
    with tempfile.TemporaryDirectory() as work:
        for index, name in enumerate(names):
            (Path(work) / f"{index}.cfg").write_text(inputs[name], encoding="utf-8")
        result = subprocess.run(["java", "-cp", str(checker(None)), str(ROOT / "TlcProfiles.java"), str(len(names))],
                                cwd=work, capture_output=True, text=True, encoding="utf-8", timeout=90)
    rows = result.stdout.splitlines()
    if result.returncode or len(rows) != len(names):
        failed = names[len(rows)] if len(rows) < len(names) else "profile batch"
        raise ValueError(f"{failed}: pinned TLC profile reader failed. {result.stderr or result.stdout[-500:]}")
    profiles = {}
    for index, (name, row) in enumerate(zip(names, rows)):
        fields = row.split("\t")
        require(len(fields) == 8 and fields[0] == f"{index}.cfg" and fields[2] in {"true", "false"},
                f"{name}: unexpected output from pinned TLC profile reader")
        constants = tuple(sorted(tuple(item.split("=", 1)) for item in fields[3].split("\x1f") if item))
        require(len(dict(constants)) == len(constants), f"{name}: repeated assignment")
        profiles[name] = Profile(fields[1], fields[2] == "true", constants,
                                 *(frozenset(field.split()) for field in fields[4:]))
    return profiles
