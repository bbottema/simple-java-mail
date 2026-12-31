"""Compare production Java with a reviewed revision or saved tree. Run from the repository root."""
import argparse
import difflib
import io
import os
from pathlib import Path
import subprocess
import tempfile


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
SIDES = ("baseline", "current")
UNREADABLE = object()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    baseline = parser.add_mutually_exclusive_group(required=True)
    baseline.add_argument("--revision", help="reviewed Git revision, e.g. HEAD~3")
    baseline.add_argument("--baseline-tree", type=Path, help="saved tree containing modules/")
    args = parser.parse_args()
    out = Path(tempfile.mkdtemp(prefix="sjm-review-")).resolve()
    complete = compare(Path.cwd(), args.baseline_tree, args.revision, out)
    print(out / "REVIEW.md")
    return 0 if complete else 1


def compare(current, baseline, revision, out):
    problems, changes, rendered = [], {}, {}
    routing = {}
    compiler = "No declarations parsed"
    identity = revision if baseline is None else str(baseline.resolve())
    counts = "Source inventory unavailable"
    try:
        if baseline is None:
            commit = resolve(current, revision)
            identity = f"{revision} ({commit})"
            before = committed(current, commit)
        else:
            before = sources(baseline, problems)
        after = sources(current, problems)
        if not before or not after:
            raise ValueError("Both trees must contain production Java")
        changes = differences(before, after)
        counts = f"{len(before)} baseline paths, {len(after)} current, {len(changes)} changed"
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        problems.append(str(error))

    if changes:
        try:
            compiler = parse(changes, rendered, problems)
        except (OSError, ValueError, subprocess.SubprocessError) as error:
            problems.append(str(error))
        try:
            routing = hints()
        except (OSError, ValueError, ImportError, KeyError) as error:
            problems.append(f"Cannot read the wait inventory: {error}")
    details = describe(changes, rendered, routing, out)
    if not problems:
        try:
            if baseline is None:
                if resolve(current, revision) != commit:
                    problems.append(f"Revision changed during comparison: {revision}")
            else:
                changed = differences(before, sources(baseline, problems))
                problems.extend(f"Changed during comparison in baseline: {p}" for p in changed)
            changed = differences(after, sources(current, problems))
            problems.extend(f"Changed during comparison in current: {p}" for p in changed)
        except (OSError, ValueError) as error:
            problems.append(str(error))
    status = "Incomplete" if problems else "Complete"
    lines = ["# Production Java review", "", f"**{status}** · {counts}", "",
             f"- Baseline `{identity}`", f"- Current `{current}`", f"- Compiler `{compiler}`", ""]
    if problems:
        lines += ["## Comparison errors", "", "Check these inputs manually and repeat the comparison.", ""]
        lines.extend(f"- {problem}" for problem in problems)
    lines += ["", "Review the raw edits too. Matching declarations can hide contract or CLI help changes.",
              "Wait and test links are suggestions from the current inventory.", "", *details]
    (out / "REVIEW.md").write_text("\n".join(lines), encoding="utf-8")
    return not problems


def differences(before, after):
    changes = {}
    for path in sorted(before.keys() | after.keys()):
        old, new = before.get(path), after.get(path)
        # A failed read on either side cannot establish an addition or deletion.
        if old is not UNREADABLE and new is not UNREADABLE and old != new:
            changes[path] = old, new
    return changes


def sources(root, problems):
    # glob can silently skip unreadable directories. Limit traversal to actual production roots.
    result, errors = {}, []
    for folder, dirs, names in os.walk(root / "modules", onerror=errors.append):
        directory = Path(folder)
        depth = len(directory.relative_to(root).parts)
        if depth == 1:
            dirs[:] = [d for d in dirs if d != "core-test-module"]
        elif depth in (2, 3):
            expected = "src" if depth == 2 else "main"
            dirs[:] = [d for d in dirs if d == expected]
        for child in dirs:
            if (directory / child).is_symlink():
                errors.append(f"Cannot inventory linked directory {directory / child}")
        if depth < 4:
            continue
        for name in names:
            if name.endswith(".java"):
                path = directory / name
                relative = path.relative_to(root).as_posix()
                try:
                    result[relative] = path.read_bytes()
                except OSError as error:
                    result[relative] = UNREADABLE
                    problems.append(f"Cannot read `{path}` ({error})")
    if errors:
        raise ValueError("\n- ".join(map(str, errors)))
    return result


def git(root, *args, data=None):
    run = subprocess.run(["git", *args], cwd=root, input=data, capture_output=True)
    if run.returncode:
        raise ValueError(run.stderr.decode(errors="replace").strip())
    return run.stdout


def resolve(root, revision):
    return git(root, "rev-parse", "--verify", "--end-of-options", revision + "^{commit}").decode().strip()


def committed(root, commit):
    # Read the blobs directly. An archive can omit paths or substitute content.
    objects = {}
    for entry in git(root, "ls-tree", "-rz", commit, "--", "modules").split(b"\0"):
        if not entry:
            continue
        meta, name = entry.split(b"\t", 1)
        parts = name.split(b"/")
        if (len(parts) >= 5 and parts[1] != b"core-test-module" and parts[2:4] == [b"src", b"main"]
                and name.endswith(b".java")):
            objects[name.decode()] = meta.split()[2]
    batch = io.BytesIO(git(root, "cat-file", "--batch", data=b"".join(oid + b"\n" for oid in objects.values())))
    result = {}
    for path, oid in objects.items():
        key, kind, size = batch.readline().split()
        result[path] = batch.read(int(size))
        if key != oid or kind != b"blob" or batch.read(1) != b"\n":
            raise ValueError(f"Cannot read baseline blob {path}")
    return result


