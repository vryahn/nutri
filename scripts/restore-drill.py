"""Extract Nutri's recovery subset from a plain pg_dump without logging its data."""
import hashlib
import json
import re
import sys
from pathlib import Path

TABLES = {
    "nutri.body_metrics", "nutri.entries", "nutri.foods", "nutri.meal_labels",
    "nutri.prefs", "nutri.recipe_items", "nutri.recipes", "nutri.targets",
    "nutri_sync.offline_mutation_receipts",
}
# ponytail: use minimal Auth/Storage tables for references. A full recovery needs
# Supabase's managed schemas, grants and services, not these local stand-ins.
PROJECTIONS = {
    "auth.sessions": ("id", "user_id"),
    "auth.users": ("id",),
    "storage.buckets": ("id", "public"),
    "storage.objects": ("bucket_id", "name"),
}
REQUIRED = TABLES | PROJECTIONS.keys()
BOOTSTRAP = b"""CREATE SCHEMA extensions;
CREATE EXTENSION vector SCHEMA extensions;
CREATE ROLE authenticated;
CREATE SCHEMA nutri;
CREATE SCHEMA nutri_sync;
CREATE SCHEMA auth;
CREATE SCHEMA storage;
CREATE FUNCTION auth.uid() RETURNS uuid LANGUAGE sql STABLE
AS 'SELECT nullif(current_setting(''request.jwt.claim.sub'', true), '''')::uuid';
CREATE TABLE auth.users (id uuid PRIMARY KEY);
CREATE TABLE auth.sessions (id uuid PRIMARY KEY, user_id uuid NOT NULL);
CREATE TABLE storage.buckets (id text PRIMARY KEY, public boolean NOT NULL);
CREATE TABLE storage.objects (bucket_id text NOT NULL, name text NOT NULL, PRIMARY KEY (bucket_id, name));
"""
QUALIFIED = rb"([a-z_][a-z_0-9]*\.[a-z_][a-z_0-9]*)"
CREATE = re.compile(rb"CREATE TABLE " + QUALIFIED + rb" \(\n")
COPY = re.compile(rb"COPY (\S+) \((.+)\) FROM stdin;\n")
COLUMN = re.compile(r"[a-z_][a-z_0-9]*")
CONSTRAINT = re.compile(rb"ALTER TABLE ONLY " + QUALIFIED + rb"\n")
RLS = re.compile(rb"ALTER TABLE (?:ONLY )?" + QUALIFIED + rb" ENABLE ROW LEVEL SECURITY;\n")
POLICY = re.compile(rb"CREATE POLICY .+? ON " + QUALIFIED + rb"(?: |\n)")


def write_until(source, output, line, finished):
    output.write(line)
    while not finished(line):
        line = next(source, None)
        if line is None:
            raise ValueError("Truncated table, constraint or policy")
        output.write(line)


def copy_rows(source, output, statement, name, columns):
    digest = hashlib.sha256()
    count = 0
    selected = PROJECTIONS.get(name, columns)
    indexes = [columns.index(column) for column in selected]
    if name in PROJECTIONS:
        statement = f"COPY {name} ({', '.join(selected)}) FROM stdin;\n".encode()
    output.write(statement)
    for line in source:
        if line == b"\\.\n":
            output.write(line)
            return {"columns": selected, "rows": count, "sha256": digest.hexdigest()}
        if name in PROJECTIONS:
            fields = line.removesuffix(b"\n").split(b"\t")
            if len(fields) != len(columns):
                raise ValueError(f"Malformed COPY row for {name}")
            fields = [fields[index] for index in indexes]
            if name.startswith("storage.") and fields[0] != b"body-photos":
                continue
            line = b"\t".join(fields) + b"\n"
        output.write(line)
        digest.update(line)
        count += 1
    raise ValueError(f"Truncated COPY section for {name}")


def extract(source, output):
    source = iter(source)
    definitions = set()
    restored = {}
    complete = False
    output.write(BOOTSTRAP)
    for line in source:
        if (match := CREATE.fullmatch(line)) and (name := match[1].decode()) in TABLES:
            if name in definitions:
                raise ValueError(f"Duplicate table definition for {name}")
            definitions.add(name)
            write_until(source, output, line, lambda part: part == b");\n")
        elif match := COPY.fullmatch(line):
            name = match[1].decode()
            if name in REQUIRED:
                columns = match[2].decode().split(", ")
                if not all(COLUMN.fullmatch(column) for column in columns):
                    raise ValueError(f"Unexpected COPY columns for {name}")
                if name in restored or name not in definitions | PROJECTIONS.keys():
                    raise ValueError(f"Unexpected COPY section for {name}")
                restored[name] = copy_rows(source, output, line, name, columns)
            else:
                for row in source:
                    if row == b"\\.\n":
                        break
                else:
                    raise ValueError("Truncated COPY section outside Nutri")
        elif (match := CONSTRAINT.fullmatch(line)) and match[1].decode() in TABLES:
            write_until(source, output, line, lambda part: part.rstrip().endswith(b";"))
        elif (match := RLS.fullmatch(line)) and match[1].decode() in TABLES:
            output.write(line)
        elif (match := POLICY.match(line)) and match[1].decode() in TABLES:
            write_until(source, output, line, lambda part: part.rstrip().endswith(b";"))
        elif line.rstrip() == b"-- PostgreSQL database dump complete":
            complete = True

    missing = REQUIRED - restored.keys()
    if not complete or missing:
        raise ValueError(f"Incomplete backup. Missing tables: {', '.join(sorted(missing)) or 'none'}")
    for name in ("nutri.foods", "nutri.entries", "nutri.targets", "auth.users", "storage.buckets"):
        if restored[name]["rows"] == 0:
            raise ValueError(f"Unexpected empty table or projection: {name}")
    return restored


if __name__ == "__main__":
    try:
        expected = extract(sys.stdin.buffer, sys.stdout.buffer)
    except ValueError as error:
        sys.exit(str(error))
    Path(sys.argv[1]).write_text(json.dumps(expected))
