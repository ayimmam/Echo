#!/usr/bin/env bash
# Fails if tracked files contain private keys or key/keystore/env files.
# Dependency-free so it runs identically in CI and locally: tools/ci/secret_guard.sh
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
fail=0
files=$(git ls-files | grep -E '\.(jks|keystore|pem|p12|pfx|key)$|(^|/)\.env(\..+)?$|(^|/)pilot/practice-key\.der$' | grep -v -E '\.env\.example$' || true)
if [ -n "$files" ]; then echo "::error::Key/keystore/env files are tracked:"; echo "$files"; fail=1; fi
hits=$(git grep -l -I -E -e '-----BEGIN ([A-Z]+ )?PRIVATE KEY-----' -e 'phc_[A-Za-z0-9]{30,}' -e 'ghp_[A-Za-z0-9]{30,}' -e 'AKIA[0-9A-Z]{16}' -- . ':!tools/ci/secret_guard.sh' || true)
if [ -n "$hits" ]; then echo "::error::Possible secrets in:"; echo "$hits"; fail=1; fi
[ "$fail" = 0 ] && echo "secret-guard: clean"
exit $fail
