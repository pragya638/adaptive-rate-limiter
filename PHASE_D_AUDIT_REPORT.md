# Phase D Audit Report

Date: 2026-12-02
Scope: B1, B2, Phase C, and Phase D architecture, reliability, and security
Audit type: independent read-only review before any new development phase

## Executive Summary

No Critical defect was confirmed. The audit found:

- 3 High findings: stale adaptive-limit write-back on a missing Redis key; missing production observability and stuck-outbox detection; and a gap in independent-process crash-boundary assertions.
- 7 Medium findings: a pre-lock already-processed race; prepare-failure provenance loss; lossy/at-least-once completed-window fallback; lease renewal not covering long evaluations; unauthenticated test fault endpoints when the test profile is active; history documentation/behavior drift; and timing/coarse-assertion test weaknesses.
- 4 Low findings: raw-value/redaction diagnostics (including test-profile-only exception detail exposure), weak D7 fallback assertion, Redis-unavailable test skips, and stale verification documentation.

No production code, test code, configuration, or scripts were changed by this audit. No commit, push, or Phase E work was started.

The audit gate is not yet clear for Phase E until the High findings and the Medium already-processed race are fixed or explicitly accepted. Proposed fixes are listed below and must be approved separately before implementation.

## Evidence Base

Existing verification evidence from the completed Phase D run:

- `scripts/phase-d-verification.ps1 -SkipBuild`: exit `0`; D1/D2/D3/D4/D6/D7 passed against Docker Compose.
- `scripts/smoke-test.ps1`: exit `0`; full-stack smoke checks passed.
- `.\mvnw.cmd -q test`: `51` suites, `279` tests, `0` failures, `0` errors, `0` skipped.
- `frontend npm test`: `9` files, `46` tests passed; `npm run typecheck` passed.
- `git diff --check`: clean; only LF/CRLF conversion warnings.

This audit did not re-run the full suite. Findings below are based on direct source/config/script inspection and the existing verification artifacts. Each finding includes a reproduction path or a concrete test that would prove it.

## Findings

### H1. Stale adaptive-limit state is written back into an empty Redis

Severity: High
Area: Redis failure behavior, adaptive limit correctness, stale write-back

Evidence:

- `src/main/java/com/example/ratelimiter/adaptive/store/RedisAdaptiveLimitStore.java:78-85`
  - Reads `:limit:current`.
  - If the key is absent, takes the process-local `lastKnownState` and calls `setIfAbsent(limitKey(), format(initial))` at line `83`.
  - `lastKnownState` contains the last limit, version, confirmation counters, and `lastProcessedWindowSequence`.
- The class Javadoc at `RedisAdaptiveLimitStore.java:20-23` says the local snapshot is read-only and never written back automatically. That is false for the missing-key path.
- `PHASE_D_DESIGN_REPORT.md:15` and `:87` state that local fallback is never written back and no stale local write-back is introduced by the outbox.
- Existing test `src/test/java/com/example/ratelimiter/adaptive/store/RedisAdaptiveLimitStoreTest.java:70-77` explicitly asserts that a missing key is initialized from the local value.
- Existing test `RedisAdaptiveLimitStoreTest.java:121-131` covers a Redis read exception, not an advanced local state followed by a missing key.

Reproduction:

1. Run Redis mode and let the adaptive limit state advance locally and in Redis.
2. Delete only `rl:limit:current` while the backend process stays alive, for example after Redis data loss, key eviction, namespace cleanup, or failover to an empty Redis.
3. Call `RedisAdaptiveLimitStore.getState()` or any endpoint that triggers it.
4. The absent key is recreated from stale process-local limit/version/counters/sequence.

Impact:

- A stale adaptive limit and a stale `lastProcessedWindowSequence` can be restored into an empty Redis.
- If completed-window state survives, already-processed windows can become eligible for re-evaluation.
- The hidden write contradicts the stated no-write-back design and can mask Redis data loss as a normal bootstrap.

Required fix:

- Separate true first-start bootstrap from a later missing-key condition.
- Never seed an empty Redis from an advanced local state. Bootstrap only from initial version `0` / initial limit, or fail closed and require explicit reinitialization.
- Add an integration test that advances state, deletes the Redis limit key, calls `getState()`, and asserts that stale version/sequence/counters are not written back.

