# Echo Repository Branching and Pull Request Policy

## 1. Integration Baseline
- The integration branch is the repository default, **`claude/main`**. All feature branches start from it and return to it through a reviewed Pull Request. No code goes directly to production without passing through this integration branch.

## 2. Branch Naming Conventions
Developers must prefix their working branches based on their specific task type to maintain repository organization:
- `feature/` for new application features (e.g., `feature/ui-redesign`)
- `fix/` for bug fixes and error corrections (e.g., `fix/db-migration`)
- `ml/` for machine learning pipeline and acoustic analysis work (e.g., `ml/acoustic-classifier`)
- `devops/` for CI/CD pipeline adjustments and infrastructure tasks (e.g., `devops/workflow-tweaks`)
- `docs/` for documentation-only changes

## 3. Pull Request (PR) Requirements & Guardrails
- **Mandatory PR Submission:** Direct pushes to `claude/main` are strictly prohibited. Every change must go through a Pull Request.
- **Automated CI Checks:** The GitHub Actions workflow (`.github/workflows/ci.yml`) must pass. It runs only the suites for the areas a PR touches; branch protection requires the single `CI result` check.
- **Peer & Lead Reviews:** At least one peer review or project lead approval is required before a merge button can be clicked.
- **Security & Secrets Protection:** Never commit API keys, Keystore passwords, or database credentials. The `secret-guard` CI job blocks PRs that contain private keys or key/keystore/env files; enable GitHub secret scanning with push protection as well. See `SECURITY.md`.

## 4. Merge Method & Release Tagging
- **Merge Strategy:** Use **"Squash and merge"** when merging Pull Requests into `claude/main` to keep the commit history clean, linear, and easy to trace.
- **Release Tagging:** Semantic version tags (e.g., `v1.0-alpha`) will be applied exclusively by the project lead upon major milestone completions.
