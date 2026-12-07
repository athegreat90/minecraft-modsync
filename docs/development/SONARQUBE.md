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

## CI (pull requests only)

SonarQube runs only for pull requests, in `.github/workflows/sonar-pull-request.yaml`; the main pipeline (`validate`, `release`, `reconcile`) no longer runs it, and a policy test (`scripts/repository/test_workflow_policy.py`) keeps it that way. Pull requests are analysed in the production project through the third-party Community Branch Plugin (`sonar.pullrequest.key/branch/base`), so each one appears as a pull request entry and never changes the project's `main` branch.

SonarQube is reachable only on the LAN or the tailnet, so the job runs on a GitHub-hosted `ubuntu-24.04` runner that joins the tailnet with `tailscale/github-action` (pinned by commit SHA), using workload identity federation: an ephemeral node tagged `tag:ci-sonar`, no long-lived Tailscale secret. It analyses against the SonarQube node's tailnet address (`SONAR_HOST_URL`, default `http://x.y.z.a:9000`); the action disables Tailscale DNS acceptance because the address is numeric. The URL is plain HTTP but only travels inside the WireGuard tunnel. Local runs keep `https://sonarqube.alexandermora.de`. TLS verification is never disabled.

Controls, all enforced by the workflow and checked by the policy test:
- The job runs in the `sonar-trusted` environment, limited to the `refs/pull/*/merge` ref and with a required reviewer: a same-repository pull request can edit the workflow, so each scan waits for an approval on GitHub ("Review deployments") before it gets the Tailscale identity and the token.
- Forks, Dependabot and draft pull requests are skipped (reported as skipped, never as success). `pull_request_target` is never used.
- The job checks out the exact head commit with full history; `id-token: write` exists only on that job.
- One scan per pull request at a time; a newer push cancels the older one.
- `sonar.qualitygate.wait=true` with `sonar.qualitygate.timeout=900`: the server needs 3 to 9 minutes to process a report (about 4 for the production project), so the default 300 s leaves almost no margin.

A scan takes about 13 to 20 minutes once approved: the build and tests take about 3 minutes, then come the upload, the server's processing and the gate wait. It is not a required check (the repository has no branch protection or rulesets).

### One-time Tailscale setup
1. Access controls: `"tagOwners": {"tag:ci-sonar": ["autogroup:admin"]}` and a grant `{"src": ["tag:ci-sonar"], "dst": ["x.y.z.a"], "ip": ["tcp:9000"]}`. Nothing else: no SSH, PostgreSQL or other hosts.
2. Settings > Trust credentials > OpenID Connect: issuer **GitHub**, scope **Auth Keys: Write**, tag `tag:ci-sonar`, subject `repo:athegreat90@6455700/minecraft-modsync@1441291993:environment:sonar-trusted`. GitHub puts the numeric owner and repository ids into the subject of this repository (verified by printing the claims of an experiment job); a subject without them is rejected with a generic 403. The subject does not contain the ref: the branch restriction comes from the environment's deployment branch policy.

### One-time GitHub setup
- Environment `sonar-trusted` (Settings > Environments): deployment branches `refs/pull/*/merge`, required reviewer = the maintainer. "Prevent self-review" is off because the maintainer is the only collaborator.
- Environment secrets: `TS_SONAR_OAUTH_CLIENT_ID`, `TS_SONAR_AUDIENCE` (from the credential above) and `SONAR_TOKEN` (a token of the production project that can run analyses). Optional repository variable `SONAR_HOST_URL`.
- The old `tag:ci` identity and the repository secrets `TS_OAUTH_CLIENT_ID`, `TS_AUDIENCE` and `SONAR_TOKEN` are no longer used by any workflow; delete them when convenient.

### Troubleshooting CI
- Tailscale step fails to authenticate (403): the subject, tag or scope of the credential is wrong; the error is generic. Compare the subject with the one above.
- `Branch "refs/pull/N/merge" is not allowed to deploy`: the environment lacks the `refs/pull/*/merge` branch policy.
- `curl` to `/api/system/status` times out: the ACL grant is missing or wrong (port 9000, destination IP) or the SonarQube node is offline.
- "Quality Gate check timeout exceeded": the server was still processing the report; the scan result is unaffected. Look at the Compute Engine log before raising the timeout again.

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

The same analysis covers the Angular code. The root Gradle module sets `sonar.sources=frontend/src/app`, treats `*.spec.ts` as tests and reads `frontend/coverage/frontend/lcov.info` through `sonar.javascript.lcov.reportPaths`; `sonar.typescript.tsconfigPaths` points at the three tsconfig files. In CI the pull request scan runs `gradle test jacocoTestReport sonar --info` (SonarQube reads only the JaCoCo reports and the compiled classes, so the checks `validate` already runs are not repeated, and `--info` logs per-sensor timings). It first runs `npm run test:coverage` (Vitest with the v8 provider, which writes the LCOV file) and rewrites the report paths to be repository-relative (`sed 's#^SF:#SF:frontend/#'`); the existing JaCoCo reports are reused, so tests are not run twice for Sonar. ESLint, unit tests and the production build also run in the separate `frontend` CI job so they stay off the critical path.

Locally: `cd frontend && npm ci && npm run test:coverage`, then run the scan as described above. The SonarQube server's gate conditions (new code coverage and duplication thresholds) are configured on the server, not in this repository.

### Job duration

Measured on `main` before the job was removed (8 runs): median about 12 minutes, range 7 to 21. A scan in the experiment took 13 to 20 minutes: about 3 minutes for the build and tests, and the rest the `:sonar` task (analysis, report upload and the server's processing, which took 177 to 510 s). The scan no longer sits on the release critical path. Read the sensor timings in the `--info` log before changing the scan scope.