### H2. Production has no outbox backlog or stuck-entry observability

Severity: High
Area: Redis failure behavior, observability, stuck pending detection

Evidence:

- `src/main/java/com/example/ratelimiter/adaptive/store/AdaptiveStatusOutboxStore.java:22-30`: `pendingCount()` is only a default wrapper over `pending()`.
- `src/main/java/com/example/ratelimiter/adaptive/store/RedisAdaptiveStatusOutboxStore.java:105-108`: `pending()` catches every Redis failure and returns `List.of()`.
  - A production metric or operator using this would see zero pending during a Redis outage instead of "unknown/unavailable".
- `src/main/java/com/example/ratelimiter/observability/SystemStatusService.java:123-131`: `pendingWindows` is `completedWindowStore.size()`, not the adaptive-status outbox.
- `src/main/java/com/example/ratelimiter/monitoring/RedisCompletedWindowStore.java:219-228`: on Redis failure, `size()` returns only the local fallback size, so `pendingWindows` can appear small or zero while the real queue is unknown.
- The only outbox count consumer is the test-only endpoint at `src/main/java/com/example/ratelimiter/testonly/TestCoordinationController.java:30-32,59-77`.
- `pom.xml:25-54` has no Actuator or Micrometer dependency.
- `src/main/java/com/example/ratelimiter/observability/ReadinessService.java:46-60` checks Redis and ML connectivity only, not outbox backlog, oldest age, gaps, or stuck entries.
- `RedisCompletedWindowStore.java:382-400` records gaps in a Redis set but exposes no count or operator view.

Impact:

- A pending outbox entry can remain indefinitely when publication fails, no leader exists, an entry conflicts, or an entry is malformed.
- Outbox entries do not expire, so a persistent publication failure can grow durable Redis state without any production alert.
- During Redis outages, the status model can misleadingly report no backlog rather than an unknown backlog.
- Operators cannot answer: how many entries are pending, how old is the oldest, did recovery attempts succeed, or which window is stuck.

Required fix:

- Expose production-safe metrics for outbox pending count, oldest pending age, prepare/ack/publish failure counts, recovery attempts/success/failure, completed-window fallback size/drops, gap count, and sequence-allocator exhaustion.
- Distinguish "zero pending" from "outbox unreadable" using a separate availability/error signal.
- Add a stuck threshold and alert. Add a protected operational inspection path or admin command for diagnosing/retrying a stuck entry.
- Include backlog/age in `/api/system-status` and readiness where appropriate.

### H3. D4 verifies process halts and drain, but not dedupe/side-effect integrity per boundary

Severity: High (verification gap)
Area: Independent-process crash tests, regression assurance

Evidence:

- `scripts/phase-d-verification.ps1:366-415` arms each boundary, sends traffic, detects container restart, waits for health, and checks only:
  - `statusSource == REDIS_SHARED`
  - `sequence >= preCrashSequence`
  - `outboxPending == 0`
  - `queueSize == 0`
- The script does not assert that the committed limit/version changed only once, that history was not duplicated, or that an `EVALUATION` crash did not commit a decision.
- Java crash tests simulate process death with exceptions inside one JVM:
  - `src/test/java/com/example/ratelimiter/adaptive/store/PhaseDDurablePublicationIntegrationTest.java:109-187`
  - `src/test/java/com/example/ratelimiter/adaptive/store/PhaseCTwoInstanceIntegrationTest.java:214-345`
  - `src/test/java/com/example/ratelimiter/adaptive/AdaptiveCrashRecoveryIntegrationTest.java:92-166`
- These tests have strong state assertions but are not independent OS processes. Real process isolation comes only from the Compose script.

Impact:

- A boundary can recover with duplicated history/decision side effects that the D4 counters do not detect.
- The `EVALUATION` boundary specifically lacks an assertion that pre-commit halt left no committed decision.
- The verification claim is stronger than the evidence for duplicate/apply integrity.

Required fix:

- Add per-boundary D4 assertions for limit version/value, last processed sequence, decision count, and history count, using test-only non-secret observability where needed.
- Add a deterministic in-process latch test for the pre-lock already-processed race described in M1.
- Keep Docker process tests as the isolation evidence, and label Java two-instance tests as in-process coordination tests, not process-crash tests.

