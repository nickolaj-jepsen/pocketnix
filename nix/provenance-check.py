#!/usr/bin/env python3
"""checks.<system>.provenance: where third-party source comes from (third-party/source-provenance.tsv).

Fails on:
- a source file claiming a copyright or licence (in its first lines) outside the table's rows;
- a row whose path holds no files, or that disagrees with third-party/project.tsv about a component both name;
- under a `manifest` row, a file not marked for what it is, by third-party/termux-base.sha256's hash of its base:
  unchanged must carry no marker, changed must say so with a date on its first line, new must say it's ours.
- a row under the GPL-2.0 whose last column names no licence text that exists.
Usage: provenance-check.py <tree>
"""
import hashlib
import os
import re
import sys

CODE = (".java", ".kt", ".kts", ".go", ".rs", ".c", ".h", ".cc", ".cpp", ".S", ".py", ".sh", ".nix")
CLAIM = re.compile(r"(copyright\s+(\(c\)\s*)?\d{4}|spdx-license-identifier|licensed under the|ported from|derived from|adapted from)", re.IGNORECASE)
CLAIM_LINES = 30
MODIFIED = re.compile(r"^// Modified by the pocketnix project, \d{4}-\d{2}-\d{2}: \S")
WRITTEN = re.compile(r"^// Written for pocketnix, not from upstream Termux: \S")
# What the check itself, its table and the notices' machinery say about licences isn't a claim to any.
OWN = ("nix/provenance-check.py", "nix/provenance.nix", "nix/third-party/", "third-party/")


def read_table(path):
    rows = []
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if line and not line.startswith("#"):
                fields = line.split("\t")
                if len(fields) != 6:
                    sys.exit(f"{path}: a row has 6 fields: {line}")
                rows.append(dict(zip(("path", "name", "licence", "upstream", "base", "carried"), fields)))
    return rows


def walk(tree):
    for root, dirs, files in os.walk(tree):
        dirs[:] = [d for d in dirs if d not in (".git", "build", "target", ".gradle", ".cxx")]
        for name in files:
            yield os.path.relpath(os.path.join(root, name), tree)


def main(tree):
    errors = []
    rows = read_table(os.path.join(tree, "third-party/source-provenance.tsv"))
    files = sorted(walk(tree))

    for row in rows:
        if not any(f.startswith(row["path"]) for f in files):
            errors.append(f"{row['path']}: the table has a row for it, and it holds no files")

    for row in rows:
        if row["licence"].startswith("GPL-2.0") and not any(os.path.isfile(os.path.join(tree, word)) for word in row["carried"].split()):
            errors.append(f"{row['path']}: under the GPL-2.0, so its last column has to name its licence text")

    project = os.path.join(tree, "third-party/project.tsv")
    with open(project, encoding="utf-8") as f:
        notices = [line.rstrip("\n").split("\t") for line in f if line.strip() and not line.startswith("#")]
    for row in rows:
        for notice in notices:
            if notice[0] == row["name"] and (notice[2] != row["licence"] or notice[3] != row["upstream"] or (row["base"] != "-" and notice[1] != row["base"])):
                errors.append(f"{row['name']}: third-party/project.tsv says {notice[1]!r}, {notice[2]!r}, {notice[3]!r}, and source-provenance.tsv {row['base']!r}, {row['licence']!r}, {row['upstream']!r}")

    for path in files:
        if not path.endswith(CODE) or path.startswith(OWN):
            continue
        with open(os.path.join(tree, path), encoding="utf-8", errors="replace") as f:
            head = [next(f, "") for _ in range(CLAIM_LINES)]
        if any(CLAIM.search(line) for line in head) and not any(path.startswith(r["path"]) for r in rows):
            errors.append(f"{path}: it claims a copyright or licence, and no row of third-party/source-provenance.tsv covers it")

    base = {}
    with open(os.path.join(tree, "third-party/termux-base.sha256"), encoding="utf-8") as f:
        for line in f:
            digest, path = line.split(None, 1)
            base[path.strip()] = digest
    for row in (r for r in rows if r["carried"] == "manifest"):
        for path in (f for f in files if f.startswith(row["path"])):
            full = os.path.join(tree, path)
            with open(full, "rb") as f:
                content = f.read()
            first = content.split(b"\n", 1)[0].decode("utf-8", "replace")
            changed = base.get(path) != hashlib.sha256(content).hexdigest()
            source = path.endswith((".java", ".kt"))
            if path not in base:
                if source and not WRITTEN.match(first):
                    errors.append(f"{path}: not in the base, so its first line has to say it's this project's")
            elif changed:
                if source and not MODIFIED.match(first):
                    errors.append(f"{path}: changed from the base, so its first line has to say so, with the date (GPLv3 5(a), Apache-2.0 4(b))")
            elif MODIFIED.match(first) or WRITTEN.match(first):
                errors.append(f"{path}: the same as the base, and it claims otherwise")

    if errors:
        print("\n".join(errors), file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main(sys.argv[1])
