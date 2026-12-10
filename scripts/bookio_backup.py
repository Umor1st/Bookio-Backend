"""Копирование и восстановление PostgreSQL и обложек Bookio при остановленном API."""

import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile


FILES = ("postgres.dump", "covers.tar.gz", "environment.env")
COVER_KEY = re.compile(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\.webp")


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


class Deployment:
    def __init__(self, args):
        self.args = args
        self.compose = [
            "docker", "compose", "--env-file", str(args.env_file), "-f", str(args.compose_file),
            "-p", args.project,
        ]
        config = json.loads(self.run("config", "--format", "json", stdout=subprocess.PIPE))
        api = config["services"].get("api")
        if api is None and args.covers is None:
            raise ValueError("Local Compose requires --covers with the actual COVER_STORAGE_PATH.")
        if api is not None and args.covers is not None:
            raise ValueError("For a Compose API, the cover store is selected from its service configuration.")
        self.cover_path = api["environment"]["COVER_STORAGE_PATH"] if api else args.covers
        self.api_image = api["image"] if api else None
        self.postgres_image = config["services"]["postgres"]["image"]
        if api and not any(
            mount["type"] == "volume" and mount["target"] == self.cover_path
            for mount in api.get("volumes", [])
        ):
            raise ValueError("COVER_STORAGE_PATH must be a named volume on the Compose API service.")

    def run(self, *args, **kwargs):
        return subprocess.run([*self.compose, *args], check=True, **kwargs).stdout

    def postgres(self, command, *args, **kwargs):
        return self.run(
            "exec", "-T", "postgres", "sh", "-ec",
            'exec "$0" -U "$POSTGRES_USER" -d "$POSTGRES_DB" "$@"',
            command, *args, **kwargs,
        )

    def query(self, sql):
        return self.postgres(
            "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-c", sql, stdout=subprocess.PIPE,
        ).decode("utf-8").splitlines()

    def assert_api_stopped(self):
        if self.api_image and self.run("ps", "--status", "running", "-q", "api", stdout=subprocess.PIPE).strip():
            raise ValueError("Stop the Compose API before using this command.")

    def tar_covers(self, *args, **kwargs):
        return self.run(
            "run", "--rm", "--no-deps", "-T", "--entrypoint", "tar", "api",
            "-C", self.cover_path, *args, **kwargs,
        )

    def save_covers(self, path):
        if self.api_image:
            with path.open("wb") as stream:
                self.tar_covers("-czf", "-", ".", stdout=stream)
            return
        with tarfile.open(path, "w:gz") as archive:
            for cover in sorted(self.cover_path.iterdir()):
                archive.add(cover, arcname=cover.name, recursive=False)

    def restore_covers(self, path):
        if self.api_image:
            with path.open("rb") as stream:
                self.tar_covers("-xozf", "-", stdin=stream)
            return
        self.cover_path.mkdir(parents=True, exist_ok=True)
        with tarfile.open(path, "r:gz") as archive:
            for member in archive:
                if member.isfile():
                    with archive.extractfile(member) as source, (self.cover_path / Path(member.name).name).open("xb") as target:
                        shutil.copyfileobj(source, target)

    def cover_store_empty(self):
        if not self.api_image:
            return not self.cover_path.exists() or not any(self.cover_path.iterdir())
        contents = self.run(
            "run", "--rm", "--no-deps", "-T", "--entrypoint", "sh", "api",
            "-ec", 'find "$1" -mindepth 1 -maxdepth 1 -print', "sh", self.cover_path,
            stdout=subprocess.PIPE,
        )
        return not contents.strip()

    def referenced_covers(self):
        return set(self.query("SELECT cover_path FROM books WHERE cover_path IS NOT NULL"))


def cover_keys(path):
    keys = set()
    with tarfile.open(path, "r:gz") as archive:
        for member in archive:
            if member.isdir() and member.name in (".", "./"):
                continue
            key = member.name.removeprefix("./")
            if not member.isfile() or not COVER_KEY.fullmatch(key) or key in keys:
                raise ValueError(f"Unexpected cover archive entry: {member.name!r}")
            keys.add(key)
    return keys


def backup(deployment, bundle):
    deployment.assert_api_stopped()
    bundle.mkdir(mode=0o700, parents=True)
    with (bundle / FILES[0]).open("wb") as stream:
        deployment.postgres("pg_dump", "--format=custom", "--no-owner", "--no-acl", stdout=stream)
    deployment.save_covers(bundle / FILES[1])
    references = deployment.referenced_covers()
    keys = cover_keys(bundle / FILES[1])
    if not references <= keys:
        raise ValueError(f"Missing files for {len(references - keys)} database cover references.")
    shutil.copyfile(deployment.args.env_file, bundle / FILES[2])
    manifest = {
        "format": 1,
        "createdAt": datetime.now(timezone.utc).isoformat(),
        "sourceProject": deployment.args.project,
        "composeFile": deployment.args.compose_file.name,
        "composeSha256": digest(deployment.args.compose_file),
        "apiImage": deployment.api_image,
        "postgresImage": deployment.postgres_image,
        "coverCount": len(keys),
        "referencedCoverCount": len(references),
        "sha256": {name: digest(bundle / name) for name in FILES},
    }
    (bundle / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"Backup complete: {bundle} ({len(keys)} covers, {len(references)} referenced)")


def restore(deployment, bundle):
    manifest = json.loads((bundle / "manifest.json").read_text(encoding="utf-8"))
    if manifest["format"] != 1 or any(digest(bundle / name) != manifest["sha256"][name] for name in FILES):
        raise ValueError("Backup format or checksum verification failed.")
    if deployment.args.project == manifest["sourceProject"]:
        raise ValueError("Use a separate Compose project for restoration.")
    keys = cover_keys(bundle / FILES[1])
    if len(keys) != manifest["coverCount"]:
        raise ValueError("Cover count verification failed.")
    deployment.assert_api_stopped()
    empty = deployment.query(
        "SELECT NOT EXISTS (SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
        "WHERE n.nspname !~ '^pg_' AND n.nspname <> 'information_schema')"
    )
    if empty != ["t"] or not deployment.cover_store_empty():
        raise ValueError("Restore requires a fresh database and an empty cover store.")
    deployment.restore_covers(bundle / FILES[1])
    with (bundle / FILES[0]).open("rb") as stream:
        deployment.postgres("pg_restore", "--single-transaction", "--exit-on-error", "--no-owner", "--no-acl", stdin=stream)
    references = deployment.referenced_covers()
    if not references <= keys or len(references) != manifest["referencedCoverCount"]:
        raise ValueError("Restored database cover references do not match the bundle.")
    print(f"Restore complete: {deployment.args.project} ({len(keys)} covers, {len(references)} referenced)")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("operation", choices=("backup", "restore"))
    parser.add_argument("--compose-file", required=True, type=Path)
    parser.add_argument("--env-file", required=True, type=Path)
    parser.add_argument("--project", required=True)
    parser.add_argument("--covers", type=Path, help="Local Ktor cover directory. Omit for a Compose API.")
    parser.add_argument("--bundle", required=True, type=Path)
    args = parser.parse_args()
    try:
        deployment = Deployment(args)
        operation = backup if args.operation == "backup" else restore
        operation(deployment, args.bundle)
    except (OSError, ValueError, KeyError, tarfile.TarError, subprocess.CalledProcessError) as error:
        print(f"{args.operation} failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
