# Design Specification: Course Offering Waitlist Slice

## 1. Service Boundary & Fallback Scope
Per recruiter confirmation, no starter repository was supplied for this exercise, so this submission implements the bounded in-memory Java service slice (`com.schwab.waitlist`). It models enrollment, dropping, and FIFO waitlist promotion for **one course offering** without adding extra infrastructure (no Spring Boot, REST layer, frontend, or external database).

`CourseOfferingService` owns seat capacity, enrolled membership, and the FIFO waitlist for a single offering. Prerequisite verification is delegated to an injected `EligibilityPolicy` functional interface so the offering service does not own learner transcript data.

```text
enroll(learnerId)
  ├─ invalid ID           ──► INVALID_LEARNER_ID
  ├─ already enrolled     ──► ALREADY_ENROLLED   (idempotent)
  ├─ already waitlisted   ──► ALREADY_WAITLISTED (preserves FIFO spot)
  ├─ !isEligible(id)      ──► INELIGIBLE
  ├─ seats available      ──► ENROLLED
  └─ at full capacity     ──► WAITLISTED         (appended to FIFO tail)

drop(learnerId)
  ├─ invalid ID           ──► Rejected.INVALID_LEARNER_ID
  ├─ not enrolled         ──► Rejected.NOT_ENROLLED
  └─ currently enrolled   ──► scan waitlist in FIFO order:
                                • skip & evict ineligible front candidates
                                • promote earliest eligible candidate (if any)
                                • return Dropped(promotedLearner, skippedIneligible)
```

## 2. API & Domain Contracts

| Component | Contract |
| :--- | :--- |
| `CourseOfferingService(capacity, eligibilityPolicy)` | Fails fast with `IllegalArgumentException` if `capacity <= 0` or `NullPointerException` if `eligibilityPolicy` is null. |
| `enroll(learnerId)` -> `EnrollmentResult` | Returns `INVALID_LEARNER_ID` for null, blank, or untrimmed IDs. Returns `ALREADY_ENROLLED` or `ALREADY_WAITLISTED` for duplicate requests without altering state or queue order. Rejects unqualified learners with `INELIGIBLE`. Otherwise enrolls into an open seat (`ENROLLED`) or appends to the FIFO waitlist (`WAITLISTED`). |
| `drop(learnerId)` -> `DropResult` | Returns `Rejected.INVALID_LEARNER_ID` for malformed IDs and `Rejected.NOT_ENROLLED` for unknown, already-dropped, or waitlisted-only learners. For an enrolled learner, frees the seat, skips and evicts any front-of-queue learners who are no longer eligible, promotes the earliest eligible waitlisted learner, and returns `Dropped(promotedLearner, skippedIneligible)`. |
| `snapshot()` -> `OfferingSnapshot` | Captures an immutable, point-in-time copy of `capacity`, `enrolled` (`Set`), and `waitlist` (`List` in FIFO order). |

## 3. Prerequisite & Waitlist Promotion Policy

* **Prerequisite assumption:** A learner must satisfy `EligibilityPolicy.isEligible(learnerId)` both at initial `enroll` time (to take a seat or join the waitlist) and at promotion time when a seat opens. Prerequisite revocation after enrollment does not retroactively evict already-enrolled learners, and duplicate `enroll` requests remain idempotent membership checks.
* **Ineligible learner at the head of the waitlist (Skip-and-Evict with Explicit Reporting):** If a waitlisted learner loses eligibility before a seat reaches them, the promotion scan skips past and removes them from the waitlist, promotes the earliest eligible learner behind them, and reports removed IDs in `DropResult.Dropped.skippedIneligible()`. If a waitlisted learner temporarily loses eligibility and regains it *before* a drop scans their position, their original FIFO spot is preserved.
* **Why Skip-and-Evict over Retain-in-Queue:** Because `EligibilityPolicy` is a synchronous pull check rather than an event stream, retaining an ineligible learner when the last enrolled learner drops would leave open capacity (`enrolled < capacity`) alongside a non-empty waitlist with no trigger when the learner later completes the prerequisite. Evicting on scan preserves strict seat utilization while explicitly reporting skipped IDs to callers.

## 4. State Invariants & Concurrency Approach

At every externally observable state:
1. `0 <= enrolled.size() <= capacity`
2. `enrolled` and `waitlist` are strictly disjoint (`enrolled ∩ waitlist = ∅`), and each collection stores a learner ID at most once.
3. `!waitlist.isEmpty() ==> enrolled.size() == capacity` (a waitlist never coexists with an open seat).

**Concurrency & Failure Atomicity:**
* `HashSet<String>` stores enrolled IDs ($O(1)$ membership checks) and `LinkedHashSet<String>` stores waitlisted IDs ($O(1)$ duplicate lookup + deterministic FIFO iteration order).
* All reads and mutations synchronize on a private internal monitor (`lock`) rather than `this`, preventing external monitor contention. Releasing a seat and promoting the next eligible waitlisted learner happen atomically within one lock acquisition, preventing a concurrent newcomer `enroll()` from stealing a seat ahead of an existing waitlisted learner.
* Inside `drop()`, candidate eligibility checks execute *before* mutating `enrolled` or `waitlist`. If `EligibilityPolicy` throws an unexpected runtime exception, enrollment and queue state remain completely unchanged.

## 5. Limitations & Follow-Up Risks
* **Volatile single-node state:** In-memory state is lost on process restart and cannot coordinate across multiple JVM instances; multi-instance deployment would require row-level locking (`SELECT ... FOR UPDATE`) or optimistic versioning per offering in a relational store.
* **Synchronous policy execution under lock:** `EligibilityPolicy.isEligible` executes inside the offering monitor to guarantee serializable promotion decisions. Production implementations should read local or cached prerequisite state rather than performing slow network I/O while holding the lock.
* **Out-of-scope operations:** Explicit waitlist self-withdrawal (canceling a waitlist spot before promotion), idempotency tokens for delayed network retries across drop/re-enroll cycles, and multi-offering schedule conflict checks are intentionally excluded per scope boundaries.
