# 0020. CI/CD: GitHub Actions, per-service matrix, Testcontainers in CI, Trivy-scanned images on GHCR
Date: 2026-12-23 · Status: Accepted

## Context
PLAN Phase 11: every change must be built and tested automatically, images must be produced and scanned
without a laptop, and the path to a real deployment must stay open. Constraints:
- The repository root (what GitHub sees) is `Microservices_Scale/`; the code is under `Blog_007/`.
  GitHub reads workflows only from the root `.github/workflows/`, so `Blog_007/.github/` holds a pointer.
- Four Spring Boot services + `libs/events` (Maven multi-module, Java 25), one Next.js 16 site, one Helm chart.
- Integration tests (`*IT.java`, failsafe) need real Postgres/pgvector, Redis, Kafka and RabbitMQ.
- The repo is public: pull requests from forks must work **without secrets**.

## Options considered
1. **GitHub Actions** — next to the code, free minutes for public repos, Docker on every Linux runner,
   a large marketplace (setup-java cache, buildx, Trivy, CodeQL). Vendor lock-in to the YAML dialect.
2. **Jenkins / self-hosted runner** — full control, but a server to patch and secure; overkill for one owner.
3. **GitLab CI / CircleCI** — comparable, but a second platform next to GitHub for no gain.

For integration tests: (a) mocks/H2 in CI (fast, but tests a database we don't run), (b) `services:`
containers in the workflow (duplicates versions already pinned in the tests), (c) **Testcontainers on the
runner** (the same tests and image versions as on the laptop).

For images: Docker Hub (pull rate limits, separate credentials) vs **GHCR** (the built-in `GITHUB_TOKEN`
can push, packages link to the repo, no extra secret).

## Decision
Option 1 with three workflows in the root `.github/workflows/`:

| Workflow | Trigger | Jobs |
|---|---|---|
| `ci.yml` | PR, push to `main`, manual | `changes` (dorny/paths-filter) → `secrets` (gitleaks CLI over the full history, checksum-pinned, allow-list `.github/gitleaks.toml`) · `java` matrix ×4 (`./mvnw -B -ntp -pl services/<svc> -am verify`: surefire unit tests + failsafe Testcontainers ITs; reports uploaded on failure) · `web` (`npm ci`, `next typegen`, `tsc --noEmit`, `next build`) · `helm` (`helm lint --strict` + `helm template` piped into `kubeconform` with CRD schemas for 3 value sets, the full set including the PodMonitor) · `observability` (`promtool check config/rules` in the digest-pinned Prometheus image, dashboard JSON lint) → `ci-ok` |
| `images.yml` | PR (relevant paths); `workflow_run` after **CI succeeded** for a push to `main`; manual on `main` | `image` matrix ×5 with a **read-only** token: checkout of the CI-tested `head_sha` → jar build (Spring) → buildx build with GHA layer cache, `load: true` → **Trivy** (fail on CRITICAL with a fix) → `docker save` as a 1-day artifact. `push` (the only job with `packages: write`, no checkout, no build) loads the scanned images and pushes `ghcr.io/<owner>/pulse-<name>:sha-<short>` + `:latest`. PRs build and scan but never push |
| `codeql.yml` | PR, `main`, weekly, manual | CodeQL for Java, TypeScript and the workflows (`build-mode: none`) · dependency review on PRs (fail on high) |
| `dependabot.yml` | weekly | grouped bumps: actions (keeps SHA pins + version comments), Maven, npm, Dockerfiles, compose images; 7-day cooldown |

Rules applied everywhere:
- **Least privilege**: `permissions: contents: read` at workflow level; only the `push` job gets `packages: write`
  (and runs no third-party build code), only CodeQL gets `security-events: write`. No secret is read on pull
  requests. `persist-credentials: false` on every checkout, so the token is not left in `.git/config`.
- **Publish only what CI proved**: images are built from the exact commit a green CI run tested (`workflow_run`,
  `conclusion == success`, `event == push`, same repository — a fork PR from a branch called `main` doesn't count).
  Every green `main` commit gets its own immutable `sha-<short>` tag.
- **Concurrency**: a newer push cancels the superseded run (on `main`, image pushes queue instead, so `:latest`
  only moves forward).
- **Change detection**: web-only changes skip the Java matrix and vice versa; `ci-ok` turns "passed or
  deliberately skipped" into one status to mark as required in branch protection.
- **Pinning**: EVERY action (first- and third-party) by full commit SHA with a `# vX.Y.Z` comment, looked up with
  `git ls-remote …/refs/tags/<tag>` (annotated tags dereferenced with `^{}`). A tag is a movable pointer: on
  2026-03-19 an attacker force-pushed 76 of 77 `aquasecurity/trivy-action` tags to credential-stealing code
  ([GHSA-69fq-xp46-6x23](https://github.com/advisories/GHSA-69fq-xp46-6x23), CVE-2026-33634); workflows pinned by
  SHA were not affected (the same happened to `tj-actions/changed-files` in March 2025). Downloaded tools carry a
  sha256 written in the workflow (gitleaks 8.30.1, kubeconform v0.8.0), promtool runs in the Prometheus image pinned
  by digest, Trivy's binary version is pinned (`v0.70.0`). Helm `v4.3.2`, JDK 25 Temurin, Node 24 (same major as
  `web/Dockerfile`). Dependabot proposes every bump.
- **`timeout-minutes` on every job**, `fail-fast: false` on matrices (one red service doesn't hide the others).
- The web build needs no backend: `PULSE_API_URL` points at a closed port and `src/lib/api.ts` returns empty
  data during `next build` (same behaviour as the Docker build).
- The pushed image is exactly the scanned one (scan the loaded image, `docker save` → artifact → `docker load` →
  `docker push`, no rebuild).

## Deployment strategy (later, not built yet)
CI produces immutable, scanned images tagged by commit. Continuous **delivery** will be **GitOps with Argo CD**:
a small change bumps `services.<svc>.image.tag` to `sha-<short>` in an environment values file in git; Argo CD
in the cluster notices and syncs the Helm chart. Why: the cluster pulls, so CI never holds cluster credentials;
git history is the deploy log; rollback = `git revert`. Rolling updates (already in the chart, with PDBs and
readiness probes) are the default strategy; canary via Argo Rollouts only if real traffic justifies it.
Note: the chart's image names are `<registry>/pulse/<svc>`, the CI images are `ghcr.io/<owner>/pulse-<svc>`,
so a deploy sets `services.<svc>.image.repository` (or one side is renamed) when this step is built.

## Deliberately not done (yet)
- **No deployment job** and no cloud credentials (Phase 11 deploy target still open, PLAN §3.5).
- **No Lighthouse CI**: meaningful scores need a running backend with data; it belongs in a preview environment.
- **No end-to-end test on kind in CI** (`scripts/k8s-up.sh`): ~10 min and heavy; run on demand later.
- **No image signing / SBOM attestation** (cosign, `provenance: mode=max`, `sbom: true`) — the next supply-chain
  step. Attestations only survive a push made by buildx itself; with the scan-then-push-the-tarball split they would
  be dropped, so this needs either `docker buildx imagetools`/`oras` to attach them, or `actions/attest-build-provenance`
  (needs `id-token: write` + `attestations: write` on the push job) plus cosign keyless signing of the pushed digests.
- **Golden-set chatbot evals** (`-Pevals`) need Ollama; they stay a local, manual run.
- **No ESLint step**: the web project has no lint script; `tsc --strict` + `next build` are the gate.
- **Per-service Java filtering**: any Java change runs all four services (shared parent POM and `libs/events`).

## Consequences
- Good: every PR proves unit tests, real-infrastructure ITs, a production web build, valid Kubernetes manifests
  and a CVE-scanned image — with zero secrets; the exact same commands run on a laptop.
- Bad: a Java change costs ~4 parallel runner jobs (each pulls Testcontainers images); a new CRITICAL CVE in a
  base image can turn `main` red without any code change (that is the point, but it needs a fix or an
  explicit `.trivyignore` with a reason).
- Bad: every green `main` commit publishes five images (no paths filter on `workflow_run`); GHA layer cache keeps
  it cheap, and per-commit tags are what GitOps wants anyway.
- Follow-up: make `ci-ok` a required check (Images runs after merge, so it can't be required on PRs except its
  PR-scan job); set package visibility on GHCR (new packages start private); enable Dependabot alerts and
  secret-scanning push protection in the repo settings; Argo CD when a cluster exists.
