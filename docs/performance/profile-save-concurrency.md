# Personal profile saves under concurrency (WP03)

This page covers how concurrent `PUT /api/v1/personal/{id}` saves are tested, and the local comparison of
0.22.2 (`de98d9f`) with this change. Numbers from the QA host and from Galera are recorded elsewhere. Numbers from
different machines cannot be compared.

**Performance acceptance is still open.** It needs the full Tier 2 run and the independent Tier 3 QA. The local smoke
comparison below is a diagnostic, not an acceptance result.

## Test tiers

| Tier | Where | What | When |
|---|---|---|---|
| 1 | Every build | **Database:** MariaDB 11.4 (Testcontainers) with a local fake Modrinth; no real provider is contacted. **`ProfileConcurrencyIntegrationTest`:** no lock or pooled connection is held while Modrinth answers; deadlock replay without a second provider lookup; distinct and same-id races; the parent-insert collision replay; concurrent and adjacent replacements; refusal to join a caller's transaction; the generated SQL. **`ProfileIntegrityIntegrationTest`:** canonical profile ids; rollback after the artifact rows and after a flushed audit row; restore on a failed replacement; duplicate project ids; the client authorization check on real GET payloads; project ids that differ only in letter case. **`ProfileExclusionIntegrationTest`:** user-created hashes are never sent to Modrinth once their registration is visible, with batches of 100. **`ProfileErrorContractIntegrationTest`:** retry exhaustion, a real lock wait timeout (test-only `innodb_lock_wait_timeout=2`), Modrinth outage, an unknown commit outcome, no internals in the bodies. **`ProfileMaintenanceIntegrationTest`:** the plain maintenance 503. **`ProfileRetryTest`:** the failure classifier, the attempt cap and the pause bounds, without a database. **`ProfileLoadBenchmark.benchmarkFixturesStartFromTheDeclaredState`:** the benchmark fixtures. | CI |
| 2 | `ProfileLoadBenchmark.loadMatrix`, only with `MODSYNC_PROFILE_LOAD=1` | The `full` profile below; the `smoke` profile is the 8-scenario subset used for the diagnostic comparison (including `replace-drifted`). | Local, by hand |
| 3 | QA host | The original Codex harness and the scenarios listed under [Tier 3](#tier-3-qa-scenarios). | Independent QA, not run here |
| Galera | Phase 8 | Same as Tier 3 on the Galera cluster. Certification conflicts surface as error 1213 at commit and are replayed like deadlocks; how they are wrapped has not been verified. | PENDING_PHASE_8 |

## Benchmark method (`ProfileLoadBenchmark`)

- **Isolation:** before deleting anything, every scenario (and every test of the profile harness) checks that:
  - its JDBC URL is one the Testcontainers fixture (`SharedMariaDb`) issued in this run, and still has the form of
    one: a local host, a port and a per-class `test_*` schema;
  - the server behind it is that container: on the connection used for the reset, `DATABASE()` is the class's schema
    and `@@hostname` equals the container's host name (its container id).

  A lookalike URL such as `jdbc:mariadb://localhost:3306/test_x`, or any server other than the run's own container, is
  refused before a single row is touched. It then deletes
  every profile, artifact row and `profile-saved` audit row, and seeds its own fixture:
  - `populated`: 500 profiles of one user, named after a per-scenario generation, inserted with JDBC batches from a
    fixed seed;
  - `empty`: nothing.

  The fixture that the `replace-*` modes overwrite exists only in those modes (`replace-drifted` adds one artifact row
  its payload does not list). Parent, artifact and audit counts are asserted before the writers start. A row from an
  earlier generation fails the run.
- **Generation fence:** every benchmark request carries its scenario's generation in `X-Benchmark-Generation`. A
  test-only filter, first in the chain (before authentication and any database access), refuses any other generation
  with 410 and counts the requests it admits. A new scenario starts only when no request is counted and no pooled
  connection is in use (steady for 1 s, at most 120 s, otherwise the run aborts), and it advances the generation under
  the filter's lock, so a request the client gave up on can never write into a later fixture. Every reset, the
  per-test one of the JUnit lifecycle included, goes through this wait and advance, and generations are never reused
  within a class run. Profile ids are not derived from the generation: request ids and the replace fixture's id
  depend only on the seed and the scenario's name, so the same seed gives the same ids whatever ran before (scenario
  order, earlier tests in the class). The generation appears only in profile names, as the fence's marker.
