# SonarQube analysis

- **Server:** `https://sonarqube.alexandermora.de` (verified reachable; SonarQube 26.11.0.134175, read on 2026-12-07).
- **Project key:** `athegreat90_minecraft-modsync` (verified: analyses upload to it).
- **Scanner:** SonarScanner for Gradle `org.sonarqube` 7.6.0.18749, configured once at the root `build.gradle.kts`.
- **Authentication:** only the `SONAR_TOKEN` environment variable (locally) or the `SONAR_TOKEN` GitHub secret. Never put a token in files, command lines or logs.

## Local scan

PowerShell (token already set in the environment):

```
.\gradlew.bat clean check sonar "-Dsonar.host.url=https://sonarqube.alexandermora.de" "-Dsonar.qualitygate.wait=true"
```

Quote `-D` arguments in PowerShell, otherwise Gradle parses them as task names. `check` must run first so the JaCoCo XML reports exist; they are picked up from each module's default `build/reports/jacoco/test/jacocoTestReport.xml` (an explicit `sonar.coverage.jacoco.xmlReportPaths` made the importer reject every file, so it is deliberately not set).

## CI (pull requests only, zero manual approval)

SonarQube runs only for pull requests, in `.github/workflows/sonar-pull-request.yaml`; the main pipeline (`validate`, `release`, `reconcile`) never executes SonarQube or touches Tailscale/Sonar credentials, and a policy test (`scripts/repository/test_workflow_policy.py`) pins this boundary. Pull requests are analysed in the production project through the third-party Community Branch Plugin (`sonar.pullrequest.key/branch/base`), so each one appears as a pull request entry and never changes the project's `main` branch.

To remove manual deployment approval without exposing secrets to PR-controlled build scripts:
- `.github/workflows/ci.yaml` runs unprivileged (`contents: read` only) on `pull_request`: `validate` compiles Kotlin, runs tests/JaCoCo, and uploads `sonar-inputs` (`.class` files, JaCoCo XML, JUnit XML, `build/sonar-metadata.json`), while `frontend` runs `npm run test:coverage` and uploads `sonar-lcov` (`lcov.info`).
- `.github/workflows/sonar-pull-request.yaml` triggers on `workflow_run` (`workflows: [validate]`, `types: [completed]`), so GitHub always loads the workflow YAML and `scripts/ci/verify_sonar_run.py` strictly from `main`.
- Job `gate` (no environment, no secrets) calls `scripts/ci/verify_sonar_run.py check-run` against the GitHub API and filters out non-PR runs, failed `validate` runs, forks, Dependabot, drafts, non-`main` base branches, and untrusted author associations (`OWNER`, `MEMBER`, `COLLABORATOR` only).
- Job `analyze` runs in the `sonar-trusted` environment (restricted to `main`), verifies artifact provenance (`pr_number`, `head_sha`, `tested_tree`, symlink/extension allowlist), generates `$RUNNER_TEMP/sonar-project.properties` from `main`, joins the tailnet as an ephemeral `tag:ci-sonar` OIDC node (`tailscale/github-action` pinned by SHA, ACL `tcp:9000` to the SonarQube host only), and runs pinned standalone `sonar-scanner-cli` `8.5.0.16571` (SHA-256 verified, cached at `~/.sonar/cache`). It never executes Gradle, `gradlew`, `npm`, or any PR-authored script with `SONAR_TOKEN` or tailnet access, and posts a `sonar-pull-request` commit status to `PR_HEAD_SHA`.
- `sonar.qualitygate.timeout` is unified at `180` seconds (in `build.gradle.kts` and generated scanner settings): after the 2026-12-08 PostgreSQL co-location migration, server-side Compute Engine processing and Quality Gate waiting take ~5.4 s (`48139014837`), so 180 s gives >30× headroom while failing fast on outages.