### M1. `alreadyProcessed` is read before the leader lock and is not rechecked

Severity: Medium
Area: Outbox/recovery correctness, concurrent evaluation, status provenance

Evidence:

- `src/main/java/com/example/ratelimiter/adaptive/integration/AdaptiveEvaluationScheduler.java:186-220`
  - `alreadyProcessed` is computed at line `187`.
  - The lock is only acquired at line `188`.
  - There is no recheck after acquisition.
  - The non-processed branch calls `evaluateWindow()` at line `220`.
- `src/main/java/com/example/ratelimiter/adaptive/AdaptiveDecisionEngine.java:79-84` returns a `WINDOW_ALREADY_PROCESSED` KEEP decision when the shared sequence is already processed.
- `src/main/java/com/example/ratelimiter/adaptive/store/RedisAdaptiveStatusStore.java:53-57` allows a higher fence with the same sequence to replace the existing shared snapshot.

Race:

1. Instance B peeks a window and observes `alreadyProcessed == false`.
2. Instance A commits the same window and releases/expires the lock.
3. Instance B acquires the lock after the stale check.
4. Instance B evaluates stale metrics; the engine returns `WINDOW_ALREADY_PROCESSED`.
5. Instance B records history, prepares an outbox entry, acks, and publishes a same-sequence snapshot with a newer fence.

Impact:

- The original decision/status for that window can be overwritten by a less informative `WINDOW_ALREADY_PROCESSED` KEEP snapshot.
- Local history can gain a redundant/incorrect record.
- The authoritative limit is not regressed because the engine returns an unchanged state, but status provenance and observability are corrupted.

Required fix:

- Recheck `advisor.isProcessedSequence(sequence)` immediately after `tryAcquire()` and before `evaluateWindow()`.
- Alternatively, treat `WINDOW_ALREADY_PROCESSED` as an acknowledgement-only outcome: ack the queue entry without history preparation/publication.
- Add a deterministic test that forces the pre-lock check to be stale and the post-lock check to be current.

### M2. Prepare failure after decision commit can lose exact decision provenance

Severity: Medium
Area: Durable outbox, crash recovery, provenance

Evidence:

- `AdaptiveEvaluationScheduler.java:219-232`: the decision is committed by `evaluateWindow()` before `prepareDurably()`.
- If prepare fails, the scheduler breaks without history, ack, or publication. The completed-window queue remains for retry.
- If the process dies after the limit commit but before any outbox entry exists, `pendingOrRecoveredSnapshot()` at `AdaptiveEvaluationScheduler.java:251-279` synthesizes `ACKNOWLEDGED_WINDOW_RECOVERED` when the last decision does not match.
- `PHASE_D_DESIGN_REPORT.md:67-68` acknowledges local-history/outbox trade-offs but the exact decision-loss window is not clearly documented.
- `PhaseDDurablePublicationIntegrationTest.java:134-162` covers same-process retry, not a process restart between prepare failure and retry.

Impact:

- The authoritative limit remains committed, but the original status payload can be replaced by a synthetic acknowledgement.
- History for the original decision is not recreated in a different process.
- Provenance is not fully durable in this narrow prepare-failure window.

Required fix:

- If exact provenance must survive, persist the decision before or atomically with the shared limit commit.
- Otherwise document explicitly that a process death between commit and outbox prepare can produce `ACKNOWLEDGED_WINDOW_RECOVERED` and no history.
- Add a restart test for prepare failure.

### M3. Completed-window fallback is lossy, at-least-once, and sequence-drifting

Severity: Medium
Area: Redis outage behavior, monitoring completeness

Evidence:

- `src/main/java/com/example/ratelimiter/monitoring/RedisCompletedWindowStore.java:125-138` buffers a failed publish locally and states cross-instance completeness is not guaranteed.
- `src/main/java/com/example/ratelimiter/monitoring/InMemoryCompletedWindowStore.java:15,38-43` drops the oldest window when the 64-window fallback is full; only a warning is logged.
- `RedisCompletedWindowStore.java:324-359` drains fallback entries under a fresh global sequence.
- `RedisCompletedWindowStore.java:361-379` replaces the original sequence with a newly allocated token.
- `src/main/java/com/example/ratelimiter/monitoring/RedisMonitoringWindowSequenceAllocator.java:100-121` fails closed when Redis is down and no reserved local sequence block remains.
- `RedisCompletedWindowStore.java:382-400` records missing/corrupt payloads as gaps, removes them from the queue, and only logs; the gap set is not exposed.