- **Accounting:** each planned request is recorded exactly once (single assignment per slot), with one outcome:
  - `SAVED`, `READ`;
  - `EXPECTED_CONFLICT`: a 409 to the user who lost a same-id race (`same-id-two-users` only), when the stored owner
    is another player whose save of that id succeeded in the same scenario. A 409 against seeded or foreign
    ownership, or one whose winning save is missing (all requests for the id answered 409, or the owner's own request
    failed), is `UNEXPECTED_CONFLICT`;
  - `UNEXPECTED_CONFLICT`, `HTTP_500`, `HTTP_503` (with its code), `OTHER_STATUS`, `TRANSPORT_ERROR`, `TIMEOUT` (30 s).

  Each slot ends completed, incomplete (started, no answer by the round deadline) or never started:
  `planned = completed + incomplete + neverStarted` and `started = completed + incomplete` are checked. A 503 is
  never a success. A round with an incomplete operation ends the scenario unqualified. The CSV has one row per planned
  slot with its own number (warm-up in `<label>-warmup.csv`); before writing, the whole export is reconciled with the
  JSON scenarios. A scenario that fails anywhere from its rounds to the probe's close (a sampler that does not stop,
  a counter query that fails, a verification error) still exports every planned slot once and an unqualified partial
  record; a failing warm-up's partial record is kept apart (`warmupPartial`) and its rows stay in the warm-up CSV. The
  run's environment is captured before measurement, so the JSON never depends on the database after a failure.
- **Consistency after each scenario,** checked against what each slot submitted (each slot submits a distinct name, and
  the replace modes rotate their artifacts), outside the measured interval:
  - the owner is the saving player;
  - the payload equals a successful submission of the last round that saved the id, and the name column its name;
  - artifact rows equal that submission's artifacts. The database selects the child rows by joining them to the
    profile on the key, under the column collation the foreign key uses, and compares each row's stored id byte for
    byte: every matched row is counted, only exact spellings are compared as artifacts, so an extra row, a missing row
    or a row under any spelling the collation takes for the id (letter case, fullwidth forms) is a violation;
  - every successful save answered a unique correlation id, and the `profile-saved` audits hold each once and nothing
    else.
- **Modes:**
  - `MODSYNC_PROFILE_LOAD_MODE=candidate` (the default) fails on any unexpected outcome, after writing the results.
  - `baseline` records the failures, finishes, and marks the run `"qualified": false`. A failing baseline is never
    qualified.
- **Metrics:**
  - nearest-rank p50/p95/p99 for saved PUTs, all PUTs and GETs;
  - saved writes/s, reads/s, completed operations/s and expected conflicts/s, over each round's wall time: from its
    first recorded operation start to its last completion, or to the deadline when an operation was still running;
  - the probe is read before any verification query; verification queries are reported apart
    (`verificationQuestions`);
  - MariaDB `Questions`, `Com_*` and InnoDB deadlock and row-lock counters;
  - transactions per save (a `TransactionExecutionListener`);
  - Hikari acquisitions, acquisition wait and connection usage;
  - Hibernate statements;
  - replays;
  - CPU, allocation and GC.

  The pool sampler can be turned off per scenario. A warmup scenario runs first and is discarded.
- **Environment recorded:** seed, JVM and flags, processors, heap, pool size (5, unchanged), connection timeout, MariaDB
  version and isolation.
- **Output:**
  - `modsync-server/build/profile-load/<label>.json`, with the environment and one entry per scenario;
  - `<label>-requests.csv`, one row per request.

### Running Tier 2

On the candidate (this branch), with nothing else running:

```bash
MODSYNC_PROFILE_LOAD=1 MODSYNC_PROFILE_LOAD_MODE=candidate MODSYNC_PROFILE_LOAD_PROFILE=full \
MODSYNC_PROFILE_LOAD_LABEL=after-1 \
  python scripts/gradle.py :modsync-server:test --tests '*ProfileLoadBenchmark.loadMatrix' --rerun
```

