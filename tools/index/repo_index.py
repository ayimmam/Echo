#!/usr/bin/env python3
"""Keep docs/REPO_INDEX.md honest, and print file outlines so nobody has to read whole files.

  python3 tools/index/repo_index.py check                    # index names real files, and misses none
  python3 tools/index/repo_index.py outline PilotViewModel   # declarations with line numbers
  python3 tools/index/repo_index.py outline research/views.py

Stdlib only. Reads file names from git and never opens ignored files (keys, .env, databases).
"""
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
INDEX = ROOT / "docs/REPO_INDEX.md"
EXTENSIONS = r"\.(?:kts?|py|md|json|ya?ml|toml|sh|xml|html|css|txt|docx)"
# Every source file under these must be named in the index. Tests, templates and migrations are grouped there.
COVERED = (
    "edge/android/app/src/main/java/org/ethioware/echo/pilot/", "edge/android/app/src/with",
    "server/pilot/pilot_backend/", "server/pilot/research/", "tools/", "ml/eval/", "ml/export/",
)
SKIPPED = re.compile(r"/(migrations|templates|static|mock-data)/|/__init__\.py$|/test[^/]*\.py$|README\.md$")
DECLARATION = {
    ".kt": re.compile(r"^\s*(?:@\w+(?:\([^)]*\))?\s+)*(?:(?:private|internal|public|override|suspend|inline|data|enum|sealed|"
                      r"abstract|open|const|lateinit|companion|fun)\s+)*(?:fun|class|object|interface)\b.*"),
    ".py": re.compile(r"^\s*(?:async\s+)?(?:def|class)\s+\w+.*|^[A-Z][A-Z0-9_]+\s*=.*"),
}


def repo_files():
    output = subprocess.run(["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"],
                            cwd=ROOT, check=True, capture_output=True, text=True).stdout
    return sorted({name for name in output.split("\0") if name and (ROOT / name).is_file()})


def check():
    files = repo_files()
    text = INDEX.read_text(encoding="utf-8")
    named = set(re.findall(rf"`([\w./-]+{EXTENSIONS})`", text))
    missing = [name for name in sorted(named) if not any(path == name or path.endswith("/" + name) for path in files)]
    listed = {Path(name).name for name in named}
    unlisted = [path for path in files if path.startswith(COVERED) and not SKIPPED.search(path)
                and re.search(rf"{EXTENSIONS}$", path) and Path(path).name not in listed]
    for name in missing:
        print(f"index names a file that does not exist: {name}")
    for path in unlisted:
        print(f"file is not in the index: {path}")
    print(f"{INDEX.relative_to(ROOT)}: {len(named)} files named, {len(missing) + len(unlisted)} problem(s)")
    return 1 if missing or unlisted else 0


def outline(query):
    matches = [path for path in repo_files() if Path(path).suffix in DECLARATION and query in path]
    exact = [path for path in matches if Path(path).stem == query or path.endswith("/" + query)]
    matches = exact or matches
    if not matches or len(matches) > 12:
        print(f"{len(matches)} Kotlin or Python files match {query!r}; be more specific.")
        return 1
    for path in matches:
        lines = (ROOT / path).read_text(encoding="utf-8").splitlines()
        print(f"{path} ({len(lines)} lines)")
        for number, line in enumerate(lines, 1):
            if DECLARATION[Path(path).suffix].match(line):
                print(f"  {number}: {line.rstrip()[:130]}")
    return 0


if __name__ == "__main__":
    if sys.argv[1:] == ["check"]:
        sys.exit(check())
    if len(sys.argv) == 3 and sys.argv[1] == "outline":
        sys.exit(outline(sys.argv[2]))
    sys.exit(__doc__)
