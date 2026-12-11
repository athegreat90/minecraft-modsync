# Dependency resolution in CI

CI and releases download from Maven Central and the Gradle Plugin Portal, and fall back to the Google Maven mirror when a repository fails transiently. A private Nexus was evaluated and **not** adopted.

## Retry behaviour

Every Gradle build in `ci.yaml` and `release.yaml` runs through `scripts/ci/gradle_retry.py`.

| Attempt | Repositories | When |
|---|---|---|
| 1 | public | always |
| 2, 3 | `FALLBACK_MAVEN_MIRROR` first, then public | 60 s after a transient failure |

- **Retried:** Gradle `Could not GET`/`Could not HEAD` with HTTP 429, 50x, a timeout or a connection reset.
- **Never retried:** compile, test, formatting or dependency verification failures, 401/404, TLS errors, and 429s printed by application tests.
- No new attempt starts after 12 minutes.
- The job summary shows `DIRECT_SUCCESS`, `MIRROR_FALLBACK_SUCCESS`, `NON_RETRYABLE_BUILD_FAILURE` or `REPOSITORY_RETRIES_EXHAUSTED`.

Releases take the helper from the workflow's own commit, so commits older than the helper can still be released.

To go back to the previous behaviour, revert the commit that introduced the helper.

## Why: HTTP 429 incidents

Maven Central rate-limits the shared addresses of GitHub runners.

| Run | Where | Artifact that got the 429 |
|---|---|---|
| 48422632231 | release, native | `graalvm-reachability-metadata:0.11.5` |
| 48501899548 | release | `kotlin-gradle-plugins-bom:2.4.21` |
| 48623432961 (attempt 1) | pull request #93 | `kotlin-gradle-plugins-bom:2.4.21` |
| 48637254795 | release | `okhttp:4.12.0` (via Spotless) |

## Diagnosing a failure

1. `REPOSITORY_RETRIES_EXHAUSTED`: both the public repositories and the mirror failed. Re-run later.
2. `NON_RETRYABLE_BUILD_FAILURE` with a download error: read the reason under `Could not GET`. If it is genuinely transient, add it to `REPOSITORY_FAILURE` in the helper, with a test.
3. Never regenerate `gradle/verification-metadata.xml` to make a mirrored artifact pass.

Possible contributor, not verified: the repository's Actions cache was at 10.7 GB against a 10 GB quota (2026-12-11), so Gradle caches may be evicted early.

## Nexus evaluation (2026-12-11)

**Verdict: public repositories with mirror fallback. Do not put Nexus in CI.**

Measured on a Windows PC on the same LAN as Nexus (connected through Tailscale), at commit `447e032`, running `compileTestKotlin --no-build-cache`, with an empty Gradle home unless stated.

| Scenario | Runs | Median | Range |
|---|---|---|---|
| Maven Central | 3 | 112.8 s | 112.2 to 112.9 |
| Google mirror | 3 | 135.1 s | 109.7 to 142.7 |
| Nexus, empty cache | 1 | 147.0 s | |
| Nexus, warm cache | 3 | 106.3 s | 103.1 to 107.0 |
| Warm Gradle cache, no Nexus | 3 | 47.9 s | 47.7 to 48.1 |
| Nexus unreachable | 1 | build fails after 19.1 s | |

- A warm Nexus saves about 6 s (6 %) on the LAN. An empty one costs 34 s.
- A GitHub runner reaches Nexus over the internet and would also pay for Tailscale setup. That was not measured, but it can only be slower than the LAN.
- If Nexus is unreachable, Gradle does **not** move on to the next repository: the build fails. Nexus-first would need its own preflight and fallback.
- The Gradle cache saves far more (65 s) than any repository choice.
- The Google mirror does not host Plugin Portal artifacts (`kotlin-dsl` returns 404); the Plugin Portal stays in the repository list, so builds are unaffected.

Cache evidence: Nexus served 3,453 requests and logged 913 upstream requests; its data grew from 15 MB to 368 MB. The incident artifacts were all served through it.

Host (Orange Pi 5 Max, shared with SonarQube and Kafka): Nexus used about 2 GB RAM and peaked at 84 % of one core during the cold run; 3.5 GB RAM stayed available, with no swap. SonarQube analysis time was not measured.

Not measured: GitHub-hosted runners, concurrent builds, release and native builds through Nexus.

Reconsider if repository failures keep happening despite the fallback.

## Nexus configuration

For local use only: `MAVEN_MIRROR_URL=https://<nexus-host>/repository/maven-ci/`.

Added on 2026-12-11 (Nexus Community 3.99.2):

| Repository | Type | Content |
|---|---|---|
| `gradle-plugins` | proxy | `https://plugins.gradle.org/m2/` |
| `maven-ci` | group | `maven-central`, `gradle-plugins` |

Existing repositories were not changed. To roll back, delete `maven-ci`, then `gradle-plugins`.