For the baseline, production source stays exactly as released; only test sources are added:
1. Create a detached worktree of the previous release (`git worktree add --detach <worktree> de98d9f`).
2. Copy `ProfileApiHarness.kt`, `ProfileLoadBenchmark.kt`, `ProfileLoadLedger.kt`, `ProfileLoadProbe.kt` and
   `SharedMariaDb.kt` from `modsync-server/src/test/kotlin/de/alexandermora/modsync/server/` into the same folder there.
3. In the same folder, write `ClientAuthorizationCheck.kt` as a no-op: `internal fun assertClientAuthorized(expected:
   List<Artifact>, downloaded: PersonalProfile) = Unit`. The client's shared authorization function does not exist at
   `de98d9f`; this is the only test-only adaptation.
4. Prove that production source is untouched, and record the result with the run:
   `git -C <worktree> status --porcelain -- ':(glob)**/src/main/**'` must print nothing, and
   `git -C <worktree> diff --quiet de98d9f -- ':(glob)**/src/main/**'` must exit 0.
5. Run the same command there, with `MODSYNC_PROFILE_LOAD_MODE=baseline` and `MODSYNC_PROFILE_LOAD_LABEL=before-1`.

Alternate baseline and candidate runs (at least three of each), keep the same `MODSYNC_PROFILE_LOAD_SEED`, and remove the
worktree afterwards.

The `full` profile:
- populated table, writers 1/2/5/10/20, all six modes (`distinct-same-user`, `distinct-two-users`, `same-id-same-user`,
  `same-id-two-users`, `replace-same-owner`, `mixed`), sequential and random ids, 0 and 3 artifacts;
- empty-table races (2/5/20 writers);
- 200-artifact saves (1 and 5 writers);
- all of it repeated three times.

A full run takes several hours on a laptop.

## Local smoke comparison (Windows laptop, Docker Desktop, MariaDB 11.4.14, JDK 25.0.2, 16 processors, pool 5)

Setup:
- `smoke` profile, 100 requests per scenario (20 for the 200-artifact one), seed 20261217;
- three baseline and three candidate runs, alternating;
- medians of the three runs, in milliseconds.

Round 1 measured the candidate before O2; round 2 measured it with O2.

| Scenario | p50 base | p50 cand r1 | p50 cand r2 | p95 base (r2) | p95 cand r2 | saved/s base→cand r2 |
|---|---|---|---|---|---|---|
| 1 writer, replace, 0 artifacts | 13.9 / 14.4 | 16.9 (+22 %) | 16.5 (+14 %) | 17.3 | 19.3 (+12 %) | 68.6 → 60.0 |
| 1 writer, distinct ids, 3 artifacts | 24.6 / 24.7 | 25.7 (+4 %) | 31.9 (+29 %) | 30.7 | 36.6 (+19 %) | 39.2 → 30.9 |
| 20 writers, replace one profile, 0 artifacts | 52.7 / 52.4 | 59.7 (+13 %) | 74.9 (+43 %) | 89.7 | 125.0 (+39 %) | 232.8 → 164.3 |
| same, pool sampler off | 49.5 / 51.0 | 64.6 (+31 %) | 63.9 (+25 %) | 91.5 | 102.9 (+13 %) | 222.6 → 187.1 |
| 20 writers, distinct ids, two users, 0 artifacts | 39.4 / 40.5 | 48.8 (+24 %) | 40.7 (+0 %) | 63.8 | 60.6 (−5 %) | 319.8 → 343.7 |
| 20 writers, distinct ids, two users, 3 artifacts | 67.5 / 75.5 ¹ | 82.7 | 102.8 | 131.6 ¹ | 151.3 | 151.8 → 146.9 |
| 1 writer, replace, 200 artifacts | 442.9 / 394.2 | 210.4 (−52 %) | 258.4 (−34 %) | 472.3 | 286.0 (−39 %) | 2.6 → 3.8 |

¹ Baseline runs that are not qualified: in every run, 12–15 of 100 saves answered 500 after an InnoDB deadlock, and
those saves are left out of the percentiles. The two-user 0-artifact baseline also had 500s in two of three round-2
runs. Every candidate run was qualified: no 500, no 503, no deadlock.

### Observed facts

- **Zero-artifact saves, before O2:** two transactions and four pool checkouts per save, against one transaction and
  three checkouts on the base; `Questions` 15.1 per save against 8.1.
