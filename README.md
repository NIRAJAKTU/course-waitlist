# Course Waitlist Service

Bounded, thread-safe Java service implementing enrollment, dropping, and FIFO waitlist promotion for a single course offering (`com.schwab.waitlist`). Built using the standalone in-memory service fallback with zero external runtime dependencies.

## Prerequisites
* **JDK 17 or newer** (compatible with JDK 17 LTS and JDK 21+)
* **Apache Maven 3.8+** (or IntelliJ IDEA's bundled Maven)

## Run Automated Tests
From the `CourseWaitlist` directory:

```bash
mvn clean test
```

This compiles the project with `-Xlint:all` and runs 126 JUnit 5 test executions (`CourseOfferingServiceTest`), covering sequential acceptance criteria, prerequisite revocation/restoration, failure atomicity, invalid requests, and repeated `CyclicBarrier` concurrency races.

## Project Structure
* `src/main/java/com/schwab/waitlist/CourseOfferingService.java` — Thread-safe enrollment, drop, FIFO waitlist promotion, and immutable point-in-time snapshots.
* `src/main/java/com/schwab/waitlist/EligibilityPolicy.java` — Prerequisite verification functional interface.
* `src/main/java/com/schwab/waitlist/EnrollmentResult.java` & `DropResult.java` — Typed operation results.
* `src/test/java/com/schwab/waitlist/CourseOfferingServiceTest.java` — JUnit 5 sequential and concurrency test suite.
* `DESIGN.md` — Service boundary, API contracts, prerequisite/waitlist promotion policy, invariants, concurrency model, and limitations.
* `AI-USE.md` — Prompts used, accepted/edited/rejected AI suggestions, and verification evidence.
