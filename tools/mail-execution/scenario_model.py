"""Ask TLC for all distinct complete projections of a small, controlled schedule."""
import json
import shutil
import subprocess
import tempfile
from pathlib import Path

from execution_trace import decode, parse_json, require

ROOT = Path(__file__).resolve().parent
LIMIT = 16


def module(steps, known, profile):
    # All expressions come from the reviewed mappings in scenarios.py. Fixtures supply no TLA+.
    spec = profile.spec
    lines = ["---- MODULE Scenario ----", f"EXTENDS {spec.modules[-1]}, Naturals, Sequences",
             "VARIABLES position, history",
             f"replayVars == <<{spec.variables}, position, history>>",
             rf"ReplayStart == {spec.initial} /\ position = 0 /\ history = <<>>"]
    for index, (action, projection) in enumerate(steps):
        append = f"Append(history, ({projection})')" if projection else "history"
        lines.extend([f"Step{index} == /\\ position = {index} /\\ position' = {index + 1}",
                      f"          /\\ {action}",
                      "          /\\ " + spec.relation,
                      f"          /\\ history' = {append}"])
    choices = " \\/ ".join(f"Step{i}" for i in range(len(steps)))
    observed = ", ".join("<<" + ", ".join(map(json.dumps, row)) + ">>" for row in known)
    # Quiescence is legal only at the end. A blocked prefix is a deadlock, including
    # one beside another branch that already yielded a valid history.
    lines.extend([f"ReplayComplete == position = {len(steps)}",
                  f"AdvanceSchedule == {choices} \\/ (ReplayComplete /\\ UNCHANGED replayVars)",
                  f"AlreadySeen == ~ReplayComplete \\/ history \\in {{{observed}}}", "===="])
    return "\n".join(lines) + "\n"


def configuration(profile):
    def literal(value):
        if type(value) is bool:
            return "TRUE" if value else "FALSE"
        require(type(value) in (str, int), f"unsupported constant {value}")
        return json.dumps(value)

    spec = profile.spec
    lines = ["INIT ReplayStart", "NEXT AdvanceSchedule"]
    lines.extend(f"CONSTANT {k} = {literal(v)}" for k, v in profile.constants.items())
    lines.append(f"INVARIANTS {spec.invariants} AlreadySeen")
    if spec.properties:
        lines.append(f"PROPERTIES {spec.properties}")
    return "\n".join(lines) + "\n"


def run_tlc(jar, folder, module_name, config, log, dump):
    dump.unlink(missing_ok=True)
    command = ["java", "-Xmx512m", "-XX:+UseParallelGC", "-cp", str(jar), "tlc2.TLC",
               "-workers", "1", "-fp", "0", "-noGenerateSpecTE", "-dumpTrace", "json", str(dump.resolve()),
               "-config", config, module_name]
    with log.open("wb") as stream:
        result = subprocess.run(command, cwd=folder, stdout=stream, stderr=subprocess.STDOUT, timeout=180)
    return result.returncode, log.read_text(encoding="utf-8", errors="replace")


def histories(jar, case, reports, steps=None):
    from check import check_result
    steps = case.steps if steps is None else steps
    known = []
    with tempfile.TemporaryDirectory() as working:
        folder = Path(working)
        for name in case.profile.spec.modules:
            shutil.copyfile(ROOT / f"{name}.tla", folder / f"{name}.tla")
        config = configuration(case.profile)
        (folder / "Scenario.cfg").write_text(config, encoding="utf-8")
        (reports / f"scenario-{case.id}.cfg").write_text(config, encoding="utf-8")
        while True:
            base = reports / f"scenario-{case.id}-{len(known)}"
            dump = base.with_suffix(".json")
            source = module(steps, known, case.profile)
            (folder / "Scenario.tla").write_text(source, encoding="utf-8")
            base.with_suffix(".tla").write_text(source, encoding="utf-8")
            code, output = run_tlc(jar, folder, "Scenario", "Scenario.cfg", base.with_suffix(".log"), dump)
            errors = [line for line in output.splitlines() if line.startswith("Error:")]
            if not errors:
                check_result("Scenario", code, output)
                require(known, f"{case.id}: no complete history")
                return sorted(known)
            require(code == 12 and errors == ["Error: Invariant AlreadySeen is violated.",
                                             "Error: The behavior up to this point is:"],
                    f"{base}: {errors or output[-500:]}")
            require(len(known) < LIMIT, f"{case.id}: exceeded history bound {LIMIT}")
            trace = decode(parse_json(dump.read_text(encoding="utf-8")), "Scenario")
            require(trace.loop is None and trace.actions == [f"Step{i}" for i in range(len(steps))],
                    f"{case.id}: incomplete or unexpected scenario steps {trace.actions}")
            row = trace.states[-1]["history"]
            require(isinstance(row, list) and all(isinstance(value, str) and value for value in row)
                    and row not in known and len(row) == len(case.checkpoints), f"{case.id}: invalid history {row}")
            known.append(row)
