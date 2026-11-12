"""Credential-free configuration and tracked-artifact checks used by CI."""

import hashlib
import json
import re
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def check():
    required = [
        "README.md",
        "ARCHITECTURE.md",
        "CONTRIBUTING.md",
        "V1_ROADMAP.md",
        ".env.example",
        "backend/.env.example",
        "firestore.rules",
        "storage.rules",
        ".github/workflows/ci.yml",
        ".github/workflows/beta-package.yml",
    ]
    for name in required:
        assert (ROOT / name).is_file(), f"Missing {name}"
    for name in (
        "firebase.json",
        "firestore.indexes.json",
        "security-tests/package.json",
        "security-tests/package-lock.json",
    ):
        json.loads((ROOT / name).read_text())
    for path in (ROOT / ".github/workflows").glob("*.yml"):
        for action in re.findall(r"uses:\s*([^\s#]+)", path.read_text()):
            assert action.startswith("./") or re.fullmatch(r"[\w./-]+@[a-f0-9]{40}", action), (
                f"Unpinned action: {action}"
            )
    wrapper = (ROOT / "gradle/wrapper/gradle-wrapper.properties").read_text()
    assert re.search(r"distributionSha256Sum=[a-f0-9]{64}", wrapper), "Gradle distribution checksum missing"
    jar = ROOT / "gradle/wrapper/gradle-wrapper.jar"
    # Gradle's generated wrapper JAR is the existing checked-in bootstrap binary.
    assert (
        hashlib.sha256(jar.read_bytes()).hexdigest()
        == "2db75c40782f5e8ba1fc278a5574bab070adccb2d21ca5a6e5ed840888448046"
    ), "Unexpected Gradle wrapper JAR; verify upstream before updating"
    indexed = subprocess.check_output(["git", "ls-files", "-z"], cwd=ROOT).decode().split("\0")
    for name in filter(None, indexed):
        parts = Path(name).parts
        assert not any(part in {"node_modules", ".venv", "build", "__pycache__"} for part in parts), (
            f"Generated file tracked: {name}"
        )
        assert not (
            name.endswith((".jks", ".keystore", ".pem", ".service-account.json"))
            or Path(name).name in {".env", "local.properties", "google-services.json"}
        ), f"Private configuration tracked: {name}"
    # Inspect the Git index only; never open ignored local private configuration.
    # Print filenames, not matching secret values, if an accidental key is found.
    scan = subprocess.run(
        [
            "git",
            "grep",
            "--cached",
            "-I",
            "-l",
            "-E",
            r"gsk_[A-Za-z0-9]{32,}|AIza[0-9A-Za-z_-]{35}|-----BEGIN [A-Z ]*PRIVATE KEY-----",
        ],
        cwd=ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    assert scan.returncode in {0, 1}, "Tracked-secret scan could not run"
    assert scan.returncode == 1, f"Possible tracked secret in: {scan.stdout.strip()}"
    print("REPOSITORY_CHECK_OK docs=json=actions=wrapper=tracked-artifacts=secret-patterns")


if __name__ == "__main__":
    check()