- **Zero-artifact saves, after O2** (the preliminary read is skipped when no artifact is sent):
  - one transaction and three checkouts, as on the base;
  - 9.1 `Questions` per save;
  - one more Hibernate statement than the base (6 against 5). That statement is the non-locking `existsById`, which
    keeps the write from taking a gap lock on an absent key (the DB-01 fix).
- **Saves with artifacts:** three transactions per save (the preliminary check, one fresh check per batch of 100, the
  write) against one on the base; 25.1 `Questions` against 19.1. These are the three user-created validation points the
  WP03-D review required. Hibernate statements fell from 16 to 12, and connection usage per checkout from 6.3 to 3.7 ms.
- **200 artifacts:** `Questions` per save 608 → 229, connection usage 128 → 40 ms, p50 roughly halved. Modrinth is now
  asked once per batch of 100 instead of once per hash.
- **Run-to-run drift is larger than the targets.** For example, the candidate's 3-artifact and 200-artifact paths ran the
  same code with the same statement and transaction counts in both rounds, yet their p50 moved by +24 % and +23 % between
  rounds, while the base stayed within 3 %. In round 2 the third candidate run was the slowest in five of seven scenarios.

### Conclusions

- **Confirmed:** the zero-artifact regression in round 1 came from the extra read-only transaction and checkout (H1/H2).
  O2 removed it, as the transaction, checkout and `Questions` counts show.
- **Inconclusive:** whether the remaining latency differences exceed the diagnostic targets (single writer p50 ≤10 %,
  p95 ≤15 %; replacement p50 ≤15 %, p95 ≤20 %; throughput ≤10 %). The round-2 deltas of +14 % (1 writer, 0 artifacts),
  +29 % (1 writer, 3 artifacts) and +43 % (20 writers, one profile) are within the drift observed on identical code. The
  20-writer one-profile scenario queues every save on one row lock, so one extra statement inside each transaction adds
  up along the queue. That is plausible, but not separated from the noise.
- **Not applied:**
  - O1 (an owner-only projection): the preliminary read is not where connection time goes;
  - O3 (skip `existsById` after the preliminary read): it would need proof that profiles are never deleted between the
    two transactions, and locking a missing row would bring back the DB-01 gap lock.
- **Not shown by this measurement:** the DB-02 benefit. The fake Modrinth answers in about a millisecond. Before the
  change, a slow Modrinth kept a pooled connection and the row (or gap) lock for its whole round trip. This has to be
  confirmed with the QA provider simulator (Tier 3).

Evidence for both rounds (JSON, per-request CSV, logs, comparison) is kept outside the repository with a SHA-512
manifest.

### First WP03 run (superseded)

The first WP03 benchmark was flawed in four ways:
- it seeded its data once and let it grow across scenarios;
- the "empty" scenarios were not empty;
- it ran a replacement PUT in every scenario;
- it asserted only the absence of 500s.

Its latency, throughput and empty-table figures are withdrawn. Its deadlock counts still show the same thing as the
qualified runs above: before the change, 1,273–2,442 saves per writer count (2 writers or more) answered 500 after an
InnoDB deadlock; after the change, none did.

## Connection checkouts per save (WP03-D2)

`ConnectionCheckoutDiagnostics` (gated by `MODSYNC_PROFILE_CHECKOUTS=1`) wraps the application's `DataSource` in a
test-only bean post-processor and records the application frames behind every `getConnection` of one warmed-up save:

| Save | Checkouts | By |
|---|---|---|
| create or replace, 0 artifacts | 3 | `Guard.process` twice (access-token lookup, then the device's active check: two repository calls outside a transaction, one checkout each); the write transaction |
| create or replace, 3 artifacts | 6 | the same two; the owner read and the registry read before Modrinth is asked; one registry read per batch of at most 100 hashes; the write transaction |

The reads before the write are single autocommit statements (WP03-F2), not read-only transactions. The earlier
version wrapped the pre-check and each batch check in a `TransactionTemplate` read-only transaction: same SELECTs,
but every such transaction added `SET autocommit`, `SET SESSION TRANSACTION READ ONLY/READ WRITE` and a `COMMIT`
round trip: two explicit transactions and about ten statements more per save with one hash batch. A successful,
uncontended 3-artifact replacement sent 28 statements in 3 transactions (a 3-artifact create 25); without them it sends
18 in 1 (create 15), the base's numbers, at the price of one more checkout (the two pre-check reads no longer share a
connection). Retries and the collision confirmation still add their own transactions. `ProfileTransactionBudgetTest` pins one committed and no read-only transaction per save. Note that
a `SUPPORTS` scope alone is not enough: `findById` inherited from `CrudRepository` carries Spring Data's own
`@Transactional(readOnly = true)` and still opens a transaction, so the owner is read through the projection
`findOwnerById`.

