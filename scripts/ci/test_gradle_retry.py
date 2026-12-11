"""Retry policy of gradle_retry.py, using the output of the real HTTP 429 incidents."""
import contextlib
import io
import os
import pathlib
import sys
import tempfile
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import gradle_retry

MIRROR = "https://mirror.example/maven2/"


def failure(detail):
    return f"> Task :x FAILED\n\n* What went wrong:\n{detail}\n\n* Try:\n> Run with --stacktrace\n\nBUILD FAILED in 20s\n"


def repository(url, reason):
    return failure(f"A problem occurred configuring project ':build-logic'.\n> Could not GET '{url}'.\n   > {reason}")


TOO_MANY = "Received status code 429 from server: Too Many Requests"
CENTRAL = "https://repo.maven.apache.org/maven2/"
# Run 48501899548 and 48623432961 (PR #93).
KOTLIN_BOM = failure(
    "Error resolving plugin [id: 'modsync.root']\n"
    "> A problem occurred configuring project ':build-logic'.\n"
    "   > Could not resolve all artifacts for configuration 'classpath'.\n"
    "      > Could not resolve org.jetbrains.kotlin:kotlin-stdlib:2.4.21.\n"
    "            > Could not resolve org.jetbrains.kotlin:kotlin-gradle-plugins-bom:2.4.21.\n"
    f"                  > Could not GET '{CENTRAL}org/jetbrains/kotlin/kotlin-gradle-plugins-bom/2.4.21/kotlin-gradle-plugins-bom-2.4.21.pom'.\n"
    f"                     > {TOO_MANY}\n"
    "         > Repository Gradle Central Plugin Repository is disabled due to earlier error."
)
# Run 48637254795 and the incident of commit 963fe05.
SPOTLESS_OKHTTP = failure(
    "Execution failed for task ':build-logic:generatePrecompiledScriptPluginAccessors'.\n"
    "> Could not resolve all files for configuration ':build-logic:precompiledScriptPluginAccessorsGenerationClasspath'.\n"
    "   > Could not resolve com.squareup.okhttp3:okhttp:4.12.0.\n"
    f"      > Could not GET '{CENTRAL}com/squareup/okhttp3/okhttp/4.12.0/okhttp-4.12.0.pom'.\n"
    f"         > {TOO_MANY}"
)

TRANSIENT = {
    "kotlin bom": KOTLIN_BOM,
    "spotless okhttp": SPOTLESS_OKHTTP,
    "kotlin dsl plugin": repository(
        "https://plugins.gradle.org/m2/org/gradle/kotlin/gradle-kotlin-dsl-plugins/6.7.13/gradle-kotlin-dsl-plugins-6.7.13.pom",
        TOO_MANY),
    "server error": repository(CENTRAL + "a.pom", "Received status code 503 from server: Service Unavailable"),
    "read timeout": repository(CENTRAL + "a.jar", "Read timed out"),
    "connect timeout": repository(CENTRAL + "a.jar", "Connect to repo.maven.apache.org:443 failed: Connect timed out"),
    "connection reset": repository(CENTRAL + "a.jar", "Connection reset"),
    "head request": failure(f"> Could not HEAD '{CENTRAL}a.pom'.\n   > {TOO_MANY}"),
    "reason on the same line": failure(f"> Could not GET '{CENTRAL}a.pom'. {TOO_MANY}"),
}

FATAL = {
    "application 429 in test output": "ModrinthTest > rateLimit FAILED\n    Received status code 429 from server\n"
        + failure("Execution failed for task ':modsync-modrinth:test'.\n> There were failing tests."),
    "integration test connection reset": "java.net.SocketException: Connection reset\n"
        + failure("Execution failed for task ':modsync-server:test'.\n> There were failing tests."),
    "compilation": failure("Execution failed for task ':modsync-agent:compileKotlin'.\n> Compilation error."),
    "formatting": failure("Execution failed for task ':spotlessKotlinCheck'.\n> The following files had format violations"),
    "dependency verification": failure(
        "Dependency verification failed for configuration ':classpath'\n"
        f"> Could not GET '{CENTRAL}a.module'.\n   > {TOO_MANY}"),
    "unauthorized": repository(CENTRAL + "a.pom", "Received status code 401 from server: Unauthorized"),
    "invalid certificate": repository(CENTRAL + "a.pom", "PKIX path building failed"),
    "not found": repository(CENTRAL + "a.pom", "Received status code 404 from server: Not Found"),
    "no failure block": f"Could not GET '{CENTRAL}a.pom'. {TOO_MANY}",
}