Impact:

- Long outages can silently drop oldest completed windows.
- An ambiguous publish response can result in the same physical window being republished under a new sequence.
- Traffic history may record the local sequence while decision/limit history uses the recovered global sequence, so the same physical window can appear under different sequence numbers.
- Gap and sequence-exhaustion states are not visible to operators.

Required fix:

- Document at-least-once/possible-duplicate recovery and the 64-window loss bound.
- Add an idempotency key that survives a lost publish response if exact-once monitoring matters.
- Align history sequence identity after renumbering, or document the intentional divergence.
- Expose gap and fallback-drop metrics.

### M4. Lease renewal does not cover the whole evaluation

Severity: Medium
Area: Distributed locking/fencing, leadership transfer

Evidence:

- `src/main/java/com/example/ratelimiter/adaptive/integration/AdaptiveEvaluationScheduler.java:194-197` renews and validates the lease once before processing.
- `AdaptiveEvaluationScheduler.java:300-301` performs anomaly assessment and decision application afterward.
- `src/main/java/com/example/ratelimiter/adaptive/lock/RedisAdaptiveEvaluationLock.java:100-112` renews only when explicitly called; there is no heartbeat thread.
- `src/main/java/com/example/ratelimiter/adaptive/AdaptiveIntegrationProperties.java:14-15` defaults the TTL to `60` seconds.

Impact:

- If ML assessment or evaluation exceeds the TTL, leadership can expire during the evaluation.
- Fencing prevents stale authoritative writes, so this is fail-closed for correctness.
- The stale leader can still consume ML work and fail at ack/publish, causing retries and duplicate anomaly calls.
- Process termination still transfers leadership only after TTL expiry, by design.

Required fix:

- Add a renewal heartbeat for long evaluations, or explicitly bound evaluation time below the TTL and validate the configuration relationship.
- Document that process termination failover latency is up to the lock TTL.

### M5. Test fault endpoints are unauthenticated when the test profile is active

Severity: Medium (defense-in-depth; not exposed by the documented prod stack)
Area: Fault-injection security

Evidence:

- `src/main/java/com/example/ratelimiter/testonly/TestFaultInjectionController.java:14-18` and `TestCoordinationController.java:29-33` are gated by `@Profile("test-faults")` plus `@ConditionalOnProperty(name = "test-fault-injection.enabled", havingValue = "true")`.
- `TestFaultInjectionService.java:65-71` calls `Runtime.getRuntime().halt(42)` in the target process.
- `src/main/resources/application-test-faults.yml:1-2` enables the property.
- `docker-compose.yml:67-69` sets `SPRING_PROFILES_ACTIVE: prod`; `src/main/resources/application-prod.yml:1-5` does not enable the property. The normal prod stack therefore does not register the endpoints.
- `frontend/nginx.conf:10-65` proxies only `/api/`, `/ml/`, `/readyz`, `/livez`, and SPA fallback; `/test/...` is not proxied.
- `RateLimitFilter.java:62-70` skips paths outside `/api/**`, so the test endpoints bypass the only web filter.
- `docker-compose.test.yml:8-24` activates `prod,test-faults` for backend services.

Impact:

- With the test profile/property active, any client that can reach the backend on the private container network can arm a crash without authentication.
- The fault is single-shot per process, but it remains armed until a matching evaluation occurs and can halt a later unrelated evaluation in that process.
- A misconfigured production deployment that activates `test-faults` would expose a process-halting endpoint.
- The coordination endpoint discloses non-secret internal state (evaluator ID, lock fence, outbox count, status source) and error details.

Required fix:

- Add a test-only shared secret/token or restrict the endpoints to loopback/management network.
- Add a startup guard that refuses `test-faults` when the active profile set includes `prod`.
- Keep the endpoints out of the public proxy and default prod profile.

### M6. Dashboard history documentation and multi-instance behavior drift

Severity: Medium
Area: History limits, observability, documentation

Evidence:

- `src/main/java/com/example/ratelimiter/history/DashboardHistoryService.java:23,86-96` hard-codes `storage = "MEMORY"` and `survivesRestart = false`.
- `PHASE_D_DESIGN_REPORT.md:67` says there is "no missing history when the same process restarts with a durable history store if one is supplied"; no durable history store implementation or wiring exists.
- `src/main/java/com/example/ratelimiter/adaptive/integration/AdaptiveEvaluationScheduler.java:310-319` swallows history write failures and proceeds to ack/publish.
- `frontend/src/components/dashboard/HistoryNotice.tsx:57-61` says history survives dashboard reloads while the backend runs; this is not qualified for multi-instance routing.
- `README.md:310` correctly states that history is bounded in-memory and resets when the backend restarts.

Impact:

- A load-balanced dashboard can show different history depending on which instance serves the request.
- History can be permanently missing after a swallowed write failure.
- The design report overstates an unimplemented durable-store capability.

Required fix:

- Remove or qualify the durable-history claim.
- Document per-instance history and load-balancer routing.
- Decide whether history write failures should retry or be explicitly best-effort.

### M7. Timing dependence and coarse assertions in tests/scripts

Severity: Medium
Area: Test quality, flakiness, false-positive potential

Evidence:

- `src/test/java/com/example/ratelimiter/adaptive/lock/RedisAdaptiveEvaluationLockIntegrationTest.java:82,109-111` uses fixed `Thread.sleep(1_200)` around 1-2 second TTLs.
- `src/test/java/com/example/ratelimiter/adaptive/AdaptiveCrashRecoveryIntegrationTest.java:135` sleeps `1_500` ms for a 1 second TTL.
- `src/test/java/com/example/ratelimiter/adaptive/RedisAdaptiveCoordinationIntegrationTest.java:136-159` sleeps for renewal and stale-fence expiry.
- `scripts/smoke-test.ps1:171-173` accepts frontend readiness as any non-empty `200` body; `:191-199` accepts demo success as any body containing `"message"`.
- `scripts/smoke-test.ps1:194-228,294-340` uses fixed 31 second and 5 second waits.
- `scripts/phase-d-verification.ps1:60-154,274,305,365-415,448-496` uses fixed margins and bounded polls around real TTLs.
- `docker-compose.test.yml:8-24` shortens observation, lock TTL, and recovery intervals, increasing scheduling sensitivity.

Impact:

- Slow CI, Docker startup jitter, or clock skew can produce false failures.
- Coarse script assertions can pass on an unexpected but still `200` payload.
- Fixed margins can hide slow convergence or occasionally pass too early.

Required fix:

- Prefer condition polling with deadlines over fixed sleeps where possible.
- Assert specific response schema/values for frontend/demo checks.
- Keep real TTL tests but use a small safety margin and mark them as time-sensitive.
- Ensure D4 asserts state integrity, not only drain.

### L1. Logs are not sufficient for stuck diagnosis and some values are unredacted

Severity: Low
Area: Diagnostics, secret hygiene

Evidence:

- `RedisAdaptiveLimitStore.java:135,147` logs the raw invalid Redis value.
- `RedisCompletedWindowStore.java:403-409` rate-limits failure logs but does not report suppressed counts.
- `TestCoordinationController.java:93-95` returns `exception class + message` (test-profile only).
- `src/main/resources/application-prod.yml:19` uses an environment placeholder for the Redis password, and no hard-coded production secret was found.

Impact:

- Operators know a Redis action failed but not how many entries are stuck, how old they are, or whether a specific entry is unrecoverable.
- Exception strings may contain host/port/namespace details.
- Raw Redis values are usually internal state, but redaction is safer.

Required fix:

- Include pending count/oldest age in reconciliation warnings; report suppressed failure counts.
- Redact raw values and infrastructure details in production logs.

### L2. D7 open-fallback assertion is broader than the stated behavior

Severity: Low
Area: Test quality, Redis outage verification

Evidence:

- `scripts/phase-d-verification.ps1:461-468` accepts any mix of `200`/`429` responses containing at least one `200` and no other status codes.

Impact:

- A degradation-mode regression that accepts or limits the wrong pattern can still pass.
- The check proves "did not hard-fail", not exact fallback semantics.

Required fix:

- Assert the expected per-request outcome pattern, including that local fallback provenance was served during the outage.

### L3. Redis-dependent tests skip when Redis is unavailable