Nothing else (audit, Hikari housekeeping, threads after the answer) takes a connection. The two authentication
checkouts exist on the base too. Running both authentication queries in one read-only transaction would save one
checkout per request on every authenticated route; that is a change to `Security.kt` outside WP03 and is not made.

## Full Linux qualification (WP03-F4)

Native Linux laptop (16 processors, hybrid cores, no pinning), MariaDB 11.4.14, GraalVM CE 25.0.5.1, REPEATABLE READ,
pool 5, seed 20261217, 100 requests per sample. Baseline 0.22.2 (de98d9f) against the final candidate, 5 + 5
executions in a counterbalanced order, full profile (384 scenarios, 3 repetitions) plus the smoke profile: 386,400
operations, all completed. The method and thresholds were frozen before the first execution and are the ones above.

**Correctness.** The candidate answered no 500, no 503, no unexpected 409 and recorded no deadlock, integrity or
ownership violation, incomplete request or exhausted retry; the expected 409s are the contested same-id creations by
two users. The baseline answered 43,611 requests with 500 after an InnoDB deadlock.

**Performance.** Most judged cells pass and many improve: single-writer p50 is about 10 % lower than the baseline at
the median over names, 200-artifact saves are about 60 % faster. Two cells fail the frozen thresholds:

| Scenario | Metric | Baseline | Candidate | Change | Limit | Class |
|---|---|---|---|---|---|---|
| `replace-same-owner/w1/seq/a3` | successful saves/s | 135.3 | 117.2 | 12.5 % lower | 10 % | FAIL |
| `replace-same-owner/w1/seq/a3` | p50 ms | 7.04 | 7.93 | +14.6 % | 10 % | INCONCLUSIVE (baseline varies 11.4 % between executions) |
| `replace-same-owner/w2/rnd/a0` | p95 ms, per execution | 7.81 | 8.86 | +25.3 % | 20 % | FAIL (over the 15 repetition pairs: −1.8 %) |

Both failures were accepted by the project owner as documented exceptions for this result; the thresholds were not
changed and a later material change to the save path needs a new qualification. The first is a real cost of a
single-writer replacement with artifacts (about 0.9 ms per save at p50, roughly half of what the first WP03 candidate
cost); the second is a tail estimate (the 6th largest of 100 requests) that differs between executions. Every
execution saw some thermal throttling; none of it overlapped the windows of either failing cell.

Limits: one machine; p95 and p99 come from 100-request samples (p99 is reported, never judged); drift recovery and
200-artifact replacement are covered only by the one-repetition smoke profile; Galera (Phase 8) and the Minecraft
client runtime (Phase 7) are not part of this qualification. Remaining improvement: a small-profile replacement still
sends more statements than 0.22.2.

## Known open items