### One-time Tailscale setup
1. Access controls: `"tagOwners": {"tag:ci-sonar": ["autogroup:admin"]}` and a grant `{"src": ["tag:ci-sonar"], "dst": ["x.y.z.a"], "ip": ["tcp:9000"]}`. Nothing else: no SSH, PostgreSQL or other hosts.
2. Settings > Trust credentials > OpenID Connect: issuer **GitHub**, scope **Auth Keys: Write**, tag `tag:ci-sonar`, subject `repo:athegreat90@6455700/minecraft-modsync@1441291993:environment:sonar-trusted`. GitHub puts the numeric owner and repository ids into the subject of this repository (verified by printing the claims of an experiment job); a subject without them is rejected with a generic 403. Because the subject has no branch/ref claim, changing the environment policy from `refs/pull/*/merge` to `main` requires no Tailscale change.

### One-time GitHub setup (`sonar-trusted`)
- Environment `sonar-trusted` (Settings > Environments):
  - **Deployment branches and tags:** Selected branches -> `main` only (no `refs/pull/*/merge`).
  - **Deployment protection rules:** no required reviewers (`workflow_run` + `verify_sonar_run.py` on `main` isolate secrets from PR code).
  - **Environment secrets:** `SONAR_TOKEN`, `TS_SONAR_AUDIENCE`, `TS_SONAR_OAUTH_CLIENT_ID`. Optional repository variable `SONAR_HOST_URL`.
  - Applied on 2026-12-09: no required reviewer, single branch policy `main`, the three environment secrets unchanged.
  - Equivalent `gh api` update (apply only after merging the `workflow_run` workflow to `main`):
    ```bash
    gh api --method PUT repos/athegreat90/minecraft-modsync/environments/sonar-trusted --input - <<'EOF'
    {"wait_timer":0,"prevent_self_review":false,"reviewers":[],"deployment_branch_policy":{"protected_branches":false,"custom_branch_policies":true}}
    EOF
    gh api --method POST repos/athegreat90/minecraft-modsync/environments/sonar-trusted/deployment-branch-policies -f name=main -f type=branch
    gh api repos/athegreat90/minecraft-modsync/environments/sonar-trusted/deployment-branch-policies
    # Delete the old refs/pull/*/merge policy ID returned above
    ```
  - Rollback: restore the required reviewer on `sonar-trusted` and re-add `refs/pull/*/merge` BEFORE reverting `sonar-pull-request.yaml` on `main`.
- The old `tag:ci` identity and the repository secrets `TS_OAUTH_CLIENT_ID`, `TS_AUDIENCE` and `SONAR_TOKEN` are no longer used by any workflow; delete them when convenient.

### Verification status of the `workflow_run` path

