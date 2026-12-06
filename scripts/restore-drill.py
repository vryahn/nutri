"""Extract three Nutri tables from our plain pg_dump for the isolated restore drill."""
import json
import re
import sys
from pathlib import Path

TABLES = {"foods", "entries", "targets"}


def extract(source, output):
    definitions = set()
    counts = {}
    complete = False
    for line in source:
        create = re.fullmatch(rb"CREATE TABLE nutri\.(\w+) \(\n", line)
        if create and (name := create[1].decode()) in TABLES:
            if name in definitions:
                raise ValueError("Duplicate table definition")
            definitions.add(name)
            output.write(line)
            for column in source:
                output.write(column)
                if column == b");\n":
                    break
        elif line.startswith(b"COPY ") and line.endswith(b" FROM stdin;\n"):
            match = re.fullmatch(rb"COPY nutri\.(foods|entries|targets) \(.+\) FROM stdin;\n", line)
            if match:
                name = match[1].decode()
                if name in counts or name not in definitions:
                    raise ValueError("Unexpected COPY section")
                counts[name] = 0
                output.write(line)
            for row in source:
                if match:
                    output.write(row)
                if row == b"\\.\n":
                    break
                if match:
                    counts[name] += 1
            else:
                raise ValueError("Truncated COPY section")
        elif line.rstrip() == b"-- PostgreSQL database dump complete":
            complete = True
    if not complete or counts.keys() != TABLES or not all(counts.values()):
        raise ValueError("Incomplete backup or empty Nutri table")
    return counts


if __name__ == "__main__":
    expected = extract(sys.stdin.buffer, sys.stdout.buffer)
    Path(sys.argv[1]).write_text(json.dumps(expected))