- **C07, adjacent replacements (resolved in WP03-D2):** replacing a profile deleted its artifact rows with
  `DELETE ... WHERE profile_id = ?`. Under REPEATABLE READ (unchanged) that range delete also locks the gap before the
  neighbouring profile's first artifact row. Observed with plain JDBC (`ProfileLockDiagnostics`, gated by
  `MODSYNC_PROFILE_LOCKS=1`) and MariaDB's own deadlock report: the neighbour's insert into that gap waits on an
  `X,GAP` lock, and two neighbours crossing that way deadlock with each insert waiting for the other's gap lock on the
  same record.
  - **Change:** the previous project ids are read from the payload of the row locked by `lockById`, and those rows are
    deleted by full primary key in one statement. Each existing row is locked alone, without a gap; re-inserting a key
    the same transaction just deleted takes a record lock only. Rows and payload are always written in one
    transaction, so they normally list the same projects.
  - **Drift (WP03-D3):** after the key delete, a non-locking `COUNT(*)` of the profile's rows in the transaction's
    snapshot must be 0. Fewer rows deleted than the payload lists, rows left over, or a stored payload that no longer
    decodes all fall back to deleting by profile id, as before WP03, so every replacement leaves exactly its own rows
    and the owner can repair a malformed payload. The snapshot covers every row committed before it, which includes
    all stored drift; a row committed after it can only come from a same-profile save, which held the row lock and
    wrote the rows of the payload just read, so the key delete already removed it. Writers outside the application
    are not covered. Under same-profile contention the snapshot may still count rows another save has deleted since:
    the fallback then deletes nothing (logged as a stale snapshot, not as drift) and only costs its range locks. A
    locking count (`LOCK IN SHARE MODE`) was measured as the alternative; see the E03 measurements below. Retry,
    isolation and transaction boundaries are unchanged.
  - **Plain JDBC, 10 adjacent profiles, rotating per round, no replays:** range delete 15–42 deadlocks per 300 saves
    and 61–115 row lock waits; key delete 0 and 0, at the same time per round.
  - **Through the service, alternating runs:** `adjacentExistingProfilesReplacedTogetherStayConsistent` (100 saves per
    run) saw 6–11 deadlocks per run with the range delete (5 runs, all replayed) and 0 with the key delete (3 runs).
    The `smoke` load profile in the same runs, medians of 3 against 2: single writer, 0 artifacts 9.6 against
    10.7 ms p50; 3 artifacts 21.5 against 21.0 ms; 20 writers on one profile 33.1 against 42.4 ms; 200 artifacts
    194 against 184 ms (the range delete itself spread 184–203 ms between rounds). Statements were not unchanged:
    a replacement without previous artifacts skipped its delete (one statement fewer), and the drift count of
    WP03-D3 adds one non-locking statement to every replacement. Hibernate's artifact delete is the multi-table form,
    which MariaDB counts as `Com_delete_multi`; the probe records it from WP03-D3 on.
  - These are observed reductions in local tests, not a guarantee: a deadlock that still happens is replayed as
    before.
  - **Rejected variant:** updating kept rows and deleting only removed ones, both by key, also removed the deadlocks,
    but made the 200-artifact replacement 23 % slower at p50 (200 single updates).
  - `aHeldReplacementDoesNotBlockItsNeighbour` pins it: it failed on the range delete and passes now.
- **E03 measurements (WP03-D3; same laptop, MariaDB 11.4.14):**
  - **Plain JDBC, 10 adjacent profiles, 180 saves per strategy, 3 seeds (`ProfileLockDiagnostics.Strategy`):**
    - `RANGE` (delete by profile id): 28/28/34 deadlocks and 60–74 row lock waits.
    - 0 deadlocks and 0 waits each:
      - `EXACT` (kept rows updated, removed rows deleted, both by key);
      - `EXACT_DELETE` (every previous row deleted by key, B′);
      - `EXACT_SNAP` (B′ plus the non-locking count, adopted).
    - `EXACT_LOCKCOUNT` (B′ plus a locking count, `LOCK IN SHARE MODE`): 14/19/10 deadlocks and 34–54 waits, because
      that count scans the profile's key range with shared next-key locks. MariaDB 11.4.14 accepts `LOCK IN SHARE MODE` and refuses
    `FOR SHARE`.
  - **Through the service:** `adjacentExistingProfilesReplacedTogetherStayConsistent` saw 0 deadlocks and 0 replays in
    3 runs each of D2 and D3.
  - **Smoke, D3 ×3 against D2 ×3 alternating, plus 2 runs at `de98d9f`:**
    - every D3 scenario qualified, with no persistence violation, no `500`, no `503` and no deadlock;
    - D2 failed only the new `replace-drifted` scenario (20 writers on a profile that starts with one extra row): the
      extra row survived;
    - the base runs lost 1 of 100 (2 users, 0 artifacts) and 12–16 of 100 (2 users, 3 artifacts) saves to deadlocks.
  - **Cost of the count:** one statement per replacement (Hibernate statements 6→7 at 0 artifacts, 212→213 at 200).
    p50 of a single writer replacing with 0 artifacts was 11.5–13.9 ms against 10.3–10.7 ms on D2. With 20 writers on
    one profile and 0 artifacts it was 46–50 ms against 38–43 ms. At 3 and 200 artifacts the difference was inside the
    run-to-run spread.
  - **False drift:** in `replace-drifted` (20 writers, rotating 3-artifact payloads on one profile), 79–85 of 100 saves
    took the stale-snapshot fallback, which deleted nothing. Exactly 1 per run took the real drift fallback.
    `Com_delete_multi` was 180–186 per 100 saves against 100 on D2, and p50 was 105–114 ms against 95–98 ms. Same-profile
    saves wait on the profile's row lock, and their snapshot was taken before that wait, so they count the rows that the
    saves before them have replaced since. The extra range delete is serialized by that row lock. It could still
    meet a neighbouring profile's insert, as before WP03-D2; no deadlock was observed. Distinct profiles never took
    either fallback.
