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

## CI (GitHub Actions over Tailscale)

SonarQube is reachable only on the LAN or the tailnet, so the `sonar` job in `.github/workflows/ci.yaml` runs on a GitHub-hosted `ubuntu-24.04` runner that joins the tailnet for the duration of the job with `tailscale/github-action` (pinned by commit SHA), using workload identity federation: an ephemeral node tagged `tag:ci`, no long-lived Tailscale secret. The job analyses against the SonarQube node's tailnet address (`SONAR_HOST_URL`, default `http://x.y.z.a:9000`). Because this uses a numeric IP, the action disables Tailscale DNS acceptance to preserve public DNS resolution for GitHub and Gradle services. The Sonar URL is plain HTTP, but it only travels inside the WireGuard tunnel; do not use it outside the tailnet. Local runs keep `https://sonarqube.alexandermora.de`. TLS verification is never disabled.

The job runs only for pushes to `main` and manual runs, never for pull requests, and needs no GraalVM (only the release workflow's native job does): JDK 25, Docker (Testcontainers) and about 4 GB of RAM.

### One-time Tailscale setup
1. Access controls: add `"tagOwners": {"tag:ci": ["autogroup:admin"]}` and a grant `{"src": ["tag:ci"], "dst": ["x.y.z.a"], "ip": ["tcp:9000"]}`.
2. Settings > Trust credentials > Credential > OpenID Connect: issuer **GitHub**, subject `repo:athegreat90/minecraft-modsync:ref:refs/heads/main`, scope **Auth Keys: Write**, tag `tag:ci`. Generate it, then copy the **Client ID** and the **Audience**. Neither is secret; the Client ID can be copied again from the same page.

### One-time GitHub setup (Settings > Secrets and variables > Actions)
- Secrets: `TS_OAUTH_CLIENT_ID` (the federated identity Client ID), `TS_AUDIENCE`, `SONAR_TOKEN`.
- Variable (optional override): `SONAR_HOST_URL` = `http://x.y.z.a:bbbb`. The tailnet IP stays stable unless the node is re-registered; change the variable if it does.

### Alternative: self-hosted runner
Put the runner host itself on Tailscale (`tailscale up`), set `runs-on` to its labels and remove the Tailscale step. You then own the host's RAM, disk, patching and isolation, and it must never run pull-request code.

### Troubleshooting CI
- Tailscale step fails to authenticate: the subject must match the running ref exactly (`refs/heads/main`); manual runs from other branches fail by design. Check that the tag exists in the ACL and the credential has `auth_keys` write.
- `curl` to `/api/system/status` times out: the ACL grant is missing or wrong (port 9000, destination IP) or the SonarQube node is offline.

## Quality gate and baseline

- Verified on 2026-12-07 through the API: the project's gate now enforces three conditions on new code, new coverage below 80 %, duplicated lines above 3 % and any new violation. The ratings and hotspot targets below are not conditions. The analysis token cannot read or change gates (administration endpoints refuse it).
- Targets: 0 new issues, 0 new vulnerabilities/bugs, 0 unreviewed hotspots, new-code coverage >= 80 %, duplication <= 3 %, A ratings.
- Verified on 2026-12-07: the project holds only the `main` branch, and the analysis covers Kotlin (about 6,500 lines), TypeScript (about 1,400) and web files, with 88.9 % coverage. The server has the third-party Community Branch Plugin 26.11.0 installed (it matches the server version); no branch or pull-request analysis has been run against it, CI skips pull requests, and the Tailscale identity only trusts `refs/heads/main`. Testing it needs a disposable project key and a separate identity, see the experiment notes in `MEMORY.md`.
- Baseline before this work: 1 vulnerability (`kotlin:S6474`, missing Gradle dependency verification, fixed by `gradle/verification-metadata.xml`), 0 bugs, 0 code smells.

## Troubleshooting

- "analysis has failed" with `Invalid value of sonar.tests`: a module lacks `src/test/kotlin`; the root build only sets `sonar.tests` when the directory exists.
- Coverage missing: run `check` first, then confirm the XML reports exist.
- 403 on API reads: the token lacks Browse/administer permissions for that endpoint.

## Release gate

The release reconciler (`.github/workflows/reconcile.yaml`) is triggered by the `validate` workflow run, which contains the `sonar` job with `sonar.qualitygate.wait=true`. A failed quality gate therefore fails `validate`, and that run dispatches no development prerelease; scheduled and manual reconciliations also require a successful `validate` run for the tip of `main`. The gate checks the tip only, so it delays rather than blocks a failing commit: a later reconciliation also dispatches earlier unreleased commits, unless a newer commit of the same version is already released.

## Frontend (Angular)

The same analysis covers the Angular code. The root Gradle module sets `sonar.sources=frontend/src/app`, treats `*.spec.ts` as tests and reads `frontend/coverage/frontend/lcov.info` through `sonar.javascript.lcov.reportPaths`; `sonar.typescript.tsconfigPaths` points at the three tsconfig files. In CI the `sonar` job runs `gradle test jacocoTestReport sonar --info` (SonarQube reads only the JaCoCo reports and the compiled classes, so the checks `validate` already runs are not repeated, and `--info` logs per-sensor timings). It first runs `npm run test:coverage` (Vitest with the v8 provider, which writes the LCOV file) and rewrites the report paths to be repository-relative (`sed 's#^SF:#SF:frontend/#'`); the existing JaCoCo reports are reused, so tests are not run twice for Sonar. ESLint, unit tests and the production build also run in the separate `frontend` CI job so they stay off the critical path.

Locally: `cd frontend && npm ci && npm run test:coverage`, then run the scan as described above. The first CI run on `main` after this change is what verifies the frontend analysis against the quality gate; the SonarQube server's gate conditions (new code coverage and duplication thresholds) are configured on the server, not in this repository.

### Job duration

Measured on `main` after 0.5.0: the `sonar` job took about 17-18 minutes (baseline before the Angular analysis: 12-16). About 3 minutes were the Gradle build and server tests, 9 seconds `npm ci` and the Angular coverage, and 13.6 minutes the `:sonar` task (analysis plus the quality-gate wait, `sonar.qualitygate.timeout=300`). `sonar` runs in parallel with `validate` and is the critical path of the workflow. Sonar runs only for pushes to `main` (its tailnet identity trusts only that ref), so changes to the job can only be measured after a merge; read the sensor timings in the `--info` log before changing the scan scope.
