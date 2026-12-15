import base64
import hashlib
import io
import runpy
import shutil
import subprocess
import tarfile
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

extract = runpy.run_path(Path(__file__).with_name("restore-drill.py"))["extract"]
NUTRI_TABLES = (
    "nutri.foods", "nutri.entries", "nutri.targets", "nutri.recipes",
    "nutri.recipe_items", "nutri.meal_labels", "nutri.prefs", "nutri.body_metrics",
    "nutri_sync.offline_mutation_receipts",
)
FOOD_ROW = rb"1" + b"\t" + rb"Alimento\tcon\ntexto" + b"\n"
COMPLETE = b"-- PostgreSQL database dump complete\n"


def fixture():
    definitions = (
        f"CREATE TABLE {table} (\n    id integer,\n    note text\n);\n"
        for table in NUTRI_TABLES
    )
    sections = (
        f"COPY {table} (id, note) FROM stdin;\n".encode()
        + (b"" if table.endswith("receipts") else FOOD_ROW)
        + b"\\.\n"
        for table in NUTRI_TABLES
    )
    return (
        b"".join(text.encode() for text in definitions)
        + b"".join(sections)
        + b"COPY auth.users (id, email) FROM stdin;\nu1\tprivate@example.test\n\\.\n"
        + b"COPY auth.sessions (user_id, id, token) FROM stdin;\nu1\ts1\tprivate-token\n\\.\n"
        + b"COPY storage.buckets (id, public) FROM stdin;\nbody-photos\tf\nother\tt\n\\.\n"
        + b"COPY storage.objects (name, bucket_id) FROM stdin;\nu1/photo.png\tbody-photos\nsecret.txt\tother\n\\.\n"
        + b"COPY econo.private (note) FROM stdin;\nother-project-data\n\\.\n"
        + b"ALTER TABLE ONLY nutri.foods\n    ADD CONSTRAINT foods_pkey PRIMARY KEY (id);\n"
        + b"ALTER TABLE nutri.foods ENABLE ROW LEVEL SECURITY;\n"
        + b"CREATE POLICY foods_sel ON nutri.foods FOR SELECT TO authenticated USING ((\n"
        + b"    id > 0));\n"
        + COMPLETE
    )


class RestoreDrillTest(unittest.TestCase):
    def test_integrity_manifest_and_minimal_projections(self):
        output = io.BytesIO()
        manifest = extract(io.BytesIO(fixture()), output)
        restore = output.getvalue()
        self.assertEqual(set(manifest), {*NUTRI_TABLES, "auth.users", "auth.sessions",
                                        "storage.buckets", "storage.objects"})
        self.assertEqual(manifest["nutri.foods"]["sha256"], hashlib.sha256(FOOD_ROW).hexdigest())
        self.assertEqual(manifest["nutri_sync.offline_mutation_receipts"]["rows"], 0)
        self.assertIn(b"COPY auth.sessions (id, user_id) FROM stdin;\ns1\tu1\n\\.\n", restore)
        self.assertIn(b"COPY storage.objects (bucket_id, name) FROM stdin;\nbody-photos\tu1/photo.png\n\\.\n", restore)
        self.assertIn(b"ADD CONSTRAINT foods_pkey", restore)
        self.assertIn(b"ENABLE ROW LEVEL SECURITY", restore)
        self.assertIn(b"    id > 0));\n", restore)
        for discarded in (b"private@example.test", b"private-token", b"secret.txt", b"other-project-data"):
            self.assertNotIn(discarded, restore)

    def test_incomplete_dumps_fail(self):
        for broken in (
            fixture().removesuffix(COMPLETE),
            fixture().replace(b"COPY auth.users (id, email) FROM stdin;\nu1\tprivate@example.test\n\\.\n", b""),
            fixture()[:fixture().index(b"COPY storage.objects")] + b"COPY storage.objects (name, bucket_id) FROM stdin;\n",
        ):
            with self.subTest(), self.assertRaises(ValueError):
                extract(io.BytesIO(broken), io.BytesIO())

    @unittest.skipUnless(shutil.which("gpg"), "GPG needed for encrypted object fixture")
    def test_encrypted_archive_recovers_photo_bytes(self):
        photo = base64.b64decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jJwcAAAAASUVORK5CYII="
        )
        path = "body-photos/fixture-owner/photo.png"
        archive = io.BytesIO()
        with tarfile.open(fileobj=archive, mode="w") as bundle:
            member = tarfile.TarInfo(path)
            member.size = len(photo)
            bundle.addfile(member, io.BytesIO(photo))
        # The test uses a disposable GPG directory and a synthetic image.
        with TemporaryDirectory() as directory:
            gpg = ["gpg", "--no-options", "--homedir", directory, "--batch", "--pinentry-mode",
                   "loopback", "--no-symkey-cache", "--passphrase", "fixture-only"]
            encrypted = subprocess.run(
                [*gpg, "--symmetric", "--cipher-algo", "AES256"],
                input=archive.getvalue(), capture_output=True, check=True,
            ).stdout
            self.assertNotIn(photo, encrypted)
            restored = subprocess.run(
                [*gpg, "--decrypt"], input=encrypted, capture_output=True, check=True,
            ).stdout
        with tarfile.open(fileobj=io.BytesIO(restored), mode="r:") as bundle:
            self.assertEqual(bundle.getnames(), [path])
            with bundle.extractfile(path) as restored_file:
                self.assertEqual(restored_file.read(), photo)


if __name__ == "__main__":
    unittest.main()