class Fake:
    """Stands in for one Gradle execution per call and records what the helper did around it."""

    def __init__(self, *results, seconds=20):
        self.results, self.seconds = list(results), seconds
        self.mirrors, self.sleeps, self.now = [], [], 0.0

    def execute(self, command, env):
        self.mirrors.append(env.get("MAVEN_MIRROR_URL"))
        self.now += self.seconds
        return self.results.pop(0)

    def sleep(self, seconds):
        self.sleeps.append(seconds)
        self.now += seconds

    def run(self, env=None, **options):
        with contextlib.redirect_stdout(io.StringIO()):
            return gradle_retry.run(
                ["gradle", "check"], {"FALLBACK_MAVEN_MIRROR": MIRROR} if env is None else env,
                execute=self.execute, sleep=self.sleep, clock=lambda: self.now, **options)


class ClassificationTests(unittest.TestCase):
    def test_repository_failures_are_transient(self):
        for name, log in TRANSIENT.items():
            with self.subTest(name):
                self.assertTrue(gradle_retry.is_transient(log))

    def test_everything_else_is_fatal(self):
        for name, log in FATAL.items():
            with self.subTest(name):
                self.assertFalse(gradle_retry.is_transient(log))


class RetryTests(unittest.TestCase):
    def test_success_runs_once_without_a_mirror(self):
        fake = Fake((0, ""))
        self.assertEqual(fake.run(), 0)
        self.assertEqual((fake.mirrors, fake.sleeps), ([None], []))

    def test_the_mirror_is_used_only_after_a_transient_failure(self):
        fake = Fake((1, KOTLIN_BOM), (0, ""))
        self.assertEqual(fake.run(), 0)
        self.assertEqual((fake.mirrors, fake.sleeps), ([None, MIRROR], [60]))

    def test_gives_up_after_three_attempts_without_a_final_wait(self):
        fake = Fake((1, KOTLIN_BOM), (1, SPOTLESS_OKHTTP), (7, KOTLIN_BOM))
        self.assertEqual(fake.run(), 7)
        self.assertEqual((fake.mirrors, fake.sleeps), ([None, MIRROR, MIRROR], [60, 60]))

    def test_a_build_failure_is_not_retried_and_keeps_its_exit_code(self):
        fake = Fake((3, FATAL["compilation"]))
        self.assertEqual(fake.run(), 3)
        self.assertEqual(len(fake.mirrors), 1)

    def test_no_retry_once_the_time_budget_is_spent(self):
        fake = Fake((1, KOTLIN_BOM), seconds=700)
        self.assertEqual(fake.run(budget=720), 1)
        self.assertEqual((len(fake.mirrors), fake.sleeps), (1, []))

    def test_without_a_fallback_mirror_it_still_retries(self):
        fake = Fake((1, KOTLIN_BOM), (0, ""))
        self.assertEqual(fake.run(env={}), 0)
        self.assertEqual(fake.mirrors, [None, None])

    def test_writes_the_outcome_to_the_job_summary(self):
        with tempfile.TemporaryDirectory() as temp:
            summary = pathlib.Path(temp) / "summary.md"
            Fake((1, KOTLIN_BOM), (0, "")).run(env={"FALLBACK_MAVEN_MIRROR": MIRROR, "GITHUB_STEP_SUMMARY": str(summary)})
            self.assertIn("MIRROR_FALLBACK_SUCCESS", summary.read_text(encoding="utf-8"))


class ExecuteTests(unittest.TestCase):
    def test_streams_combined_output_and_returns_the_real_exit_code(self):
        script = "import sys; print('out'); print('err', file=sys.stderr); sys.exit(5)"
        with contextlib.redirect_stdout(io.StringIO()) as shown:
            code, output = gradle_retry.execute([sys.executable, "-c", script], dict(os.environ))
        self.assertEqual(code, 5)
        for text in (output, shown.getvalue()):
            self.assertIn("out", text)
            self.assertIn("err", text)


if __name__ == "__main__":
    unittest.main()