def parse(changes, rendered, problems):
    # Give each revision its own directory, including repeated class names and module-info.java.
    with tempfile.TemporaryDirectory() as work:
        staged = {}
        for path, pair in changes.items():
            for side, data in zip(SIDES, pair):
                if data is not None:
                    folder = Path(work) / str(len(staged))
                    folder.mkdir()
                    (folder / Path(path).name).write_bytes(data)
                    staged[path, side] = folder
        run = subprocess.run(["java", "-Dfile.encoding=UTF-8", HERE / "JavaDeclarations.java", work],
                             capture_output=True, timeout=120)
        if run.returncode:
            raise ValueError("Java parser failed: " + run.stderr.decode(errors="replace"))
        for (path, side), folder in staged.items():
            error = folder / "error"
            if error.exists():
                problems.append(f"Cannot parse {side} `{path}` {error.read_text(encoding='utf-8')}")
            elif not (folder / "declarations").exists():
                problems.append(f"No declaration result for {side} `{path}`")
            else:
                rendered[path, side] = (folder / "declarations").read_bytes()
        return run.stdout.decode().strip()


def hints():
    import wait_contracts
    from scenarios import cases

    tests = {p.stem: p.as_uri() for p in (ROOT / "modules").glob("*/src/test/java/**/*Test.java")}
    registry = cases()
    catalog = (HERE / "wait-contracts.json").as_uri()
    links = {}
    inventory = wait_contracts.read()
    waits = inventory.get("waits") if isinstance(inventory, dict) else None
    if not isinstance(waits, dict) or not waits:
        raise ValueError("Expected a nonempty object of waits")
    for name, wait in waits.items():
        if not name or "/" in name:
            raise ValueError(f"Invalid wait name {name!r}")
        if not isinstance(wait, dict) or not wait.get("sources"):
            raise ValueError(f"Missing sources for {name}")
        for field in ("sources", "java", "evidence"):
            entries = wait.get(field, [])
            if not isinstance(entries, list) or not all(isinstance(item, str) and item for item in entries):
                raise ValueError(f"Expected a list of names in {name}.{field}")
        suites = set(wait.get("java", []))
        suites.update(registry[key].profile.suite for key in wait.get("evidence", []))
        links[name] = [f"[{name}]({catalog})", *(f"[{s}]({tests[s]})" for s in sorted(suites) if s in tests)]
        for anchor in wait["sources"]:
            owner, method = anchor.split(".")
            if not owner or not method:
                raise ValueError(f"Invalid source {anchor!r} for {name}")
            location = wait_contracts.SOURCE_DIRECTORIES.get(owner, wait_contracts.SOURCES)
            path = (location / (owner + ".java")).relative_to(ROOT).as_posix()
            links.setdefault(path, set()).add(name)
    return links


def describe(changes, rendered, routing, out):
    groups = {"Registered": [], "Unmatched": [], "Line endings only": []}
    for index, (path, pair) in enumerate(changes.items()):
        before, after = pair
        kind = "Added" if before is None else "Deleted" if after is None else "Edited"
        group = "Registered" if path in routing else "Unmatched"
        raw = write_diff(out / f"{index}.raw.diff", path, before, after)
        links = [f"[Raw diff]({raw})"]
        if before is not None and after is not None:
            normalized = tuple(side.replace(b"\r\n", b"\n") for side in pair)
            if normalized[0] == normalized[1]:
                group = "Line endings only"
            elif normalized != pair:
                text = write_diff(out / f"{index}.text.diff", path, *normalized)
                links.append(f"[Ignore CRLF]({text})")
        if all(data is None or (path, side) in rendered for side, data in zip(SIDES, pair)):
            old, new = (rendered.get((path, side)) for side in SIDES)
            if old != new:
                diff = write_diff(out / f"{index}.declarations.diff", path, old, new)
                links.append(f"[Declaration diff]({diff})")
            else:
                links.append("Raw only")
        else:
            links.append("Declarations unavailable")
        for name in sorted(routing.get(path, [])):
            links.extend(routing[name])
        groups[group].append(f"- {kind} `{path}` · " + " · ".join(dict.fromkeys(links)))
    return [line for title, items in groups.items() if items for line in (f"## {title}", "", *items, "")]


def write_diff(target, path, before, after):
    old = b"/dev/null" if before is None else b"a/" + path.encode()
    new = b"/dev/null" if after is None else b"b/" + path.encode()
    lines = difflib.diff_bytes(difflib.unified_diff, (before or b"").splitlines(True), (after or b"").splitlines(True),
                               old, new)
    patch = b"".join(line if line.endswith(b"\n") else line + b"\n\\ No newline at end of file\n" for line in lines)
    target.write_bytes(patch or b"--- " + old + b"\n+++ " + new + b"\n")
    return target.name


if __name__ == "__main__":
    raise SystemExit(main())