Severity: Low
Area: Test coverage visibility

Evidence:

- `PhaseDDurablePublicationIntegrationTest.java:58-97`, `PhaseCTwoInstanceIntegrationTest.java:61-109`, and `AdaptiveCrashRecoveryIntegrationTest.java:55-106` use `Assumptions.assumeTrue` when Redis/Testcontainers is unavailable.

Impact:

- CI without disposable Redis reports skips that can be mistaken for passing coverage.
- The durable-publication evidence depends on a Redis-capable environment.

Required fix:

- Surface skipped Redis-dependent suites in CI as a distinct coverage status and fail release validation when they are skipped unexpectedly.

### L4. `VERIFICATION.md` is stale relative to Phase D

Severity: Low
Area: Evidence traceability

Evidence:

- `VERIFICATION.md:1-30` documents 2026-11-18 results: `35` suites, `187` tests, `7` frontend files, `23` tests.
- It has no Phase D script/test evidence.
- `PHASE_D_DESIGN_REPORT.md:99-106` contains the current 2026-12-02 evidence.

Impact:

- A reviewer following `VERIFICATION.md` sees older counts and no Phase D process-crash evidence.
- Evidence is split across documents with different dates.

Required fix:

- Add a Phase D section or cross-reference, or update `VERIFICATION.md` to point to the Phase D report and current test counts.

## Accepted Design Trade-offs

- The shared adaptive status is observational; the authoritative limit/counters are committed before acknowledgement.
- Pending outbox entries do not silently expire. This protects acknowledged decisions but requires operational monitoring and cleanup.
- `failure-mode=open` uses local counters and the last known adaptive limit during Redis outages; distributed guarantees are explicitly suspended while degraded (`README.md:306`).
- Dashboard history is bounded in-memory and resets on backend restart (`README.md:310`).
- Outbox reconciliation is leader-only. Without a healthy leader, pending entries remain until leadership is restored.
- Fault injection is test-profile and property gated, single-shot per process, and not proxied by the production frontend.
- Java two-instance tests share real Redis but run in one JVM. Real process isolation is intended to come from the Compose verification scripts.

## Remaining Production Risks

1. Redis data loss or key eviction can restore stale adaptive limit/version/sequence via H1.
2. Outbox backlog can grow silently and cannot be diagnosed or alerted on in production (H2).
3. D4 does not prove duplicate-free side effects at each crash boundary (H3).
4. A pre-lock stale processed check can overwrite same-window status provenance (M1).
5. A process death between decision commit and outbox prepare can lose exact decision provenance (M2).
6. Completed-window fallback can drop windows, duplicate publications, and drift sequences (M3).
7. Evaluations longer than the lock TTL can waste ML work and cause retries (M4).
8. Test fault endpoints are process-halting and unauthenticated if the test profile is misconfigured into production (M5).
9. History is per-process and not durable; multi-instance routing can make it appear inconsistent (M6).
10. Timing-sensitive tests and coarse script assertions can produce false passes or flaky failures (M7).
11. Partial Redis failures can still advance status based on a local limit result if the limit write fails while later outbox/status writes succeed. This was not reproduced but is a residual risk in the failure handling split.

## Recommended Fix Order

1. Fix H1 stale write-back and add a regression test.
2. Fix M1 pre-lock processed race and add a deterministic test.
3. Add production outbox/backlog metrics, stuck detection, and readiness/status exposure (H2).
4. Strengthen D4 dedupe/side-effect assertions (H3).
5. Define/document prepare-failure provenance behavior and add a restart test (M2).
6. Bound or explicitly document completed-window fallback loss/duplication/sequence drift (M3).
7. Add lease heartbeat or bound evaluation time (M4).
8. Harden test fault endpoints with an auth token and prod/test-profile guard (M5).
9. Correct history documentation and test evidence (M6, M7, L1-L4).

## Conclusion

The implementation is materially stronger than a best-effort Phase D design: the outbox ordering, compare-and-delete removal, fencing, monotonic status publication, and fail-closed prepare/ack paths are real and test-covered. The remaining issues are concentrated in stale-state restoration, production observability, a narrow concurrency race, and verification strength.

Do not start Phase E until H1, H2, H3, and M1 are resolved or explicitly accepted. Any code changes should be proposed and approved separately from this report.
