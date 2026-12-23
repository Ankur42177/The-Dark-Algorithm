# GitHub Actions — moved

GitHub only runs workflows from `.github/workflows/` at the **repository root**, and this folder is
`Blog_007/.github/`. The real workflows therefore live one level up:

| File | What it does |
|---|---|
| [`../../../.github/workflows/ci.yml`](../../../.github/workflows/ci.yml) | gitleaks secret scan, Java matrix (unit + Testcontainers ITs), web typecheck + build, Helm lint + schema check, promtool + dashboard lint |
| [`../../../.github/workflows/images.yml`](../../../.github/workflows/images.yml) | Build every image, Trivy scan; push to GHCR only after CI succeeded on `main` (separate `push` job) |
| [`../../../.github/workflows/codeql.yml`](../../../.github/workflows/codeql.yml) | CodeQL (weekly + PRs) and dependency review on PRs |
| [`../../../.github/dependabot.yml`](../../../.github/dependabot.yml) | Weekly grouped version bumps (actions SHA pins, Maven, npm, Docker, compose) |
| [`../../../.github/gitleaks.toml`](../../../.github/gitleaks.toml) | Secret-scan allow-list (each entry one known non-secret) |

Design and trade-offs: [`docs/adr/0020-ci-cd-github-actions.md`](../../docs/adr/0020-ci-cd-github-actions.md).

Designed and developed by Ankur Kumar · © 2026 Ravenclaw_007 LLC
