# AI Prompt & Engineering Use Record

## 1. Engineering Workflow & Task Decomposition
After confirming via email that no starter repository was supplied, I decomposed the fallback slice into four bounded parts before generating code:
1. Core state model and invariants (`capacity`, unique enrollment, FIFO waitlist, disjoint sets).
2. Prerequisite policy boundary and promotion behavior when a waitlisted learner loses eligibility.
3. Thread-safety and failure-atomicity behavior under concurrent `enroll` and `drop` calls.
4. Automated sequential and barrier-synchronized concurrency tests under Maven and JUnit 5.

## 2. Prompts Used, AI Suggestions & Review Decisions

### Interaction 1: Core Data Model & Concurrency Locking
* **Prompt used:**
  > *"Design a bounded in-memory Java service for a single course offering supporting enroll, drop, and FIFO waitlist promotion. Learners can enroll at most once, ineligible learners cannot enroll or join the waitlist, and concurrent enroll/drop calls must never exceed capacity or let a newcomer jump ahead of the waitlist."*
* **AI suggestion summary:** Proposed a single `CourseOffering` class holding `Set<String> enrolled` (`HashSet`), `LinkedHashSet<String> waitlist`, and an internal `Set<String> qualified` toggled via `setQualified(learner, boolean)`, using `public synchronized` methods on the class instance.
* **Disposition:** **Accepted with Edits** (`CourseOfferingService.java`, `EligibilityPolicy.java`).
  * *Accepted:* Kept `HashSet` + `LinkedHashSet` for $O(1)$ duplicate detection with FIFO queue ordering, and kept single-monitor serialization so `drop` + promotion execute atomically against competing `enroll` calls.
  * *Edited:* Extracted prerequisite checks into a constructor-injected `EligibilityPolicy` functional interface so the course offering does not own mutable student transcript records, and replaced `public synchronized` methods with a private monitor (`private final Object lock = new Object()`) to encapsulate locking.

### Interaction 2: Waitlist Promotion Edge Cases & Error Contracts
* **Prompt used:**
  > *"Implement enroll and drop result types using Java records/sealed interfaces. Handle duplicate requests, invalid learner IDs, and waitlisted learners whose prerequisite eligibility is revoked before a seat opens."*
* **AI suggestion summary:** Returned an enum for `enroll` and a sealed `DropResult` (`Dropped(Optional<String> promoted)` / `NOT_ENROLLED`), threw `IllegalArgumentException` on null or blank learner IDs, and removed every scanned candidate in `drop()` (`candidates.remove()`) immediately after calling `enrolled.remove(learner)`.
* **Disposition:** **Edited** (`CourseOfferingService.java`, `EnrollmentResult.java`, `DropResult.java`).
  * *Edit 1 (Failure atomicity):* In the initial AI draft, `enrolled.remove(learner)` ran before scanning `waitlist`. Once `EligibilityPolicy` is an external dependency, a runtime exception thrown mid-scan would drop the enrolled learner without promoting anyone, leaving an open seat alongside a non-empty waitlist. I refactored `drop()` to evaluate candidates first and mutate `enrolled` and `waitlist` only after policy checks succeed.
  * *Edit 2 (Explicit eviction reporting):* Silently deleting revoked waitlisted learners during someone else's drop hides state changes from callers. I updated `DropResult.Dropped` to record `List<String> skippedIneligible` alongside `Optional<String> promotedLearner`.
  * *Edit 3 (Consistent invalid-request results):* To align directly with Acceptance Criterion 5 (*"Invalid requests and duplicate drops return clear results without corrupting enrollment, capacity, or waitlist state"*), I added `INVALID_LEARNER_ID` results to `EnrollmentResult` and `DropResult.Rejected` so malformed runtime inputs return typed results rather than throwing unchecked exceptions, keeping exceptions strictly for invalid constructor wiring (`capacity <= 0` or null policy).

### Interaction 3: Build Tooling & Concurrency Test Suite
* **Prompt used:**
  > *"Write automated sequential and concurrency tests covering available/full capacity, duplicate requests, FIFO promotion, revoked/restored prerequisites, invalid drops, and race conditions on the last seat, simultaneous drops, and drop vs. newcomer enrollment."*
* **AI suggestion summary:** Generated `CyclicBarrier`-based concurrency tests inside a standalone `public static void main` runner compiled via a custom `javac @compile.args` script with no build file.
* **Disposition:** **Rejected build runner / Accepted & Extended test scenarios** (`pom.xml`, `CourseOfferingServiceTest.java`).
  * *Rejected:* Discarded the custom `main()` assertion runner and `compile.args` script in favor of standard Maven (`pom.xml`) and JUnit 5 (`@Test` and `@RepeatedTest(20)`).
  * *Accepted & Extended:* Kept the `CyclicBarrier` contention scenarios (last-seat race, duplicate concurrent enroll/drop, drop-vs-newcomer race, simultaneous drops, concurrent revocation during drop, and 8-thread burst admission + FIFO drain) and added `policyExceptionDuringDropLeavesEnrollmentAndWaitlistUnchanged` to verify failure atomicity plus an invariant check asserting `!waitlist.isEmpty() ==> enrolled.size() == capacity` after every state assertion.

## 3. Independent Verification Evidence
1. **Clean build & automated test execution:** Compiled with `-Xlint:all` targeting Java 17 LTS and executed all sequential and repeated concurrency tests via `mvn clean test` (`CourseOfferingServiceTest`: 126 total JUnit test runs — 6 sequential `@Test` methods + 6 `@RepeatedTest(20)` concurrency suites; `Failures: 0, Errors: 0, Skipped: 0`).
2. **Fault-injection sanity checks:** Verified suite sensitivity during review by temporarily introducing targeted regressions and confirming immediate test failures:
   * Changing `enrolled.size() < capacity` to `<=` failed `enrollsWithinCapacityQueuesWhenFullAndPromotesFifo` on the capacity invariant check.
   * Moving `enrolled.remove(learnerId)` before the candidate eligibility loop failed `policyExceptionDuringDropLeavesEnrollmentAndWaitlistUnchanged`.
   * Removing `waitlist.contains(learnerId)` in `enroll` failed `concurrentDuplicateEnrollAndDropRequestsRemainIdempotent`.