- The `sonar-inputs` artifact must contain only `modsync-*` modules (`.class`, `META-INF/*.kotlin_module`, JaCoCo XML, JUnit XML) plus `build/sonar-metadata.json`; `build-logic/**` or any other path makes `validate-artifacts` fail closed. This was verified by running `verify_sonar_run.py validate-artifacts` against the real artifact of a pull-request `validate` run.
- Proven live on 2026-12-09 (pull requests #86 and #87): `analyze` starts without approval and posts the `sonar-pull-request` status. A compliant change gave `SonarQube Quality Gate passed` in about 85 s end to end. A deliberate probe (new untested code, 0 % new coverage against the 80 % condition) made the scan step fail and the status turn `failure`. Gate ratio conditions are skipped below 20 new lines, so a probe needs more than that. Nothing blocks a merge yet because `main` has no branch protection or ruleset requiring `validate` or `sonar-pull-request`.
- A Quality Gate failure, a Quality Gate timeout (180 s), an unreachable server or a missing artifact all end the scan step unsuccessfully, so the final `if: always()` step posts `failure`. A fail-closed gate on a moved base is expected: `tested_tree` must equal the PR head tree or the current `refs/pull/<n>/merge` tree, otherwise rerun `validate`.

### Troubleshooting CI
- Tailscale step fails to authenticate (403): the subject, tag or scope of the credential is wrong; the error is generic. Compare the subject with the one above.
- `Branch "main" is not allowed to deploy`: the environment lacks the `main` deployment branch policy.
- `Tested tree SHA mismatch`: `main` advanced between `validate` and `analyze` and PR merge ref drifted; update/re-run the PR checks.
- `curl` to `/api/system/status` times out: the ACL grant is missing or wrong (port 9000, destination IP) or the SonarQube node is offline.
- "Quality Gate check timeout exceeded": the server was still processing the report; inspect the Compute Engine log before raising `180` s.

## Quality gate and baseline

- Verified on 2026-12-07 through the API: the project's gate now enforces three conditions on new code, new coverage below 80 %, duplicated lines above 3 % and any new violation. The ratings and hotspot targets below are not conditions. The analysis token cannot read or change gates (administration endpoints refuse it).
- Targets: 0 new issues, 0 new vulnerabilities/bugs, 0 unreviewed hotspots, new-code coverage >= 80 %, duplication <= 3 %, A ratings.
- Verified on 2026-12-07: the analysis covers Kotlin (about 6,500 lines), TypeScript (about 1,400) and web files, with 88.9 % coverage. The server has the third-party Community Branch Plugin 26.11.0 installed (it matches the server version). A disposable-project experiment the same day proved branch and pull request analysis, independent branches, a failing gate on two deliberate violations (and a passing one after removing them) and that the production project stayed untouched; see `MEMORY.md`.
- Pitfalls found by that experiment: a branch analysis needs `sonar.newCode.referenceBranch` or the gate's new-code conditions pass vacuously (pull request analyses compare with their base and do not need it); the scanner detects the branch from GitHub's environment, so name it explicitly when analysing a branch; the default Kotlin profile has only 54 rules (for example, "unused variable" is not one of them).
- Since `main` is no longer analysed in CI, the project's `main` branch keeps the 2026-12-07 analysis; refresh it with a local scan (below) when its history matters.
- Baseline before this work: 1 vulnerability (`kotlin:S6474`, missing Gradle dependency verification, fixed by `gradle/verification-metadata.xml`), 0 bugs, 0 code smells.

## Troubleshooting

- "analysis has failed" with `Invalid value of sonar.tests`: a module lacks `src/test/kotlin`; the root build only sets `sonar.tests` when the directory exists.
- Coverage missing: run `check` first, then confirm the XML reports exist.
- 403 on API reads: the token lacks Browse/administer permissions for that endpoint.

## Release gate

The quality gate is not part of the release path any more. The release reconciler (`.github/workflows/reconcile.yaml`) is triggered by the `validate` workflow run (tests, Detekt, boundaries, the Trivy source scan) and by an hourly or manual run that requires a successful `validate` run for the tip of `main`. A failing SonarQube gate is visible on the pull request before the merge and does not block a release by itself.

## Frontend (Angular)

The same analysis covers the Angular code. `build.gradle.kts` sets `sonar.sources=frontend/src/app`, treats `*.spec.ts` as tests and reads `frontend/coverage/frontend/lcov.info` through `sonar.javascript.lcov.reportPaths`; `sonar.typescript.tsconfigPaths` points at the three tsconfig files. In CI, the `frontend` job runs `npm run lint` and `npm run test:coverage` once, rewrites `SF:` paths to `SF:frontend/` in `coverage/frontend/lcov.info`, and uploads `sonar-lcov` for `sonar-pull-request.yaml` to consume without rerunning npm or Gradle.

Locally: `cd frontend && npm ci && npm run test:coverage`, then run the scan as described above. The SonarQube server's gate conditions (new code coverage and duplication thresholds) are configured on the server, not in this repository.

### Job duration

Before the 2026-12-08 PostgreSQL migration, `:sonar` took ~10–13 minutes (including 145–510 s server wait); after co-locating PostgreSQL with SonarQube, `:sonar` dropped to 46 s (`5.4 s` gate wait in run `48139014837`), while duplicated Gradle/npm execution kept total PR Sonar runtime at 10m 13s. Decoupling scanning into standalone `sonar-scanner-cli` on `workflow_run` removes the duplicated build and manual approval gate.