- **C08, project id collation (resolved in WP03-D2, option (a)):** `personal_profile_mods.project_id` uses
  `utf8mb4_uca1400_ai_ci`, so two project ids that the collation compares as equal are one key. Through the API that
  means letter case: the Modrinth client refuses any id outside `[A-Za-z0-9_-]` with `400` before anything is stored.
  Such a profile answers `409` `PROFILE_PROJECT_ID_COLLISION`, stores nothing and keeps a replaced profile as it was;
  ids are still stored exactly as sent, and there is no migration.
  - Before Modrinth is asked, ids that are pure ASCII and equal ignoring case are refused. The Modrinth client accepts
    only `[A-Za-z0-9_-]` ids, and on that alphabet this equality is exactly the collation's (`ab`, `a-b` and `a_b`
    stay three projects).
  - The database's own key stays the authority: the artifact rows are flushed on their own, and a duplicate key there
    is rolled back and never replayed. Since WP03-D3 it becomes the 409 only when the database confirms it, in a
    separate read-only transaction after the rollback: the distinct submitted ids, compared with
    `COUNT(DISTINCT ... COLLATE <column collation>)` over `JSON_TABLE`, are fewer than submitted. The collation name
    comes from `information_schema` and must match `[A-Za-z0-9_]+`; the ids are a bound parameter. Any other duplicate
    key, a failed rollback, or a confirmation that cannot run keeps the original error (`500`).
  - A `java.text.Collator` pre-check was rejected: measured against MariaDB 11.4.14 it called `ab` and `a-b` equal
    (a false 409) and missed `d`/`đ` and `a`/`ａ`.

## Tier 3 QA scenarios

- The original Codex harness: 684 targeted PUTs in five modes at 1/2/5/10/20 workers.
- The Tier 2 matrix with 3 artifacts through the QA provider simulator, in normal, slow, error and timeout modes. A slow
  provider must not hold connections: the pool of 5 must keep serving reads.
- **Adjacent replacements:** at least ten neighbouring existing profiles, 2/5/10/20 writers, 100 rounds × 3. Record the
  `Innodb_deadlocks` delta and replays; retries must never run out (no 503 `PROFILE_SAVE_BUSY`).
- **Project ids differing only in case (C08):** confirm `409` `PROFILE_PROJECT_ID_COLLISION`, no provider request
  for the case-only form, and that nothing is committed.
- `SHOW ENGINE INNODB STATUS` and `Innodb_deadlocks` before and after.
- The consistency queries below, each returning 0 rows:

```sql
-- artifact rows of profiles that do not exist
SELECT m.profile_id FROM personal_profile_mods m LEFT JOIN personal_profiles p ON p.id = m.profile_id WHERE p.id IS NULL;
-- profile-saved audit events of profiles that do not exist (a save audited but rolled back)
SELECT a.target FROM audit_events a LEFT JOIN personal_profiles p ON p.id = a.target WHERE a.action = 'profile-saved' AND p.id IS NULL;
-- profile ids that are not canonical (lowercase 8-4-4-4-12)
SELECT id FROM personal_profiles WHERE id NOT REGEXP '(?-i)^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$';
```

The Tier 3 report also compares, for each profile, its artifact rows with the stored payload: one row per project,
taken from the last listed artifact. It also compares the number of `profile-saved` audit rows with the number of
200 answers.
