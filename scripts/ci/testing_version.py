"""Use the Latest stable release's code for same-signer TESTING replacements."""
from pathlib import Path
import runpy
import sys


def testing_code(tag: str) -> int:
    root = Path(__file__).resolve().parents[2]
    authority = runpy.run_path(str(root / "scripts/release-orchestrator.py"))
    version = authority["SemVer"].parse(tag)
    if version is None or version.tag != tag:
        raise ValueError("Expected a canonical stable release tag")
    if version.minor >= 100 or version.patch >= 100:
        raise ValueError("Auxio version components exceed two digits")
    code = version.version_code
    if not 0 < code < 2_100_000_000:
        raise ValueError("No safe TESTING version code")
    return code


if __name__ == "__main__":
    print(testing_code(sys.argv[1]))
